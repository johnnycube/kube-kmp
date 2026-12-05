package io.github.johnnycube.kubekmp.config.golden

import kotlin.io.encoding.Base64

/**
 * Fake PEM material for the golden kubeconfigs, base64-encoded as kubeconfigs store it. The blocks only look like
 * certificates and keys: the import reads labels, never keys, so nothing real is needed (or allowed) in tests.
 */
internal object Pem {
    fun data(label: String, name: String): String {
        val body = Base64.encode("fake $label for $name, not key material".encodeToByteArray())
        return Base64.encode("-----BEGIN $label-----\n$body\n-----END $label-----\n".encodeToByteArray())
    }

    fun certificate(name: String): String = data("CERTIFICATE", name)

    fun ecKey(name: String): String = data("EC PRIVATE KEY", name)

    fun rsaKey(name: String): String = data("RSA PRIVATE KEY", name)

    fun pkcs8Key(name: String): String = data("PRIVATE KEY", name)

    /** Shaped like a JWT so redaction is exercised; the signature is not one. */
    fun jwt(subject: String): String =
        "eyJhbGciOiJSUzI1NiIsImtpZCI6ImZha2UifQ." + Base64.UrlSafe.encode("""{"sub":"$subject"}""".encodeToByteArray()).trimEnd('=') +
            ".ZmFrZS1zaWduYXR1cmU"
}
