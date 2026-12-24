package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeFenceRefusedException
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
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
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
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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

    /**
     * A second HttpClient on the client's own engine (`::HttpClient` called through a value), with
     * the bearer token, has no mark; the fence refuses it, as it refuses a request whose mark a pipeline step removes,
     * and OkHttp called directly with the engine's client.
     */
    @Test
    fun aRequestAroundTheClientsHttpClientIsRefusedToo() = fenced {
        val client = client()
        val url = "https://localhost:${server.port}/api/v1/namespaces/shop/configmaps/web"
        val make: (HttpClientEngine, HttpClientConfig<*>.() -> Unit) -> HttpClient = ::HttpClient
        val plain = make(client.http().engine) { expectSuccess = false }
        val second = runCatching {
            plain.prepareRequest(url) {
                method = HttpMethod.Delete
                header(HttpHeaders.Authorization, "Bearer token-1")
            }.execute { }
        }
        assertTrue(second.isFailure, "a second HttpClient's DELETE failed")
        assertTrue(runCatching { plain.request(url) }.isFailure, "and its GET too: it carries no mark")

        val stripped = client()
        stripped.http().sendPipeline.intercept(HttpSendPipeline.State) { context.headers.remove(SendGates.MARK_HEADER) }
        assertTrue(runCatching { stripped.http().request(url) { method = HttpMethod.Delete } }.isFailure, "mark removed")

        val okHttp = ((client.http().engine.config as OkHttpConfig).preconfigured)!!
        val raw = runCatching {
            okHttp.newCall(okhttp3.Request.Builder().url(url).delete().header("Authorization", "Bearer token-1").build()).execute().close()
        }
        assertTrue(raw.exceptionOrNull() is java.io.IOException, "OkHttp directly")
        assertEquals(emptyList(), received.map { "${it.method} ${it.target}" }, "nothing left the engine")

        // A refusal is a fault of kube-kmp, not a lost connection: the client reports KubeFenceRefusedException.
        val engineFailure = KtorKubeClient::class.java.getDeclaredMethod("engineFailure", Throwable::class.java).apply {
            isAccessible = true
        }
        val mapped = engineFailure.invoke(client, second.exceptionOrNull()) as Throwable
        assertTrue(mapped is KubeFenceRefusedException && "nothing was sent" in mapped.message.orEmpty(), mapped.toString())
        plain.close()
        stripped.close()
        client.close()
    }

    /**
     * A call of the client itself whose request the fence refuses (a pipeline step dropped the mark, or the gate):
     * the call fails with KubeFenceRefusedException, a read and a write alike, and nothing left the engine.
     */
    @Test
    fun aCallTheFenceRefusesFailsWithItsOwnType() = fenced {
        val client = client()
        client.http().sendPipeline.intercept(HttpSendPipeline.State) {
            context.headers.remove(SendGates.MARK_HEADER)
            context.headers.remove(SendGates.HEADER)
        }
        val read = assertFailsWith<KubeFenceRefusedException> { client.get(configMaps.obj("web", "shop")) }
        assertIs<IllegalStateException>(read, "a catch of IllegalStateException still catches it")
        val asked = CopyOnWriteArrayList<OutgoingWrite>()
        assertFailsWith<KubeFenceRefusedException> {
            client.writer {
                asked += it
                true
            }.delete(configMaps.obj("web", "shop"))
        }
        assertEquals(1, asked.size, "asked once before the engine, never retried")
        assertEquals(emptyList(), received.map { "${it.method} ${it.target}" }, "nothing left the engine")
        client.close()
    }

    @Test
    fun aGetIntoAPodOrNodeIsRefusedByTheClientAndByTheFence() = fenced {
        val client = client()
        val service = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true).obj("web", "shop")
        // GET .../services/web/proxy/shutdown is a GET, but may change what runs behind the Service.
        assertFailsWith<IllegalArgumentException> { client.get(service.subresource("proxy")) }
        val viaHttp =
            runCatching { client.http().request("https://localhost:${server.port}/api/v1/namespaces/shop/services/web/proxy/shutdown") }
        assertTrue(viaHttp.isFailure)
        assertEquals(emptyList(), received.map { "${it.method} ${it.target}" })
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
        assertTrue(received.all { it.headers[SendGates.MARK_HEADER] == null && it.headers[SendGates.HEADER] == null }, "no mark leaves")
        // A request through the client's own HttpClient that reads passes as well.
        received.clear()
        client.http().request("https://localhost:${server.port}/version") { setBody("") }
        assertEquals(listOf("GET /version"), received.map { "${it.method} ${it.target}" })
        assertNull(received.single().headers[SendGates.MARK_HEADER])
        client.close()
    }
}
