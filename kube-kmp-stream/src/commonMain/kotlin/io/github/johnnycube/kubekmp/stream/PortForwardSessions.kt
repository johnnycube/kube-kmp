package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.TransportLimits
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.minusAssign
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * Runs port-forward connections over a [FrameSocket]: the client side of the port-forward protocol on
 * `v4.channel.k8s.io`, independent of the engine. The `portForward` of a `KtorKubeClient`'s writer and of a
 * `FakeKubeClient`'s both run their connections through it, so the fake behaves as the real connection does.
 */
@InternalKubeKmpApi
public object PortForwardSessions {
    /**
     * The one subprotocol of port-forward over WebSocket: the API server passes it to the kubelet. Measured on 1.37
     * and on k3s 1.34.11; expected on 1.35 and 1.36.
     */
    public const val SUBPROTOCOL: String = "v4.channel.k8s.io"

    /** How long closing the connection may take after the block ended. */
    private val CLOSE_TIMEOUT = 5.seconds

    /**
     * Checks the subprotocol the server selected, runs [block] with the connection while a reader takes the server's
     * frames, and closes [socket] when [block] returns, throws or is cancelled. Returns what [block] returns.
     *
     * Throws [KubeException.Transport] with [TransportFailure.Protocol] before [block] runs when the server selected
     * anything but [SUBPROTOCOL].
     */
    public suspend fun <R> run(
        socket: FrameSocket,
        options: PortForwardOptions,
        limits: TransportLimits,
        block: suspend (PortForwardConnection) -> R,
    ): R {
        var connection: ChannelPortForwardConnection? = null
        try {
            val selected = socket.subprotocol?.trim()
            if (selected != SUBPROTOCOL) {
                throw KubeException.Transport(
                    TransportFailure.Protocol("The server selected a subprotocol that was not offered"),
                    "WebSocket subprotocol not offered: ${selected?.take(64) ?: "none"}",
                )
            }
            val open = ChannelPortForwardConnection(socket, options, limits)
            connection = open
            return coroutineScope {
                val reader = launch { open.receiveFrames() }
                try {
                    block(open)
                } finally {
                    reader.cancel()
                }
            }
        } finally {
            connection?.closeLocally()
            withContext(NonCancellable) { withTimeoutOrNull(CLOSE_TIMEOUT) { socket.close() } }
        }
    }
}

/**
 * The frames of port-forward on `v4.channel.k8s.io`, pure byte work. The `i`-th port of the request has the data
 * channel `2i` (both ways) and the error channel `2i + 1` (server to client). The first frame the server sends on each
 * of them is the port number, two bytes little endian; after that the data channel carries the connection's bytes and
 * the error channel the kubelet's failure as plain text. The client may write to the data channel at once. This
 * client asks for one port per WebSocket, so it uses channels 0 and 1.
 */
internal class PortForwardFraming(private val ports: List<Int>) {
    private val opened = BooleanArray(ports.size * 2)

    init {
        require(ports.isNotEmpty() && ports.size <= MAX_PORTS) { "between 1 and $MAX_PORTS ports" }
    }

    /** A data frame to the port with [index]. */
    fun encodeData(index: Int, data: ByteArray): ByteArray {
        require(index in ports.indices) { "no port with index $index" }
        val frame = ByteArray(data.size + 1)
        frame[0] = (index * 2).toByte()
        data.copyInto(frame, destinationOffset = 1)
        return frame
    }

    /**
     * Decodes one frame from the server. Throws [KubeException.Transport] with [TransportFailure.Protocol] when the
     * first frame of a channel is not the port it belongs to: the server then speaks some other protocol.
     */
    fun decode(frame: ByteArray): PortForwardFrame {
        if (frame.isEmpty()) return PortForwardFrame.Ignored
        val channel = frame[0].toInt() and 0xFF
        if (channel >= opened.size) return PortForwardFrame.Ignored
        val index = channel / 2
        val payload = frame.copyOfRange(1, frame.size)
        if (!opened[channel]) {
            val port = if (payload.size == 2) (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8) else -1
            if (port != ports[index]) {
                throw KubeException.Transport(
                    TransportFailure.Protocol("The server did not open the port that was asked for"),
                    "Port-forward channel $channel did not start with port ${ports[index]}",
                )
            }
            opened[channel] = true
            return PortForwardFrame.Opened(index, isError = channel % 2 == 1)
        }
        if (payload.isEmpty()) return PortForwardFrame.Ignored
        return if (channel % 2 == 0) PortForwardFrame.Data(index, payload) else PortForwardFrame.Error(index, payload.decodeToString())
    }

    /** True once the server opened both channels of every port. */
    val isOpen: Boolean get() = opened.all { it }

    companion object {
        /** Channel numbers are one byte: two per port. */
        const val MAX_PORTS = 128

        /** How the kubelet starts every failure it reports on an error channel. */
        const val ERROR_PREFIX = "error forwarding port "

        /**
         * The kubelet's failure on an error channel as an exception. It has no HTTP code: it is the kubelet's own
         * failure in a request it accepted, so it is a 500 without reason, as a `Status` of the kubelet would be.
         */
        fun failure(message: String): KubeException.Api =
            KubeException.Api(KubeStatus(code = INTERNAL_ERROR, status = "Failure", message = message.trim()))

        private const val INTERNAL_ERROR = 500
    }
}

/** A decoded frame of port-forward. */
internal sealed interface PortForwardFrame {
    /** The first frame of a channel: the server opened the data channel, or with [isError] the error channel. */
    data class Opened(val index: Int, val isError: Boolean) : PortForwardFrame

    /** Bytes from the application in the pod. */
    class Data(val index: Int, val data: ByteArray) : PortForwardFrame

    /** The kubelet's failure for the port, plain text. */
    data class Error(val index: Int, val message: String) : PortForwardFrame

    /** An empty frame, or a channel of no requested port. */
    data object Ignored : PortForwardFrame
}

/**
 * The client side of one connection to a pod's port. [read] of the session runs in its own coroutine and never
 * suspends on the consumer: data goes into a buffer bounded by bytes, so a failure on the error channel is seen also
 * while nobody reads.
 */
@OptIn(ExperimentalAtomicApi::class, KubeHandleImplementation::class)
internal class ChannelPortForwardConnection(
    private val socket: FrameSocket,
    private val options: PortForwardOptions,
    private val limits: TransportLimits,
) : PortForwardConnection {
    private val framing = PortForwardFraming(listOf(options.port))
    private val buffer = Channel<ByteArray>(Channel.UNLIMITED)
    private val buffered = AtomicLong(0)
    private val maxBuffered = minOf(options.maxBufferedBytes, limits.maxStreamBacklogBytes)

    @Volatile
    private var failure: KubeException? = null

    @Volatile
    private var ended = false

    override val port: Int get() = options.port

    override suspend fun read(): ByteArray? {
        val result = buffer.receiveCatching()
        result.getOrNull()?.let {
            buffered -= it.size.toLong() + FRAME_OVERHEAD
            return it
        }
        result.exceptionOrNull()?.let { throw it }
        return null
    }

    override suspend fun write(data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val end = minOf(data.size, offset + CHUNK)
            if (!sendUnlessEnded(framing.encodeData(0, data.copyOfRange(offset, end)))) return
            offset = end
        }
    }

    /** Sends [frame] unless the connection ended normally. Throws the connection's failure once it failed. */
    private suspend fun sendUnlessEnded(frame: ByteArray): Boolean {
        failure?.let { throw it }
        if (ended) return false
        try {
            socket.send(frame)
            return true
        } catch (e: KubeException) {
            failure?.let { throw it }
            if (ended) return false
            throw e
        }
    }

    /**
     * Reads frames until the server closes or the connection fails, and drops what comes after a failure until the
     * connection ends or the block does. Never throws but [CancellationException].
     */
    suspend fun receiveFrames() {
        if (receiveUntilEnd()) return
        socket.drain()
    }

    /** True when the server closed the connection, false when it failed. */
    private suspend fun receiveUntilEnd(): Boolean {
        try {
            while (true) {
                val frame = socket.receive()
                if (frame == null) {
                    if (!framing.isOpen) {
                        throw KubeException.Transport(TransportFailure.ConnectionLost, "The connection closed before the port was opened")
                    }
                    ended = true
                    buffer.close()
                    return true
                }
                if (frame.size - 1 > limits.maxWebSocketFrameBytes) {
                    throw KubeException.Transport(
                        TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, limits.maxWebSocketFrameBytes.toLong()),
                        "A WebSocket frame was larger than ${limits.maxWebSocketFrameBytes} bytes",
                    )
                }
                when (val decoded = framing.decode(frame)) {
                    is PortForwardFrame.Data -> deliver(decoded.data)
                    is PortForwardFrame.Error -> {
                        fail(PortForwardFraming.failure(decoded.message))
                        return false
                    }
                    is PortForwardFrame.Opened, PortForwardFrame.Ignored -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KubeException) {
            abandon(e)
            return false
        } catch (e: Exception) {
            // A FrameSocket throws KubeException only; anything else is a broken connection all the same.
            abandon(KubeException.Transport(TransportFailure.ConnectionLost, "The connection failed (${e::class.simpleName})"))
            return false
        }
    }

    private fun deliver(data: ByteArray) {
        if (buffered.addAndFetch(data.size.toLong() + FRAME_OVERHEAD) > maxBuffered) {
            throw KubeException.Transport(
                TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, maxBuffered.toLong()),
                "More than $maxBuffered bytes from the pod were not read",
            )
        }
        buffer.trySend(data)
    }

    /** Fails the connection and ends the WebSocket: the server has not closed it, and nobody reads it any more. */
    private fun abandon(error: KubeException) {
        fail(error)
        socket.abort()
    }

    private fun fail(error: KubeException) {
        if (ended) return
        failure = error
        ended = true
        buffer.close(error)
    }

    /** The block ended: the connection is closed from this side. */
    fun closeLocally() {
        ended = true
        buffer.close()
    }

    private companion object {
        /** Data is sent in frames of at most this size. */
        const val CHUNK = 32 * 1024
    }
}
