package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenProblem
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.SessionResult
import io.github.johnnycube.kubekmp.core.Secret
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The login sequence against a fake provider, with a receiver that stands in for the browser: it answers the
 * authorization URL the flow opened with a redirect built from it.
 */
class OidcLoginFlowTest {
    private val now = 1_700_000_000L
    private val clock = EpochClock { now }
    private val store = MemoryTokenStore()

    /** The browser: given the authorization URL, produces the redirect the provider would send. */
    private class FakeBrowserReceiver(private val redirect: (authorizationUrl: Url) -> String) : RedirectReceiver {
        val authorizationUrl = CompletableDeferred<String>()
        var closed = false

        override val redirectUri: String = "http://localhost:8000"

        override suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult =
            validate(redirect(Url(authorizationUrl.await())))

        override fun close() {
            closed = true
        }
    }

    private class Setup(val idp: FakeIdp, val flow: OidcLoginFlow, val registry: OidcSessionRegistry)

    private fun TestScope.setup(): Setup {
        val idp = FakeIdp(StandardTestDispatcher(testScheduler))
        val registry = OidcSessionRegistry(store, { _, _ -> RefreshResult.TransientFailure(null) }, clock, backgroundScope)
        return Setup(idp, OidcLoginFlow(idp.client(), registry, CountingRandom(), FakeSha256, clock), registry)
    }

    private suspend fun Setup.login(receiver: FakeBrowserReceiver): LoginResult =
        flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) })

    private fun redirectWith(code: String = "the-code", state: (Url) -> String? = { it.parameters["state"] }) = { url: Url ->
        val stateValue = state(url)
        "http://localhost:8000?code=$code" + (stateValue?.let { "&state=$it" } ?: "")
    }

    @Test
    fun aCompleteLoginStoresTheValidatedTokensAndReportsWhoLoggedIn() = runTest {
        val setup = setup()
        var nonce: String? = null
        val receiver = FakeBrowserReceiver { url ->
            nonce = url.parameters["nonce"]
            redirectWith()(url)
        }
        setup.idp.reply {
            json(FakeIdp.tokenResponse(TestJwt.token(exp = now + 600, nonce = nonce, email = "alice@example.com"), "refresh-1", 600))
        }
        val result = assertIs<LoginResult.Success>(setup.login(receiver))
        assertEquals("alice", result.loggedIn.subject)
        assertEquals(ISSUER, result.loggedIn.issuer)
        assertEquals("alice@example.com", result.loggedIn.displayName)
        assertTrue(receiver.closed)

        val authorization = Url(receiver.authorizationUrl.await())
        assertEquals("$ISSUER/auth", authorization.toString().substringBefore('?'))
        assertEquals("http://localhost:8000", authorization.parameters["redirect_uri"])
        assertEquals("S256", authorization.parameters["code_challenge_method"])
        val exchange = setup.idp.seen.last().form
        assertEquals("the-code", exchange["code"])
        assertEquals("http://localhost:8000", exchange["redirect_uri"])
        assertEquals(43, exchange["code_verifier"]?.length)

        assertEquals(Secret("refresh-1"), store.tokens[IDENTITY.key]?.refreshToken)
        assertIs<SessionResult.Valid>(setup.registry.session(IDENTITY).bearerToken())
    }

    @Test
    fun aForgedStateIsRejectedBeforeAnyCodeIsExchanged() = runTest {
        val setup = setup()
        val result = setup.login(FakeBrowserReceiver(redirectWith(state = { "forged" })))
        assertEquals(LoginResult.CallbackRejected(CallbackProblem.STATE_MISMATCH), result)
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun providerErrorsComeBackSanitized() = runTest {
        val setup = setup()
        val receiver = FakeBrowserReceiver { url ->
            "http://localhost:8000?error=access_denied&error_description=No%E2%80%AE&state=${url.parameters["state"]}"
        }
        assertEquals(LoginResult.ProviderError("access_denied", "No�"), setup.login(receiver))
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun anIdTokenForAnotherLoginRequestIsNotStored() = runTest {
        val setup = setup()
        setup.idp.reply { json(FakeIdp.tokenResponse(TestJwt.token(exp = now + 600, nonce = "replayed"), "refresh-1", 600)) }
        val result = setup.login(FakeBrowserReceiver(redirectWith()))
        assertEquals(LoginResult.IdTokenRejected(IdTokenProblem.NONCE_MISMATCH), result)
        assertNull(store.tokens[IDENTITY.key])
    }

    @Test
    fun aResponseWithoutIdTokenIsNotStored() = runTest {
        val setup = setup()
        setup.idp.tokens(idToken = null)
        assertEquals(LoginResult.IdTokenRejected(IdTokenProblem.MALFORMED), setup.login(FakeBrowserReceiver(redirectWith())))
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun aRefusedCodeIsAnOAuthError() = runTest {
        val setup = setup()
        setup.idp.oauthError("invalid_grant", "code already used")
        val receiver = FakeBrowserReceiver(redirectWith())
        val error = assertFailsWith<OidcHttpException> { setup.login(receiver) }
        assertEquals(OidcOperation.CODE_EXCHANGE, error.operation)
        assertEquals("invalid_grant", error.oauthError)
        assertTrue(receiver.closed)
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun theCodeIsExchangedOnlyAfterBeforeExchangeReturns() = runTest {
        val setup = setup()
        var nonce: String? = null
        val receiver = FakeBrowserReceiver { url ->
            nonce = url.parameters["nonce"]
            redirectWith()(url)
        }
        setup.idp.reply { json(FakeIdp.tokenResponse(TestJwt.token(exp = now + 600, nonce = nonce), "refresh-1", 600)) }
        val back = CompletableDeferred<Unit>()
        var receiverClosedBefore = false
        val login = async {
            setup.flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) }) {
                receiverClosedBefore = receiver.closed
                back.await()
            }
        }
        advanceUntilIdle()
        // The callback is in and validated, the listener closed, and the provider has seen discovery only.
        assertTrue(receiverClosedBefore)
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        assertTrue(store.tokens.isEmpty())

        back.complete(Unit)
        assertIs<LoginResult.Success>(login.await())
        assertEquals(listOf("GET", "POST"), setup.idp.seen.map { it.method })
        assertEquals(Secret("refresh-1"), store.tokens[IDENTITY.key]?.refreshToken)
    }

    @Test
    fun aFailingBeforeExchangeEndsTheLoginWithoutExchangingTheCode() = runTest {
        val setup = setup()
        val receiver = FakeBrowserReceiver(redirectWith())
        assertFailsWith<IllegalStateException> {
            setup.flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) }) {
                error("the app did not come back")
            }
        }
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        assertTrue(receiver.closed)
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun aLoginCancelledWhileBeforeExchangeWaitsExchangesNothing() = runTest {
        val setup = setup()
        val receiver = FakeBrowserReceiver(redirectWith())
        val login = async {
            setup.flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) }) { awaitCancellation() }
        }
        advanceUntilIdle()
        login.cancel()
        advanceUntilIdle()
        assertTrue(login.isCancelled)
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method }, "no token request after a cancel")
        assertTrue(receiver.closed)
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun aBeforeExchangeThatSwallowsTheCancellationStillExchangesNothing() = runTest {
        val setup = setup()
        val receiver = FakeBrowserReceiver(redirectWith())
        setup.idp.reply { json(FakeIdp.tokenResponse(TestJwt.token(exp = now + 600), "refresh-1", 600)) }
        val login = async {
            setup.flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) }) {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    // A careless caller that returns normally from a cancelled wait.
                }
            }
        }
        advanceUntilIdle()
        login.cancel()
        advanceUntilIdle()
        assertTrue(login.isCancelled)
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method }, "a cancelled login never sends the code")
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun beforeExchangeDoesNotRunForARejectedCallback() = runTest {
        val setup = setup()
        val receiver = FakeBrowserReceiver(redirectWith(state = { "forged" }))
        var ran = false
        val result = setup.flow.login(IDENTITY, { receiver }, { url -> receiver.authorizationUrl.complete(url) }) { ran = true }
        assertEquals(LoginResult.CallbackRejected(CallbackProblem.STATE_MISMATCH), result)
        assertFalse(ran)
    }
}
