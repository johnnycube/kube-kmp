package io.github.johnnycube.kubekmp.writes

import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeFenceRefusedException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardOptions

/**
 * The writes of one `KubeClient`: every call that changes a cluster or runs code in it.
 *
 * **One session for reads and writes.** A writer is not a client of its own and has no login of its own. It is
 * obtained from a client that already exists, with `client.writer(check)` of kube-kmp-client (from 0.3.0), and every
 * call goes through that client's pipeline:
 * - the same server and the same TLS settings: trust, CA pins, server name and client certificate;
 * - the same credential source and the same credentials;
 * - the same engine and connection pool, timeouts and limits.
 *
 * Getting a writer never logs in, never asks for a credential, never opens a connection and never builds a second
 * client: a session that can read can write, as far as RBAC allows. Nothing in kube-kmp-writes takes a server, a
 * credential, a TLS setting or an engine, and nothing in it builds a writer; `WritesArtifactTest` holds the artifact to
 * that. An implementation must be such a view of an existing client. A writer owns nothing and has no `close`:
 * closing its client ends it, and its calls then fail as the client's do, with [KubeClientClosedException]:
 * `maybeSent` false for a call after the close (nothing sent, the check not asked), true for a call the close cut
 * short after it had handed a request to the engine (the outcome is unknown: read before you repeat it).
 *
 * **The check.** The writer asks its [SendCheck] right before each attempt of each call leaves, after the credentials
 * of that attempt are resolved and after every wait of the client, and before every WebSocket upgrade. A refusal ends
 * the call with [KubeException.NotSent]; nothing of it was sent, and it is not tried again. See [SendCheck].
 *
 * **Guarantees of the client that hold for its writer unchanged:** credentials only over `https`, redirects never
 * followed, every failure a [KubeException], cancellation never wrapped. Before any I/O a call throws
 * [InvalidPathException] for a reference it cannot use and [IllegalArgumentException] for an object it must not write
 * ([KubeObject.truncated], see [create]).
 * **Sent once.** kube-kmp never sends a write again after the server answered it, whatever the answer: a 429, a 401
 * (an admission webhook may refuse with either, and run again if the write came back), a 5xx. The call fails with that
 * answer; whether to send the write again is the caller's decision, after asking the user. A new attempt follows only
 * a failure the client can prove came before the request left: the connect failed. For a write, an exec and a
 * port-forward `TransportFailure.Unreachable` and a `Timeout` of the `CONNECT` phase mean exactly that, nothing of it
 * left; a failure the engine cannot prove so (a reset connection whose cause was an earlier refused connect, iOS's "not
 * connected to the internet" for a request under way) is reported as `TransportFailure.ConnectionLost`. The check is
 * asked again for the new attempt, with the failure in [OutgoingWrite.earlierFailures]. After a 401 that is the API server's refusal of the
 * credentials (`KubeException.Api.isCredentialRejection`) the client asks the credential source once for renewed
 * credentials, for the next request, and fails with `KubeException.Unauthenticated` (`credentialsRenewed` says whether
 * there are new ones); after any other 401 it does not ask the source. When the connection breaks after a write was
 * sent, or a read or request timeout ends it, the call fails with `TransportFailure.ConnectionLost` or that `Timeout`
 * and the write is not sent again: the server may or may not have applied it, so read the object before you repeat
 * it. A dry run is a write like any other here: it runs admission too. The writes return what the server answered, so a dry run
 * (`WriteOptions.dryRun`, `DeleteOptions.dryRun`, sent as `dryRun=All`) gives the object to compare with the live one.
 *
 * **A fault of kube-kmp.** On the OkHttp engines a request leaves only through kube-kmp's fence (a read, or a write
 * with its gate). A call whose request the fence refuses fails with [KubeFenceRefusedException], never with a
 * [KubeException]: nothing of it was sent, and the cause is a bug in kube-kmp, not the network, the server or the
 * check. It is not tried again.
 *
 * The three ways a write fails outside [KubeException], each an [IllegalStateException] of its own type:
 * - [KubeFenceRefusedException]: nothing was sent; a bug of kube-kmp.
 * - [KubeClientClosedException] with `maybeSent` false: the client was closed before; nothing was sent.
 * - [KubeClientClosedException] with `maybeSent` true: the client was closed while the write ran; unknown outcome.
 *
 * Only kube-kmp implements this interface ([KubeHandleImplementation]): new members, a write verb or a subresource,
 * come in minor releases. The opt-in to [KubeWriteApi] is for using a writer and does not cover implementing one.
 */
@KubeWriteApi
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface KubeWriter {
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
     * dry run. [Patch.Apply] is server-side apply, see there.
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

    /**
     * Runs a command in a container of [pod] and hands the open session to [block]:
     * `GET /api/v1/namespaces/{ns}/pods/{name}/exec`, upgraded to a WebSocket with `v5.channel.k8s.io` or, from an
     * older server, `v4.channel.k8s.io` (see [ExecOptions.protocols]). Returns what [block] returns.
     *
     * [pod] must be the pod itself, an [ObjectRef] of the core `v1` `pods` resource without subresource; anything else
     * throws [InvalidPathException] before any I/O. The check is asked before the upgrade, which is sent once: a 401 or
     * any other refusal of it ends the call, so a command never starts twice; nothing is retried after the upgrade. On
     * the engines of kube-kmp's OkHttp factory that holds for OkHttp's own resend too (after a `503` with
     * `Retry-After: 0`), which the engine stops before it is written; other engines are not covered by that.
     *
     * The session lives while [block] runs: when it returns, throws or is cancelled, the connection is closed, and a
     * command still running loses its input and output. See [ExecSession] for backpressure, errors and what each
     * call does after the end.
     */
    public suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R

    /**
     * Opens one TCP connection to a port of [pod] and hands it to [block]:
     * `GET /api/v1/namespaces/{ns}/pods/{name}/portforward?ports={port}`, upgraded to a WebSocket with
     * `v4.channel.k8s.io`. Returns what [block] returns.
     *
     * One call is one connection. [pod] must be the pod itself, as for [exec]. The check is asked before the upgrade,
     * which is sent once, as for [exec]; a local port forward over this writer asks it again for each connection it
     * accepts.
     *
     * The connection lives while [block] runs: when it returns, throws or is cancelled, the WebSocket is closed, and
     * the kubelet closes the connection in the pod. See [PortForwardConnection] for backpressure and the end of the
     * stream.
     */
    public suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R
}
