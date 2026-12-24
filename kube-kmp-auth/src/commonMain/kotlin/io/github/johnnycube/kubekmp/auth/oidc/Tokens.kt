package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret

/**
 * The persisted tokens of one identity. The API server receives [idToken] as bearer, as with kubectl.
 *
 * Every token is a [Secret], so printing a `TokenSet` in a log never prints a token.
 *
 * Throws [IllegalArgumentException] when [expiresAtEpochSeconds] is before [obtainedAtEpochSeconds]: the two are swapped
 * then. A store that does not know when a token was issued passes 0 for [obtainedAtEpochSeconds].
 */
public class TokenSet(
    public val idToken: Secret?,
    public val refreshToken: Secret?,
    /**
     * When the tokens were issued. Drives the refresh skew and the rule that a token younger than
     * [OidcSessionManager.MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS] is not refreshed after a 401.
     */
    public val obtainedAtEpochSeconds: Long,
    /** When [idToken] stops being usable, from [TokenExpiry.expiresAt]. Not before [obtainedAtEpochSeconds]. */
    public val expiresAtEpochSeconds: Long,
    public val accessToken: Secret? = null,
    /**
     * Persisted marker: the provider stopped returning a usable ID token. While set, the session manager does not
     * contact the token endpoint and answers [LoginReason.NEEDS_REAUTHENTICATION] until the next
     * [OidcSessionManager.storeLogin]. Without it, every request would burn one refresh.
     */
    public val needsReauthentication: Boolean = false,
) {
    init {
        require(expiresAtEpochSeconds >= obtainedAtEpochSeconds) { "expiresAtEpochSeconds must not be before obtainedAtEpochSeconds" }
    }

    override fun equals(other: Any?): Boolean = other is TokenSet &&
        other.idToken == idToken &&
        other.refreshToken == refreshToken &&
        other.obtainedAtEpochSeconds == obtainedAtEpochSeconds &&
        other.expiresAtEpochSeconds == expiresAtEpochSeconds &&
        other.accessToken == accessToken &&
        other.needsReauthentication == needsReauthentication

    override fun hashCode(): Int {
        var result = idToken.hashCode()
        result = 31 * result + refreshToken.hashCode()
        result = 31 * result + obtainedAtEpochSeconds.hashCode()
        result = 31 * result + expiresAtEpochSeconds.hashCode()
        result = 31 * result + accessToken.hashCode()
        result = 31 * result + needsReauthentication.hashCode()
        return result
    }

    override fun toString(): String = "TokenSet(idToken=$idToken, refreshToken=$refreshToken, " +
        "obtainedAtEpochSeconds=$obtainedAtEpochSeconds, expiresAtEpochSeconds=$expiresAtEpochSeconds, accessToken=$accessToken, " +
        "needsReauthentication=$needsReauthentication)"

    public companion object {
        /**
         * Tokens from a code exchange or refresh response received at [nowEpochSeconds]. The expiry comes from
         * the ID token's `exp` and `expires_in`, see [TokenExpiry].
         */
        public fun fromResponse(response: TokenResponse, nowEpochSeconds: Long): TokenSet = TokenSet(
            idToken = response.idToken,
            refreshToken = response.refreshToken,
            obtainedAtEpochSeconds = nowEpochSeconds,
            expiresAtEpochSeconds = TokenExpiry.expiresAt(
                idTokenExpiresAt = response.idToken?.let(IdTokenClaims::decode)?.expiresAt,
                expiresInSeconds = response.expiresInSeconds,
                nowEpochSeconds = nowEpochSeconds,
            ),
            accessToken = response.accessToken,
        )
    }
}

/** The parsed body of a successful token endpoint response. */
public class TokenResponse(
    public val idToken: Secret?,
    public val refreshToken: Secret?,
    public val accessToken: Secret? = null,
    /** `expires_in`. Optional in RFC 6749 and describes the access token, so it is only one input to the expiry. */
    public val expiresInSeconds: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is TokenResponse &&
        other.idToken == idToken &&
        other.refreshToken == refreshToken &&
        other.accessToken == accessToken &&
        other.expiresInSeconds == expiresInSeconds

    override fun hashCode(): Int {
        var result = idToken.hashCode()
        result = 31 * result + refreshToken.hashCode()
        result = 31 * result + accessToken.hashCode()
        result = 31 * result + expiresInSeconds.hashCode()
        return result
    }

    override fun toString(): String = "TokenResponse(idToken=$idToken, refreshToken=$refreshToken, accessToken=$accessToken, " +
        "expiresInSeconds=$expiresInSeconds)"
}

/**
 * Computes when an ID token must be considered expired.
 *
 * The bearer is the ID token, so its `exp` claim is authoritative; `expires_in` describes the access token and
 * may be shorter or missing. The result is clamped so a provider cannot cause a refresh storm with a tiny
 * lifetime, nor a stale session with a huge one.
 */
public object TokenExpiry {
    /** Shortest lifetime the session manager accepts. */
    public const val MIN_LIFETIME_SECONDS: Long = 30

    /** Longest lifetime the session manager accepts. */
    public const val MAX_LIFETIME_SECONDS: Long = 86_400

    /** Upper bound of the proactive refresh window. */
    public const val MAX_REFRESH_SKEW_SECONDS: Long = 60

    /**
     * `min(exp, now + expires_in)`, using whichever is present, clamped to
     * [[MIN_LIFETIME_SECONDS], [MAX_LIFETIME_SECONDS]] from [nowEpochSeconds]. With neither, the minimum. Any two numbers
     * may come from the provider: nothing overflows.
     */
    public fun expiresAt(idTokenExpiresAt: Long?, expiresInSeconds: Long?, nowEpochSeconds: Long): Long {
        val untilExp = when {
            idTokenExpiresAt == null -> null
            idTokenExpiresAt <= nowEpochSeconds -> 0L
            // Later than now: only a clock before 1970 could still overflow the difference, to a negative one.
            else -> (idTokenExpiresAt - nowEpochSeconds).takeIf { it > 0 } ?: Long.MAX_VALUE
        }
        val lifetime = listOfNotNull(untilExp, expiresInSeconds).minOrNull() ?: 0L
        return nowEpochSeconds + lifetime.coerceIn(MIN_LIFETIME_SECONDS, MAX_LIFETIME_SECONDS)
    }

    /** How long before expiry to refresh: `min(60 s, lifetime / 2)`, so short-lived tokens are still used. */
    public fun refreshSkew(tokens: TokenSet): Long {
        val lifetime = (tokens.expiresAtEpochSeconds - tokens.obtainedAtEpochSeconds).coerceAtLeast(0)
        return minOf(MAX_REFRESH_SKEW_SECONDS, lifetime / 2)
    }
}

/**
 * Persists tokens. The implementation must keep them in hardware-backed encrypted storage.
 *
 * What it must do:
 * - Keep every property of [TokenSet] and give all of them back. A minor release may add one, with a default that is safe
 *   for a store that does not know it yet.
 * - Answer [load] fast. It runs before every request of every cluster of the identity, a watch's reconnects included: the
 *   library keeps no copy, so that a store that is locked or emptied takes effect with the next request.
 * - Never hang. Every call runs under the identity's lock, in the scope of the [OidcSessionRegistry]: while it waits, for a
 *   biometric prompt for example, no request of the identity gets a token, and the library puts no timeout on it. A locked
 *   store throws, and the request fails; the app unlocks the store and tries again.
 */
public interface TokenStore {
    /** The tokens for [identityKey], or null. Throws when it cannot tell, for example while the store is locked. */
    public suspend fun load(identityKey: String): TokenSet?

    /** Must be durable before it returns. The session manager relies on that for rotation. */
    public suspend fun save(identityKey: String, tokens: TokenSet)

    /** Removes the tokens for [identityKey]. */
    public suspend fun clear(identityKey: String)
}

/** Result of one call to the token endpoint with `grant_type=refresh_token`. */
public sealed interface RefreshResult {
    /** The provider issued new tokens. */
    public class Success(public val tokens: TokenResponse) : RefreshResult {
        override fun equals(other: Any?): Boolean = other is Success && other.tokens == tokens

        override fun hashCode(): Int = tokens.hashCode()

        override fun toString(): String = "Success(tokens=$tokens)"
    }

    /** The provider rejected the refresh token for good (`invalid_grant`). [description] is provider text. */
    public class InvalidGrant(public val description: String?) : RefreshResult {
        override fun equals(other: Any?): Boolean = other is InvalidGrant && other.description == description

        override fun hashCode(): Int = description.hashCode()

        override fun toString(): String = "InvalidGrant(description=$description)"
    }

    /** Network trouble or a server error. The refresh token may still be good. */
    public class TransientFailure(public val cause: Throwable?) : RefreshResult {
        override fun equals(other: Any?): Boolean = other is TransientFailure && other.cause == cause

        override fun hashCode(): Int = cause.hashCode()

        override fun toString(): String = "TransientFailure(cause=$cause)"
    }
}

/**
 * Calls the provider's token endpoint. Implemented over HTTP by the transport layer.
 *
 * Contract:
 * - Returns [RefreshResult.InvalidGrant] only for the OAuth error `invalid_grant`. Every other failure, including
 *   other OAuth errors, HTTP 5xx and network errors, is [RefreshResult.TransientFailure].
 * - May throw instead of returning [RefreshResult.TransientFailure]; the session manager maps every exception to a
 *   transient failure, also a [kotlin.coroutines.cancellation.CancellationException] of the endpoint's own.
 * - Must honour cancellation: the session manager applies a timeout.
 * - Exceptions and results carry no tokens, response bodies or headers. They may end up in logs.
 * - Never follows redirects.
 */
public fun interface TokenEndpoint {
    public suspend fun refresh(identity: OidcIdentity, refreshToken: Secret): RefreshResult
}

/** What kind of token is being revoked, the RFC 7009 `token_type_hint`. */
public enum class TokenTypeHint {
    REFRESH_TOKEN,
    ACCESS_TOKEN,
}

/** Result of one RFC 7009 revocation request. */
public sealed interface RevocationResult {
    /** The provider answered 200. RFC 7009 also answers 200 for tokens it did not know. */
    public data object Revoked : RevocationResult

    /** The provider advertises no `revocation_endpoint`. */
    public data object NotSupported : RevocationResult

    /** The request failed. The refresh token may still be valid at the provider. */
    public class Failed(public val cause: Throwable?) : RevocationResult {
        override fun equals(other: Any?): Boolean = other is Failed && other.cause == cause

        override fun hashCode(): Int = cause.hashCode()

        override fun toString(): String = "Failed(cause=$cause)"
    }
}

/**
 * Revokes tokens at the provider, RFC 7009. Optional: providers without a revocation endpoint return
 * [RevocationResult.NotSupported].
 *
 * Exists because `offline_access` refresh tokens outlive a local logout. The contract matches [TokenEndpoint]:
 * any exception counts as [RevocationResult.Failed], and nothing returned or thrown may
 * carry a token.
 */
public fun interface TokenRevocation {
    public suspend fun revoke(identity: OidcIdentity, token: Secret, hint: TokenTypeHint): RevocationResult
}

/** Wall clock in seconds since the epoch. A port, so tests control time. */
public fun interface EpochClock {
    public fun nowEpochSeconds(): Long
}
