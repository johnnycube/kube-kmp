package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.RetryPolicy
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val VERSION_JSON = """{"major":"1","minor":"37","gitVersion":"v1.37.3"}"""
private const val POD_JSON = """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"a","namespace":"shop"}}"""
private const val ADDED_LINE =
    """{"type":"ADDED","object":{"apiVersion":"v1","kind":"Pod","metadata":{"name":"a","namespace":"shop","resourceVersion":"7"}}}"""

/** HTTP/2 `INTERNAL_ERROR`, the code a server resets a stream with when its handler failed. */
private const val INTERNAL_ERROR = 2

/**
 * A write is sent at most once. The engines never send a request again on their own (also not after a `503` with
 * `Retry-After: 0`, which OkHttp follows whatever `retryOnConnectionFailure` says, unless the body is one-shot): OkHttp's
 * `retryOnConnectionFailure`, which Ktor's OkHttp engine turns on by default, re-sent a POST, PUT, PATCH or DELETE on
 * a new connection when the first one broke after the server had read it, so an applied create came back as 409 and
 * an applied delete as 404 (pock8s write-safety review). Each write case reads the write whole on the server, then
 * breaks the connection before answering; a resend would get the answer queued after it. Reads still survive a
 * pooled connection that the server closed, now through `RetryPolicy`, which retries GET only.
 *
 * The CIO engine of plain http clusters is checked the same way.
 */
class NoResendTest {
    private val root = HeldCertificate.Builder().certificateAuthority(1).commonName("resend-ca").ecdsa256().build()
    private val leaf = HeldCertificate.Builder()
        .commonName("localhost")
        .addSubjectAlternativeName("localhost")
        .signedBy(root)
        .ecdsa256()
        .build()
    private val handshake = HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build()
    private val servers = ArrayList<AutoCloseable>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))
    private val events = CopyOnWriteArrayList<HttpEvent>()
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }

    /** Every test ends within a minute, whatever the engines do. */
    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60.seconds, block) }

    private val config = KubeClientConfig(
        TransportConfig(
            timeouts = Timeouts(connect = 5.seconds, read = 5.seconds),
            retry = RetryPolicy(maxAttempts = 3, backoff = Backoff(initial = 10.milliseconds, max = 50.milliseconds)),
        ),
    )

    private fun tlsServer(protocols: List<Protocol>): MockWebServer = MockWebServer().apply {
        useHttps(handshake.sslSocketFactory())
        this.protocols = protocols
        start(InetAddress.getByName("127.0.0.1"), 0)
        servers += this
    }

    private fun plainServer(): MockWebServer = MockWebServer().apply {
        start(InetAddress.getByName("127.0.0.1"), 0)
        servers += this
    }

    private suspend fun tlsClient(port: Int): KubeClient = KubeClients.create(
        ClusterConnection(
            ServerEndpoint.parse("https://localhost:$port"),
            TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
            StaticTokenCredentialSource(Secret("t")),
        ),
        engines,
        config,
        listener = { events += it },
    )

    private suspend fun plainClient(server: MockWebServer): KubeClient = KubeClients.create(
        ClusterConnection(
            ServerEndpoint.parse("http://127.0.0.1:${server.port}", allowInsecureHttp = true),
            TlsConfig(),
            NoCredentialSource,
        ),
        engines,
        config,
        listener = { events += it },
    )

    /** One write of each kind, the method it is sent with, and what the server would answer a resend. */
    private enum class Write(val method: String, val resendCode: Int, val resendReason: String) {
        CREATE("POST", 409, "AlreadyExists"),
        UPDATE("PUT", 409, "Conflict"),
        PATCH("PATCH", 422, "Invalid"),
        DELETE("DELETE", 404, "NotFound"),
    }

    private suspend fun KubeClient.send(write: Write) {
        val pod = pods.obj("a", "shop")
        when (write) {
            Write.CREATE -> writer().create(pods.inNamespace("shop"), KubeObject.parse(POD_JSON))
            Write.UPDATE -> writer().update(pod, KubeObject.parse(POD_JSON))
            // Appends to a list: applied twice, the finalizer would be there twice.
            Write.PATCH -> writer().patch(pod, Patch.Json("""[{"op":"add","path":"/metadata/finalizers/-","value":"example.com/x"}]"""))
            Write.DELETE -> writer().delete(pod)
        }
    }

    /**
     * Warms a connection with one GET, then sends [write]: the server reads it whole and [breaks] the connection or
     * the stream before answering. The write must fail with `ConnectionLost` and reach the server exactly once.
     */
    private suspend fun assertSentOnce(server: MockWebServer, client: KubeClient, write: Write, breaks: SocketEffect, label: String) {
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).build())
        client.serverVersion()
        server.enqueue(MockResponse.Builder().onResponseStart(breaks).build())
        val resend =
            """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"${write.resendReason}","code":${write.resendCode}}"""
        server.enqueue(MockResponse.Builder().code(write.resendCode).body(resend).build())

        val failure = assertFailsWith<KubeException.Transport>(label) { client.send(write) }

        assertEquals(TransportFailure.ConnectionLost, failure.failure, label)
        assertEquals(2, server.requestCount, "$label: the warm-up GET and the write, nothing else")
        assertEquals("GET", server.takeRequest().method, label)
        assertEquals(write.method, server.takeRequest().method, label)
    }

    private fun writeIsSentOnceOverTls(write: Write) = bounded {
        val h1 = listOf(Protocol.HTTP_1_1)
        val h2 = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        val cases = listOf(
            Triple("h1, socket closed", h1, SocketEffect.CloseSocket()),
            Triple("h2, socket closed", h2, SocketEffect.CloseSocket()),
            Triple("h2, stream reset", h2, SocketEffect.CloseStream(INTERNAL_ERROR)),
        )
        for ((label, protocols, breaks) in cases) {
            val server = tlsServer(protocols)
            assertSentOnce(server, tlsClient(server.port), write, breaks, "$write $label")
        }
    }

    @Test
    fun aCreateIsSentOnceWhenTheConnectionBreaksAfterTheServerReadIt() = writeIsSentOnceOverTls(Write.CREATE)

    @Test
    fun anUpdateIsSentOnceWhenTheConnectionBreaksAfterTheServerReadIt() = writeIsSentOnceOverTls(Write.UPDATE)

    @Test
    fun aPatchIsSentOnceWhenTheConnectionBreaksAfterTheServerReadIt() = writeIsSentOnceOverTls(Write.PATCH)

    @Test
    fun aDeleteIsSentOnceWhenTheConnectionBreaksAfterTheServerReadIt() = writeIsSentOnceOverTls(Write.DELETE)

    /**
     * OkHttp sends a request again on its own after a `503` with `Retry-After: 0`, whatever `retryOnConnectionFailure`
     * says, below the gate: the server would run admission (and a webhook) twice. kube-kmp's engines make every request
     * body one-shot, so OkHttp hands the answer over instead.
     */
    private fun writeIsSentOnceAfterA503RetryAfter0(write: Write) = bounded {
        for (protocols in listOf(listOf(Protocol.HTTP_1_1), listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))) {
            val server = tlsServer(protocols)
            val client = tlsClient(server.port)
            val label = "$write over $protocols"
            server.enqueue(
                MockResponse.Builder().code(503).addHeader("Retry-After", "0")
                    .body("""{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"ServiceUnavailable","code":503}""").build(),
            )
            val resend =
                """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"${write.resendReason}","code":${write.resendCode}}"""
            server.enqueue(MockResponse.Builder().code(write.resendCode).body(resend).build())

            val failure = assertFailsWith<KubeException.Api>(label) { client.send(write) }

            assertEquals(503, failure.code, label)
            assertEquals(1, server.requestCount, "$label: sent once")
        }
    }

    @Test
    fun aCreateIsSentOnceAfterA503WithRetryAfter0() = writeIsSentOnceAfterA503RetryAfter0(Write.CREATE)

    @Test
    fun anUpdateIsSentOnceAfterA503WithRetryAfter0() = writeIsSentOnceAfterA503RetryAfter0(Write.UPDATE)

    @Test
    fun aPatchIsSentOnceAfterA503WithRetryAfter0() = writeIsSentOnceAfterA503RetryAfter0(Write.PATCH)

    @Test
    fun aDeleteIsSentOnceAfterA503WithRetryAfter0() = writeIsSentOnceAfterA503RetryAfter0(Write.DELETE)

    @Test
    fun aWriteToAPortNobodyListensOnIsTriedAgainAndTheCheckIsToldWhy() = bounded {
        // A port that was free a moment ago: the connect is refused, so nothing of the write left.
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val client = tlsClient(port)
        val seen = CopyOnWriteArrayList<OutgoingWrite>()
        val check = SendCheck {
            seen += it
            true
        }
        val failure = assertFailsWith<KubeException.Transport> {
            client.writer(check).delete(pods.obj("a", "shop"))
        }
        assertEquals(TransportFailure.Unreachable, failure.failure)
        // The OkHttp engine asks once more where the request leaves its queue, with the same OutgoingWrite.
        val attempts = ArrayList<OutgoingWrite>()
        seen.forEach { write -> if (attempts.none { it === write }) attempts += write }
        assertEquals(listOf(1, 2, 3), attempts.map { it.attempt }, "the policy's three attempts, each asked")
        assertEquals(listOf(0, 1, 2), attempts.map { it.earlierFailures.size })
        assertEquals(
            listOf(TransportFailure.Unreachable, TransportFailure.Unreachable),
            attempts.last().earlierFailures.map { (it as KubeException.Transport).failure },
        )
    }

    @Test
    fun anExecToAPortNobodyListensOnIsUnreachableAndTriedOnce() = bounded {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val failure = assertFailsWith<KubeException.Transport> {
            tlsClient(port).writer().exec(pods.obj("a", "shop"), ExecOptions(listOf("ls"))) { error("no session") }
        }
        assertEquals(TransportFailure.Unreachable, failure.failure, "proven: the connect was refused")
    }

    @Test
    fun plainHttpWritesAreSentOnceToo() = bounded {
        for (write in Write.entries) {
            val server = plainServer()
            assertSentOnce(server, plainClient(server), write, SocketEffect.CloseSocket(), "$write over CIO")
        }
    }

    /** What the listener saw, as status or failure per exchange. */
    private fun outcomes(): List<String> = events.map { (it.status ?: it.failure).toString() }

    @Test
    fun aReadOnAPooledConnectionTheServerClosedIsRetriedBySendingItAgain() = bounded {
        val server = tlsServer(listOf(Protocol.HTTP_1_1))
        val client = tlsClient(server.port)
        // The server closes the connection after this answer; the client's pool still holds it.
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).onResponseEnd(SocketEffect.CloseSocket()).build())
        client.serverVersion()
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).build())

        assertEquals("v1.37.3", client.serverVersion().gitVersion)

        // RetryPolicy, not the engine, sent it again: the attempt on the closed connection failed first.
        assertEquals(listOf("200", "ConnectionLost", "200"), outcomes())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aReadOnAPooledConnectionTheServerResetIsRetriedBySendingItAgain() = bounded {
        val server = ResettingTlsServer(handshake.sslContext()).also { servers += it }
        val client = tlsClient(server.port)
        client.serverVersion()
        // The server drops the idle connection with a TCP reset and without a TLS close_notify, as a NAT or load
        // balancer that forgot it does.
        server.resetConnections()

        assertEquals("v1.37.3", client.serverVersion().gitVersion)

        assertEquals(listOf("200", "ConnectionLost", "200"), outcomes())
        assertEquals(2, server.requests.get())
    }

    @Test
    fun aWatchOnAPooledConnectionTheServerClosedIsRetriedBeforeItsAnswer() = bounded {
        val server = tlsServer(listOf(Protocol.HTTP_1_1))
        val client = tlsClient(server.port)
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).onResponseEnd(SocketEffect.CloseSocket()).build())
        client.serverVersion()
        server.enqueue(MockResponse.Builder().chunkedBody(ADDED_LINE + "\n", 16).build())

        val received = client.watch(pods.inNamespace("shop")).toList()

        assertEquals(listOf("a"), received.map { (it as WatchEvent.Added).obj.name })
        assertEquals(listOf("200", "ConnectionLost", "200"), outcomes())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun aWatchIsNotRetriedOnceItsAnswerStarted() = bounded {
        val server = tlsServer(listOf(Protocol.HTTP_1_1))
        val client = tlsClient(server.port)
        server.enqueue(
            MockResponse.Builder().chunkedBody(ADDED_LINE + "\n", 16).onResponseBody(SocketEffect.CloseSocket()).build(),
        )
        server.enqueue(MockResponse.Builder().chunkedBody(ADDED_LINE + "\n", 16).build())

        assertFailsWith<KubeException.Transport> { client.watch(pods.inNamespace("shop")).toList() }

        assertEquals(1, server.requestCount)
        // One answer, then the failure of the same attempt; no second request.
        assertEquals(listOf("200", "ConnectionLost"), outcomes())
    }

    @Test
    fun plainHttpReadsSurviveAConnectionTheServerClosed() = bounded {
        val server = plainServer()
        val client = plainClient(server)
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).onResponseEnd(SocketEffect.CloseSocket()).build())
        client.serverVersion()
        server.enqueue(MockResponse.Builder().body(VERSION_JSON).build())

        assertEquals("v1.37.3", client.serverVersion().gitVersion)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun plainHttpOpensAConnectionPerRequest() = bounded {
        // Why CIO cannot resend on a stale connection: without pipelining it never reuses one.
        val server = plainServer()
        val client = plainClient(server)
        repeat(2) {
            server.enqueue(MockResponse.Builder().body(VERSION_JSON).build())
            client.serverVersion()
        }
        assertEquals(listOf(0, 1), List(2) { server.takeRequest().connectionIndex })
    }
}

/**
 * HTTP/1.1 over TLS, keep-alive, answering every GET with the server version. [resetConnections] drops every open
 * connection with a TCP reset (linger 0 on the raw socket), without a TLS close_notify.
 */
private class ResettingTlsServer(private val context: SSLContext) : AutoCloseable {
    private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val open = CopyOnWriteArrayList<Socket>()
    val requests = AtomicInteger()
    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true, name = "resetting-tls-server") {
            while (true) {
                val raw = try {
                    listener.accept()
                } catch (e: IOException) {
                    break
                }
                open += raw
                thread(isDaemon = true) { serve(raw) }
            }
        }
    }

    private fun serve(raw: Socket) {
        try {
            val tls = context.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, false) as SSLSocket
            tls.useClientMode = false
            val input = tls.inputStream
            val output = tls.outputStream
            while (true) {
                val head = ByteArrayOutputStream()
                while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
                    val next = input.read()
                    if (next < 0) return
                    head.write(next)
                }
                requests.incrementAndGet()
                val body = VERSION_JSON.toByteArray()
                val answer = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n"
                output.write(answer.toByteArray(Charsets.ISO_8859_1) + body)
                output.flush()
            }
        } catch (e: IOException) {
            // Reset by resetConnections or closed by the client.
        }
    }

    fun resetConnections() {
        for (raw in open) {
            raw.setSoLinger(true, 0)
            raw.close()
        }
        open.clear()
    }

    override fun close() {
        listener.close()
        resetConnections()
    }
}
