package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.DiscoveryIndex
import io.github.johnnycube.kubekmp.client.GetOptions
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.KubeRequests
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.ServerVersion
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.Scope
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The verbs of [KubeClient], for scripting failures and reading [FakeKubeClient.calls]. */
public enum class Verb {
    /** [KubeClient.discovery]. */
    DISCOVERY,

    /** [KubeClient.serverVersion]. */
    SERVER_VERSION,

    /** [KubeClient.get]. */
    GET,

    /** [KubeClient.list]. */
    LIST,

    /** [KubeClient.listTable]. */
    LIST_TABLE,

    /** [KubeClient.watch]. */
    WATCH,

    /** [KubeClient.watchTable]. */
    WATCH_TABLE,

    /** [KubeClient.create]. */
    CREATE,

    /** [KubeClient.update]. */
    UPDATE,

    /** [KubeClient.patch]. */
    PATCH,

    /** [KubeClient.delete]. */
    DELETE,

    /** [KubeClient.deleteCollection]. */
    DELETE_COLLECTION,

    /** [KubeClient.getRaw]. */
    GET_RAW,
}

/** One recorded call: the verb, the request path with query as the real client would send it, and the options object. */
public data class FakeCall(
    /** Verb. */
    val verb: Verb,
    /** Path and query, as built by the library's request builder. */
    val path: String,
    /** The options object of the call, or null. */
    val options: Any? = null,
)

/**
 * One open watch of a [FakeKubeClient]. The test pushes events with [send]; [sendError] ends the flow the way
 * an in-stream `ERROR` does; [fail] ends it with any exception; [close] ends it normally (server timeout).
 */
public class FakeWatch<E> internal constructor(
    /** The watched collection. */
    public val target: CollectionRef,
    /** Options of the watch call; read `resourceVersion` here to check resumption. */
    public val options: WatchOptions,
    /** True for `watchTable`. */
    public val table: Boolean,
) {
    internal val channel = Channel<Any>(Channel.UNLIMITED)

    /** True until the collector stopped or the watch was ended. */
    public var isActive: Boolean = true
        internal set

    /** Delivers [event] to the collector. */
    public suspend fun send(event: E) {
        channel.send(Holder(event))
    }

    /** Ends the flow with `KubeException.Api` for [status], as an in-stream `ERROR` does. */
    public suspend fun sendError(status: KubeStatus) {
        channel.send(KubeException.Api.fromWatchError(status))
    }

    /** Ends the flow with [error]. */
    public suspend fun fail(error: Throwable) {
        channel.send(error)
    }

    /** Ends the flow normally. */
    public fun close() {
        channel.close()
    }

    internal class Holder(val value: Any?)
}

/**
 * A scriptable, in-memory [KubeClient] for tests of code that uses the library. Hand-written, no mocking.
 *
 * - Objects are kept per resource: seed them with [put]; writes change them. Every write bumps a global
 *   resource version counter, as the API server does.
 * - [list] honours scope, `limit`, `continue` and equality label selectors (`a=b,c!=d`); other selector
 *   forms and field selectors are ignored.
 * - [listTable] returns a table set with [setTable], else a synthesized table of the stored objects.
 * - Watches are flows the test controls: [awaitWatch] / [awaitTableWatch] return the next opened watch,
 *   whose [FakeWatch.send] delivers events. Writes do not emit events by themselves.
 * - [failNext] scripts failures per verb, consumed in order; [calls] records every call.
 * - Merge, strategic merge and apply patches are applied as JSON merge patches (RFC 7386); JSON patches
 *   are not supported and throw [UnsupportedOperationException].
 * - After [close] every call throws [IllegalStateException].
 */
public class FakeKubeClient(
    /** Returned by [discovery]. */
    public var discoveryIndex: DiscoveryIndex = DiscoveryIndex(emptyList()),
    /** Returned by [serverVersion]. */
    public var version: ServerVersion = ServerVersion("1", "31", "v1.31.0"),
) : KubeClient {
    private val objects = LinkedHashMap<GroupVersionResource, LinkedHashMap<ObjectKey, KubeObject>>()
    private val tables = HashMap<CollectionRef, KubeTable>()
    private val raw = HashMap<String, RawResponse>()
    private val failures = HashMap<Verb, ArrayDeque<Throwable>>()
    private val recorded = ArrayList<FakeCall>()
    private val watches = MutableStateFlow<List<FakeWatch<*>>>(emptyList())
    private val handedOut = HashSet<FakeWatch<*>>()
    private var counter = 0L
    private var closed = false

    /** Every call so far, in order. */
    public val calls: List<FakeCall> get() = recorded.toList()

    /** Every watch opened so far, including ended ones. */
    public val openedWatches: List<FakeWatch<*>> get() = watches.value

    /** The current resource version counter. */
    public val resourceVersion: String get() = counter.toString()

    /** Stores [items] as objects of [resource], replacing objects with the same key. Missing uids and versions are filled in. */
    public fun put(resource: GroupVersionResource, vararg items: KubeObject) {
        val store = objects.getOrPut(resource) { LinkedHashMap() }
        for (item in items) {
            val stamped = stamp(item, keepVersion = true)
            store[requireNotNull(stamped.key) { "objects need a name" }] = stamped
        }
    }

    /** The stored objects of [resource]. */
    public fun objects(resource: GroupVersionResource): List<KubeObject> = objects[resource]?.values?.toList().orEmpty()

    /** The answer of [listTable] for exactly [target]. */
    public fun setTable(target: CollectionRef, table: KubeTable) {
        tables[target] = table
    }

    /** The answer of [getRaw] for the request path (without query). */
    public fun setRaw(path: String, response: RawResponse) {
        raw[path] = response
    }

    /** The next call of [verb] throws [error]. Several calls queue up. */
    public fun failNext(verb: Verb, error: Throwable) {
        failures.getOrPut(verb) { ArrayDeque() }.addLast(error)
    }

    /** The next object watch opened that matches [predicate] and was not returned before. Suspends until there is one. */
    @Suppress("UNCHECKED_CAST")
    public suspend fun awaitWatch(predicate: (FakeWatch<WatchEvent<KubeObject>>) -> Boolean = { true }): FakeWatch<WatchEvent<KubeObject>> =
        awaitAny { !it.table && predicate(it as FakeWatch<WatchEvent<KubeObject>>) } as FakeWatch<WatchEvent<KubeObject>>

    /** The next Table watch opened that matches [predicate] and was not returned before. */
    @Suppress("UNCHECKED_CAST")
    public suspend fun awaitTableWatch(predicate: (FakeWatch<TableWatchEvent>) -> Boolean = { true }): FakeWatch<TableWatchEvent> =
        awaitAny { it.table && predicate(it as FakeWatch<TableWatchEvent>) } as FakeWatch<TableWatchEvent>

    private suspend fun awaitAny(predicate: (FakeWatch<*>) -> Boolean): FakeWatch<*> {
        val found = watches.first { list -> list.any { it !in handedOut && predicate(it) } }.first { it !in handedOut && predicate(it) }
        handedOut += found
        return found
    }

    override suspend fun discovery(): DiscoveryIndex = call(Verb.DISCOVERY, "/api") { discoveryIndex }

    override suspend fun serverVersion(): ServerVersion = call(Verb.SERVER_VERSION, "/version") { version }

    override suspend fun get(target: ObjectRef, options: GetOptions): KubeObject =
        call(Verb.GET, KubeRequests.get(target, options).pathAndQuery, options) { find(target) }

    override suspend fun list(target: CollectionRef, options: ListOptions): KubeList =
        call(Verb.LIST, KubeRequests.list(target, options).pathAndQuery, options) { page(target, options) }

    override suspend fun listTable(target: CollectionRef, options: ListOptions, table: TableOptions): KubeTable =
        call(Verb.LIST_TABLE, KubeRequests.listTable(target, options, table).pathAndQuery, options) {
            tables[target] ?: page(target, options).let { list ->
                KubeTable(
                    columns = KubeTable.SYNTHESIZED_COLUMNS,
                    rows = list.items.map { KubeTable.synthesizeRow(it) },
                    resourceVersion = list.resourceVersion,
                    continueToken = list.continueToken,
                    serverRendered = false,
                )
            }
        }

    override fun watch(target: CollectionRef, options: WatchOptions): Flow<WatchEvent<KubeObject>> =
        watchFlow(Verb.WATCH, KubeRequests.watch(target, options).pathAndQuery) { FakeWatch(target, options, table = false) }

    override fun watchTable(target: CollectionRef, options: WatchOptions, table: TableOptions): Flow<TableWatchEvent> =
        watchFlow(Verb.WATCH_TABLE, KubeRequests.watchTable(target, options, table).pathAndQuery) {
            FakeWatch(target, options, table = true)
        }

    override suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions): KubeObject =
        call(Verb.CREATE, KubeRequests.create(target, obj, options).pathAndQuery, options) {
            val store = objects.getOrPut(target.resource.resource) { LinkedHashMap() }
            val withNamespace = target.namespace?.let { setMetadata(obj, "namespace", JsonPrimitive(it)) } ?: obj
            val key = withNamespace.key ?: throw apiError(422, "Invalid", "metadata.name is required")
            if (key in store) throw apiError(409, "AlreadyExists", "$key already exists")
            stamp(withNamespace, keepVersion = false).also { if (!options.write.dryRun) store[key] = it }
        }

    override suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions): KubeObject =
        call(Verb.UPDATE, KubeRequests.update(target, obj, options).pathAndQuery, options) {
            val current = find(target)
            val expected = obj.resourceVersion
            if (expected != null && expected != current.resourceVersion) throw apiError(409, "Conflict", "the object has been modified")
            val updated = stamp(setMetadata(obj, "uid", JsonPrimitive(current.uid ?: "")), keepVersion = false)
            updated.also { if (!options.write.dryRun) store(target)[target.key] = it }
        }

    override suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions): KubeObject =
        call(Verb.PATCH, KubeRequests.patch(target, patch, options).pathAndQuery, options) {
            if (patch is Patch.Json) throw UnsupportedOperationException("FakeKubeClient does not apply JSON patches")
            val current = find(target)
            val body = KubeJson.parseObject(patch.body, what = "patch").element
            val merged = KubeObject(mergePatch(current.raw, body) as JsonObject)
            stamp(merged, keepVersion = false).also { if (!options.write.dryRun) store(target)[target.key] = it }
        }

    override suspend fun delete(target: ObjectRef, options: DeleteOptions): DeleteResult =
        call(Verb.DELETE, KubeRequests.delete(target, options).path, options) {
            val current = find(target)
            options.preconditions?.let { pre ->
                val uidDiffers = pre.uid != null && pre.uid != current.uid
                val versionDiffers = pre.resourceVersion != null && pre.resourceVersion != current.resourceVersion
                if (uidDiffers || versionDiffers) {
                    throw apiError(409, "Conflict", "precondition failed")
                }
            }
            when {
                options.dryRun -> DeleteResult.Pending(current)
                current.finalizers.isNotEmpty() -> {
                    val marked = setMetadata(current, "deletionTimestamp", JsonPrimitive("1970-01-01T00:00:00Z"))
                    val terminating = stamp(marked, keepVersion = false)
                    store(target)[target.key] = terminating
                    DeleteResult.Pending(terminating)
                }
                else -> {
                    store(target).remove(target.key)
                    DeleteResult.Deleted(KubeStatus(code = 200, status = "Success", details = StatusDetails(name = target.name)))
                }
            }
        }

    override suspend fun deleteCollection(target: CollectionRef, list: ListOptions, options: DeleteOptions) {
        call(Verb.DELETE_COLLECTION, KubeRequests.deleteCollection(target, list, options).pathAndQuery, options) {
            if (!options.dryRun) {
                val store = objects[target.resource.resource] ?: return@call
                matching(target, list).forEach { obj -> obj.key?.let { store.remove(it) } }
            }
        }
    }

    override suspend fun getRaw(request: RawGet): RawResponse =
        call(Verb.GET_RAW, KubeRequests.raw(request).pathAndQuery, request) {
            raw[request.path] ?: throw apiError(404, "NotFound", "not found")
        }

    override fun close() {
        closed = true
        watches.value.forEach { it.close() }
    }

    private inline fun <R> call(verb: Verb, path: String, options: Any? = null, block: () -> R): R {
        check(!closed) { "The client is closed" }
        recorded += FakeCall(verb, path, options)
        failures[verb]?.removeFirstOrNull()?.let { throw it }
        return block()
    }

    private fun <E> watchFlow(verb: Verb, path: String, open: () -> FakeWatch<E>): Flow<E> = flow {
        val watch = open()
        call(verb, path, watch.options) { }
        watches.update { it + watch }
        try {
            for (item in watch.channel) {
                when (item) {
                    is FakeWatch.Holder ->
                        @Suppress("UNCHECKED_CAST")
                        emit(item.value as E)
                    is Throwable -> throw item
                }
            }
        } finally {
            watch.isActive = false
        }
    }

    private fun store(target: ObjectRef): LinkedHashMap<ObjectKey, KubeObject> =
        objects.getOrPut(target.resource.resource) { LinkedHashMap() }

    private fun find(target: ObjectRef): KubeObject =
        objects[target.resource.resource]?.get(target.key) ?: throw apiError(404, "NotFound", "${target.key} not found")

    private fun matching(target: CollectionRef, options: ListOptions): List<KubeObject> {
        val all = objects[target.resource.resource]?.values.orEmpty()
        val selector = parseSelector(options.labelSelector)
        return all.filter { obj ->
            val inScope = when (val scope = target.scope) {
                is Scope.Namespace -> obj.namespace == scope.name
                Scope.AllNamespaces, Scope.Cluster -> true
            }
            inScope && selector.all { (key, value, equal) -> (obj.labels[key] == value) == equal }
        }
    }

    private fun page(target: CollectionRef, options: ListOptions): KubeList {
        val all = matching(target, options)
        val start = options.continueToken?.toIntOrNull() ?: 0
        val end = options.limit?.let { minOf(all.size, start + it) } ?: all.size
        return KubeList(
            items = all.subList(minOf(start, all.size), end),
            resourceVersion = resourceVersion,
            continueToken = if (end < all.size) end.toString() else null,
            remainingItemCount = if (end < all.size) (all.size - end).toLong() else null,
        )
    }

    private fun stamp(obj: KubeObject, keepVersion: Boolean): KubeObject {
        counter++
        var result = obj
        if (obj.uid == null) result = setMetadata(result, "uid", JsonPrimitive("uid-$counter"))
        if (!keepVersion || obj.resourceVersion == null) result = setMetadata(result, "resourceVersion", JsonPrimitive(counter.toString()))
        return result
    }

    private fun setMetadata(obj: KubeObject, field: String, value: JsonElement): KubeObject {
        val metadata = LinkedHashMap(obj.metadata ?: JsonObject(emptyMap()))
        metadata[field] = value
        val raw = LinkedHashMap(obj.raw)
        raw["metadata"] = JsonObject(metadata)
        return KubeObject(JsonObject(raw))
    }

    private fun apiError(code: Int, reason: String, message: String): KubeException.Api =
        KubeException.Api(KubeStatus(code = code, status = "Failure", reason = reason, message = message))

    private data class Requirement(val key: String, val value: String, val equal: Boolean)

    private fun parseSelector(selector: String?): List<Requirement> = selector.orEmpty().split(',').mapNotNull { part ->
        val text = part.trim()
        when {
            text.isEmpty() -> null
            "!=" in text -> Requirement(text.substringBefore("!=").trim(), text.substringAfter("!=").trim(), equal = false)
            "=" in text -> Requirement(text.substringBefore("=").trim(), text.substringAfter("=").trim().removePrefix("="), equal = true)
            else -> null
        }
    }

    private fun mergePatch(target: JsonElement, patch: JsonElement): JsonElement {
        if (patch !is JsonObject) return patch
        val result = LinkedHashMap(target as? JsonObject ?: JsonObject(emptyMap()))
        for ((key, value) in patch) {
            if (value is JsonNull) result.remove(key) else result[key] = mergePatch(result[key] ?: JsonNull, value)
        }
        return JsonObject(result)
    }
}
