package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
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
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val LIVE =
    """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop","resourceVersion":"7","uid":"u-1"}}"""

/**
 * The bytes of saving an edit, over a real local server: what an update and a server-side apply put on the wire is
 * what the caller gave, byte for byte, and what the [io.github.johnnycube.kubekmp.writes.SendCheck] was shown
 * ([OutgoingWrite]) is what arrived: method, path, query, media type and body. Dry run and real, `fieldValidation=Strict`,
 * with and without `force`, on the OkHttp engine over HTTP/1.1 and HTTP/2 with TLS and on the CIO engine of plain http
 * clusters.
 */
class EditWireTest {
    private val root = HeldCertificate.Builder().certificateAuthority(1).commonName("edit-ca").ecdsa256().build()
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

    /** One write of an editor: what it sends, the body it must carry, and the query it must name, in order. */
    private class Case(
        val label: String,
        val body: String,
        val query: List<Pair<String, String>>,
        val send: suspend (io.github.johnnycube.kubekmp.writes.KubeWriter) -> Unit,
    )

    private val strictDryRun = WriteOptions(dryRun = true, fieldManager = "pock8s", fieldValidation = FieldValidation.STRICT)
    private val strictDryRunQuery = listOf("dryRun" to "All", "fieldManager" to "pock8s", "fieldValidation" to "Strict")

    /** An edited object read from the cluster: its managedFields, a non-ASCII value, keys in the server's order. */
    private val edited = KubeObject.parse(
        """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop","resourceVersion":"7",""" +
            """"uid":"u-1","managedFields":[{"manager":"kubectl-create","operation":"Update","fieldsType":"FieldsV1",""" +
            """"fieldsV1":{"f:data":{".":{},"f:greeting":{}}}}]},"data":{"greeting":"grüß dich 🙂","z":"1","a":"2"}}""",
    )

    /** An apply configuration as a person typed it: YAML, with a comment and a value YAML 1.1 would read as false. */
    private val typed = "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: settings   # mine\ndata:\n  enabled: \"no\"\n  é: \"✓\"\n"

    /** JSON in a spelling no serializer writes: spaces, a key order of its own, an escaped character. */
    private val spaced = """{ "kind" : "ConfigMap", "apiVersion":"v1", "metadata":{"name":"settings"}, "data":{"a":"é"} }"""

    private val cases = listOf(
        Case("update, Strict dry run", edited.raw.toString(), strictDryRunQuery) {
            it.update(settings, edited, UpdateOptions(strictDryRun))
        },
        Case("update", edited.raw.toString(), listOf("fieldManager" to "pock8s")) {
            it.update(settings, edited, UpdateOptions(WriteOptions(fieldManager = "pock8s")))
        },
        Case("apply of typed YAML, Strict dry run, force", typed, strictDryRunQuery + ("force" to "true")) {
            it.patch(settings, Patch.Apply(typed, "pock8s", force = true), PatchOptions(strictDryRun))
        },
        Case("apply of spaced JSON, no force", spaced, listOf("fieldManager" to "pock8s")) {
            it.patch(settings, Patch.Apply(spaced, "pock8s"), PatchOptions())
        },
        Case("apply of spaced JSON, dry run, no force", spaced, listOf("dryRun" to "All", "fieldManager" to "pock8s")) {
            it.patch(settings, Patch.Apply(spaced, "pock8s"), PatchOptions(WriteOptions(dryRun = true)))
        },
        Case(
            "Patch.Apply.of, force",
            Patch.Apply.of(edited, "pock8s").body,
            listOf("fieldManager" to "pock8s", "fieldValidation" to "Strict", "force" to "true"),
        ) {
            it.patch(
                settings,
                Patch.Apply.of(edited, "pock8s", force = true),
                PatchOptions(WriteOptions(fieldValidation = FieldValidation.STRICT)),
            )
        },
    )

    @Test
    fun whatTheCheckSawAndTheBytesGivenAreWhatArrived() = bounded {
        val engineCases = listOf(
            "OkHttp h1" to listOf(Protocol.HTTP_1_1),
            "OkHttp h2" to listOf(Protocol.HTTP_2, Protocol.HTTP_1_1),
            "CIO plain http" to null,
        )
        for ((engine, protocols) in engineCases) {
            val server = server(protocols)
            repeat(cases.size) {
                server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(LIVE).build())
            }
            val seen = ArrayList<OutgoingWrite>()
            val writer = client(server, tls = protocols != null).writer {
                seen += it
                true
            }
            for (case in cases) {
                val label = "$engine, ${case.label}"
                val before = seen.size
                case.send(writer)
                // The OkHttp engines ask the check a second time where the write leaves their queue (SendGates).
                val shown = seen.drop(before)
                assertEquals(if (protocols == null) 1 else 2, shown.size, label)
                val arrived = server.takeRequest()
                // The engine spoke the protocol the case names: HTTP/2 where the server offers it.
                assertEquals(if (protocols?.first() == Protocol.HTTP_2) "HTTP/2" else "HTTP/1.1", arrived.version, label)
                val bytes = arrived.body?.toByteArray()
                assertContentEquals(case.body.encodeToByteArray(), bytes, label)
                assertEquals(case.query, arrived.queryPairs(), label)
                assertEquals("/api/v1/namespaces/shop/configmaps/settings", arrived.url.encodedPath, label)
                val update = case.label.startsWith("update")
                assertEquals(if (update) "PUT" else "PATCH", arrived.method, label)
                val mediaType = if (update) "application/json" else "application/apply-patch+yaml"
                assertEquals(mediaType, arrived.headers["Content-Type"]?.substringBefore(';'), label)
                for (write in shown) {
                    assertEquals(if (update) WriteKind.UPDATE else WriteKind.PATCH, write.kind, label)
                    assertContentEquals(bytes, write.body(), label)
                    assertEquals(arrived.queryPairs(), write.query, label)
                    assertEquals(arrived.method, write.method, label)
                    assertEquals(mediaType, write.contentType, label)
                    assertEquals("settings", write.name, label)
                    assertEquals("shop", write.namespace, label)
                    assertEquals("configmaps", write.resource, label)
                }
            }
        }
    }

    @Test
    fun applyOfDropsOnlyManagedFieldsAndTheConstructorNothing() {
        val viaOf = KubeObject.parse(Patch.Apply.of(edited, "pock8s").body)
        val metadata = edited.raw["metadata"] as JsonObject
        assertEquals(JsonObject(edited.raw + ("metadata" to JsonObject(metadata - "managedFields"))), viaOf.raw)
        assertEquals(typed, Patch.Apply(typed, "pock8s").body)
    }

    private fun RecordedRequest.queryPairs(): List<Pair<String, String>> =
        List(url.querySize) { url.queryParameterName(it) to url.queryParameterValue(it).orEmpty() }
}
