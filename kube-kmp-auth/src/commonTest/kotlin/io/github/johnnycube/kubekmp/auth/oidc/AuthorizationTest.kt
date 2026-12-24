package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Counts up, so every call returns distinct bytes. Not random, but fine for tests. */
private class CountingRandom : SecureRandomBytes {
    private var counter = 0

    override fun next(size: Int): ByteArray = ByteArray(size) { (counter++).toByte() }
}

/** Not SHA-256, just deterministic. The real digest is tested against RFC 7636 on the JVM. */
private val fakeSha256 = Sha256 { input -> input.copyOf(32) }

class AuthorizationRequestTest {
    private val pkce = PkceChallenge(Secret("verifier"), "challenge")

    private fun build(
        endpoint: String = "https://idp.example/auth",
        extra: Map<String, String> = emptyMap(),
        scopes: Set<String> = setOf("offline_access"),
    ) =
        AuthorizationRequest.buildUrl(
            authorizationEndpoint = endpoint,
            identity = OidcIdentity(ISSUER, "kube ctl", scopes),
            redirectUri = "http://localhost:8000",
            state = Secret("s1"),
            nonce = Secret("n1"),
            pkce = pkce,
            extraParameters = extra,
        )

    @Test
    fun buildsCodeFlowUrlWithPkce() {
        assertEquals(
            "https://idp.example/auth?response_type=code&client_id=kube%20ctl" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A8000&scope=offline_access%20openid" +
                "&state=s1&nonce=n1&code_challenge=challenge&code_challenge_method=S256",
            build(),
        )
    }

    @Test
    fun alwaysRequestsOpenid() {
        assertTrue("scope=openid&" in build(scopes = emptySet()))
    }

    @Test
    fun appendsToAnExistingQueryAndAcceptsHarmlessExtras() {
        val url = build(endpoint = "https://idp.example/auth?tenant=a", extra = mapOf("prompt" to "none"))
        assertTrue(url.startsWith("https://idp.example/auth?tenant=a&response_type=code"))
        assertTrue(url.endsWith("&prompt=none"))
    }

    @Test
    fun rejectsReservedExtraParameters() {
        for (key in listOf("state", "redirect_uri", "Client_Id", "scope", "code_challenge_method", "request_uri", "response_mode")) {
            assertFailsWith<IllegalArgumentException>(key) { build(extra = mapOf(key to "x")) }
        }
        assertFailsWith<IllegalArgumentException> { build(endpoint = "https://idp.example/auth?redirect_uri=https://evil") }
    }

    @Test
    fun rejectsInsecureEndpoints() {
        for (endpoint in listOf("http://idp.example/auth", "https://idp.example/auth#frag", "https://u:p@idp.example/auth", "idp")) {
            assertFailsWith<IllegalArgumentException>(endpoint) { build(endpoint = endpoint) }
        }
    }
}

class PkceTest {
    @Test
    fun randomTokensNeedAtLeast128Bits() {
        assertEquals(22, Pkce.randomToken(CountingRandom()).reveal().length)
        assertFailsWith<IllegalArgumentException> { Pkce.randomToken(CountingRandom(), bytes = 8) }
        // A random source that returns fewer bytes than asked for is a broken platform port.
        assertFailsWith<IllegalArgumentException> { Pkce.randomToken({ ByteArray(4) }, bytes = 16) }
    }

    @Test
    fun verifierSyntaxIsChecked() {
        assertFailsWith<IllegalArgumentException> { Pkce.fromVerifier(Secret("too-short"), fakeSha256) }
        assertFailsWith<IllegalArgumentException> { Pkce.fromVerifier(Secret("a".repeat(42) + " "), fakeSha256) }
        assertEquals(43, Pkce.create(CountingRandom(), fakeSha256).verifier.reveal().length)
    }
}

class PendingAuthorizationTest {
    private val identity = OidcIdentity(ISSUER, CLIENT_ID, setOf("offline_access"))
    private val redirect = "http://127.0.0.1:8000/callback"
    private val created = 1_000_000L

    private fun pending(ttl: Long = PendingAuthorization.MAX_TTL_SECONDS) =
        PendingAuthorization.create(identity, redirect, CountingRandom(), fakeSha256, created, ttl)

    private fun PendingAuthorization.callback(vararg parameters: Pair<String, String>) =
        redirect + "?" + parameters.joinToString("&") { (k, v) -> "${OidcText.formEncode(k)}=${OidcText.formEncode(v)}" }

    @Test
    fun acceptsTheMatchingCallbackOnce() {
        val pending = pending()
        val uri = pending.callback("code" to "c-1", "state" to pending.state.reveal(), "iss" to ISSUER)

        val result = pending.validateCallback(uri, created + 30)
        assertEquals(CallbackResult.Success(Secret("c-1"), pending.pkce.verifier, redirect), result)
        assertEquals(CallbackResult.Rejected(CallbackProblem.ALREADY_USED), pending.validateCallback(uri, created + 31))
    }

    @Test
    fun aForgedStateDoesNotUseUpTheRequest() {
        val pending = pending()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.STATE_MISMATCH),
            pending.validateCallback(pending.callback("code" to "c", "state" to "forged"), created),
        )
        val missing = pending.validateCallback(pending.callback("code" to "c"), created)
        assertEquals(CallbackResult.Rejected(CallbackProblem.STATE_MISMATCH), missing)
        val genuine = pending.validateCallback(pending.callback("code" to "c", "state" to pending.state.reveal()), created)
        assertIs<CallbackResult.Success>(genuine)
    }

    @Test
    fun rejectsLateCallbacks() {
        val pending = pending(ttl = 60)
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.EXPIRED),
            pending.validateCallback(pending.callback("code" to "c", "state" to pending.state.reveal()), created + 61),
        )
        assertFailsWith<IllegalArgumentException> { pending(ttl = 601) }
    }

    @Test
    fun checksTheIssuerParameter() {
        val pending = pending()
        val state = pending.state.reveal()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.ISSUER_MISMATCH),
            pending.validateCallback(pending.callback("code" to "c", "state" to state, "iss" to "https://evil.example"), created),
        )
        val required = pending()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.ISSUER_MISSING),
            required.validateCallback(
                required.callback("code" to "c", "state" to required.state.reveal()),
                created,
                issuerParameterRequired = true,
            ),
        )
    }

    @Test
    fun reportsProviderErrorsAndMissingCodes() {
        val pending = pending()
        val result = pending.validateCallback(
            pending.callback("error" to "access_denied", "error_description" to "no\u202Eway", "state" to pending.state.reveal()),
            created,
        )
        assertEquals(CallbackResult.ProviderError("access_denied", "no\uFFFDway"), result)
        val other = pending()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.MISSING_CODE),
            other.validateCallback(other.callback("state" to other.state.reveal()), created),
        )
    }

    @Test
    fun rejectsForeignRedirectsAndMalformedQueries() {
        val pending = pending()
        val state = pending.state.reveal()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.REDIRECT_MISMATCH),
            pending.validateCallback("http://127.0.0.1:8000/other?code=c&state=$state", created),
        )
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.MALFORMED),
            pending.validateCallback("$redirect?code=a&code=b&state=$state", created),
        )
        // Its state was right, so it was this request's answer: used up.
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.ALREADY_USED),
            pending.validateCallback("$redirect?code=c&state=$state", created),
        )
        val other = pending()
        assertEquals(
            CallbackResult.Rejected(CallbackProblem.MALFORMED),
            other.validateCallback("$redirect?code=%zz&state=${other.state.reveal()}", created),
        )
    }

    /**
     * Anyone who can reach the redirect (any app, on Android) can send a callback. Only one that proves the state may
     * end the request, so a malformed or repeated query without it looks exactly like a wrong state (security review of
     * the OIDC login, finding 1).
     */
    @Test
    fun aMalformedCallbackWithoutTheOneRightStateDoesNotUseUpTheRequest() {
        val pending = pending()
        val state = pending.state.reveal()
        for (query in listOf(
            "a=1&a=2",
            "x=%ZZ",
            "%ZZ=1",
            "code=a&code=b",
            "code=c&state=$state&state=$state",
            "code=c&state=forged&state=$state",
            "code=c&state=%ZZ",
            "code=c&state=$state%",
            "code=c&st%ZZate=$state",
        )) {
            val result = pending.validateCallback("$redirect?$query", created)
            assertEquals(CallbackResult.Rejected(CallbackProblem.STATE_MISMATCH), result, query)
        }
        assertIs<CallbackResult.Success>(pending.validateCallback(pending.callback("code" to "c", "state" to state), created))
    }

    @Test
    fun onlySafeRedirectUrisAreAccepted() {
        for (uri in listOf("http://evil.example/cb", "https://app.example/cb#x", "https://app.example/cb?x=1", "javascript:alert(1)")) {
            assertFailsWith<IllegalArgumentException>(uri) {
                PendingAuthorization.create(identity, uri, CountingRandom(), fakeSha256, created)
            }
        }
        PendingAuthorization.create(identity, "com.example.pock8s:/oauth", CountingRandom(), fakeSha256, created)
        PendingAuthorization.create(identity, "http://[::1]:5555", CountingRandom(), fakeSha256, created)
    }

    @Test
    fun validatesTheIdTokenAgainstTheRequest() {
        val pending = pending()
        val good = TestJwt.token(exp = created + 300, nonce = pending.nonce.reveal())
        assertNull(pending.validateIdToken(good, created))
        assertEquals(IdTokenProblem.NONCE_MISMATCH, pending.validateIdToken(TestJwt.token(exp = created + 300, nonce = "other"), created))
        assertEquals(IdTokenProblem.NONCE_MISMATCH, pending.validateIdToken(TestJwt.token(exp = created + 300), created))
        assertEquals(IdTokenProblem.MALFORMED, pending.validateIdToken(Secret("opaque"), created))
    }

    @Test
    fun neverPrintsItsSecrets() {
        val pending = pending()
        val text = pending.toString()
        assertFalse(pending.state.reveal() in text)
        assertFalse(pending.nonce.reveal() in text)
        assertFalse(pending.pkce.verifier.reveal() in text)
    }
}

class IdTokenClaimsTest {
    private val now = 1_000_000L

    @Test
    fun decodesStringAndArrayAudiences() {
        assertEquals(listOf(CLIENT_ID), IdTokenClaims.decode(TestJwt.token(exp = now))!!.audience)
        val claims = IdTokenClaims.decode(TestJwt.token(exp = now, aud = listOf(CLIENT_ID, "other"), azp = CLIENT_ID))!!
        assertEquals(listOf(CLIENT_ID, "other"), claims.audience)
        assertEquals(now, claims.expiresAt)
        assertEquals("alice", claims.subject)
    }

    @Test
    fun exposesDisplayClaimsWithUnsafeCharactersReplaced() {
        val claims = IdTokenClaims.decode(
            TestJwt.token(exp = now, claims = mapOf("email" to "alice@example.com", "preferred_username" to "al\u202Eice")),
        )!!
        assertEquals("alice@example.com", claims.email)
        assertEquals("al\uFFFDice", claims.preferredUsername)
        assertNull(IdTokenClaims.decode(TestJwt.token(exp = now))!!.email)
        assertFalse("alice@example.com" in claims.toString())
    }

    @Test
    fun malformedTokensDecodeToNull() {
        for (token in listOf("", "a.b", "a.b.c.d.e", "a.!!!.c", "a.${"e30"}x.c", "x".repeat(70_000))) {
            assertNull(IdTokenClaims.decode(Secret(token)), token.take(20))
        }
        // "WzFd" is the base64url of "[1]": valid JSON, but not an object.
        assertNull(IdTokenClaims.decode(Secret("a.WzFd.c")))
    }

    @Test
    fun validateFindsEachProblem() {
        fun check(token: Secret, nonce: Secret? = null) = IdTokenClaims.decode(token)!!.validate(ISSUER, CLIENT_ID, nonce, now)
        assertNull(check(TestJwt.token(exp = now + 60)))
        assertEquals(IdTokenProblem.ISSUER_MISMATCH, check(TestJwt.token(exp = now + 60, iss = "$ISSUER/")))
        assertEquals(IdTokenProblem.AUDIENCE_MISMATCH, check(TestJwt.token(exp = now + 60, aud = listOf("other"))))
        assertEquals(IdTokenProblem.AUTHORIZED_PARTY_MISMATCH, check(TestJwt.token(exp = now + 60, aud = listOf(CLIENT_ID, "other"))))
        assertEquals(IdTokenProblem.AUTHORIZED_PARTY_MISMATCH, check(TestJwt.token(exp = now + 60, azp = "other")))
        assertEquals(IdTokenProblem.MISSING_SUBJECT, check(TestJwt.token(exp = now + 60, sub = "")))
        assertEquals(IdTokenProblem.MISSING_EXPIRY, check(TestJwt.token(exp = null)))
        assertEquals(IdTokenProblem.EXPIRED, check(TestJwt.token(exp = now - 61)))
        assertEquals(IdTokenProblem.ISSUED_IN_FUTURE, check(TestJwt.token(exp = now + 600, iat = now + 300)))
        assertEquals(IdTokenProblem.NONCE_MISMATCH, check(TestJwt.token(exp = now + 60, nonce = "a"), Secret("b")))
    }
}

class TokenExpiryTest {
    private val now = 1_000_000L

    @Test
    fun takesTheEarlierOfExpAndExpiresIn() {
        assertEquals(now + 300, TokenExpiry.expiresAt(idTokenExpiresAt = now + 300, expiresInSeconds = 3_600, nowEpochSeconds = now))
        assertEquals(now + 120, TokenExpiry.expiresAt(idTokenExpiresAt = now + 300, expiresInSeconds = 120, nowEpochSeconds = now))
        assertEquals(now + 300, TokenExpiry.expiresAt(idTokenExpiresAt = now + 300, expiresInSeconds = null, nowEpochSeconds = now))
        assertEquals(now + 120, TokenExpiry.expiresAt(idTokenExpiresAt = null, expiresInSeconds = 120, nowEpochSeconds = now))
    }

    @Test
    fun clampsTheLifetime() {
        assertEquals(now + 30, TokenExpiry.expiresAt(idTokenExpiresAt = now + 1, expiresInSeconds = null, nowEpochSeconds = now))
        assertEquals(now + 30, TokenExpiry.expiresAt(idTokenExpiresAt = null, expiresInSeconds = null, nowEpochSeconds = now))
        assertEquals(now + 86_400, TokenExpiry.expiresAt(idTokenExpiresAt = now + 999_999, expiresInSeconds = null, nowEpochSeconds = now))
    }

    /** Both numbers come from the provider's answer. At the ends of a Long the sums wrapped: an `exp` in the far past gave 24 hours. */
    @Test
    fun theLifetimeDoesNotOverflow() {
        for (exp in listOf(Long.MIN_VALUE, Long.MIN_VALUE + now, -1L, 0L)) {
            assertEquals(
                now + 30,
                TokenExpiry.expiresAt(idTokenExpiresAt = exp, expiresInSeconds = null, nowEpochSeconds = now),
                "exp $exp",
            )
            assertEquals(
                now + 30,
                TokenExpiry.expiresAt(idTokenExpiresAt = exp, expiresInSeconds = 3_600, nowEpochSeconds = now),
                "exp $exp",
            )
        }
        assertEquals(now + 86_400, TokenExpiry.expiresAt(idTokenExpiresAt = Long.MAX_VALUE, expiresInSeconds = null, nowEpochSeconds = now))
        assertEquals(now + 86_400, TokenExpiry.expiresAt(idTokenExpiresAt = null, expiresInSeconds = Long.MAX_VALUE, nowEpochSeconds = now))
        assertEquals(
            now + 300,
            TokenExpiry.expiresAt(idTokenExpiresAt = now + 300, expiresInSeconds = Long.MAX_VALUE, nowEpochSeconds = now),
        )
        assertEquals(
            now + 30,
            TokenExpiry.expiresAt(idTokenExpiresAt = now + 300, expiresInSeconds = Long.MIN_VALUE, nowEpochSeconds = now),
        )
    }

    @Test
    fun skewIsAtMostHalfTheLifetime() {
        assertEquals(60, TokenExpiry.refreshSkew(TokenSet(null, null, now, now + 3_600)))
        assertEquals(20, TokenExpiry.refreshSkew(TokenSet(null, null, now, now + 40)))
    }

    /** By position, two swapped times would make a session that counts as expired at once and as issued in the future. */
    @Test
    fun swappedTimesAreRefused() {
        val tokens = TokenSet(null, null, now, now + 40)
        assertEquals(listOf(now, now + 40), listOf(tokens.obtainedAtEpochSeconds, tokens.expiresAtEpochSeconds))
        assertFailsWith<IllegalArgumentException> { TokenSet(null, null, now + 40, now) }
        TokenSet(null, null, now, now)
    }

    @Test
    fun loginResponsesUseTheIdTokenExpiry() {
        val response = TokenResponse(TestJwt.token(exp = now + 200), Secret("rt"), expiresInSeconds = 3_600)
        assertEquals(now + 200, TokenSet.fromResponse(response, now).expiresAtEpochSeconds)
    }
}

class ProviderMetadataTest {
    private val identity = OidcIdentity(ISSUER, CLIENT_ID, emptySet())

    private fun document(issuer: String = ISSUER, token: String = "https://idp.example/token", extra: String = "") =
        Json.parseToJsonElement(
            """{"issuer":"$issuer","authorization_endpoint":"https://idp.example/auth","token_endpoint":"$token"$extra}""",
        ) as JsonObject

    @Test
    fun acceptsAMatchingDocument() {
        val metadata = ProviderMetadata.fromJson(
            document(
                extra = ""","revocation_endpoint":"https://idp.example/revoke",""" +
                    """"authorization_response_iss_parameter_supported":true""",
            ),
            identity,
        )
        assertEquals("https://idp.example/revoke", metadata.revocationEndpoint)
        assertTrue(metadata.issuerParameterSupported)
        assertEquals("https://idp.example/.well-known/openid-configuration", ProviderMetadata.discoveryUrl("$ISSUER/"))
    }

    @Test
    fun theIssuerMustMatchExactly() {
        for (issuer in listOf("$ISSUER/", "https://IDP.example", "https://evil.example")) {
            val error = assertFailsWith<ProviderMetadataException>(issuer) {
                ProviderMetadata.fromJson(document(issuer = issuer), identity)
            }
            assertEquals(ProviderMetadataProblem.ISSUER_MISMATCH, error.problem)
        }
    }

    @Test
    fun rejectsInsecureEndpointsAndPlainPkce() {
        val insecure = assertFailsWith<ProviderMetadataException> {
            ProviderMetadata.fromJson(document(token = "http://idp.example/token"), identity)
        }
        assertEquals(ProviderMetadataProblem.INSECURE_ENDPOINT, insecure.problem)
        val plain = assertFailsWith<ProviderMetadataException> {
            ProviderMetadata.fromJson(document(extra = ""","code_challenge_methods_supported":["plain"]"""), identity)
        }
        assertEquals(ProviderMetadataProblem.S256_NOT_SUPPORTED, plain.problem)
    }

    @Test
    fun exposesTheClientAuthenticationMethods() {
        assertNull(ProviderMetadata.fromJson(document(), identity).tokenEndpointAuthMethodsSupported)
        val metadata = ProviderMetadata.fromJson(
            document(extra = ""","token_endpoint_auth_methods_supported":["client_secret_post",7,"private_key_jwt"]"""),
            identity,
        )
        assertEquals(listOf("client_secret_post", "private_key_jwt"), metadata.tokenEndpointAuthMethodsSupported)
    }
}
