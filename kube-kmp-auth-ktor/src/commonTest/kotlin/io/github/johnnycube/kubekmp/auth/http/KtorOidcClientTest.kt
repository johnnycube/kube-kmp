package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadataProblem
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.RevocationResult
import io.github.johnnycube.kubekmp.auth.oidc.TokenTypeHint
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondRedirect
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val REFRESH_TOKEN = "refresh-very-secret"
private const val CA_PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"

/** Discovery, code exchange, refresh, revocation and error mapping of [KtorOidcClient] against a fake provider. */
class KtorOidcClientTest {
    private fun TestScope.idp() = FakeIdp(StandardTestDispatcher(testScheduler))

    private val callback = CallbackResult.Success(Secret("the-code"), Secret("v".repeat(43)), "http://localhost:8000")

    @Test
    fun discoveryFetchesTheWellKnownDocumentOnceAndCachesIt() = runTest {
        val idp = idp()
        val client = idp.client()
        val metadata = client.discover(IDENTITY)
        assertEquals("$ISSUER/token", metadata.tokenEndpoint)
        assertEquals("$ISSUER/auth", metadata.authorizationEndpoint)
        client.discover(IDENTITY)
        val request = idp.seen.single()
        assertEquals("GET", request.method)
        assertEquals("https://idp.example/dex/.well-known/openid-configuration", request.url.toString())
        assertEquals("application/json", request.headers["Accept"])
        client.forgetMetadata(IDENTITY)
        client.discover(IDENTITY)
        assertEquals(2, idp.seen.size)
    }

    /** Two spellings of an issuer share the identity key, but the document names one of them exactly. */
    @Test
    fun aCachedDocumentDoesNotAnswerForAnotherSpellingOfTheIssuer() = runTest {
        val idp = idp()
        val client = idp.client()
        client.discover(IDENTITY)
        val other = OidcIdentity("https://IDP.example:443/dex", CLIENT_ID, IDENTITY.scopes)
        assertEquals(IDENTITY.key, other.key)
        val mismatch = assertFailsWith<OidcHttpException> { client.discover(other) }
        assertEquals(ProviderMetadataProblem.ISSUER_MISMATCH, mismatch.metadataProblem)
        assertEquals(2, idp.seen.size)
    }

    @Test
    fun discoveryRejectsAnotherIssuerAndInsecureEndpoints() = runTest {
        val idp = idp()
        idp.document = FakeIdp.discoveryDocument(issuer = "https://evil.example/dex")
        val mismatch = assertFailsWith<OidcHttpException> { idp.client().discover(IDENTITY) }
        assertEquals(OidcHttpProblem.METADATA_REJECTED, mismatch.problem)
        assertEquals(ProviderMetadataProblem.ISSUER_MISMATCH, mismatch.metadataProblem)

        idp.document = FakeIdp.discoveryDocument(extra = ""","revocation_endpoint":"http://idp.example/revoke"""")
        val insecure = assertFailsWith<OidcHttpException> { idp.client().discover(IDENTITY) }
        assertEquals(ProviderMetadataProblem.INSECURE_ENDPOINT, insecure.metadataProblem)
    }

    @Test
    fun discoveryFailuresAreTyped() = runTest {
        val idp = idp().discoveryJson("{}", status = 404).discoveryJson("not json").discoveryJson("[1]")
        val client = idp.client()
        val notFound = assertFailsWith<OidcHttpException> { client.discover(IDENTITY) }
        assertEquals(OidcHttpProblem.HTTP_STATUS, notFound.problem)
        assertEquals(404, notFound.status)
        assertEquals(OidcOperation.DISCOVERY, notFound.operation)
        assertEquals(OidcHttpProblem.MALFORMED_RESPONSE, assertFailsWith<OidcHttpException> { client.discover(IDENTITY) }.problem)
        assertEquals(OidcHttpProblem.MALFORMED_RESPONSE, assertFailsWith<OidcHttpException> { client.discover(IDENTITY) }.problem)
    }

    @Test
    fun redirectsAreNeverFollowed() = runTest {
        val idp = idp().discovery { respondRedirect("https://evil.example/collect") }
        val error = assertFailsWith<OidcHttpException> { idp.client().discover(IDENTITY) }
        assertEquals(OidcHttpProblem.REDIRECT_REFUSED, error.problem)
        assertEquals(307, error.status)
        assertEquals(1, idp.seen.size)
        assertTrue(idp.seen.none { it.url.host == "evil.example" })
    }

    @Test
    fun aRedirectFromTheTokenEndpointIsATransientRefreshFailureAndTheTokenGoesNowhereElse() = runTest {
        val idp = idp()
        val client = idp.client()
        client.discover(IDENTITY)
        idp.reply { respondRedirect("https://evil.example/token") }
        val result = client.refresh(IDENTITY, Secret(REFRESH_TOKEN))
        val cause = assertIs<OidcHttpException>(assertIs<RefreshResult.TransientFailure>(result).cause)
        assertEquals(OidcHttpProblem.REDIRECT_REFUSED, cause.problem)
        assertEquals(listOf("idp.example"), idp.seen.map { it.url.host }.distinct())
    }

    @Test
    fun bodiesAreBounded() = runTest {
        val config = OidcHttpConfig(maxBodyBytes = 1024)
        val declared = idp().discoveryJson("x".repeat(2048))
        val tooLarge = assertFailsWith<OidcHttpException> { declared.client(config = config).discover(IDENTITY) }
        assertEquals(OidcHttpProblem.RESPONSE_TOO_LARGE, tooLarge.problem)

        // Streamed without a length: the limit applies while reading.
        val streamed = idp().discovery {
            respond(ByteReadChannel("y".repeat(4096)), HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        val streamedTooLarge = assertFailsWith<OidcHttpException> { streamed.client(config = config).discover(IDENTITY) }
        assertEquals(OidcHttpProblem.RESPONSE_TOO_LARGE, streamedTooLarge.problem)
    }

    @Test
    fun aPublicClientSendsTheCodeVerifierRedirectUriAndClientIdInTheBody() = runTest {
        val idToken = TestJwt.token(exp = 2_000_000_000)
        val idp = idp()
        val client = idp.client()
        val metadata = client.discover(IDENTITY)
        idp.tokens(idToken, refreshToken = "refresh-1", expiresIn = 300)
        val response = client.exchangeCode(IDENTITY, metadata, callback)
        assertEquals(idToken, response.idToken)
        assertEquals(Secret("refresh-1"), response.refreshToken)
        assertEquals(Secret("access-1"), response.accessToken)
        assertEquals(300, response.expiresInSeconds)
        val request = idp.seen.last()
        assertEquals("POST", request.method)
        assertEquals("$ISSUER/token", request.url.toString())
        assertEquals("application/x-www-form-urlencoded", request.contentType?.substringBefore(';'))
        assertEquals(
            mapOf(
                "grant_type" to "authorization_code",
                "code" to "the-code",
                "redirect_uri" to "http://localhost:8000",
                "code_verifier" to "v".repeat(43),
                "client_id" to CLIENT_ID,
            ),
            request.form,
        )
        assertNull(request.headers["Authorization"])
    }

    @Test
    fun aConfidentialClientUsesBasicByDefaultAndPostWhenThatIsAllTheProviderOffers() = runTest {
        val secret = OidcClientSettingsProvider { OidcClientSettings(clientSecret = Secret("s3cret value")) }
        val idp = idp()
        val client = idp.client(settings = secret)
        idp.tokens(TestJwt.token(exp = 2_000_000_000))
        client.refresh(IDENTITY, Secret(REFRESH_TOKEN))
        val basic = idp.seen.last()
        val expected = "Basic " + Base64.Default.encode("kubernetes:s3cret+value".encodeToByteArray())
        assertEquals(expected, basic.headers["Authorization"])
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to REFRESH_TOKEN), basic.form)

        val postOnly = idp()
        postOnly.document = FakeIdp.discoveryDocument(extra = ""","token_endpoint_auth_methods_supported":["client_secret_post"]""")
        postOnly.tokens(TestJwt.token(exp = 2_000_000_000))
        postOnly.client(settings = secret).refresh(IDENTITY, Secret(REFRESH_TOKEN))
        val post = postOnly.seen.last()
        assertNull(post.headers["Authorization"])
        assertEquals("s3cret value", post.form["client_secret"])
        assertEquals(CLIENT_ID, post.form["client_id"])
    }

    @Test
    fun refreshParsesTheResponseAndAcceptsExpiresInAsAString() = runTest {
        val idToken = TestJwt.token(exp = 2_000_000_000)
        val idp = idp().json("""{"id_token":"${idToken.reveal()}","expires_in":"120","token_type":"Bearer"}""")
        val result = assertIs<RefreshResult.Success>(idp.client().refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        assertEquals(idToken, result.tokens.idToken)
        assertNull(result.tokens.refreshToken)
        assertEquals(120, result.tokens.expiresInSeconds)
    }

    @Test
    fun onlyInvalidGrantEndsTheSession() = runTest {
        val idp = idp()
            .oauthError("invalid_grant", "Refresh token is invalid‮ or has expired")
            .oauthError("invalid_client", status = 401)
            .oauthError("invalid_grant", status = 500)
            .json("<html>proxy error</html>", status = 400)
            .json("{}", status = 503)
        val client = idp.client()
        client.discover(IDENTITY)
        val rejected = assertIs<RefreshResult.InvalidGrant>(client.refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        assertEquals("Refresh token is invalid� or has expired", rejected.description)
        val invalidClientResult = assertIs<RefreshResult.TransientFailure>(client.refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        val invalidClient = assertIs<OidcHttpException>(invalidClientResult.cause)
        assertEquals(OidcHttpProblem.OAUTH_ERROR, invalidClient.problem)
        assertEquals("invalid_client", invalidClient.oauthError)
        for (expectedStatus in listOf(500, 400, 503)) {
            val failure = assertIs<RefreshResult.TransientFailure>(client.refresh(IDENTITY, Secret(REFRESH_TOKEN)))
            val cause = assertIs<OidcHttpException>(failure.cause)
            assertEquals(OidcHttpProblem.HTTP_STATUS, cause.problem)
            assertEquals(expectedStatus, cause.status)
        }
    }

    @Test
    fun aDiscoveryFailureDuringRefreshIsTransient() = runTest {
        val idp = idp().discoveryJson("{}", status = 502)
        val failure = assertIs<RefreshResult.TransientFailure>(idp.client().refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        assertEquals(OidcOperation.DISCOVERY, assertIs<OidcHttpException>(failure.cause).operation)
    }

    @Test
    fun aHangingProviderTimesOut() = runTest {
        val idp = idp()
        val client = idp.client(config = OidcHttpConfig(requestTimeout = 5.seconds))
        client.discover(IDENTITY)
        idp.reply { awaitCancellation() }
        val failure = assertIs<RefreshResult.TransientFailure>(client.refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        assertEquals(OidcHttpProblem.TIMEOUT, assertIs<OidcHttpException>(failure.cause).problem)
        assertEquals(5_000, testScheduler.currentTime)
    }

    @Test
    fun cancellationIsNeverTurnedIntoAResult() = runTest {
        val idp = idp()
        val client = idp.client()
        client.discover(IDENTITY)
        val entered = CompletableDeferred<Unit>()
        idp.reply {
            entered.complete(Unit)
            awaitCancellation()
        }
        val call = async { client.refresh(IDENTITY, Secret(REFRESH_TOKEN)) }
        entered.await()
        call.cancel()
        assertFailsWith<CancellationException> { call.await() }
    }

    @Test
    fun engineFailuresAreTransportProblemsWithoutCause() = runTest {
        val idp = idp().discovery { throw IllegalStateException("connection reset, body: id_token=leak") }
        val error = assertFailsWith<OidcHttpException> { idp.client().discover(IDENTITY) }
        assertEquals(OidcHttpProblem.TRANSPORT, error.problem)
        assertNull(error.cause)
        assertFalse("leak" in error.message.orEmpty())
    }

    @Test
    fun nothingThrownOrReportedCarriesTokensOrBodies() = runTest {
        val events = ArrayList<OidcHttpEvent>()
        val secret = OidcClientSettingsProvider { OidcClientSettings(clientSecret = Secret("client-secret")) }
        val idp = idp().oauthError("invalid_request", "bad refresh-very-secret")
        val client = idp.client(settings = secret, listener = { events += it })
        client.discover(IDENTITY)
        val failure = assertIs<RefreshResult.TransientFailure>(client.refresh(IDENTITY, Secret(REFRESH_TOKEN)))
        val text = failure.toString() + failure.cause?.message + events.joinToString { it.toString() + it.requestHeaders }
        for (secretText in listOf(REFRESH_TOKEN, "client-secret", "Basic ")) assertFalse(secretText in text, secretText)
        val tokenEvent = events.last()
        assertEquals(OidcOperation.REFRESH, tokenEvent.operation)
        assertEquals("/dex/token", tokenEvent.path)
        assertEquals(OidcHttpProblem.OAUTH_ERROR, tokenEvent.problem)
        assertEquals("***", tokenEvent.requestHeaders.toMap()["Authorization"])
    }

    @Test
    fun theProvidersOwnTrustIsUsedForItsEngine() = runTest {
        val idp = idp()
        idp.client(settings = { OidcClientSettings(trust = TlsTrust.CustomCa(CA_PEM)) }).discover(IDENTITY)
        assertEquals(TlsTrust.CustomCa(CA_PEM), idp.specs.single().tls.trust)
    }

    @Test
    fun revocationFollowsRfc7009() = runTest {
        val idp = idp()
        idp.document = FakeIdp.discoveryDocument(extra = ""","revocation_endpoint":"$ISSUER/revoke"""")
        idp.json("", status = 200).json("{}", status = 503)
        val client = idp.client()
        assertEquals(RevocationResult.Revoked, client.revoke(IDENTITY, Secret(REFRESH_TOKEN), TokenTypeHint.REFRESH_TOKEN))
        val request = idp.seen.last()
        assertEquals("$ISSUER/revoke", request.url.toString())
        assertEquals(mapOf("token" to REFRESH_TOKEN, "token_type_hint" to "refresh_token", "client_id" to CLIENT_ID), request.form)
        val failed = assertIs<RevocationResult.Failed>(client.revoke(IDENTITY, Secret(REFRESH_TOKEN), TokenTypeHint.REFRESH_TOKEN))
        assertEquals(503, assertIs<OidcHttpException>(failed.cause).status)
    }

    @Test
    fun revocationIsNotSupportedWithoutAnEndpoint() = runTest {
        val idp = idp()
        assertEquals(RevocationResult.NotSupported, idp.client().revoke(IDENTITY, Secret(REFRESH_TOKEN), TokenTypeHint.REFRESH_TOKEN))
        assertEquals(1, idp.seen.size)
    }

    @Test
    fun disablingTlsVerificationForAProviderIsRefused() {
        @OptIn(io.github.johnnycube.kubekmp.transport.InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        assertFailsWith<IllegalArgumentException> { OidcClientSettings(trust = insecure) }
        assertFalse("s3cret" in OidcClientSettings(clientSecret = Secret("s3cret")).toString())
    }
}
