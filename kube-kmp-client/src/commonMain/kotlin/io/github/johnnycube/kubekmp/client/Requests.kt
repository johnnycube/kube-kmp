package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.PathComponent
import io.github.johnnycube.kubekmp.core.ResourcePaths
import io.github.johnnycube.kubekmp.core.Scope
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.array
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.long
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.transport.HttpMethod
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/**
 * One HTTP request, fully described without an engine. The Ktor client executes it as is: method, the path
 * appended to the server base path, the query encoded by `ResourcePaths.withQuery`, the headers and the body.
 */
@InternalKubeKmpApi
public class RequestSpec(
    /** Method. */
    public val method: HttpMethod,
    /** Absolute, validated and encoded path. */
    public val path: String,
    /** Query parameters, not yet encoded. */
    public val query: List<Pair<String, String>> = emptyList(),
    /** `Accept` header. */
    public val accept: String = KubeMediaTypes.JSON,
    /** `Content-Type` of [body], if any. */
    public val contentType: String? = null,
    /** Request body, if any. */
    public val body: String? = null,
    /** How the client reads the answer: whole, or as a watch or log stream with their own timeouts. */
    public val stream: StreamKind = StreamKind.NONE,
    /**
     * A GET through a Service proxy ([KubeClient.serviceProxyGet]): its answer is the workload's, so it carries its own
     * mark, a 401 never renews the credentials, and it is tried again only when the engine proves nothing was sent.
     */
    public val serviceProxy: Boolean = false,
    /** Largest body read, below the client's limit; null for the client's limit. */
    public val maxBodyBytes: Long? = null,
    /** Request and read timeout of this request; null for the client's. Only for [StreamKind.NONE]. */
    public val timeout: Duration? = null,
) {
    /** Path plus encoded query, ready for `ServerEndpoint.url`. */
    public val pathAndQuery: String get() = ResourcePaths.withQuery(path, query)

    /** True for watches and logs: never retried, no request timeout, the body is read as a stream. */
    public val streaming: Boolean get() = stream != StreamKind.NONE

    override fun toString(): String = "RequestSpec($method $pathAndQuery)"
}

/** How the client reads the answer to a [RequestSpec], and which timeouts apply. */
@InternalKubeKmpApi
public enum class StreamKind {
    /** One answer read whole: connect, read and request timeouts; transient failures are retried. */
    NONE,

    /** A watch: no request or socket timeout; the read timeout for its headers, the watch idle timeout for its body. Never retried. */
    WATCH,

    /** A log without follow: no request timeout, the read timeout between bytes. Never retried. */
    LOG,

    /** A followed log: only the connect timeout. It lives as long as the container, which may be quiet for hours. Never retried. */
    LOG_FOLLOW,

    /** A WebSocket upgrade (exec, port-forward): connect and read timeouts until the upgrade, none after it. Never retried. */
    WEBSOCKET,
}

/** Subresources and path segments that reach into a pod or a node, where even a GET can change things. */
internal val NOT_READ_SUBRESOURCES: Set<String> = setOf("exec", "attach", "portforward", "proxy")

/** Builds the [RequestSpec] of every [KubeClient] call. Pure, so the HTTP mapping is tested without a server. */
@InternalKubeKmpApi
public object KubeRequests {
    /** GET of one object or subresource; never of one that reaches into a pod or a node ([NOT_READ_SUBRESOURCES]). */
    public fun get(target: ObjectRef, options: GetOptions): RequestSpec {
        require(target.subresource !in NOT_READ_SUBRESOURCES) { "A read does not reach ${target.subresource}" }
        return RequestSpec(HttpMethod.GET, ResourcePaths.item(target), options.toQuery())
    }

    /** GET through the proxy of a Service, as [request] describes it. */
    public fun serviceProxy(request: ServiceProxyGet): RequestSpec = RequestSpec(
        HttpMethod.GET,
        request.path,
        request.query,
        accept = request.accept,
        serviceProxy = true,
        maxBodyBytes = request.maxBodyBytes,
        timeout = request.timeout,
    )

    /** GET of one page, its body bounded by [ListOptions.maxBodyBytes]. */
    public fun list(target: CollectionRef, options: ListOptions): RequestSpec =
        RequestSpec(HttpMethod.GET, ResourcePaths.collection(target), options.toQuery(), maxBodyBytes = options.maxBodyBytes)

    /** GET of one page as a Table, its body bounded by [ListOptions.maxBodyBytes]. */
    public fun listTable(target: CollectionRef, options: ListOptions, table: TableOptions): RequestSpec = RequestSpec(
        HttpMethod.GET,
        ResourcePaths.collection(target),
        options.toQuery() + table.toQuery(),
        accept = KubeMediaTypes.TABLE,
        maxBodyBytes = options.maxBodyBytes,
    )

    /** A watch. */
    public fun watch(target: CollectionRef, options: WatchOptions): RequestSpec =
        RequestSpec(HttpMethod.GET, ResourcePaths.collection(target), options.toQuery(), stream = StreamKind.WATCH)

    /** A Table watch. */
    public fun watchTable(target: CollectionRef, options: WatchOptions, table: TableOptions): RequestSpec = RequestSpec(
        HttpMethod.GET,
        ResourcePaths.collection(target),
        options.toQuery() + table.toQuery(),
        accept = KubeMediaTypes.TABLE,
        stream = StreamKind.WATCH,
    )

    /** POST of a new object. */
    public fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions, defaultFieldManager: String? = null): RequestSpec {
        requireSingleScope(target, "create")
        return RequestSpec(
            HttpMethod.POST,
            ResourcePaths.collection(target),
            options.write.toQuery(options.write.fieldManager ?: defaultFieldManager),
            contentType = KubeMediaTypes.JSON,
            body = obj.raw.toString(),
        )
    }

    /** PUT of a whole object; like [patch] and [delete] never to a subresource that reaches into a pod or a node. */
    public fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions, defaultFieldManager: String? = null): RequestSpec {
        requireObjectWrite(target)
        return RequestSpec(
            HttpMethod.PUT,
            ResourcePaths.item(target),
            options.write.toQuery(options.write.fieldManager ?: defaultFieldManager),
            contentType = KubeMediaTypes.JSON,
            body = obj.raw.toString(),
        )
    }

    /** PATCH. For [Patch.Apply] the field manager and `force` come from the patch. */
    public fun patch(target: ObjectRef, patch: Patch, options: PatchOptions, defaultFieldManager: String? = null): RequestSpec {
        requireObjectWrite(target)
        val query = when (patch) {
            is Patch.Apply -> {
                val other = options.write.fieldManager
                require(other == null || other == patch.fieldManager) { "Patch.Apply and PatchOptions name different field managers" }
                val force = if (patch.force) listOf("force" to "true") else emptyList()
                options.write.toQuery(patch.fieldManager) + force
            }
            else -> options.write.toQuery(options.write.fieldManager ?: defaultFieldManager)
        }
        return RequestSpec(HttpMethod.PATCH, ResourcePaths.item(target), query, contentType = patch.contentType, body = patch.body)
    }

    /** DELETE of one object, options in the body; a dry run is named in the query as well. */
    public fun delete(target: ObjectRef, options: DeleteOptions): RequestSpec {
        requireObjectWrite(target)
        return RequestSpec(
            HttpMethod.DELETE,
            ResourcePaths.item(target),
            options.toQuery(),
            contentType = KubeMediaTypes.JSON,
            body = options.toBody().toString(),
        )
    }

    /**
     * DELETE of a collection, selectors in the query, options in the body; a dry run is named in the query as well.
     * `limit` and `continue` of [list] are never sent: the server would delete that one page and stop.
     *
     * [list] names a selector, or [everything] is true, never both and never neither ([IllegalArgumentException]). A
     * selector that is empty, blank or only commas is refused: the server reads it as "every object".
     */
    public fun deleteCollection(
        target: CollectionRef,
        list: ListOptions,
        options: DeleteOptions,
        everything: Boolean = false,
    ): RequestSpec {
        requireSingleScope(target, "delete a collection")
        val selectors = listOfNotNull(list.labelSelector, list.fieldSelector)
        require(selectors.none { selector -> selector.all { it.isWhitespace() || it == ',' } }) {
            "a selector that selects nothing in particular would delete every object"
        }
        require(everything || selectors.isNotEmpty()) { "name a selector, or pass everything = true to delete every object" }
        require(!everything || selectors.isEmpty()) { "everything = true and a selector contradict each other" }
        return RequestSpec(
            HttpMethod.DELETE,
            ResourcePaths.collection(target),
            list.withoutPaging().toQuery() + options.toQuery(),
            contentType = KubeMediaTypes.JSON,
            body = options.toBody().toString(),
        )
    }

    /**
     * GET of the `log` subresource of [pod], which must be the pod itself: an object of the core `v1` `pods`
     * resource, namespaced, without subresource. Logs exist for pods only, so this is the one place that names a
     * resource. `Accept` asks for JSON so that errors arrive as a `Status`; the log itself is plain text. The query
     * always asks for timestamps, whatever [options] say.
     */
    public fun logs(pod: ObjectRef, options: LogOptions): RequestSpec {
        requirePod(pod, "logs")
        return RequestSpec(
            HttpMethod.GET,
            ResourcePaths.item(pod.subresource(LOG_SUBRESOURCE)),
            // Always with timestamps: a line without one is not the container's, which is how the kubelet's error at
            // the end of a started answer is told apart. LogLineFramer strips them for a caller who did not ask.
            options.withTimestamps().toQuery(),
            accept = LOG_ACCEPT,
            stream = if (options.follow) StreamKind.LOG_FOLLOW else StreamKind.LOG,
        )
    }

    /**
     * The WebSocket upgrade of the `exec` subresource of [pod], which must be the pod itself, like for [logs]. A
     * WebSocket handshake is a GET; the API server authorizes it as `get` on `pods/exec`, and from Kubernetes 1.35
     * (gate `AuthorizePodWebsocketUpgradeCreatePermission`, beta and on by default) also as `create`: a caller needs
     * both verbs there. Measured on 1.34 (`get` alone works) and 1.37 (`get` alone and `create` alone are refused).
     */
    public fun exec(pod: ObjectRef, options: ExecOptions): RequestSpec {
        requirePod(pod, "exec")
        return RequestSpec(
            HttpMethod.GET,
            ResourcePaths.item(pod.subresource(EXEC_SUBRESOURCE)),
            options.toQuery(),
            stream = StreamKind.WEBSOCKET,
        )
    }

    /**
     * The WebSocket upgrade of the `portforward` subresource of [pod], which must be the pod itself, like for [logs],
     * with the one port of [options] as `ports`. The API server authorizes the GET as `get` on `pods/portforward`, and
     * from Kubernetes 1.35 also as `create`, like [exec]: measured on 1.37 (both needed) and on k3s 1.34.11 (`get`
     * alone works, `create` alone is 403).
     */
    public fun portForward(pod: ObjectRef, options: PortForwardOptions): RequestSpec {
        requirePod(pod, "portForward")
        return RequestSpec(
            HttpMethod.GET,
            ResourcePaths.item(pod.subresource(PORT_FORWARD_SUBRESOURCE)),
            options.toQuery(),
            stream = StreamKind.WEBSOCKET,
        )
    }

    /**
     * POST of a self-subject review: a question about the caller that the server answers and stores nothing of. The
     * one POST of a read.
     */
    public fun review(resource: ReviewResource, body: KubeObject): RequestSpec =
        RequestSpec(
            HttpMethod.POST,
            ResourcePaths.raw(listOf("apis", resource.group, resource.version, resource.resource)),
            contentType = KubeMediaTypes.JSON,
            body = body.raw.toString(),
        )

    /** GET `/version`. */
    public fun serverVersion(): RequestSpec = RequestSpec(HttpMethod.GET, "/version")

    /** A raw GET, its body bounded by [RawGet.maxBodyBytes]. */
    public fun raw(request: RawGet): RequestSpec =
        RequestSpec(HttpMethod.GET, request.path, request.query, accept = request.accept, maxBodyBytes = request.maxBodyBytes)

    private val PODS = GroupVersionResource("", "v1", "pods")
    private const val LOG_SUBRESOURCE = "log"
    private const val EXEC_SUBRESOURCE = "exec"
    private const val PORT_FORWARD_SUBRESOURCE = "portforward"
    private const val LOG_ACCEPT = "application/json, */*"

    /** An object write goes to an object, not through the API server into a workload or a node. */
    private fun requireObjectWrite(target: ObjectRef) {
        require(target.subresource !in NOT_READ_SUBRESOURCES) { "An object write does not reach ${target.subresource}" }
    }

    private fun requirePod(pod: ObjectRef, what: String) {
        if (pod.resource.resource != PODS || !pod.resource.namespaced) {
            throw InvalidPathException(PathComponent.RESOURCE, "$what: only for core v1 pods", pod.resource.resource.toString())
        }
        pod.subresource?.let { throw InvalidPathException(PathComponent.SUBRESOURCE, "$what: takes the pod itself", it) }
    }

    private fun requireSingleScope(target: CollectionRef, what: String) {
        if (target.scope == Scope.AllNamespaces) {
            throw InvalidPathException(PathComponent.NAMESPACE, "cannot $what across all namespaces", "AllNamespaces")
        }
    }
}

/** Decodes the bodies of successful answers. Never throws on missing object fields; throws [KubeException.Decode] for wrong shapes. */
@InternalKubeKmpApi
public object KubeResponses {
    /** One object. */
    public fun obj(body: String, limits: JsonLimits): KubeObject = KubeObject(KubeJson.parseObject(body, limits, what = "object"))

    /** One page of a list. */
    public fun list(body: String, limits: JsonLimits): KubeList {
        val parsed = KubeJson.parseObject(body, limits, what = "list")
        val items = parsed.array("items") ?: throw KubeException.Decode("Expected a list with items")
        return list(parsed, items)
    }

    private fun list(json: JsonObject, items: JsonArray): KubeList {
        val metadata = json.obj("metadata")
        return KubeList(
            items = items.mapNotNull { it.asObjectOrNull()?.let { item -> KubeObject(item) } },
            resourceVersion = metadata?.string("resourceVersion")?.takeIf { it.isNotEmpty() },
            continueToken = metadata?.string("continue")?.takeIf { it.isNotEmpty() },
            remainingItemCount = metadata?.long("remainingItemCount"),
        )
    }

    /** The answer to a Table request: a Table, or a plain list turned into a synthesized table. */
    public fun table(body: String, limits: JsonLimits): KubeTable =
        KubeTable.fromTableOrList(KubeJson.parseObject(body, limits, what = "table"))

    /**
     * The answer to a delete: a `Status`, or the object. An empty body, or one that is no JSON object, is a
     * [DeleteResult.Deleted] with a status made from [httpStatus]: something answered 2xx, so the delete was likely
     * carried out, and it must not look like one that failed. The status has no details, which tells it from the
     * server's own: the answer may be that of a proxy. An answer past [limits] throws [KubeException.Decode] with `overLimit`:
     * it may be the object, still there with its finalizers, which `Deleted` would deny.
     */
    public fun delete(httpStatus: Int, body: String, limits: JsonLimits): DeleteResult {
        val parsed = try {
            if (body.isBlank()) null else KubeJson.parseObject(body, limits, what = "delete answer")
        } catch (e: KubeException.Decode) {
            if (e.overLimit) throw e
            null
        }
        return if (parsed == null) {
            DeleteResult.Deleted(KubeStatus(code = httpStatus, status = "Success"))
        } else if (KubeStatus.isStatus(parsed)) {
            DeleteResult.Deleted(KubeStatus.fromJson(parsed, fallbackCode = httpStatus).withCode(httpStatus))
        } else {
            DeleteResult.Object(KubeObject(parsed))
        }
    }

    /**
     * The answer to a delete collection: the list of the deleted objects, or [DeleteCollectionResult.Unlisted] for a
     * `Status`, an empty body, any other object, or text that is not a JSON object at all. It never fails for the
     * shape of the body: by the time there is an answer the delete has likely happened, and an answer this client
     * cannot read must not look like a delete that failed. Without a status it may be the answer of a proxy.
     */
    public fun deletedCollection(httpStatus: Int, body: String, limits: JsonLimits): DeleteCollectionResult {
        if (body.isBlank()) return DeleteCollectionResult.Unlisted()
        val parsed = try {
            KubeJson.parseObject(body, limits, what = "delete collection answer")
        } catch (_: KubeException.Decode) {
            return DeleteCollectionResult.Unlisted()
        }
        val items = parsed.array("items")
        return when {
            items != null -> list(parsed, items).let {
                DeleteCollectionResult.Objects(it.items, it.resourceVersion)
            }
            KubeStatus.isStatus(parsed) ->
                DeleteCollectionResult.Unlisted(KubeStatus.fromJson(parsed, fallbackCode = httpStatus).withCode(httpStatus))
            else -> DeleteCollectionResult.Unlisted()
        }
    }

    /** The answer of `/version`. */
    public fun serverVersion(body: String): ServerVersion {
        val json = KubeJson.parseObject(body, JsonLimits(maxDepth = 8, maxElements = 1_000), what = "version")
        return ServerVersion(
            major = json.string("major") ?: throw KubeException.Decode("version without major"),
            minor = json.string("minor") ?: throw KubeException.Decode("version without minor"),
            gitVersion = json.string("gitVersion") ?: "",
            platform = json.string("platform"),
        )
    }
}

/**
 * Splits the bytes of a watch response into lines, bounded by [maxLineBytes]. Pure: the engine pushes
 * whatever chunks it reads; a line longer than the limit fails with [TransportFailure.ResponseTooLarge]
 * before it is buffered completely.
 */
@InternalKubeKmpApi
public class WatchLineFramer(private val maxLineBytes: Int) {
    private var buffer = ByteArray(INITIAL)
    private var size = 0

    init {
        require(maxLineBytes > 0) { "maxLineBytes must be positive" }
    }

    /** Adds [length] bytes of [chunk] from [offset] and returns the lines completed by them, blank lines dropped. */
    public fun push(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<String> {
        val lines = ArrayList<String>()
        for (index in offset until offset + length) {
            val byte = chunk[index]
            if (byte == NEWLINE) {
                emit(lines)
            } else {
                if (size >= maxLineBytes) {
                    throw KubeException.Transport(
                        TransportFailure.ResponseTooLarge(SizeLimit.WATCH_LINE, maxLineBytes.toLong()),
                        "A watch line exceeds $maxLineBytes bytes",
                    )
                }
                if (size == buffer.size) buffer = buffer.copyOf(minOf(buffer.size * 2L, maxLineBytes.toLong()).toInt())
                buffer[size++] = byte
            }
        }
        return lines
    }

    /** The end of the stream: returns a last line without newline, if any. */
    public fun finish(): String? {
        val lines = ArrayList<String>()
        emit(lines)
        return lines.firstOrNull()
    }

    private fun emit(lines: MutableList<String>) {
        var end = size
        if (end > 0 && buffer[end - 1] == CARRIAGE_RETURN) end--
        val line = buffer.decodeToString(0, end)
        size = 0
        if (line.isNotBlank()) lines += line
    }

    private companion object {
        const val INITIAL = 4096
        const val NEWLINE: Byte = 10
        const val CARRIAGE_RETURN: Byte = 13
    }
}
