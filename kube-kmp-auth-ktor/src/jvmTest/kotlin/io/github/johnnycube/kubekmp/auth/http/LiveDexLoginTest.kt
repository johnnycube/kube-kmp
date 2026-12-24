package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenClaims
import io.github.johnnycube.kubekmp.auth.oidc.LogoutResult
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The real login against Dex: discovery over TLS with the provider's own CA, the authorization code flow with
 * PKCE through Dex's password form, the kubelogin loopback ports, the code exchange, a refresh, and logout.
 *
 * Runs when `KUBEKMP_IT_DEX_ISSUER` is set and is skipped otherwise. `kube-kmp-auth-ktor/dex/start-dex.sh` starts
 * a throwaway Dex and prints the variables:
 *
 * ```
 * source kube-kmp-auth-ktor/dex/.run/env && ./gradlew :kube-kmp-auth-ktor:jvmTest --tests '*LiveDexLoginTest*'
 * ```
 *
 * The "browser" is a plain HTTP client that follows Dex's redirects, submits the password form and finally
 * requests the loopback redirect, as a real browser would.
 */
class LiveDexLoginTest {
    private val issuer: String? = System.getenv("KUBEKMP_IT_DEX_ISSUER")
    private val clientId = System.getenv("KUBEKMP_IT_DEX_CLIENT_ID") ?: "kube-kmp-it"
    private val user = System.getenv("KUBEKMP_IT_DEX_USER") ?: "admin@example.com"
    private val password: String? = System.getenv("KUBEKMP_IT_DEX_PASSWORD")
    private val caFile: String? = System.getenv("KUBEKMP_IT_DEX_CA")

    @Test
    fun logsInRefreshesAndLogsOutAgainstDex(): Unit = runBlocking {
        assumeTrue("KUBEKMP_IT_DEX_ISSUER is not set", issuer != null)
        val issuer = issuer!!
        val password = assertNotNull(password, "KUBEKMP_IT_DEX_PASSWORD is required")
        val caPem = caFile?.let { File(it).readText() }
        val scope = CoroutineScope(SupervisorJob())
        val engines = EnginePool(OkHttpEngineFactory())
        try {
            val identity = OidcIdentity(issuer, clientId, setOf("email", "profile", "offline_access"))
            val trust = caPem?.let { TlsTrust.CustomCa(it) } ?: TlsTrust.SystemRoots
            val http = KtorOidcClient(engines, { OidcClientSettings(trust = trust) })
            val store = MemoryTokenStore()
            val clock = EpochClock { System.currentTimeMillis() / 1000 }
            val registry = OidcSessionRegistry(store, http, clock, scope, revocation = http)
            val flow = OidcLoginFlow(http, registry, PlatformCrypto.secureRandom, PlatformCrypto.sha256, clock)
            val browser = Browser(caPem)
            var page: Deferred<Int>? = null

            val result = flow.login(identity, LoopbackRedirectReceiver.factory(LoopbackPort.KUBELOGIN)) { url ->
                page = scope.async(Dispatchers.IO) { browser.login(url, user, password) }
            }

            val success = assertIs<LoginResult.Success>(result, "login result")
            assertEquals(200, page!!.await())
            assertEquals(user, success.loggedIn.email)
            assertTrue(success.loggedIn.subject.isNotEmpty())
            val stored = assertNotNull(store.tokens[identity.key])
            val refreshToken = assertNotNull(stored.refreshToken, "Dex issues a refresh token for offline_access")

            val refreshed = assertIs<RefreshResult.Success>(http.refresh(identity, refreshToken))
            val before = assertNotNull(IdTokenClaims.decode(stored.idToken!!))
            val after = assertNotNull(IdTokenClaims.decode(assertNotNull(refreshed.tokens.idToken)))
            assertTrue(after.sameIdentityAs(before))
            // Dex rotates refresh tokens; keep the newest for the logout.
            val rotated = refreshed.tokens.refreshToken
            store.tokens[identity.key] = TokenSet(
                idToken = stored.idToken,
                refreshToken = rotated ?: refreshToken,
                obtainedAtEpochSeconds = stored.obtainedAtEpochSeconds,
                expiresAtEpochSeconds = stored.expiresAtEpochSeconds,
                accessToken = stored.accessToken,
            )
            val logout = registry.session(identity).logout()
            val revocable = http.discover(identity).revocationEndpoint != null
            val expected = if (revocable) LogoutResult.REVOKED else LogoutResult.REVOCATION_NOT_SUPPORTED
            assertEquals(expected, logout)
        } finally {
            scope.cancel()
            engines.close()
        }
    }

    /** Just enough browser for Dex's local password login: redirects, cookies, one form. */
    private class Browser(caPem: String?) {
        private val client: HttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .cookieHandler(CookieManager())
            .apply { if (caPem != null) sslContext(sslContextFor(caPem)) }
            .build()

        /** Returns the status of the loopback page. */
        fun login(authorizationUrl: String, user: String, password: String): Int {
            var request = HttpRequest.newBuilder(URI(authorizationUrl)).GET().build()
            repeat(MAX_STEPS) {
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                val current = response.uri()
                when {
                    response.statusCode() in 300..399 -> {
                        val location = current.resolve(response.headers().firstValue("Location").orElseThrow())
                        request = HttpRequest.newBuilder(location).GET().build()
                        if (location.scheme == "http" && location.host == "localhost") {
                            // The loopback redirect: what the browser shows is our static page.
                            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
                        }
                    }
                    response.statusCode() == 200 && "name=\"password\"" in response.body() -> {
                        val action = Regex("""<form[^>]*action="([^"]*)"""").find(response.body())?.groupValues?.get(1)
                            ?.replace("&amp;", "&")
                        val target = if (action.isNullOrEmpty()) current else current.resolve(action)
                        val form = "login=" + URLEncoder.encode(user, Charsets.UTF_8) +
                            "&password=" + URLEncoder.encode(password, Charsets.UTF_8)
                        request = HttpRequest.newBuilder(target)
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString(form))
                            .build()
                    }
                    else -> fail("Unexpected Dex page: ${response.statusCode()} at ${current.path}")
                }
            }
            fail("Dex did not redirect to the loopback within $MAX_STEPS steps")
        }

        private companion object {
            const val MAX_STEPS = 10

            fun sslContextFor(pem: String): SSLContext {
                val certificates = CertificateFactory.getInstance("X.509").generateCertificates(pem.byteInputStream())
                val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    certificates.forEachIndexed { index, certificate -> setCertificateEntry("ca-$index", certificate) }
                }
                val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
                return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
            }
        }
    }
}
