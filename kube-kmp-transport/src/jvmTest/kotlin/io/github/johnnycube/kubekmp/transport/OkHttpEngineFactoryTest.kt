package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.OkHttpClient
import okhttp3.tls.HeldCertificate
import java.io.IOException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What of [OkHttpEngineFactory] is seen better in its parts than through the wire. For point 11 the WebSocket client, which
 * `NoResendTest` (kube-kmp-client) cannot reach: an upgrade is only sent again over a second address of the host. The
 * requests' client is checked there, because Ktor's engine builds it from the preconfigured one.
 */
class OkHttpEngineFactoryTest {
    private fun clients(timeouts: Timeouts): List<OkHttpClient> {
        val engine = OkHttpEngineFactory().create(EngineSpec(TlsConfig(), timeouts, TransportLimits()))
        try {
            val config = engine.config as OkHttpConfig
            val webSockets = config.webSocketFactory as OkHttpWebSockets
            return listOf(config.preconfigured!!, webSockets.delegate as OkHttpClient)
        } finally {
            engine.close()
        }
    }

    @Test
    fun okHttpNeverResendsARequestOrAWebSocketUpgrade() {
        for (ping in listOf(30.seconds, Duration.ZERO)) {
            for (client in clients(Timeouts(webSocketPing = ping))) assertFalse(client.retryOnConnectionFailure, "ping $ping")
        }
    }

    @Test
    fun eachClientHasThePingOfItsOwnSetting() {
        val http2 = Timeouts(webSocketPing = Duration.ZERO, http2Ping = 7.seconds)
        val webSockets = Timeouts(webSocketPing = 9.seconds, http2Ping = Duration.ZERO)
        assertEquals(listOf(7_000, 0), clients(http2).map { it.pingIntervalMillis })
        assertEquals(listOf(0, 9_000), clients(webSockets).map { it.pingIntervalMillis })
    }

    @Test
    fun theVersionInTheUserAgentIsTheBuilds() {
        assertEquals("kube-kmp/${System.getProperty("kubekmp.version")}", TransportConfig().userAgent)
    }

    @Test
    fun aServerNameThePlatformRefusesIsAnIOException() {
        // OkHttp rethrows anything else on a thread of its own, which ends an Android app.
        val factory = ServerNameSocketFactory(SSLContext.getDefault().socketFactory, "not a name")
        assertFailsWith<IOException> { factory.createSocket() }
    }

    @Test
    fun aLeafThatIsItselfTrustedCanBePinned() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("their-ca").ecdsa256().build()
        val leaf = HeldCertificate.Builder().commonName(
            "kube",
        ).addSubjectAlternativeName("kube").signedBy(ca).ecdsa256().build().certificate
        fun anchors(vararg certificates: X509Certificate) = certificates.groupBy { it.subjectX500Principal }
        assertEquals(listOf(leaf), CaChain.verifiedCas(listOf(leaf), anchors(leaf)))
        assertEquals(listOf(leaf, ca.certificate), CaChain.verifiedCas(listOf(leaf), anchors(leaf, ca.certificate)))
        assertEquals(listOf(ca.certificate), CaChain.verifiedCas(listOf(leaf), anchors(ca.certificate)))
        assertEquals(emptyList(), CaChain.verifiedCas(listOf(leaf), emptyMap()), "a leaf nobody trusts is not its own CA")
    }
}
