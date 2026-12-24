package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class OidcSessionManagerTest {
    private val identity = OidcIdentity(ISSUER, CLIENT_ID, setOf("openid", "offline_access"))
    private var now = 1_000_000L

    private val id1 = TestJwt.token(exp = now + 600, marker = "1")
    private val id2 = TestJwt.token(exp = now + 300, marker = "2")

    private fun TestScope.registry(
        store: TokenStore,
        endpoint: TokenEndpoint,
        revocation: TokenRevocation? = null,
        scope: CoroutineScope = backgroundScope,
    ) = OidcSessionRegistry(store, endpoint, clock = { now }, scope = scope, revocation = revocation)

    private fun TestScope.manager(store: TokenStore, endpoint: TokenEndpoint, revocation: TokenRevocation? = null) =
        registry(store, endpoint, revocation).session(identity)

    private fun endpoint(vararg answers: () -> RefreshResult) = FakeTokenEndpoint(answers.toMutableList())

    private fun stored(idToken: Secret?, refreshToken: String?, expiresAt: Long, obtainedAt: Long = now - 3_000) =
        TokenSet(idToken, refreshToken?.let(::Secret), obtainedAt, expiresAt)

    @Test
    fun withoutStoredTokensALoginIsRequired() = runTest {
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), manager(FakeTokenStore(), endpoint()).bearerToken())
    }

    @Test
    fun freshTokenIsReturnedWithoutRefresh() = runTest {
        val endpoint = endpoint()
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        assertEquals(SessionResult.Valid(id1), manager(store, endpoint).bearerToken())
        assertTrue(endpoint.usedRefreshTokens.isEmpty())
    }

    @Test
    fun refreshesProactivelyInsideTheSkewWindowAndTakesExpiryFromTheIdToken() = runTest {
        // expires_in says an hour, the ID token says five minutes. The bearer is the ID token, so exp wins.
        val endpoint = endpoint(success(id2, "rt-2", expiresIn = 3_600))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 30))
        assertEquals(SessionResult.Valid(id2), manager(store, endpoint).bearerToken())
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
        assertEquals(TokenSet(id2, Secret("rt-2"), obtainedAtEpochSeconds = now, expiresAtEpochSeconds = now + 300), store.tokens)
    }

    @Test
    fun aShortLivedTokenIsUsedForHalfItsLifetime() = runTest {
        // Lifetime 40 s: skew is min(60, 20) = 20 s, so the token is used for 20 s instead of never.
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 40, obtainedAt = now))
        val endpoint = endpoint()
        now += 19
        assertEquals(SessionResult.Valid(id1), manager(store, endpoint).bearerToken())
        assertTrue(endpoint.usedRefreshTokens.isEmpty())
    }

    @Test
    fun concurrentCallersShareOneRefresh() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        val results = List(10) { async { manager.bearerToken() } }.awaitAll()

        assertTrue(results.all { it == SessionResult.Valid(id2) })
        // The rotated refresh token rt-1 was sent exactly once.
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun twoClustersOfOneIdentityShareOneManagerAndOneRefresh() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val registry = registry(store, endpoint)
        // The second cluster spells the issuer differently. It is still the same login.
        val clusterA = registry.session(identity)
        val clusterB = registry.session(OidcIdentity("https://IDP.example:443/", CLIENT_ID, setOf("offline_access")))
        assertSame(clusterA, clusterB)

        val results = (List(5) { async { clusterA.bearerToken() } } + List(5) { async { clusterB.bearerToken() } }).awaitAll()

        assertTrue(results.all { it == SessionResult.Valid(id2) })
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun cancellingTheCallerAfterRotationStillPersistsTheRotatedToken() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        endpoint.gate = CompletableDeferred()
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        val caller = launch { manager.bearerToken() }
        // The provider has rotated rt-1 and is about to answer. The caller gives up now.
        endpoint.entered.await()
        caller.cancel()
        endpoint.gate!!.complete(Unit)
        // The refresh runs in the registry's scope; wait for its save, not for the cancelled caller.
        store.firstSave.await()

        assertTrue(caller.isCancelled)
        assertEquals(Secret("rt-2"), store.tokens?.refreshToken)
        assertEquals(SessionResult.Valid(id2), manager.bearerToken())
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun aFailedSaveKeepsTheRotatedTokenAndSavesItBeforeAnythingElse() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1)).apply { failingSaves = 1 }
        val manager = manager(store, endpoint)

        assertFailsWith<IllegalStateException> { manager.bearerToken() }
        // The store still holds rt-1, which the provider no longer accepts. The next call must not send it.
        assertEquals(SessionResult.Valid(id2), manager.bearerToken())
        assertEquals(Secret("rt-2"), store.tokens?.refreshToken)
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun keepsTheOldRefreshTokenWhenTheProviderDoesNotRotate() = runTest {
        val endpoint = endpoint(success(id2, refreshToken = null))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        manager(store, endpoint).bearerToken()
        assertEquals(Secret("rt-1"), store.tokens?.refreshToken)
    }

    @Test
    fun rejectedRefreshTokenEndsTheSessionOnce() = runTest {
        val endpoint = endpoint({ RefreshResult.InvalidGrant("token revoked") })
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.LoginRequired(LoginReason.REFRESH_REJECTED), manager.bearerToken())
        // The second call finds no session and does not contact the provider again.
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), manager.bearerToken())
        assertEquals(1, endpoint.usedRefreshTokens.size)
        assertEquals(1, store.clears)
    }

    @Test
    fun transientFailureInsideTheSkewWindowKeepsUsingTheOldToken() = runTest {
        val endpoint = endpoint({ RefreshResult.TransientFailure(null) })
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 30))
        assertEquals(SessionResult.Valid(id1), manager(store, endpoint).bearerToken())
        assertEquals(Secret("rt-1"), store.tokens?.refreshToken)
    }

    @Test
    fun transientFailureAfterExpiryIsUnavailableAndSharedDuringTheCooldown() = runTest {
        val failure = IllegalStateException("network down")
        val endpoint = endpoint({ RefreshResult.TransientFailure(failure) }, success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        val results = List(5) { async { manager.bearerToken() } }.awaitAll()
        assertTrue(results.all { it == SessionResult.Unavailable(failure) })
        assertEquals(1, endpoint.usedRefreshTokens.size)
        assertEquals(0, store.clears)

        now += OidcSessionManager.REFRESH_COOLDOWN_SECONDS
        assertEquals(SessionResult.Valid(id2), manager.bearerToken())
        assertEquals(2, endpoint.usedRefreshTokens.size)
    }

    /** The cooldown counts from the end of the attempt: callers that waited for a slow failure share it, not repeat it one by one. */
    @Test
    fun callersThatWaitedForASlowFailureShareIt() = runTest {
        val failure = IllegalStateException("timed out")
        val slow = {
            now += OidcSessionManager.REFRESH_COOLDOWN_SECONDS + 5
            RefreshResult.TransientFailure(failure)
        }
        val endpoint = endpoint(slow, slow, slow)
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)
        val results = List(3) { async { manager.bearerToken() } }.awaitAll()
        assertTrue(results.all { it == SessionResult.Unavailable(failure) })
        assertEquals(1, endpoint.usedRefreshTokens.size)
    }

    /** A clock set back must not stretch the cooldown by the step: the refresh would stay off for as long. */
    @Test
    fun aClockSetBackEndsTheCooldown() = runTest {
        val endpoint = endpoint({ RefreshResult.TransientFailure(null) }, success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 90_000, obtainedAt = now - 93_000))
        val manager = manager(store, endpoint)
        assertIs<SessionResult.Unavailable>(manager.bearerToken())
        now -= 86_400
        assertEquals(SessionResult.Valid(id2), manager.bearerToken())
    }

    @Test
    fun aTokenIssuedInTheFutureIsNotTakenForAFreshOne() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 4_200, obtainedAt = now + 3_600))
        assertEquals(SessionResult.Valid(id2), manager(store, endpoint).onUnauthorized(id1))
    }

    /** A CancellationException thrown to a caller that was not cancelled ends its coroutine silently. */
    @Test
    fun aCancelledRegistryFailsItsCallersInsteadOfCancellingThem() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val manager = registry(FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600)), endpoint(), scope = scope).session(identity)
        scope.cancel()
        val failure = runCatching { manager.bearerToken() }.exceptionOrNull()
        assertIs<IllegalStateException>(failure)
        assertFalse(failure is CancellationException, "$failure")
    }

    @Test
    fun aCancelledCallerStillGetsItsCancellation() = runTest {
        val endpoint = endpoint(success(id2, "rt-2")).apply { gate = CompletableDeferred() }
        val manager = manager(FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1)), endpoint)
        var seen: Throwable? = null
        val caller = launch {
            try {
                manager.bearerToken()
            } catch (e: Throwable) {
                seen = e
                throw e
            }
        }
        endpoint.entered.await()
        caller.cancel()
        caller.join()
        assertIs<CancellationException>(seen)
        endpoint.gate!!.complete(Unit)
    }

    @Test
    fun aCancellationOfTheEndpointsOwnIsATransientFailure() = runTest {
        val endpoint = endpoint({ throw CancellationException("the HTTP client was closed") })
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        assertIs<SessionResult.Unavailable>(manager(store, endpoint).bearerToken())
        assertEquals(Secret("rt-1"), store.tokens?.refreshToken)

        val revocation = FakeRevocation { throw CancellationException("the HTTP client was closed") }
        assertEquals(LogoutResult.REVOCATION_FAILED, manager(store, endpoint(), revocation).logout())
    }

    @Test
    fun anEndpointExceptionIsATransientFailure() = runTest {
        val failure = IllegalStateException("connection reset")
        val endpoint = endpoint({ throw failure })
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val result = manager(store, endpoint).bearerToken()
        assertIs<SessionResult.Unavailable>(result)
        // Coroutines may recover the stack trace into a copy, so compare type and message.
        assertIs<IllegalStateException>(result.cause)
        assertEquals("connection reset", result.cause.message)
        assertEquals(Secret("rt-1"), store.tokens?.refreshToken)
    }

    @Test
    fun aHangingEndpointTimesOut() = runTest {
        val hanging = TokenEndpoint { _, _ -> awaitCancellation() }
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = OidcSessionRegistry(store, hanging, { now }, backgroundScope, refreshTimeout = 5.seconds).session(identity)
        val result = manager.bearerToken()
        assertIs<SessionResult.Unavailable>(result)
        assertIs<TokenEndpointTimeoutException>(result.cause)
    }

    @Test
    fun refreshWithoutIdTokenMarksTheSessionAndStopsRefreshing() = runTest {
        val endpoint = endpoint(success(idToken = null, refreshToken = "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.LoginRequired(LoginReason.MISSING_ID_TOKEN), manager.bearerToken())
        repeat(5) {
            now += 60
            assertEquals(SessionResult.LoginRequired(LoginReason.NEEDS_REAUTHENTICATION), manager.bearerToken())
            assertEquals(SessionResult.LoginRequired(LoginReason.NEEDS_REAUTHENTICATION), manager.onUnauthorized(id1))
        }
        assertEquals(1, endpoint.usedRefreshTokens.size)
        assertEquals(Secret("rt-2"), store.tokens?.refreshToken)
        assertNull(store.tokens?.idToken)
        assertTrue(store.tokens!!.needsReauthentication)

        // A new login clears the marker.
        manager.storeLogin(TokenSet(id2, Secret("rt-3"), now, now + 300))
        assertEquals(SessionResult.Valid(id2), manager.bearerToken())
    }

    @Test
    fun aRefreshedTokenForAnotherSubjectIsNeverUsed() = runTest {
        val mallory = TestJwt.token(exp = now + 300, sub = "mallory")
        val endpoint = endpoint(success(mallory, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.LoginRequired(LoginReason.ID_TOKEN_REJECTED), manager.bearerToken())
        assertEquals(SessionResult.LoginRequired(LoginReason.NEEDS_REAUTHENTICATION), manager.bearerToken())
        assertNull(store.tokens?.idToken)
        assertEquals(1, endpoint.usedRefreshTokens.size)
    }

    @Test
    fun aRefreshedTokenForAnotherAudienceOrIssuerIsNeverUsed() = runTest {
        for (token in listOf(TestJwt.token(exp = now + 300, aud = listOf("other")), TestJwt.token(exp = now + 300, iss = "https://evil"))) {
            val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now - 1))
            assertEquals(
                SessionResult.LoginRequired(LoginReason.ID_TOKEN_REJECTED),
                manager(store, endpoint(success(token, "rt-2"))).bearerToken(),
            )
        }
    }

    @Test
    fun expiredTokenWithoutRefreshTokenNeedsLogin() = runTest {
        val store = FakeTokenStore(stored(id1, refreshToken = null, expiresAt = now - 1))
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_REFRESH_TOKEN), manager(store, endpoint()).bearerToken())
    }

    @Test
    fun unauthorizedTriggersOneRefreshForTheRejectedToken() = runTest {
        val endpoint = endpoint(success(id2, "rt-2"))
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.Valid(id2), manager.onUnauthorized(id1))
        // A second request that was also rejected with the old token gets the new one for free.
        assertEquals(SessionResult.Valid(id2), manager.onUnauthorized(id1))
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun unauthorizedForAFreshlyIssuedTokenIsNotRefreshed() = runTest {
        val endpoint = endpoint()
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600, obtainedAt = now - 10))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.RejectedByServer, manager.onUnauthorized(id1))
        assertTrue(endpoint.usedRefreshTokens.isEmpty())
    }

    @Test
    fun unauthorizedNeverHandsTheRejectedTokenOutAgain() = runTest {
        val endpoint = endpoint({ RefreshResult.TransientFailure(null) })
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        assertIs<SessionResult.Unavailable>(manager(store, endpoint).onUnauthorized(id1))
    }

    @Test
    fun logoutRevokesTheRefreshToken() = runTest {
        val revocation = FakeRevocation { RevocationResult.Revoked }
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        val manager = manager(store, endpoint(), revocation)

        assertEquals(LogoutResult.REVOKED, manager.logout())
        assertEquals(listOf("rt-1" to TokenTypeHint.REFRESH_TOKEN), revocation.revoked)
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), manager.bearerToken())
    }

    @Test
    fun logoutRemovesTheSessionEvenWhenRevocationFails() = runTest {
        val revocation = FakeRevocation { throw IllegalStateException("offline") }
        val store = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        assertEquals(LogoutResult.REVOCATION_FAILED, manager(store, endpoint(), revocation).logout())
        assertNull(store.tokens)

        val other = FakeTokenStore(stored(id1, "rt-1", expiresAt = now + 600))
        assertEquals(LogoutResult.REVOCATION_NOT_SUPPORTED, manager(other, endpoint()).logout())
        assertEquals(LogoutResult.NOTHING_TO_REVOKE, manager(FakeTokenStore(), endpoint(), revocation).logout())
    }

    @Test
    fun anImportedSessionNeverTouchesTheLoginSession() = runTest {
        val store = MapTokenStore()
        val registry = registry(store, endpoint())
        val imported = identity.imported("import-0123456789abcdef")
        registry.session(identity).storeLogin(TokenSet(id1, Secret("rt-login"), now, now + 600))
        registry.session(imported).storeLogin(TokenSet(id2, Secret("rt-imported"), now, now + 300))

        assertEquals(SessionResult.Valid(id1), registry.session(identity).bearerToken())
        assertEquals(SessionResult.Valid(id2), registry.session(imported).bearerToken())
    }

    @Test
    fun noPublicTypeLeaksATokenThroughToString() = runTest {
        val secret = "s3cr3t"
        val values = listOf(
            TokenSet(Secret(secret), Secret(secret), 0, 1, Secret(secret)),
            SessionResult.Valid(Secret(secret)),
            RefreshResult.Success(TokenResponse(Secret(secret), Secret(secret), Secret(secret), 1)),
            PkceChallenge(Secret(secret), "challenge"),
            CallbackResult.Success(Secret(secret), Secret(secret), "app:/cb"),
        )
        for (value in values) assertFalse(secret in value.toString(), value::class.simpleName)
    }

    private class MapTokenStore : TokenStore {
        val map = mutableMapOf<String, TokenSet>()

        override suspend fun load(identityKey: String): TokenSet? = map[identityKey]

        override suspend fun save(identityKey: String, tokens: TokenSet) {
            map[identityKey] = tokens
        }

        override suspend fun clear(identityKey: String) {
            map.remove(identityKey)
        }
    }
}
