package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.DiscoveryIndex
import io.github.johnnycube.kubekmp.client.GetOptions
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientImplementation
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.KubeRequests
import io.github.johnnycube.kubekmp.client.KubeWriterProvider
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LogLine
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.LogUnavailableReason
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.RequestSpec
import io.github.johnnycube.kubekmp.client.ReviewResource
import io.github.johnnycube.kubekmp.client.ServerVersion
import io.github.johnnycube.kubekmp.client.ServiceProxyGet
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WatchOpenListener
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.logUnavailableReason
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.FieldManagerConflictCauses
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.KubeWarnings
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.Scope
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.StatusCauseReasons
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.StatusReasons
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.ExecSessions
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.PortForwardSessions
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/** The verbs of [KubeClient] and its [KubeWriter], for scripting failures and reading [FakeKubeClient.calls]. */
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

    /** [KubeWriter.create]. */
    CREATE,

    /** [KubeWriter.update]. */
    UPDATE,

    /** [KubeWriter.patch]. */
    PATCH,

    /** [KubeWriter.delete]. */
    DELETE,

    /** [KubeWriter.deleteCollection]. */
    DELETE_COLLECTION,

    /** [KubeClient.getRaw]. */
    GET_RAW,

    /** [KubeClient.review]. */
    REVIEW,

    /** [KubeClient.logs]. */
    LOGS,

    /** [KubeWriter.exec]. */
    EXEC,

    /** [KubeWriter.portForward]. */
    PORT_FORWARD,

    /** [KubeClient.serviceProxyGet]. */
    SERVICE_PROXY_GET,
}

/**
 * One recorded call: the verb, the request path with query as the real client would send it, the options object,
 * and for writes what the real client would put on the wire.
 *
 * `toString` names the length of [body], not the body: a failed assertion that prints the recorded calls must not
 * print the Secret a test wrote.
 */
public class FakeCall(
    /** Verb. */
    public val verb: Verb,
    /** Path and query, as built by the library's request builder. */
    public val path: String,
    /** The options object of the call, or null. */
    public val options: Any? = null,
    /**
     * The request body of a write: the object of a create or update, the document of a patch (the configuration of a
     * server-side apply), the `DeleteOptions` of a delete. Null for reads.
     */
    public val body: String? = null,
    /** `Content-Type` of [body], which tells the patch types apart. Null for reads. */
    public val contentType: String? = null,
) {
    override fun toString(): String {
        val sent = body?.let { ", body=${it.length} chars, contentType=$contentType" }.orEmpty()
        return "FakeCall(verb=$verb, path=$path, options=$options$sent)"
    }

    override fun equals(other: Any?): Boolean = other is FakeCall &&
        other.verb == verb &&
        other.path == path &&
        other.options == options &&
        other.body == body &&
        other.contentType == contentType

    override fun hashCode(): Int {
        var result = verb.hashCode()
        result = 31 * result + path.hashCode()
        result = 31 * result + options.hashCode()
        result = 31 * result + body.hashCode()
        result = 31 * result + contentType.hashCode()
        return result
    }
}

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
 * One log stream a [FakeKubeClient] opened for [KubeClient.logs]. The test feeds it with [send], ends it normally with
 * [close] (the container stopped, or a log without follow reached its end), or ends it with [fail]: a broken
 * connection, or the one error that arrives inside a started answer, the kubelet's
 * [FakeLogErrors.logNotRetrievable].
 *
 * Lines are delivered as sent, except that their timestamp is dropped when [options] did not ask for timestamps.
 */
public class FakeLogStream internal constructor(
    /** The pod whose log was asked for. */
    public val pod: ObjectRef,
    /** Options of the call: container, follow, previous, tail, since, timestamps, limit. */
    public val options: LogOptions,
) {
    internal val channel = Channel<Any>(Channel.UNLIMITED)

    /** True until the collector stopped or the stream was ended. */
    public var isActive: Boolean = true
        internal set

    /** Delivers [line] to the collector. */
    public suspend fun send(line: LogLine) {
        channel.send(FakeWatch.Holder(line))
    }

    /** Delivers a line of [text] without timestamp. */
    public suspend fun send(text: String) {
        send(LogLine(text))
    }

    /**
     * Ends the flow with [error], for example `KubeException.Transport(TransportFailure.ConnectionLost)`, or
     * [FakeLogErrors.logNotRetrievable] for the kubelet's error at the end of a started answer.
     */
    public suspend fun fail(error: Throwable) {
        channel.send(error)
    }

    /** Ends the flow normally. */
    public fun close() {
        channel.close()
    }

    override fun toString(): String = "FakeLogStream(${pod.key}, $options)"
}

/**
 * The errors the API server answers when there is no log to stream, with the server's own messages, so that
 * `KubeException.Api.logUnavailableReason` classifies them as it classifies the real ones. Script them with
 * [FakeKubeClient.failLogs] or [FakeKubeClient.failNext].
 */
public object FakeLogErrors {
    /** 400: the container has not started; [reason] is the waiting reason, for example `PodInitializing`. */
    public fun containerNotStarted(pod: String, container: String, reason: String = "ContainerCreating"): KubeException.Api =
        badRequest("container \"$container\" in pod \"$pod\" is waiting to start: $reason")

    /** 400: `previous` was asked for, but the container never terminated before. */
    public fun noPreviousContainer(pod: String, container: String): KubeException.Api =
        badRequest("previous terminated container \"$container\" in pod \"$pod\" not found")

    /** 400: the pod has several [containers] and the call named none. */
    public fun containerNameRequired(pod: String, containers: List<String>): KubeException.Api =
        badRequest("a container name must be specified for pod $pod, choose one of: [${containers.joinToString(" ")}]")

    /** 400: the pod has no container named [container]. */
    public fun unknownContainer(pod: String, container: String): KubeException.Api =
        badRequest("container $container is not valid for pod $pod")

    /**
     * The kubelet's failure when the container runtime no longer knows the container [containerId] names, for example
     * `previous` of a crash-looping container during its back-off. The client reads it from a 200 answer that is
     * nothing but its text and fails with this 400. Script it with [FakeKubeClient.failLogs], or end a
     * [FakeLogStream] with it through [FakeLogStream.fail] before any line. After lines the kubelet never sends it;
     * the client reads the text as a line then, and so does the fake.
     */
    public fun logNotRetrievable(containerId: String = "containerd://$EXAMPLE_CONTAINER_ID"): KubeException.Api {
        require(CONTAINER_ID.matches(containerId)) { "containerId is <runtime>://<lowercase hex id>" }
        return badRequest("unable to retrieve container logs for $containerId")
    }

    /** 404: the pod does not exist. */
    public fun podNotFound(pod: String): KubeException.Api = KubeException.Api(
        KubeStatus(
            code = 404,
            status = "Failure",
            reason = "NotFound",
            message = "pods \"$pod\" not found",
            details = StatusDetails(name = pod, kind = "pods"),
        ),
    )

    private fun badRequest(message: String): KubeException.Api =
        KubeException.Api(KubeStatus(code = 400, status = "Failure", reason = "BadRequest", message = message))

    private val CONTAINER_ID = Regex("[a-z][a-z0-9.+-]{0,31}://[0-9a-f]{1,128}")
    private const val EXAMPLE_CONTAINER_ID = "5b1f0a3c9e8d7f6a4b2c1d0e9f8a7b6c5d4e3f2a1b0c9d8e7f6a5b4c3d2e1f0a"
}

/**
 * The errors the API server answers to writes, with the server's own wording and details, so that the typed
 * accessors of `KubeException.Api` (`fieldManagerConflicts`, `causes`, `isApplySchemaError`) read them as they read
 * the real ones. [FakeKubeClient] throws them by itself where it models the rule; script them with
 * [FakeKubeClient.failNext] for everything else.
 */
public object FakeWriteErrors {
    /**
     * 409 of a server-side apply: one cause per field and owner. Give each conflict its [FieldManagerConflict.field]
     * (for example `.spec.replicas`) and owner; the cause messages are written the way the server writes them.
     */
    public fun fieldManagerConflict(conflicts: List<FieldManagerConflict>): KubeException.Api {
        require(conflicts.isNotEmpty()) { "a conflict names at least one field" }
        val causes = conflicts.map { FieldManagerConflictCauses.write(it) }
        val message = if (causes.size == 1) {
            "Apply failed with 1 conflict: ${causes[0].message}: ${causes[0].field}"
        } else {
            val byOwner = causes.groupBy({ it.message.orEmpty() }, { it.field.orEmpty() }).entries
            "Apply failed with ${causes.size} conflicts: " + byOwner.joinToString("\n") { (owner, fields) ->
                owner.replaceFirst("conflict with", "conflicts with") + ":\n" + fields.joinToString("\n") { "- $it" }
            }
        }
        return KubeException.Api(
            KubeStatus(
                code = 409,
                status = "Failure",
                reason = StatusReasons.CONFLICT,
                message = message,
                details = StatusDetails(causes = causes),
            ),
        )
    }

    /**
     * 422: validation refused the object [kind] [name] of [group]. [causes] carry the field in the notation of
     * validation errors (`spec.replicas`, `spec.containers[0].name`), a reason from `StatusCauseReasons` and the text.
     */
    public fun invalid(kind: String, name: String, causes: List<StatusCause>, group: String = ""): KubeException.Api {
        val fields = causes.map { "${it.field}: ${it.message}" }
        val what = if (group.isEmpty()) kind else "$kind.$group"
        return KubeException.Api(
            KubeStatus(
                code = 422,
                status = "Failure",
                reason = StatusReasons.INVALID,
                message = "$what \"$name\" is invalid: " + (fields.singleOrNull() ?: fields.joinToString(", ", "[", "]")),
                details = StatusDetails(
                    name = name.takeIf { it.isNotEmpty() },
                    group = group.takeIf { it.isNotEmpty() },
                    kind = kind,
                    causes = causes,
                ),
            ),
        )
    }

    /** 409 of an update or apply with a stale `metadata.resourceVersion`: the object [name] of the plural [resource] has changed. */
    public fun modified(resource: String, name: String, group: String = ""): KubeException.Api {
        val what = if (group.isEmpty()) resource else "$resource.$group"
        return KubeException.Api(
            KubeStatus(
                code = 409,
                status = "Failure",
                reason = StatusReasons.CONFLICT,
                message = "Operation cannot be fulfilled on $what \"$name\": the object has been modified; " +
                    "please apply your changes to the latest version and try again",
                details = StatusDetails(name = name, group = group.takeIf { it.isNotEmpty() }, kind = resource),
            ),
        )
    }

    /**
     * 500 of a server-side apply whose [configuration] does not fit the schema of its kind. [detail] is what the
     * server says about the field, for example `.spec.bogus: field not declared in schema`.
     */
    public fun applySchemaError(configuration: KubeObject, detail: String): KubeException.Api {
        val key = listOfNotNull(configuration.namespace, configuration.name).joinToString("/")
        val type = "${configuration.apiVersion.orEmpty()}, Kind=${configuration.kind.orEmpty()}"
        return KubeException.Api(
            KubeStatus(code = 500, status = "Failure", message = "failed to create typed patch object ($key; $type): $detail"),
        )
    }
}

/**
 * A scriptable, in-memory [KubeClient] for tests of code that uses the library. Hand-written, no mocking.
 *
 * The test double kube-kmp supports: [KubeClient] is not for implementation outside the library
 * (`KubeClientImplementation`), and the fake gets each new member in the release that adds it. A test that needs to
 * change one answer wraps it, `object : KubeClient by fake { ... }`, with `@OptIn(KubeClientImplementation::class)`.
 *
 * What it does:
 * - Objects are kept per resource: seed them with [put]; writes change them. Every write bumps a global
 *   resource version counter, as the API server does. A write that changes nothing is none: it answers with the
 *   object as it is, resource version included. A dry run returns what the write would return and changes nothing,
 *   the counter included.
 * - An update checks the preconditions of its body as the server does: a `metadata.uid` other than the stored object's
 *   fails with a 409 first, then a stale `metadata.resourceVersion` with the 409 of [FakeWriteErrors.modified]; both are
 *   `isStaleConflict`. An apply configuration with a stale `metadata.resourceVersion` fails the same way, dry run
 *   included. A body without them overwrites whatever is stored.
 * - Field managers: every write records who owns which field and writes `metadata.managedFields` in the server's
 *   `FieldsV1` form. A server-side apply creates a missing object, updates and removes the fields its manager
 *   applied before, and fails with the server's 409 and one `FieldManagerConflict` cause per field and owner when
 *   it changes a field another manager owns, unless it forces. A create, update or other patch takes the fields it
 *   changes, under `WriteOptions.fieldManager`, else the `defaultFieldManager` the fake was made with, else
 *   [DEFAULT_FIELD_MANAGER]. Seeded objects keep the owners their
 *   `managedFields` name.
 * - An apply configuration must name the group and version of its target and, when the object exists, its kind;
 *   otherwise the apply fails with the server's 400 (`invalid object type`).
 * - Subresources: `scale` reads and writes an `autoscaling/v1` `Scale` over `spec.replicas` and `status.replicas`,
 *   and refuses negative replicas with a 422; a write to `status` changes only `status`, and a write to the object
 *   itself never changes or owns `status`. Any other subresource is the object itself.
 * - `metadata.generation` is 1 for a new object with a `spec` and counts every change of the `spec`.
 * - Validation: there is none beyond a required name, unless the test sets a rule with [setValidator]; its causes
 *   fail the write, dry run included, with the server's 422.
 * - Delete answers in the shapes of a Kubernetes 1.37 server, see [DeleteResult]:
 *   - preconditions fail with a 409;
 *   - an object with finalizers gets a deletion timestamp and a grace period of 0, comes back as the object and
 *     stays until a write removes its last finalizer; no other write removes it;
 *   - a pod comes back as the object with its grace period, and stays, terminating, unless the period is 0. It is 0
 *     for a pod without `spec.nodeName`, whatever the delete asks for: a seeded pod that names no node is gone
 *     with its delete;
 *   - a namespace (`v1` `namespaces`) comes back as the object with a deletion timestamp, `spec.finalizers`
 *     (`kubernetes`) and `status.phase: Terminating`, and without a grace period. It stays while the store holds
 *     objects in it and goes with the last of them; an empty one is gone at once. While it is terminating, a create
 *     in it, also by apply, fails with the server's 403 (`NamespaceTerminating`);
 *   - services and service accounts come back as the object and are gone; [setDeleteAnswersWithObject] sets this for
 *     other resources;
 *   - foreground and orphan deletion come back as the object with the finalizer of the policy;
 *   - everything else answers with a `Status`;
 *   - [deleteCollection] deletes every match in this way and lists what it deleted.
 * - [list] honours scope, `limit`, `continue` and equality label selectors (`a=b,c!=d`).
 * - [listTable] returns a table set with [setTable], else a synthesized table of the stored objects.
 * - Body limits: a page of [list] or [listTable] larger than `ListOptions.maxBodyBytes`, a [getRaw] answer larger than
 *   `RawGet.maxBodyBytes`, a [serviceProxyGet] answer larger than its `maxBodyBytes`, fail with `ResponseTooLarge` as on
 *   the client. A page is measured as the compact JSON `List` or `Table` the fake would send, which is close to a
 *   server's but not the same to the byte. The client's own body limit is not applied.
 * - Watches are flows the test controls: [awaitWatch] / [awaitTableWatch] return the next opened watch,
 *   whose [FakeWatch.send] delivers events. A watch is open, and a [WatchOpenListener] in the watch's context is
 *   called, as soon as it is collected, unless [failNext] fails it. The informer heeds it a moment later
 *   (`InformerOptions.WATCH_SETTLE`), so advance virtual time by that much before checking for synced.
 * - Logs: every [logs] call opens a [FakeLogStream]; [awaitLogStream] returns it, with the options the call sent.
 *   [setLogs] scripts canned lines, [failLogs] an error (see [FakeLogErrors]), per pod, container and `previous`.
 *   Canned lines honour `tailLines`, `sinceTime` and `timestamps`. Without follow, a scripted stream ends after its
 *   lines; with follow, or without script, the stream stays open until the test ends it.
 * - Writes are on its writer, `writer(check)` (`KubeWriterProvider`), as on a real client. The writer asks the check
 *   once per attempt of a write, after the client was found open and before the attempt is recorded, with the
 *   `OutgoingWrite` the real client would build: [server], no TLS server name, the query and the body bytes of the
 *   library's request builder, the attempt (above 1 only after [unreachableNext]'s failed connects, which are then
 *   in `earlierFailures`: a write is never sent again after an answer). A refusal, or a check that throws an exception, ends the write with
 *   `KubeException.NotSent`; the refused attempt is not recorded and nothing changes. A cancellation or an `Error`
 *   the check throws propagates unchanged. A scripted failure ([failNext]) comes after the check, as the server's
 *   answer does. An exec or a port-forward asks before its "upgrade", so a local port forward asks per connection.
 *   The writer and the client's are held to one contract of the check (`KubeWriterContract` in the tests of
 *   kube-kmp-testing).
 * - [throttleNext] answers the next attempts of a verb with 429, as API priority and fairness does before it applies
 *   anything. A write fails with it at once, sent once, as the client's writer never sends a write again after an
 *   answer. A review, a read, is tried again, as the client's retry policy does with its defaults (three attempts in
 *   all), but without waiting.
 * - [unreachableNext] makes the next attempts of a verb fail to connect: nothing reaches the fake, and the attempt is
 *   tried again as the client does (three attempts in all, without waiting), asking a write's check again with the
 *   failures in `OutgoingWrite.earlierFailures`.
 * - [review] answers what [setReview] scripts, else 404 as a server without that API.
 * - [getRaw] answers what [setRaw] scripts for the request's path, else 404.
 * - [serviceProxyGet] answers what [setServiceProxy] scripts for the request's path, whatever its query. A path without script
 *   is a 404: the API server's `services "<name>" not found` when nothing is scripted for that Service, else the
 *   workload's own, without `Status`. The API server's other answers (no endpoints, unreachable) are scripted with
 *   [failNext].
 * - [failNext] scripts failures per verb, consumed in order; [calls] records every call.
 * - [warnings] makes every answer of a verb carry `Warning` headers, as an admission webhook or a policy with the
 *   `Warn` action does: a `collectWarnings` around the call gets them, once per answer, a [throttleNext] 429 included,
 *   and an error the fake answers with (404, 409, 422, 429) carries them in `KubeException.Api.warnings`. They go
 *   through the client's header parser, so they are held to the same limits.
 * - Patches: merge patches follow RFC 7386, JSON patches RFC 6902.
 * - After [close] every call throws `KubeClientClosedException` with `maybeSent` false, every write too, before its
 *   check is asked. A call is never under way when the fake closes, so it never reports `maybeSent` true.
 *
 * Where it differs from an API server. A test whose point is one of these needs a real cluster; the live tests of
 * the library (`LiveApplyTest`, `LiveWriteContractTest`) hold the same scenarios against one.
 * - Every resource exists. A list of one that nothing was stored for is empty, and a watch of it opens, where a server
 *   answers 404 for a resource it does not serve and 405 for one it cannot watch: script these with [failNext].
 * - It is not thread-safe, where a client is: use one fake, the test's own calls on it included, from one thread or one
 *   test dispatcher.
 * - There is no schema. Field ownership is per leaf field and a list is one leaf, where the server tracks the items
 *   of keyed lists one by one: changing the image of one container conflicts on `.spec.template.spec.containers`
 *   here and on `.spec.template.spec.containers[name="web"].image` there. Nothing is defaulted: an object is stored
 *   as it was written. A configuration is never checked against the kind, so the server's 500 for an unknown field
 *   must be scripted with [FakeWriteErrors.applySchemaError]. A create accepts any `apiVersion` and `kind`.
 * - A strategic merge patch is applied as a JSON merge patch: it replaces lists instead of merging them by key.
 * - An apply configuration must be JSON, which is what `Patch.Apply.of` sends; the server reads YAML too.
 * - An empty map in a configuration (`labels: {}`) is stored as it is, and a second manager that applies the same
 *   empty map shares it. A 1.37 server stores nothing for it, and the second manager conflicts with the first.
 * - `status` is ignored on writes to the object itself for every resource. The server does that for resources with
 *   a status subresource; a custom resource without one takes its status there.
 * - Every object with a `spec` has a generation. The server keeps none for some kinds with a `spec`, a Service for
 *   one.
 * - Managed fields carry no `time`, and no `.` member for a map or list item that a manager created as a whole. A
 *   write without field manager is recorded under [DEFAULT_FIELD_MANAGER], where the server takes the `User-Agent`
 *   up to its first `/`.
 * - Nothing acts in the background.
 *   - There is no scheduler and no kubelet: a pod gets a node only if the test writes `spec.nodeName`, and a
 *     terminating pod stays until the test deletes it again with `gracePeriodSeconds = 0`.
 *   - There is no garbage collector: dependents are never deleted or orphaned, and an object deleted with a
 *     foreground or orphan policy is gone at once, where a server keeps it until its dependents are dealt with. A
 *     Job deleted without a policy answers with a `Status` here, and with the object and an `orphan` finalizer on
 *     a server.
 *   - There is no namespace controller: the contents of a deleted namespace stay until the test deletes them, and
 *     only then does the namespace go. A server deletes them itself, and needs seconds even for an empty
 *     namespace, which here is gone with the answer.
 *   - There are no other controllers: nothing writes `status`.
 * - A namespace exists for the fake only when the test stored it. Objects can be written into a namespace nobody
 *   stored, which a server refuses with a 404, and such a namespace is never terminating. A stored Namespace gets
 *   no `spec.finalizers` and no `status.phase` until it is deleted.
 * - [deleteCollection] always lists what it deleted, never `DeleteCollectionResult.Unlisted`, and lists the objects
 *   as they were before the delete.
 * - Resource versions are one counter for all resources, uids are `uid-<n>`, and `metadata.creationTimestamp` is
 *   not set. Deletion timestamps are the epoch.
 * - Selectors: set-based label selectors (`in`, `notin`, `exists`) and all field selectors are ignored.
 * - Writes do not emit watch events; the test sends them.
 * - Logs: `sinceSeconds` and `limitBytes` are recorded but not applied, the line limit is not applied, and stored
 *   pods are not looked at.
 * - Exec: stored pods are not looked at; every exec opens a [FakeExecProcess] the test plays, unless a failure is
 *   scripted ([failExec], [failNext]). The session is the library's real one over that process. The server supports
 *   [execProtocol] (v5 also means v4) and picks the first offered protocol it supports.
 * - Port-forward: stored pods are not looked at; every connection opens a [FakePortForward] the test plays as the
 *   application in the pod, unless a failure is scripted ([failPortForward], [failNext]). The connection is the
 *   library's real one over the frames of `v4.channel.k8s.io`.
 * - No authentication, authorization or admission: a 401 or 403 must be scripted with [failNext], and is not retried,
 *   where the client tries a read's 401 once more with refreshed credentials (never a write's). Only the [throttleNext]
 *   of a review is retried, at once, where the client waits for the `Retry-After` and its backoff.
 * - Warnings come only from [warnings], per verb, never from what a write does (no deprecated versions, no webhooks,
 *   no `fieldValidation=Warn`). A failure scripted with [failNext] carries none.
 */
@OptIn(KubeClientImplementation::class)
public class FakeKubeClient(
    /** Returned by [discovery]. */
    public var discoveryIndex: DiscoveryIndex = DiscoveryIndex(emptyList()),
    /** Returned by [serverVersion]. */
    public var version: ServerVersion = ServerVersion("1", "37", "v1.37.0"),
    /**
     * `KubeClientConfig.defaultFieldManager` of the client the fake stands for: the field manager of every create, update
     * and patch whose options name none, sent and recorded under that name. Null, as there, sends none.
     */
    private val defaultFieldManager: String? = null,
) : KubeClient,
    KubeWriterProvider {
    private val objects = LinkedHashMap<GroupVersionResource, LinkedHashMap<ObjectKey, KubeObject>>()
    private val owners = HashMap<GroupVersionResource, HashMap<ObjectKey, FieldOwners>>()
    private val validators = HashMap<GroupVersionResource, (KubeObject) -> List<StatusCause>>()
    private val objectAnswers =
        hashSetOf(PODS, GroupVersionResource("", "v1", "services"), GroupVersionResource("", "v1", "serviceaccounts"))
    private val tables = HashMap<CollectionRef, KubeTable>()
    private val raw = HashMap<String, RawResponse>()
    private val proxied = HashMap<String, RawResponse>()
    private val failures = HashMap<Verb, ArrayDeque<Throwable>>()
    private val throttles = HashMap<Verb, Int>()
    private val unreachables = HashMap<Verb, Int>()
    private val warningHeaders = HashMap<Verb, List<String>>()
    private val recorded = ArrayList<FakeCall>()
    private val watches = MutableStateFlow<List<FakeWatch<*>>>(emptyList())
    private val handedOut = HashSet<FakeWatch<*>>()
    private val logScripts = HashMap<LogKey, LogScript>()
    private val logStreams = MutableStateFlow<List<FakeLogStream>>(emptyList())
    private val handedOutLogs = HashSet<FakeLogStream>()
    private val execScripts = HashMap<ExecKey, Throwable>()
    private val execs = MutableStateFlow<List<FakeExecProcess>>(emptyList())
    private val handedOutExecs = HashSet<FakeExecProcess>()
    private val portForwardScripts = HashMap<PortForwardKey, Throwable>()
    private val portForwards = MutableStateFlow<List<FakePortForward>>(emptyList())
    private val handedOutPortForwards = HashSet<FakePortForward>()
    private val reviews = HashMap<ReviewResource, (KubeObject) -> KubeObject>()
    private var counter = 0L
    private var closed = false

    /** `OutgoingWrite.server` of every write of the fake's writer: the server the real client would send to. */
    public var server: String = DEFAULT_SERVER

    /**
     * `OutgoingWrite.trust` of every write of the fake's writer: the TLS trust the real client would verify the server
     * with. The system roots unless a test sets the trust its check binds to, for example
     * `ConnectionTrust(TrustKind.CUSTOM_CA, listOf(caSha256))`.
     */
    public var trust: ConnectionTrust = ConnectionTrust(TrustKind.SYSTEM_ROOTS)

    /** Every call so far, in order. */
    public val calls: List<FakeCall> get() = recorded.toList()

    /** Every watch opened so far, including ended ones. */
    public val openedWatches: List<FakeWatch<*>> get() = watches.value

    /** Every log stream opened so far, including ended ones. */
    public val openedLogStreams: List<FakeLogStream> get() = logStreams.value

    /** Every exec opened so far, including ended ones. */
    public val openedExecs: List<FakeExecProcess> get() = execs.value

    /** Every port-forward connection opened so far, including ended ones. */
    public val openedPortForwards: List<FakePortForward> get() = portForwards.value

    /**
     * The newest subprotocol the fake server speaks: [ChannelProtocol.V5] (the default) speaks v5 and v4,
     * [ChannelProtocol.V4] only v4, like a server older than Kubernetes 1.30.
     */
    public var execProtocol: ChannelProtocol = ChannelProtocol.V5

    /** The current resource version counter. */
    public val resourceVersion: String get() = counter.toString()

    /**
     * Stores [items] as objects of [resource], replacing objects with the same key. Missing uids and versions are
     * filled in. `metadata.managedFields` of an item, as in an object copied from a cluster, sets its field owners.
     */
    public fun put(resource: GroupVersionResource, vararg items: KubeObject) {
        val store = objects.getOrPut(resource) { LinkedHashMap() }
        for (item in items) {
            val stamped = stamp(item, keepVersion = true)
            val key = requireNotNull(stamped.key) { "objects need a name" }
            store[key] = stamped
            owners.getOrPut(resource) { HashMap() }[key] = FieldOwners().also { it.read(stamped.raw) }
        }
    }

    /**
     * Whether a delete of [resource] answers with the object ([DeleteResult.Object]) instead of a `Status`. The
     * server decides this per resource. On by default for the core `v1` resources seen doing it on Kubernetes 1.37:
     * `pods`, `services` and `serviceaccounts`. Objects with finalizers and deletes with a foreground or orphan
     * policy answer with the object whatever is set here.
     */
    public fun setDeleteAnswersWithObject(resource: GroupVersionResource, withObject: Boolean) {
        if (withObject) objectAnswers += resource else objectAnswers -= resource
    }

    /**
     * Validation of [resource]: [validator] sees the object every create, update, patch and apply would store and
     * returns the causes that make it invalid, as the server's validation would (`StatusCause("FieldValueInvalid",
     * "Invalid value: -1: must be greater than or equal to 0", "spec.replicas")`). Any cause fails the write with
     * [FakeWriteErrors.invalid]. Null removes the rule.
     */
    public fun setValidator(resource: GroupVersionResource, validator: ((KubeObject) -> List<StatusCause>)?) {
        if (validator == null) validators.remove(resource) else validators[resource] = validator
    }

    /** The stored objects of [resource]. */
    public fun objects(resource: GroupVersionResource): List<KubeObject> = objects[resource]?.values?.toList().orEmpty()

    /** The answer of [listTable] for exactly [target]. */
    public fun setTable(target: CollectionRef, table: KubeTable) {
        tables[target] = table
    }

    /**
     * The answer of [review] for [resource]: [answer] gets the body the client sent and returns the review with the
     * server's `status`. Null removes the script; an unscripted review answers 404.
     */
    public fun setReview(resource: ReviewResource, answer: ((KubeObject) -> KubeObject)?) {
        if (answer == null) reviews.remove(resource) else reviews[resource] = answer
    }

    /** The answer of [getRaw] for the request path (without query). */
    public fun setRaw(path: String, response: RawResponse) {
        raw[path] = response
    }

    /** The answer of [serviceProxyGet] for the path of [request], whatever query a call sends. */
    public fun setServiceProxy(request: ServiceProxyGet, response: RawResponse) {
        proxied[request.path] = response
    }

    /**
     * Canned [lines] for the log of [pod]: of [container], or of any container without a script of its own when null;
     * of the [previous] container instance when true. Replaces the script for the same key, including a failure.
     */
    public fun setLogs(pod: ObjectRef, lines: List<LogLine>, container: String? = null, previous: Boolean = false) {
        logScripts[LogKey(pod.namespace, pod.name, container, previous)] = LogScript(lines, null)
    }

    /**
     * Every log call for [pod] (and [container], [previous], matched as for [setLogs]) fails with [error] before any
     * line, as the server does with an error status. Replaces the script for the same key.
     */
    public fun failLogs(pod: ObjectRef, error: Throwable, container: String? = null, previous: Boolean = false) {
        logScripts[LogKey(pod.namespace, pod.name, container, previous)] = LogScript(emptyList(), error)
    }

    /**
     * Every exec in [pod] (in [container], or in any container without a script of its own when null) fails with
     * [error] before the session starts, as the server refuses the upgrade; see [FakeExecErrors].
     */
    public fun failExec(pod: ObjectRef, error: Throwable, container: String? = null) {
        execScripts[ExecKey(pod.namespace, pod.name, container)] = error
    }

    /** The next exec opened that matches [predicate] and was not returned before. Suspends until there is one. */
    public suspend fun awaitExec(predicate: (FakeExecProcess) -> Boolean = { true }): FakeExecProcess {
        val found = execs.first { list -> list.any { it !in handedOutExecs && predicate(it) } }
            .first { it !in handedOutExecs && predicate(it) }
        handedOutExecs += found
        return found
    }

    /**
     * Every port-forward to [pod] (to [port], or to any port without a script of its own when null) fails with
     * [error] before the connection starts, as the server refuses the upgrade; see [FakePortForwardErrors].
     */
    public fun failPortForward(pod: ObjectRef, error: Throwable, port: Int? = null) {
        portForwardScripts[PortForwardKey(pod.namespace, pod.name, port)] = error
    }

    /**
     * The next port-forward connection opened that matches [predicate] and was not returned before. Suspends until
     * there is one.
     */
    public suspend fun awaitPortForward(predicate: (FakePortForward) -> Boolean = { true }): FakePortForward {
        val found = portForwards.first { list -> list.any { it !in handedOutPortForwards && predicate(it) } }
            .first { it !in handedOutPortForwards && predicate(it) }
        handedOutPortForwards += found
        return found
    }

    /**
     * The next [attempts] attempts of [verb] are answered with 429 Too Many Requests before anything is applied; each is
     * recorded in [calls]. A write fails with its first 429, sent once, as the client's writer never sends a write
     * again after an answer: each throttled attempt is one call of a write. A review is tried again at once, up to three
     * attempts in all as the client's default retry policy; the third 429 is its failure. Counts of several calls add
     * up.
     */
    public fun throttleNext(verb: Verb, attempts: Int = 1) {
        require(attempts >= 1) { "attempts must be at least 1" }
        throttles[verb] = (throttles[verb] ?: 0) + attempts
    }

    /**
     * The next [attempts] attempts of [verb] fail to connect, as when the server cannot be reached: nothing of them
     * reaches the fake, so they are not in [calls] and change nothing. As the client does, such an attempt is tried
     * again, up to three attempts in all as its default retry policy, without waiting; for a write the check is asked
     * again with the failures before in `OutgoingWrite.earlierFailures`, each a `KubeException.Transport` with
     * `TransportFailure.Unreachable`. The third failure is the call's. Applies to the calls with a body: the writes
     * (exec and port-forward excepted) and the self-subject reviews. Counts of several calls add up; they come before
     * [throttleNext]'s.
     */
    public fun unreachableNext(verb: Verb, attempts: Int = 1) {
        require(attempts >= 1) { "attempts must be at least 1" }
        unreachables[verb] = (unreachables[verb] ?: 0) + attempts
    }

    /**
     * Every answer to a call of [on], a write or a read, dry run or not, success or error, carries [texts] as warnings
     * with code 299 and agent `-`, as a Kubernetes server sends them. Replaces the warnings set for [on] before; an
     * empty list removes them. A text with a control character other than a tab is no valid header and is dropped, as
     * the client drops it; a text longer than `KubeLimits.MAX_WARNING_TEXT_CHARS` is cut. Failures scripted with
     * [failNext] are answered as scripted, without warnings.
     */
    public fun warnings(on: Verb, texts: List<String>) {
        if (texts.isEmpty()) warningHeaders.remove(on) else warningHeaders[on] = texts.map(::warningHeader)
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

    /** The next log stream opened that matches [predicate] and was not returned before. Suspends until there is one. */
    public suspend fun awaitLogStream(predicate: (FakeLogStream) -> Boolean = { true }): FakeLogStream {
        val found = logStreams.first { list -> list.any { it !in handedOutLogs && predicate(it) } }
            .first { it !in handedOutLogs && predicate(it) }
        handedOutLogs += found
        return found
    }

    private suspend fun awaitAny(predicate: (FakeWatch<*>) -> Boolean): FakeWatch<*> {
        val found = watches.first { list -> list.any { it !in handedOut && predicate(it) } }.first { it !in handedOut && predicate(it) }
        handedOut += found
        return found
    }

    override suspend fun discovery(): DiscoveryIndex = call(Verb.DISCOVERY, "/api", context = currentCoroutineContext()) { discoveryIndex }

    override suspend fun serverVersion(): ServerVersion = call(Verb.SERVER_VERSION, "/version", context = currentCoroutineContext()) {
        version
    }

    override suspend fun get(target: ObjectRef, options: GetOptions): KubeObject =
        call(Verb.GET, KubeRequests.get(target, options).pathAndQuery, options, currentCoroutineContext()) {
            view(find(target), target.subresource)
        }

    override suspend fun list(target: CollectionRef, options: ListOptions): KubeList =
        call(Verb.LIST, KubeRequests.list(target, options).pathAndQuery, options, currentCoroutineContext()) {
            page(target, options).also { checkBodySize(listBody(it), options.maxBodyBytes) }
        }

    override suspend fun listTable(target: CollectionRef, options: ListOptions, table: TableOptions): KubeTable =
        call(Verb.LIST_TABLE, KubeRequests.listTable(target, options, table).pathAndQuery, options, currentCoroutineContext()) {
            val answer = tables[target] ?: page(target, options).let { list ->
                KubeTable(
                    columns = KubeTable.SYNTHESIZED_COLUMNS,
                    rows = list.items.map { KubeTable.synthesizeRow(it) },
                    resourceVersion = list.resourceVersion,
                    continueToken = list.continueToken,
                    serverRendered = false,
                )
            }
            answer.also { checkBodySize(tableBody(it), options.maxBodyBytes) }
        }

    override fun watch(target: CollectionRef, options: WatchOptions): Flow<WatchEvent<KubeObject>> =
        watchFlow(Verb.WATCH, KubeRequests.watch(target, options).pathAndQuery) { FakeWatch(target, options, table = false) }

    override fun watchTable(target: CollectionRef, options: WatchOptions, table: TableOptions): Flow<TableWatchEvent> =
        watchFlow(Verb.WATCH_TABLE, KubeRequests.watchTable(target, options, table).pathAndQuery) {
            FakeWatch(target, options, table = true)
        }

    override fun logs(pod: ObjectRef, options: LogOptions): Flow<LogLine> {
        // Built now, like the real client, so a wrong reference fails at the call.
        val path = KubeRequests.logs(pod, options).pathAndQuery
        return flow { emitAll(openLog(pod, options, path, currentCoroutineContext())) }
    }

    /**
     * The part of [logs] that happens when the server receives the request: records the call, throws scripted
     * failures, opens the stream. `FakeApiServer` answers errors from here with their status before it streams.
     */
    internal fun openLog(
        pod: ObjectRef,
        options: LogOptions,
        path: String = KubeRequests.logs(pod, options).pathAndQuery,
        context: CoroutineContext? = null,
    ): Flow<LogLine> {
        val script = call(Verb.LOGS, path, options, context) {
            val found = logScripts[LogKey(pod.namespace, pod.name, options.container, options.previous)]
                ?: logScripts[LogKey(pod.namespace, pod.name, null, options.previous)]
            found?.failure?.let { throw it }
            found
        }
        val stream = FakeLogStream(pod, options)
        logStreams.update { it + stream }
        val canned = script?.let { cannedLines(it.lines, options) }
        return flow {
            var emitted = false
            try {
                canned?.forEach {
                    emit(asSent(it, options))
                    emitted = true
                }
                if (canned != null && !options.follow) return@flow
                for (item in stream.channel) {
                    when (item) {
                        is FakeWatch.Holder -> {
                            emit(asSent(item.value as LogLine, options))
                            emitted = true
                        }
                        is Throwable -> {
                            // The kubelet's error after lines is text the client reads as the last line, as the real one.
                            if (emitted && item is KubeException.Api &&
                                item.logUnavailableReason == LogUnavailableReason.LOG_NOT_RETRIEVABLE
                            ) {
                                emit(LogLine(item.status.message.orEmpty()))
                                return@flow
                            }
                            throw item
                        }
                    }
                }
            } finally {
                stream.isActive = false
            }
        }
    }

    private fun cannedLines(lines: List<LogLine>, options: LogOptions): List<LogLine> {
        // The kubelet compares sinceTime with whole seconds.
        val since = options.sinceTime?.let { Instant.fromEpochSeconds(it.epochSeconds) }
        val recent = if (since == null) lines else lines.filter { line -> line.timestamp.let { it == null || it >= since } }
        return options.tailLines?.let { recent.takeLast(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) } ?: recent
    }

    private fun asSent(line: LogLine, options: LogOptions): LogLine =
        if (options.timestamps) line else LogLine(line.text, timestamp = null, truncated = line.truncated)

    private suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, sendCheck: SendCheck, block: suspend (ExecSession) -> R): R {
        val request = KubeRequests.exec(pod, options)
        val path = request.pathAndQuery
        ask(WriteKind.EXEC, pod.subresource(EXEC), request, sendCheck)
        call(Verb.EXEC, path, options, currentCoroutineContext()) {
            (execScripts[ExecKey(pod.namespace, pod.name, options.container)] ?: execScripts[ExecKey(pod.namespace, pod.name, null)])
                ?.let { throw it }
        }
        val supported = if (execProtocol == ChannelProtocol.V5) ChannelProtocol.OFFERED else listOf(ChannelProtocol.V4)
        val protocol = options.protocols.firstOrNull { it in supported } ?: throw FakeExecErrors.protocolNotSupported()
        val process = FakeExecProcess(pod, options, protocol)
        execs.update { it + process }
        return ExecSessions.run(process.socket, options, TransportLimits(), block)
    }

    private suspend fun <R> portForward(
        pod: ObjectRef,
        options: PortForwardOptions,
        sendCheck: SendCheck,
        block: suspend (PortForwardConnection) -> R,
    ): R {
        val request = KubeRequests.portForward(pod, options)
        val path = request.pathAndQuery
        ask(WriteKind.PORT_FORWARD, pod.subresource(PORT_FORWARD), request, sendCheck)
        call(Verb.PORT_FORWARD, path, options, currentCoroutineContext()) {
            (
                portForwardScripts[PortForwardKey(pod.namespace, pod.name, options.port)]
                    ?: portForwardScripts[PortForwardKey(pod.namespace, pod.name, null)]
                )?.let { throw it }
        }
        val connection = FakePortForward(pod, options)
        portForwards.update { it + connection }
        return PortForwardSessions.run(connection.socket, options, TransportLimits(), block)
    }

    private fun create(
        target: CollectionRef,
        obj: KubeObject,
        options: CreateOptions,
        sendCheck: SendCheck,
        context: CoroutineContext,
    ): KubeObject =
        write(
            Verb.CREATE,
            KubeRequests.create(target, obj, options, defaultFieldManager),
            options,
            ask(WriteKind.CREATE, target, sendCheck),
            context,
        ) {
            val resource = target.resource.resource
            val body = target.namespace?.let { setMetadata(obj.raw, "namespace", JsonPrimitive(it)) } ?: obj.raw
            val key = KubeObject(body).key ?: throw FakeWriteErrors.invalid(
                kind = obj.kind.orEmpty(),
                name = "",
                causes = listOf(
                    StatusCause(
                        StatusCauseReasons.FIELD_VALUE_REQUIRED,
                        "Required value: name or generateName is required",
                        "metadata.name",
                    ),
                ),
                group = resource.group,
            )
            requireOpenNamespace(resource, key)
            if (key in store(resource)) {
                throw apiError(409, StatusReasons.ALREADY_EXISTS, "${resource.resource} \"${key.name}\" already exists")
            }
            val stored = JsonObject(body - STATUS)
            val fields = FieldOwners()
            fields.update(updater(options.write, subresource = null), old = null, new = stored)
            commit(resource, key, previous = null, next = stored, fields = fields, dryRun = options.write.dryRun)
        }

    private fun update(
        target: ObjectRef,
        obj: KubeObject,
        options: UpdateOptions,
        sendCheck: SendCheck,
        context: CoroutineContext,
    ): KubeObject =
        write(
            Verb.UPDATE,
            KubeRequests.update(target, obj, options, defaultFieldManager),
            options,
            ask(WriteKind.UPDATE, target, sendCheck),
            context,
        ) {
            val current = find(target)
            // As on the server: the uid of the body is a precondition, checked before the resource version.
            obj.uid?.let { if (it != current.uid) throw uidMismatch(target, it, current.uid) }
            val expected = obj.resourceVersion
            if (expected != null && expected != current.resourceVersion) throw modified(target)
            write(target, current, fromView(current, target.subresource, obj.raw), options.write)
        }

    private fun patch(target: ObjectRef, patch: Patch, options: PatchOptions, sendCheck: SendCheck, context: CoroutineContext): KubeObject =
        write(
            Verb.PATCH,
            KubeRequests.patch(target, patch, options, defaultFieldManager),
            options,
            ask(WriteKind.PATCH, target, sendCheck),
            context,
        ) {
            if (patch is Patch.Apply) return@write apply(target, patch, options.write.dryRun)
            val current = find(target)
            val shown = view(current, target.subresource).raw
            val patched = when (patch) {
                is Patch.Json -> jsonPatch(shown, patch.body)
                else -> mergePatch(shown, KubeJson.parseObject(patch.body, what = "patch")) as JsonObject
            }
            write(target, current, fromView(current, target.subresource, patched), options.write)
        }

    private fun delete(target: ObjectRef, options: DeleteOptions, sendCheck: SendCheck, context: CoroutineContext): DeleteResult =
        write(Verb.DELETE, KubeRequests.delete(target, options), options, ask(WriteKind.DELETE, target, sendCheck), context) {
            val current = find(target)
            val resource = target.resource.resource
            options.preconditions?.let { pre ->
                val kind = current.kind ?: resource.resource
                val uid = pre.uid
                val version = pre.resourceVersion
                if (uid != null && uid != current.uid) {
                    throw preconditionFailed(kind, target.name, "UID", uid, current.uid, "deleted and then recreated")
                }
                if (version != null && version != current.resourceVersion) {
                    throw preconditionFailed(kind, target.name, "ResourceVersion", version, current.resourceVersion, "modified")
                }
            }
            deleteOne(resource, target.key, current, options)
        }

    private fun deleteCollection(
        target: CollectionRef,
        list: ListOptions,
        options: DeleteOptions,
        everything: Boolean,
        sendCheck: SendCheck,
        context: CoroutineContext,
    ): DeleteCollectionResult =
        write(
            Verb.DELETE_COLLECTION,
            KubeRequests.deleteCollection(target, list, options, everything),
            options,
            ask(WriteKind.DELETE_COLLECTION, target, sendCheck),
            context,
        ) {
            // The client never sends limit or continue with a delete, so every match goes.
            val page = deletePage(target, list.withoutPaging(), options)
            DeleteCollectionResult.Objects(page.items, page.resourceVersion)
        }

    /**
     * A DELETE on a collection as the API server executes the request it gets: with `limit` or `continue` in the
     * query it deletes that one page and answers with a continue token. For test servers that stand in front of
     * this fake, so it asks no check; [deleteCollection] is what a writer does.
     */
    internal fun deleteCollectionAsServed(target: CollectionRef, list: ListOptions, options: DeleteOptions): KubeList =
        write(
            Verb.DELETE_COLLECTION,
            // A server takes the request without a selector too.
            KubeRequests.deleteCollection(target, list, options, everything = list.labelSelector == null && list.fieldSelector == null),
            options,
            asked = null,
        ) {
            deletePage(target, list, options)
        }

    private fun deletePage(target: CollectionRef, list: ListOptions, options: DeleteOptions): KubeList {
        val resource = target.resource.resource
        val page = page(target, list)
        for (obj in page.items) obj.key?.let { deleteOne(resource, it, obj, options) }
        return page
    }

    /** One delete as the server executes it: what stays in the store, and the shape of the answer. */
    private fun deleteOne(resource: GroupVersionResource, key: ObjectKey, current: KubeObject, options: DeleteOptions): DeleteResult {
        val policyFinalizer = when (options.propagationPolicy) {
            PropagationPolicy.FOREGROUND -> FOREGROUND_FINALIZER
            PropagationPolicy.ORPHAN -> ORPHAN_FINALIZER
            PropagationPolicy.BACKGROUND, null -> null
        }
        val withObject = resource in objectAnswers
        val isPod = withObject && resource == PODS
        // The time of the first delete stays.
        val terminating = current.raw.takeIf { current.isTerminating }
            ?: setMetadata(current.raw, "deletionTimestamp", JsonPrimitive(DELETION_TIMESTAMP))

        fun graceful(raw: JsonObject, seconds: Long) = setMetadata(raw, "deletionGracePeriodSeconds", JsonPrimitive(seconds))

        // The finalizer of the propagation policy is the garbage collector's business, which is done at once here: it
        // shows in the answer only.
        fun withPolicy(marked: KubeObject): KubeObject {
            if (policyFinalizer == null) return marked
            val finalizers = (current.finalizers + policyFinalizer).distinct().map { JsonPrimitive(it) }
            return KubeObject(setMetadata(marked.raw, "finalizers", JsonArray(finalizers)))
        }

        // What keeps the object in the store: its own finalizers, the grace period of a pod, the contents of a namespace.
        var kept: KubeObject? = null
        val answer: KubeObject? = when {
            resource == NAMESPACES -> {
                // A namespace has no grace period. What holds it is its contents, and the server says so in its spec.
                val marked = if (current.isTerminating) current else stamp(terminatingNamespace(terminating), current, options.dryRun)
                if (current.finalizers.isNotEmpty() || hasContents(key.name)) kept = marked
                withPolicy(marked)
            }
            current.finalizers.isNotEmpty() || policyFinalizer != null -> {
                val marked = stamp(graceful(terminating, if (isPod) podGrace(current, options) else 0L), current, options.dryRun)
                if (current.finalizers.isNotEmpty()) kept = marked
                withPolicy(marked)
            }
            isPod -> {
                val grace = podGrace(current, options)
                val marked = stamp(graceful(terminating, grace), current, options.dryRun)
                if (grace > 0) kept = marked
                marked
            }
            withObject -> current
            else -> null
        }
        if (!options.dryRun) {
            val stays = kept
            if (stays != null) {
                store(resource)[key] = stays
            } else {
                remove(resource, key)
            }
        }
        if (answer != null) return DeleteResult.Object(answer)
        val details =
            StatusDetails(name = key.name, group = resource.group.takeIf { it.isNotEmpty() }, kind = resource.resource, uid = current.uid)
        return DeleteResult.Deleted(KubeStatus(code = 200, status = "Success", details = details))
    }

    override suspend fun review(resource: ReviewResource, body: KubeObject): KubeObject {
        val request = KubeRequests.review(resource, body)
        return write(Verb.REVIEW, request, null, asked = null, context = currentCoroutineContext()) {
            val answer = reviews[resource] ?: throw apiError(404, "NotFound", "the server could not find the requested resource")
            answer(body)
        }
    }

    @KubeWriteApi
    override fun writer(check: SendCheck): KubeWriter = Writer(check)

    /**
     * The writer of this fake: its writes, each asking [check] first. Marked, not opted in: only [writer], which
     * carries the marker itself, may build one.
     */
    @KubeWriteApi
    @OptIn(KubeHandleImplementation::class)
    private inner class Writer(private val check: SendCheck) : KubeWriter {
        override suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions): KubeObject =
            this@FakeKubeClient.create(target, obj, options, check, currentCoroutineContext())

        override suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions): KubeObject =
            this@FakeKubeClient.update(target, obj, options, check, currentCoroutineContext())

        override suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions): KubeObject =
            this@FakeKubeClient.patch(target, patch, options, check, currentCoroutineContext())

        override suspend fun delete(target: ObjectRef, options: DeleteOptions): DeleteResult =
            this@FakeKubeClient.delete(target, options, check, currentCoroutineContext())

        override suspend fun deleteCollection(
            target: CollectionRef,
            list: ListOptions,
            options: DeleteOptions,
            everything: Boolean,
        ): DeleteCollectionResult = this@FakeKubeClient.deleteCollection(
            target,
            list,
            options,
            everything,
            check,
            currentCoroutineContext(),
        )

        override suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R =
            this@FakeKubeClient.exec(pod, options, check, block)

        override suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R =
            this@FakeKubeClient.portForward(pod, options, check, block)

        override fun toString(): String = "KubeWriter(FakeKubeClient)"
    }

    /** What a write of the writer is about: its kind, target and the caller's check, asked by [write]. */
    private class Asked(
        val kind: WriteKind,
        val check: SendCheck,
        val resource: GroupVersionResource,
        val subresource: String?,
        val namespace: String?,
        val name: String?,
    )

    private fun ask(kind: WriteKind, target: ObjectRef, check: SendCheck) =
        Asked(kind, check, target.resource.resource, target.subresource, target.namespace, target.name)

    private fun ask(kind: WriteKind, target: CollectionRef, check: SendCheck) =
        Asked(kind, check, target.resource.resource, null, target.namespace, null)

    /** An exec or port-forward: asks [check] right away, as the client does before the upgrade. */
    private fun ask(kind: WriteKind, pod: ObjectRef, request: RequestSpec, check: SendCheck) {
        if (closed) throw KubeClientClosedException(maybeSent = false)
        askCheck(ask(kind, pod, check), request, 1, emptyList())
    }

    /**
     * Asks the check of [asked] about [attempt] of [request] as the real client would show it. A refusal, or a check that
     * throws an exception, is [KubeException.NotSent] with the failures of the [earlier] attempts as suppressed
     * exceptions; a cancellation or an error propagates unchanged.
     */
    private fun askCheck(asked: Asked, request: RequestSpec, attempt: Int, earlier: List<KubeException>) {
        val body = request.body?.encodeToByteArray()
        val outgoing = OutgoingWrite(
            kind = asked.kind,
            method = request.method.name,
            server = server,
            tlsServerName = null,
            trust = trust,
            group = asked.resource.group,
            version = asked.resource.version,
            resource = asked.resource.resource,
            subresource = asked.subresource,
            namespace = asked.namespace,
            name = asked.name,
            query = request.query,
            contentType = request.contentType.takeIf { body != null },
            body = body,
            attempt = attempt,
            earlierFailures = earlier,
        )
        val allowed = try {
            asked.check.allows(outgoing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KubeException.NotSent(NotSentReason.CHECK_FAILED, attempt, e).also { n -> earlier.forEach(n::addSuppressed) }
        }
        if (!allowed) throw KubeException.NotSent(NotSentReason.REFUSED, attempt).also { n -> earlier.forEach(n::addSuppressed) }
    }

    override suspend fun getRaw(request: RawGet): RawResponse =
        call(Verb.GET_RAW, KubeRequests.raw(request).pathAndQuery, request, currentCoroutineContext()) {
            val answer = raw[request.path] ?: throw apiError(404, "NotFound", "not found")
            answer.also { checkBodySize(it.body.size.toLong(), request.maxBodyBytes) }
        }

    override suspend fun serviceProxyGet(request: ServiceProxyGet): RawResponse =
        call(Verb.SERVICE_PROXY_GET, KubeRequests.serviceProxy(request).pathAndQuery, request, currentCoroutineContext()) {
            val answer = proxied[request.path] ?: throw serviceProxyNotFound(request)
            answer.also { checkBodySize(it.body.size.toLong(), request.maxBodyBytes) }
        }

    /** The client's `ResponseTooLarge` for a body of [size] bytes above [limit]; no limit when null. */
    private fun checkBodySize(size: Long, limit: Long?) {
        if (limit != null && size > limit) {
            throw KubeException.Transport(TransportFailure.ResponseTooLarge(SizeLimit.BODY, limit), "The response exceeds $limit bytes")
        }
    }

    /** The size in bytes of [list] as the JSON `List` a server sends. */
    private fun listBody(list: KubeList): Long = buildJsonObject {
        put("kind", "List")
        put("apiVersion", "v1")
        put("metadata", pageMetadata(list.resourceVersion, list.continueToken))
        put("items", JsonArray(list.items.map { it.raw }))
    }.toString().encodeToByteArray().size.toLong()

    /** The size in bytes of [table] as the JSON `Table` a server sends. */
    private fun tableBody(table: KubeTable): Long = buildJsonObject {
        put("kind", "Table")
        put("apiVersion", "meta.k8s.io/v1")
        put("metadata", pageMetadata(table.resourceVersion, table.continueToken))
        put(
            "columnDefinitions",
            JsonArray(
                table.columns.map { column ->
                    buildJsonObject {
                        put("name", column.name)
                        put("type", column.type)
                        put("format", column.format.orEmpty())
                        put("description", column.description.orEmpty())
                        put("priority", column.priority)
                    }
                },
            ),
        )
        put(
            "rows",
            JsonArray(
                table.rows.map { row ->
                    buildJsonObject {
                        put("cells", JsonArray(row.cells))
                        row.obj?.let { put("object", it.raw) }
                    }
                },
            ),
        )
    }.toString().encodeToByteArray().size.toLong()

    private fun pageMetadata(resourceVersion: String?, continueToken: String?): JsonObject = buildJsonObject {
        resourceVersion?.let { put("resourceVersion", it) }
        continueToken?.let { put("continue", it) }
    }

    /** The API server's 404 for a Service nothing is scripted for, else the workload's. */
    private fun serviceProxyNotFound(request: ServiceProxyGet): KubeException.Api {
        val root = ServiceProxyGet.of(request.namespace, request.service, port = request.port, scheme = request.scheme).path
        return if (proxied.keys.none { it.startsWith(root) }) {
            KubeException.Api(
                KubeStatus(
                    code = 404,
                    status = "Failure",
                    reason = StatusReasons.NOT_FOUND,
                    message = "services \"${request.service}\" not found",
                    details = StatusDetails(name = request.service, kind = "services"),
                ),
            )
        } else {
            KubeException.Api(KubeStatus(code = 404, status = "Failure", reason = StatusReasons.NOT_FOUND))
        }
    }

    override fun close() {
        closed = true
        // As on a real client: what the close cuts short had sent its request.
        watches.value.forEach { it.channel.close(KubeClientClosedException(maybeSent = true)) }
        logStreams.value.forEach { it.channel.close(KubeClientClosedException(maybeSent = true)) }
    }

    private inline fun <R> call(verb: Verb, path: String, options: Any? = null, context: CoroutineContext? = null, block: () -> R): R {
        if (closed) throw KubeClientClosedException(maybeSent = false)
        recorded += FakeCall(verb, path, options)
        failures[verb]?.removeFirstOrNull()?.let { throw it }
        return answered(verb, context, block)
    }

    /**
     * A call with a body, a write or a review: the check of [asked] asked first, if any, then recorded with the body and
     * content type the real client would send.
     */
    private inline fun <R> write(
        verb: Verb,
        request: RequestSpec,
        options: Any?,
        asked: Asked?,
        context: CoroutineContext? = null,
        block: () -> R,
    ): R {
        if (closed) throw KubeClientClosedException(maybeSent = false)
        val earlier = ArrayList<KubeException>()
        var attempt = 1
        while (true) {
            if (asked != null) askCheck(asked, request, attempt, earlier)
            val unreachable = unreachables[verb] ?: 0
            if (unreachable > 0) {
                if (unreachable == 1) unreachables.remove(verb) else unreachables[verb] = unreachable - 1
                val error = KubeException.Transport(TransportFailure.Unreachable, "Unreachable (scripted by unreachableNext)")
                if (attempt == MAX_ATTEMPTS) throw error
                earlier += error
                attempt++
                continue
            }
            recorded += FakeCall(verb, request.pathAndQuery, options, request.body, request.contentType)
            val throttled = throttles[verb] ?: 0
            if (throttled == 0) break
            if (throttled == 1) throttles.remove(verb) else throttles[verb] = throttled - 1
            val error = withWarnings(verb, context, apiError(429, "TooManyRequests", "Too many requests, please try again later."))
            // A write is never sent again after an answer, as the client's writer; a review, a read, is.
            if (asked != null || attempt == MAX_ATTEMPTS) throw error
            earlier += error
            attempt++
        }
        failures[verb]?.removeFirstOrNull()?.let { throw it }
        return answered(verb, context, block)
    }

    /**
     * The answer of [block] to a call of [verb], with the warnings set for it: handed to the `collectWarnings` of
     * [context] for an answer, and carried by the error the fake answers with.
     */
    private inline fun <R> answered(verb: Verb, context: CoroutineContext?, block: () -> R): R {
        val result = try {
            block()
        } catch (e: KubeException.Api) {
            throw withWarnings(verb, context, e)
        }
        warningHeaders[verb]?.let { headers -> context?.let { KubeWarnings.deliver(it, KubeWarnings.parse(headers)) } }
        return result
    }

    /** [error] as answered with the warnings of [verb], which also go to the `collectWarnings` of [context]. */
    private fun withWarnings(verb: Verb, context: CoroutineContext?, error: KubeException.Api): KubeException.Api {
        val headers = warningHeaders[verb] ?: return error
        val parsed = KubeWarnings.parse(headers)
        context?.let { KubeWarnings.deliver(it, parsed) }
        if (error.warnings.isNotEmpty()) return error
        return KubeException.Api(error.status, error.retryAfterSeconds, parsed.warnings)
    }

    /** The `Warning` header value a Kubernetes server sends for [text]. */
    private fun warningHeader(text: String): String =
        "299 - \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun <E> watchFlow(verb: Verb, path: String, open: () -> FakeWatch<E>): Flow<E> = flow {
        val watch = open()
        call(verb, path, watch.options, currentCoroutineContext()) { }
        watches.update { it + watch }
        currentCoroutineContext()[WatchOpenListener]?.onOpen?.invoke()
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

    private fun store(resource: GroupVersionResource): LinkedHashMap<ObjectKey, KubeObject> = objects.getOrPut(resource) { LinkedHashMap() }

    private fun find(target: ObjectRef): KubeObject = objects[target.resource.resource]?.get(target.key) ?: throw notFound(target)

    private fun fieldsOf(target: ObjectRef): FieldOwners = owners[target.resource.resource]?.get(target.key)?.copy() ?: FieldOwners()

    /** A create, update or patch of [current] to [next], recorded under the field manager of [options]. */
    private fun write(target: ObjectRef, current: KubeObject, written: JsonObject, options: WriteOptions): KubeObject {
        // The object itself does not take a status: that is what the status subresource is for.
        val next = if (target.subresource == null) withStatusOf(current.raw, written) else written
        val fields = fieldsOf(target)
        fields.update(updater(options, target.subresource), current.raw, next)
        val stored = commit(target.resource.resource, target.key, current, next, fields, options.dryRun, keepUnchanged = true)
        return view(stored, target.subresource)
    }

    private fun withStatusOf(current: JsonObject, written: JsonObject): JsonObject =
        current[STATUS]?.let { JsonObject(written + (STATUS to it)) } ?: JsonObject(written - STATUS)

    /** Server-side apply, on the field ownership model described at the class. */
    private fun apply(target: ObjectRef, patch: Patch.Apply, dryRun: Boolean): KubeObject {
        val resource = target.resource.resource
        val subresource = modelled(target.subresource)
        val configuration = KubeJson.parseObject(patch.body, what = "apply configuration")
        val body = KubeObject(configuration)
        val current = objects[resource]?.get(target.key)
        // The type of the configuration must be the target's: of the resource, and of the object when there is one.
        // A Scale has a type of its own.
        val expected = when {
            subresource == SCALE -> SCALE_API_VERSION
            resource.group.isEmpty() -> resource.version
            else -> "${resource.group}/${resource.version}"
        }
        val expectedKind = if (subresource == SCALE) SCALE_KIND else current?.kind
        if (body.apiVersion != expected || body.kind == null || (expectedKind != null && body.kind != expectedKind)) {
            val version = body.apiVersion.orEmpty().let { if ('/' in it) it else "/$it" }
            throw apiError(400, StatusReasons.BAD_REQUEST, "invalid object type: $version, Kind=${body.kind.orEmpty()}")
        }
        if (body.name != target.name) {
            val message = "the name of the object (${body.name.orEmpty()}) does not match the name on the URL (${target.name})"
            throw apiError(400, StatusReasons.BAD_REQUEST, message)
        }
        if (!(body.metadata?.get("managedFields") as? JsonArray).isNullOrEmpty()) {
            throw apiError(400, StatusReasons.BAD_REQUEST, "metadata.managedFields must be nil")
        }
        val owner = FieldOwner(patch.fieldManager, FieldOwner.APPLY, subresource)
        if (current == null) {
            if (subresource != null) throw notFound(target)
            requireOpenNamespace(resource, target.key)
            val identity = buildJsonObject {
                put("apiVersion", body.apiVersion)
                put("kind", body.kind)
                put(
                    "metadata",
                    buildJsonObject {
                        put("name", target.name)
                        target.namespace?.let { put("namespace", it) }
                    },
                )
            }
            val fields = FieldOwners()
            return commit(
                resource,
                target.key,
                previous = null,
                next = fields.apply(owner, identity, JsonObject(configuration - STATUS)),
                fields = fields,
                dryRun = dryRun,
            )
        }
        body.resourceVersion?.let { if (it != current.resourceVersion) throw modified(target) }
        val applied = when (subresource) {
            SCALE -> JsonTree.set(JsonObject(emptyMap()), REPLICAS, scaleReplicas(target, configuration))
            STATUS -> JsonObject(configuration.filterKeys { it == STATUS })
            null -> JsonObject(configuration - STATUS)
            else -> configuration
        }
        val fields = fieldsOf(target)
        val conflicts = fields.conflicts(owner, current.raw, applied, current.apiVersion)
        if (conflicts.isNotEmpty() && !patch.force) throw FakeWriteErrors.fieldManagerConflict(conflicts)
        val next = fields.apply(owner, current.raw, applied)
        return view(commit(resource, target.key, current, next, fields, dryRun, keepUnchanged = true), target.subresource)
    }

    /**
     * The end of every write: managed fields written, validated, stamped and, unless [dryRun], stored.
     * With [keepUnchanged] a write that changes nothing returns [previous] as it is, as the server does for an apply.
     */
    private fun commit(
        resource: GroupVersionResource,
        key: ObjectKey,
        previous: KubeObject?,
        next: JsonObject,
        fields: FieldOwners,
        dryRun: Boolean,
        keepUnchanged: Boolean = false,
    ): KubeObject {
        val managed = fields.toJson((next["apiVersion"] as? JsonPrimitive)?.content)
        var raw = managed?.let { setMetadata(next, "managedFields", it) } ?: JsonTree.remove(next, listOf("metadata", "managedFields"))
        previous?.uid?.let { raw = setMetadata(raw, "uid", JsonPrimitive(it)) }
        raw = generation(raw, previous)?.let { setMetadata(raw, "generation", JsonPrimitive(it)) }
            ?: JsonTree.remove(raw, listOf("metadata", "generation"))
        if (keepUnchanged && previous != null) {
            val version = previous.resourceVersion
            val unchanged = if (version == null) raw else setMetadata(raw, "resourceVersion", JsonPrimitive(version))
            if (unchanged == previous.raw) return previous
        }
        val candidate = KubeObject(raw)
        validators[resource]?.invoke(candidate)?.takeIf { it.isNotEmpty() }?.let { causes ->
            throw FakeWriteErrors.invalid(candidate.kind.orEmpty(), key.name, causes, resource.group)
        }
        val stamped = stamp(raw, previous, dryRun)
        if (!dryRun) {
            // A deleted object goes with the write that removes its last finalizer, and the write answers with its last
            // state. It does not go while something else holds it: the grace period of a pod, the contents of a namespace.
            val released = previous != null && previous.isTerminating && previous.finalizers.isNotEmpty() && stamped.finalizers.isEmpty()
            val waits = (stamped.long("metadata", "deletionGracePeriodSeconds") ?: 0L) > 0L ||
                (resource == NAMESPACES && hasContents(key.name))
            if (released && !waits) {
                remove(resource, key)
            } else {
                store(resource)[key] = stamped
                owners.getOrPut(resource) { HashMap() }[key] = fields
            }
        }
        return stamped
    }

    /**
     * The grace period a delete gives a pod: what the delete asks for, else what the pod asks for, else the default.
     * A pod that no node took has nothing to stop, so its period is 0 whatever was asked.
     */
    private fun podGrace(pod: KubeObject, options: DeleteOptions): Long =
        if (pod.string("spec", "nodeName") == null) {
            0L
        } else {
            options.gracePeriodSeconds ?: pod.long("spec", "terminationGracePeriodSeconds") ?: DEFAULT_POD_GRACE
        }

    /** A namespace as the server marks it on its delete: the finalizer of its contents in the spec, and its phase. */
    private fun terminatingNamespace(raw: JsonObject): JsonObject {
        val spec = raw["spec"] as? JsonObject ?: JsonObject(emptyMap())
        val finalizers = spec["finalizers"] as? JsonArray ?: JsonArray(listOf(JsonPrimitive(NAMESPACE_FINALIZER)))
        val status = raw[STATUS] as? JsonObject ?: JsonObject(emptyMap())
        val marked = raw + ("spec" to JsonObject(spec + ("finalizers" to finalizers))) +
            (STATUS to JsonObject(status + ("phase" to JsonPrimitive(TERMINATING))))
        return JsonObject(marked)
    }

    private fun hasContents(namespace: String): Boolean = objects.values.any { stored -> stored.keys.any { it.namespace == namespace } }

    /** Takes an object out of the store. A terminating namespace that this empties goes with it. */
    private fun remove(resource: GroupVersionResource, key: ObjectKey) {
        store(resource).remove(key)
        owners[resource]?.remove(key)
        val namespace = key.namespace ?: return
        val holder = ObjectKey(null, namespace)
        val held = objects[NAMESPACES]?.get(holder) ?: return
        if (held.isTerminating && held.finalizers.isEmpty() && !hasContents(namespace)) remove(NAMESPACES, holder)
    }

    /** The server's refusal to create something in a namespace that is being deleted. Only for namespaces the store holds. */
    private fun requireOpenNamespace(resource: GroupVersionResource, key: ObjectKey) {
        val namespace = key.namespace ?: return
        if (objects[NAMESPACES]?.get(ObjectKey(null, namespace))?.isTerminating != true) return
        val group = resource.group.takeIf { it.isNotEmpty() }
        val what = if (group == null) resource.resource else "${resource.resource}.$group"
        val cause = StatusCause("NamespaceTerminating", "namespace $namespace is being terminated", "metadata.namespace")
        val status = KubeStatus(
            code = 403,
            status = "Failure",
            reason = StatusReasons.FORBIDDEN,
            message = "$what \"${key.name}\" is forbidden: " +
                "unable to create new content in namespace $namespace because it is being terminated",
            details = StatusDetails(name = key.name, group = group, kind = resource.resource, causes = listOf(cause)),
        )
        throw KubeException.Api(status)
    }

    /**
     * `metadata.generation` of a write: 1 for a new object with a `spec`, one more whenever the `spec` changes, and
     * none for an object without a `spec`. What the client sent does not count.
     */
    private fun generation(next: JsonObject, previous: KubeObject?): Long? = when {
        next["spec"] == null -> previous?.generation
        previous == null -> 1L
        previous.raw["spec"] == next["spec"] -> previous.generation
        else -> (previous.generation ?: 1L) + 1L
    }

    /** What a get of [subresource] shows of [obj]: a `Scale` for `scale`, else the object. */
    private fun view(obj: KubeObject, subresource: String?): KubeObject {
        if (subresource != SCALE) return obj
        return KubeObject(
            buildJsonObject {
                put("kind", "Scale")
                put("apiVersion", "autoscaling/v1")
                put(
                    "metadata",
                    buildJsonObject {
                        for (field in listOf("name", "namespace", "uid", "resourceVersion", "creationTimestamp")) {
                            obj.metadata?.get(field)?.let { put(field, it) }
                        }
                    },
                )
                put("spec", buildJsonObject { put("replicas", obj.long("spec", "replicas") ?: 0) })
                put("status", buildJsonObject { put("replicas", obj.long("status", "replicas") ?: 0) })
            },
        )
    }

    /** The object after [written] was sent to [subresource] of [current]. */
    private fun fromView(current: KubeObject, subresource: String?, written: JsonObject): JsonObject = when (subresource) {
        SCALE -> JsonTree.set(current.raw, REPLICAS, scaleReplicas(current, written))
        STATUS -> written[STATUS]?.let { JsonObject(current.raw + (STATUS to it)) } ?: JsonObject(current.raw - STATUS)
        else -> written
    }

    private fun scaleReplicas(current: KubeObject, scale: JsonObject): JsonElement =
        scaleReplicas(current.kind.orEmpty(), current.name.orEmpty(), scale)

    private fun scaleReplicas(target: ObjectRef, scale: JsonObject): JsonElement = scaleReplicas("Scale", target.name, scale)

    private fun scaleReplicas(kind: String, name: String, scale: JsonObject): JsonElement {
        val replicas = (scale["spec"] as? JsonObject)?.get("replicas") ?: return JsonPrimitive(0)
        val count = (replicas as? JsonPrimitive)?.content?.toLongOrNull()
        if (count == null || count < 0) {
            val text = (replicas as? JsonPrimitive)?.content ?: replicas.toString()
            val cause = StatusCause(
                StatusCauseReasons.FIELD_VALUE_INVALID,
                "Invalid value: $text: must be greater than or equal to 0",
                "spec.replicas",
            )
            throw FakeWriteErrors.invalid(kind, name, listOf(cause))
        }
        return JsonPrimitive(count)
    }

    private fun jsonPatch(document: JsonObject, body: String): JsonObject {
        val operations = KubeJson.parse(body, what = "patch") as? JsonArray
            ?: throw apiError(400, StatusReasons.BAD_REQUEST, "a JSON patch is an array of operations")
        val patched = try {
            JsonPatch.apply(document, operations)
        } catch (e: IllegalArgumentException) {
            throw apiError(422, StatusReasons.INVALID, "the server rejected our request due to an error in our request: ${e.message}")
        }
        return patched as? JsonObject ?: throw apiError(422, StatusReasons.INVALID, "the patched document is not an object")
    }

    private fun updater(options: WriteOptions, subresource: String?): FieldOwner =
        FieldOwner(options.fieldManager ?: defaultFieldManager ?: DEFAULT_FIELD_MANAGER, FieldOwner.UPDATE, modelled(subresource))

    private fun modelled(subresource: String?): String? = subresource?.takeIf { it == SCALE || it == STATUS }

    private fun notFound(target: ObjectRef): KubeException.Api {
        val resource = target.resource.resource
        val what = if (resource.group.isEmpty()) resource.resource else "${resource.resource}.${resource.group}"
        val details = StatusDetails(name = target.name, group = resource.group.takeIf { it.isNotEmpty() }, kind = resource.resource)
        return KubeException.Api(
            KubeStatus(
                code = 404,
                status = "Failure",
                reason = StatusReasons.NOT_FOUND,
                message = "$what \"${target.name}\" not found",
                details = details,
            ),
        )
    }

    private fun modified(target: ObjectRef): KubeException.Api =
        FakeWriteErrors.modified(target.resource.resource.resource, target.name, target.resource.resource.group)

    /** 409 of an update whose body names another uid than the stored object's: it was deleted and created again. */
    private fun uidMismatch(target: ObjectRef, sent: String, stored: String?): KubeException.Api {
        val resource = target.resource.resource
        val what = if (resource.group.isEmpty()) resource.resource else "${resource.resource}.${resource.group}"
        return KubeException.Api(
            KubeStatus(
                code = 409,
                status = "Failure",
                reason = StatusReasons.CONFLICT,
                message = "Operation cannot be fulfilled on $what \"${target.name}\": Precondition failed: UID in precondition: $sent, " +
                    "UID in object meta: ${stored.orEmpty()}",
                details = StatusDetails(name = target.name, group = resource.group.takeIf { it.isNotEmpty() }, kind = resource.resource),
            ),
        )
    }

    private fun preconditionFailed(
        kind: String,
        name: String,
        what: String,
        expected: String,
        actual: String?,
        hint: String,
    ): KubeException.Api =
        KubeException.Api(
            KubeStatus(
                code = 409,
                status = "Failure",
                reason = StatusReasons.CONFLICT,
                message = "Operation cannot be fulfilled on $kind \"$name\": the $what in the precondition ($expected) does not match " +
                    "the $what in record (${actual.orEmpty()}). The object might have been $hint",
                details = StatusDetails(name = name, kind = kind),
            ),
        )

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
        var result = obj.raw
        if (obj.uid == null) result = setMetadata(result, "uid", JsonPrimitive("uid-$counter"))
        if (!keepVersion || obj.resourceVersion == null) result = setMetadata(result, "resourceVersion", JsonPrimitive(counter.toString()))
        return if (result === obj.raw) obj else KubeObject(result)
    }

    /**
     * The uid and resource version of a write. A dry run does not count: its answer keeps the version of
     * [previous], and has none for an object that would be created, as on the server.
     */
    private fun stamp(raw: JsonObject, previous: KubeObject?, dryRun: Boolean): KubeObject {
        val number = if (dryRun) counter + 1 else ++counter
        var result = raw
        if (KubeObject(result).uid == null) result = setMetadata(result, "uid", JsonPrimitive("uid-$number"))
        val version = if (dryRun) previous?.resourceVersion else number.toString()
        result = version?.let { setMetadata(result, "resourceVersion", JsonPrimitive(it)) }
            ?: JsonTree.remove(result, listOf("metadata", "resourceVersion"))
        return KubeObject(result)
    }

    private fun setMetadata(raw: JsonObject, field: String, value: JsonElement): JsonObject {
        val metadata = raw["metadata"] as? JsonObject ?: JsonObject(emptyMap())
        return JsonObject(raw + ("metadata" to JsonObject(metadata + (field to value))))
    }

    private fun apiError(code: Int, reason: String, message: String): KubeException.Api =
        KubeException.Api(KubeStatus(code = code, status = "Failure", reason = reason, message = message))

    public companion object {
        /** The field manager of writes that name none, on a fake without a default one. The API server takes the `User-Agent` up to its first `/` then. */
        public const val DEFAULT_FIELD_MANAGER: String = "unknown"

        /** The default of [server]: a name that resolves nowhere. */
        public const val DEFAULT_SERVER: String = "https://fake.kube-kmp.invalid"

        /** The attempts of a throttled write, as `RetryPolicy().maxAttempts`. */
        private const val MAX_ATTEMPTS = 3
        private const val EXEC = "exec"
        private const val PORT_FORWARD = "portforward"
        private const val SCALE = "scale"
        private const val SCALE_API_VERSION = "autoscaling/v1"
        private const val SCALE_KIND = "Scale"
        private const val STATUS = "status"
        private const val FOREGROUND_FINALIZER = "foregroundDeletion"
        private const val ORPHAN_FINALIZER = "orphan"
        private const val DELETION_TIMESTAMP = "1970-01-01T00:00:00Z"
        private const val DEFAULT_POD_GRACE = 30L
        private const val NAMESPACE_FINALIZER = "kubernetes"
        private const val TERMINATING = "Terminating"
        private val NAMESPACES = GroupVersionResource("", "v1", "namespaces")
        private val PODS = GroupVersionResource("", "v1", "pods")
        private val REPLICAS = listOf("spec", "replicas")
    }

    private data class ExecKey(val namespace: String?, val name: String, val container: String?)

    private data class PortForwardKey(val namespace: String?, val name: String, val port: Int?)

    private data class LogKey(val namespace: String?, val name: String, val container: String?, val previous: Boolean)

    private class LogScript(val lines: List<LogLine>, val failure: Throwable?)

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
