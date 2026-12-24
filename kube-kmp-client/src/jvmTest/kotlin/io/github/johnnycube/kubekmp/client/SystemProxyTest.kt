package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A name that exists nowhere but in the server's certificate: only the proxy can reach the server by it. */
private const val HOST = "kube.proxied.invalid"

/**
 * The OkHttp engine follows the proxy of the system, Java's default [ProxySelector] (on Android the one of the Wi-Fi), for
 * requests and for WebSockets. The proxy gets a CONNECT with the host and the port, and carries a TLS connection that ends at
 * the API server.
 */
class SystemProxyTest {
    private val previous: ProxySelector? = ProxySelector.getDefault()
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("proxy-ca").ecdsa256().build()
    private val leaf = HeldCertificate.Builder().commonName(HOST).addSubjectAlternativeName(HOST).signedBy(root).ecdsa256().build()
    private val open = ArrayList<AutoCloseable>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))

    @AfterTest
    fun tearDown() {
        ProxySelector.setDefault(previous)
        runBlocking { engines.close() }
        open.asReversed().forEach { it.close() }
    }

    /** The system's settings: a proxy at [port] for [HOST], and for every other host what was set before the test. */
    private fun systemProxy(port: Int) = ProxySelector.setDefault(object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = if (uri.host == HOST) {
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), port)))
        } else {
            previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    })

    @Test
    fun requestsAndWebSocketsGoThroughTheSystemProxyWhichSeesOnlyTheHostAndThePort() = runBlocking<Unit> {
        val server = MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
            start(InetAddress.getLoopbackAddress(), 0)
            open += this
        }
        server.enqueue(MockResponse.Builder().body("""{"major":"1","minor":"37","gitVersion":"v1.37.3"}""").build())
        server.enqueue(MockResponse.Builder().code(404).build())
        val proxy = ConnectProxy(server.port).also { open += it }
        systemProxy(proxy.port)
        val client = KubeClients.create(
            ClusterConnection(
                ServerEndpoint.parse("https://$HOST:${server.port}"),
                TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
                StaticTokenCredentialSource(Secret("hunter2")),
            ),
            engines,
        ).also { open += it }
        withTimeout(30.seconds) {
            assertEquals("37", client.serverVersion().minor)
            val web = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true).obj("web", "shop")
            val refused = assertFailsWith<KubeException.Api> {
                client.writer().exec(web, ExecOptions(listOf("true"))) { it.awaitExit() }
            }
            assertTrue(refused.isNotFound)
        }
        assertEquals(2, proxy.requests.size, "one tunnel for the request, one for the WebSocket")
        for (request in proxy.requests) {
            assertEquals("CONNECT $HOST:${server.port} HTTP/1.1", request.first())
            val headers = request.drop(1).map { it.substringBefore(':').lowercase() }.toSet()
            assertTrue(headers.all { it in setOf("host", "proxy-connection", "user-agent") }, "$headers")
        }
    }

    /** An HTTP proxy that takes one CONNECT per connection and tunnels it to [target], whatever it names. */
    private class ConnectProxy(private val target: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()

        /** The lines of each CONNECT. */
        val requests = CopyOnWriteArrayList<List<String>>()
        val port: Int get() = listener.localPort

        init {
            background {
                while (true) {
                    val near = listener.accept().also { sockets += it }
                    background { serve(near) }
                }
            }
        }

        private fun background(block: () -> Unit) = thread(isDaemon = true) {
            try {
                block()
            } catch (_: IOException) {
                // Closed.
            }
        }

        private fun serve(near: Socket) {
            val input = near.getInputStream()
            requests += generateSequence { line(input) }.takeWhile { it.isNotEmpty() }.toList()
            val far = Socket(InetAddress.getLoopbackAddress(), target).also { sockets += it }
            near.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            background { pass(far.getInputStream(), near.getOutputStream()) }
            pass(input, far.getOutputStream())
        }

        /** Read byte by byte, so that nothing of the TLS after the request is taken. */
        private fun line(input: InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte < 0) return null
                if (byte == '\n'.code) return line.toString().removeSuffix("\r")
                line.append(byte.toChar())
            }
        }

        private fun pass(from: InputStream, to: OutputStream) = to.use { from.copyTo(it) }

        override fun close() {
            listener.close()
            sockets.forEach { it.close() }
        }
    }
}
