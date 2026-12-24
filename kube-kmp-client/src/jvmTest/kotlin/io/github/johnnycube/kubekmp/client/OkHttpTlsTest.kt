package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TlsProblem
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.ClientIdentity
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EngineErrors
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.InsecureTlsApi
import io.github.johnnycube.kubekmp.transport.JvmClientIdentity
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
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val VERSION = """{"major":"1","minor":"37","gitVersion":"v1.37.3"}"""
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

private fun ca(name: String): HeldCertificate = HeldCertificate.Builder().certificateAuthority(1).commonName(name).ecdsa256().build()

private fun leaf(issuer: HeldCertificate, vararg names: String): HeldCertificate = HeldCertificate.Builder()
    .commonName(names.first())
    .apply { names.forEach { addSubjectAlternativeName(it) } }
    .signedBy(issuer)
    .ecdsa256()
    .build()

/** Computed independently of the library: SHA-256 over the DER SubjectPublicKeyInfo. */
private fun pinOf(certificate: HeldCertificate): Sha256Fingerprint =
    Sha256Fingerprint.fromBytes(MessageDigest.getInstance("SHA-256").digest(certificate.certificate.publicKey.encoded))

/**
 * TLS behaviour of [OkHttpEngineFactory] through [KubeClients], against a local TLS server with real
 * certificates: custom CA, pinning (match, CA change, an appended pinned CA), server name, IP SANs, client
 * certificates, the insecure opt-in, redirects and decompressed body size.
 */
class OkHttpTlsTest {
    private val root = ca("cluster-ca")
    private val otherRoot = ca("other-ca")
    private val servers = ArrayList<MockWebServer>()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()), EnginePool(PlainHttpEngineFactory()))

    @AfterTest
    fun tearDown() {
        runBlocking { engines.close() }
        servers.forEach { it.close() }
    }

    private fun server(
        certificate: HeldCertificate,
        vararg chain: HeldCertificate,
        clientCa: HeldCertificate? = null,
    ): MockWebServer {
        val handshake = HandshakeCertificates.Builder()
            .heldCertificate(certificate, *chain.map { it.certificate }.toTypedArray())
            .apply { clientCa?.let { addTrustedCertificate(it.certificate) } }
            .build()
        val server = MockWebServer()
        server.useHttps(handshake.sslSocketFactory())
        if (clientCa != null) server.requireClientAuth()
        server.start(LOOPBACK, 0)
        servers += server
        return server
    }

    /** A TLS server that presents exactly [chain] after [certificate], valid or not. */
    private fun serverWithRawChain(certificate: HeldCertificate, vararg chain: HeldCertificate): MockWebServer {
        val certificates = (listOf(certificate) + chain).map { it.certificate }.toTypedArray()
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf("server")

            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = "server"

            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String = "server"

            override fun getCertificateChain(alias: String?): Array<X509Certificate> = certificates

            override fun getPrivateKey(alias: String?): PrivateKey = certificate.keyPair.private
        }
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), null, null) }
        val server = MockWebServer()
        server.useHttps(context.socketFactory)
        server.start(LOOPBACK, 0)
        servers += server
        return server
    }

    private suspend fun client(
        server: MockWebServer,
        host: String,
        tls: TlsConfig,
        credentials: CredentialSource = StaticTokenCredentialSource(Secret("token-1")),
        config: KubeClientConfig = KubeClientConfig(TransportConfig(timeouts = Timeouts(connect = 5.seconds, read = 5.seconds))),
    ): KubeClient {
        val endpoint = ServerEndpoint.parse("https://$host:${server.port}")
        return KubeClients.create(ClusterConnection(endpoint, tls, credentials), engines, config)
    }

    private fun MockWebServer.answer(body: String = VERSION) = enqueue(MockResponse.Builder().body(body).build())

    private fun customCa(vararg cas: HeldCertificate) = TlsTrust.CustomCa(cas.joinToString("") { it.certificatePem() })

    private suspend fun tlsFailure(block: suspend () -> Unit): TransportFailure =
        assertFailsWith<KubeException.Transport> { block() }.failure

    @Test
    fun aCustomCaIsTrustedForItsClusterAndTheTokenIsSent() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        server.answer()
        assertEquals("37", client(server, "localhost", TlsConfig(customCa(root))).serverVersion().minor)
        assertEquals("Bearer token-1", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun systemRootsDoNotTrustAPrivateClusterCa() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        assertEquals(
            TransportFailure.Tls(TlsProblem.UNTRUSTED_ISSUER),
            tlsFailure {
                client(server, "localhost", TlsConfig()).serverVersion()
            },
        )
    }

    @Test
    fun aCustomCaIsNotGlobal() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        server.answer()
        client(server, "localhost", TlsConfig(customCa(root))).serverVersion()
        assertEquals(
            TransportFailure.Tls(TlsProblem.UNTRUSTED_ISSUER),
            tlsFailure {
                client(server, "localhost", TlsConfig(customCa(otherRoot))).serverVersion()
            },
        )
        assertEquals(
            TransportFailure.Tls(TlsProblem.UNTRUSTED_ISSUER),
            tlsFailure {
                client(server, "localhost", TlsConfig()).serverVersion()
            },
        )
    }

    @Test
    fun aMatchingCaPinIsAccepted() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        server.answer()
        val pinned = TlsTrust.Pinned(setOf(pinOf(otherRoot), pinOf(root)), base = customCa(root))
        assertEquals("37", client(server, "localhost", TlsConfig(pinned)).serverVersion().minor)
    }

    @Test
    fun aChangedCaFailsWithCaChangedAndTheTokenIsNeverSent() = runBlocking<Unit> {
        // The cluster rotated to a CA that the base trust accepts, but the user pinned the old one.
        val rotated = ca("rotated-ca")
        val server = server(leaf(rotated, "localhost"), rotated)
        val pinned = TlsTrust.Pinned(setOf(pinOf(root)), base = customCa(root, rotated))
        val failure = assertIs<TransportFailure.CaChanged>(tlsFailure { client(server, "localhost", TlsConfig(pinned)).serverVersion() })
        assertEquals(setOf(pinOf(root)), failure.pinnedSpkiSha256)
        assertEquals(listOf(pinOf(rotated)), failure.presentedSpkiSha256)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aPinnedCaAppendedToAnotherChainDoesNotMatch() = runBlocking<Unit> {
        // The server presents the pinned CA as an extra certificate, but the leaf is signed by another CA.
        val server = serverWithRawChain(leaf(otherRoot, "localhost"), otherRoot, root)
        val pinned = TlsTrust.Pinned(setOf(pinOf(root)), base = customCa(root, otherRoot))
        val failure = assertIs<TransportFailure.CaChanged>(tlsFailure { client(server, "localhost", TlsConfig(pinned)).serverVersion() })
        assertEquals(listOf(pinOf(otherRoot)), failure.presentedSpkiSha256)
    }

    @Test
    fun aPinIsCheckedOnWebSocketUpgradesToo() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        val pinned = TlsConfig(TlsTrust.Pinned(setOf(pinOf(otherRoot)), base = customCa(root)))
        val engine = engines.tls.engineFor(EngineSpec(pinned, Timeouts(), TransportLimits()))
        val http = HttpClient(engine) { install(WebSockets) }
        // With a gate, as the writer sends an upgrade, so that the fence lets it reach the handshake.
        val error = SendGates.open { true }.use { gate ->
            assertFailsWith<Exception> {
                http.webSocket("wss://localhost:${server.port}/api/v1/namespaces/a/pods/b/exec", { header(SendGates.HEADER, gate.id) }) { }
            }
        }
        assertIs<TransportFailure.CaChanged>(assertIs<KubeException.Transport>(EngineErrors.classify(error)).failure)
        http.close()
    }

    @Test
    fun theServerNameIsUsedForSniAndVerification() = runBlocking<Unit> {
        val server = server(leaf(root, "kube.internal"), root)
        server.answer()
        val client = client(server, "127.0.0.1", TlsConfig(customCa(root), serverName = "kube.internal"))
        assertEquals("37", client.serverVersion().minor)
        assertEquals(listOf("kube.internal"), server.takeRequest().handshakeServerNames)
    }

    @Test
    fun withoutTheServerNameTheSameCertificateIsRejected() = runBlocking<Unit> {
        val server = server(leaf(root, "kube.internal"), root)
        assertEquals(
            TransportFailure.Tls(TlsProblem.HOST_NAME_MISMATCH),
            tlsFailure {
                client(server, "127.0.0.1", TlsConfig(customCa(root))).serverVersion()
            },
        )
    }

    @Test
    fun aWrongServerNameIsRejected() = runBlocking<Unit> {
        val server = server(leaf(root, "kube.internal"), root)
        val tls = TlsConfig(customCa(root), serverName = "other.internal")
        assertEquals(TransportFailure.Tls(TlsProblem.HOST_NAME_MISMATCH), tlsFailure { client(server, "127.0.0.1", tls).serverVersion() })
    }

    @Test
    fun anIpAddressServerIsVerifiedAgainstIpSans() = runBlocking<Unit> {
        val withIp = server(leaf(root, "127.0.0.1"), root)
        withIp.answer()
        assertEquals("37", client(withIp, "127.0.0.1", TlsConfig(customCa(root))).serverVersion().minor)

        val dnsOnly = server(leaf(root, "localhost"), root)
        assertEquals(
            TransportFailure.Tls(TlsProblem.HOST_NAME_MISMATCH),
            tlsFailure {
                client(dnsOnly, "127.0.0.1", TlsConfig(customCa(root))).serverVersion()
            },
        )
    }

    @Test
    fun aCertificateOutsideItsDatesIsRefusedWithThatReason() = runBlocking<Unit> {
        fun dated(from: Long, to: Long) = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost")
            .validityInterval(System.currentTimeMillis() + from, System.currentTimeMillis() + to).signedBy(root).ecdsa256().build()
        val day = 24L * 60 * 60 * 1000
        for ((certificate, reason) in listOf(
            dated(-2 * day, -day) to TlsProblem.CERTIFICATE_EXPIRED,
            dated(day, 2 * day) to TlsProblem.CERTIFICATE_NOT_YET_VALID,
        )) {
            val server = server(certificate, root)
            val failure = tlsFailure { client(server, "localhost", TlsConfig(customCa(root))).serverVersion() }
            assertEquals(TransportFailure.Tls(reason), failure)
        }
    }

    @Test
    fun aServingCertificateThatIsItselfTheTrustCanBePinned() = runBlocking<Unit> {
        // A kubeconfig of a small appliance carries the server's own certificate, issued by a CA nobody has.
        val serving = leaf(ca("a CA nobody has"), "localhost")
        val server = server(serving)
        server.answer()
        val pinned = TlsTrust.Pinned(setOf(pinOf(serving)), base = customCa(serving))
        assertEquals("37", client(server, "localhost", TlsConfig(pinned)).serverVersion().minor)
        val other = TlsTrust.Pinned(setOf(pinOf(root)), base = customCa(serving))
        val failure = assertIs<TransportFailure.CaChanged>(tlsFailure { client(server, "localhost", TlsConfig(other)).serverVersion() })
        assertEquals(listOf(pinOf(serving)), failure.presentedSpkiSha256, "what there is to pin")
    }

    @Test
    fun aRequiredClientCertificateIsPresentedFromTheKeyManager() = runBlocking<Unit> {
        val clientCa = ca("client-ca")
        val user = HeldCertificate.Builder().commonName("system:admin").signedBy(clientCa).ecdsa256().build()
        val server = server(leaf(root, "localhost"), root, clientCa = clientCa)
        server.answer()
        val identity = TestIdentity("admin", HandshakeCertificates.Builder().heldCertificate(user, clientCa.certificate).build().keyManager)
        val client = client(server, "localhost", TlsConfig(customCa(root), clientIdentity = identity), NoCredentialSource)
        assertEquals("37", client.serverVersion().minor)
        val request = server.takeRequest()
        assertEquals("CN=system:admin", assertNotNull(request.handshake).peerPrincipal?.name)
        assertEquals(null, request.headers["Authorization"])
    }

    @Test
    fun withoutAClientCertificateTheServerRejectsTheConnection() = runBlocking<Unit> {
        val clientCa = ca("client-ca")
        // An IP host, so OkHttp has a single route and cannot report a refused IPv6 attempt instead.
        val server = server(leaf(root, "127.0.0.1"), root, clientCa = clientCa)
        server.answer()
        val failure = tlsFailure { client(server, "127.0.0.1", TlsConfig(customCa(root)), NoCredentialSource).serverVersion() }
        assertTrue(failure == TransportFailure.Tls() || failure == TransportFailure.ConnectionLost, "was $failure")
    }

    @Test
    fun anIdentityWithoutAKeyManagerIsRejected() {
        val foreign = object : ClientIdentity {
            override val id: String = "keychain-item"
        }
        assertFailsWith<IllegalArgumentException> {
            OkHttpEngineFactory().create(EngineSpec(TlsConfig(clientIdentity = foreign), Timeouts(), TransportLimits()))
        }
    }

    @OptIn(InsecureTlsApi::class)
    @Test
    fun theAcknowledgedInsecureTrustIsTheOnlyWayToSkipVerification() = runBlocking<Unit> {
        val server = server(leaf(root, "somewhere.else"), root)
        server.answer()
        assertEquals("37", client(server, "localhost", TlsConfig(TlsTrust.InsecureAcknowledged())).serverVersion().minor)
    }

    @Test
    fun aRealRedirectIsRefusedAndNotFollowed() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://localhost:${server.port}/elsewhere").build())
        server.answer()
        val failure = tlsFailure { client(server, "localhost", TlsConfig(customCa(root))).serverVersion() }
        assertEquals(TransportFailure.RedirectRefused, failure)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun theDecompressedSizeCountsAgainstTheBodyLimit() = runBlocking<Unit> {
        val server = server(leaf(root, "localhost"), root)
        val json = """{"kind":"PodList","items":[${"{},".repeat(200_000)}{}]}"""
        val gzipped = Buffer().also { sink -> GzipSink(sink).buffer().use { it.writeUtf8(json) } }
        assertTrue(gzipped.size < 10_000)
        server.enqueue(MockResponse.Builder().addHeader("Content-Encoding", "gzip").body(gzipped).build())
        val config = KubeClientConfig(TransportConfig(limits = TransportLimits(maxBodyBytes = 100_000)))
        val client = client(server, "localhost", TlsConfig(customCa(root)), config = config)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 100_000), tlsFailure { client.list(pods.allNamespaces()) })
        assertEquals("gzip", server.takeRequest().headers["Accept-Encoding"])
    }

    @Test
    fun anOptedInHttpClusterUsesThePlainEngineWithoutCredentials() = runBlocking<Unit> {
        val server = MockWebServer().also { servers += it }
        server.start(LOOPBACK, 0)
        server.answer()
        val endpoint = ServerEndpoint.parse("http://127.0.0.1:${server.port}", allowInsecureHttp = true)
        val client = KubeClients.create(ClusterConnection(endpoint, TlsConfig(), NoCredentialSource), engines)
        assertEquals("37", client.serverVersion().minor)
        assertFailsWith<IllegalArgumentException> {
            KubeClients.create(ClusterConnection(endpoint, TlsConfig(), StaticTokenCredentialSource(Secret("t"))), engines)
        }
        assertFailsWith<IllegalArgumentException> {
            KubeClients.create(ClusterConnection(endpoint, TlsConfig(), NoCredentialSource), KubeEngines(engines.tls))
        }
    }

    @Test
    fun aClosedPortIsUnreachable() = runBlocking<Unit> {
        val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
        val connection = ClusterConnection(ServerEndpoint.parse("https://127.0.0.1:$port"), TlsConfig(), NoCredentialSource)
        val failure = tlsFailure { KubeClients.create(connection, engines).serverVersion() }
        assertEquals(TransportFailure.Unreachable, failure)
    }

    private class TestIdentity(override val id: String, private val keyManager: X509KeyManager) : JvmClientIdentity {
        override fun keyManager(): X509KeyManager = keyManager
    }
}
