package io.github.johnnycube.kubekmp.auth.oidc

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One OIDC login. Clusters that share issuer, client id and scopes share one identity,
 * so a single login covers all of them.
 */
public data class OidcIdentity(val issuer: String, val clientId: String, val scopes: Set<String>) {
    /** Stable storage key. Scope order does not matter. */
    val key: String get() = "$issuer|$clientId|${scopes.sorted().joinToString(" ")}"
}

/** The tokens of one identity. The API server receives [idToken] as bearer, as with kubectl. */
public data class TokenSet(
    val idToken: String?,
    val refreshToken: String?,
    val expiresAtEpochSeconds: Long,
    val accessToken: String? = null,
)

/** Persists tokens. The implementation must keep them in hardware-backed encrypted storage. */
public interface TokenStore {
    public suspend fun load(identityKey: String): TokenSet?

    /** Must be durable before it returns. The session manager relies on that for rotation. */
    public suspend fun save(identityKey: String, tokens: TokenSet)

    public suspend fun clear(identityKey: String)
}

/** Result of one call to the token endpoint with `grant_type=refresh_token`. */
public sealed interface RefreshResult {
    public data class Success(
        val idToken: String?,
        val refreshToken: String?,
        val expiresInSeconds: Long,
        val accessToken: String? = null,
    ) : RefreshResult

    /** The provider rejected the refresh token for good (`invalid_grant`). */
    public data class InvalidGrant(val description: String?) : RefreshResult

    /** Network trouble or a server error. The refresh token may still be good. */
    public data class TransientFailure(val cause: Throwable?) : RefreshResult
}

public fun interface TokenEndpoint {
    public suspend fun refresh(identity: OidcIdentity, refreshToken: String): RefreshResult
}

public fun interface EpochClock {
    public fun nowEpochSeconds(): Long
}

public enum class LoginReason {
    /** No tokens are stored for this identity. */
    NO_SESSION,

    /** The ID token expired and there is no refresh token. */
    NO_REFRESH_TOKEN,

    /** The provider rejected the refresh token. The stored session was removed. */
    REFRESH_REJECTED,

    /**
     * The refresh worked but returned no ID token. The rotated refresh token is stored.
     * The caller should run a silent re-authorization.
     */
    MISSING_ID_TOKEN,
}

public sealed interface SessionResult {
    public data class Valid(val bearerToken: String) : SessionResult
    public data class LoginRequired(val reason: LoginReason) : SessionResult

    /** Nothing usable right now, but the session is intact. Retry later. */
    public data class Unavailable(val cause: Throwable?) : SessionResult
}

/**
 * Hands out a valid bearer token for one identity and refreshes it when needed.
 *
 * Guarantees:
 * - Single flight. All callers share one refresh. A rotated refresh token is never sent twice.
 * - Rotation safety. New tokens are saved before any caller sees them, so a crash between
 *   refresh and use cannot lose the session.
 * - No retry loops. A rejected refresh token ends the session exactly once.
 * - Proactive refresh, [refreshSkewSeconds] before expiry, and reactive refresh after a 401.
 */
public class OidcSessionManager(
    private val identity: OidcIdentity,
    private val store: TokenStore,
    private val endpoint: TokenEndpoint,
    private val clock: EpochClock,
    private val refreshSkewSeconds: Long = DEFAULT_REFRESH_SKEW_SECONDS,
) {
    private val mutex = Mutex()

    /** Returns a token that is valid for at least [refreshSkewSeconds], refreshing if needed. */
    public suspend fun bearerToken(): SessionResult = mutex.withLock {
        val current = store.load(identity.key) ?: return@withLock SessionResult.LoginRequired(LoginReason.NO_SESSION)
        val idToken = current.idToken
        if (idToken != null && clock.nowEpochSeconds() < current.expiresAtEpochSeconds - refreshSkewSeconds) {
            return@withLock SessionResult.Valid(idToken)
        }
        refreshLocked(current)
    }

    /**
     * Call when the API server answered 401 for [rejectedToken].
     * If another caller already replaced that token, the new one is returned without a refresh.
     */
    public suspend fun onUnauthorized(rejectedToken: String): SessionResult = mutex.withLock {
        val current = store.load(identity.key) ?: return@withLock SessionResult.LoginRequired(LoginReason.NO_SESSION)
        val idToken = current.idToken
        if (idToken != null && idToken != rejectedToken && clock.nowEpochSeconds() < current.expiresAtEpochSeconds) {
            return@withLock SessionResult.Valid(idToken)
        }
        // The rejected token must not be handed out again, even if the refresh fails.
        refreshLocked(current.copy(idToken = null))
    }

    /** Stores the result of an interactive login. */
    public suspend fun storeLogin(tokens: TokenSet): Unit = mutex.withLock {
        store.save(identity.key, tokens)
    }

    public suspend fun logout(): Unit = mutex.withLock {
        store.clear(identity.key)
    }

    private suspend fun refreshLocked(current: TokenSet): SessionResult {
        val refreshToken = current.refreshToken
            ?: return SessionResult.LoginRequired(LoginReason.NO_REFRESH_TOKEN)
        return when (val result = endpoint.refresh(identity, refreshToken)) {
            is RefreshResult.Success -> {
                val next = TokenSet(
                    idToken = result.idToken,
                    // Providers without rotation return no new refresh token. Keep the old one.
                    refreshToken = result.refreshToken ?: refreshToken,
                    expiresAtEpochSeconds = clock.nowEpochSeconds() + result.expiresInSeconds,
                    accessToken = result.accessToken,
                )
                store.save(identity.key, next)
                val idToken = next.idToken
                if (idToken == null) SessionResult.LoginRequired(LoginReason.MISSING_ID_TOKEN)
                else SessionResult.Valid(idToken)
            }
            is RefreshResult.InvalidGrant -> {
                store.clear(identity.key)
                SessionResult.LoginRequired(LoginReason.REFRESH_REJECTED)
            }
            is RefreshResult.TransientFailure -> {
                val idToken = current.idToken
                // Inside the skew window the old token still works. Use it and try again later.
                if (idToken != null && clock.nowEpochSeconds() < current.expiresAtEpochSeconds) {
                    SessionResult.Valid(idToken)
                } else {
                    SessionResult.Unavailable(result.cause)
                }
            }
        }
    }

    public companion object {
        public const val DEFAULT_REFRESH_SKEW_SECONDS: Long = 60
    }
}
