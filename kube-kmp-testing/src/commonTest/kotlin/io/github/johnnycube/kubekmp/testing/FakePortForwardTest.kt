package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.LocalPortForwardOptions
import io.github.johnnycube.kubekmp.client.LocalSocket
import io.github.johnnycube.kubekmp.client.LoopbackAddress
import io.github.johnnycube.kubekmp.client.LoopbackListener
import io.github.johnnycube.kubekmp.client.forwardLocalPort
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A local connection in memory: the test is the local client. */
private class MemorySocket : LocalSocket {
    private val input = Channel<ByteArray>(Channel.UNLIMITED)
    val output = Channel<ByteArray>(Channel.UNLIMITED)

    @Volatile
    var closed = false
        private set

    override suspend fun read(buffer: ByteArray): Int {
        val next = input.receiveCatching().getOrNull() ?: return -1
        next.copyInto(buffer)
        return next.size
    }

    override suspend fun write(data: ByteArray): Boolean {
        if (closed) return false
        output.send(data)
        return true
    }

    override fun close() {
        closed = true
        input.close()
        output.close()
    }

    /** The local client sends [text]. */
    fun send(text: String) {
        input.trySend(text.encodeToByteArray())
    }

    /** The local client ends its input. */
    fun endInput() {
        input.close()
    }

    /** All the forward wrote to the local client until it closed the connection. */
    suspend fun received(): String = buildString { for (piece in output) append(piece.decodeToString()) }
}

private class MemoryListener : LoopbackListener {
    private val pending = Channel<MemorySocket>(Channel.UNLIMITED)
    override val address: LoopbackAddress = LoopbackAddress.IPV4
    override val localPort: Int = 41_000

    @Volatile
    var closed = false
        private set

    fun connect(): MemorySocket = MemorySocket().also { pending.trySend(it) }

    override suspend fun accept(): LocalSocket = pending.receive()

    override fun close() {
        closed = true
        pending.close()
    }
}

class FakePortForwardTest {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    private val web = pods.obj("web", "shop")

    @Test
    fun theTestPlaysTheApplicationInThePod() = runTest {
        val client = FakeKubeClient()
        val application = async {
            val connection = client.awaitPortForward()
            assertEquals(8080, connection.port)
            assertEquals("GET / HTTP/1.0\r\n\r\n", connection.readUntil("\r\n\r\n"))
            connection.write("HTTP/1.0 200 OK\r\n\r\nhello")
            connection.close()
        }
        val answer = client.writer().portForward(web, PortForwardOptions(8080)) { connection ->
            connection.write("GET / HTTP/1.0\r\n\r\n".encodeToByteArray())
            buildString { while (true) append((connection.read() ?: break).decodeToString()) }
        }
        application.await()
        assertEquals("HTTP/1.0 200 OK\r\n\r\nhello", answer)
        val call = client.calls.single()
        assertEquals(Verb.PORT_FORWARD, call.verb)
        assertEquals("/api/v1/namespaces/shop/pods/web/portforward?ports=8080", call.path)
        assertFalse(client.openedPortForwards.single().isOpen, "the block ended, the connection is closed")
    }

    @Test
    fun failuresAreTypedLikeTheServers() = runTest {
        val client = FakeKubeClient()
        launch { client.awaitPortForward().refuse() }
        val refused = client.writer().portForward(web, PortForwardOptions(81)) { connection ->
            assertFailsWith<KubeException.Api> { connection.read() }
        }
        assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, refused.portForwardFailureReason)

        launch { client.awaitPortForward().disconnect() }
        val lost = client.writer().portForward(web, PortForwardOptions(81)) { connection ->
            assertFailsWith<KubeException.Transport> { connection.read() }
        }
        assertEquals(PortForwardFailureReason.CONNECTION_LOST, lost.portForwardFailureReason)

        val scripted = mapOf(
            FakePortForwardErrors.forbidden("web", "shop") to PortForwardFailureReason.FORBIDDEN,
            FakePortForwardErrors.podNotFound("web") to PortForwardFailureReason.POD_NOT_FOUND,
            FakePortForwardErrors.podNotScheduled("web") to PortForwardFailureReason.POD_NOT_RUNNING,
            FakePortForwardErrors.podEnded("web", "shop") to PortForwardFailureReason.POD_NOT_RUNNING,
            FakePortForwardErrors.protocolNotSupported() to PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED,
        )
        for ((error, reason) in scripted) {
            client.failPortForward(web, error)
            val thrown =
                assertFailsWith<KubeException> { client.writer().portForward(web, PortForwardOptions(80)) { error("no connection") } }
            assertEquals(reason, thrown.portForwardFailureReason)
        }
        // A script for one port wins over the one for every port.
        client.failPortForward(web, FakePortForwardErrors.forbidden("web", "shop"), port = 9090)
        val forbidden =
            assertFailsWith<KubeException> { client.writer().portForward(web, PortForwardOptions(9090)) { error("no connection") } }
        assertEquals(PortForwardFailureReason.FORBIDDEN, forbidden.portForwardFailureReason)
    }

    @Test
    fun aLocalForwardOpensOneConnectionPerLocalClient() = runTest {
        val client = FakeKubeClient()
        val listener = MemoryListener()
        launch {
            repeat(2) {
                val connection = client.awaitPortForward()
                launch {
                    val request = connection.readUntil("?")
                    connection.write("answer to $request")
                    connection.close()
                }
            }
        }
        client.writer().forwardLocalPort(listener, web, LocalPortForwardOptions(podPort = 8080)) { forward ->
            assertEquals(41_000, forward.localPort)
            val one = listener.connect().apply { send("one?") }
            val two = listener.connect().apply { send("two?") }
            assertEquals("answer to one?", one.received())
            assertEquals("answer to two?", two.received())
            val state = forward.state.first { it.activeConnections == 0 }
            assertEquals(2, state.acceptedConnections)
            assertNull(state.lastFailure)
        }
        assertTrue(listener.closed)
        assertEquals(2, client.openedPortForwards.size)
    }

    @Test
    fun theEndOfLocalInputClosesTheConnectionAfterTheGrace() = runTest {
        val client = FakeKubeClient()
        val listener = MemoryListener()
        val options = LocalPortForwardOptions(podPort = 8080, inputEndGrace = 5.seconds)
        client.writer().forwardLocalPort(listener, web, options) {
            val local = listener.connect()
            local.send("request")
            local.endInput()
            val connection = client.awaitPortForward()
            assertEquals("request", connection.readUntil("request"))
            connection.write("late answer")
            // The pod keeps its side open and stays silent: after the grace the forward closes both sides.
            assertEquals("late answer", local.received())
            assertTrue(local.closed)
            assertNull(connection.read())
            assertFalse(connection.isOpen)
        }
    }

    @Test
    fun aPortNobodyListensOnIsCountedAndTheForwardGoesOn() = runTest {
        val client = FakeKubeClient()
        val listener = MemoryListener()
        client.writer().forwardLocalPort(listener, web, LocalPortForwardOptions(podPort = 81)) { forward ->
            val local = listener.connect()
            client.awaitPortForward().refuse()
            assertEquals("", local.received())
            val state = forward.state.first { it.failedConnections == 1L && it.activeConnections == 0 }
            assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, state.lastFailure?.portForwardFailureReason)
            // The next connection is forwarded again.
            val next = listener.connect().apply { send("again") }
            val connection = client.awaitPortForward()
            assertEquals("again", connection.readUntil("again"))
            connection.close()
            assertEquals("", next.received())
        }
    }

    @Test
    fun aPodThatIsGoneEndsTheForward() = runTest {
        val client = FakeKubeClient()
        val listener = MemoryListener()
        client.failPortForward(web, FakePortForwardErrors.podNotFound("web"))
        val error = assertFailsWith<KubeException.Api> {
            client.writer().forwardLocalPort(listener, web, LocalPortForwardOptions(podPort = 80)) {
                listener.connect()
                awaitCancellation()
            }
        }
        assertEquals(PortForwardFailureReason.POD_NOT_FOUND, error.portForwardFailureReason)
        assertTrue(listener.closed)
    }
}
