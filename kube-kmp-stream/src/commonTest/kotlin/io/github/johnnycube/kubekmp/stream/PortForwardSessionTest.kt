package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.TransportLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A WebSocket in memory: the test plays the server with raw frames of port-forward on `v4.channel.k8s.io`. */
private class PortForwardSocket(override val subprotocol: String? = "v4.channel.k8s.io") : FrameSocket {
    private val toClient = Channel<Any>(Channel.UNLIMITED)
    val sent = Channel<ByteArray>(Channel.UNLIMITED)
    var closed = false
        private set

    /** Frames the server sent that nobody took: what an engine with an unbounded queue would hold. */
    var held = 0
        private set
    var aborted = false
        private set

    override suspend fun receive(): ByteArray? {
        val next = toClient.receiveCatching().getOrNull() ?: return null
        held--
        if (next is Throwable) throw next
        return next as ByteArray
    }

    override suspend fun send(frame: ByteArray) {
        if (closed) throw KubeException.Transport(TransportFailure.ConnectionLost)
        sent.send(frame)
    }

    override suspend fun close() {
        closed = true
        toClient.close()
    }

    /** The server keeps sending all the same: the worst an engine can do after an abort. */
    override fun abort() {
        aborted = true
    }

    fun frame(channel: Int, payload: ByteArray) {
        if (toClient.trySend(byteArrayOf(channel.toByte()) + payload).isSuccess) held++
    }

    /** The two port frames the server sends first, data channel then error channel. */
    fun open(port: Int) {
        val bytes = byteArrayOf((port and 0xFF).toByte(), (port shr 8).toByte())
        frame(0, bytes)
        frame(1, bytes)
    }

    fun data(text: String) = frame(0, text.encodeToByteArray())

    fun error(text: String) = frame(1, text.encodeToByteArray())

    fun hangUp() {
        toClient.close()
    }

    fun breakWith(error: Throwable) {
        held++
        toClient.trySend(error)
    }
}

private const val REFUSED =
    "error forwarding port 81 to pod 0123abcd, uid : failed to execute portforward in network namespace \"/var/run/netns/cni-1\": " +
        "failed to connect to localhost:81 inside namespace \"0123abcd\", IPv4: dial tcp4 127.0.0.1:81: connect: connection refused " +
        "IPv6 dial tcp6 [::1]:81: connect: connection refused "

class PortForwardSessionTest {
    private val limits = TransportLimits()

    @Test
    fun bytesGoBothWaysOnTheDataChannel() = runTest {
        val socket = PortForwardSocket()
        socket.open(8080)
        val answer = PortForwardSessions.run(socket, PortForwardOptions(8080), limits) { connection ->
            assertEquals(8080, connection.port)
            connection.write("GET / HTTP/1.0\r\n\r\n".encodeToByteArray())
            val sent = socket.sent.receive()
            assertEquals(0, sent[0].toInt())
            assertEquals("GET / HTTP/1.0\r\n\r\n", sent.copyOfRange(1, sent.size).decodeToString())
            socket.data("HTTP/1.0 200 OK\r\n")
            socket.data("\r\nhello")
            socket.hangUp()
            buildString {
                while (true) append((connection.read() ?: break).decodeToString())
            }
        }
        assertEquals("HTTP/1.0 200 OK\r\n\r\nhello", answer)
        assertTrue(socket.closed)
    }

    @Test
    fun theStreamEndsWhenTheServerCloses() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        socket.data("last")
        socket.hangUp()
        PortForwardSessions.run(socket, PortForwardOptions(80), limits) { connection ->
            assertEquals("last", connection.read()?.decodeToString())
            assertNull(connection.read())
            assertNull(connection.read())
            // The application closed its side: what is written now is dropped, as by a closed TCP connection.
            connection.write("ignored".encodeToByteArray())
        }
    }

    @Test
    fun aFailureOnTheErrorChannelIsTyped() = runTest {
        val socket = PortForwardSocket()
        socket.open(81)
        socket.error(REFUSED)
        socket.hangUp()
        val error = PortForwardSessions.run(socket, PortForwardOptions(81), limits) { connection ->
            assertFailsWith<KubeException.Api> { connection.read() }
        }
        assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, error.portForwardFailureReason)
        assertEquals(500, error.code)
        assertTrue(error.status.message.orEmpty().startsWith("error forwarding port 81"))
    }

    @Test
    fun dataBeforeTheFailureIsReadFirstAndWritesThenThrow() = runTest {
        val socket = PortForwardSocket()
        socket.open(9000)
        socket.data("partial")
        socket.error("error forwarding port 9000 to pod abc, uid : something else broke")
        PortForwardSessions.run(socket, PortForwardOptions(9000), limits) { connection ->
            assertEquals("partial", connection.read()?.decodeToString())
            val error = assertFailsWith<KubeException.Api> { connection.read() }
            assertNull(error.portForwardFailureReason, "only a refused connection is PORT_NOT_LISTENING")
            assertFailsWith<KubeException.Api> { connection.write("more".encodeToByteArray()) }
        }
    }

    @Test
    fun theFirstFramesMustNameThePort() = runTest {
        val socket = PortForwardSocket()
        socket.frame(0, byteArrayOf(0x51, 0x00)) // 81, not 8080
        val error = PortForwardSessions.run(socket, PortForwardOptions(8080), limits) { connection ->
            assertFailsWith<KubeException.Transport> { connection.read() }
        }
        assertIs<TransportFailure.Protocol>(error.failure)
        assertEquals(PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED, error.portForwardFailureReason)

        val short = PortForwardSocket()
        short.frame(0, "HTTP".encodeToByteArray())
        PortForwardSessions.run(short, PortForwardOptions(8080), limits) { connection ->
            assertIs<TransportFailure.Protocol>(assertFailsWith<KubeException.Transport> { connection.read() }.failure)
        }
    }

    @Test
    fun aCloseBeforeThePortOpenedIsALostConnection() = runTest {
        val socket = PortForwardSocket()
        socket.frame(0, byteArrayOf(0x50, 0x00))
        socket.hangUp()
        PortForwardSessions.run(socket, PortForwardOptions(80), limits) { connection ->
            val error = assertFailsWith<KubeException.Transport> { connection.read() }
            assertEquals(PortForwardFailureReason.CONNECTION_LOST, error.portForwardFailureReason)
        }
    }

    @Test
    fun emptyFramesAndOtherChannelsAreIgnored() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        socket.frame(0, ByteArray(0))
        socket.frame(1, ByteArray(0))
        socket.frame(7, "elsewhere".encodeToByteArray())
        socket.data("ok")
        socket.hangUp()
        PortForwardSessions.run(socket, PortForwardOptions(80), limits) { connection ->
            assertEquals("ok", connection.read()?.decodeToString())
            assertNull(connection.read())
        }
    }

    @Test
    fun onlyTheV4SubprotocolIsAccepted() = runTest {
        for (selected in listOf(null, "v5.channel.k8s.io", "SPDY/3.1+portforward.k8s.io")) {
            val socket = PortForwardSocket(selected)
            val error = assertFailsWith<KubeException.Transport> {
                PortForwardSessions.run(socket, PortForwardOptions(80), limits) { error("no connection") }
            }
            assertEquals(PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED, error.portForwardFailureReason, "$selected")
            assertTrue(socket.closed)
        }
    }

    @Test
    fun largeWritesAreSentInChunks() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        val data = ByteArray(70 * 1024) { it.toByte() }
        PortForwardSessions.run(socket, PortForwardOptions(80), limits) { connection ->
            connection.write(data)
        }
        val frames = buildList { while (true) add(socket.sent.tryReceive().getOrNull() ?: break) }
        assertEquals(listOf(32 * 1024 + 1, 32 * 1024 + 1, 6 * 1024 + 1), frames.map { it.size })
        assertContentEquals(data, frames.fold(ByteArray(0)) { all, frame -> all + frame.copyOfRange(1, frame.size) })
    }

    @Test
    fun unreadDataIsBounded() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        repeat(5) { socket.frame(0, ByteArray(1000)) }
        val error = PortForwardSessions.run(socket, PortForwardOptions(80, maxBufferedBytes = 4300), limits) { connection ->
            // Each frame counts 64 bytes more than its data. The reader fails the connection at the fifth frame; the
            // four before it are still read.
            repeat(4) { assertEquals(1000, connection.read()?.size) }
            assertFailsWith<KubeException.Transport> { connection.read() }
        }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, 4300), error.failure)

        // The client's own limit caps the option.
        val capped = PortForwardSocket()
        capped.open(80)
        capped.frame(0, ByteArray(200))
        PortForwardSessions.run(capped, PortForwardOptions(80), TransportLimits(maxStreamBacklogBytes = 100)) { connection ->
            assertIs<TransportFailure.ResponseTooLarge>(assertFailsWith<KubeException.Transport> { connection.read() }.failure)
        }
    }

    @Test
    fun aServerThatKeepsSendingAfterTheFailureFillsNothing() = runTest {
        val overflow = PortForwardSocket()
        overflow.open(80)
        PortForwardSessions.run(overflow, PortForwardOptions(80, maxBufferedBytes = 1000), limits) {
            // Nobody reads, as when the local client of a forward paused its download.
            repeat(100) { overflow.frame(0, ByteArray(500)) }
            testScheduler.advanceUntilIdle()
            assertEquals(0, overflow.held, "frames nobody takes stay in the engine's queue")
            assertTrue(overflow.aborted, "a connection that failed here is ended at once")
        }
        val refused = PortForwardSocket()
        refused.open(81)
        PortForwardSessions.run(refused, PortForwardOptions(81), limits) {
            refused.error(REFUSED)
            repeat(100) { refused.frame(0, ByteArray(500)) }
            testScheduler.advanceUntilIdle()
            assertEquals(0, refused.held)
        }
    }

    @Test
    fun smallFramesCountWithTheirOverhead() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        repeat(100) { socket.data("x") }
        PortForwardSessions.run(socket, PortForwardOptions(80, maxBufferedBytes = 1000), limits) { connection ->
            testScheduler.advanceUntilIdle()
            repeat(15) { assertEquals("x", connection.read()?.decodeToString()) }
            assertIs<TransportFailure.ResponseTooLarge>(assertFailsWith<KubeException.Transport> { connection.read() }.failure)
        }
    }

    @Test
    fun aFrameOverTheLimitFailsTheConnection() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        socket.frame(0, ByteArray(101))
        PortForwardSessions.run(socket, PortForwardOptions(80), TransportLimits(maxWebSocketFrameBytes = 100)) { connection ->
            val error = assertFailsWith<KubeException.Transport> { connection.read() }
            assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, 100), error.failure)
        }
    }

    @Test
    fun aBrokenConnectionIsLost() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        socket.breakWith(KubeException.Transport(TransportFailure.ConnectionLost))
        PortForwardSessions.run(socket, PortForwardOptions(80), limits) { connection ->
            val error = assertFailsWith<KubeException.Transport> { connection.read() }
            assertEquals(PortForwardFailureReason.CONNECTION_LOST, error.portForwardFailureReason)
            assertFailsWith<KubeException.Transport> { connection.write("x".encodeToByteArray()) }
        }
    }

    @Test
    fun cancellingTheCallerClosesTheSocket() = runTest {
        val socket = PortForwardSocket()
        socket.open(80)
        val started = CompletableDeferred<Unit>()
        val running = async {
            PortForwardSessions.run(socket, PortForwardOptions(80), limits) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        running.cancel()
        yield()
        running.join()
        assertTrue(socket.closed)
    }

    @Test
    fun theFramingOfSeveralPorts() {
        val framing = PortForwardFraming(listOf(8080, 81))
        assertEquals(PortForwardFrame.Opened(0, isError = false), framing.decode(byteArrayOf(0, 0x90.toByte(), 0x1f)))
        assertEquals(PortForwardFrame.Opened(0, isError = true), framing.decode(byteArrayOf(1, 0x90.toByte(), 0x1f)))
        assertEquals(PortForwardFrame.Opened(1, isError = false), framing.decode(byteArrayOf(2, 0x51, 0)))
        assertEquals(false, framing.isOpen)
        assertEquals(PortForwardFrame.Opened(1, isError = true), framing.decode(byteArrayOf(3, 0x51, 0)))
        assertEquals(true, framing.isOpen)
        assertEquals(PortForwardFrame.Error(1, "refused"), framing.decode(byteArrayOf(3) + "refused".encodeToByteArray()))
        val data = framing.decode(byteArrayOf(2, 7))
        assertIs<PortForwardFrame.Data>(data)
        assertEquals(1, data.index)
        assertContentEquals(byteArrayOf(2, 1, 2), framing.encodeData(1, byteArrayOf(1, 2)))
        assertEquals(PortForwardFrame.Ignored, framing.decode(byteArrayOf(4, 1)))
    }

    @Test
    fun optionsAreValidated() {
        assertFailsWith<IllegalArgumentException> { PortForwardOptions(0) }
        assertFailsWith<IllegalArgumentException> { PortForwardOptions(65_536) }
        assertFailsWith<IllegalArgumentException> { PortForwardOptions(80, maxBufferedBytes = 0) }
        assertEquals(listOf("ports" to "65535"), PortForwardOptions(65_535).toQuery())
    }
}
