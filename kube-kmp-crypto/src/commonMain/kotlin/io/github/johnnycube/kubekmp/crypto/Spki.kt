package io.github.johnnycube.kubekmp.crypto

import kotlin.io.encoding.Base64

/**
 * A certificate could not be read. [reason] is a fixed description of what is wrong with the structure; it never
 * contains bytes or text of the input.
 */
public class CertificateFormatException(public val reason: String) : IllegalArgumentException("Certificate rejected: $reason")

/**
 * SubjectPublicKeyInfo extraction and public key pins for X.509 certificates, in common code.
 *
 * Exists because a CA pin (SHA-256 over the DER SubjectPublicKeyInfo, as in RFC 7469 `pin-sha256` and OkHttp's
 * `CertificatePinner`) must come out identical on every platform, and iOS has no API that returns the
 * SubjectPublicKeyInfo: `SecKeyCopyExternalRepresentation` gives the bare key without its algorithm header. So the
 * pin is computed here from the certificate's DER on all platforms.
 *
 * This is only a DER walk to the SubjectPublicKeyInfo. It checks no signature, builds no chain and decides no trust;
 * that stays with the platform TLS stack.
 */
public object Spki {
    private const val SEQUENCE = 0x30
    private const val INTEGER = 0x02
    private const val BIT_STRING = 0x03
    private const val EXPLICIT_VERSION = 0xA0
    private const val MAX_CERTIFICATE_BYTES = 64 * 1024
    private const val MAX_LENGTH_OCTETS = 3
    private const val BEGIN = "-----BEGIN CERTIFICATE-----"
    private const val END = "-----END CERTIFICATE-----"

    /**
     * The DER of every `CERTIFICATE` block in a PEM bundle, in order. Text outside the blocks and blocks with other
     * labels are ignored, as OpenSSL does. A kubeconfig's `certificate-authority-data` is such a bundle after base64
     * decoding.
     *
     * Throws [CertificateFormatException] for an unterminated block or a body that is not base64. Returns an empty
     * list when there is no block; whether that is an error is the caller's decision.
     */
    public fun certificatesFromPem(pem: String): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var from = 0
        while (true) {
            val begin = pem.indexOf(BEGIN, from)
            if (begin < 0) break
            val end = pem.indexOf(END, begin + BEGIN.length)
            if (end < 0) throw CertificateFormatException("unterminated PEM block")
            val body = pem.substring(begin + BEGIN.length, end).filterNot { it.isWhitespace() }
            if (body.length > MAX_CERTIFICATE_BYTES * 2) {
                throw CertificateFormatException("certificate larger than $MAX_CERTIFICATE_BYTES bytes")
            }
            val der = try {
                Base64.Default.decode(body)
            } catch (_: IllegalArgumentException) {
                throw CertificateFormatException("PEM body is not base64")
            }
            if (der.isEmpty()) throw CertificateFormatException("empty PEM block")
            result += der
            from = end + END.length
        }
        return result
    }

    /**
     * The complete SubjectPublicKeyInfo (tag, length and content) of a DER certificate: exactly the bytes JCA returns
     * for `X509Certificate.publicKey.encoded`.
     *
     * Throws [CertificateFormatException] when [certificateDer] is not a single well-formed DER certificate:
     * truncated, indefinite or oversized lengths, trailing bytes, more than 64 KiB, or fields in the wrong place.
     */
    public fun fromCertificate(certificateDer: ByteArray): ByteArray {
        val der = certificateDer
        if (der.size > MAX_CERTIFICATE_BYTES) throw CertificateFormatException("certificate larger than $MAX_CERTIFICATE_BYTES bytes")
        val certificate = Tlv.read(der, 0, der.size)
        if (certificate.tag != SEQUENCE || certificate.end != der.size) throw CertificateFormatException("not a DER certificate")
        val tbs = Tlv.read(der, certificate.contentStart, certificate.end)
        if (tbs.tag != SEQUENCE) throw CertificateFormatException("no TBSCertificate")
        var element = Tlv.read(der, tbs.contentStart, tbs.end)
        if (element.tag == EXPLICIT_VERSION) element = Tlv.read(der, element.end, tbs.end)
        if (element.tag != INTEGER) throw CertificateFormatException("no serial number")
        // signature, issuer, validity, subject: four SEQUENCEs before the SubjectPublicKeyInfo.
        repeat(4) {
            element = Tlv.read(der, element.end, tbs.end)
            if (element.tag != SEQUENCE) throw CertificateFormatException("malformed TBSCertificate")
        }
        val spki = Tlv.read(der, element.end, tbs.end)
        if (spki.tag != SEQUENCE) throw CertificateFormatException("no SubjectPublicKeyInfo")
        val algorithm = Tlv.read(der, spki.contentStart, spki.end)
        if (algorithm.tag != SEQUENCE) throw CertificateFormatException("malformed SubjectPublicKeyInfo")
        val key = Tlv.read(der, algorithm.end, spki.end)
        if (key.tag != BIT_STRING || key.end != spki.end) throw CertificateFormatException("malformed SubjectPublicKeyInfo")
        return der.copyOfRange(spki.start, spki.end)
    }

    /**
     * The RFC 7469 pin of a certificate's public key: base64 (with padding) of SHA-256 over the DER
     * SubjectPublicKeyInfo. Equals `openssl x509 -pubkey -noout | openssl pkey -pubin -outform der |
     * openssl dgst -sha256 -binary | base64`.
     */
    public fun pinSha256(certificateDer: ByteArray, sha256: Sha256): String = Base64.Default.encode(digest(certificateDer, sha256))

    /**
     * The same pin as [pinSha256] as 64 lowercase hex digits, the form `ServerOrigin.caSpkiSha256` in kube-kmp-core
     * stores.
     */
    public fun pinSha256Hex(certificateDer: ByteArray, sha256: Sha256): String = digest(certificateDer, sha256).toHex()

    private fun digest(certificateDer: ByteArray, sha256: Sha256): ByteArray {
        val digest = sha256.digest(fromCertificate(certificateDer))
        check(digest.size == 32) { "SHA-256 returned ${digest.size} bytes" }
        return digest
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(size * 2)
        for (byte in this) {
            val value = byte.toInt() and 0xFF
            out.append(digits[value ushr 4]).append(digits[value and 0x0F])
        }
        return out.toString()
    }

    /** One DER tag-length-value: [start] is the tag, [contentStart] the first content byte, [end] exclusive. */
    private class Tlv(val tag: Int, val start: Int, val contentStart: Int, val end: Int) {
        companion object {
            fun read(bytes: ByteArray, at: Int, limit: Int): Tlv {
                if (at < 0 || limit - at < 2) throw CertificateFormatException("truncated DER")
                val tag = bytes[at].toInt() and 0xFF
                if (tag and 0x1F == 0x1F) throw CertificateFormatException("high tag numbers are not used in certificates")
                var position = at + 1
                val first = bytes[position++].toInt() and 0xFF
                val length = when {
                    first < 0x80 -> first
                    first == 0x80 -> throw CertificateFormatException("indefinite length is not DER")
                    else -> {
                        val octets = first and 0x7F
                        if (octets > MAX_LENGTH_OCTETS || limit - position < octets) throw CertificateFormatException("length out of range")
                        var value = 0
                        repeat(octets) { value = (value shl 8) or (bytes[position++].toInt() and 0xFF) }
                        value
                    }
                }
                if (length > limit - position) throw CertificateFormatException("truncated DER")
                return Tlv(tag, at, position, position + length)
            }
        }
    }
}
