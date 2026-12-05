package io.github.johnnycube.kubekmp.crypto

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpkiTest {
    private val sha256 = PlatformCrypto.sha256

    private fun der(pem: String): ByteArray = Spki.certificatesFromPem(pem).single()

    @Test
    fun pinsMatchOpensslForRsaP256AndEd25519() {
        val cases = listOf(
            Triple(Certificates.RSA_CA, Certificates.RSA_PIN, Certificates.RSA_PIN_HEX),
            Triple(Certificates.P256_CA, Certificates.P256_PIN, Certificates.P256_PIN_HEX),
            Triple(Certificates.ED25519_CA, Certificates.ED25519_PIN, Certificates.ED25519_PIN_HEX),
        )
        for ((pem, pin, hex) in cases) {
            assertEquals(pin, Spki.pinSha256(der(pem), sha256))
            assertEquals(hex, Spki.pinSha256Hex(der(pem), sha256))
        }
    }

    @Test
    fun extractsTheWholeSubjectPublicKeyInfo() {
        // Ed25519: SEQUENCE { SEQUENCE { OID 1.3.101.112 }, BIT STRING (33 bytes) }, 44 bytes in total.
        val spki = Spki.fromCertificate(der(Certificates.ED25519_CA))
        assertEquals(44, spki.size)
        assertContentEquals(byteArrayOf(0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00), spki.copyOf(12))
        // RSA-2048: 294 bytes, P-256: 91 bytes, as every TLS library encodes them.
        assertEquals(294, Spki.fromCertificate(der(Certificates.RSA_CA)).size)
        assertEquals(91, Spki.fromCertificate(der(Certificates.P256_CA)).size)
    }

    @Test
    fun readsBundlesAsFoundInCertificateAuthorityData() {
        val bundle = "Subject: k3s\r\n" + Certificates.P256_CA.replace("\n", "\r\n") + "\r\n" + Certificates.RSA_CA + "\n" +
            "-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIEIA==\n-----END PRIVATE KEY-----\n" + Certificates.ED25519_CA
        val certificateAuthorityData = Base64.encode(bundle.encodeToByteArray())

        val certificates = Spki.certificatesFromPem(Base64.decode(certificateAuthorityData).decodeToString())

        assertEquals(
            listOf(Certificates.P256_PIN, Certificates.RSA_PIN, Certificates.ED25519_PIN),
            certificates.map { Spki.pinSha256(it, sha256) },
        )
        assertEquals(emptyList(), Spki.certificatesFromPem("no certificate here"))
    }

    @Test
    fun rejectsMalformedPem() {
        assertFailsWith<CertificateFormatException> { Spki.certificatesFromPem("-----BEGIN CERTIFICATE-----\nMIIB\n") }
        assertFailsWith<CertificateFormatException> {
            Spki.certificatesFromPem("-----BEGIN CERTIFICATE-----\n!!not base64!!\n-----END CERTIFICATE-----")
        }
        assertFailsWith<CertificateFormatException> { Spki.certificatesFromPem("-----BEGIN CERTIFICATE-----\n-----END CERTIFICATE-----") }
    }

    @Test
    fun rejectsMalformedDer() {
        val good = der(Certificates.P256_CA)
        val cases = listOf(
            ByteArray(0),
            good.copyOf(good.size - 1),
            good + byteArrayOf(0),
            byteArrayOf(0x30, 0x80.toByte(), 0, 0),
            byteArrayOf(0x30, 0x84.toByte(), 0x7F, 0, 0, 0),
            byteArrayOf(0x31, 0x00),
            byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01),
            ByteArray(70 * 1024) { 0x30 },
        )
        for (bytes in cases) {
            assertFailsWith<CertificateFormatException>(bytes.size.toString()) { Spki.fromCertificate(bytes) }
        }
    }

    @Test
    fun errorsNeverCarryInput() {
        val secret = "SECRETMARKER"
        val error = assertFailsWith<CertificateFormatException> {
            Spki.certificatesFromPem("-----BEGIN CERTIFICATE-----\n$secret!\n-----END CERTIFICATE-----")
        }
        assertFalse(secret in error.toString())
        assertTrue(error.reason.isNotBlank())
    }
}
