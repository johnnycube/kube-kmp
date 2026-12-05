package io.github.johnnycube.kubekmp.crypto

import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertContentEquals

class JcaParityTest {
    @Test
    fun subjectPublicKeyInfoEqualsJcaEncodedPublicKey() {
        for (pem in listOf(Certificates.RSA_CA, Certificates.P256_CA, Certificates.ED25519_CA)) {
            val jca = CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate
            assertContentEquals(jca.publicKey.encoded, Spki.fromCertificate(Spki.certificatesFromPem(pem).single()))
            assertContentEquals(jca.encoded, Spki.certificatesFromPem(pem).single())
        }
    }
}
