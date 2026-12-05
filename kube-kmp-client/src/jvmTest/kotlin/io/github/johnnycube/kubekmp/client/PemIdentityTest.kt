package io.github.johnnycube.kubekmp.client

import okhttp3.tls.HeldCertificate
import java.math.BigInteger
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The live test's PEM reader, checked before it meets a real kubeconfig. */
class PemIdentityTest {
    @Test
    fun readsASec1EcKey() {
        val held = HeldCertificate.Builder().commonName("pem-identity-test").ecdsa256().build()
        val keyManager = PemIdentity("k3s", held.certificatePem(), sec1Pem(held)).keyManager()
        assertEquals("CN=pem-identity-test", keyManager.getCertificateChain("client").single().subjectX500Principal.name)
        val key = assertNotNull(keyManager.getPrivateKey("client")) as ECPrivateKey
        assertEquals((held.keyPair.private as ECPrivateKey).s, key.s)
    }

    @Test
    fun readsPkcs8AndPkcs1Keys() {
        val ec = HeldCertificate.Builder().commonName("ec").ecdsa256().build()
        assertEquals("EC", PemIdentity("ec", ec.certificatePem(), ec.privateKeyPkcs8Pem()).keyManager().getPrivateKey("client").algorithm)
        val rsa = HeldCertificate.Builder().commonName("rsa").rsa2048().build()
        val rsaKeyManager = PemIdentity("rsa", rsa.certificatePem(), rsa.privateKeyPkcs1Pem()).keyManager()
        assertEquals("RSA", rsaKeyManager.getPrivateKey("client").algorithm)
    }

    /**
     * The P-256 key of [held] as SEC1, as `openssl ecparam -genkey` and k3s write them: the version, the private value, the
     * curve in `[0]` and the public point in `[1]`. Every length is fixed for this curve. Neither the JDK nor OkHttp writes
     * the form, and a key kept in the repository would look like a leaked one.
     */
    private fun sec1Pem(held: HeldCertificate): String {
        val point = (held.keyPair.public as ECPublicKey).w
        val der = byteArrayOf(0x30, 0x77, 0x02, 0x01, 0x01, 0x04, 0x20) + fixed((held.keyPair.private as ECPrivateKey).s) +
            byteArrayOf(0xA0.toByte(), 0x0A, 0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07) +
            byteArrayOf(0xA1.toByte(), 0x44, 0x03, 0x42, 0x00, 0x04) + fixed(point.affineX) + fixed(point.affineY)
        val label = "EC PRIVATE KEY"
        return "-----BEGIN $label-----\n${Base64.getMimeEncoder(64, byteArrayOf(0x0A)).encodeToString(der)}\n-----END $label-----\n"
    }

    /** [value] as 32 bytes, big endian. */
    private fun fixed(value: BigInteger): ByteArray {
        val bytes = value.toByteArray().dropWhile { it == 0.toByte() }
        return ByteArray(32 - bytes.size) + bytes
    }
}
