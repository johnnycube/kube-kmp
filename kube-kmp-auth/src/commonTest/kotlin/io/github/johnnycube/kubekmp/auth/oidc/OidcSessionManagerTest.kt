package io.github.johnnycube.kubekmp.auth.oidc

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeTokenStore(initial: TokenSet? = null) : TokenStore {
    var tokens: TokenSet? = initial
    val saved = mutableListOf<TokenSet>()
    var clears = 0

    override suspend fun load(identityKey: String): TokenSet? = tokens

    override suspend fun save(identityKey: String, tokens: TokenSet) {
        this.tokens = tokens
        saved += tokens
    }

    override suspend fun clear(identityKey: String) {
        tokens = null
        clears++
    }
}

/** Answers from a script and records every refresh token it was given. */
private class FakeTokenEndpoint(private val answers: MutableList<RefreshResult>) : TokenEndpoint {
    val usedRefreshTokens = mutableListOf<String>()

    override suspend fun refresh(identity: OidcIdentity, refreshToken: String): RefreshResult {
        usedRefreshTokens += refreshToken
        // Suspend like a real network call, so waiting callers get a chance to race.
        yield()
        return answers.removeAt(0)
    }
}

class OidcSessionManagerTest {
    private val identity = OidcIdentity("https://idp.example", "kubernetes", setOf("openid", "offline_access"))
    private var now = 1_000L

    private fun manager(store: FakeTokenStore, endpoint: FakeTokenEndpoint) =
        OidcSessionManager(identity, store, endpoint, clock = { now })

    private fun endpoint(vararg answers: RefreshResult) = FakeTokenEndpoint(answers.toMutableList())

    @Test
    fun identityKeyIgnoresScopeOrder() {
        val other = OidcIdentity("https://idp.example", "kubernetes", setOf("offline_access", "openid"))
        assertEquals(identity.key, other.key)
    }

    @Test
    fun withoutStoredTokensALoginIsRequired() = runTest {
        val result = manager(FakeTokenStore(), endpoint()).bearerToken()
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), result)
    }

    @Test
    fun freshTokenIsReturnedWithoutRefresh() = runTest {
        val endpoint = endpoint()
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 600))
        assertEquals(SessionResult.Valid("id-1"), manager(store, endpoint).bearerToken())
        assertTrue(endpoint.usedRefreshTokens.isEmpty())
    }

    @Test
    fun refreshesProactivelyInsideTheSkewWindow() = runTest {
        val endpoint = endpoint(RefreshResult.Success("id-2", "rt-2", expiresInSeconds = 300))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 30))
        assertEquals(SessionResult.Valid("id-2"), manager(store, endpoint).bearerToken())
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
        assertEquals(TokenSet("id-2", "rt-2", expiresAtEpochSeconds = now + 300), store.tokens)
    }

    @Test
    fun concurrentCallersShareOneRefresh() = runTest {
        val endpoint = endpoint(RefreshResult.Success("id-2", "rt-2", expiresInSeconds = 300))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now - 1))
        val manager = manager(store, endpoint)

        val results = List(10) { async { manager.bearerToken() } }.awaitAll()

        assertTrue(results.all { it == SessionResult.Valid("id-2") })
        // The rotated refresh token rt-1 was sent exactly once.
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun keepsTheOldRefreshTokenWhenTheProviderDoesNotRotate() = runTest {
        val endpoint = endpoint(RefreshResult.Success("id-2", refreshToken = null, expiresInSeconds = 300))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now - 1))
        manager(store, endpoint).bearerToken()
        assertEquals("rt-1", store.tokens?.refreshToken)
    }

    @Test
    fun rejectedRefreshTokenEndsTheSessionOnce() = runTest {
        val endpoint = endpoint(RefreshResult.InvalidGrant("token revoked"))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now - 1))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.LoginRequired(LoginReason.REFRESH_REJECTED), manager.bearerToken())
        // The second call finds no session and does not contact the provider again.
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), manager.bearerToken())
        assertEquals(1, endpoint.usedRefreshTokens.size)
        assertEquals(1, store.clears)
    }

    @Test
    fun transientFailureInsideTheSkewWindowKeepsUsingTheOldToken() = runTest {
        val endpoint = endpoint(RefreshResult.TransientFailure(null))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 30))
        assertEquals(SessionResult.Valid("id-1"), manager(store, endpoint).bearerToken())
        assertEquals("rt-1", store.tokens?.refreshToken)
    }

    @Test
    fun transientFailureAfterExpiryIsUnavailableAndKeepsTheSession() = runTest {
        val endpoint = endpoint(RefreshResult.TransientFailure(null))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now - 1))
        assertTrue(manager(store, endpoint).bearerToken() is SessionResult.Unavailable)
        assertEquals("rt-1", store.tokens?.refreshToken)
        assertEquals(0, store.clears)
    }

    @Test
    fun refreshWithoutIdTokenStoresRotationAndAsksForReauthorization() = runTest {
        val endpoint = endpoint(RefreshResult.Success(idToken = null, refreshToken = "rt-2", expiresInSeconds = 300))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now - 1))
        val result = manager(store, endpoint).bearerToken()
        assertEquals(SessionResult.LoginRequired(LoginReason.MISSING_ID_TOKEN), result)
        assertEquals("rt-2", store.tokens?.refreshToken)
        assertNull(store.tokens?.idToken)
    }

    @Test
    fun expiredTokenWithoutRefreshTokenNeedsLogin() = runTest {
        val store = FakeTokenStore(TokenSet("id-1", refreshToken = null, expiresAtEpochSeconds = now - 1))
        val result = manager(store, endpoint()).bearerToken()
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_REFRESH_TOKEN), result)
    }

    @Test
    fun unauthorizedTriggersOneRefreshForTheRejectedToken() = runTest {
        val endpoint = endpoint(RefreshResult.Success("id-2", "rt-2", expiresInSeconds = 300))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 600))
        val manager = manager(store, endpoint)

        assertEquals(SessionResult.Valid("id-2"), manager.onUnauthorized("id-1"))
        // A second request that was also rejected with the old token gets the new one for free.
        assertEquals(SessionResult.Valid("id-2"), manager.onUnauthorized("id-1"))
        assertEquals(listOf("rt-1"), endpoint.usedRefreshTokens)
    }

    @Test
    fun unauthorizedNeverHandsTheRejectedTokenOutAgain() = runTest {
        val endpoint = endpoint(RefreshResult.TransientFailure(null))
        val store = FakeTokenStore(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 600))
        assertTrue(manager(store, endpoint).onUnauthorized("id-1") is SessionResult.Unavailable)
    }

    @Test
    fun loginAndLogoutUpdateTheStore() = runTest {
        val store = FakeTokenStore()
        val manager = manager(store, endpoint())
        manager.storeLogin(TokenSet("id-1", "rt-1", expiresAtEpochSeconds = now + 600))
        assertEquals(SessionResult.Valid("id-1"), manager.bearerToken())
        manager.logout()
        assertEquals(SessionResult.LoginRequired(LoginReason.NO_SESSION), manager.bearerToken())
    }
}

class AuthorizationRequestTest {
    @Test
    fun buildsCodeFlowUrlWithPkce() {
        val url = AuthorizationRequest.buildUrl(
            authorizationEndpoint = "https://idp.example/auth",
            identity = OidcIdentity("https://idp.example", "kube ctl", setOf("openid", "offline_access")),
            redirectUri = "http://localhost:8000",
            state = "s1",
            nonce = "n1",
            pkce = PkceChallenge("verifier", "challenge"),
        )
        assertEquals(
            "https://idp.example/auth?response_type=code&client_id=kube%20ctl" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A8000&scope=offline_access%20openid" +
                "&state=s1&nonce=n1&code_challenge=challenge&code_challenge_method=S256",
            url,
        )
    }

    @Test
    fun appendsToAnExistingQuery() {
        val url = AuthorizationRequest.buildUrl(
            authorizationEndpoint = "https://idp.example/auth?tenant=a",
            identity = OidcIdentity("https://idp.example", "c", setOf("openid")),
            redirectUri = "app:/cb",
            state = "s",
            nonce = "n",
            pkce = PkceChallenge("v", "c"),
        )
        assertTrue(url.startsWith("https://idp.example/auth?tenant=a&response_type=code"))
    }
}
