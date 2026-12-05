package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.PathComponent
import io.github.johnnycube.kubekmp.core.ResourcePaths
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One page of a list call. A non-null [continueToken] means more pages follow. */
public data class KubeList(
    /** Objects of this page. */
    val items: List<KubeObject>,
    /** Resource version of the list, the version to start a watch from. */
    val resourceVersion: String?,
    /** Token for the next page, or null on the last page. */
    val continueToken: String?,
    /** Estimate of the items after this page, if the server sent one. */
    val remainingItemCount: Long? = null,
)

/** The patch flavours of the API server, each with its own content type. */
public sealed interface Patch {
    /** `Content-Type` of the request. */
    public val contentType: String

    /** The patch document. */
    public val body: String

    /** RFC 6902 operations. */
    public data class Json(override val body: String) : Patch {
        override val contentType: String get() = "application/json-patch+json"
    }

    /** RFC 7386. Works on every resource, including custom resources. */
    public data class Merge(override val body: String) : Patch {
        override val contentType: String get() = "application/merge-patch+json"
    }

    /** List-aware merge. Built-in kinds only. Custom resources reject it. */
    public data class StrategicMerge(override val body: String) : Patch {
        override val contentType: String get() = "application/strategic-merge-patch+json"
    }

    /** Server-side apply. [fieldManager] names this client in `managedFields`; [force] takes over conflicting fields. */
    public data class Apply(
        override val body: String,
        val fieldManager: String,
        val force: Boolean = false,
    ) : Patch {
        init {
            require(fieldManager.isNotBlank()) { "server-side apply needs a field manager" }
        }

        override val contentType: String get() = "application/apply-patch+yaml"
    }
}

/** The answer to a delete. */
public sealed interface DeleteResult {
    /** The object is gone. [status] is the server's `Status`. */
    public data class Deleted(val status: KubeStatus) : DeleteResult

    /**
     * The server returned the object: deletion has started but waits for finalizers, a grace period or
     * foreground deletion of dependents; with dry run, it is the object that would be deleted.
     */
    public data class Pending(val obj: KubeObject) : DeleteResult
}

/** The answer of `/version`. */
public data class ServerVersion(
    /** Major version as sent, for example `1`. */
    val major: String,
    /** Minor version as sent, for example `31` or `31+` on some managed clusters. */
    val minor: String,
    /** Full version, for example `v1.31.2-eks-7f9249a`. */
    val gitVersion: String,
    /** Platform, for example `linux/arm64`. */
    val platform: String? = null,
) {
    /** The minor version as a number, ignoring suffixes such as `+`; null if unreadable. */
    val minorNumber: Int? get() = minor.takeWhile { it.isDigit() }.toIntOrNull()
}

/**
 * A raw GET: the escape hatch for `/version`, `/openapi/v3`, text subresources, and anything else the typed calls
 * do not cover. Pod logs have their own call, [KubeClient.logs]. The path is built from validated segments, never from a
 * free string.
 */
public class RawGet private constructor(
    /** Absolute, validated and encoded path. */
    public val path: String,
    /** Query parameters, encoded by the engine. */
    public val query: List<Pair<String, String>>,
    /** `Accept` header. */
    public val accept: String,
) {
    public companion object {
        /** GET of the path made of [segments], for example `of(listOf("openapi", "v3"))`. */
        public fun of(
            segments: List<String>,
            query: List<Pair<String, String>> = emptyList(),
            accept: String = "application/json",
        ): RawGet = RawGet(ResourcePaths.raw(segments), query, checkAccept(accept))

        /** GET of an object or one of its subresources, for example the `log` of a pod. */
        public fun of(ref: ObjectRef, query: List<Pair<String, String>> = emptyList(), accept: String = "*/*"): RawGet =
            RawGet(ResourcePaths.item(ref), query, checkAccept(accept))

        private fun checkAccept(accept: String): String {
            if (accept.isEmpty() || accept.any { it.code < 0x20 || it.code > 0x7E }) {
                throw InvalidPathException(PathComponent.SEGMENT, "Accept must be printable ASCII", accept)
            }
            return accept
        }
    }

    override fun toString(): String = "RawGet($path)"
}

/** The answer to a [RawGet]: status, content type and body, bounded by the body size limit. */
public class RawResponse(
    /** HTTP status code; always 2xx, errors are thrown as [KubeException.Api]. */
    public val status: Int,
    /** `Content-Type`, if sent. */
    public val contentType: String?,
    /** The body. */
    public val body: ByteArray,
) {
    /** The body as UTF-8 text. */
    public fun text(): String = body.decodeToString()

    override fun toString(): String = "RawResponse($status, $contentType, ${body.size} bytes)"
}

/** Settings of a client beyond the transport. */
public data class KubeClientConfig(
    /** Timeouts, retries, limits, user agent, gzip. */
    val transport: TransportConfig = TransportConfig(),
    /** Field manager used for writes that set none. */
    val defaultFieldManager: String? = null,
    /** Shortest interval between two discovery refreshes triggered by a lookup miss. */
    val discoveryRefreshOnMissInterval: Duration = 30.seconds,
) {
    init {
        require(!discoveryRefreshOnMissInterval.isNegative()) { "interval must not be negative" }
    }
}

/**
 * The dynamic client for one cluster.
 *
 * Guarantees every implementation gives, and which the conformance tests check:
 * - Errors: every failure is a [KubeException] (`Api` with the HTTP status from the status line,
 *   `Unauthenticated`, `Transport`, `Decode`), except [InvalidPathException], which the reference types
 *   throw before any call. A [kotlin.coroutines.cancellation.CancellationException] is never wrapped or swallowed.
 * - Credentials: attached to every request; on 401 the client calls `CredentialSource.onUnauthorized` once and
 *   retries once, never loops (see `CredentialExecutor`). Never sent over `http://`. Redirects are never followed.
 * - Timeouts: connect, read and request timeouts of [KubeClientConfig.transport] apply to every call except
 *   watches, which use the watch idle timeout instead, and [logs], which have no request timeout: a log without
 *   follow keeps the read timeout between bytes, a followed log only the connect timeout.
 * - Retries: single requests are retried by `RetryPolicy` (connect failures and 429 for every method,
 *   other transient failures for GET only). Watches and logs are never retried by the client.
 * - Cancellation: cancelling the calling coroutine aborts the HTTP request and releases the connection.
 * - Flows: [watch] and [watchTable] are cold. Each collection opens one HTTP watch, which is closed when the
 *   collector stops or is cancelled. The flow completes when the server ends the watch normally (timeout);
 *   it fails with [KubeException.Api] on an in-stream `ERROR` (for example 410 Gone) and with
 *   [KubeException.Transport] when the connection breaks or stays idle too long. Unknown event types are
 *   skipped. Reconnecting and relisting is the informer's job.
 * - Logs: [logs] is cold too, one HTTP request per collection, closed when the collector stops or is cancelled.
 *   It completes when the server ends the stream and fails with [KubeException.Transport] when the connection
 *   breaks. Lines longer than the log line limit are cut and flagged, never fatal.
 * - Backpressure: watch and log flows suspend reading from the network while the collector is busy; a slow
 *   collector delays, it never drops events or lines. Lines longer than the watch line limit fail a watch.
 * - Limits: bodies larger than the body limit fail with `ResponseTooLarge`; JSON depth and element limits are
 *   applied before objects are built.
 * - Lists use [KubeLimits.DEFAULT_PAGE_LIMIT] per page unless the options say otherwise.
 * - [close] releases the client's resources; calls after it fail with [IllegalStateException].
 */
public interface KubeClient : AutoCloseable {
    /** The discovery index, cached; refreshed when [DiscoveryCache] decides. */
    public suspend fun discovery(): DiscoveryIndex

    /** `/version` of the server. */
    public suspend fun serverVersion(): ServerVersion

    /** One object or subresource (for example `status` or `scale`). */
    public suspend fun get(target: ObjectRef, options: GetOptions = GetOptions()): KubeObject

    /** One page of a collection. Use [listAll] for all pages. */
    public suspend fun list(target: CollectionRef, options: ListOptions = ListOptions()): KubeList

    /**
     * One page as the server-side Table that `kubectl get` prints. Servers that do not render Tables answer
     * with a plain list, which becomes a synthesized table with [KubeTable.serverRendered] false.
     */
    public suspend fun listTable(
        target: CollectionRef,
        options: ListOptions = ListOptions(),
        table: TableOptions = TableOptions(),
    ): KubeTable

    /** A cold flow of watch events. See the class documentation for completion and failure. */
    public fun watch(target: CollectionRef, options: WatchOptions = WatchOptions()): Flow<WatchEvent<KubeObject>>

    /**
     * A cold flow of Table watch events, `kubectl get -w` style. With [IncludeObject.OBJECT] (the default
     * here) row objects are slimmed on receipt. Columns are carried forward from the first event.
     */
    public fun watchTable(
        target: CollectionRef,
        options: WatchOptions = WatchOptions(),
        table: TableOptions = TableOptions(IncludeObject.OBJECT),
    ): Flow<TableWatchEvent>

    /**
     * The log of one container of [pod], as a cold flow of lines: `GET /api/v1/namespaces/{ns}/pods/{name}/log`.
     *
     * [pod] must be the pod itself, an [ObjectRef] of the core `v1` `pods` resource without subresource. Anything
     * else throws [InvalidPathException] from this call, before any I/O; [LogOptions] validates the options when
     * built. One flow reads one container; an app shows all containers of a pod, or all pods of a workload, by
     * merging several flows and tagging each line with its source.
     *
     * Lines: split at `\n`, one `\r` before it dropped, empty lines kept, decoded as UTF-8; a last line without
     * `\n` is emitted when the stream ends. With [LogOptions.timestamps] the kubelet's prefix becomes
     * [LogLine.timestamp]. Lines longer than `TransportLimits.maxLogLineBytes` are cut and flagged
     * [LogLine.truncated]. The text is untrusted cluster content, passed on unchanged including ANSI escapes and
     * other control characters: callers escape it for display.
     *
     * Completion: the flow completes normally when the server ends the stream: without follow at the end of the
     * log (or of [LogOptions.limitBytes]), with follow when the container stops or restarts, or when the server
     * closes a long stream. The flow never reconnects; the caller decides whether and when to follow again, for
     * example with [LogOptions.sinceTime] from the last line's timestamp. A pod that is not scheduled to a node yet
     * has no log: the server answers 204 and the flow completes at once without lines, also with follow, so a
     * caller that reconnects on completion must back off or watch the pod first.
     *
     * Cancellation: when the collector stops or is cancelled, the HTTP request is cancelled and the connection
     * released at once.
     *
     * Timeouts: no request timeout. Without follow the read timeout bounds silence between bytes; with follow only
     * the connect timeout applies, because a container may be quiet for hours.
     *
     * Errors: [KubeException.Api] for error answers, before any line: 400 when the log does not exist (see
     * [logUnavailableReason] for container not started, no previous container, container name missing or unknown),
     * 403 without `get` on `pods/log`, 404 for a missing pod. [KubeException.Transport] when the connection fails or
     * breaks mid-stream, after the lines before it were emitted. No exception carries log content. One kubelet
     * failure cannot be detected: when the kubelet fails after it has started its answer, for example because the
     * container and its log were just removed, its error text (`unable to retrieve container logs for ...`) arrives
     * as an ordinary last line of a successful answer.
     */
    public fun logs(pod: ObjectRef, options: LogOptions = LogOptions()): Flow<LogLine>

    /** Creates [obj] in [target], which must be one namespace or cluster scope, never all namespaces. */
    public suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions = CreateOptions()): KubeObject

    /** Replaces the object (PUT). Fails with a conflict when `metadata.resourceVersion` of [obj] is stale. */
    public suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions = UpdateOptions()): KubeObject

    /** Patches the object or the subresource of [target]. */
    public suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions = PatchOptions()): KubeObject

    /** Deletes one object. */
    public suspend fun delete(target: ObjectRef, options: DeleteOptions = DeleteOptions()): DeleteResult

    /** Deletes every object of [target] that matches [list]. [target] must not be all namespaces. */
    public suspend fun deleteCollection(
        target: CollectionRef,
        list: ListOptions = ListOptions(limit = null),
        options: DeleteOptions = DeleteOptions(),
    )

    /** A raw GET. Errors are thrown like for every other call. */
    public suspend fun getRaw(request: RawGet): RawResponse

    /** Releases connections and caches of this client. */
    override fun close()
}

/**
 * All pages of a list, following continue tokens. If a continue token expires (410) the list starts over,
 * at most [maxRestarts] times, because a consistent result needs one snapshot.
 */
public suspend fun KubeClient.listAll(target: CollectionRef, options: ListOptions = ListOptions(), maxRestarts: Int = 2): KubeList {
    var restarts = 0
    while (true) {
        val items = ArrayList<KubeObject>()
        var page = list(target, options)
        val version = page.resourceVersion
        items += page.items
        try {
            var token = page.continueToken
            while (token != null) {
                page = list(target, options.nextPage(token))
                items += page.items
                token = page.continueToken
            }
            return KubeList(items, version, continueToken = null, remainingItemCount = null)
        } catch (e: KubeException.Api) {
            if (!e.isGone || restarts >= maxRestarts) throw e
            restarts++
        }
    }
}
