package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.WebUrl
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import kotlin.io.encoding.Base64

/** A PKCE pair. The [verifier] is a [Secret]: whoever holds it can redeem an intercepted code. */
public class PkceChallenge(public val verifier: Secret, public val challenge: String) {
    /** Always `S256`. The `plain` method is not supported. */
    public val method: String get() = "S256"

    override fun equals(other: Any?): Boolean = other is PkceChallenge && other.verifier == verifier && other.challenge == challenge

    override fun hashCode(): Int {
        var result = verifier.hashCode()
        result = 31 * result + challenge.hashCode()
        return result
    }

    override fun toString(): String = "PkceChallenge(verifier=$verifier, challenge=$challenge)"
}

/** Proof Key for Code Exchange, RFC 7636, with the S256 method only. */
public object Pkce {
    private const val VERIFIER_BYTES = 32
    private const val MIN_RANDOM_TOKEN_BYTES = 16
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    private val verifierSyntax = Regex("[A-Za-z0-9._~-]{43,128}")

    /** A fresh pair from 32 random bytes. */
    public fun create(random: SecureRandomBytes, sha256: Sha256): PkceChallenge {
        val bytes = random.next(VERIFIER_BYTES)
        require(bytes.size == VERIFIER_BYTES) { "Random source returned ${bytes.size} bytes" }
        return fromVerifier(Secret(base64Url.encode(bytes)), sha256)
    }

    /** The pair for a given verifier, which must be 43 to 128 unreserved characters (RFC 7636 section 4.1). */
    public fun fromVerifier(verifier: Secret, sha256: Sha256): PkceChallenge {
        require(verifierSyntax.matches(verifier.reveal())) { "A PKCE verifier has 43 to 128 unreserved characters" }
        return PkceChallenge(verifier, base64Url.encode(sha256.digest(verifier.reveal().encodeToByteArray())))
    }

    /**
     * A random URL-safe value for the `state` and `nonce` parameters. At least 16 bytes (128 bits), so neither
     * can be guessed; the size the random source returned is checked, not trusted.
     */
    public fun randomToken(random: SecureRandomBytes, bytes: Int = MIN_RANDOM_TOKEN_BYTES): Secret {
        require(bytes >= MIN_RANDOM_TOKEN_BYTES) { "state and nonce need at least $MIN_RANDOM_TOKEN_BYTES random bytes" }
        val value = random.next(bytes)
        require(value.size == bytes) { "Random source returned ${value.size} bytes" }
        return Secret(base64Url.encode(value))
    }
}

/**
 * Builds the authorization request URL for the code flow with PKCE.
 *
 * Exists so the security-relevant parameters cannot be overridden: the endpoint must be https without a fragment,
 * extra parameters may not replace or duplicate a parameter this builder sets, and `openid` is always requested.
 * Prefer [PendingAuthorization.authorizationUrl], which also remembers state, nonce and verifier.
 */
public object AuthorizationRequest {
    private val reserved = setOf(
        "response_type",
        "client_id",
        "redirect_uri",
        "scope",
        "state",
        "nonce",
        "code_challenge",
        "code_challenge_method",
        "request",
        "request_uri",
        "response_mode",
    )

    /** Parameters an extra parameter or the endpoint's own query may never set. Read-only, also through a cast. */
    public val RESERVED_PARAMETERS: Set<String> = object : AbstractSet<String>() {
        override val size: Int get() = reserved.size

        override fun iterator(): Iterator<String> = iterator { yieldAll(reserved) }
    }

    /**
     * Throws [IllegalArgumentException] when [authorizationEndpoint] is not https, carries user info or a fragment,
     * or when its query or [extraParameters] contain a reserved parameter. Messages name the parameter, never a
     * value.
     */
    public fun buildUrl(
        authorizationEndpoint: String,
        identity: OidcIdentity,
        redirectUri: String,
        state: Secret,
        nonce: Secret,
        pkce: PkceChallenge,
        extraParameters: Map<String, String> = emptyMap(),
    ): String {
        val endpoint = WebUrl.parse(authorizationEndpoint)
        require(endpoint.isHttps) { "The authorization endpoint must use https" }
        require(!endpoint.hasUserInfo) { "The authorization endpoint must not carry user info" }
        require(endpoint.fragment == null) { "The authorization endpoint must not have a fragment" }
        val existingKeys = endpoint.query?.split('&')?.filter { it.isNotEmpty() }?.map { OidcText.formDecode(it.substringBefore('=')) }
            .orEmpty()
        for (key in existingKeys + extraParameters.keys) {
            require(key != null && key.isNotEmpty()) { "Malformed parameter name" }
            require(key.lowercase() !in reserved) { "Reserved parameter: ${OidcText.display(key, 40)}" }
        }
        val parameters = buildList {
            add("response_type" to "code")
            add("client_id" to identity.clientId)
            add("redirect_uri" to redirectUri)
            add("scope" to (identity.scopes + "openid").sorted().joinToString(" "))
            add("state" to state.reveal())
            add("nonce" to nonce.reveal())
            add("code_challenge" to pkce.challenge)
            add("code_challenge_method" to pkce.method)
            for ((key, value) in extraParameters) add(key to value)
        }
        val base = endpoint.toString()
        val separator = if (endpoint.query.isNullOrEmpty()) (if (endpoint.query == null) "?" else "") else "&"
        return parameters.joinToString(separator = "&", prefix = "$base$separator") { (key, value) ->
            "${OidcText.formEncode(key)}=${OidcText.formEncode(value)}"
        }
    }
}
