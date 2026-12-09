package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.InsecureTlsApi
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.test.runTest
import okhttp3.tls.HeldCertificate
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * `OutgoingWrite.trust` (and `tlsServerName`) name what the client's engine verifies, as the engine factory recorded
 * it: for a custom CA, the anchors as the JDK read them from the bundle (OkHttpEngineFactory), in order, each by the
 * SHA-256 of its DER, the fingerprint openssl prints. The connection the client was given with the engine does not
 * change it. Every check here refuses, so nothing is sent.
 */
class TrustDescriptionTest {
    private val old = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2025").ecdsa256().build()
    private val new = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2026").rsa2048().build()
    private val bundle = "subject=CN=ca-2025\n" + old.certificatePem() + "\n" + new.certificatePem().replace("\n", "\r\n")
    private val https = ServerEndpoint.parse("https://api.example:6443")
    private val http = ServerEndpoint.parse("http://10.0.0.1:8080", allowInsecureHttp = true)
    private val web = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true).obj("web", "shop")

    @Test
    fun aBundleOfSeveralCasIsDescribedCertificateByCertificateAsTheJdkReadsIt() = runTest {
        val jdk = CertificateFactory.getInstance("X.509").generateCertificates(bundle.byteInputStream()).map { it as X509Certificate }
        assertEquals(listOf(sha256(old.certificate.encoded), sha256(new.certificate.encoded)), jdk.map { sha256(it.encoded) })

        val seen = seenThrough(https, TlsConfig(TlsTrust.CustomCa(bundle)), okHttp(TlsConfig(TlsTrust.CustomCa(bundle))))

        assertEquals(ConnectionTrust(TrustKind.CUSTOM_CA, jdk.map { sha256(it.encoded) }), seen.trust)
    }

    @Test
    fun eachTrustOfTheFactoriesEnginesIsReportedAsItsKind() = runTest {
        val pin = Sha256Fingerprint.parse("11".repeat(32))

        @OptIn(InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        val anchors = listOf(sha256(old.certificate.encoded), sha256(new.certificate.encoded))
        val cases = listOf(
            TlsTrust.SystemRoots to ConnectionTrust(TrustKind.SYSTEM_ROOTS),
            TlsTrust.Pinned(setOf(pin)) to ConnectionTrust(TrustKind.SYSTEM_ROOTS, pinnedCaSpkiSha256 = setOf(pin.hex)),
            TlsTrust.Pinned(setOf(pin), TlsTrust.CustomCa(bundle)) to ConnectionTrust(TrustKind.CUSTOM_CA, anchors, setOf(pin.hex)),
            insecure to ConnectionTrust(TrustKind.INSECURE_SKIP_VERIFY),
        )
        for ((trust, expected) in cases) {
            val tls = TlsConfig(trust)
            assertEquals(expected, seenThrough(https, tls, okHttp(tls)).trust, "$trust")
        }
        val plain = PlainHttpEngineFactory().create(spec(TlsConfig()))
        assertEquals(ConnectionTrust(TrustKind.PLAIN_HTTP), seenThrough(http, TlsConfig(), plain).trust, "the plain http engine")
        assertEquals(
            ConnectionTrust(TrustKind.PLAIN_HTTP),
            seenThrough(http, TlsConfig(), okHttp(TlsConfig())).trust,
            "http on a TLS engine",
        )
    }

    @Test
    fun aConnectionPairedWithAnEngineOfAnotherTlsSetupReportsTheEngines() = runTest {
        val engineCa = TlsConfig(TlsTrust.CustomCa(new.certificatePem()), serverName = "Engine.Internal")
        val claimed = TlsConfig(TlsTrust.CustomCa(old.certificatePem()), serverName = "claimed.internal")

        val seen = seenThrough(https, claimed, okHttp(engineCa))

        assertEquals(ConnectionTrust(TrustKind.CUSTOM_CA, listOf(sha256(new.certificate.encoded))), seen.trust)
        assertEquals("engine.internal", seen.tlsServerName)
        assertEquals(ConnectionTrust(TrustKind.SYSTEM_ROOTS), seenThrough(https, claimed, okHttp(TlsConfig())).trust)
        assertEquals(null, seenThrough(https, claimed, okHttp(TlsConfig())).tlsServerName)
    }

    @Test
    fun anHttpsServerThroughThePlainHttpEngineHasAnUnknownTrust() = runTest {
        // That engine refuses every certificate, so nothing could leave anyway; a check sees no trust it could match.
        val seen = seenThrough(https, TlsConfig(), PlainHttpEngineFactory().create(spec(TlsConfig())))

        assertEquals(ConnectionTrust(TrustKind.UNKNOWN), seen.trust)
        assertEquals(null, seen.tlsServerName)
    }

    /** What a check sees of a delete through a client of [endpoint] and [tls] on [engine]; the check refuses it. */
    private suspend fun seenThrough(endpoint: ServerEndpoint, tls: TlsConfig, engine: HttpClientEngine): OutgoingWrite {
        val seen = ArrayList<OutgoingWrite>()
        val check = SendCheck { write -> false.also { seen += write } }
        val client = KtorKubeClient(ClusterConnection(endpoint, tls, NoCredentialSource), engine)
        try {
            val failure = runCatching { client.writer(check).delete(web) }.exceptionOrNull()
            assertIs<KubeException.NotSent>(failure)
        } finally {
            client.close()
            engine.close()
        }
        return seen.single()
    }

    private fun okHttp(tls: TlsConfig): HttpClientEngine = OkHttpEngineFactory().create(spec(tls))

    private fun spec(tls: TlsConfig) = EngineSpec(tls, Timeouts(), TransportLimits())

    private fun sha256(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
}
