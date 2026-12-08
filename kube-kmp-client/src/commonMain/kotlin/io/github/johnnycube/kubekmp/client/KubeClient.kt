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
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.execFailureReason
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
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

/**
 * The patch flavours of the API server, each with its own content type.
 *
 * `toString` of a patch names its kind and the length of its body, never the body: a patch of a Secret would
 * otherwise reach logs and crash reports.
 */
public sealed interface Patch {
    /** `Content-Type` of the request. */
    public val contentType: String

    /** The patch document. */
    public val body: String

    /** RFC 6902 operations. */
    public data class Json(override val body: String) : Patch {
        override val contentType: String get() = "application/json-patch+json"

        override fun toString(): String = "Patch.Json(body=${body.length} chars)"
    }

    /** RFC 7386. Works on every resource, including custom resources. */
    public data class Merge(override val body: String) : Patch {
        override val contentType: String get() = "application/merge-patch+json"

        override fun toString(): String = "Patch.Merge(body=${body.length} chars)"
    }

    /** List-aware merge. Built-in kinds only. Custom resources reject it. */
    public data class StrategicMerge(override val body: String) : Patch {
        override val contentType: String get() = "application/strategic-merge-patch+json"

        override fun toString(): String = "Patch.StrategicMerge(body=${body.length} chars)"
    }

    /**
     * Server-side apply: [body] is the apply configuration, the fields this client wants to own, with the values
     * it wants them to have. The server merges it into the object, creates the object when it does not exist, and
     * records the fields under [fieldManager] in `metadata.managedFields`.
     *
     * - [fieldManager] is required: it names this client as an owner, and a later apply under the same name updates
     *   and removes exactly the fields the earlier one set. See [ApplyOptions.fieldManager] for what a name may be.
     * - A field that another manager owns with a different value fails the apply with a 409 whose
     *   [KubeException.Api.fieldManagerConflicts] name each field and owner. [force] takes those fields over instead.
     *   Setting a field to the value it already has never conflicts; the field is then owned by both.
     * - An apply removes only what the same manager applied before and now leaves out. A field of another manager
     *   that the configuration leaves out stays, and the apply succeeds: an apply cannot delete a field its manager
     *   does not own. To remove such a field, use [Json], [Merge] or [KubeClient.update].
     * - Every owner counts, whatever it wrote with. An object made with `kubectl create`, or by an update of any
     *   client, belongs to that manager field by field, so changing one of its values is a conflict every time: for
     *   an edit of an object this manager did not create, [force] is the ordinary path, not the exception.
     * - The manager comes to own every field of the configuration, the unchanged ones too. When the whole live
     *   object is the configuration, this manager co-owns all of it afterwards, and a field that its first owner
     *   later stops applying is no longer removed, because this manager still holds it. This follows from the rules
     *   of server-side apply; send only the fields that are meant to be owned where that matters.
     * - RBAC: an apply needs the `patch` verb, and the `create` verb as well when the object does not exist yet.
     * - The target may be a subresource. `status` takes a configuration of the kind itself with only `status` set;
     *   `scale` takes an `autoscaling/v1` `Scale` (`{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":..},
     *   "spec":{"replicas":..}}`). The object must exist then.
     * - The configuration needs `apiVersion`, `kind` and the `metadata.name` of the target, and must not carry
     *   `metadata.managedFields` (400). A `metadata.resourceVersion` in it makes the apply fail with a plain conflict
     *   when the object has changed since.
     *
     * The media type is `application/apply-patch+yaml`, the one every supported server reads. [body] may be YAML or
     * JSON, since JSON is YAML. [of] sends JSON: see there for why.
     */
    public data class Apply(
        override val body: String,
        /** Name of this client in `managedFields`. */
        val fieldManager: String,
        /** Take over fields that other managers own instead of failing with a conflict. */
        val force: Boolean = false,
    ) : Patch {
        init {
            requireFieldManager(fieldManager)
        }

        override val contentType: String get() = "application/apply-patch+yaml"

        override fun toString(): String = "Patch.Apply(body=${body.length} chars, fieldManager=$fieldManager, force=$force)"

        public companion object {
            /**
             * The apply of [configuration] as it is, sent as JSON.
             *
             * JSON, not YAML, because the tree the caller validated and diffed is then exactly what the server
             * reads: the server's YAML parser has its own rules for unquoted scalars (`no`, `0777`, `1e3`), and a
             * round trip through YAML text could change a value on the way. JSON is valid YAML, so the media type
             * stays `application/apply-patch+yaml`. A caller that holds YAML text decodes it with `KubeYaml` first.
             *
             * `metadata.managedFields` is left out, because the server refuses a configuration that carries it;
             * nothing else is changed. An object read from the cluster can therefore be edited and applied: fields
             * left as they are do not conflict, they become shared with their owner.
             *
             * A [KubeObject.truncated] configuration is refused with [IllegalArgumentException]: parts of it were
             * cut when it was read, and applying it would put the placeholders into the object.
             */
            public fun of(configuration: KubeObject, fieldManager: String, force: Boolean = false): Apply {
                requireComplete(configuration)
                return Apply(withoutManagedFields(configuration.raw).toString(), fieldManager, force)
            }

            private fun withoutManagedFields(raw: JsonObject): JsonObject {
                val metadata = raw["metadata"] as? JsonObject ?: return raw
                if (!metadata.containsKey("managedFields")) return raw
                return JsonObject(raw + ("metadata" to JsonObject(metadata - "managedFields")))
            }
        }
    }
}

/**
 * The answer to a delete. Which of the two shapes arrives depends on the resource and on the options, not on
 * whether the object is gone. A dry run answers in the shape of the delete it stands for, and changes nothing.
 */
public sealed interface DeleteResult {
    /** The server answered with a `Status`: the object is gone. The details of [status] name the object and its uid. */
    public data class Deleted(val status: KubeStatus) : DeleteResult

    /**
     * The server answered with the object. That alone does not say whether it still exists. Observed on Kubernetes
     * 1.37:
     *
     * - A Service or a ServiceAccount comes back as it was, without `metadata.deletionTimestamp`, and is gone.
     * - A Pod comes back with `deletionTimestamp` and `deletionGracePeriodSeconds`. With a grace period of 0 it is
     *   gone; otherwise it is terminating until the kubelet is done. A Pod that was never bound to a node gets a
     *   grace period of 0 whatever the delete asked for.
     * - An object with finalizers comes back with `deletionTimestamp`, a grace period of 0 and its `finalizers`, and
     *   stays until they are removed. Foreground and orphan deletion work through such finalizers
     *   (`foregroundDeletion`, `orphan`), also the orphaning a Job gets when no propagation policy is given.
     * - A Namespace comes back with `deletionTimestamp`, without a grace period and without finalizers in its
     *   metadata. It has `spec.finalizers` (`kubernetes`) and `status.phase: Terminating`, and stays until its
     *   contents are gone, which takes seconds at best.
     *
     * [stillExists] reads these signs.
     */
    public data class Object(val obj: KubeObject) : DeleteResult {
        /**
         * Whether the answer shows an object that the server still held when it answered. False only when the answer
         * leaves no doubt: [obj] has no `deletionTimestamp`, which a server sets on everything it keeps, or it has
         * one together with a `deletionGracePeriodSeconds` of 0 and no finalizers, neither in its metadata nor in
         * its `spec`. True in every other case, so also when the answer does not say: a deletion timestamp without
         * a grace period, as a Namespace has, counts as still there.
         *
         * This is a reading of one answer, not knowledge about the cluster, and it is the best one the answer allows:
         * an API that is not built like the built-in ones may answer otherwise, and the object may go a moment after
         * a `true`. Use it for what to show right after the delete. The authority is the watch, or a `get` that ends
         * in a 404. After a dry run it says what the real delete would leave.
         *
         * Not the same as [KubeObject.isTerminating] of [obj], which only says that a deletion was asked for: that
         * is true for a Pod deleted with a grace period of 0, which is gone.
         *
         * Pure: it reads [obj], it does not ask the server.
         */
        public val stillExists: Boolean
            get() {
                if (obj.deletionTimestamp == null) return false
                val grace = obj.long("metadata", "deletionGracePeriodSeconds") ?: return true
                return grace > 0L || obj.finalizers.isNotEmpty() || !obj.arrayAt("spec", "finalizers").isNullOrEmpty()
            }
    }
}

/** The answer to a delete collection. */
public sealed interface DeleteCollectionResult {
    /**
     * The server listed the objects it deleted; with dry run, the objects it would delete. An empty list means that
     * nothing matched. This is what a Kubernetes 1.37 server answers for its built-in resources, also when nothing
     * matched. Objects with finalizers are listed too and stay, terminating, as after a single delete.
     */
    public data class Objects(
        /** The deleted objects, as the server listed them. Their number is what a confirmation of a bulk delete shows. */
        val items: List<KubeObject>,
        /** The resource version of the list. */
        val resourceVersion: String? = null,
    ) : DeleteCollectionResult

    /**
     * The server answered without a list: with a `Status`, kept in [status], with nothing, or with something that is
     * not a list. The request succeeded, so a delete has happened and a dry run has changed nothing, but which
     * objects it took, or would take, is not known; list again to see what is there. No built-in resource of a 1.37
     * server answers this way; an aggregated API may.
     */
    public data class Unlisted(val status: KubeStatus? = null) : DeleteCollectionResult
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
 *   applied before objects are built.
 * - Lists use [KubeLimits.DEFAULT_PAGE_LIMIT] per page unless the options say otherwise.
 * - Writes: [create], [update], [patch] and [delete] return what the server answered, so a dry run
 *   (`WriteOptions.dryRun`, `DeleteOptions.dryRun`, sent as `dryRun=All`) gives the object to compare with the live
 *   one. A dry run passes admission and validation and reports the same errors as the real call, and persists
 *   nothing. A write is sent at most once per attempt, and a new attempt follows only a failure to connect, a 401
 *   (once, see Credentials) or a 429, each before the server applied anything. When the connection breaks after a
 *   write was sent, the call fails with `TransportFailure.ConnectionLost` and the write is not sent again: the server
 *   may or may not have applied it, so read the object before you repeat it.
 * - Write errors are data on [KubeException.Api]: `isInvalid` with `causes` per field (422), `isFieldManagerConflict`
 *   with `fieldManagerConflicts` per field and owner (409 of a server-side apply), `isConflict` without them for a
 *   stale resource version or a failed delete precondition, `isAlreadyExists` on create.
 * - Exec: [exec] is one WebSocket per call, open while its block runs, never retried after the upgrade. See
 *   [ExecSession] for its backpressure and errors.
 * - Port-forward: [portForward] is one WebSocket and one TCP connection in the pod per call, open while its block
 *   runs, never retried after the upgrade. See [PortForwardConnection].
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
     * Runs a command in a container of [pod] and hands the open session to [block]:
     * `GET /api/v1/namespaces/{ns}/pods/{name}/exec`, upgraded to a WebSocket with `v5.channel.k8s.io` or, from an
     * older server, `v4.channel.k8s.io` (see [ExecOptions.protocols]). Returns what [block] returns.
     *
     * [pod] must be the pod itself, as for [logs]; anything else throws [InvalidPathException] before any I/O. The
     * upgrade uses the connection's credentials, TLS settings and engine, exactly as every other call: a 401 leads to
     * one `onUnauthorized` and one retry, redirects are refused, nothing is retried otherwise.
     *
     * The session lives while [block] runs: when it returns, throws or is cancelled, the connection is closed, and a
     * command still running loses its input and output. [block] typically writes input, collects
     * [ExecSession.output] and waits with [ExecSession.awaitExit]; for a command without interaction
     * [execAndCollect] does that. See [ExecSession] for backpressure and for what each call does after the end.
     *
     * Errors before [block] runs, thrown by this call: [KubeException.Api] when the server refused the upgrade
     * (403 without `get` on `pods/exec`, and from Kubernetes 1.35 also `create`, 404 for a missing pod, 400 for a missing or unknown container or a pod
     * without node, 500 `container not found ("c")` from the kubelet for a container that does not run),
     * [KubeException.Transport] with [TransportFailure.Protocol] when the server accepts none of the offered
     * subprotocols, the usual `Unauthenticated` and `Transport` failures. Errors after the upgrade come from
     * [ExecSession.awaitExit], for example a command that cannot start (500 from the container runtime).
     * [execFailureReason] names the known cases. No exception carries output of the command.
     */
    public suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R

    /**
     * Opens one TCP connection to a port of [pod] and hands it to [block]:
     * `GET /api/v1/namespaces/{ns}/pods/{name}/portforward?ports={port}`, upgraded to a WebSocket with
     * `v4.channel.k8s.io`. Returns what [block] returns. For a local port that forwards every connection, see
     * `forwardLocalPort` (JVM and Android).
     *
     * One call is one connection: the protocol carries one connection per port and WebSocket, so a caller that needs
     * several opens several. [pod] must be the pod itself, as for [logs]; anything else throws [InvalidPathException]
     * before any I/O. The upgrade uses the connection's credentials, TLS settings and engine, exactly as [exec]: a 401
     * leads to one `onUnauthorized` and one retry, redirects are refused, nothing is retried otherwise.
     *
     * The connection lives while [block] runs: when it returns, throws or is cancelled, the WebSocket is closed, and
     * the kubelet closes the connection in the pod. See [PortForwardConnection] for backpressure and the end of the
     * stream.
     *
     * Errors before [block] runs, thrown by this call: [KubeException.Api] when the server refused the upgrade (403
     * without `get` on `pods/portforward`, and from Kubernetes 1.35 also `create`; 404 for a missing pod; 400 for a pod
     * without node; 500 `pod not found ("p_ns")` from the kubelet for a pod that ended), [KubeException.Transport]
     * with [TransportFailure.Protocol] when the server does not accept `v4.channel.k8s.io`, the usual
     * `Unauthenticated` and `Transport` failures. A port nobody listens on is reported after the upgrade, by
     * [PortForwardConnection.read]. [portForwardFailureReason] names the known cases.
     */
    public suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R

    /**
     * Creates [obj] in [target], which must be one namespace or cluster scope, never all namespaces. Returns the
     * object as stored; with dry run, as it would be stored, with a uid but without resource version.
     *
     * A [KubeObject.truncated] object is refused with [IllegalArgumentException] before any request, here and in
     * [update]: it is incomplete, and writing it would delete what was cut when it was read.
     */
    public suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions = CreateOptions()): KubeObject

    /**
     * Replaces the object or the subresource of [target] (PUT). Fails with [KubeException.Api.isConflict] when
     * `metadata.resourceVersion` of [obj] is stale. Returns the object as stored, or as it would be with dry run.
     */
    public suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions = UpdateOptions()): KubeObject

    /**
     * Patches the object or the subresource of [target] and returns the patched object, or what it would be with
     * dry run. [Patch.Apply] is server-side apply, see there and [serverSideApply].
     */
    public suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions = PatchOptions()): KubeObject

    /**
     * Deletes one object. [DeleteOptions] carry grace period, propagation policy, preconditions and dry run. Pass a
     * [DeleteOptions.propagationPolicy]: without one, what happens to dependents depends on the resource.
     *
     * The answer is a `Status` or the object, see [DeleteResult]; an answer with the object does not mean that the
     * object still exists.
     */
    public suspend fun delete(target: ObjectRef, options: DeleteOptions = DeleteOptions()): DeleteResult

    /**
     * Deletes every object of [target] that matches the selectors of [list]. [target] must not be all namespaces.
     *
     * [ListOptions.limit] and [ListOptions.continueToken] are never sent, whatever [list] holds: a server that gets
     * a page size with a delete deletes that one page and stops, and a bulk delete would silently end after the
     * first 500 objects. One call deletes every match.
     *
     * Returns the objects the server reports as deleted, in one answer bounded by the body limit; with dry run,
     * the objects that would be deleted, which is the preview and the count of a bulk delete. See
     * [DeleteCollectionResult] for a server that does not list them. An answer over the body limit fails with
     * `ResponseTooLarge` after the delete has happened: the error is about the answer, the objects are gone.
     */
    public suspend fun deleteCollection(
        target: CollectionRef,
        list: ListOptions = ListOptions(limit = null),
        options: DeleteOptions = DeleteOptions(),
    ): DeleteCollectionResult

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
