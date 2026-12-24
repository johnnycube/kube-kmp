package io.github.johnnycube.kubekmp.writes

/**
 * The caller's last word on a write, asked by the client right before each attempt of it leaves.
 *
 * When it is asked, for every write of a [KubeWriter]:
 * - after the credentials of that attempt are resolved, and right before the engine gets the request;
 * - before every further attempt, after the client's backoff. There is one only after an attempt that provably never
 *   left (the connect failed); the client never sends a write again after the server answered it, whatever the
 *   answer (a 401, a 429, any other), nor after a failure it cannot prove came before the request left.
 *   [OutgoingWrite.earlierFailures] says what failed before;
 * - after a slow credential source;
 * - before every WebSocket upgrade of an exec or a port-forward, and so before each connection of a local port
 *   forward. An upgrade is tried once.
 *
 * Reads never ask it.
 *
 * [allows] gets exactly what is about to leave, see [OutgoingWrite]. False ends the call with `KubeException.NotSent`
 * (`REFUSED`): nothing of that attempt is sent, no earlier attempt reached the server (the client tries again only
 * after an attempt that failed to connect), and the client neither tries again nor turns to the credential source. A
 * check that throws an `Exception` counts as false (`CHECK_FAILED`, with what it threw as the cause); a cancellation
 * it throws stays a cancellation, and an `Error`
 * (an `AssertionError`, the `NotImplementedError` of `TODO()`) propagates unchanged: in both cases nothing of the
 * attempt is sent either. There is no grace: a check that turns false while the client waits stops the write, also
 * when it was true for the first attempt.
 *
 * The contract of a check, the same in kube-kmp and talos-kmp: it may be asked more than once per attempt, and from
 * any thread, so it must be idempotent (the same answer for the same state, whatever it was asked before), free of
 * side effects (it does not count, log as an action or consume anything when asked), and thread-safe. A write is
 * sent only if every asking of its attempt said yes.
 *
 * It runs synchronously, so it must be quick and must not block. It is not `suspend` on purpose: a check answers yes
 * or no about the request in front of it. It cannot start a login, ask the user or fetch a credential, so a write
 * leaves with the session the client already has, or not at all.
 *
 * Where a request leaves the engine's queue. An engine may hold a request in a queue of its own after the client handed
 * it over: the OkHttp engines of kube-kmp run up to 256 calls per host at a time on an engine that the clients of one
 * cluster share, so a write may wait behind other calls there. On those engines (JVM and Android) the check is asked a
 * second time for the same attempt, with the same [OutgoingWrite], when the engine lets the request out of its queue,
 * right before it connects, on the engine's thread. A refusal there ends the call the same way, and nothing of it is
 * sent. Darwin's URL session on iOS, the CIO engine of
 * plain `http` clusters and an engine built elsewhere have no such hook: there the first asking is the last one, and
 * the request may still wait in their queue after it.
 *
 * What is left after the last asking, before the request is on the wire:
 * - the DNS lookup of a server given by host name, bounded only by the call's own timeout;
 * - a TCP connect to each address the name resolved to, in turn until one answers, each bounded by the connect
 *   timeout, and the TLS handshake;
 * - a new connection, the same way, when the open ones already carry as many HTTP/2 streams as the server allows;
 * - on an engine without the hook above, its queue.
 *
 * A check that must hold at the instant the request leaves cannot rely on being asked later than this.
 */
public fun interface SendCheck {
    /**
     * True to let [write] leave now; false, or a throw, to stop it with nothing sent.
     *
     * Answer false for what the check does not know. [WriteKind] and [TrustKind] get new constants in minor releases, so
     * the `else` of a `when` over them is false: a check written for today's writes must not allow tomorrow's by accident.
     */
    public fun allows(write: OutgoingWrite): Boolean

    /** The check for callers without a policy of their own. */
    public companion object {
        /** Allows every write: what the write calls of kube-kmp 0.2.0 did. */
        public val Always: SendCheck = SendCheck { true }
    }
}
