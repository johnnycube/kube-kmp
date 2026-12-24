package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.transport.WebSocketQueues
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val VERSION_ANSWER = """{"major":"1","minor":"37","gitVersion":"v1.37.3"}"""

/**
 * What the engine of [OkHttpEngineFactory] does with its connections and threads, against a local TLS server that speaks
 * HTTP/2: the pings of a connection that died without a word, the thread of each open stream, compression of WebSockets,
 * the send queue Ktor's session shows, and when an evicted engine stops.
 */
class OkHttpEngineTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("engine-ca").ecdsa256().build()
    private val leaf =
        HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
    private val open = ArrayList<AutoCloseable>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val tls = TlsConfig(TlsTrust.CustomCa(root.certificatePem()))
    private val web = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true).obj("web", "shop")

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        open.asReversed().forEach { it.close() }
    }

    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(60.seconds, block) }

    private fun server(answer: (RecordedRequest) -> MockResponse): MockWebServer = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
        open += this
    }

    private suspend fun client(port: Int, timeouts: Timeouts = Timeouts(), host: String = "localhost"): KubeClient = KubeClients.create(
        ClusterConnection(ServerEndpoint.parse("https://$host:$port"), tls, NoCredentialSource),
        engines,
        KubeClientConfig(TransportConfig(timeouts = timeouts)),
    ).also { open += it }

    private open class Closes : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    }

    /** A log whose first line comes at once and whose second never does, as a quiet container's. */
    private fun quietLog() = MockResponse.Builder().body("first\nsecond\n").throttleBody(6, 1, TimeUnit.MINUTES).build()

    private fun answers(request: RecordedRequest): MockResponse =
        if (request.url.encodedPath.endsWith("/log")) quietLog() else MockResponse.Builder().body(VERSION_ANSWER).build()

    /** Passes the bytes of each connection on until [silent]: from then on it takes them and passes nothing, and closes nothing. */
    private inner class Relay(private val target: Int) : AutoCloseable {
        @Volatile var silent = false
        val connections = AtomicInteger()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = listener.localPort

        init {
            open += this
            thread(isDaemon = true) {
                try {
                    while (true) {
                        val near = listener.accept()
                        // A connection made after the silence works: the network is fine, only the old connection is dead.
                        val old = connections.incrementAndGet() == 1
                        val far = Socket(InetAddress.getByName("127.0.0.1"), target)
                        sockets += listOf(near, far)
                        pump(near, far, old)
                        pump(far, near, old)
                    }
                } catch (_: IOException) {
                    // Closed.
                }
            }
        }

        private fun pump(from: Socket, to: Socket, old: Boolean) = thread(isDaemon = true) {
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val count = from.getInputStream().read(buffer)
                    if (count < 0) break
                    if (!(old && silent)) to.getOutputStream().write(buffer, 0, count)
                }
            } catch (_: IOException) {
                // Closed.
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { it.close() }
        }
    }

    @Test
    fun aFollowedLogOnAConnectionThatDiedSilentlyEndsAndTheNextCallWorks() = bounded {
        val relay = Relay(server(::answers).port)
        val client = client(relay.port, Timeouts(http2Ping = 300.milliseconds))
        val first = CompletableDeferred<String>()
        coroutineScope {
            val log = async {
                assertFailsWith<KubeException.Transport> { client.logs(web, LogOptions(follow = true)).collect { first.complete(it.text) } }
            }
            assertEquals("first", first.await())
            relay.silent = true
            assertEquals(TransportFailure.ConnectionLost, withTimeout(10.seconds) { log.await() }.failure)
        }
        assertEquals("37", client.serverVersion().minor)
        assertEquals(2, relay.connections.get(), "a new connection")
    }

    @Test
    fun moreStreamsThanTheSharedThreadsLeaveRoomForACall() = bounded {
        // Dispatchers.IO has 64 threads, and each open stream holds one while it waits for bytes.
        val client = client(server(::answers).port)
        val lines = List(70) { CompletableDeferred<String>() }
        coroutineScope {
            val logs = lines.map { line -> launch { client.logs(web, LogOptions(follow = true)).collect { line.complete(it.text) } } }
            assertEquals(List(70) { "first" }, withTimeout(20.seconds) { lines.awaitAll() })
            assertEquals("37", withTimeout(5.seconds) { client.serverVersion() }.minor)
            logs.forEach { it.cancel() }
        }
    }

    @Test
    fun aWebSocketIsNeverCompressed() = bounded {
        val offered = CompletableDeferred<String?>()
        val bomb = object : Closes() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Output of 4 MB of zeros, some 4 KB when it is compressed.
                webSocket.send(ByteArray(4_000_000).also { it[0] = 1 }.toByteString())
            }
        }
        val server = server { request ->
            offered.complete(request.headers["Sec-WebSocket-Extensions"])
            // A server that compresses without having been asked, which OkHttp by itself goes along with.
            MockResponse.Builder().addHeader("Sec-WebSocket-Protocol", "v5.channel.k8s.io")
                .addHeader("Sec-WebSocket-Extensions", "permessage-deflate").webSocketUpgrade(bomb).build()
        }
        val writer = client(server.port).writer()
        val error = assertFailsWith<KubeException.Transport> {
            writer.exec(web, ExecOptions(listOf("cat"))) {
                assertEquals(emptyList(), it.output.toList(), "none of it arrives")
                it.awaitExit()
            }
        }
        assertNull(offered.await(), "nothing is offered")
        assertTrue(error.failure is TransportFailure.Protocol || error.failure == TransportFailure.ConnectionLost, "was ${error.failure}")
    }

    @Test
    fun ktorsSessionShowsTheQueueOfItsWebSocket() = bounded {
        // The queue is found under the job of Ktor's session; a Ktor that builds its sessions otherwise would hide it.
        val server = server { MockResponse.Builder().webSocketUpgrade(Closes()).build() }
        val http = HttpClient(engines.tls.engineFor(EngineSpec(tls, Timeouts(), TransportLimits()))) { install(WebSockets) }
        http.use {
            SendGates.open { true }.use { gate ->
                it.webSocket("wss://localhost:${server.port}/", { header(SendGates.HEADER, gate.id) }) {
                    assertNotNull(WebSocketQueues.queuedBytes(coroutineContext))
                }
            }
        }
    }

    @Test
    fun anEvictedEngineStopsOnceItsLastClientIsClosed() = bounded {
        val server = server(::answers)
        val client = client(server.port)
        val spec = EngineSpec(tls, Timeouts(), TransportLimits())
        val engine = engines.tls.engineFor(spec)
        assertEquals("37", client.serverVersion().minor)
        engines.tls.evict(spec)
        assertEquals("37", client.serverVersion().minor, "an open client keeps its engine")
        assertTrue(engine.coroutineContext.job.isActive)
        assertIs<KtorKubeClient>(client).close()
        withTimeout(10.seconds) { engine.coroutineContext.job.join() }
        assertFalse(engine.coroutineContext.job.isActive)
    }

    @Test
    fun aServerThatDoesNotSpeakTlsIsATlsFailureAskedOnce() = bounded {
        // Answers a ClientHello as a Go server without TLS does.
        val plain = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { open += it }
        val connections = AtomicInteger()
        thread(isDaemon = true) {
            try {
                while (true) {
                    plain.accept().use {
                        connections.incrementAndGet()
                        it.getInputStream().read(ByteArray(8192))
                        it.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n400 Bad Request".toByteArray())
                    }
                }
            } catch (_: IOException) {
                // Closed.
            }
        }
        val client = client(plain.localPort)
        assertEquals(TransportFailure.Tls(), assertFailsWith<KubeException.Transport> { client.serverVersion() }.failure)
        assertEquals(1, connections.get(), "no retry")
        val exec = assertFailsWith<KubeException.Transport> {
            client.writer().exec(web, ExecOptions(listOf("true"))) { it.awaitExit() }
        }
        assertEquals(TransportFailure.Tls(), exec.failure)
    }

    @Test
    fun aTlsHandshakeThatDoesNotGoOnCountsAgainstTheReadTimeout() = bounded {
        // Accepts connections, by its backlog, and never answers.
        val silent = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { open += it }
        val client = client(silent.localPort, Timeouts(connect = 20.seconds, read = 300.milliseconds), host = "127.0.0.1")
        val error = withTimeout(15.seconds) { assertFailsWith<KubeException.Transport> { client.serverVersion() } }
        assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), error.failure)
    }
}
