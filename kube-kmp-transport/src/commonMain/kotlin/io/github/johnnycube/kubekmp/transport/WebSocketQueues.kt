package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext

/**
 * What the client has to know of an engine's WebSockets that Ktor does not say.
 *
 * [queuedBytes]: what an engine holds for sending on a WebSocket, for the client's send backpressure. Ktor hands every
 * outgoing frame to the engine at once; an engine that queues instead of waiting for the network (OkHttp) would hold
 * any amount, so the client waits while [queuedBytes] is over its bound.
 *
 * [abort]: an engine that queues what it receives (OkHttp) cannot slow a server down either, and a normal close leaves
 * it receiving until the server answers.
 */
@InternalKubeKmpApi
public object WebSocketQueues {
    /**
     * The bytes the engine queued and has not written yet on the WebSocket of the call with [context] (the
     * session's `coroutineContext`), or null when the engine does not say or the connection is gone. Engines whose
     * sends wait for the network (CIO, Darwin) answer null: Ktor's bounded outgoing channel holds them back.
     */
    public fun queuedBytes(context: CoroutineContext): Long? = context[Job]?.let(::platformQueuedBytes)

    /**
     * Ends the WebSocket of the call with [context] at once, without a close message, and stops the engine from
     * receiving more on it. False when the engine has no such call of its own or the connection is gone: cancelling
     * the session then ends it.
     */
    public fun abort(context: CoroutineContext): Boolean = context[Job]?.let(::platformAbort) ?: false

    /**
     * Whether [engine] takes a limit for the size of a frame, which it then checks before it reads the frame into
     * memory. OkHttp's takes none and fails when one is set. [engine] is a Ktor `HttpClientEngine`, which common code of
     * this module does not know.
     */
    public fun takesFrameLimit(engine: Any): Boolean = platformTakesFrameLimit(engine)
}

/** The platform part of [WebSocketQueues.queuedBytes]. */
internal expect fun platformQueuedBytes(call: Job): Long?

/** The platform part of [WebSocketQueues.abort]. */
internal expect fun platformAbort(call: Job): Boolean

/** The platform part of [WebSocketQueues.takesFrameLimit]. */
internal expect fun platformTakesFrameLimit(engine: Any): Boolean
