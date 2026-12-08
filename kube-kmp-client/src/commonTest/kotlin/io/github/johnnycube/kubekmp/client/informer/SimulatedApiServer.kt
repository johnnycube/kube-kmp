package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Identity and version of one object, which is what an informer's store compares. */
internal data class Version(val uid: String, val resourceVersion: String)

/**
 * The list and watch of one collection, the ConfigMaps of namespace `shop`, as kube-apiserver serves them, on
 * Ktor's MockEngine, with the faults of real connections and servers on demand. It is the oracle of
 * [InformerConsistencyTest]: it keeps every change, so the state of the collection at any resource version can be
 * compared with what an informer shows.
 *
 * Modelled as the API server does it:
 * - One revision counter; every write takes the next revision. [noise] takes one without a change in the
 *   collection, as writes elsewhere in the cluster do, so a bookmark can name a version no event carried.
 * - A list without `resourceVersion` reads the newest state. Its pages come from that one snapshot; a continue
 *   token names the snapshot and expires with [compact], with the server's 410.
 * - A watch from version R sends every change after R, in order. R older than the last [compact] is gone: mostly
 *   a 200 with an `ERROR` frame for 410 at once, as the watch cache answers, sometimes a plain 410 answer.
 * - With [Behaviour.lagging], some watches reach a second API server whose watch cache is a few revisions behind,
 *   as in an HA control plane. A watch from a version that server has not seen yet waits three seconds and gets
 *   504 "Too large resource version", until the test clears [lagging]. That is what the watch cache does for a get
 *   or list from a future version; for a watch it more likely holds the watch until it has caught up. The fault is
 *   kept because a client must survive it either way.
 * - With `allowWatchBookmarks`, bookmarks with the newest revision, now and then and before the server ends a
 *   watch at its `timeoutSeconds`.
 * - With `sendInitialEvents=true` (when [Behaviour.watchList]): the current objects as `ADDED`, then the bookmark
 *   with `k8s.io/initial-events-end`; without WatchList support the server's 422, as with the feature gate off.
 * - Every answer takes a little time, so writes land between the pages of a list.
 *
 * Faults, injected by the test: a connection lost before the answer, mid-stream or in the middle of a watch
 * line; a stream that ends cleanly in the middle of a line; a watch closed early; 410 and 500 frames in a watch;
 * 500, 429 (with [retryAfter]), 410, 403 and 404 answers; a watch that never gets an answer; a list body cut
 * short; a [storm] that fails every watch for a while. With [Behaviour.replays] a watch also replays changes the
 * client already has, from an older version than it asked for, and swaps neighbouring replayed changes of
 * different objects: duplicates and changes out of order, which a correct client must survive.
 *
 * Every request the informer should never send is recorded in [violations].
 */
internal class SimulatedApiServer(
    private val scope: TestScope,
    private val random: Random,
    private val behaviour: Behaviour,
) {
    /** What kind of server this is. */
    data class Behaviour(
        /** Serves `sendInitialEvents`; otherwise answers it with 422. */
        val watchList: Boolean,
        /** Sends bookmarks when asked to. */
        val bookmarks: Boolean,
        /** Replays changes the client has, some out of order across objects. */
        val replays: Boolean,
        /** Sends some watches to a second server whose watch cache lags. */
        val lagging: Boolean = false,
    )

    /** A fault of the next list or watch request. */
    enum class RequestFault { CONNECTION_LOST, INTERNAL_ERROR, TOO_MANY_REQUESTS, GONE, TRUNCATED, FORBIDDEN, NOT_FOUND, NO_ANSWER }

    /** A fault of the open watch streams. */
    enum class StreamFault { CUT_MID_EVENT, EOF_MID_EVENT, CUT, CLOSE, EXPIRED, INTERNAL_ERROR, BOOKMARK }

    private class Change(val revision: Long, val type: String, val obj: JsonObject, val name: String)

    private sealed interface Out {
        class Line(val text: String) : Out

        class Fault(val fault: StreamFault) : Out
    }

    private inner class Stream(val bookmarks: Boolean) {
        val channel = ByteChannel(autoFlush = true)
        val queue = Channel<Out>(Channel.UNLIMITED)

        fun offer(out: Out) {
            queue.trySend(out)
        }
    }

    private val job = SupervisorJob(scope.backgroundScope.coroutineContext.job)
    private var revision = 0L
    private var uids = 0
    private val live = LinkedHashMap<String, JsonObject>()
    private val retained = ArrayList<Change>()
    private val history = ArrayList<Change>()
    private var compactedAt = 0L
    private val listSnapshots = HashMap<Long, List<JsonObject>>()
    private val streams = ArrayList<Stream>()
    private val listFaults = ArrayDeque<RequestFault>()
    private val watchFaults = ArrayDeque<RequestFault>()

    /** While set, every watch request fails so, as on a server in trouble. */
    var storm: RequestFault? = null

    /** The `Retry-After` of a 429, in seconds. */
    var retryAfter: Int = 1

    /** While set (from [Behaviour.lagging]), some watches reach the lagging server. */
    var lagging = behaviour.lagging

    /** Watches answered with 504 because the lagging server had not seen their version yet. */
    var tooLarge = 0
        private set

    /** The last requests, with the virtual time they arrived at. */
    val trace = ArrayDeque<String>()

    /** Requests the informer should never send. */
    val violations = ArrayList<String>()

    /** List requests so far, pages included. */
    var lists = 0
        private set

    /** WatchList requests refused with 422, as servers without WatchList do. */
    var refusedWatchLists = 0
        private set

    /** Watch requests so far. */
    var watches = 0
        private set

    val engine = MockEngine(
        MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler { request -> handle(request) }
        },
    )

    /** The names of the objects that exist now. */
    val names: Set<String> get() = live.keys.toSet()

    /** The collection now: name to uid and resource version. */
    fun truth(): Map<String, Version> = live.mapValues { (_, obj) -> versionOf(obj) }

    /** The collection as it was at [resourceVersion]. */
    fun stateAt(resourceVersion: Long): Map<String, Version> {
        val state = LinkedHashMap<String, Version>()
        for (change in history) {
            if (change.revision > resourceVersion) break
            if (change.type == "DELETED") state.remove(change.name) else state[change.name] = versionOf(change.obj)
        }
        return state
    }

    fun create(name: String) {
        check(name !in live)
        revision++
        record("ADDED", name, configMap(name, "uid-${++uids}", revision))
    }

    fun update(name: String) {
        val current = checkNotNull(live[name])
        revision++
        record("MODIFIED", name, configMap(name, versionOf(current).uid, revision))
    }

    fun delete(name: String) {
        val current = checkNotNull(live[name])
        revision++
        // The object of a DELETED event carries the revision of the delete.
        record("DELETED", name, configMap(name, versionOf(current).uid, revision))
    }

    /** A write somewhere else in the cluster: the revision moves, the collection does not. */
    fun noise() {
        revision++
    }

    /** Forgets the changes up to now, as etcd's compaction does: older versions and continue tokens are gone. */
    fun compact() {
        compactedAt = revision
        retained.clear()
        listSnapshots.keys.removeAll { it < compactedAt }
    }

    fun failNextList(fault: RequestFault) {
        listFaults.addLast(fault)
    }

    fun failNextWatch(fault: RequestFault) {
        watchFaults.addLast(fault)
    }

    /** Applies [fault] to every open watch stream. The mid-event faults hit the next line each stream writes. */
    fun disturbWatches(fault: StreamFault) {
        for (stream in streams.toList()) {
            if (fault == StreamFault.BOOKMARK) {
                if (stream.bookmarks) stream.offer(Out.Line(bookmarkLine(revision, initialEventsEnd = false)))
            } else {
                stream.offer(Out.Fault(fault))
            }
        }
    }

    /** Drops the faults that are queued for the next requests. */
    fun calm() {
        listFaults.clear()
        watchFaults.clear()
    }

    /** True when [name] had [version] at some time: what a client may show at any moment. */
    fun hadVersion(name: String, version: Version): Boolean =
        history.any { it.name == name && it.type != "DELETED" && versionOf(it.obj) == version }

    /** Ends every stream and timer of this server. */
    fun close() {
        job.cancel()
        engine.close()
    }

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        val path = request.url.encodedPath
        if (request.method.value != "GET" || path != "/api/v1/namespaces/shop/configmaps") {
            violations += "unexpected request ${request.method.value} $path"
            return status(404, "NotFound", "not modelled")
        }
        val query = request.url.parameters
        trace.addLast("${scope.testScheduler.currentTime} ms: ${request.url.encodedQuery}")
        if (trace.size > 40) trace.removeFirst()
        delay(random.nextLong(0, 300).milliseconds)
        return if (query["watch"] == "true") watch(query) else list(query)
    }

    private suspend fun MockRequestHandleScope.list(query: Parameters): HttpResponseData {
        lists++
        if (query["resourceVersion"] != null || query["resourceVersionMatch"] != null) {
            violations += "a list with a resource version: $query"
        }
        listFaults.removeFirstOrNull()?.let { fault ->
            if (fault == RequestFault.TRUNCATED) return json(listJson(revision, live.values.toList(), null).take(10))
            return failed(fault)
        }
        val limit = query["limit"]?.toInt() ?: Int.MAX_VALUE
        val token = query["continue"]
        val at: Long
        val offset: Int
        if (token == null) {
            at = revision
            offset = 0
            listSnapshots[at] = live.values.sortedBy { it.name() }
        } else {
            at = token.substringBefore(':').toLong()
            offset = token.substringAfter(':').toInt()
            if (at < compactedAt) {
                return status(
                    410,
                    "Expired",
                    "The provided continue parameter is too old to display a consistent list result. You can start a new list " +
                        "without the continue parameter.",
                )
            }
        }
        val items =
            listSnapshots[at] ?: return status(500, "InternalError", "no snapshot $at").also { violations += "unknown continue $token" }
        val end = minOf(items.size, offset + limit)
        val next = if (end < items.size) "$at:$end" else null
        return json(listJson(at, items.subList(offset, end), next))
    }

    private suspend fun MockRequestHandleScope.watch(query: Parameters): HttpResponseData {
        watches++
        if (query["allowWatchBookmarks"] != "true") violations += "a watch without bookmarks: $query"
        if (query["timeoutSeconds"] == null) violations += "a watch without timeout: $query"
        storm?.let { fault ->
            return if (fault == RequestFault.GONE) gone(query["resourceVersion"]?.toLongOrNull() ?: 0) else failed(fault)
        }
        watchFaults.removeFirstOrNull()?.let { fault ->
            if (fault == RequestFault.TRUNCATED) {
                val stream = openStream(query, emptyList())
                stream.offer(Out.Fault(StreamFault.CUT))
                return streamed(stream)
            }
            return failed(fault)
        }
        val lines = ArrayList<String>()
        if (query["sendInitialEvents"] == "true") {
            if (query["resourceVersionMatch"] != "NotOlderThan") violations += "sendInitialEvents without NotOlderThan: $query"
            if (!behaviour.watchList) {
                refusedWatchLists++
                return status(422, "Invalid", "sendInitialEvents is forbidden for watch unless the WatchList feature gate is enabled")
            }
            val from = query["resourceVersion"].orEmpty()
            if (from.isNotEmpty() && from.toLong() < compactedAt) return gone(from.toLong())
            live.values.forEach { lines += eventLine("ADDED", it) }
            lines += bookmarkLine(revision, initialEventsEnd = true)
        } else {
            val from = query["resourceVersion"]?.toLongOrNull()
            if (from == null) {
                violations += "a watch without a resource version: $query"
                return status(400, "BadRequest", "no resource version")
            }
            if (from > revision) violations += "a watch from the future: $from > $revision"
            if (lagging && random.nextInt(4) == 0) {
                val seen = revision - random.nextLong(0, 4)
                if (from > seen) {
                    // The 504 of a get or list from a future version; a real watch cache may instead hold the watch.
                    // The watch cache waits up to three seconds for the version, then gives up.
                    delay(3.seconds)
                    tooLarge++
                    return status(504, "Timeout", "Too large resource version: $from, current: $seen", "Retry-After" to "1")
                }
            }
            if (from < compactedAt) return gone(from)
            val start = if (behaviour.replays && random.nextInt(3) == 0) random.nextLong(compactedAt, from + 1) else from
            val changes = retained.filter { it.revision > start }.toMutableList()
            if (behaviour.replays) {
                // Swap neighbours among the replayed changes the client already has, never two of the same object.
                val replayed = changes.count { it.revision <= from }
                for (i in 0 until replayed - 1) {
                    if (random.nextInt(3) == 0 && changes[i].name != changes[i + 1].name) {
                        changes[i] = changes[i + 1].also { changes[i + 1] = changes[i] }
                    }
                }
            }
            changes.forEach { lines += eventLine(it.type, it.obj) }
        }
        return streamed(openStream(query, lines))
    }

    private fun MockRequestHandleScope.streamed(stream: Stream): HttpResponseData =
        respond(stream.channel, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))

    private fun openStream(query: Parameters, lines: List<String>): Stream {
        val stream = Stream(bookmarks = behaviour.bookmarks && query["allowWatchBookmarks"] == "true")
        streams += stream
        lines.forEach { stream.offer(Out.Line(it)) }
        val writer = scope.backgroundScope.launch(job) { write(stream) }
        val timeout = query["timeoutSeconds"]?.toLongOrNull()
        scope.backgroundScope.launch(job) {
            // The server ends a watch at its timeout, with a bookmark first; between, a bookmark now and then.
            val end = timeout?.seconds
            var elapsed = 0.seconds
            while (writer.isActive) {
                val step = random.nextLong(20, 70).seconds
                if (end != null && elapsed + step >= end) {
                    delay(end - elapsed)
                    if (stream.bookmarks) stream.offer(Out.Line(bookmarkLine(revision, initialEventsEnd = false)))
                    stream.offer(Out.Fault(StreamFault.CLOSE))
                    break
                }
                delay(step)
                elapsed += step
                if (stream.bookmarks) stream.offer(Out.Line(bookmarkLine(revision, initialEventsEnd = false)))
            }
        }
        return stream
    }

    private suspend fun write(stream: Stream) {
        val channel = stream.channel
        var midEvent: StreamFault? = null
        try {
            for (out in stream.queue) {
                when (out) {
                    is Out.Line -> {
                        val fault = midEvent
                        if (fault == null) {
                            channel.writeStringUtf8(out.text + "\n")
                        } else {
                            channel.writeStringUtf8(out.text.take(out.text.length / 2))
                            if (fault == StreamFault.CUT_MID_EVENT) channel.cancel(lost()) else channel.flushAndClose()
                            return
                        }
                    }
                    is Out.Fault -> when (out.fault) {
                        StreamFault.CUT_MID_EVENT, StreamFault.EOF_MID_EVENT -> midEvent = out.fault
                        StreamFault.CUT -> {
                            channel.cancel(lost())
                            return
                        }
                        StreamFault.CLOSE -> {
                            channel.flushAndClose()
                            return
                        }
                        StreamFault.EXPIRED -> {
                            channel.writeStringUtf8(errorLine(410, "Expired", "too old resource version") + "\n")
                            channel.flushAndClose()
                            return
                        }
                        StreamFault.INTERNAL_ERROR -> {
                            channel.writeStringUtf8(errorLine(500, "InternalError", "etcd leader changed") + "\n")
                            channel.flushAndClose()
                            return
                        }
                        StreamFault.BOOKMARK -> Unit
                    }
                }
            }
        } catch (e: CancellationException) {
            channel.cancel(e)
            throw e
        } catch (_: Throwable) {
            // The client hung up.
        } finally {
            streams -= stream
            stream.queue.close()
        }
    }

    private fun record(type: String, name: String, obj: JsonObject) {
        if (type == "DELETED") live.remove(name) else live[name] = obj
        val change = Change(revision, type, obj, name)
        retained += change
        history += change
        val line = eventLine(type, obj)
        streams.forEach { it.offer(Out.Line(line)) }
    }

    private fun MockRequestHandleScope.gone(from: Long): HttpResponseData {
        val message = "too old resource version: $from ($compactedAt)"
        if (random.nextInt(4) == 0) return status(410, "Expired", message)
        val stream = openStream(Parameters.Empty, listOf(errorLine(410, "Expired", message)))
        stream.offer(Out.Fault(StreamFault.CLOSE))
        return streamed(stream)
    }

    private suspend fun MockRequestHandleScope.failed(fault: RequestFault): HttpResponseData = when (fault) {
        // A cause the engine error mapping finds on every platform; a JVM engine throws an IOException here.
        RequestFault.CONNECTION_LOST -> throw lost()
        RequestFault.INTERNAL_ERROR -> status(500, "InternalError", "etcdserver: request timed out")
        RequestFault.TOO_MANY_REQUESTS -> status(429, "TooManyRequests", "too many requests", "Retry-After" to "$retryAfter")
        RequestFault.GONE -> status(410, "Expired", "too old resource version")
        RequestFault.FORBIDDEN -> status(403, "Forbidden", "configmaps is forbidden: User cannot list resource")
        RequestFault.NOT_FOUND -> status(404, "NotFound", "the server could not find the requested resource")
        // A request sent over a connection that died without a word: no answer at all. Watches only; a list relies
        // on the engine's socket timeout, which the mock engine does not apply.
        RequestFault.NO_ANSWER -> awaitCancellation()
        RequestFault.TRUNCATED -> error("handled by the caller")
    }

    private fun lost() = KubeException.Transport(TransportFailure.ConnectionLost, "connection reset by the simulated server")

    private fun MockRequestHandleScope.json(body: String): HttpResponseData =
        respond(body, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))

    private fun MockRequestHandleScope.status(
        code: Int,
        reason: String,
        message: String,
        vararg headers: Pair<String, String>,
    ): HttpResponseData {
        val all = listOf("Content-Type" to listOf("application/json")) + headers.map { it.first to listOf(it.second) }
        return respond(statusJson(code, reason, message).toString(), HttpStatusCode.fromValue(code), headersOf(*all.toTypedArray()))
    }

    private companion object {
        fun configMap(name: String, uid: String, revision: Long): JsonObject = buildJsonObject {
            put("apiVersion", "v1")
            put("kind", "ConfigMap")
            putJsonObject("metadata") {
                put("name", name)
                put("namespace", "shop")
                put("uid", uid)
                put("resourceVersion", revision.toString())
            }
            putJsonObject("data") { put("revision", revision.toString()) }
        }

        fun JsonObject.name(): String = unquote((this["metadata"] as JsonObject)["name"].toString())

        fun versionOf(obj: JsonObject): Version {
            val metadata = obj["metadata"] as JsonObject
            return Version(unquote(metadata["uid"].toString()), unquote(metadata["resourceVersion"].toString()))
        }

        fun unquote(text: String) = text.removePrefix("\"").removeSuffix("\"")

        fun listJson(revision: Long, items: List<JsonObject>, next: String?): String = buildJsonObject {
            put("apiVersion", "v1")
            put("kind", "ConfigMapList")
            putJsonObject("metadata") {
                put("resourceVersion", revision.toString())
                next?.let { put("continue", it) }
            }
            put("items", buildJsonArray { items.forEach { add(it) } })
        }.toString()

        fun eventLine(type: String, obj: JsonObject): String = buildJsonObject {
            put("type", type)
            put("object", obj)
        }.toString()

        fun bookmarkLine(revision: Long, initialEventsEnd: Boolean): String = buildJsonObject {
            put("type", "BOOKMARK")
            putJsonObject("object") {
                put("apiVersion", "v1")
                put("kind", "ConfigMap")
                putJsonObject("metadata") {
                    put("resourceVersion", revision.toString())
                    if (initialEventsEnd) putJsonObject("annotations") { put("k8s.io/initial-events-end", "true") }
                }
            }
        }.toString()

        fun errorLine(code: Int, reason: String, message: String): String = buildJsonObject {
            put("type", "ERROR")
            put("object", statusJson(code, reason, message))
        }.toString()

        fun statusJson(code: Int, reason: String, message: String): JsonObject = buildJsonObject {
            put("kind", "Status")
            put("apiVersion", "v1")
            put("status", "Failure")
            put("reason", reason)
            put("message", message)
            put("code", code)
        }
    }
}
