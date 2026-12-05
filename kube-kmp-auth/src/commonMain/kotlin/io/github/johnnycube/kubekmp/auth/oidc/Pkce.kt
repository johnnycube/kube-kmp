package io.github.johnnycube.kubekmp.auth.oidc

import kotlin.io.encoding.Base64

/** Source of cryptographically secure random bytes. Implemented per platform. */
public fun interface SecureRandomBytes {
    public fun next(size: Int): ByteArray
}

/** SHA-256. Implemented per platform, so the library needs no crypto dependency of its own. */
public fun interface Sha256 {
    public fun digest(input: ByteArray): ByteArray
}

public data class PkceChallenge(val verifier: String, val challenge: String) {
    val method: String get() = "S256"
}

/** Proof Key for Code Exchange, RFC 7636, with the S256 method only. */
public object Pkce {
    private const val VERIFIER_BYTES = 32
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    public fun create(random: SecureRandomBytes, sha256: Sha256): PkceChallenge {
        val bytes = random.next(VERIFIER_BYTES)
        require(bytes.size == VERIFIER_BYTES) { "Random source returned ${bytes.size} bytes" }
        return fromVerifier(base64Url.encode(bytes), sha256)
    }

    public fun fromVerifier(verifier: String, sha256: Sha256): PkceChallenge =
        PkceChallenge(verifier, base64Url.encode(sha256.digest(verifier.encodeToByteArray())))

    /** A random URL-safe value for the `state` and `nonce` parameters. */
    public fun randomToken(random: SecureRandomBytes, bytes: Int = 16): String = base64Url.encode(random.next(bytes))
}

/** Builds the authorization request URL for the code flow with PKCE. */
public object AuthorizationRequest {
    public fun buildUrl(
        authorizationEndpoint: String,
        identity: OidcIdentity,
        redirectUri: String,
        state: String,
        nonce: String,
        pkce: PkceChallenge,
        extraParameters: Map<String, String> = emptyMap(),
    ): String {
        val parameters = buildList {
            add("response_type" to "code")
            add("client_id" to identity.clientId)
            add("redirect_uri" to redirectUri)
            add("scope" to identity.scopes.sorted().joinToString(" "))
            add("state" to state)
            add("nonce" to nonce)
            add("code_challenge" to pkce.challenge)
            add("code_challenge_method" to pkce.method)
            for ((key, value) in extraParameters) add(key to value)
        }
        val separator = if ('?' in authorizationEndpoint) '&' else '?'
        return parameters.joinToString(separator = "&", prefix = "$authorizationEndpoint$separator") { (key, value) ->
            "${formEncode(key)}=${formEncode(value)}"
        }
    }

    private const val HEX = "0123456789ABCDEF"

    private fun formEncode(value: String): String {
        val result = StringBuilder(value.length)
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            if (code < 0x80 && (char.isLetterOrDigit() || char in "-._~")) {
                result.append(char)
            } else {
                result.append('%').append(HEX[code shr 4]).append(HEX[code and 0x0F])
            }
        }
        return result.toString()
    }
}
