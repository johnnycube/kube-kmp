package io.github.johnnycube.kubekmp.core

/**
 * kube-kmp's run-time fence refused a request of a client: a fault of the library; nothing was sent; not retried.
 *
 * On the OkHttp engines of kube-kmp a request leaves only as a read of a client with its mark, as a write of a writer
 * with its gate, or as a request of the OIDC client (`SendGates`). A request of a `KtorKubeClient` that the fence
 * refuses ends its call with this exception: nothing of the call was sent, so the cluster is as it was, and the
 * cause is a bug in kube-kmp, never the network, the server or the caller's check. Nothing tries it again.
 *
 * Not a [KubeException], on purpose: a `catch (e: KubeException)` around a call must not take a bug of the library
 * for an answer of the cluster. An [IllegalStateException], as the refusal was before 0.3.0 was released, so a catch
 * of that still catches it. Show it as an internal error and report it; do not retry the call.
 *
 * One exception to it: a refused request of the OIDC client (`KtorOidcClient`) stays `OidcHttpProblem.TRANSPORT`,
 * the one failure type the session logic handles, see there.
 *
 * The message is fixed and never names the request.
 */
public class KubeFenceRefusedException : IllegalStateException(
    "kube-kmp's fence refused a request of the client: a fault of kube-kmp; nothing was sent",
)

/**
 * A call of a client that is closed, or that was closed while the call ran.
 *
 * [maybeSent] says what that means for the cluster:
 * - false: the client was closed before the call handed a request to its engine, so nothing of this call was sent.
 *   Every call of a client after its `close` fails so, a write before its check is asked.
 * - true: the call had handed a request to the engine when the client was closed and cancelled it. The request may
 *   have reached the server, and a write may have been applied, or not: the outcome is unknown. Read before you
 *   repeat a write, as after `TransportFailure.ConnectionLost`.
 *
 * Not a [KubeException]: the close is the owner's own act, not an answer of the cluster. An [IllegalStateException],
 * as before 0.3.0, so a catch of that still catches it. A cancellation of the caller stays a cancellation: this is
 * thrown only when the client's close cut the call short and the caller is still active.
 */
public class KubeClientClosedException(
    /** True when a request of the call may have reached the server; false when certainly nothing was sent. */
    public val maybeSent: Boolean,
) : IllegalStateException(
    if (maybeSent) {
        "The client was closed during the call; a request of it may have been sent"
    } else {
        "The client is closed; nothing was sent"
    },
)
