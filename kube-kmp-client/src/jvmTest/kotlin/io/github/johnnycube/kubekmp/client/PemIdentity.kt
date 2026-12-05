package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.JvmClientIdentity
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.X509KeyManager

/**
 * Test-only [JvmClientIdentity] from the PEM certificate and key of a kubeconfig. An app keeps keys in the
 * Android Keystore instead; this exists so the live test can authenticate with the cluster's admin certificate.
 * Reads PKCS#8, SEC1 (`EC PRIVATE KEY`, what k3s writes) and PKCS#1 (`RSA PRIVATE KEY`) keys.
 */
internal class PemIdentity(override val id: String, certificatePem: String, keyPem: String) : JvmClientIdentity {
    private val keyManager: X509KeyManager

    init {
        val chain = CertificateFactory.getInstance("X.509").generateCertificates(certificatePem.byteInputStream()).toTypedArray()
        val (type, der) = pemBlock(keyPem)
        val key = when (type) {
            "PRIVATE KEY" -> {
                val algorithm = if (der.containsSequence(EC_PUBLIC_KEY_OID)) "EC" else "RSA"
                KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
            }
            "EC PRIVATE KEY" -> KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(ecToPkcs8(der)))
            "RSA PRIVATE KEY" -> KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8(RSA_ALGORITHM, der)))
            else -> error("unsupported key type $type")
        }
        val password = CharArray(0)
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("client", key, password, chain)
        }
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        keyManager = factory.keyManagers.filterIsInstance<X509KeyManager>().single()
    }

    override fun keyManager(): X509KeyManager = keyManager

    private companion object {
        val EC_PUBLIC_KEY_OID = byteArrayOf(0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01)
        val RSA_ALGORITHM = byteArrayOf(
            0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00,
        )

        fun pemBlock(pem: String): Pair<String, ByteArray> {
            val type = Regex("-----BEGIN ([A-Z ]+)-----").find(pem)?.groupValues?.get(1) ?: error("no PEM block")
            val body = pem.substringAfter("-----BEGIN $type-----").substringBefore("-----END $type-----")
            return type to Base64.getMimeDecoder().decode(body)
        }

        /** SEC1 `ECPrivateKey` to PKCS#8, taking the curve from its `[0] parameters`. */
        fun ecToPkcs8(sec1: ByteArray): ByteArray {
            val (_, contentStart, _) = header(sec1, 0)
            var position = contentStart
            var curve: ByteArray? = null
            while (position < sec1.size) {
                val (tag, start, length) = header(sec1, position)
                if (tag == 0xA0) curve = sec1.copyOfRange(start, start + length)
                position = start + length
            }
            return pkcs8(der(0x30, EC_PUBLIC_KEY_OID + requireNotNull(curve) { "SEC1 key without curve" }), sec1)
        }

        fun pkcs8(algorithm: ByteArray, key: ByteArray): ByteArray =
            der(0x30, byteArrayOf(0x02, 0x01, 0x00) + algorithm + der(0x04, key))

        fun der(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            when {
                content.size < 0x80 -> out.write(content.size)
                content.size < 0x100 -> out.write(byteArrayOf(0x81.toByte(), content.size.toByte()))
                else -> out.write(byteArrayOf(0x82.toByte(), (content.size shr 8).toByte(), content.size.toByte()))
            }
            out.write(content)
            return out.toByteArray()
        }

        /** Tag, content start and content length of the element at [offset]. */
        fun header(der: ByteArray, offset: Int): Triple<Int, Int, Int> {
            val tag = der[offset].toInt() and 0xFF
            val first = der[offset + 1].toInt() and 0xFF
            if (first < 0x80) return Triple(tag, offset + 2, first)
            val count = first and 0x7F
            var length = 0
            for (i in 0 until count) length = (length shl 8) or (der[offset + 2 + i].toInt() and 0xFF)
            return Triple(tag, offset + 2 + count, length)
        }

        fun ByteArray.containsSequence(needle: ByteArray): Boolean =
            (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
    }
}
