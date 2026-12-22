package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.core.Secret
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The app link redirect: the whole login with a fake provider, the platform's link handler played by [AppLinkRedirects.deliver],
 * and every way an untrusted URL can arrive.
 */
class AppLinkRedirectsTest {
    private val now = 1_700_000_000L
    private val clock = EpochClock { now }
    private val store = MemoryTokenStore()

    private class Setup(val idp: FakeIdp, val flow: OidcLoginFlow, val redirects: AppLinkRedirects) {
        /** The authorization URLs the logins opened, in order. */
        val opened = ArrayList<CompletableDeferred<Url>>()

        suspend fun login(): LoginResult {
            val url = CompletableDeferred<Url>().also { opened += it }
            return flow.login(IDENTITY, redirects, { url.complete(Url(it)) })
        }
    }

    private fun TestScope.setup(redirects: AppLinkRedirects = AppLinkRedirects(CALLBACK)): Setup {
        val idp = FakeIdp(StandardTestDispatcher(testScheduler))
        val registry = OidcSessionRegistry(store, { _, _ -> RefreshResult.TransientFailure(null) }, clock, backgroundScope)
        return Setup(idp, OidcLoginFlow(idp.client(), registry, CountingRandom(), FakeSha256, clock), redirects)
    }

    private fun callback(state: String?, code: String = "the-code", base: String = CALLBACK, extra: String = ""): String =
        "$base?code=$code" + (state?.let { "&state=$it" } ?: "") + extra

    private fun Setup.answerWithTokens(authorization: () -> Url) {
        idp.reply {
            json(FakeIdp.tokenResponse(TestJwt.token(exp = now + 600, nonce = authorization().parameters["nonce"]), "refresh-1", 600))
        }
    }

    @Test
    fun aLoginThroughTheAppLinkSendsTheHttpsRedirectAndStoresTheTokens() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val authorization = setup.opened.single().await()
        assertEquals(CALLBACK, authorization.parameters["redirect_uri"])
        assertTrue(setup.redirects.hasWaitingLogin)
        setup.answerWithTokens { authorization }

        assertTrue(setup.redirects.deliver(callback(authorization.parameters["state"])))
        assertIs<LoginResult.Success>(login.await())
        assertEquals(CALLBACK, setup.idp.seen.last().form["redirect_uri"])
        assertEquals(Secret("refresh-1"), store.tokens[IDENTITY.key]?.refreshToken)
        assertFalse(setup.redirects.hasWaitingLogin, "the receiver is gone once the login has its callback")
    }

    @Test
    fun aForgedStateDoesNotEndTheLoginAndIsNeverExchanged() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val authorization = setup.opened.single().await()

        // False: the app must not come to the front for it, which would close the browser tab the user signs in with.
        assertFalse(setup.redirects.deliver(callback("forged", code = "attacker-code")))
        assertFalse(setup.redirects.deliver(callback(null, code = "attacker-code")))
        runCurrent()
        assertTrue(login.isActive, "a callback of another login cannot complete this one, so it does not end it")
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })

        setup.answerWithTokens { authorization }
        assertTrue(setup.redirects.deliver(callback(authorization.parameters["state"])))
        assertIs<LoginResult.Success>(login.await())
        assertEquals("the-code", setup.idp.seen.last().form["code"])
    }

    /**
     * Anyone can send the link with any query. Without the login's one `state` it must neither end the login nor count
     * as taken, however malformed (security review of the OIDC login, findings 1 and 2).
     */
    @Test
    fun aMalformedForgedCallbackDoesNotEndTheLoginAndIsNotTaken() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val authorization = setup.opened.single().await()
        val state = authorization.parameters["state"]
        for (query in listOf("a=1&a=2", "x=%ZZ", "code=a&code=b", "code=c&state=$state&state=$state", "code=c&state=%ZZ", "")) {
            assertFalse(setup.redirects.deliver("$CALLBACK?$query"), query)
            runCurrent()
            assertTrue(login.isActive, query)
        }
        assertFalse(setup.redirects.deliver(CALLBACK))
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })

        setup.answerWithTokens { authorization }
        assertTrue(setup.redirects.deliver(callback(state)))
        assertIs<LoginResult.Success>(login.await())
    }

    /** With the right state the URL is the login's answer, also when it then fails a check: the app shows the failure. */
    @Test
    fun aCallbackWithTheRightStateThatFailsLaterIsTaken() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val state = setup.opened.single().await().parameters["state"]
        assertTrue(setup.redirects.deliver("$CALLBACK?code=a&code=b&state=$state"))
        assertEquals(LoginResult.CallbackRejected(CallbackProblem.MALFORMED), login.await())
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
    }

    @Test
    fun onlyForgedCallbacksEndInTheTimeoutWithNothingExchanged() = runTest {
        val setup = setup(AppLinkRedirects(CALLBACK, timeout = 30.seconds))
        val login = async { runCatching { setup.login() } }
        runCurrent()
        setup.redirects.deliver(callback("forged"))
        advanceTimeBy(31.seconds)
        assertIs<RedirectTimeoutException>(login.await().exceptionOrNull())
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        assertTrue(store.tokens.isEmpty())
        assertFalse(setup.redirects.hasWaitingLogin)
    }

    @Test
    fun anotherIssuerInTheCallbackIsRejectedAsForLoopback() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val state = setup.opened.single().await().parameters["state"]
        assertTrue(setup.redirects.deliver(callback(state, extra = "&iss=https%3A%2F%2Fevil.example")))
        assertEquals(LoginResult.CallbackRejected(CallbackProblem.ISSUER_MISMATCH), login.await())
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun theIssuerParameterIsRequiredWhenTheProviderPromisesIt() = runTest {
        val setup = setup()
        setup.idp.document = FakeIdp.discoveryDocument(extra = ""","authorization_response_iss_parameter_supported":true""")
        val login = async { setup.login() }
        runCurrent()
        setup.redirects.deliver(callback(setup.opened.single().await().parameters["state"]))
        assertEquals(LoginResult.CallbackRejected(CallbackProblem.ISSUER_MISSING), login.await())
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun aUrlAtAnotherAddressReachesNoLogin() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val state = setup.opened.single().await().parameters["state"]
        val elsewhere = listOf(
            "https://evil.example/oidc/callback",
            "https://app.example.com/oidc/callback/",
            "https://app.example.com/oidc/callbackx",
            "https://app.example.com/oidc",
            "http://app.example.com/oidc/callback",
            "https://app.example.com:8443/oidc/callback",
            "https://APP.example.com/oidc/callback",
            "https://user@app.example.com/oidc/callback",
            "intent://app.example.com/oidc/callback",
        )
        for (base in elsewhere) assertFalse(setup.redirects.deliver(callback(state, base = base)), base)
        assertFalse(setup.redirects.deliver(""))
        assertFalse(setup.redirects.deliver(callback(state) + "&x=" + "a".repeat(AppLinkRedirects.MAX_CALLBACK_LENGTH)), "too long")
        assertFalse(setup.redirects.deliver(callback(state) + "&x=é"), "not ASCII")
        assertFalse(setup.redirects.deliver(callback(state) + "&x=a b"), "a space")
        runCurrent()
        assertTrue(login.isActive)
        assertEquals(listOf("GET"), setup.idp.seen.map { it.method })
        login.cancel()
    }

    @Test
    fun aCallbackWithoutAWaitingLoginIsDropped() = runTest {
        val redirects = AppLinkRedirects(CALLBACK)
        assertFalse(redirects.hasWaitingLogin)
        assertFalse(redirects.deliver(callback("any")))
    }

    @Test
    fun aCallbackAfterTheLoginEndedIsDropped() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        val authorization = setup.opened.single().await()
        setup.answerWithTokens { authorization }
        val answer = callback(authorization.parameters["state"])
        setup.redirects.deliver(answer)
        assertIs<LoginResult.Success>(login.await())
        assertFalse(setup.redirects.deliver(answer), "a replay finds no login")
    }

    @Test
    fun aCancelledLoginStopsWaiting() = runTest {
        val setup = setup()
        val login = async { setup.login() }
        runCurrent()
        assertTrue(setup.redirects.hasWaitingLogin)
        login.cancel()
        runCurrent()
        assertFalse(setup.redirects.hasWaitingLogin)
        assertFalse(setup.redirects.deliver(callback(setup.opened.single().await().parameters["state"])))
        assertTrue(store.tokens.isEmpty())
    }

    @Test
    fun overlappingLoginsEachTakeTheirOwnCallback() = runTest {
        val setup = setup()
        val first = async { setup.login() }
        val second = async { setup.login() }
        runCurrent()
        val (firstUrl, secondUrl) = setup.opened.map { it.await() }
        assertTrue(firstUrl.parameters["state"] != secondUrl.parameters["state"])

        setup.answerWithTokens { secondUrl }
        assertTrue(setup.redirects.deliver(callback(secondUrl.parameters["state"], code = "second-code")))
        assertIs<LoginResult.Success>(second.await())
        assertEquals("second-code", setup.idp.seen.last().form["code"])
        assertTrue(first.isActive, "the first login ignored the second one's callback")

        setup.answerWithTokens { firstUrl }
        setup.redirects.deliver(callback(firstUrl.parameters["state"], code = "first-code"))
        assertIs<LoginResult.Success>(first.await())
        assertEquals("first-code", setup.idp.seen.last().form["code"])
    }

    /**
     * Before a login waits it cannot check a URL, so it keeps a few (a provider that answers at once) and drops the
     * rest; none counts as taken. Once it waits, it checks each URL at once and keeps none.
     */
    @Test
    fun aFloodOfCallbacksIsBoundedPerLogin() = runTest {
        val redirects = AppLinkRedirects(CALLBACK)
        val receiver = redirects.open()
        assertEquals(0, (1..100).count { redirects.deliver(callback("forged-$it")) })

        val validated = ArrayList<String>()
        val waiting = async {
            runCatching {
                receiver.awaitCallback {
                    validated += it
                    CallbackResult.Rejected(CallbackProblem.STATE_MISMATCH)
                }
            }
        }
        runCurrent()
        assertEquals((1..AppLinkRedirects.MAX_EARLY_CALLBACKS).map { callback("forged-$it") }, validated)
        assertEquals(0, (1..100).count { redirects.deliver(callback("late-$it")) })
        assertEquals(AppLinkRedirects.MAX_EARLY_CALLBACKS + 100, validated.size, "checked at once, each")
        receiver.close()
        runCurrent()
        assertTrue(waiting.await().isFailure)
    }

    /** A provider that answers before the login waits (single sign-on) still completes it. */
    @Test
    fun anAnswerBeforeTheLoginWaitsIsCheckedOnceItDoes() = runTest {
        val redirects = AppLinkRedirects(CALLBACK)
        val receiver = redirects.open()
        val answer = callback("right")
        assertFalse(redirects.deliver(answer), "not checked yet")
        val result = receiver.awaitCallback { if (it == answer) CallbackResult.Rejected(CallbackProblem.EXPIRED) else error(it) }
        assertEquals(CallbackResult.Rejected(CallbackProblem.EXPIRED), result)
        assertFalse(redirects.hasWaitingLogin)
    }

    @Test
    fun theRedirectUriMustBeACanonicalHttpsUrlWithoutQuery() {
        AppLinkRedirects("https://app.example.com/oidc/callback")
        AppLinkRedirects("https://app.example.com:8443/cb")
        for (uri in listOf(
            "http://app.example.com/oidc/callback",
            "http://localhost:8000",
            "com.example.app:/callback",
            "https://app.example.com/oidc/callback?x=1",
            "https://app.example.com/oidc/callback#x",
            "https://user@app.example.com/oidc/callback",
            "https://APP.example.com/oidc/callback",
            "https://app.example.com:443/oidc/callback",
            "https://app.example.com/oidc/../callback",
            "https://app.example.com/oidc callback",
            "",
        )) {
            assertFailsWith<IllegalArgumentException>(uri) { AppLinkRedirects(uri) }
        }
        assertFailsWith<IllegalArgumentException> { AppLinkRedirects(CALLBACK, timeout = 0.minutes) }
    }

    @Test
    fun awaitCallbackMayBeCalledOnce() = runTest {
        val redirects = AppLinkRedirects(CALLBACK)
        val receiver = redirects.open()
        assertEquals(CALLBACK, receiver.redirectUri)
        redirects.deliver(callback("x"))
        receiver.awaitCallback { CallbackResult.Rejected(CallbackProblem.EXPIRED) }
        assertFailsWith<IllegalStateException> { receiver.awaitCallback { CallbackResult.Rejected(CallbackProblem.EXPIRED) } }
        receiver.close()
    }

    private companion object {
        const val CALLBACK = "https://app.example.com/oidc/callback"
    }
}
