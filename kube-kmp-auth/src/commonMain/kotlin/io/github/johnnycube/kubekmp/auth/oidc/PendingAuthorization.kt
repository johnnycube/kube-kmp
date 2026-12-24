package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.WebUrl
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One authorization request in flight: everything needed to check the redirect that answers it.
 *
 * Exists because the checks that make the code flow safe are easy to get subtly wrong when every consumer writes
 * them: `state` compared in constant time, the RFC 9207 `iss` parameter, an `error` response, a missing code,
 * replay of the same callback, and a callback arriving long after the request. Keep the instance in
 * memory only, never in a saved-state bundle: it holds the PKCE verifier and the nonce, and there is no way to store and
 * restore one. A login does not survive the end of the process: start it again.
 */
@OptIn(ExperimentalAtomicApi::class)
public class PendingAuthorization private constructor(
    /** The identity the login is for. */
    public val identity: OidcIdentity,
    /** The redirect URI sent in the request. The callback must arrive at exactly this URI. */
    public val redirectUri: String,
    /** The `state` parameter. */
    public val state: Secret,
    /** The `nonce` parameter. The ID token must carry it back. */
    public val nonce: Secret,
    /** The PKCE pair. The verifier goes to the token endpoint with the code. */
    public val pkce: PkceChallenge,
    /** When the request was created. */
    public val createdAtEpochSeconds: Long,
    /** How long the callback is accepted, at most [MAX_TTL_SECONDS]. */
    public val ttlSeconds: Long,
) {
    private val consumed = AtomicBoolean(false)

    /** The authorization URL for this request. See [AuthorizationRequest.buildUrl] for what is rejected. */
    public fun authorizationUrl(authorizationEndpoint: String, extraParameters: Map<String, String> = emptyMap()): String =
        AuthorizationRequest.buildUrl(authorizationEndpoint, identity, redirectUri, state, nonce, pkce, extraParameters)

    /**
     * Checks the redirect that answers this request. Single use: once a callback with the right state was
     * accepted or rejected for a later reason, every further call answers [CallbackProblem.ALREADY_USED].
     *
     * The state comes first. Anyone who can reach the redirect can send a callback (another app on the device, a
     * page that opens the app link), and a receiver ends the login on any answer but [CallbackProblem.STATE_MISMATCH].
     * So nothing else is looked at, and nothing is refused for another reason, before the query holds exactly one
     * `state` that matches; a query with no, two or an undecodable `state` is a mismatch, whatever else is wrong with it.
     *
     * Set [issuerParameterRequired] when the provider's metadata advertises
     * `authorization_response_iss_parameter_supported`; the `iss` parameter is then mandatory. When present it is
     * always checked against [OidcIdentity.issuer], RFC 9207.
     */
    public fun validateCallback(callbackUri: String, nowEpochSeconds: Long, issuerParameterRequired: Boolean = false): CallbackResult {
        val withoutFragment = callbackUri.substringBefore('#')
        if (withoutFragment.substringBefore('?') != redirectUri) return CallbackResult.Rejected(CallbackProblem.REDIRECT_MISMATCH)
        val query = withoutFragment.substringAfter('?', missingDelimiterValue = "")
        val pairs = query.split('&').filter { it.isNotEmpty() }.map { pair ->
            pair.substringBefore('=') to pair.substringAfter('=', missingDelimiterValue = "")
        }

        val receivedState = pairs.filter { (key, _) -> OidcText.formDecode(key) == "state" }
            .singleOrNull()
            ?.let { (_, value) -> OidcText.formDecode(value) }
        if (receivedState == null || Secret(receivedState) != state) return CallbackResult.Rejected(CallbackProblem.STATE_MISMATCH)
        if (!consumed.compareAndSet(expectedValue = false, newValue = true)) return CallbackResult.Rejected(CallbackProblem.ALREADY_USED)

        val parameters = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in pairs) {
            val key = OidcText.formDecode(rawKey) ?: return CallbackResult.Rejected(CallbackProblem.MALFORMED)
            val value = OidcText.formDecode(rawValue) ?: return CallbackResult.Rejected(CallbackProblem.MALFORMED)
            // RFC 6749 section 3.1: parameters must not be included more than once.
            if (parameters.put(key, value) != null) return CallbackResult.Rejected(CallbackProblem.MALFORMED)
        }
        if (nowEpochSeconds - createdAtEpochSeconds > ttlSeconds || nowEpochSeconds < createdAtEpochSeconds - CLOCK_SLACK_SECONDS) {
            return CallbackResult.Rejected(CallbackProblem.EXPIRED)
        }
        val issuer = parameters["iss"]
        if (issuer == null && issuerParameterRequired) return CallbackResult.Rejected(CallbackProblem.ISSUER_MISSING)
        if (issuer != null && issuer != identity.issuer) return CallbackResult.Rejected(CallbackProblem.ISSUER_MISMATCH)
        val error = parameters["error"]
        if (error != null) {
            return CallbackResult.ProviderError(OidcText.display(error, 64), parameters["error_description"]?.let { OidcText.display(it) })
        }
        val code = parameters["code"]
        if (code.isNullOrEmpty()) return CallbackResult.Rejected(CallbackProblem.MISSING_CODE)
        return CallbackResult.Success(Secret(code), pkce.verifier, redirectUri)
    }

    /**
     * Checks the ID token of the code exchange against this request: issuer, audience, authorized party, subject,
     * expiry and nonce. Returns null when the token is acceptable.
     */
    public fun validateIdToken(idToken: Secret, nowEpochSeconds: Long): IdTokenProblem? {
        val claims = IdTokenClaims.decode(idToken) ?: return IdTokenProblem.MALFORMED
        return claims.validate(identity.issuer, identity.clientId, nonce, nowEpochSeconds)
    }

    override fun toString(): String = "PendingAuthorization(identity=$identity, createdAt=$createdAtEpochSeconds)"

    public companion object {
        /** Ten minutes, the longest a login may take. */
        public const val MAX_TTL_SECONDS: Long = 600
        private const val CLOCK_SLACK_SECONDS: Long = 5

        /**
         * Creates a request with fresh state, nonce and PKCE verifier.
         *
         * [redirectUri] must be an https URL, a loopback `http` URL (`localhost`, `127.0.0.1`, `[::1]`) or a
         * private-use scheme URI such as `com.example.app:/callback`, without query or fragment.
         */
        public fun create(
            identity: OidcIdentity,
            redirectUri: String,
            random: SecureRandomBytes,
            sha256: Sha256,
            nowEpochSeconds: Long,
            ttlSeconds: Long = MAX_TTL_SECONDS,
        ): PendingAuthorization {
            require(ttlSeconds in 1..MAX_TTL_SECONDS) { "The TTL must be between 1 and $MAX_TTL_SECONDS seconds" }
            requireValidRedirectUri(redirectUri)
            return PendingAuthorization(
                identity = identity,
                redirectUri = redirectUri,
                state = Pkce.randomToken(random),
                nonce = Pkce.randomToken(random),
                pkce = Pkce.create(random, sha256),
                createdAtEpochSeconds = nowEpochSeconds,
                ttlSeconds = ttlSeconds,
            )
        }

        private val privateScheme = Regex("[a-z][a-z0-9+.-]*")
        private val loopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")

        private fun requireValidRedirectUri(uri: String) {
            require(uri.none { it.code < 0x21 || it.code > 0x7E || it == '\\' }) { "Illegal character in the redirect URI" }
            require('?' !in uri && '#' !in uri) { "The redirect URI must not have a query or fragment" }
            val scheme = uri.substringBefore(':', missingDelimiterValue = "").lowercase()
            when (scheme) {
                "https" -> require(!WebUrl.parse(uri).hasUserInfo) { "The redirect URI must not carry user info" }
                "http" -> {
                    val url = WebUrl.parse(uri)
                    require(!url.hasUserInfo && url.host in loopbackHosts) { "An http redirect URI must be a loopback address" }
                }
                else -> require(privateScheme.matches(scheme) && scheme !in setOf("javascript", "data", "file")) {
                    "Unsupported redirect URI scheme"
                }
            }
        }
    }
}

/** Outcome of [PendingAuthorization.validateCallback]. */
public sealed interface CallbackResult {
    /** Exchange [code] at the token endpoint with [codeVerifier] and [redirectUri]. */
    public class Success(public val code: Secret, public val codeVerifier: Secret, public val redirectUri: String) : CallbackResult {
        override fun equals(other: Any?): Boolean = other is Success &&
            other.code == code &&
            other.codeVerifier == codeVerifier &&
            other.redirectUri == redirectUri

        override fun hashCode(): Int {
            var result = code.hashCode()
            result = 31 * result + codeVerifier.hashCode()
            result = 31 * result + redirectUri.hashCode()
            return result
        }

        override fun toString(): String = "Success(code=$code, codeVerifier=$codeVerifier, redirectUri=$redirectUri)"
    }

    /**
     * The provider answered with an OAuth error, for example `access_denied` or `login_required` after a silent
     * re-authorization. Both values are provider text with control and bidi characters replaced.
     */
    public class ProviderError(public val error: String, public val description: String?) : CallbackResult {
        override fun equals(other: Any?): Boolean = other is ProviderError && other.error == error && other.description == description

        override fun hashCode(): Int {
            var result = error.hashCode()
            result = 31 * result + description.hashCode()
            return result
        }

        override fun toString(): String = "ProviderError(error=$error, description=$description)"
    }

    /** The callback is not a valid answer to this request. Do not exchange anything. */
    public class Rejected(public val problem: CallbackProblem) : CallbackResult {
        override fun equals(other: Any?): Boolean = other is Rejected && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "Rejected(problem=$problem)"
    }
}

/** Why a callback was rejected. */
public enum class CallbackProblem {
    /** It arrived at another URI than the redirect URI of the request. */
    REDIRECT_MISMATCH,

    /** Bad escapes, invalid UTF-8 or a repeated parameter, in a callback whose one `state` matched. */
    MALFORMED,

    /**
     * `state` missing, repeated, undecodable or different, whatever else the callback holds. Possibly a cross-site
     * request forgery. The only problem that leaves the request open.
     */
    STATE_MISMATCH,

    /** This request was already answered. */
    ALREADY_USED,

    /** The callback came after the request's TTL. */
    EXPIRED,

    /** RFC 9207: the `iss` parameter names another issuer. Possibly a mix-up attack. */
    ISSUER_MISMATCH,

    /** RFC 9207: the provider promises an `iss` parameter, but it is missing. */
    ISSUER_MISSING,

    /** Neither `code` nor `error`. */
    MISSING_CODE,
}
