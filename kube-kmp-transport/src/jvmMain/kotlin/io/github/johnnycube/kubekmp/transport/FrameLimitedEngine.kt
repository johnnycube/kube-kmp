package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import io.ktor.websocket.WebSocketSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.CoroutineContext

/**
 * [delegate], a CIO engine, with a limit of [maxFrameBytes] on every WebSocket frame, the first included.
 *
 * CIO starts to read a WebSocket without a limit, and Ktor's WebSockets plugin sets one only when the client takes the
 * session. A frame that arrives together with the answer to the upgrade can be read before that, and Ktor then takes as
 * much memory as its header says, up to 2 GiB.
 *
 * Here the limit is set as soon as CIO has made the session, and before its reader runs: each call has a dispatcher that
 * runs one piece of work at a time, and CIO makes the session and returns it in one piece, so the reader it started waits
 * for its turn until [execute] is done.
 */
@OptIn(InternalAPI::class)
internal class FrameLimitedEngine(private val delegate: HttpClientEngine, private val maxFrameBytes: Long) : HttpClientEngine {
    override val config: HttpClientEngineConfig get() = delegate.config

    override val dispatcher: CoroutineDispatcher get() = delegate.dispatcher

    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> get() = delegate.supportedCapabilities

    /** Asked once for each call, by Ktor's `createCallContext`: each gets a dispatcher of its own, over the engine's. */
    override val coroutineContext: CoroutineContext
        get() = delegate.coroutineContext + delegate.dispatcher.limitedParallelism(1)

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val response = delegate.execute(data)
        (response.body as? WebSocketSession)?.maxFrameSize = maxFrameBytes
        return response
    }

    override fun close() = delegate.close()
}
