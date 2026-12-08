package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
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
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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
 * Port-forward of [KtorKubeClient] against a local WebSocket server: the handshake, the frames both ways, the end
 * of the stream, the refusals with their typed reasons; and the local listener of [forwardLocalPort] with real
 * loopback sockets: parallel connections, the connection limit, loopback only, cancellation and the failures that
 * end a forward.
 */
class KtorPortForwardTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val servers = ArrayList<MockWebServer>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }

    private fun forwardTest(block: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(30.seconds) { block() } }

    private fun tlsServer(): MockWebServer {
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        val server = MockWebServer()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        server.start(LOOPBACK, 0)
        servers += server
        return server
    }

    private suspend fun client(server: MockWebServer, credentials: CredentialSource = NoCredentialSource): KubeClient =
        KubeClients.create(
            ClusterConnection(
                ServerEndpoint.parse("https://localhost:${server.port}"),
                TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
                credentials,
            ),
            engines,
        )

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
        val answer = client.portForward(web, PortForwardOptions(8080)) { connection ->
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

    @Test
    fun leavingTheBlockClosesTheWebSocket() = forwardTest {
        val server = tlsServer()
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        client(server).portForward(web, PortForwardOptions(8080)) { pod.opened.await() }
        assertTrue(pod.closed.await().startsWith("closing"))
    }

    @Test
    fun aPortNobodyListensOnIsTyped() = forwardTest {
        val server = tlsServer()
        val pod = PodPort()
        server.enqueue(upgrade(pod))
        val error = client(server).portForward(web, PortForwardOptions(8080)) { connection ->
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
            val error = assertFailsWith<KubeException> { client.portForward(web, PortForwardOptions(8080)) { error("no connection") } }
            assertEquals(reason, error.portForwardFailureReason, error.toString())
        }
        server.enqueue(refusal(500, "secret: hunter2", type = "text/plain"))
        val other = assertFailsWith<KubeException.Api> { client.portForward(web, PortForwardOptions(8080)) { error("no connection") } }
        assertTrue("hunter2" !in other.toString(), "other plain text is not copied")
    }

    @Test
    fun anUpgradeIsNeverRedirectedAndNeedsTheSubprotocol() = forwardTest {
        val server = tlsServer()
        val other = tlsServer()
        val client = client(server, StaticTokenCredentialSource(Secret("token")))
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "https://localhost:${other.port}/elsewhere").build())
        val redirect = assertFailsWith<KubeException.Transport> { client.portForward(web, PortForwardOptions(80)) { error("no") } }
        assertEquals(TransportFailure.RedirectRefused, redirect.failure)
        assertEquals(0, other.requestCount)

        server.enqueue(upgrade(PodPort(), protocol = "SPDY/3.1+portforward.k8s.io"))
        val spdy = assertFailsWith<KubeException.Transport> { client.portForward(web, PortForwardOptions(80)) { error("no") } }
        assertEquals(PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED, spdy.portForwardFailureReason)
    }

    @Test
    fun aPodReferenceIsRequired() = forwardTest {
        val client = client(tlsServer())
        assertFailsWith<InvalidPathException> { client.portForward(web.subresource("log"), PortForwardOptions(80)) { } }
        val services = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true)
        assertFailsWith<InvalidPathException> { client.portForward(services.obj("web", "shop"), PortForwardOptions(80)) { } }
    }

    @Test
    fun aLocalPortForwardsParallelConnections() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort(echo = true) }
        server.dispatcher = ports
        val client = client(server)
        // The pod's echo keeps its side open: a connection the local client closed ends after the grace.
        client.forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, inputEndGrace = 200.milliseconds)) { forward ->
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
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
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
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, maxConnections = 1)) { forward ->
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
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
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
        val bound = runCatching { JvmLoopbackListener.bind(LoopbackAddress.IPV6, 0, 1) }
        val listener = bound.getOrNull()
        if (listener == null) {
            assertIs<LocalBindException>(bound.exceptionOrNull())
            return@forwardTest
        }
        listener.close()
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080, address = LoopbackAddress.IPV6)) { forward ->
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
                client(tlsServer()).forwardLocalPort(web, LocalPortForwardOptions(podPort = 80, localPort = taken.localPort)) {
                    fail("no forward")
                }
            }
            assertEquals(taken.localPort, error.port)
        } finally {
            taken.close()
        }
    }

    @Test
    fun aChosenLocalPortIsUsed() = forwardTest {
        val free = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val server = tlsServer()
        server.dispatcher = PodPorts { PodPort(echo = true) }
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 80, localPort = free)) { forward ->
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
            client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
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
        client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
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
            client(server).forwardLocalPort(web, LocalPortForwardOptions(podPort = 8080)) { forward ->
                withContext(Dispatchers.IO) { Socket(LOOPBACK, forward.localPort).use { it.getInputStream().read() } }
                awaitCancellation()
            }
        }
        assertEquals(PortForwardFailureReason.FORBIDDEN, error.portForwardFailureReason)
    }

    @Test
    fun aConnectionWhoseInputEndedClosesAfterTheGrace() = forwardTest {
        val server = tlsServer()
        val ports = PodPorts { PodPort() }
        server.dispatcher = ports
        val options = LocalPortForwardOptions(podPort = 8080, inputEndGrace = 300.milliseconds)
        client(server).forwardLocalPort(web, options) { forward ->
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
    fun optionsAreValidated() {
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 0) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, localPort = -1) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, maxConnections = 0) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, maxConnections = 65) }
        assertFailsWith<IllegalArgumentException> { LocalPortForwardOptions(podPort = 80, inputEndGrace = 0.seconds) }
    }
}
