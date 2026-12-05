package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.SessionResult
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The whole login on the JVM: fake provider on MockEngine, the real loopback receiver, and a simulated browser
 * that follows the provider's redirect to `http://localhost:<port>` with an ordinary HTTP client.
 */
class LoopbackLoginFlowTest {
    private val scope = CoroutineScope(SupervisorJob())
    private val clock = EpochClock { System.currentTimeMillis() / 1000 }
    private val store = MemoryTokenStore()

    @AfterTest
    fun stop() {
        scope.cancel()
    }

    /** What the browser does after the user logged in at the provider: GET the redirect URI with code and state. */
    private fun browser(authorizationUrl: String, issued: MutableMap<String, String>): Deferred<Int> = scope.async(Dispatchers.IO) {
        val url = Url(authorizationUrl)
        val code = "code-" + issued.size
        issued[code] = url.parameters["nonce"]!!
        val iss = URLEncoder.encode(ISSUER, Charsets.UTF_8)
        val redirect = "${url.parameters["redirect_uri"]}?code=$code&state=${url.parameters["state"]}&iss=$iss"
        val connection = URI(redirect).toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun aUserLogsInThroughTheSystemBrowserAndTheLoopback(): Unit = runBlocking {
        val idp = FakeIdp()
        idp.document = FakeIdp.discoveryDocument(extra = ""","authorization_response_iss_parameter_supported":true""")
        val issued = ConcurrentHashMap<String, String>()
        idp.reply {
            val code = idp.seen.last().form.getValue("code")
            val idToken = TestJwt.token(exp = clock.nowEpochSeconds() + 600, nonce = issued.getValue(code), email = "alice@example.com")
            json(FakeIdp.tokenResponse(idToken, "refresh-1", 600))
        }
        val registry = OidcSessionRegistry(store, { _, _ -> RefreshResult.TransientFailure(null) }, clock, scope)
        val flow = OidcLoginFlow(idp.client(), registry, PlatformCrypto.secureRandom, PlatformCrypto.sha256, clock)
        var page: Deferred<Int>? = null

        val result = flow.login(
            IDENTITY,
            LoopbackRedirectReceiver.factory(listOf(LoopbackPort.Ephemeral)),
            openBrowser = { url -> page = browser(url, issued) },
        )

        val success = assertIs<LoginResult.Success>(result)
        assertEquals("alice@example.com", success.loggedIn.email)
        assertEquals(200, page!!.await())
        val exchange = idp.seen.last().form
        assertTrue(exchange.getValue("redirect_uri").startsWith("http://localhost:"))
        assertEquals(Secret("refresh-1"), store.tokens[IDENTITY.key]?.refreshToken)
        assertIs<SessionResult.Valid>(registry.session(IDENTITY).bearerToken())
    }
}
