package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttpConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.ConcurrentHashMap

internal actual fun platformQueuedBytes(call: Job): Long? = OkHttpWebSockets.open[call]?.queueSize()

internal actual fun platformAbort(call: Job): Boolean {
    val webSocket = OkHttpWebSockets.open[call] ?: return false
    webSocket.cancel()
    return true
}

internal actual fun platformTakesFrameLimit(engine: Any): Boolean = (engine as? HttpClientEngine)?.config !is OkHttpConfig

/**
 * The WebSocket factory of the engines of [OkHttpEngineFactory]. It makes OkHttp's send queue visible and keeps it
 * from overflowing:
 *
 * - OkHttp's `send` never waits: it queues the message and returns. Ktor calls it for every frame at once, so a
 *   peer that reads slower than the client writes would let the queue grow. Each WebSocket is kept here under the
 *   call's [Job] (Ktor's session is the listener, and its coroutine context is the call's), so
 *   [WebSocketQueues.queuedBytes] can read its `queueSize()` and the client wait while it is over its bound.
 * - Past [OKHTTP_MAX_QUEUE_BYTES] OkHttp refuses a message and starts a normal close (1001), and Ktor ignores the
 *   refusal: the rest of the data would be lost while the session ends like a clean one. A message that would not
 *   fit fails the WebSocket instead ([WebSocket.cancel]), which the client reports as a lost connection.
 * - A normal close leaves OkHttp receiving until the server answers it, for up to a minute, and Ktor's session would
 *   queue all of that. What arrives after the call ended is dropped here.
 */
internal class OkHttpWebSockets(internal val delegate: WebSocket.Factory) : WebSocket.Factory {
    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        val call = (listener as? CoroutineScope)?.coroutineContext?.get(Job)
        val tracking = if (call == null) listener else Forgetting(call, listener)
        val webSocket = Bounded(delegate.newWebSocket(request, tracking))
        if (call != null) {
            open[call] = webSocket
            call.invokeOnCompletion { open.remove(call) }
        }
        return webSocket
    }

    /** Refuses a message OkHttp would refuse by failing the WebSocket, never by a normal close. */
    private class Bounded(private val webSocket: WebSocket) : WebSocket by webSocket {
        override fun send(text: String): Boolean = fits(text.length.toLong() * MAX_UTF8_BYTES_PER_CHAR) && webSocket.send(text)

        override fun send(bytes: ByteString): Boolean = fits(bytes.size.toLong()) && webSocket.send(bytes)

        private fun fits(size: Long): Boolean {
            if (webSocket.queueSize() + size <= OKHTTP_MAX_QUEUE_BYTES) return true
            webSocket.cancel()
            return false
        }
    }

    /**
     * Forgets the WebSocket of [call] once it is closed or failed, so nobody waits on its queue any more, and drops the
     * messages that arrive after the call ended, which nobody reads.
     */
    private class Forgetting(private val call: Job, private val listener: WebSocketListener) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(webSocket, response)

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (call.isActive) listener.onMessage(webSocket, text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (call.isActive) listener.onMessage(webSocket, bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.onClosing(webSocket, code, reason)

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            open.remove(call)
            listener.onClosed(webSocket, code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            open.remove(call)
            listener.onFailure(webSocket, t, response)
        }
    }

    internal companion object {
        /** The open WebSockets by the [Job] of their call. */
        val open = ConcurrentHashMap<Job, WebSocket>()

        /** OkHttp's `RealWebSocket.MAX_QUEUE_SIZE`: 16 MiB. */
        const val OKHTTP_MAX_QUEUE_BYTES = 16L * 1024 * 1024

        private const val MAX_UTF8_BYTES_PER_CHAR = 3
    }
}
