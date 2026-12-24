package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.FrameSocket
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.transport.WebSocketQueues
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A Ktor WebSocket session as a [FrameSocket]. After the upgrade every failure of the connection is
 * [TransportFailure.ConnectionLost]: the engine's exception is not kept, as for every other engine failure.
 *
 * Ktor closes its frame channels with a [CancellationException] as cause when the connection ends (OkHttp's close
 * of the session); that is a lost connection, not the cancellation of the caller, which is told apart with
 * [ensureActive].
 *
 * Only a close with code 1000 (normal) is the end of the stream; any other code (1001 going away, 1011 server
 * error, 1006 closed without close message) is a lost connection.
 *
 * Backpressure on [send]: the session's outgoing channel holds [OUTGOING_FRAMES] messages (KtorKubeClient), so
 * [send] waits while an engine that waits for the network (CIO, Darwin) is behind. OkHttp does not wait, it queues;
 * [send] waits while its queue holds more than [MAX_ENGINE_QUEUE_BYTES] ([WebSocketQueues]). A message the engine
 * refuses fails the connection.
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
            val frame = result.getOrNull() ?: return result.exceptionOrNull()?.let { throw lost(it) } ?: closed(null)
            when (frame) {
                is Frame.Binary -> whole(frame)?.let { return it }
                is Frame.Close -> return closed(frame.readReason())
                else -> Unit // Text, ping and pong: not part of the channel protocols.
            }
        }
    }

    /**
     * Null for a normal close, else throws [TransportFailure.ConnectionLost] with the code. OkHttp keeps the close
     * message from the frames and completes the session's close reason before it closes the channel; CIO completes
     * it just after, hence the short wait.
     */
    private suspend fun closed(frameReason: CloseReason?): ByteArray? {
        val reason = frameReason ?: try {
            withTimeoutOrNull(CLOSE_REASON_WAIT) { session.closeReason.await() }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (e: Exception) {
            null
        }
        val code = reason?.code
        if (code == CloseReason.Codes.NORMAL.code) return null
        throw KubeException.Transport(
            TransportFailure.ConnectionLost,
            if (code == null) "The WebSocket connection closed without a close code" else "The WebSocket connection closed with code $code",
        )
    }

    /** The message once its last fragment arrived, or null while more are to come. */
    private fun whole(frame: Frame.Binary): ByteArray? {
        val before = fragments
        // One byte more than the limit: the channel byte. In Long, for a limit near the largest Int.
        if ((before?.size ?: 0).toLong() + frame.data.size - 1 > limits.maxWebSocketFrameBytes) throw tooLarge()
        val joined = before?.let { it + frame.data } ?: frame.data
        if (!frame.fin) {
            fragments = joined
            return null
        }
        fragments = null
        return joined
    }

    private fun tooLarge() = KubeException.Transport(
        TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, limits.maxWebSocketFrameBytes.toLong()),
        "A WebSocket message was larger than ${limits.maxWebSocketFrameBytes} bytes",
    )

    override suspend fun send(frame: ByteArray) {
        awaitEngineQueue()
        try {
            session.outgoing.send(Frame.Binary(true, frame))
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw lost(e)
        } catch (e: Exception) {
            throw lost(e)
        }
    }

    /**
     * Waits while the engine holds more than [MAX_ENGINE_QUEUE_BYTES] unsent. The engine says nothing when the queue
     * drains, so this polls, from [QUEUE_POLL_MIN] up to [QUEUE_POLL_MAX]. A connection that is gone answers null and
     * ends the wait; the send then fails.
     */
    private suspend fun awaitEngineQueue() {
        var pause = QUEUE_POLL_MIN
        while (!session.outgoing.isClosedForSend) {
            val queued = WebSocketQueues.queuedBytes(session.coroutineContext) ?: return
            if (queued <= MAX_ENGINE_QUEUE_BYTES) return
            delay(pause)
            pause = minOf(pause * 2, QUEUE_POLL_MAX)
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

    override fun abort() {
        if (!WebSocketQueues.abort(session.coroutineContext)) session.cancel()
    }

    private suspend fun lost(cause: Throwable): KubeException {
        if (cause is KubeException) return cause
        // The engines that take a frame limit refuse a frame over it by its header, before they read it.
        if (cause is FrameTooBigException) return tooLarge()
        currentCoroutineContext().ensureActive()
        return KubeException.Transport(TransportFailure.ConnectionLost, "The WebSocket connection broke (${cause::class.simpleName})")
    }

    internal companion object {
        /** Messages the session's outgoing channel holds before [send] waits; at 32 KiB each, 256 KiB. */
        const val OUTGOING_FRAMES = 8

        /** Bytes an engine that queues (OkHttp) may hold unsent before [send] waits: 1 MiB. */
        const val MAX_ENGINE_QUEUE_BYTES = 1024L * 1024

        private val QUEUE_POLL_MIN = 1.milliseconds
        private val QUEUE_POLL_MAX = 10.milliseconds
        private val CLOSE_REASON_WAIT = 1.seconds
    }
}
