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
 * obtained from a client that already exists, with `client.writer(check)` of kube-kmp-client and every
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
 * [InvalidPathException] for a reference it cannot use, and [IllegalArgumentException] for a target or options it never
 * sends. An update, a patch and a delete go to an object or to a subresource of its own such as `scale` or `status`: a
 * target with the subresource `exec`, `attach`, `portforward` or `proxy` is refused, because it reaches into a pod or a
 * node instead of the API server's objects.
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
 * **What a failure says about the cluster.** For an app that keeps a record of its writes:
 *
 * | The call ended with | What happened |
 * | --- | --- |
 * | `NotSent`; `Transport` with `Unreachable` or a `Timeout` of `CONNECT`; [KubeClientClosedException] with `maybeSent` false; [KubeFenceRefusedException]; [InvalidPathException], [IllegalArgumentException] | Nothing was sent |
 * | `Unauthenticated`; `Api` with a 4xx code | Not applied: it was not sent for want of credentials, or the server or a webhook refused it. Not so for [deleteCollection]: a 4xx may come after part of the matches was deleted, so list again |
 * | `Decode`; `Transport` with `ResponseTooLarge` | Something answered with success, and the answer could not be read. Unknown, likely applied (a dry run changed nothing): the answer may also be that of a proxy in front of the cluster, such as its login page. Read the object before you repeat it |
 * | Every other `Transport`, such as `ConnectionLost` or a `Timeout` of `READ` or `REQUEST`; `Api` with a 5xx code; [KubeClientClosedException] with `maybeSent` true; a cancellation after the call began | Unknown: it may have been applied. Read the object before you repeat it |
 *
 * New failures come in minor releases: treat one you do not know as unknown.
 *
 * [delete] and [deleteCollection] do not fail with `Decode` for an answer of success that is no JSON object. They return
 * [DeleteResult.Deleted] without details in its status, or [DeleteCollectionResult.Unlisted] without a status. That is
 * the `Decode` row of the table, unknown and likely applied, and not a confirmed delete: it may be the login page of a
 * proxy. Read the object, or list, before you record it as deleted.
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
     */
    public suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions = CreateOptions()): KubeObject

    /**
     * Replaces the object or the subresource of [target] (PUT). Fails with [KubeException.Api.isConflict] when
     * `metadata.resourceVersion` of [obj] is stale; without one nothing protects the changes of others, see
     * [UpdateOptions]. Returns the object as stored, or as it would be with dry run.
     */
    public suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions = UpdateOptions()): KubeObject

    /**
     * Patches the object or the subresource of [target] and returns the patched object, or what it would be with
     * dry run. [Patch.Apply] is server-side apply, see there.
     */
    public suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions = PatchOptions()): KubeObject

    /**
     * Deletes one object. [DeleteOptions] carry grace period, propagation policy, preconditions and dry run.
     * Dependents are deleted in the background unless [DeleteOptions.propagationPolicy] says otherwise.
     *
     * The answer is a `Status` or the object, see [DeleteResult]; an answer with the object does not mean that the
     * object still exists, and a [DeleteResult.Deleted] without details may be the answer of a proxy. An answer past the client's limits fails with `KubeException.Decode` (`overLimit`) or with
     * `ResponseTooLarge`: the delete was likely accepted all the same, and a read tells whether the object is gone.
     */
    public suspend fun delete(target: ObjectRef, options: DeleteOptions = DeleteOptions()): DeleteResult

    /**
     * Deletes every object of [target] that matches the selectors of [list]. [target] must not be all namespaces.
     *
     * [list] must name a label or a field selector. To delete every object of [target], as `kubectl delete --all`
     * does, pass `ListOptions()` and `everything = true`. Before any I/O the call throws [IllegalArgumentException]
     * without either, with both, and for a selector that is empty, blank or only commas, because the server reads such
     * a selector as "every object": a selector built from an empty text field must not empty a namespace.
     *
     * [ListOptions.limit] and [ListOptions.continueToken] are never sent, whatever [list] holds: a server that gets
     * a page size with a delete deletes that one page and stops, and a bulk delete would silently end after the
     * first 500 objects. One call deletes every match.
     *
     * Returns the objects the server reports as deleted, in one answer bounded by the body limit; with dry run,
     * the objects that would be deleted, which is the preview and the count of a bulk delete. See
     * [DeleteCollectionResult] for a server that does not list them. An answer over the body limit fails with
     * `ResponseTooLarge`, and the delete has likely happened: the error is about the answer. List again.
     *
     * The server deletes the matches one by one and answers with the first error, for example the 403 of a webhook that
     * refuses one of them. So any failure, also an `Api` with a 4xx code, may come after a part was deleted: list again.
     */
    public suspend fun deleteCollection(
        target: CollectionRef,
        list: ListOptions,
        options: DeleteOptions = DeleteOptions(),
        everything: Boolean = false,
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
