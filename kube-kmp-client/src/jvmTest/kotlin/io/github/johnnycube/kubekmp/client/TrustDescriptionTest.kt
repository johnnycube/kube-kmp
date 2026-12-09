package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.TrustKind
import okhttp3.tls.HeldCertificate
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `OutgoingWrite.trust` names the certificates the JVM engine trusts: the CA bundle's blocks as the JDK reads them
 * (OkHttpEngineFactory), in order, each by the SHA-256 of its DER, the fingerprint openssl prints.
 */
class TrustDescriptionTest {
    @Test
    fun aBundleOfSeveralCasIsDescribedCertificateByCertificateAsTheJdkReadsIt() {
        val old = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2025").ecdsa256().build()
        val new = HeldCertificate.Builder().certificateAuthority(0).commonName("ca-2026").rsa2048().build()
        val bundle = "subject=CN=ca-2025\n" + old.certificatePem() + "\n" + new.certificatePem().replace("\n", "\r\n")
        val endpoint = ServerEndpoint.parse("https://api.example:6443")
        val connection = ClusterConnection(endpoint, TlsConfig(TlsTrust.CustomCa(bundle)), NoCredentialSource)

        val trust = describeTrust(connection)

        val jdk = CertificateFactory.getInstance("X.509").generateCertificates(bundle.byteInputStream()).map { it as X509Certificate }
        assertEquals(TrustKind.CUSTOM_CA, trust.kind)
        assertEquals(jdk.map { sha256(it.encoded) }, trust.caCertificatesSha256)
        assertEquals(listOf(sha256(old.certificate.encoded), sha256(new.certificate.encoded)), trust.caCertificatesSha256)
    }

    private fun sha256(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
}
