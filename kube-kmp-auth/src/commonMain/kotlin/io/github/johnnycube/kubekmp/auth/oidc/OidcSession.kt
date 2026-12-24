package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Why the user has to log in. */
public enum class LoginReason {
    /** No tokens are stored for this identity. */
    NO_SESSION,

    /** The ID token expired and there is no refresh token. */
    NO_REFRESH_TOKEN,

    /** The provider rejected the refresh token. The stored session was removed. */
    REFRESH_REJECTED,

    /**
     * The refresh worked but returned no ID token. The rotated refresh token is stored and the session is marked
     * as needing re-authentication. The caller should run a silent re-authorization.
     */
    MISSING_ID_TOKEN,

    /**
     * The refresh returned an ID token for another issuer, audience or subject, or one that cannot be decoded.
     * It was not used. The session is marked as needing re-authentication.
     */
    ID_TOKEN_REJECTED,

    /** An earlier refresh marked the session as needing re-authentication. Nothing is sent until the next login. */
    NEEDS_REAUTHENTICATION,
}

/** What a caller gets when it asks for a bearer token. */
public sealed interface SessionResult {
    /** Send [bearerToken] as `Authorization: Bearer`. */
    public class Valid(public val bearerToken: Secret) : SessionResult {
        override fun equals(other: Any?): Boolean = other is Valid && other.bearerToken == bearerToken

        override fun hashCode(): Int = bearerToken.hashCode()

        override fun toString(): String = "Valid(bearerToken=$bearerToken)"
    }

    /** Interactive login needed. Shown once; the manager does not retry by itself. */
    public class LoginRequired(public val reason: LoginReason) : SessionResult {
        override fun equals(other: Any?): Boolean = other is LoginRequired && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "LoginRequired(reason=$reason)"
    }

    /** Nothing usable right now, but the session is intact. Retry later. [cause] carries no tokens. */
    public class Unavailable(public val cause: Throwable?) : SessionResult {
        override fun equals(other: Any?): Boolean = other is Unavailable && other.cause == cause

        override fun hashCode(): Int = cause.hashCode()

        override fun toString(): String = "Unavailable(cause=$cause)"
    }

    /**
     * The API server rejected a token that was issued less than
     * [OidcSessionManager.MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS] ago. A fresh token being rejected means
     * the server does not accept this identity (audience, issuer or RBAC setup), not that the token expired, so
     * refreshing would only burn refresh tokens. The request fails as unauthenticated.
     */
    public data object RejectedByServer : SessionResult
}

/** What [OidcSessionManager.logout] achieved at the provider. The local session is gone in every case. */
public enum class LogoutResult {
    /** The refresh token was revoked at the provider. */
    REVOKED,

    /** No refresh token was stored. */
    NOTHING_TO_REVOKE,

    /** No [TokenRevocation] is configured, or the provider has no revocation endpoint. */
    REVOCATION_NOT_SUPPORTED,

    /** Revocation failed or timed out. The refresh token may stay valid at the provider until it expires. */
    REVOCATION_FAILED,
}

/** The token endpoint did not answer within the session manager's timeout. */
public class TokenEndpointTimeoutException(public val timeout: Duration) : Exception("Token endpoint timed out after $timeout")

/**
 * The one place that creates [OidcSessionManager]s: one per identity per process.
 *
 * Exists because single flight per manager instance is not enough. Two clusters that share an identity would
 * otherwise get two managers, refresh in parallel and burn a rotated refresh token. The consumer creates exactly
 * one registry per process (a singleton in its dependency graph) and asks it for the manager of an identity.
 *
 * Refreshes, saves and revocations run in [scope], not in the caller's coroutine. A caller that is cancelled
 * while a refresh is in flight stops waiting, but the refresh and the save of a rotated refresh token complete.
 * Pass an application-lifetime scope; cancelling it stops the managers, whose calls then fail with
 * [IllegalStateException].
 */
@OptIn(ExperimentalAtomicApi::class)
public class OidcSessionRegistry(
    private val store: TokenStore,
    private val endpoint: TokenEndpoint,
    private val clock: EpochClock,
    scope: CoroutineScope,
    private val revocation: TokenRevocation? = null,
    private val refreshTimeout: Duration = DEFAULT_REFRESH_TIMEOUT,
) {
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val managers = AtomicReference<Map<String, OidcSessionManager>>(emptyMap())

    /**
     * The manager for [identity]. Identities with the same [OidcIdentity.key] share one manager, which keeps the
     * [OidcIdentity] it was first created with.
     */
    public fun session(identity: OidcIdentity): OidcSessionManager {
        while (true) {
            val current = managers.load()
            current[identity.key]?.let { return it }
            val created = OidcSessionManager(identity, store, endpoint, clock, scope, revocation, refreshTimeout)
            if (managers.compareAndSet(current, current + (identity.key to created))) return created
        }
    }

    public companion object {
        /** Default timeout of one token endpoint or revocation call. */
        public val DEFAULT_REFRESH_TIMEOUT: Duration = 30.seconds
    }
}

/**
 * Hands out a valid bearer token for one identity and refreshes it when needed. Obtain it from
 * [OidcSessionRegistry.session]; the constructor is internal so there is never a second manager for an identity.
 *
 * Guarantees:
 * - Single flight. All callers of all clusters that share the identity share one refresh. A rotated refresh
 *   token is never sent twice.
 * - Rotation safety. New tokens are saved before any caller sees them, so a crash between refresh and use cannot
 *   lose the session. Refresh and save run in the registry's scope: cancelling a caller cannot interrupt them. If
 *   the save fails, the rotated tokens stay in memory and are saved before anything else happens.
 * - No retry loops. A rejected refresh token ends the session exactly once. A refresh without a usable ID token
 *   persists a needs-re-authentication marker; no further refresh happens until [storeLogin].
 * - No storms. After a failed refresh, callers within [REFRESH_COOLDOWN_SECONDS] of its end share that failure instead
 *   of calling the endpoint again, also those that waited for it. A 401 for a token younger than [MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS] gives
 *   [SessionResult.RejectedByServer], not a refresh.
 * - No identity switch. A refreshed ID token must name the configured issuer and client and the same subject as
 *   the stored one.
 * - Proactive refresh, `min(60 s, lifetime / 2)` before expiry, and reactive refresh after a 401.
 *
 * Store failures are thrown to the caller unchanged. A caller sees a [CancellationException] only when it was cancelled
 * itself; when the registry's scope was cancelled, or the store cancelled itself, the call throws [IllegalStateException].
 */
public class OidcSessionManager internal constructor(
    /** The identity this manager serves. */
    public val identity: OidcIdentity,
    private val store: TokenStore,
    private val endpoint: TokenEndpoint,
    private val clock: EpochClock,
    private val scope: CoroutineScope,
    private val revocation: TokenRevocation?,
    private val callTimeout: Duration,
) {
    private val mutex = Mutex()

    // All mutable state below is only touched while holding [mutex].
    private var unsaved: TokenSet? = null
    private var lastRefreshAttemptAt: Long? = null
    private var lastFailure: Throwable? = null

    /** Returns a token that stays valid for the refresh skew, refreshing if needed. */
    public suspend fun bearerToken(): SessionResult = serialized {
        val current = loadCurrent() ?: return@serialized SessionResult.LoginRequired(LoginReason.NO_SESSION)
        if (current.needsReauthentication) return@serialized SessionResult.LoginRequired(LoginReason.NEEDS_REAUTHENTICATION)
        val now = clock.nowEpochSeconds()
        val idToken = current.idToken
        if (idToken != null && now < current.expiresAtEpochSeconds - TokenExpiry.refreshSkew(current)) {
            return@serialized SessionResult.Valid(idToken)
        }
        refresh(current, fallback = idToken)
    }

    /**
     * Call when the API server answered 401 for [rejectedToken]. Call at most once per request.
     * If another caller already replaced that token, the new one is returned without a refresh.
     */
    public suspend fun onUnauthorized(rejectedToken: Secret): SessionResult = serialized {
        val current = loadCurrent() ?: return@serialized SessionResult.LoginRequired(LoginReason.NO_SESSION)
        if (current.needsReauthentication) return@serialized SessionResult.LoginRequired(LoginReason.NEEDS_REAUTHENTICATION)
        val now = clock.nowEpochSeconds()
        val idToken = current.idToken
        when {
            idToken != null && idToken != rejectedToken ->
                if (now < current.expiresAtEpochSeconds - TokenExpiry.refreshSkew(current)) {
                    SessionResult.Valid(idToken)
                } else {
                    refresh(current, fallback = idToken)
                }
            // A negative age is a clock that was set back, and says nothing about the token.
            idToken != null && now - current.obtainedAtEpochSeconds in 0 until MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS ->
                SessionResult.RejectedByServer
            // The rejected token must not be handed out again, even if the refresh fails.
            else -> refresh(current, fallback = null)
        }
    }

    /**
     * Stores the result of an interactive login and clears any needs-re-authentication marker. Validate the ID
     * token first with [PendingAuthorization.validateIdToken].
     */
    public suspend fun storeLogin(tokens: TokenSet): Unit = serialized {
        unsaved = null
        lastRefreshAttemptAt = null
        lastFailure = null
        persist(tokens)
    }

    /**
     * Removes the session and revokes the refresh token at the provider (RFC 7009) when a [TokenRevocation] is
     * configured. The local session is removed first, so it is gone even when revocation fails.
     */
    public suspend fun logout(): LogoutResult = serialized {
        val tokens = unsaved ?: store.load(identity.key)
        unsaved = null
        lastRefreshAttemptAt = null
        lastFailure = null
        withContext(NonCancellable) { store.clear(identity.key) }
        val refreshToken = tokens?.refreshToken ?: return@serialized LogoutResult.NOTHING_TO_REVOKE
        val revocation = revocation ?: return@serialized LogoutResult.REVOCATION_NOT_SUPPORTED
        val result = try {
            withTimeout(callTimeout) { revocation.revoke(identity, refreshToken, TokenTypeHint.REFRESH_TOKEN) }
        } catch (e: TimeoutCancellationException) {
            RevocationResult.Failed(TokenEndpointTimeoutException(callTimeout))
        } catch (e: Exception) {
            // Cancelled is only what this scope was; the endpoint's own cancellation is a failure like any other.
            currentCoroutineContext().ensureActive()
            RevocationResult.Failed(e)
        }
        when (result) {
            RevocationResult.Revoked -> LogoutResult.REVOKED
            RevocationResult.NotSupported -> LogoutResult.REVOCATION_NOT_SUPPORTED
            is RevocationResult.Failed -> LogoutResult.REVOCATION_FAILED
        }
    }

    /**
     * Runs [block] under the mutex in the registry's scope. The caller only awaits: cancelling it does not cancel
     * the block, so a refresh that rotated a token always reaches the save.
     */
    private suspend fun <T> serialized(block: suspend () -> T): T = try {
        scope.async { mutex.withLock { block() } }.await()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        // The block was cancelled, not the caller. Rethrown, it would end the caller's coroutine without a word.
        throw IllegalStateException("The session's work was cancelled: the registry's scope has ended, or the store cancelled itself", e)
    }

    private suspend fun loadCurrent(): TokenSet? {
        unsaved?.let { pending ->
            persist(pending)
            return pending
        }
        return store.load(identity.key)
    }

    private suspend fun persist(tokens: TokenSet) {
        unsaved = tokens
        withContext(NonCancellable) { store.save(identity.key, tokens) }
        unsaved = null
    }

    private suspend fun refresh(current: TokenSet, fallback: Secret?): SessionResult {
        val refreshToken = current.refreshToken
            ?: return usable(current, fallback) ?: SessionResult.LoginRequired(LoginReason.NO_REFRESH_TOKEN)
        val now = clock.nowEpochSeconds()
        val last = lastRefreshAttemptAt
        // A negative difference is a clock that was set back; the cooldown must not grow by that.
        if (last != null && now - last in 0 until REFRESH_COOLDOWN_SECONDS) {
            return usable(current, fallback) ?: SessionResult.Unavailable(lastFailure)
        }
        val result = callEndpoint(refreshToken)
        // When the attempt ended, not when it began: callers that waited longer than the cooldown share its outcome too.
        lastRefreshAttemptAt = clock.nowEpochSeconds()
        return when (result) {
            is RefreshResult.Success -> {
                lastFailure = null
                accept(current, result.tokens, refreshToken)
            }
            is RefreshResult.InvalidGrant -> {
                unsaved = null
                withContext(NonCancellable) { store.clear(identity.key) }
                SessionResult.LoginRequired(LoginReason.REFRESH_REJECTED)
            }
            is RefreshResult.TransientFailure -> {
                lastFailure = result.cause
                // Inside the skew window the old token still works. Use it and try again later.
                usable(current, fallback) ?: SessionResult.Unavailable(result.cause)
            }
        }
    }

    private fun usable(current: TokenSet, fallback: Secret?): SessionResult? =
        fallback?.takeIf { clock.nowEpochSeconds() < current.expiresAtEpochSeconds }?.let { SessionResult.Valid(it) }

    private suspend fun callEndpoint(refreshToken: Secret): RefreshResult = try {
        withTimeout(callTimeout) { endpoint.refresh(identity, refreshToken) }
    } catch (e: TimeoutCancellationException) {
        RefreshResult.TransientFailure(TokenEndpointTimeoutException(callTimeout))
    } catch (e: Exception) {
        // Cancelled is only what this scope was; the endpoint's own cancellation is a failure like any other.
        currentCoroutineContext().ensureActive()
        RefreshResult.TransientFailure(e)
    }

    private suspend fun accept(current: TokenSet, response: TokenResponse, usedRefreshToken: Secret): SessionResult {
        val now = clock.nowEpochSeconds()
        // Providers without rotation return no new refresh token. Keep the old one.
        val refreshToken = response.refreshToken ?: usedRefreshToken
        val idToken = response.idToken
        val claims = idToken?.let(IdTokenClaims::decode)
        val previous = current.idToken?.let(IdTokenClaims::decode)
        val acceptable = claims != null &&
            claims.checkBinding(identity.issuer, identity.clientId) == null &&
            (previous == null || claims.sameIdentityAs(previous))
        if (idToken == null || !acceptable) {
            persist(
                TokenSet(
                    idToken = null,
                    refreshToken = refreshToken,
                    obtainedAtEpochSeconds = now,
                    expiresAtEpochSeconds = now,
                    accessToken = response.accessToken,
                    needsReauthentication = true,
                ),
            )
            return SessionResult.LoginRequired(if (idToken == null) LoginReason.MISSING_ID_TOKEN else LoginReason.ID_TOKEN_REJECTED)
        }
        val next = TokenSet(
            idToken = idToken,
            refreshToken = refreshToken,
            obtainedAtEpochSeconds = now,
            expiresAtEpochSeconds = TokenExpiry.expiresAt(claims.expiresAt, response.expiresInSeconds, now),
            accessToken = response.accessToken,
        )
        persist(next)
        return SessionResult.Valid(idToken)
    }

    public companion object {
        /** After the end of a refresh attempt, no further attempt for this long. Callers in between share the outcome. */
        public const val REFRESH_COOLDOWN_SECONDS: Long = 10

        /** A 401 for a token younger than this does not trigger a refresh, see [SessionResult.RejectedByServer]. */
        public const val MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS: Long = 30
    }
}
