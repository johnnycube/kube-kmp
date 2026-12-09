package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.tls.HeldCertificate
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Every engine of the factories carries what it verifies servers with ([EngineTrust]); an engine built elsewhere
 * carries nothing, so a client cannot mistake a foreign engine's TLS setup for one it knows.
 */
class EngineTrustTest {
    private val old = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2025").ecdsa256().build()
    private val new = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2026").rsa2048().build()

    // Text around and between the blocks, and CRLF line ends: the anchors are what the JDK reads, not the text.
    private val bundle = "subject=CN=ca-2025\n" + old.certificatePem() + "\n" + new.certificatePem().replace("\n", "\r\n")

    private fun spec(tls: TlsConfig) = EngineSpec(tls, Timeouts(), TransportLimits())

    @Test
    fun anOkHttpEngineCarriesTheAnchorsItsTrustManagerHoldsInTheBundlesOrder() {
        val pin = Sha256Fingerprint.parse("11".repeat(32))
        val jdk = CertificateFactory.getInstance("X.509").generateCertificates(bundle.byteInputStream()).map {
            sha256((it as X509Certificate).encoded)
        }
        assertEquals(listOf(sha256(old.certificate.encoded), sha256(new.certificate.encoded)), jdk)
        for (trust in listOf(TlsTrust.CustomCa(bundle), TlsTrust.Pinned(setOf(pin), TlsTrust.CustomCa(bundle)))) {
            val tls = TlsConfig(trust, serverName = "api.cluster.internal")
            OkHttpEngineFactory().create(spec(tls)).use { engine ->
                val recorded = assertNotNull(EngineTrust.of(engine))
                assertEquals(trust, recorded.trust)
                assertEquals("api.cluster.internal", recorded.serverName)
                assertEquals(jdk, recorded.caCertificatesSha256, "$trust")
            }
        }
    }

    @Test
    fun anOkHttpEngineOfAnotherTrustCarriesNoCertificates() {
        @OptIn(InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        for (trust in listOf(TlsTrust.SystemRoots, insecure, TlsTrust.Pinned(setOf(Sha256Fingerprint.parse("22".repeat(32)))))) {
            OkHttpEngineFactory().create(spec(TlsConfig(trust))).use { engine ->
                val recorded = assertNotNull(EngineTrust.of(engine))
                assertSame(trust, recorded.trust)
                assertNull(recorded.serverName)
                assertEquals(emptyList(), recorded.caCertificatesSha256)
            }
        }
    }

    @Test
    fun thePlainHttpEngineCarriesNoTrust() {
        PlainHttpEngineFactory().create(spec(TlsConfig())).use { engine ->
            val recorded = assertNotNull(EngineTrust.of(engine))
            assertNull(recorded.trust, "it accepts no certificate")
            assertEquals(emptyList(), recorded.caCertificatesSha256)
        }
    }

    @Test
    fun anEngineTheFactoriesDidNotBuildCarriesNothing() {
        // The same engine type a consumer can build, with the same CA: still not one kube-kmp knows.
        OkHttp.create { }.use { engine -> assertNull(EngineTrust.of(engine)) }
        assertNull(EngineTrust.of(Any()))
    }

    @Test
    fun eachEngineCarriesItsOwnRecord() {
        val factory = OkHttpEngineFactory()
        factory.create(spec(TlsConfig(TlsTrust.CustomCa(old.certificatePem())))).use { first ->
            factory.create(spec(TlsConfig(TlsTrust.CustomCa(new.certificatePem())))).use { second ->
                assertEquals(listOf(sha256(old.certificate.encoded)), EngineTrust.of(first)?.caCertificatesSha256)
                assertEquals(listOf(sha256(new.certificate.encoded)), EngineTrust.of(second)?.caCertificatesSha256)
            }
        }
    }

    private fun sha256(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
}
