package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val web = pods.obj("web", "shop")
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
private const val REFUSED = "error forwarding port 8080 to pod abc, uid : failed to connect to localhost:8080 inside namespace \"abc\", " +
    "IPv4: dial tcp4 127.0.0.1:8080: connect: connection refused "

/**
 * The pod's side of one port-forward WebSocket for MockWebServer, as the kubelet runs it: the two port frames first,
 * then the data. Echoes what it gets when [echo] is set; `bye` makes it close the connection, as an application that
 * closes its side. With [refuse] it reports that failure on the error channel at once and closes, as the kubelet
 * does for a port nobody listens on.
 */
private class PodPort(
    private val port: Int = 8080,
    private val echo: Boolean = false,
    private val refuse: String? = null,
) : WebSocketListener() {
    val opened = CompletableDeferred<WebSocket>()
    val received = Channel<String>(Channel.UNLIMITED)
    val closed = CompletableDeferred<String>()

    override fun onOpen(webSocket: WebSocket, response: Response) {
        val portBytes = byteArrayOf((port and 0xFF).toByte(), (port shr 8).toByte())
        webSocket.send((byteArrayOf(0) + portBytes).toByteString())
        webSocket.send((byteArrayOf(1) + portBytes).toByteString())
        if (refuse != null) {
            webSocket.send((byteArrayOf(1) + refuse.encodeToByteArray()).toByteString())
            webSocket.close(1000, null)
        }
        opened.complete(webSocket)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        val frame = bytes.toByteArray()
        val text = frame.copyOfRange(1, frame.size).decodeToString()
        received.trySend("${frame[0]}:$text")
        if (frame[0].toInt() != 0) return
        if (text == "bye") {
            webSocket.close(1000, null)
        } else if (echo) {
            webSocket.send(frame.toByteString())
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closed.complete("closing $code")
        webSocket.close(code, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        closed.complete("failure")
    }

    suspend fun send(channel: Int, text: String) {
        opened.await().send((byteArrayOf(channel.toByte()) + text.encodeToByteArray()).toByteString())
    }

    suspend fun next(): String = withTimeout(5.seconds) { received.receive() }
}

/** Answers every upgrade with a new [PodPort] made by [pod], and keeps them. */
private class PodPorts(private val pod: () -> PodPort) : Dispatcher() {
    val opened: MutableList<PodPort> = Collections.synchronizedList(ArrayList())

    override fun dispatch(request: RecordedRequest): MockResponse {
        val port = pod()
        opened += port
        return MockResponse.Builder().addHeader("Sec-WebSocket-Protocol", "v4.channel.k8s.io").webSocketUpgrade(port).build()
    }
}

/**
 * The pod's side of an upload to an application that stops reading for a while: it takes the first message, then
 * holds OkHttp's reader thread for [stall], so the client's data backs up in the TCP buffers and OkHttp's send queue.
 */
private class StallingPod(private val stall: Long = 4_000) : WebSocketListener() {
    val receivedBytes = AtomicLong()
    val closed = CompletableDeferred<String>()

    @Volatile
    private var stalled = false

    override fun onOpen(webSocket: WebSocket, response: Response) {
        val portBytes = byteArrayOf((8080 and 0xFF).toByte(), (8080 shr 8).toByte())
        webSocket.send((byteArrayOf(0) + portBytes).toByteString())
        webSocket.send((byteArrayOf(1) + portBytes).toByteString())
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (!stalled) {
            stalled = true
            Thread.sleep(stall)
        }
        receivedBytes.addAndGet((bytes.size - 1).toLong())
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closed.complete("closing $code")
        webSocket.close(1000, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        closed.complete("failure")
    }
}

/** Local TLS servers with certificates of one test CA, and clients that trust it. [close] after the test. */
private class TlsServers {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val servers = ArrayList<MockWebServer>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))

    fun server(): MockWebServer {
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        server.start(LOOPBACK, 0)
        servers += server
        return server
    }

    suspend fun client(server: MockWebServer, credentials: CredentialSource = NoCredentialSource): KubeClient =
        KubeClients.create(
            ClusterConnection(
                ServerEndpoint.parse("https://localhost:${server.port}"),
                TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
                credentials,
            ),
            engines,
        )

    fun close() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }
}

/**
 * Port-forward of [KtorKubeClient] against a local WebSocket server: the handshake, the frames both ways, the end
 * of the stream, the refusals with their typed reasons; and the local listener of [forwardLocalPort] with real
 * loopback sockets: parallel connections, the connection limit, loopback only, cancellation and the failures that
 * end a forward.
 */
class KtorPortForwardTest {
    private val servers = TlsServers()

    @AfterTest
    fun tearDown() = servers.close()

    private fun forwardTest(block: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(30.seconds) { block() } }

    private fun tlsServer(): MockWebServer = servers.server()

    private suspend fun client(server: MockWebServer, credentials: CredentialSource = NoCredentialSource): KubeClient =
        servers.client(server, credentials)

    private fun upgrade(listener: WebSocketListener, protocol: String? = "v4.channel.k8s.io"): MockResponse =
        MockResponse.Builder().apply { protocol?.let { addHeader("Sec-WebSocket-Protocol", it) } }.webSocketUpgrade(listener).build()

    private fun refusal(code: Int, body: String, type: String = "application/json") =
        MockResponse.Builder().code(code).addHeader("Content-Type", type).body(body).build()

    @Test
    fun aConnectionCarriesBytesBothWaysWithTheToken() = forwardTest {
        val server = tlsServer()
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        val client = client(server, StaticTokenCredentialSource(Secret("token-1")))
        val answer = client.writer().portForward(web, PortForwardOptions(8080)) { connection ->
            connection.write("GET / HTTP/1.0\r\n\r\n".encodeToByteArray())
            assertEquals("0:GET / HTTP/1.0\r\n\r\n", pod.next())
            pod.send(0, "HTTP/1.0 200 OK\r\n\r\nhello")
            pod.opened.await().close(1000, null)
            buildString { while (true) append((connection.read() ?: break).decodeToString()) }
        }
        assertEquals("HTTP/1.0 200 OK\r\n\r\nhello", answer)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/namespaces/shop/pods/web/portforward?ports=8080", request.target)
        assertEquals("Bearer token-1", request.headers["Authorization"])
        assertEquals("v4.channel.k8s.io", request.headers["Sec-WebSocket-Protocol"])
        assertNotEquals("application/json", request.headers["Accept"], "the API server answers such an upgrade with 406")
    }

    /** As for exec: OkHttp's own resend of an upgrade answered 503 with `Retry-After: 0` is stopped in the engine. */
    @Test
    fun anUpgradeAnswered503WithRetryAfter0IsSentOnceAndNoConnectionOpens() = forwardTest {
        val server = tlsServer()
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("busy").build())
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        var connections = 0
        val error = assertFailsWith<KubeException.Api> {
            client(server).writer().portForward(web, PortForwardOptions(8080)) { connections++ }
        }
        assertEquals(503, error.code)
        assertEquals(0, connections)
        assertEquals(1, server.requestCount, "the upgrade left once")
        assertFalse(pod.opened.isCompleted)
    }

    @Test
    fun leavingTheBlockClosesTheWebSocket() = forwardTest {
        val server = tlsServer()
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        client(server).writer().portForward(web, PortForwardOptions(8080)) { pod.opened.await() }
        assertTrue(pod.closed.await().startsWith("closing"))
    }

    @Test
    fun aPortNobodyListensOnIsTyped() = forwardTest {
        val server = tlsServer()
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        val error = client(server).writer().portForward(web, PortForwardOptions(8080)) { connection ->
            pod.send(1, REFUSED)
            pod.opened.await().close(1000, null)
            assertFailsWith<KubeException.Api> { connection.read() }
        }
        assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, error.portForwardFailureReason)
    }

    @Test
    fun refusedUpgradesAreTyped() = forwardTest {
        val server = tlsServer()
        val client = client(server)
        val cases = listOf(
            refusal(
                403,
                """{"kind":"Status","status":"Failure","message":"pods \"web\" is forbidden: ","reason":"Forbidden","code":403}""",
            ) to PortForwardFailureReason.FORBIDDEN,
            refusal(404, """{"kind":"Status","status":"Failure","message":"pods \"web\" not found","reason":"NotFound","code":404}""") to
                PortForwardFailureReason.POD_NOT_FOUND,
            refusal(
                400,
                """{"kind":"Status","status":"Failure","message":"pod web does not have a host assigned","code":400}""",
            ) to PortForwardFailureReason.POD_NOT_RUNNING,
            // The kubelet's plain text for a pod that ended; it names the pod and its namespace and is kept.
            refusal(500, "pod not found (\"web_shop\")", type = "text/plain") to PortForwardFailureReason.POD_NOT_RUNNING,
            MockResponse.Builder().code(403).build() to PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED,
        )
        for ((answer, reason) in cases) {
            server.enqueue(answer)
            val error =
                assertFailsWith<KubeException> { client.writer().portForward(web, PortForwardOptions(8080)) { error("no connection") } }
            assertEquals(reason, error.portForwardFailureReason, error.toString())
        }
        server.enqueue(refusal(500, "secret: hunter2", type = "text/plain"))
        val other =
            assertFailsWith<KubeException.Api> { client.writer().portForward(web, PortForwardOptions(8080)) { error("no connection") } }
        assertTrue("hunter2" !in other.toString(), "other plain text is not copied")
    }

    @Test
    fun anUpgradeIsNeverRedirectedAndNeedsTheSubprotocol() = forwardTest {
        val server = tlsServer()
        val other = tlsServer()
        val client = client(server, StaticTokenCredentialSource(Secret("token")))
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "https://localhost:${other.port}/elsewhere").build())
        val redirect = assertFailsWith<KubeException.Transport> { client.writer().portForward(web, PortForwardOptions(80)) { error("no") } }
        assertEquals(TransportFailure.RedirectRefused, redirect.failure)
        assertEquals(0, other.requestCount)

        server.enqueue(upgrade(PodPort(), protocol = "SPDY/3.1+portforward.k8s.io"))
        val spdy = assertFailsWith<KubeException.Transport> { client.writer().portForward(web, PortForwardOptions(80)) { error("no") } }
        assertEquals(PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED, spdy.portForwardFailureReason)
    }

    @Test
    fun aPodReferenceIsRequired() = forwardTest {
        val client = client(tlsServer())
        assertFailsWith<InvalidPathException> { client.writer().portForward(web.subresource("log"), PortForwardOptions(80)) { } }
        val services = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true)
        assertFailsWith<InvalidPathException> { client.writer().portForward(services.obj("web", "shop"), PortForwardOptions(80)) { } }
    }

    @Test
    fun aLocalPortForwardsParallelConnections() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort(echo = true) }
        server.dispatcher = ports
        val client = client(server)
        // The pod's echo keeps its side open: a connection the local client closed ends after the grace.
        client.writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, inputEndGrace = 200.milliseconds)) { forward ->
            assertEquals(LoopbackAddress.IPV4, forward.address)
            assertTrue(forward.localPort > 0)
            val answers = (1..5).map { n ->
                async(Dispatchers.IO) {
                    Socket(LOOPBACK, forward.localPort).use { socket ->
                        socket.soTimeout = 10_000
                        socket.getOutputStream().write("hello $n".toByteArray())
                        val buffer = ByteArray(64)
                        String(buffer, 0, socket.getInputStream().read(buffer))
                    }
                }
            }.awaitAll()
            assertEquals((1..5).map { "hello $it" }, answers)
            withTimeout(5.seconds) { forward.state.first { it.activeConnections == 0 } }
            assertEquals(5, forward.state.value.acceptedConnections)
            assertEquals(0, forward.state.value.failedConnections)
        }
        assertEquals(5, server.requestCount, "one WebSocket per local connection")
    }

    @Test
    fun thePodClosingItsSideClosesTheLocalConnection() = forwardTest {
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
            withContext(Dispatchers.IO) {
                Socket(LOOPBACK, forward.localPort).use { socket ->
                    socket.soTimeout = 10_000
                    socket.getOutputStream().write("bye".toByteArray())
                    assertEquals(-1, socket.getInputStream().read())
                }
            }
        }
    }

    @Test
    fun connectionsBeyondTheLimitWait() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort(echo = true) }
        server.dispatcher = ports
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, maxConnections = 1)) { forward ->
            withContext(Dispatchers.IO) {
                val first = Socket(LOOPBACK, forward.localPort).apply { soTimeout = 10_000 }
                first.getOutputStream().write("one".toByteArray())
                assertEquals("one", String(first.getInputStream().readNBytes(3)))
                // The second connects to the backlog of the system but is not forwarded while the first is open.
                val second = Socket(LOOPBACK, forward.localPort).apply { soTimeout = 10_000 }
                second.getOutputStream().write("two".toByteArray())
                delay(500.milliseconds)
                assertEquals(1, server.requestCount)
                assertEquals(1, forward.state.value.activeConnections)
                first.getOutputStream().write("bye".toByteArray())
                assertEquals(-1, first.getInputStream().read())
                first.close()
                assertEquals("two", String(second.getInputStream().readNBytes(3)))
                second.close()
            }
        }
    }

    @Test
    fun theListenerIsOnLoopbackOnly() = forwardTest {
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
            // Every address of this machine that is not loopback refuses the connection.
            val others = NetworkInterface.networkInterfaces().toList().filter { it.isUp }.flatMap { it.inetAddresses.toList() }
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && it is Inet4Address }
            for (address in others) {
                withContext(Dispatchers.IO) {
                    assertFailsWith<ConnectException>("$address") {
                        Socket().use { it.connect(InetSocketAddress(address, forward.localPort), 2_000) }
                    }
                }
            }
        }
        assertEquals(byteArrayOf(127, 0, 0, 1).toList(), JvmLoopbackListener.inetAddress(LoopbackAddress.IPV4).address.toList())
        val v6 = JvmLoopbackListener.inetAddress(LoopbackAddress.IPV6)
        assertIs<Inet6Address>(v6)
        assertTrue(v6.isLoopbackAddress)
        assertEquals(LoopbackAddress.entries.map { it.literal }, listOf("127.0.0.1", "::1"))
    }

    @Test
    fun ipv6LoopbackWorksWhereTheDeviceHasIt() = forwardTest {
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        val bound = runCatching { JvmLoopbackListener.bind(LoopbackAddress.IPV6, 0, 1, Dispatchers.IO) }
        val listener = bound.getOrNull()
        if (listener == null) {
            assertIs<LocalBindException>(bound.exceptionOrNull())
            return@forwardTest
        }
        listener.close()
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, address = LoopbackAddress.IPV6)) { forward ->
            withContext(Dispatchers.IO) {
                Socket(InetAddress.getByName("::1"), forward.localPort).use { socket ->
                    socket.soTimeout = 10_000
                    socket.getOutputStream().write("six".toByteArray())
                    assertEquals("six", String(socket.getInputStream().readNBytes(3)))
                }
            }
        }
    }

    @Test
    fun aPortInUseIsALocalBindException() = forwardTest {
        val taken = ServerSocket(0, 1, LOOPBACK)
        try {
            val error = assertFailsWith<LocalBindException> {
                client(tlsServer()).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 80, localPort = taken.localPort)) {
                    fail("no forward")
                }
            }
            assertEquals(taken.localPort, error.port)
        } finally {
            taken.close()
        }
    }

    @Test
    fun aListenerThatFailsLaterIsALocalBindExceptionToo() = forwardTest {
        val listener = JvmLoopbackListener.bind(LoopbackAddress.IPV4, 0, backlog = 1, Dispatchers.IO)
        listener.close()
        val error = assertFailsWith<LocalBindException> { listener.accept() }
        assertEquals(listener.localPort, error.port)
        assertEquals(null, error.cause, "the system's exception is not kept")
    }

    @Test
    fun aChosenLocalPortIsUsed() = forwardTest {
        val free = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 80, localPort = free)) { forward ->
            assertEquals(free, forward.localPort)
        }
    }

    @Test
    fun cancellingTheForwardClosesEverySocket() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort(echo = true) }
        server.dispatcher = ports
        val ready = CompletableDeferred<Int>()
        val running = async {
            client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
                ready.complete(forward.localPort)
                awaitCancellation()
            }
        }
        val port = ready.await()
        withContext(Dispatchers.IO) {
            val socket = Socket(LOOPBACK, port).apply { soTimeout = 10_000 }
            socket.getOutputStream().write("hi".toByteArray())
            assertEquals("hi", String(socket.getInputStream().readNBytes(2)))
            running.cancel()
            running.join()
            assertEquals(-1, socket.getInputStream().read(), "the local connection is closed")
            assertTrue(ports.opened.single().closed.await().startsWith("closing"), "the WebSocket is closed")
            assertFailsWith<ConnectException>("the listener is closed") { Socket(LOOPBACK, port).close() }
            socket.close()
        }
    }

    @Test
    fun aRefusedPortIsRecordedAndTheForwardGoesOn() = forwardTest {
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(refuse = REFUSED) }
        client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
            repeat(2) {
                withContext(Dispatchers.IO) {
                    Socket(LOOPBACK, forward.localPort).use { socket ->
                        socket.soTimeout = 10_000
                        assertEquals(-1, socket.getInputStream().read())
                    }
                }
            }
            val state = withTimeout(5.seconds) { forward.state.first { it.failedConnections == 2L } }
            assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, state.lastFailure?.portForwardFailureReason)
        }
    }

    @Test
    fun aForbiddenConnectionEndsTheForward() = forwardTest {
        val server = tlsServer()
        server.enqueue(
            refusal(
                403,
                """{"kind":"Status","status":"Failure","message":"pods \"web\" is forbidden: ","reason":"Forbidden","code":403}""",
            ),
        )
        val error = assertFailsWith<KubeException.Api> {
            client(server).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
                withContext(Dispatchers.IO) {
                    Socket(LOOPBACK, forward.localPort).use { socket ->
                        socket.soTimeout = 10_000
                        socket.getInputStream().read()
                    }
                }
                awaitCancellation()
            }
        }
        assertEquals(PortForwardFailureReason.FORBIDDEN, error.portForwardFailureReason)
    }

    @Test
    fun aConnectionTheCheckRefusedEndsTheForward() {
        for (reason in NotSentReason.entries) {
            assertTrue(LocalPortForwards.endsForward(KubeException.NotSent(reason, attempt = 1)), "$reason")
        }
    }

    @Test
    fun theCheckIsAskedBeforeEveryUpgrade() = forwardTest {
        val server = tlsServer()
        server.enqueue(upgrade(PodPort()))
        val seen = ArrayList<OutgoingWrite>()
        client(server).writer {
            seen += it
            true
        }.portForward(web, PortForwardOptions(8080)) { }
        assertEquals(2, seen.size, "before the engine and where the upgrade leaves its queue")
        val outgoing = seen.distinct().single()
        assertEquals(WriteKind.PORT_FORWARD to "GET", outgoing.kind to outgoing.method)
        assertEquals("portforward" to listOf("ports" to "8080"), outgoing.subresource to outgoing.query)
        assertEquals("/api/v1/namespaces/shop/pods/web/portforward?ports=8080", server.takeRequest().target)

        val refused = tlsServer()
        refused.enqueue(upgrade(PodPort()))
        assertFailsWith<KubeException.NotSent> { client(refused).writer { false }.portForward(web, PortForwardOptions(8080)) { } }
        assertEquals(0, refused.requestCount, "no upgrade was sent")
    }

    @Test
    fun theGateWhereTheUpgradeLeavesTheQueueSendsNoUpgradeWhenItSaysNoOrThrows() = forwardTest {
        val options = PortForwardOptions(8080)

        // Each check says yes before the engine, then answers or throws where the upgrade leaves the engine's queue.
        fun second(answer: () -> Boolean): SendCheck {
            var asked = 0
            return SendCheck { if (++asked == 1) true else answer() }
        }
        val refused = tlsServer().also { it.enqueue(upgrade(PodPort())) }
        val no = assertFailsWith<KubeException.NotSent> { client(refused).writer(second { false }).portForward(web, options) { } }
        assertEquals(NotSentReason.REFUSED, no.reason)
        val failing = tlsServer().also { it.enqueue(upgrade(PodPort())) }
        val failed =
            assertFailsWith<KubeException.NotSent> { client(failing).writer(second { error("broken") }).portForward(web, options) { } }
        assertEquals(NotSentReason.CHECK_FAILED to "broken", failed.reason to failed.cause?.message)
        val erring = tlsServer().also { it.enqueue(upgrade(PodPort())) }
        val error = assertFailsWith<AssertionError> {
            client(erring).writer(second { throw AssertionError("own") }).portForward(web, options) { }
        }
        assertEquals("own", error.message)
        assertEquals(listOf(0, 0, 0), listOf(refused, failing, erring).map { it.requestCount }, "no upgrade was sent")

        val allowed = tlsServer().also { it.enqueue(upgrade(PodPort())) }
        client(allowed).writer(second { true }).portForward(web, options) { }
        assertNull(allowed.takeRequest().headers[SendGates.HEADER], "the gate's header never leaves the engine")
    }

    @Test
    fun aLocalPortForwardAsksTheCheckPerConnectionAndEndsWhenItRefuses() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort(echo = true) }
        server.dispatcher = ports
        val seen = ArrayList<OutgoingWrite>()
        val check = SendCheck { write ->
            synchronized(seen) {
                // Each connection is asked twice, with the same OutgoingWrite: before the engine and where it leaves.
                seen += write
                seen.distinct().size <= 2
            }
        }
        val options = LocalPortForwardOptions(podPort = 8080, inputEndGrace = 200.milliseconds)
        val error = assertFailsWith<KubeException.NotSent> {
            client(server).writer(check).forwardLocalPort(web, options) { forward ->
                for (n in 1..3) {
                    withContext(Dispatchers.IO) {
                        Socket(LOOPBACK, forward.localPort).use { socket ->
                            socket.soTimeout = 10_000
                            socket.getOutputStream().write("hello $n".toByteArray())
                            // The third is closed without data, or reset, when its check refuses.
                            val read = runCatching { socket.getInputStream().read(ByteArray(64)) }.getOrDefault(-1)
                            if (n < 3) assertTrue(read > 0, "connection $n is forwarded")
                        }
                    }
                }
                awaitCancellation()
            }
        }
        assertEquals(NotSentReason.REFUSED, error.reason)
        assertEquals(3, seen.distinct().size, "one attempt per local connection")
        assertTrue(seen.all { it.kind == WriteKind.PORT_FORWARD && it.attempt == 1 })
        assertEquals(2, server.requestCount, "the refused connection sent no upgrade")
    }

    @Test
    fun aConnectionWhoseInputEndedClosesAfterTheGrace() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort() }
        server.dispatcher = ports
        val options = LocalPortForwardOptions(podPort = 8080, inputEndGrace = 300.milliseconds)
        client(server).writer().forwardLocalPort(web, options) { forward ->
            withContext(Dispatchers.IO) {
                Socket(LOOPBACK, forward.localPort).use { socket ->
                    socket.soTimeout = 10_000
                    socket.getOutputStream().write("request".toByteArray())
                    socket.shutdownOutput()
                    val pod = withTimeout(5.seconds) {
                        while (ports.opened.isEmpty()) delay(10)
                        ports.opened.single()
                    }
                    assertEquals("0:request", pod.next())
                    // An answer within the grace still arrives after the end of the input.
                    pod.send(0, "answer")
                    assertEquals("answer", String(socket.getInputStream().readNBytes(6)))
                    // Then the pod stays silent, and the connection ends.
                    assertEquals(-1, socket.getInputStream().read())
                    assertTrue(pod.closed.await().startsWith("closing"))
                }
            }
        }
    }

    @Test
    fun aLargeUploadToASlowPodArrivesWhole() = runBlocking<Unit> {
        // 40 MiB is more than OkHttp queues (16 MiB) before it gives up on a WebSocket with a normal-looking close.
        val server = tlsServer()
        val pod = StallingPod()
        server.enqueue(upgrade(pod))
        val total = 40 * 1024 * 1024
        withTimeout(90.seconds) {
            client(server).writer().portForward(web, PortForwardOptions(8080)) { connection ->
                connection.write(ByteArray(total))
                while (pod.receivedBytes.get() < total) delay(50)
            }
        }
        assertEquals(total.toLong(), pod.receivedBytes.get())
        assertEquals("closing 1000", withTimeout(10.seconds) { pod.closed.await() })
    }

    @Test
    fun aCloseOtherThanNormalIsALostConnection() = forwardTest {
        for (code in listOf(1001, 1011)) {
            val server = tlsServer()
            val pod = PodPort()
            server.enqueue(upgrade(pod))
            val error = assertFailsWith<KubeException.Transport> {
                client(server).writer().portForward(web, PortForwardOptions(8080)) { connection ->
                    pod.send(0, "partial")
                    assertEquals("partial", connection.read()?.decodeToString())
                    pod.opened.await().close(code, null)
                    connection.read()
                }
            }
            assertEquals(PortForwardFailureReason.CONNECTION_LOST, error.portForwardFailureReason)
            assertTrue(error.message.orEmpty().contains("$code"), error.message)
        }
    }

    @Test
    fun anAcceptCancelledAsAClientConnectsLeaksNoSocket() = forwardTest {
        // A connection the system accepts just as accept is cancelled must be closed, not lost: an interrupted accept
        // lost it in the JDK, and a result that arrives after the cancellation is dropped by the coroutine. A socket
        // accept does return is the caller's, as the forward's accept loop takes it. The race is hit some of the
        // rounds; every round, the client must see its connection end once the listener is closed.
        withContext(Dispatchers.IO) {
            repeat(200) { round ->
                val listener = JvmLoopbackListener.bind(LoopbackAddress.IPV4, 0, backlog = 4, Dispatchers.IO)
                val accepted = AtomicReference<LocalSocket?>()
                val accepting = launch { accepted.set(listener.accept()) }
                val client = Socket(LOOPBACK, listener.localPort).apply { soTimeout = 5_000 }
                if (round % 2 == 1) delay(1)
                accepting.cancel()
                accepting.join()
                accepted.get()?.close()
                listener.close()
                val end = runCatching { client.getInputStream().read() }
                client.close()
                assertTrue(end.getOrNull() == -1 || end.exceptionOrNull() is SocketException, "round $round: $end")
            }
        }
    }

    @Test
    fun optionsAreValidated() {
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 0) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, localPort = -1) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, maxConnections = 0) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, maxConnections = 65) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, inputEndGrace = 0.seconds) }
    }
}

/**
 * A local port-forward while `Dispatchers.IO` is small: the task `jvmIoStarvationTest` runs this class alone with
 * `kotlinx.coroutines.io.parallelism=4` (`jvmTest` leaves it out). With the local sockets on `Dispatchers.IO`, four
 * connections blocked its four threads in reads, and no answer could be written back to any of them.
 */
class LocalPortForwardIoTest {
    private val servers = TlsServers()

    @AfterTest
    fun tearDown() = servers.close()

    @Test
    fun connectionsBeyondTheIoParallelismAreServed() = runBlocking<Unit> {
        val parallelism = System.getProperty("kotlinx.coroutines.io.parallelism")?.toInt() ?: 64
        val connections = minOf(parallelism * 2, LocalPortForwardOptions.MAX_CONNECTIONS)
        val server = servers.server()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        withTimeout(60.seconds) {
            servers.client(
                server,
            ).writer().forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, maxConnections = connections)) { forward ->
                val sockets = (1..connections).map { Socket(LOOPBACK, forward.localPort).apply { soTimeout = 10_000 } }
                forward.state.first { it.activeConnections == connections }
                val answers = withContext(Dispatchers.Default) {
                    sockets.mapIndexed { i, socket ->
                        async {
                            runInterruptible(Dispatchers.IO.limitedParallelism(1)) {
                                socket.getOutputStream().write("%02d".format(i).toByteArray())
                                String(socket.getInputStream().readNBytes(2))
                            }
                        }
                    }.awaitAll()
                }
                sockets.forEach { it.close() }
                assertEquals((0 until connections).map { "%02d".format(it) }, answers)
            }
        }
    }
}
