package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.ServerAllowList
import io.github.johnnycube.kubekmp.auth.oidc.TokenEndpoint
import io.github.johnnycube.kubekmp.auth.oidc.TokenResponse
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.transport.AttemptOutcome
import io.github.johnnycube.kubekmp.transport.CredentialExecutor
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val CA = "ab".repeat(32)
private val OTHER_CA = "cd".repeat(32)

/** The mapping of session results and server bindings onto the transport's [Credentials]. */
class OidcCredentialSourceTest {
    private val now = 1_000_000L
    private val clock = EpochClock { now }
    private val server = ServerOrigin.of("https", "kube.example", 6443, CA)
    private val store = MemoryTokenStore()
    private val refreshes = ArrayList<String>()
    private var refreshAnswer: () -> RefreshResult = { RefreshResult.TransientFailure(null) }
    private val endpoint = TokenEndpoint { _, token ->
        refreshes += token.reveal()
        refreshAnswer()
    }

    private class MemoryAllowLists(var list: ServerAllowList) : ServerAllowListStore {
        val saved = ArrayList<ServerAllowList>()
        var failing = false

        override suspend fun load(identityKey: String): ServerAllowList {
            check(!failing) { "storage unavailable" }
            return list
        }

        override suspend fun save(list: ServerAllowList) {
            saved += list
            this.list = list
        }
    }

    private fun allowed(vararg servers: ServerOrigin) = MemoryAllowLists(ServerAllowList(IDENTITY.key, servers.toList()))

    private fun TestScope.source(allowLists: ServerAllowListStore, origin: ServerOrigin = server): OidcCredentialSource {
        val registry = OidcSessionRegistry(store, endpoint, clock, backgroundScope)
        return OidcCredentialSource(registry.session(IDENTITY), origin, allowLists)
    }

    private fun session(idToken: Secret, obtainedSecondsAgo: Long = 300, lifetime: Long = 3600) {
        store.tokens[IDENTITY.key] = TokenSet(
            idToken = idToken,
            refreshToken = Secret("refresh-1"),
            expiresAtEpochSeconds = now - obtainedSecondsAgo + lifetime,
            obtainedAtEpochSeconds = now - obtainedSecondsAgo,
        )
    }

    @Test
    fun aValidSessionForAnAllowedServerIsABearerToken() = runTest {
        val token = TestJwt.token(exp = now + 3000)
        session(token)
        val credentials = source(allowed(server)).credentials()
        assertEquals(Credentials.Bearer(token), credentials)
    }

    @Test
    fun noSessionMeansLoginRequired() = runTest {
        assertIs<Credentials.LoginRequired>(source(allowed(server)).credentials())
    }

    @Test
    fun aNewServerNeedsConsentBeforeAnyTokenLeaves() = runTest {
        session(TestJwt.token(exp = now + 3000))
        val credentials = assertIs<Credentials.LoginRequired>(source(allowed()).credentials())
        assertTrue("kube.example" in credentials.reason)
        val changed = assertIs<Credentials.LoginRequired>(source(allowed(server.withCaSpkiSha256(OTHER_CA))).credentials())
        assertTrue("certificate authority" in changed.reason)
    }

    @Test
    fun refusedBindingsAreUnavailable() = runTest {
        session(TestJwt.token(exp = now + 3000))
        val unverified = source(allowed(server), origin = server.withCaSpkiSha256(null)).credentials()
        assertIs<Credentials.Unavailable>(unverified)
        val http = ServerOrigin.of("http", "kube.example", 6443)
        assertIs<Credentials.Unavailable>(source(allowed(http), origin = http).credentials())
    }

    @Test
    fun anAllowedEntryThatLearnsItsCaIsPersisted() = runTest {
        session(TestJwt.token(exp = now + 3000))
        val allowLists = allowed(server.withCaSpkiSha256(null))
        assertIs<Credentials.Bearer>(source(allowLists).credentials())
        assertEquals(CA, allowLists.saved.single().servers.single().caSpkiSha256)
    }

    @Test
    fun aFreshTokenRejectedByTheServerIsReturnedUnchangedSoTheClientDoesNotRetry() = runTest {
        val token = TestJwt.token(exp = now + 3000)
        session(token, obtainedSecondsAgo = 5)
        val source = source(allowed(server))
        val first = source.credentials()
        assertSame(first, source.onUnauthorized(first))
        assertTrue(refreshes.isEmpty())
    }

    @Test
    fun anOlderTokenRejectedByTheServerIsRefreshedOnce() = runTest {
        session(TestJwt.token(exp = now + 3000))
        val fresh = TestJwt.token(exp = now + 4000, sub = "alice")
        refreshAnswer = { RefreshResult.Success(TokenResponse(fresh, Secret("refresh-2"), expiresInSeconds = 3600)) }
        val source = source(allowed(server))
        val retry = source.onUnauthorized(source.credentials())
        assertEquals(Credentials.Bearer(fresh), retry)
        assertEquals(listOf("refresh-1"), refreshes)
    }

    @Test
    fun aWriteRejectedByTheApiServerIsSentOnceAndTheNextRequestCarriesTheRefreshedToken() = runTest {
        val old = TestJwt.token(exp = now + 3000)
        session(old)
        val fresh = TestJwt.token(exp = now + 4000, sub = "alice")
        refreshAnswer = { RefreshResult.Success(TokenResponse(fresh, Secret("refresh-2"), expiresInSeconds = 3600)) }
        val executor = CredentialExecutor(ServerEndpoint.parse("https://kube.example:6443"), source(allowed(server)))
        val apiServer401 = KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"Unauthorized","reason":"Unauthorized","code":401}""",
        )
        val sent = ArrayList<Credentials>()
        val error = assertFailsWith<KubeException.Unauthenticated> {
            executor.executeOnce<String> {
                sent += it
                AttemptOutcome.Unauthorized(apiServer401)
            }
        }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertTrue(error.credentialsRenewed)
        assertEquals(listOf<Credentials>(Credentials.Bearer(old)), sent, "the write was sent once")
        assertEquals(listOf("refresh-1"), refreshes)
        // The next request, a new write the user confirmed again, goes out with the refreshed token.
        assertEquals(
            "ok",
            executor.executeOnce {
                sent += it
                AttemptOutcome.Done("ok")
            },
        )
        assertEquals(Credentials.Bearer(fresh), sent.last())
        assertEquals(listOf("refresh-1"), refreshes)
    }

    @Test
    fun aWebhooks401OnAWriteKeepsTheSessionsToken() = runTest {
        val token = TestJwt.token(exp = now + 3000)
        session(token)
        refreshAnswer = { error("a webhook's 401 must not refresh the session") }
        val executor = CredentialExecutor(ServerEndpoint.parse("https://kube.example:6443"), source(allowed(server)))
        val webhook401 = KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","status":"Failure","message":"admission webhook \"x.example.com\" denied the request: no",""" +
                """"reason":"Unauthorized","code":401}""",
        )
        val error = assertFailsWith<KubeException.Unauthenticated> {
            executor.executeOnce<String> { AttemptOutcome.Unauthorized(webhook401) }
        }
        assertSame(webhook401, error.cause)
        assertTrue(refreshes.isEmpty())
        assertEquals(
            "ok",
            executor.executeOnce {
                assertEquals(Credentials.Bearer(token), it)
                AttemptOutcome.Done("ok")
            },
        )
    }

    @Test
    fun aRejectedRefreshAsksForLoginAndTransientFailuresAreUnavailable() = runTest {
        session(TestJwt.token(exp = now + 3000))
        refreshAnswer = { RefreshResult.InvalidGrant("expired") }
        val source = source(allowed(server))
        assertIs<Credentials.LoginRequired>(source.onUnauthorized(source.credentials()))

        session(TestJwt.token(exp = now + 3000))
        refreshAnswer = { RefreshResult.TransientFailure(IllegalStateException("offline")) }
        val second = source(allowed(server))
        assertIs<Credentials.Unavailable>(second.onUnauthorized(second.credentials()))
    }

    @Test
    fun theBindingIsCheckedAgainAfterA401() = runTest {
        session(TestJwt.token(exp = now + 3000))
        val allowLists = allowed(server)
        val source = source(allowLists)
        val first = source.credentials()
        allowLists.list = ServerAllowList(IDENTITY.key)
        assertIs<Credentials.LoginRequired>(source.onUnauthorized(first))
        assertTrue(refreshes.isEmpty())
    }

    @Test
    fun otherCredentialsAndFailingStoresNeverThrow() = runTest {
        val source = source(allowed(server))
        assertSame(Credentials.None, source.onUnauthorized(Credentials.None))
        store.failLoads = true
        assertIs<Credentials.Unavailable>(source.credentials())
        val failingLists = allowed(server).apply { failing = true }
        assertIs<Credentials.Unavailable>(source(failingLists).credentials())
    }
}
