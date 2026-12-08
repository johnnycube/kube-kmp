package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext

/**
 * What an engine holds for sending on a WebSocket, for the client's send backpressure. Ktor hands every outgoing
 * frame to the engine at once; an engine that queues instead of waiting for the network (OkHttp) would hold any
 * amount, so the client waits while [queuedBytes] is over its bound.
 */
@InternalKubeKmpApi
public object WebSocketQueues {
    /**
     * The bytes the engine queued and has not written yet on the WebSocket of the call with [context] (the
     * session's `coroutineContext`), or null when the engine does not say or the connection is gone. Engines whose
     * sends wait for the network (CIO, Darwin) answer null: Ktor's bounded outgoing channel holds them back.
     */
    public fun queuedBytes(context: CoroutineContext): Long? = context[Job]?.let(::platformQueuedBytes)
}

/** The platform part of [WebSocketQueues.queuedBytes]. */
internal expect fun platformQueuedBytes(call: Job): Long?
