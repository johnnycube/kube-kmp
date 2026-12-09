package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)

/**
 * The run-time fence of the OkHttp engines (SendGates): a request of the client that does not read leaves only through
 * the writer, whatever code built it. The planted "read" goes around every source rule: it takes the client's own
 * HttpClient by reflection, where code in the client would just use it, and builds its method at run time.
 */
class SendFenceTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val received = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer().apply {
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"web","namespace":"shop"}}""").build()
            }
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))

    @AfterTest
    fun stop() {
        runBlocking { engines.close() }
        server.close()
    }

    private suspend fun client(): KtorKubeClient = KubeClients.create(
        ClusterConnection(
            ServerEndpoint.parse("https://localhost:${server.port}"),
            TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
            StaticTokenCredentialSource(Secret("token-1")),
        ),
        engines,
    )

    /** The client's own HttpClient, as any code inside the client has it. */
    private fun KtorKubeClient.http(): HttpClient =
        KtorKubeClient::class.java.getDeclaredField("http").apply { isAccessible = true }.get(this) as HttpClient

    private fun fenced(block: suspend () -> Unit) = runBlocking { withTimeout(20.seconds) { block() } }

    @Test
    fun aPlantedReadThatDeletesThroughTheClientsOwnHttpIsRefusedBeforeItLeaves() = fenced {
        val client = client()
        val url = "https://localhost:${server.port}/api/v1/namespaces/shop/configmaps/web"
        val verb = String(charArrayOf('D', 'E', 'L', 'E', 'T', 'E'))
        val refused = runCatching { client.http().request(url) { method = HttpMethod.parse(verb) } }
        assertTrue(refused.isFailure, "the DELETE failed")
        // A POST that is no review, and an upgrade, the same way.
        assertTrue(runCatching { client.http().request(url.substringBeforeLast('/')) { method = HttpMethod.Post } }.isFailure)
        assertTrue(runCatching { client.http().request(url) { header("Upgrade", "websocket") } }.isFailure)
        assertEquals(emptyList(), received.map { "${it.method} ${it.target}" }, "nothing left the engine")
        client.close()
    }

    @Test
    fun readsReviewsAndTheWriterPass() = fenced {
        val client = client()
        val web = configMaps.obj("web", "shop")
        client.get(web)
        for (resource in ReviewResource.entries) {
            client.review(
                resource,
                KubeObject.parse("""{"apiVersion":"authorization.k8s.io/v1","kind":"SelfSubjectAccessReview","spec":{}}"""),
            )
        }
        client.writer().delete(web)
        client.writer().create(
            configMaps.inNamespace("shop"),
            KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"c"}}"""),
        )
        assertEquals(
            listOf("GET", "POST", "POST", "POST", "DELETE", "POST"),
            received.map { it.method },
        )
        assertTrue(received.all { it.headers[SendGates.API_HEADER] == null && it.headers[SendGates.HEADER] == null }, "no mark leaves")
        // A request through the client's own HttpClient that reads passes as well.
        received.clear()
        client.http().request("https://localhost:${server.port}/version") { setBody("") }
        assertEquals(listOf("GET /version"), received.map { "${it.method} ${it.target}" })
        assertNull(received.single().headers[SendGates.API_HEADER])
        client.close()
    }
}
