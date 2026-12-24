package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeFenceRefusedException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeObject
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

/**
 * One page of a list call. A non-null [continueToken] means more pages follow. Equality is that of its parts, and a
 * [KubeObject] is equal only to itself: compare the objects of two pages with [KubeObject.isSameVersionAs].
 */
public class KubeList(
    /** Objects of this page. */
    public val items: List<KubeObject>,
    /** Resource version of the list, the version to start a watch from. */
    public val resourceVersion: String?,
    /** Token for the next page, or null on the last page. */
    public val continueToken: String?,
    /** Estimate of the items after this page, if the server sent one. */
    public val remainingItemCount: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is KubeList &&
        other.items == items &&
        other.resourceVersion == resourceVersion &&
        other.continueToken == continueToken &&
        other.remainingItemCount == remainingItemCount

    override fun hashCode(): Int {
        var result = items.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + continueToken.hashCode()
        result = 31 * result + remainingItemCount.hashCode()
        return result
    }

    override fun toString(): String = "KubeList(items=$items, resourceVersion=$resourceVersion, continueToken=$continueToken, " +
        "remainingItemCount=$remainingItemCount)"
}

/** The answer of `/version`. */
public class ServerVersion(
    /** Major version as sent, for example `1`. */
    public val major: String,
    /** Minor version as sent, for example `31` or `31+` on some managed clusters. */
    public val minor: String,
    /** Full version, for example `v1.31.2-eks-7f9249a`. */
    public val gitVersion: String,
    /** Platform, for example `linux/arm64`. */
    public val platform: String? = null,
) {
    /** The minor version as a number, ignoring suffixes such as `+`; null if unreadable. */
    public val minorNumber: Int? get() = minor.takeWhile { it.isDigit() }.toIntOrNull()

    override fun equals(other: Any?): Boolean = other is ServerVersion &&
        other.major == major &&
        other.minor == minor &&
        other.gitVersion == gitVersion &&
        other.platform == platform

    override fun hashCode(): Int {
        var result = major.hashCode()
        result = 31 * result + minor.hashCode()
        result = 31 * result + gitVersion.hashCode()
        result = 31 * result + platform.hashCode()
        return result
    }

    override fun toString(): String = "ServerVersion(major=$major, minor=$minor, gitVersion=$gitVersion, platform=$platform)"
}

/**
 * A raw GET: the escape hatch for `/version`, `/openapi/v3`, text subresources, and anything else the typed calls
 * do not cover. Pod logs have their own call, [KubeClient.logs]. The path is built from validated segments, never from a
 * free string.
 *
 * It reads only: a path with a segment `exec`, `attach`, `portforward` or `proxy` is refused with
 * [IllegalArgumentException], wherever the segment is. Those reach into a pod or node, where a GET can change
 * things; exec and port-forward are on the writer, a GET through a Service's proxy is [KubeClient.serviceProxyGet]. An
 * object of one of these names is read with [KubeClient.get].
 *
 * [maxBodyBytes] bounds the answer of this one call below the client's body limit, for a caller that reads less than
 * the client allows: a larger body fails with `ResponseTooLarge` (`KubeException.Transport`) before it is read whole.
 * Both factories throw [IllegalArgumentException] for a [maxBodyBytes] that is not from 1 to [KubeLimits.MAX_BODY_BYTES].
 */
public class RawGet private constructor(
    /** Absolute, validated and encoded path. */
    public val path: String,
    /** Query parameters, encoded by the engine. */
    public val query: List<Pair<String, String>>,
    /** `Accept` header. */
    public val accept: String,
    /**
     * Largest body read, of the answer or of an error; null for the client's `TransportLimits.maxBodyBytes`. Never above
     * the client's limit: the smaller of the two applies.
     */
    public val maxBodyBytes: Long?,
) {
    public companion object {
        /** GET of the path made of [segments], for example `of(listOf("openapi", "v3"))`. */
        public fun of(
            segments: List<String>,
            query: List<Pair<String, String>> = emptyList(),
            accept: String = "application/json",
            maxBodyBytes: Long? = null,
        ): RawGet = RawGet(ResourcePaths.raw(checkRead(segments)), query, checkAccept(accept), checkMaxBodyBytes(maxBodyBytes))

        /** GET of an object or one of its subresources, for example the `log` of a pod. */
        public fun of(
            ref: ObjectRef,
            query: List<Pair<String, String>> = emptyList(),
            accept: String = "*/*",
            maxBodyBytes: Long? = null,
        ): RawGet = RawGet(
            ResourcePaths.item(ref).also { checkRead(it.split('/')) },
            query,
            checkAccept(accept),
            checkMaxBodyBytes(maxBodyBytes),
        )

        private fun checkMaxBodyBytes(maxBodyBytes: Long?): Long? {
            require(maxBodyBytes == null || maxBodyBytes in 1..KubeLimits.MAX_BODY_BYTES) {
                "maxBodyBytes must be from 1 to ${KubeLimits.MAX_BODY_BYTES}"
            }
            return maxBodyBytes
        }

        /** The segments of a path that are never read with a GET of this client. */
        private fun checkRead(segments: List<String>): List<String> {
            val refused = segments.firstOrNull { it in NOT_READ_SUBRESOURCES }
            require(refused == null) { "A raw GET does not reach $refused" }
            return segments
        }

        private fun checkAccept(accept: String): String {
            if (accept.isEmpty() || accept.any { it.code < 0x20 || it.code > 0x7E }) {
                throw InvalidPathException(PathComponent.SEGMENT, "Accept must be printable ASCII", accept)
            }
            return accept
        }
    }

    override fun toString(): String = "RawGet($path)"
}

/**
 * The answer to a [RawGet] or a [ServiceProxyGet]: status, content type and body, bounded by the body size limit. Two
 * answers are equal only when they are the same instance; compare the bytes with `contentEquals`.
 */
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
public class KubeClientConfig(
    /** Timeouts, retries, limits, user agent, gzip. */
    public val transport: TransportConfig = TransportConfig(),
    /**
     * Field manager of the create, update and patch calls whose [WriteOptions.fieldManager] is null. Not used for a
     * server-side apply, which names its own ([ApplyOptions.fieldManager]). A name the server would refuse fails the
     * write before its request.
     */
    public val defaultFieldManager: String? = null,
    /** Shortest interval between two discovery refreshes triggered by a lookup miss. */
    public val discoveryRefreshOnMissInterval: Duration = 30.seconds,
) {
    init {
        require(!discoveryRefreshOnMissInterval.isNegative()) { "interval must not be negative" }
    }

    override fun equals(other: Any?): Boolean = other is KubeClientConfig &&
        other.transport == transport &&
        other.defaultFieldManager == defaultFieldManager &&
        other.discoveryRefreshOnMissInterval == discoveryRefreshOnMissInterval

    override fun hashCode(): Int {
        var result = transport.hashCode()
        result = 31 * result + defaultFieldManager.hashCode()
        result = 31 * result + discoveryRefreshOnMissInterval.hashCode()
        return result
    }

    override fun toString(): String = "KubeClientConfig(transport=$transport, defaultFieldManager=$defaultFieldManager, " +
        "discoveryRefreshOnMissInterval=$discoveryRefreshOnMissInterval)"
}

/** The self-subject reviews of [KubeClient.review]: questions about the caller that the API server stores nothing of. */
public enum class ReviewResource(
    /** API group. */
    public val group: String,
    /** API version. */
    public val version: String,
    /** Plural resource name, the last segment of the path. */
    public val resource: String,
) {
    /** "May I": `authorization.k8s.io/v1` `selfsubjectaccessreviews`, for one verb on one resource. */
    SELF_SUBJECT_ACCESS_REVIEWS("authorization.k8s.io", "v1", "selfsubjectaccessreviews"),

    /** "What may I": `authorization.k8s.io/v1` `selfsubjectrulesreviews`, the rules in one namespace. */
    SELF_SUBJECT_RULES_REVIEWS("authorization.k8s.io", "v1", "selfsubjectrulesreviews"),

    /** "Who am I": `authentication.k8s.io/v1` `selfsubjectreviews`, the user and groups the server sees. */
    SELF_SUBJECT_REVIEWS("authentication.k8s.io", "v1", "selfsubjectreviews"),
}

/**
 * The dynamic client for one cluster.
 *
 * Guarantees every implementation gives, and which the conformance tests check:
 * - Errors: every failure is a [KubeException] (`Api` with the HTTP status from the status line, `Unauthenticated`,
 *   `Transport`, `Decode`, and for a write or an upgrade `NotSent`), except four. [InvalidPathException] and
 *   [IllegalArgumentException] refuse a reference or options before any request, at the call or when the reference is
 *   built. [KubeClientClosedException] and [KubeFenceRefusedException] are described under [close] and the fence below.
 *   The cancellation of the caller is passed on as it is, never wrapped or swallowed; a cancellation that is not the
 *   caller's, because the engine gave the request up, is a `Transport` failure.
 * - Threads: a client is safe to use from any number of coroutines at once. The calls suspend and never block a thread
 *   on the network, but they are not main-safe: decoding an answer is CPU work, a few hundred milliseconds for a large
 *   list on a phone. Call them, and collect the flows, on `Dispatchers.Default`.
 * - Credentials: attached to every request; on 401 the client calls `CredentialSource.onUnauthorized` once and
 *   retries once, never loops (see `CredentialExecutor`). Never sent over `http://`. Redirects are never followed.
 * - Timeouts: connect, read and request timeouts of [KubeClientConfig.transport] apply to every call except
 *   watches, which use the watch idle timeout instead, and [logs], which have no request timeout: a log without
 *   follow keeps the read timeout between bytes, a followed log only the connect timeout.
 * - Retries: single requests are retried by `RetryPolicy` (connect failures and 429 for every method,
 *   other transient failures for GET only). Watches and logs are retried only when the connection broke before
 *   any answer arrived, never after their answer started.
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
 *   applied before objects are built. [list], [listTable], [getRaw] and [serviceProxyGet] take a smaller limit per call
 *   ([ListOptions.maxBodyBytes], [RawGet.maxBodyBytes], [ServiceProxyGet.maxBodyBytes]).
 * - Lists use [KubeLimits.DEFAULT_PAGE_LIMIT] per page unless the options say otherwise.
 * - Reads only: every call is a `GET`, except [review], a `POST` the server stores nothing of. Only
 *   [serviceProxyGet] reaches past the API server, to a workload behind a Service, and only with a GET. The writes (create,
 *   update, patch, delete, exec, port-forward) are on the client's writer, [writer], which needs kube-kmp-writes and
 *   asks the caller's `SendCheck` before each attempt; it goes through this client, its credentials and its TLS
 *   settings. The guarantees hold for it too, but a write is never sent again after an answer: no retry on 429 or 401.
 * - Write errors are data on [KubeException.Api]: `isInvalid` with `causes` per field (422), `isFieldManagerConflict`
 *   with `fieldManagerConflicts` per field and owner (409 of a server-side apply), `isConflict` without them for a
 *   stale resource version or a failed delete precondition, `isAlreadyExists` on create.
 * - [close] releases the client's resources. Calls after it fail with [KubeClientClosedException], `maybeSent`
 *   false: nothing was sent. A call the close cuts short fails with it too, `maybeSent` true when the call had handed
 *   a request to the engine: for a write the outcome is unknown, read before you repeat it.
 * - On the OkHttp engines a request leaves only through kube-kmp's fence (a read, or a write of the writer with its
 *   gate). A call whose request the fence refuses fails with [KubeFenceRefusedException], never a [KubeException]:
 *   nothing was sent, the cause is a bug in kube-kmp, and nothing tries it again.
 * - Both are [IllegalStateException]s. Catch the two types
 *   to tell a bug of the library (fence), nothing sent (closed before) and an unknown outcome (closed during) apart.
 *
 * Only kube-kmp implements this interface ([KubeClientImplementation]): new members come in minor releases. Tests use
 * `FakeKubeClient` of kube-kmp-testing; a wrapper delegates with `by` and opts in. A wrapper covers the reads only:
 * [writer] throws [IllegalArgumentException] on it, so take the writer from the wrapped client.
 */
@SubclassOptInRequired(KubeClientImplementation::class)
public interface KubeClient : AutoCloseable {
    /** The discovery index, cached; refreshed when [DiscoveryCache] decides. */
    public suspend fun discovery(): DiscoveryIndex

    /** `/version` of the server. */
    public suspend fun serverVersion(): ServerVersion

    /**
     * One object or subresource (for example `status` or `scale`). A subresource `exec`, `attach`, `portforward` or
     * `proxy` reaches into a pod or a node and is refused with [IllegalArgumentException] before any request.
     */
    public suspend fun get(target: ObjectRef, options: GetOptions = GetOptions()): KubeObject

    /**
     * One page of a collection, by default at most 500 objects ([KubeLimits.DEFAULT_PAGE_LIMIT]). More follow when
     * [KubeList.continueToken] is not null: use [listAll] for all pages, or [ListOptions.nextPage] for the next.
     * [ListOptions.maxBodyBytes] bounds the page.
     */
    public suspend fun list(target: CollectionRef, options: ListOptions = ListOptions()): KubeList

    /**
     * One page as the server-side Table that `kubectl get` prints. Servers that do not render Tables answer
     * with a plain list, which becomes a synthesized table with [KubeTable.serverRendered] false.
     * [ListOptions.maxBodyBytes] bounds the page. A page has at most 500 rows by default; more follow when
     * [KubeTable.continueToken] is not null, read with [ListOptions.nextPage].
     *
     * [table] says how much of each object a row carries, by default its metadata only ([IncludeObject.METADATA]), as for
     * [watchTable]. With [IncludeObject.OBJECT] the objects arrive whole here and are not slimmed.
     */
    public suspend fun listTable(
        target: CollectionRef,
        options: ListOptions = ListOptions(),
        table: TableOptions = TableOptions(),
    ): KubeTable

    /** A cold flow of watch events. See the class documentation for completion and failure. */
    public fun watch(target: CollectionRef, options: WatchOptions = WatchOptions()): Flow<WatchEvent<KubeObject>>

    /**
     * A cold flow of Table watch events, `kubectl get -w` style. Columns are carried forward from the first event.
     *
     * [table] says how much of each object a row carries, by default its metadata only, the same as [listTable]: a list
     * and the watch that continues it give rows of one kind. With [IncludeObject.OBJECT] the row objects are slimmed on
     * receipt (`KubeObject.slimmed`); those of [listTable] are not.
     */
    public fun watchTable(
        target: CollectionRef,
        options: WatchOptions = WatchOptions(),
        table: TableOptions = TableOptions(),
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
     * `\n` is emitted when the stream ends. The server is always asked for timestamps, whatever
     * [LogOptions.timestamps] says: with it, the kubelet's prefix becomes [LogLine.timestamp]; without, the prefix is
     * dropped and the lines are the ones the server sends without timestamps. Lines longer than
     * `TransportLimits.maxLogLineBytes` are cut and flagged [LogLine.truncated]. The text is untrusted cluster
     * content, passed on unchanged including ANSI escapes and other control characters: callers escape it for
     * display. Without timestamps two answers differ from what the server sends without them: a last line that is
     * only `\r` is no line, and a line the kubelet left without prefix (the rest of a partial record whose start
     * `since` skipped) loses a beginning that reads like a timestamp and a space.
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
     * breaks mid-stream, after the lines before it were emitted. No exception carries log content.
     *
     * The kubelet's error inside a 200: when the container runtime cannot report on the container after the kubelet
     * has started its answer, the kubelet sends `unable to retrieve container logs for <runtime>://<id>` as the
     * whole answer, without timestamp and without line break. The flow then fails with [KubeException.Api], code 400
     * (the code the kubelet meant to send) and that message, whose [logUnavailableReason] is
     * [LogUnavailableReason.LOG_NOT_RETRIEVABLE], before any line, as every error. Only that exact answer counts: a
     * lowercase runtime name and a lowercase hex ID, nothing before it, nothing after it. The same text after lines
     * or with a timestamp is the container's and a line. "previous" of a crash-looping container answers so after
     * each crash for as long as the back-off, at most about 85 seconds, while "previous" names an instance that is
     * already removed. So the previous log is either the whole log or this failure. With
     * `TransportLimits.maxLogLineBytes` below about 110 bytes the error is longer than the limit and arrives cut, as
     * an ordinary truncated line.
     *
     * Other kubelet failures after the answer started are not typed: the kubelet writes them the same way (for
     * example `failed to try resolving symlinks in path ...` when the log file is gone, or a runtime error while a
     * followed container is checked), and they arrive as a last line without timestamp: [LogLine.timestamp] is null
     * with [LogOptions.timestamps].
     */
    public fun logs(pod: ObjectRef, options: LogOptions = LogOptions()): Flow<LogLine>

    /**
     * Asks the API server one of the questions it answers without storing anything: may I ([ReviewResource]
     * `SELF_SUBJECT_ACCESS_REVIEWS`), what may I (`SELF_SUBJECT_RULES_REVIEWS`), who am I (`SELF_SUBJECT_REVIEWS`).
     * [body] is the review object to send, with `apiVersion`, `kind` and `spec`; the answer is that object with the
     * server's `status`. A `POST` to the review's collection, the only `POST` a [KubeClient] sends: the server keeps
     * nothing of it, so it is a read, and no `SendCheck` is asked.
     *
     * The errors are those of every call; a server without the API answers 404.
     */
    public suspend fun review(resource: ReviewResource, body: KubeObject): KubeObject

    /** A raw GET, bounded by [RawGet.maxBodyBytes] when set. Errors are thrown like for every other call. */
    public suspend fun getRaw(request: RawGet): RawResponse

    /**
     * A GET through the API server's proxy of a Service ([ServiceProxyGet]): the one read of this client that reaches
     * a workload, for example the HTTP API of a Prometheus. Needs `get` on `services/proxy`. The API server
     * authenticates the call, removes the credentials and forwards the GET to one ready endpoint of the Service.
     *
     * The answer is the workload's, untrusted, and bounded by [ServiceProxyGet.maxBodyBytes]: a larger body fails with
     * `ResponseTooLarge` (`KubeException.Transport`). [RawResponse.status] is a 2xx. Every other answer fails with
     * [KubeException.Api], the workload's own error codes included; [serviceProxyFailure] tells the API server's
     * (Service or port not found, no ready endpoint, endpoint unreachable). A redirect is refused, as everywhere. A
     * 401 is final and never renews the credentials, also when it reads as the API server's refusal of them: the
     * workload can send that same answer through the proxy. The next call that is no proxy read renews them if needed.
     *
     * Retries: only an attempt that the engine proves never left (its connect failed) is tried again; an answer, a
     * timeout or a lost connection is the result, since the workload may have worked on the request. Timeouts:
     * [ServiceProxyGet.timeout] for the whole request and for silence on it, or the client's request and read timeouts.
     *
     * The response headers are the workload's too: a `Warning` header is not reported as a warning of the API server,
     * and the request log names only a few harmless headers of the answer.
     */
    public suspend fun serviceProxyGet(request: ServiceProxyGet): RawResponse

    /** Releases connections and caches of this client. */
    override fun close()
}

/**
 * All pages of a list, following continue tokens. If a continue token expires (410) the list starts over,
 * at most [maxRestarts] times, because a consistent result needs one snapshot.
 *
 * Everything is held in memory, and no limit applies to the number of pages: only each page is bounded, by the body
 * limit. For a collection of unknown size read page by page with [KubeClient.list]. A server that answers with the
 * continue token it was just asked for would never end the list; that fails with [KubeException.Decode].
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
                if (page.continueToken == token) throw KubeException.Decode("The server sent the same continue token again")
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
