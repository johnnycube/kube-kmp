package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.io.encoding.Base64

/**
 * The claims of an ID token that this library checks, decoded from the JWT payload.
 *
 * The signature is not verified here. The API server verifies it before it trusts the token; the client only uses
 * the claims to schedule refreshes and to catch a provider or an attacker handing back a token for another issuer,
 * client, user or login request. The token arrived over TLS from the configured token endpoint, so the checks
 * guard against mix-ups, not against a forged token.
 */
public class IdTokenClaims private constructor(
    /** `iss`. */
    public val issuer: String?,
    /** `sub`. */
    public val subject: String?,
    /** `aud`, a single string or an array in the token. */
    public val audience: List<String>,
    /** `azp`. */
    public val authorizedParty: String?,
    /** `exp`, seconds since the epoch. */
    public val expiresAt: Long?,
    /** `iat`, seconds since the epoch. */
    public val issuedAt: Long?,
    /** `nonce`. */
    public val nonce: String?,
    /**
     * `email`, for display only (for example on the consent screen after a login). Provider text: control, bidi
     * and zero-width characters are replaced and the length is capped. Never use it to decide anything.
     */
    public val email: String?,
    /** `preferred_username`, for display only, sanitized like [email]. */
    public val preferredUsername: String?,
) {
    /**
     * Checks the claims after a login, OpenID Connect Core 3.1.3.7. Returns null when the token is acceptable.
     *
     * [expectedIssuer] is compared byte for byte, so pass [OidcIdentity.issuer]. [nonce] is the value sent in the
     * authorization request; pass null only for refreshed tokens. [allowedSkewSeconds] absorbs clock drift.
     */
    public fun validate(
        expectedIssuer: String,
        clientId: String,
        nonce: Secret?,
        nowEpochSeconds: Long,
        allowedSkewSeconds: Long = DEFAULT_SKEW_SECONDS,
    ): IdTokenProblem? {
        checkBinding(expectedIssuer, clientId)?.let { return it }
        val expires = expiresAt ?: return IdTokenProblem.MISSING_EXPIRY
        if (expires + allowedSkewSeconds <= nowEpochSeconds) return IdTokenProblem.EXPIRED
        val issued = issuedAt
        if (issued != null && issued - allowedSkewSeconds > nowEpochSeconds) return IdTokenProblem.ISSUED_IN_FUTURE
        if (nonce != null && (this.nonce == null || Secret(this.nonce) != nonce)) return IdTokenProblem.NONCE_MISMATCH
        return null
    }

    /**
     * True when [other] names the same issuer, subject and audience. A refresh must never switch the user: the
     * session manager rejects a refreshed token that fails this check.
     */
    public fun sameIdentityAs(other: IdTokenClaims): Boolean =
        issuer == other.issuer && subject == other.subject && audience.toSet() == other.audience.toSet()

    /** Issuer, audience, authorized party and subject; the checks that do not depend on time or the login request. */
    internal fun checkBinding(expectedIssuer: String, clientId: String): IdTokenProblem? = when {
        issuer != expectedIssuer -> IdTokenProblem.ISSUER_MISMATCH
        clientId !in audience -> IdTokenProblem.AUDIENCE_MISMATCH
        authorizedParty != null && authorizedParty != clientId -> IdTokenProblem.AUTHORIZED_PARTY_MISMATCH
        audience.size > 1 && authorizedParty == null -> IdTokenProblem.AUTHORIZED_PARTY_MISMATCH
        subject.isNullOrEmpty() -> IdTokenProblem.MISSING_SUBJECT
        else -> null
    }

    override fun toString(): String = "IdTokenClaims(iss=$issuer, aud=$audience, exp=$expiresAt)"

    public companion object {
        /** Clock drift tolerated by [validate] unless the caller passes another value. */
        public const val DEFAULT_SKEW_SECONDS: Long = 60

        private const val MAX_TOKEN_LENGTH = 64 * 1024
        private const val MAX_DISPLAY_CLAIM_LENGTH = 256
        private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

        /**
         * Decodes the payload of a compact JWS. Returns null when [idToken] is not a three-part JWT with a JSON
         * object payload, or is longer than 64 KiB. Never throws, never verifies the signature.
         */
        public fun decode(idToken: Secret): IdTokenClaims? {
            val raw = idToken.reveal()
            if (raw.length > MAX_TOKEN_LENGTH) return null
            val parts = raw.split('.')
            if (parts.size != 3 || parts[1].isEmpty()) return null
            val payload = try {
                Json.parseToJsonElement(base64Url.decode(parts[1]).decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            } catch (_: IllegalArgumentException) {
                // Bad base64, and SerializationException, which extends IllegalArgumentException.
                null
            } catch (_: CharacterCodingException) {
                null
            } ?: return null
            return IdTokenClaims(
                issuer = payload.text("iss"),
                subject = payload.text("sub"),
                audience = when (val aud = payload["aud"]) {
                    is JsonArray -> aud.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    is JsonPrimitive -> listOfNotNull(aud.takeIf { it.isString }?.content)
                    else -> emptyList()
                },
                authorizedParty = payload.text("azp"),
                expiresAt = payload.number("exp"),
                issuedAt = payload.number("iat"),
                nonce = payload.text("nonce"),
                email = payload.text("email")?.let { OidcText.display(it, MAX_DISPLAY_CLAIM_LENGTH) },
                preferredUsername = payload.text("preferred_username")?.let { OidcText.display(it, MAX_DISPLAY_CLAIM_LENGTH) },
            )
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.number(key: String): Long? {
            val element: JsonElement = this[key] ?: return null
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return null
            return primitive.longOrNull ?: primitive.doubleOrNull?.takeIf { it.isFinite() }?.toLong()
        }
    }
}

/** Why an ID token was rejected. */
public enum class IdTokenProblem {
    /** The payload is not a decodable JWT. */
    MALFORMED,
    ISSUER_MISMATCH,
    AUDIENCE_MISMATCH,
    AUTHORIZED_PARTY_MISMATCH,
    MISSING_SUBJECT,
    MISSING_EXPIRY,
    EXPIRED,
    ISSUED_IN_FUTURE,
    NONCE_MISMATCH,

    /** A refreshed token names another subject, issuer or audience than the stored one. */
    IDENTITY_CHANGED,
}
