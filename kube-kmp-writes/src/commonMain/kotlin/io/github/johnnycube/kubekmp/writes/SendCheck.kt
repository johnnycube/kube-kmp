package io.github.johnnycube.kubekmp.writes

/**
 * The caller's last word on a write, asked by the client right before each attempt of it leaves.
 *
 * When it is asked, for every write of a [KubeWriter]:
 * - after the credentials of that attempt are resolved, a refresh included, and right before the engine gets the
 *   request;
 * - before every further attempt, so also after the client waited on a `Retry-After` of a 429, after the refresh
 *   that follows a 401, and after a slow credential source;
 * - before every WebSocket upgrade of an exec or a port-forward, and so before each connection of a local port
 *   forward.
 *
 * Reads never ask it.
 *
 * [allows] gets exactly what is about to leave, see [OutgoingWrite]. False ends the call with `KubeException.NotSent`
 * (`REFUSED`): nothing of that attempt is sent, no earlier attempt was applied (the client tries again only after an
 * attempt that failed to connect, or that the server refused with a 401 or a 429 before it applied anything), and the
 * client neither tries again nor turns to the credential source. A check that throws an `Exception` counts as false
 * (`CHECK_FAILED`, with what it threw as the cause); a cancellation it throws stays a cancellation, and an `Error`
 * (an `AssertionError`, the `NotImplementedError` of `TODO()`) propagates unchanged: in both cases nothing of the
 * attempt is sent either. There is no grace: a check that turns false while
 * the client waits stops the write, also when it was true for the first attempt.
 *
 * It runs on the request's coroutine, synchronously, so it must be quick and must not block. It is not `suspend` on
 * purpose: a check answers yes or no about the request in front of it. It cannot start a login, ask the user or fetch
 * a credential, so a write leaves with the session the client already has, or not at all.
 *
 * What may be left after the check, before the request is on the wire:
 * - the engine's own queue. The OkHttp engines of kube-kmp run up to 256 calls per host at a time on an engine that
 *   the clients of one cluster share, and a watch holds its call for minutes, so a write may wait there behind other
 *   calls; Darwin's URL session on iOS queues as it likes, and so may an engine built elsewhere;
 * - the TCP connect and the TLS handshake of the attempt, bounded by the connect timeout.
 *
 * A check that must hold at the instant the request leaves cannot rely on being asked later than this.
 */
public fun interface SendCheck {
    /** True to let [write] leave now; false, or a throw, to stop it with nothing sent. */
    public fun allows(write: OutgoingWrite): Boolean

    /** The check for callers without a policy of their own. */
    public companion object {
        /** Allows every write: what the write calls of kube-kmp 0.2.0 did. */
        public val Always: SendCheck = SendCheck { true }
    }
}
