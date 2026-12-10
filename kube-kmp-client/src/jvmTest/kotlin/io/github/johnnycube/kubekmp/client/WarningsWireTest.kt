package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.collectWarnings
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

private const val SETTINGS =
    """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop","resourceVersion":"7","uid":"u-1"}}"""

/**
 * `Warning` headers end to end, over a real local server: the OkHttp engine over HTTP/1.1 and HTTP/2 with TLS, and the
 * CIO engine of plain http clusters. Several headers, several warnings in one header, an error answer.
 */
class WarningsWireTest {
    private val root = HeldCertificate.Builder().certificateAuthority(1).commonName("warn-ca").ecdsa256().build()
    private val leaf = HeldCertificate.Builder().commonName(
        "localhost",
    ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
    private val handshake = HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build()
    private val servers = ArrayList<MockWebServer>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))
    private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
    private val settings = configMaps.obj("settings", "shop")
    private val config = KubeClientConfig(TransportConfig(timeouts = Timeouts(connect = 5.seconds, read = 5.seconds)))

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }

    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60.seconds, block) }

    private fun server(tls: List<Protocol>?): MockWebServer = MockWebServer().apply {
        if (tls != null) {
            useHttps(handshake.sslSocketFactory())
            protocols = tls
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
        servers += this
    }

    private suspend fun client(server: MockWebServer, tls: Boolean): KubeClient = KubeClients.create(
        if (tls) {
            ClusterConnection(
                ServerEndpoint.parse("https://localhost:${server.port}"),
                TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
                StaticTokenCredentialSource(Secret("t")),
            )
        } else {
            ClusterConnection(
                ServerEndpoint.parse("http://127.0.0.1:${server.port}", allowInsecureHttp = true),
                TlsConfig(),
                NoCredentialSource,
            )
        },
        engines,
        config,
    )

    private fun answer(code: Int, body: String, vararg warnings: String): MockResponse =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").apply {
            warnings.forEach { addHeader("Warning", it) }
        }.body(body).build()

    private fun everyEngine(block: suspend (KubeClient, String) -> Unit) = bounded {
        val cases = listOf(
            "OkHttp h1" to listOf(Protocol.HTTP_1_1),
            "OkHttp h2" to listOf(Protocol.HTTP_2, Protocol.HTTP_1_1),
            "CIO plain http" to null,
        )
        for ((label, protocols) in cases) {
            val server = server(protocols)
            server.enqueue(answer(200, SETTINGS, """299 - "first"""", """299 - "second, with a comma", 299 - "third \"quoted\"""""))
            server.enqueue(
                answer(
                    409,
                    """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"Conflict","code":409}""",
                    """299 - "conflict warning"""",
                ),
            )
            block(client(server, tls = protocols != null), label)
        }
    }

    @Test
    fun everyEngineHandsOverEveryWarningOfASuccessAndOfAnError() = everyEngine { client, label ->
        val dryRun = collectWarnings {
            client.writer().update(settings, KubeObject.parse(SETTINGS), UpdateOptions(WriteOptions(dryRun = true)))
        }
        assertEquals(listOf("first", "second, with a comma", "third \"quoted\""), dryRun.warnings.map { it.text }, label)
        val failed = collectWarnings { assertFailsWith<KubeException.Api> { client.writer().update(settings, KubeObject.parse(SETTINGS)) } }
        assertEquals(listOf("conflict warning"), failed.value.warnings.map { it.text }, label)
        assertEquals(listOf("conflict warning"), failed.warnings.map { it.text }, label)
    }
}
