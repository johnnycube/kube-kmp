package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.FrameSocket
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/**
 * A Ktor WebSocket session as a [FrameSocket]. After the upgrade every failure of the connection is
 * [TransportFailure.ConnectionLost]: the engine's exception is not kept, as for every other engine failure.
 *
 * Ktor closes its frame channels with a [CancellationException] as cause when the connection ends (OkHttp's close
 * of the session); that is a lost connection, not the cancellation of the caller, which is told apart with
 * [ensureActive].
 */
internal class KtorFrameSocket(
    private val session: DefaultClientWebSocketSession,
    override val subprotocol: String?,
    private val limits: TransportLimits,
) : FrameSocket {
    private var fragments: ByteArray? = null

    override suspend fun receive(): ByteArray? {
        while (true) {
            val result = session.incoming.receiveCatching()
            val frame = result.getOrNull() ?: return result.exceptionOrNull()?.let { throw lost(it) }
            when (frame) {
                is Frame.Binary -> whole(frame)?.let { return it }
                is Frame.Close -> return null
                else -> Unit // Text, ping and pong: not part of the channel protocols.
            }
        }
    }

    /** The message once its last fragment arrived, or null while more are to come. */
    private fun whole(frame: Frame.Binary): ByteArray? {
        val joined = fragments?.let { it + frame.data } ?: frame.data
        if (joined.size > limits.maxWebSocketFrameBytes + 1) {
            throw KubeException.Transport(
                TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, limits.maxWebSocketFrameBytes.toLong()),
                "A WebSocket message was larger than ${limits.maxWebSocketFrameBytes} bytes",
            )
        }
        if (!frame.fin) {
            fragments = joined
            return null
        }
        fragments = null
        return joined
    }

    override suspend fun send(frame: ByteArray) {
        try {
            session.outgoing.send(Frame.Binary(true, frame))
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw lost(e)
        } catch (e: Exception) {
            throw lost(e)
        }
    }

    override suspend fun close() {
        try {
            session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
        } catch (e: CancellationException) {
            // Called in a NonCancellable context: this is the channel of a connection that is gone already.
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            // Gone already: nothing to close.
        }
    }

    private suspend fun lost(cause: Throwable): KubeException {
        if (cause is KubeException) return cause
        currentCoroutineContext().ensureActive()
        return KubeException.Transport(TransportFailure.ConnectionLost, "The WebSocket connection broke (${cause::class.simpleName})")
    }
}
