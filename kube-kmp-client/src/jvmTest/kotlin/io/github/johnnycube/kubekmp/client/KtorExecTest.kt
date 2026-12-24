package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecFailureReason
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.stream.execFailureReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val web = pods.obj("web", "shop")
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
private const val BOTH = "v5.channel.k8s.io, v4.channel.k8s.io"

/**
 * A server side of the `channel.k8s.io` protocol for MockWebServer: records the client's frames and lets the test
 * send output and the exit status.
 */
private class ExecServer : WebSocketListener() {
    val opened = CompletableDeferred<WebSocket>()
    val received = Channel<ByteArray>(Channel.UNLIMITED)
    val closed = CompletableDeferred<String>()

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened.complete(webSocket)
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        received.trySend(bytes.toByteArray())
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closed.complete("closing $code")
        webSocket.close(code, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        closed.complete("failure")
    }

    suspend fun send(channel: Int, payload: String) {
        opened.await().send((byteArrayOf(channel.toByte()) + payload.encodeToByteArray()).toByteString())
    }

    suspend fun exit(code: Int) = send(
        3,
        if (code == 0) {
            """{"metadata":{},"status":"Success"}"""
        } else {
            """{"metadata":{},"status":"Failure","message":"command terminated with non-zero exit code","reason":"NonZeroExitCode",
            "details":{"causes":[{"reason":"ExitCode","message":"$code"}]}}"""
        },
    )

    suspend fun next(): String = withTimeout(5.seconds) { received.receive() }.let {
        "${it[0].toInt() and 0xFF}:" +
            it.copyOfRange(1, it.size).decodeToString()
    }
}

/** The API server's refusal of a token it does not accept. */
private const val API_SERVER_401 =
    """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"Unauthorized","reason":"Unauthorized","code":401}"""

/** An admission webhook's refusal of the exec with 401, as the API server passes it on. */
private const val WEBHOOK_401 =
    """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",""" +
        """"message":"admission webhook \"exec.example.com\" denied the request: no shell here","reason":"Unauthorized","code":401}"""

/** An admission webhook's refusal of the exec with 429. */
private const val WEBHOOK_429 =
    """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",""" +
        """"message":"admission webhook \"exec.example.com\" denied the request: busy","code":429}"""

/**
 * The exec session of [KtorKubeClient] against a local WebSocket server: the handshake (path, subprotocols, the
 * token), the frames both ways, the refusals of the upgrade with their typed reasons, an upgrade sent once after a 401
 * or a 429, the CIO
 * engine of plain http clusters, and a connection that stops answering pings.
 */
class KtorExecTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val servers = ArrayList<MockWebServer>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }

    /** Every test ends within 30 seconds, also when the client never closes a connection the test waits on. */
    private fun execTest(block: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(30.seconds) { block() } }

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

    private fun plainServer(): MockWebServer = MockWebServer().also {
        it.start(LOOPBACK, 0)
        servers += it
    }

    private suspend fun client(
        server: MockWebServer,
        credentials: CredentialSource,
        config: KubeClientConfig = KubeClientConfig(),
    ): KubeClient {
        val tls = TlsConfig(TlsTrust.CustomCa(root.certificatePem()))
        return KubeClients.create(
            ClusterConnection(ServerEndpoint.parse("https://localhost:${server.port}"), tls, credentials),
            engines,
            config,
        )
    }

    private suspend fun plainClient(server: MockWebServer): KubeClient = plainClient(server.port)

    private suspend fun plainClient(port: Int, config: KubeClientConfig = KubeClientConfig()): KubeClient {
        val endpoint = ServerEndpoint.parse("http://127.0.0.1:$port", allowInsecureHttp = true)
        return KubeClients.create(ClusterConnection(endpoint, TlsConfig(), NoCredentialSource), engines, config)
    }

    /**
     * A server that completes the handshake of one WebSocket, sends [frame] once [ready] and stays silent; [block] gets
     * its port.
     */
    private suspend fun rawServer(
        frame: ByteArray,
        ready: CountDownLatch = CountDownLatch(0),
        withTheAnswer: Boolean = false,
        block: suspend (Int) -> Unit,
    ) {
        val listening = ServerSocket(0, 1, LOOPBACK)
        val acceptor = thread {
            runCatching {
                listening.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val key = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    )
                    val answer = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: v5.channel.k8s.io\r\n\r\n"
                    if (withTheAnswer) {
                        socket.getOutputStream().write(answer.toByteArray() + frame)
                    } else {
                        socket.getOutputStream().write(answer.toByteArray())
                        ready.await(10, TimeUnit.SECONDS)
                        socket.getOutputStream().write(frame)
                    }
                    Thread.sleep(TimeUnit.SECONDS.toMillis(10))
                }
            }
        }
        try {
            block(listening.localPort)
        } finally {
            listening.close()
            acceptor.interrupt()
        }
    }

    private fun upgrade(listener: WebSocketListener, protocol: String? = "v5.channel.k8s.io"): MockResponse =
        MockResponse.Builder().apply { protocol?.let { addHeader("Sec-WebSocket-Protocol", it) } }.webSocketUpgrade(listener).build()

    private fun refusal(code: Int, body: String) = MockResponse.Builder().code(
        code,
    ).addHeader("Content-Type", "application/json").body(body).build()

    @Test
    fun aCommandRunsWithTheTokenAndItsExitCodeArrives() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val client = client(server, StaticTokenCredentialSource(Secret("token-1")))
        val options = ExecOptions(listOf("sh", "-c", "exit 3"), container = "app", stdin = true)
        val (output, exit) = client.writer().exec(web, options) { session ->
            assertEquals(ChannelProtocol.V5, session.protocol)
            session.write("input".encodeToByteArray())
            assertEquals("0:input", exec.next())
            assertTrue(session.closeStdin())
            assertEquals("255:\u0000", exec.next())
            exec.send(1, "out")
            exec.send(2, "err")
            exec.exit(3)
            session.output.toList() to session.awaitExit()
        }
        assertEquals(3, exit.code)
        assertEquals(listOf("out", "err"), output.map { it.data.decodeToString() })
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals(
            "/api/v1/namespaces/shop/pods/web/exec?command=sh&command=-c&command=exit%203&container=app&stdin=true&stdout=true&stderr=true",
            request.target,
        )
        assertEquals("Bearer token-1", request.headers["Authorization"])
        assertEquals(BOTH, request.headers["Sec-WebSocket-Protocol"])
        assertEquals("websocket", request.headers["Upgrade"])
        assertNotEquals("application/json", request.headers["Accept"], "the API server answers such an upgrade with 406")
        assertTrue(exec.closed.await().startsWith("closing"), "the client closes the connection after the block")
    }

    @Test
    fun theCheckIsAskedBeforeTheUpgradeAndSeesItsQuery() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val seen = ArrayList<OutgoingWrite>()
        val options = ExecOptions(listOf("sh", "-c", "exit 3"), container = "app", stdin = true)
        client(server, StaticTokenCredentialSource(Secret("token-1"))).writer {
            seen += it
            true
        }.exec(web, options) { session ->
            exec.exit(0)
            session.awaitExit()
        }
        // Asked before the upgrade is handed to the engine, and again where it leaves the engine's queue.
        assertEquals(2, seen.size)
        val outgoing = seen.distinct().single()
        assertEquals(WriteKind.EXEC to "GET", outgoing.kind to outgoing.method)
        assertEquals("https://localhost:${server.port}", outgoing.server)
        assertEquals(
            listOf("", "v1", "pods", "exec", "shop", "web"),
            with(outgoing) {
                listOf(group, version, resource, subresource, namespace, name)
            },
        )
        assertEquals(null to null, outgoing.contentType to outgoing.body())
        val target = server.takeRequest().target
        assertEquals(target.substringAfter('?'), outgoing.query.joinToString("&") { (k, v) -> "$k=${v.replace(" ", "%20")}" })

        val refused = tlsServer()
        refused.enqueue(upgrade(ExecServer()))
        val error = assertFailsWith<KubeException.NotSent> {
            client(refused, NoCredentialSource).writer { false }.exec(web, options) { error("the block never runs") }
        }
        assertEquals(NotSentReason.REFUSED, error.reason)
        assertEquals(0, refused.requestCount, "no upgrade was sent")
    }

    @Test
    fun theGateWhereTheUpgradeLeavesTheQueueSendsNoUpgradeWhenItSaysNoOrThrows() = execTest {
        val options = ExecOptions(listOf("true"))

        // Each check says yes before the engine, then answers or throws where the upgrade leaves the engine's queue.
        fun second(answer: () -> Boolean): SendCheck {
            var asked = 0
            return SendCheck { if (++asked == 1) true else answer() }
        }
        val refused = tlsServer().also { it.enqueue(upgrade(ExecServer())) }
        val no =
            assertFailsWith<KubeException.NotSent> { client(refused, NoCredentialSource).writer(second { false }).exec(web, options) { } }
        assertEquals(NotSentReason.REFUSED, no.reason)
        val failing = tlsServer().also { it.enqueue(upgrade(ExecServer())) }
        val failed = assertFailsWith<KubeException.NotSent> {
            client(failing, NoCredentialSource).writer(second { error("broken") }).exec(web, options) { }
        }
        assertEquals(NotSentReason.CHECK_FAILED to "broken", failed.reason to failed.cause?.message)
        val erring = tlsServer().also { it.enqueue(upgrade(ExecServer())) }
        val error = assertFailsWith<AssertionError> {
            client(erring, NoCredentialSource).writer(second { throw AssertionError("own") }).exec(web, options) { }
        }
        assertEquals("own", error.message)
        assertEquals(listOf(0, 0, 0), listOf(refused, failing, erring).map { it.requestCount }, "no upgrade was sent")

        val allowed = tlsServer()
        val exec = ExecServer()
        allowed.enqueue(upgrade(exec))
        client(allowed, NoCredentialSource).writer(second { true }).exec(web, options) { session ->
            exec.exit(0)
            session.awaitExit()
        }
        assertNull(allowed.takeRequest().headers[SendGates.HEADER], "the gate's header never leaves the engine")
    }

    @Test
    fun aV4ServerHasTheTerminalButNoHalfClose() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec, protocol = "v4.channel.k8s.io"))
        val options = ExecOptions(listOf("sh"), stdin = true, tty = true, terminalSize = TerminalSize(80, 24))
        val exit = client(server, NoCredentialSource).writer().exec(web, options) { session ->
            assertEquals(ChannelProtocol.V4, session.protocol)
            assertEquals("4:{\"Width\":80,\"Height\":24}", exec.next())
            session.resize(TerminalSize(132, 43))
            assertEquals("4:{\"Width\":132,\"Height\":43}", exec.next())
            assertEquals(false, session.closeStdin())
            exec.exit(0)
            session.awaitExit()
        }
        assertEquals(0, exit.code)
        assertEquals("/api/v1/namespaces/shop/pods/web/exec?command=sh&stdin=true&stdout=true&tty=true", server.takeRequest().target)
    }

    @Test
    fun onlyTheOfferedProtocolsAreOffered() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec, protocol = "v4.channel.k8s.io"))
        client(
            server,
            NoCredentialSource,
        ).writer().exec(web, ExecOptions(listOf("ls"), protocols = listOf(ChannelProtocol.V4))) { session ->
            exec.exit(0)
            session.awaitExit()
        }
        assertEquals("v4.channel.k8s.io", server.takeRequest().headers["Sec-WebSocket-Protocol"])
    }

    @Test
    fun aRefusedUpgradeKeepsTheServersStatus() = execTest {
        val server = tlsServer()
        val forbidden = """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"pods \"web\" is forbidden: User
            | \"reader\" cannot create resource \"pods/exec\" in API group \"\" in the namespace \"shop\"","reason":"Forbidden",
            |"details":{"name":"web","kind":"pods"},"code":403}
        """.trimMargin().replace("\n", "")
        server.enqueue(refusal(403, forbidden))
        server.enqueue(
            refusal(404, """{"kind":"Status","status":"Failure","message":"pods \"web\" not found","reason":"NotFound","code":404}"""),
        )
        server.enqueue(
            refusal(400, """{"kind":"Status","status":"Failure","message":"container nope is not valid for pod web","code":400}"""),
        )
        val client = client(server, StaticTokenCredentialSource(Secret("token")))
        val denied = assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
        assertEquals(403, denied.code)
        assertEquals(ExecFailureReason.FORBIDDEN, denied.execFailureReason)
        assertTrue("pods/exec" in denied.status.message.orEmpty())
        val missing = assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
        assertEquals(ExecFailureReason.POD_NOT_FOUND, missing.execFailureReason)
        val unknown =
            assertFailsWith<KubeException.Api> {
                client.writer().exec(web, ExecOptions(listOf("ls"), container = "nope")) { error("no session") }
            }
        assertEquals(ExecFailureReason.UNKNOWN_CONTAINER, unknown.execFailureReason)
    }

    @Test
    fun anUpgradeIsNeverRedirected() = execTest {
        val server = tlsServer()
        val other = tlsServer()
        val client = client(server, StaticTokenCredentialSource(Secret("token")))
        for (code in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse.Builder().code(code).addHeader("Location", "https://localhost:${other.port}/elsewhere").build())
            val error =
                assertFailsWith<KubeException.Transport> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
            assertEquals(TransportFailure.RedirectRefused, error.failure, "$code")
        }
        assertEquals(4, server.requestCount)
        assertEquals(0, other.requestCount, "the other host gets no request, and no token")
    }

    @Test
    fun aBare403IsAServerWithoutTheOfferedProtocols() = execTest {
        val server = tlsServer()
        server.enqueue(MockResponse.Builder().code(403).build())
        val error = assertFailsWith<KubeException.Transport> {
            client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") }
        }
        assertIs<TransportFailure.Protocol>(error.failure)
        assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, error.execFailureReason)
    }

    @Test
    fun anUpgradeWithoutAnOfferedSubprotocolIsRefused() = execTest {
        val server = tlsServer()
        server.enqueue(upgrade(ExecServer(), protocol = null))
        val error = assertFailsWith<KubeException.Transport> {
            client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") }
        }
        assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, error.execFailureReason)
    }

    @Test
    fun theKubeletsPlainTextForAStoppedContainerIsKept() = execTest {
        val server = tlsServer()
        server.enqueue(
            MockResponse.Builder().code(500).addHeader("Content-Type", "text/plain").body("container not found (\"app\")").build(),
        )
        val error = assertFailsWith<KubeException.Api> {
            client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("ls"), protocols = listOf(ChannelProtocol.V4))) {
                error("no session")
            }
        }
        assertEquals(500, error.code)
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, error.execFailureReason)
    }

    /**
     * The API server answers an exec into a stopped container with this 500 and then closes the connection, without
     * `Connection: close` (seen on k3s 1.37, `LiveExecTest`). The next upgrade must not go out on that connection:
     * OkHttp does not send it again (point 11 of `OkHttpEngineFactory`), so it failed as a lost connection.
     */
    @Test
    fun anUpgradeAfterARefusalDoesNotReuseTheConnectionTheServerClosed() = execTest {
        val server = tlsServer()
        server.enqueue(
            MockResponse.Builder().code(500).addHeader("Content-Type", "text/plain").body("container not found (\"app\")")
                .onResponseEnd(SocketEffect.CloseSocket()).build(),
        )
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val client = client(server, NoCredentialSource)
        val ended = assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, ended.execFailureReason)
        val exit = client.writer().exec(web, ExecOptions(listOf("true"))) { session ->
            exec.exit(0)
            session.awaitExit()
        }
        assertEquals(0, exit.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun otherPlainTextIsNotCopied() = execTest {
        val server = tlsServer()
        server.enqueue(MockResponse.Builder().code(500).body("secret: hunter2").build())
        val error =
            assertFailsWith<KubeException.Api> {
                client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("ls"))) { error("no") }
            }
        assertEquals(null, error.status.message)
        assertTrue("hunter2" !in error.toString())
    }

    @Test
    fun anUpgradeIsSentOnceAfterA401AndTheNextOneCarriesTheRenewedCredentials() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        // The API server's own refusal of the token: the source renews it, for the next request, not for this one.
        server.enqueue(refusal(401, API_SERVER_401))
        server.enqueue(upgrade(exec))
        val rotating = object : CredentialSource {
            var token = "old"
            var renewals = 0

            override suspend fun credentials(): Credentials = Credentials.Bearer(Secret(token))

            override suspend fun onUnauthorized(rejected: Credentials): Credentials {
                renewals++
                token = "new"
                return credentials()
            }
        }
        val client = client(server, rotating)
        var started = 0
        val rejected = assertFailsWith<KubeException.Unauthenticated> {
            client.writer().exec(web, ExecOptions(listOf("ls"))) {
                started++
                error("no session")
            }
        }
        assertEquals(UnauthenticatedReason.REJECTED, rejected.reason)
        assertTrue(rejected.credentialsRenewed)
        assertTrue(assertIs<KubeException.Api>(rejected.cause).isCredentialRejection)
        assertEquals(0, started, "no session, so no command")
        assertEquals(1, server.requestCount, "the upgrade was sent once")
        assertEquals("Bearer old", server.takeRequest().headers["Authorization"])

        // The caller asks again: a new exec, with the renewed token.
        val exit = client.writer().exec(web, ExecOptions(listOf("ls"))) { session ->
            exec.exit(0)
            session.awaitExit()
        }
        assertEquals(0, exit.code)
        assertEquals("Bearer new", server.takeRequest().headers["Authorization"])
        assertEquals(1, rotating.renewals)

        server.enqueue(refusal(401, API_SERVER_401))
        val static = assertFailsWith<KubeException.Unauthenticated> {
            client(server, StaticTokenCredentialSource(Secret("static"))).writer().exec(web, ExecOptions(listOf("ls"))) {
                error("no session")
            }
        }
        assertEquals(UnauthenticatedReason.REJECTED, static.reason)
        assertFalse(static.credentialsRenewed)
    }

    /**
     * OkHttp follows a 503 with `Retry-After: 0` by sending the request again on its own, below every interceptor of the
     * client and without asking the check; an upgrade has no body to make one-shot. The engine stops that second
     * upgrade before it is written, and the exec fails as the 503.
     */
    @Test
    fun anUpgradeAnswered503WithRetryAfter0IsSentOnceAndNoSessionStarts() = execTest {
        val server = tlsServer()
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("busy").build())
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val asked = AtomicInteger()
        val check = SendCheck {
            asked.incrementAndGet()
            true
        }
        var sessions = 0
        val error = assertFailsWith<KubeException.Api> {
            client(server, StaticTokenCredentialSource(Secret("token"))).writer(check).exec(web, ExecOptions(listOf("ls"))) {
                sessions++
            }
        }
        assertEquals(503, error.code)
        assertEquals(0, sessions, "no session started")
        assertEquals(1, server.requestCount, "the upgrade left once")
        assertFalse(exec.opened.isCompleted)
        assertEquals(2, asked.get(), "the check before the upgrade and the engine's gate, for one attempt")
    }

    @Test
    fun aWebhooksRefusalOfAnExecIsSentOnceAndLeavesTheCredentialsAlone() = execTest {
        for ((code, body) in listOf(401 to WEBHOOK_401, 429 to WEBHOOK_429)) {
            val server = tlsServer()
            server.enqueue(refusal(code, body))
            server.enqueue(upgrade(ExecServer()))
            var renewals = 0
            val source = object : CredentialSource {
                override suspend fun credentials(): Credentials = Credentials.Bearer(Secret("token"))

                override suspend fun onUnauthorized(rejected: Credentials): Credentials {
                    renewals++
                    return Credentials.Bearer(Secret("other"))
                }
            }
            val error = assertFailsWith<KubeException>("$code") {
                client(server, source).writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") }
            }
            val answer = (error as? KubeException.Unauthenticated)?.cause ?: error
            assertEquals(code, assertIs<KubeException.Api>(answer, "$code").code)
            assertTrue(assertIs<KubeException.Api>(answer).status.message.orEmpty().startsWith("admission webhook"))
            assertEquals(0, renewals, "$code")
            assertEquals(1, server.requestCount, "$code: the upgrade was sent once")
        }
    }

    @Test
    fun aBrokenConnectionIsLost() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val error = client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("sh"), stdin = true, tty = true)) { session ->
            exec.send(1, "$ ")
            exec.opened.await().close(1011, "gone")
            assertFailsWith<KubeException.Transport> { session.awaitExit() }
        }
        assertEquals(ExecFailureReason.CONNECTION_LOST, error.execFailureReason)
    }

    @Test
    fun cancellingTheCallerClosesTheConnection() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val client = client(server, NoCredentialSource)
        val running = async { client.writer().exec(web, ExecOptions(listOf("sh"), stdin = true, tty = true)) { awaitCancellation() } }
        exec.opened.await()
        running.cancel()
        withTimeout(5.seconds) { exec.closed.await() }
    }

    @Test
    fun theUserBlocksExceptionPassesUnchanged() = execTest {
        val server = tlsServer()
        server.enqueue(upgrade(ExecServer()))
        val error = assertFailsWith<IllegalArgumentException> {
            client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("ls"))) { throw IllegalArgumentException("mine") }
        }
        assertEquals("mine", error.message)
    }

    @Test
    fun aPodReferenceIsRequired() = execTest {
        val client = client(tlsServer(), NoCredentialSource)
        assertFailsWith<InvalidPathException> {
            client.writer().exec(pods.obj("web", "shop").subresource("log"), ExecOptions(listOf("ls"))) { }
        }
        val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
        assertFailsWith<InvalidPathException> { client.writer().exec(deployments.obj("web", "shop"), ExecOptions(listOf("ls"))) { } }
    }

    @Test
    fun plainHttpClustersUseTheCioEngine() = execTest {
        val server = plainServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        server.enqueue(
            refusal(404, """{"kind":"Status","status":"Failure","message":"pods \"web\" not found","reason":"NotFound","code":404}"""),
        )
        server.enqueue(MockResponse.Builder().code(403).build())
        val client = plainClient(server)
        val command = async {
            assertEquals("0:hello", exec.next())
            assertEquals("255:\u0000", exec.next())
            exec.send(1, "hello")
            exec.exit(0)
        }
        val result = client.writer().execAndCollect(web, ExecOptions(listOf("cat"), stdin = true), input = "hello".encodeToByteArray())
        command.await()
        assertEquals(0, result.exit.code)
        assertEquals("hello", result.stdout.decodeToString())
        assertEquals("websocket", server.takeRequest().headers["Upgrade"])
        val missing = assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
        assertEquals(ExecFailureReason.POD_NOT_FOUND, missing.execFailureReason)
        assertEquals(null, missing.status.message)
        // Ktor hands out no body of a refused upgrade on this engine: the status is all there is, so a bare 403 cannot
        // be told from a denial.
        val bare = assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } }
        assertEquals(403, bare.code)
    }

    @Test
    fun aConnectionThatStopsAnsweringPingsIsLost() = execTest {
        // A server that completes the handshake and then never answers: no pong comes back.
        rawServer(ByteArray(0)) { port ->
            val config = KubeClientConfig(transport = TransportConfig(timeouts = Timeouts(webSocketPing = 300.milliseconds)))
            // Through the OkHttp engine of a TLS cluster is what matters on Android; an http endpoint on the OkHttp
            // engine runs the same WebSocket client without TLS.
            val engine = engines.tls.engineFor(EngineSpec(TlsConfig(), config.transport.timeouts, config.transport.limits))
            val endpoint = ServerEndpoint.parse("http://127.0.0.1:$port", allowInsecureHttp = true)
            val client = KtorKubeClient(ClusterConnection(endpoint, TlsConfig(), NoCredentialSource), engine, config)
            val error = withTimeout(5.seconds) {
                client.writer().exec(web, ExecOptions(listOf("sh"), stdin = true, tty = true)) { session ->
                    assertFailsWith<KubeException.Transport> { session.awaitExit() }
                }
            }
            assertEquals(ExecFailureReason.CONNECTION_LOST, error.execFailureReason)
        }
    }

    @Test
    fun aSessionThatFellBehindEndsItsConnectionWhileTheBlockStillRuns() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val config = KubeClientConfig(transport = TransportConfig(limits = TransportLimits(maxStreamBacklogBytes = 1000)))
        client(server, NoCredentialSource, config).writer().exec(web, ExecOptions(listOf("yes"))) { session ->
            exec.send(1, "y".repeat(2000))
            val error = assertFailsWith<KubeException.Transport> { session.awaitExit() }
            assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, 1000), error.failure)
            assertEquals("failure", withTimeout(5.seconds) { exec.closed.await() }, "cancelled, not closed normally")
        }
    }

    @Test
    fun theCioEngineRefusesAFrameOverTheLimitByItsHeader() = execTest {
        // A binary message of 2 GiB less one byte, of which nothing but the header arrives.
        val header = byteArrayOf(0x82.toByte(), 127, 0, 0, 0, 0, 0x7F, -1, -1, -1)
        val ready = CountDownLatch(1)
        rawServer(header, ready) { port ->
            plainClient(port).writer().exec(web, ExecOptions(listOf("ls"))) { session ->
                ready.countDown()
                val error = assertFailsWith<KubeException.Transport> { withTimeout(5.seconds) { session.awaitExit() } }
                assertIs<TransportFailure.ResponseTooLarge>(error.failure, error.message)
            }
        }
    }

    @Test
    fun theCioEngineRefusesTheFirstFrameByItsHeaderToo() = execTest {
        // The header of 2 GiB less one byte in the same write as the answer to the upgrade: Ktor reads it before the client
        // has the session. Several times, because without the limit it depends on which thread is first.
        val header = byteArrayOf(0x82.toByte(), 127, 0, 0, 0, 0, 0x7F, -1, -1, -1)
        repeat(20) {
            rawServer(header, withTheAnswer = true) { port ->
                val error = assertFailsWith<KubeException.Transport> {
                    withTimeout(5.seconds) { plainClient(port).writer().exec(web, ExecOptions(listOf("ls"))) { it.awaitExit() } }
                }
                assertIs<TransportFailure.ResponseTooLarge>(error.failure, error.message)
            }
        }
    }

    @Test
    fun outputLargerThanAChunkArrivesWhole() = execTest {
        val server = tlsServer()
        val exec = ExecServer()
        server.enqueue(upgrade(exec))
        val big = "y".repeat(200_000)
        val result = client(server, NoCredentialSource).writer().exec(web, ExecOptions(listOf("yes"))) { session ->
            exec.send(1, big)
            exec.exit(0)
            session.output.toList().fold(ByteArray(0)) { all, piece -> all + piece.data }
        }
        assertContentEquals(big.encodeToByteArray(), result)
    }
}
