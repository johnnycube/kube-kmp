package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.TransportLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.minusAssign
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * A WebSocket after a successful upgrade, as binary messages: the port between the session logic of this module and
 * the engine that holds the connection. The client implements it over Ktor; tests implement it in memory. Exec uses
 * it with [ChannelCodec], port-forward with its own framing ([PortForwardSessions]), so authentication, TLS, the
 * handshake and its errors stay in one place in the client.
 *
 * Contract for implementations:
 * - [receive] returns the next binary message whole (fragments joined), skips text and control messages, returns
 *   null once the server closed the connection normally, and throws [KubeException] (usually
 *   [TransportFailure.ConnectionLost]) when it broke. It never throws anything else but [CancellationException].
 * - [send] sends one binary message and throws [KubeException.Transport] with [TransportFailure.ConnectionLost] when
 *   the connection is gone. It may be called from several coroutines at once.
 * - [close] sends a normal close and releases the connection. It never throws, and may be called more than once.
 * - [abort] ends the connection at once, without a close message, so that the engine stops taking what the server
 *   still sends: an engine cannot slow the server down and would hold all of it. [receive] and [send] fail with
 *   [TransportFailure.ConnectionLost] soon after. It never throws or waits, and may be called more than once.
 */
@InternalKubeKmpApi
public interface FrameSocket {
    /** The subprotocol the server selected (`Sec-WebSocket-Protocol` of its answer), or null. */
    public val subprotocol: String?

    /** The next binary message, or null after a normal close. */
    public suspend fun receive(): ByteArray?

    /** Sends one binary message. */
    public suspend fun send(frame: ByteArray)

    /** Closes the connection normally. */
    public suspend fun close()

    /** Ends the connection at once, for one that this side gave up on. */
    public fun abort()
}

/**
 * Takes and drops what the server still sends, until the connection ends. The reader of a session does this after the
 * session has ended while the caller's block still runs: an engine reads as fast as the server sends and queues it, so
 * frames that nobody takes would fill the memory.
 */
internal suspend fun FrameSocket.drain() {
    try {
        while (receive() != null) {
            // Dropped.
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Broken, or a message over the limit: either way nobody reads on, so the engine must stop too.
        abort()
    }
}

/**
 * What a buffered frame counts against a backlog limit besides its data: about what its objects take on the heap. Without
 * it, a server that sends its output byte by byte could make a client hold many times the limit.
 */
internal const val FRAME_OVERHEAD: Int = 64

/**
 * Runs exec sessions over a [FrameSocket]: the state machine of the `channel.k8s.io` protocol on the client side,
 * independent of the engine. The `exec` of a `KtorKubeClient`'s writer and of a `FakeKubeClient`'s both run their
 * sessions through it, so the fake behaves as the real session does.
 */
@InternalKubeKmpApi
public object ExecSessions {
    /** How long closing the connection may take after the block ended. */
    private val CLOSE_TIMEOUT = 5.seconds

    /**
     * Negotiates the protocol from [FrameSocket.subprotocol], runs [block] with the session while a reader takes the
     * server's frames, and closes [socket] when [block] returns, throws or is cancelled. Returns what [block] returns.
     *
     * Throws [KubeException.Transport] with [TransportFailure.Protocol] before [block] runs when the server selected
     * no subprotocol, or one that [ExecOptions.protocols] did not offer.
     */
    public suspend fun <R> run(
        socket: FrameSocket,
        options: ExecOptions,
        limits: TransportLimits,
        block: suspend (ExecSession) -> R,
    ): R {
        var session: ChannelExecSession? = null
        try {
            val protocol = ChannelProtocol.negotiated(socket.subprotocol)
            if (protocol !in options.protocols) {
                throw KubeException.Transport(
                    TransportFailure.Protocol("The server selected a subprotocol that was not offered"),
                    "WebSocket subprotocol not offered: ${protocol.header}",
                )
            }
            val open = ChannelExecSession(socket, protocol, options, limits)
            session = open
            return coroutineScope {
                val reader = launch { open.read() }
                try {
                    options.terminalSize?.let { open.resize(it) }
                    block(open)
                } finally {
                    reader.cancel()
                }
            }
        } finally {
            session?.closeLocally()
            withContext(NonCancellable) { withTimeoutOrNull(CLOSE_TIMEOUT) { socket.close() } }
        }
    }
}

/**
 * The client side of one exec over the `channel.k8s.io` protocol. [read] runs in its own coroutine and never
 * suspends on the consumer: output goes into a buffer bounded by bytes, so the exit status is always read, also when
 * nobody collects [output].
 */
@OptIn(ExperimentalAtomicApi::class, KubeHandleImplementation::class)
internal class ChannelExecSession(
    private val socket: FrameSocket,
    override val protocol: ChannelProtocol,
    private val options: ExecOptions,
    private val limits: TransportLimits,
) : ExecSession {
    private val codec = ChannelCodec(protocol)
    private val buffer = Channel<ExecOutput>(Channel.UNLIMITED)
    private val buffered = AtomicLong(0)
    private val collected = AtomicBoolean(false)
    private val stdinClosed = AtomicBoolean(false)
    private val exit = CompletableDeferred<ExecExit>()

    @Volatile
    private var failure: KubeException? = null

    override val output: Flow<ExecOutput> = flow {
        check(collected.compareAndSet(expectedValue = false, newValue = true)) { "The output of a session is collected once" }
        for (item in buffer) {
            buffered -= item.data.size.toLong() + FRAME_OVERHEAD
            emit(item)
        }
    }

    override suspend fun write(data: ByteArray) {
        check(options.stdin) { "The session has no input: ExecOptions.stdin is false" }
        check(!stdinClosed.load()) { "The input is closed" }
        var offset = 0
        while (offset < data.size) {
            val end = minOf(data.size, offset + STDIN_CHUNK)
            if (!sendUnlessEnded(codec.encodeStdin(data.copyOfRange(offset, end)))) return
            offset = end
        }
    }

    override suspend fun closeStdin(): Boolean {
        check(options.stdin) { "The session has no input: ExecOptions.stdin is false" }
        if (!protocol.supportsClose) return false
        if (stdinClosed.exchange(true)) return true
        sendUnlessEnded(codec.encodeClose(StreamChannel.STDIN))
        return true
    }

    override suspend fun resize(size: TerminalSize) {
        check(options.tty) { "The session has no terminal: ExecOptions.tty is false" }
        sendUnlessEnded(codec.encodeResize(size.columns, size.rows))
    }

    override suspend fun awaitExit(): ExecExit = exit.await()

    /**
     * Sends [frame] unless the command has ended. Returns false when it was dropped. Throws the session's failure
     * once it failed; a send that fails because the server closed after the exit status is no failure.
     */
    private suspend fun sendUnlessEnded(frame: ByteArray): Boolean {
        failure?.let { throw it }
        if (exit.isCompleted) return false
        try {
            socket.send(frame)
            return true
        } catch (e: KubeException) {
            failure?.let { throw it }
            if (exit.isCompleted) return false
            throw e
        }
    }

    /**
     * Reads frames until the exit status or a failure, and drops what comes after it until the connection ends or the
     * block does. Never throws but [CancellationException].
     */
    suspend fun read() {
        readUntilEnd()
        socket.drain()
    }

    private suspend fun readUntilEnd() {
        try {
            while (!exit.isCompleted) {
                val frame = socket.receive()
                    ?: throw KubeException.Transport(TransportFailure.ConnectionLost, "The connection closed before the command ended")
                if (frame.size - 1 > limits.maxWebSocketFrameBytes) {
                    throw KubeException.Transport(
                        TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, limits.maxWebSocketFrameBytes.toLong()),
                        "A WebSocket frame was larger than ${limits.maxWebSocketFrameBytes} bytes",
                    )
                }
                when (val decoded = codec.decode(frame)) {
                    is StreamFrame.Stdout -> deliver(ExecOutput.Stdout(decoded.data))
                    is StreamFrame.Stderr -> deliver(ExecOutput.Stderr(decoded.data))
                    is StreamFrame.Exit -> end(decoded)
                    is StreamFrame.Unknown, StreamFrame.Empty -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KubeException) {
            abandon(e)
        } catch (e: Exception) {
            // A FrameSocket throws KubeException only; anything else is a broken connection all the same.
            abandon(KubeException.Transport(TransportFailure.ConnectionLost, "The connection failed (${e::class.simpleName})"))
        }
    }

    private fun deliver(item: ExecOutput) {
        if (item.data.isEmpty()) return
        if (buffered.addAndFetch(item.data.size.toLong() + FRAME_OVERHEAD) > limits.maxStreamBacklogBytes) {
            throw KubeException.Transport(
                TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, limits.maxStreamBacklogBytes.toLong()),
                "More than ${limits.maxStreamBacklogBytes} bytes of output were not collected",
            )
        }
        buffer.trySend(item)
    }

    private fun end(frame: StreamFrame.Exit) {
        val code = frame.exitCode
        if (code != null) {
            exit.complete(ExecExit(code, frame.status))
        } else {
            fail(KubeException.Api.fromWatchError(frame.status))
        }
        buffer.close()
    }

    /** Fails the session and ends its connection: the server has not closed it, and nobody reads it any more. */
    private fun abandon(error: KubeException) {
        fail(error)
        socket.abort()
    }

    private fun fail(error: KubeException) {
        if (exit.isCompleted) return
        failure = error
        exit.completeExceptionally(error)
        buffer.close()
    }

    /** The block ended: a command still running is abandoned. */
    fun closeLocally() {
        if (!exit.isCompleted) exit.completeExceptionally(IllegalStateException("The session was closed before the command ended"))
        buffer.close()
    }

    private companion object {
        /** Input is sent in frames of at most this size, so a large paste does not hold up a resize. */
        const val STDIN_CHUNK = 32 * 1024
    }
}
