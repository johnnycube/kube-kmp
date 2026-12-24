package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.CredentialProblem
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A credential source that hands out scripted answers and records calls. */
private class ScriptedSource(
    private val first: Credentials,
    private val afterUnauthorized: Credentials = first,
) : CredentialSource {
    var credentialCalls = 0
    val unauthorizedCalls = mutableListOf<Credentials>()

    override suspend fun credentials(): Credentials {
        credentialCalls++
        return first
    }

    override suspend fun onUnauthorized(rejected: Credentials): Credentials {
        unauthorizedCalls += rejected
        return afterUnauthorized
    }
}

class CredentialExecutorTest {
    private val https = ServerEndpoint.parse("https://k8s.example.com:6443")
    private val tokenA = Credentials.Bearer(Secret("a"))
    private val tokenB = Credentials.Bearer(Secret("b"))
    private val unauthorized = AttemptOutcome.Unauthorized(KubeException.Api.fromResponse(401, null))

    @Test
    fun attachesCredentialsAndReturnsTheResult() = runTest {
        val seen = mutableListOf<Credentials>()
        val result = CredentialExecutor(https, ScriptedSource(tokenA)).execute { credentials ->
            seen += credentials
            AttemptOutcome.Done("ok")
        }
        assertEquals("ok", result)
        assertEquals(listOf<Credentials>(tokenA), seen)
    }

    @Test
    fun on401CallsOnUnauthorizedOnceAndRetriesOnce() = runTest {
        val source = ScriptedSource(tokenA, afterUnauthorized = tokenB)
        val seen = mutableListOf<Credentials>()
        val result = CredentialExecutor(https, source).execute { credentials ->
            seen += credentials
            if (credentials == tokenA) unauthorized else AttemptOutcome.Done("ok")
        }
        assertEquals("ok", result)
        assertEquals(listOf<Credentials>(tokenA, tokenB), seen)
        assertEquals(listOf<Credentials>(tokenA), source.unauthorizedCalls)
    }

    @Test
    fun secondRejectionEndsWithoutLooping() = runTest {
        val source = ScriptedSource(tokenA, afterUnauthorized = tokenB)
        var attempts = 0
        val error = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, source).execute<String> {
                attempts++
                unauthorized
            }
        }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertEquals(2, attempts)
        assertEquals(1, source.unauthorizedCalls.size)
        assertIs<KubeException.Api>(error.cause)
    }

    @Test
    fun sameCredentialsAfter401MeanNoRetry() = runTest {
        var attempts = 0
        val error = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, StaticTokenCredentialSource(Secret("t"))).execute<String> {
                attempts++
                unauthorized
            }
        }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertEquals(1, attempts)
    }

    @Test
    fun loginRequiredAndUnavailableNeverReachTheServer() = runTest {
        var attempts = 0
        val login = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, ScriptedSource(Credentials.LoginRequired("session ended"))).execute<String> {
                attempts++
                AttemptOutcome.Done("no")
            }
        }
        assertEquals(UnauthenticatedReason.LOGIN_REQUIRED, login.reason)
        assertEquals("session ended", login.detail)
        val locked = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, ScriptedSource(Credentials.Unavailable("vault locked"))).execute<String> {
                attempts++
                AttemptOutcome.Done("no")
            }
        }
        assertEquals(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, locked.reason)
        assertEquals(0, attempts)
    }

    @Test
    fun loginRequiredAfter401IsReported() = runTest {
        val source = ScriptedSource(tokenA, afterUnauthorized = Credentials.LoginRequired("refresh token revoked"))
        val error = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, source).execute<String> { unauthorized }
        }
        assertEquals(UnauthenticatedReason.LOGIN_REQUIRED, error.reason)
    }

    @Test
    fun bearerTokensAreNeverSentOverHttp() = runTest {
        val http = ServerEndpoint.parse("http://homelab.local:8080", allowInsecureHttp = true)
        var attempts = 0
        val error = assertFailsWith<KubeException.Transport> {
            CredentialExecutor(http, ScriptedSource(tokenA)).execute<String> {
                attempts++
                AttemptOutcome.Done("no")
            }
        }
        assertEquals(TransportFailure.InsecureTransportRefused, error.failure)
        assertEquals(0, attempts)
        assertEquals("ok", CredentialExecutor(http, NoCredentialSource).execute { AttemptOutcome.Done("ok") })
    }

    @Test
    fun failingSourcesBecomeUnavailableButCancellationPropagates() = runTest {
        val broken = object : CredentialSource {
            override suspend fun credentials(): Credentials = throw IllegalStateException("keystore broke")
            override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
        }
        val error = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, broken).execute { AttemptOutcome.Done("no") }
        }
        assertEquals(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, error.reason)
        // The caller is cancelled while the source works: that ends the call as a cancellation.
        val waiting = object : CredentialSource {
            override suspend fun credentials(): Credentials = awaitCancellation()
            override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
        }
        var ended: Throwable? = null
        val call = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                CredentialExecutor(https, waiting).execute { AttemptOutcome.Done("no") }
            } catch (e: Throwable) {
                ended = e
                throw e
            }
        }
        call.cancelAndJoin()
        assertIs<CancellationException>(ended)
    }

    @Test
    fun aCancellationOfTheSourcesOwnIsAFailureOfTheSource() = runTest {
        // A time limit inside the source, or shared work that something else cancelled: the caller is not cancelled, and a
        // call that ended as if it were would vanish without an error.
        val failing = listOf<suspend () -> Credentials>(
            { withTimeout(10.milliseconds) { awaitCancellation() } },
            { throw CancellationException("the shared refresh was cancelled") },
        )
        for (fetch in failing) {
            val source = object : CredentialSource {
                override suspend fun credentials(): Credentials = fetch()
                override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
            }
            val error = assertFailsWith<KubeException.Unauthenticated> {
                CredentialExecutor(https, source).execute { AttemptOutcome.Done("no") }
            }
            assertEquals(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, error.reason)
            assertNull(error.cause)
        }
    }

    @Test
    fun aTokenThatNoHeaderCanCarryIsRefusedWithoutBeingShown() = runTest {
        for (token in listOf("hunter2\n", "hunter2\r\nX-Evil: 1", "hunter2 x", "hunter2\u0000", "h\u00fcnter2", "\u007fhunter2", "")) {
            for (first in listOf(true, false)) {
                var attempts = 0
                val bad = Credentials.Bearer(Secret(token))
                val source = if (first) ScriptedSource(bad) else ScriptedSource(tokenA, afterUnauthorized = bad)
                val error = assertFailsWith<KubeException.Unauthenticated> {
                    CredentialExecutor(https, source).execute<String> {
                        attempts++
                        unauthorized
                    }
                }
                assertEquals(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, error.reason)
                assertEquals(CredentialProblem.MALFORMED_TOKEN, error.problem)
                assertEquals(if (first) 0 else 1, attempts)
                assertNull(error.cause)
                assertFalse("nter2" in "$error ${error.message} ${error.detail} ${error.stackTraceToString()}")
            }
        }
        val printable = (0x21..0x7E).map { it.toChar() }.joinToString("")
        assertEquals(
            "ok",
            CredentialExecutor(https, ScriptedSource(Credentials.Bearer(Secret(printable)))).execute {
                AttemptOutcome.Done("ok")
            },
        )
    }

    @Test
    fun theProblemOfTheSourceReachesTheCaller() = runTest {
        val login = Credentials.LoginRequired("confirm the server", CredentialProblem.SERVER_NOT_CONFIRMED)
        val locked = Credentials.Unavailable("vault locked", problem = CredentialProblem.STORE_LOCKED)
        for ((credentials, problem) in listOf(login to login.problem, locked to locked.problem)) {
            val before = assertFailsWith<KubeException.Unauthenticated> {
                CredentialExecutor(https, ScriptedSource(credentials)).execute { AttemptOutcome.Done("no") }
            }
            val after = assertFailsWith<KubeException.Unauthenticated> {
                CredentialExecutor(https, ScriptedSource(tokenA, credentials)).executeOnce<String> { apiServer401 }
            }
            assertEquals(listOf(problem, problem), listOf(before.problem, after.problem))
        }
        assertEquals(CredentialProblem.UNSPECIFIED, KubeException.Unauthenticated(UnauthenticatedReason.REJECTED).problem)
    }

    @Test
    fun credentialsNeverPrintTheirToken() {
        assertFalse(tokenA.toString().contains("a)"))
        assertEquals("Bearer(***)", Credentials.Bearer(Secret("super-secret")).toString())
        assertFalse(StaticTokenCredentialSource(Secret("super-secret")).toString().contains("super"))
        assertTrue(tokenA == Credentials.Bearer(Secret("a")))
    }

    private val apiServer401 = AttemptOutcome.Unauthorized(
        KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","status":"Failure","message":"Unauthorized","reason":"Unauthorized","code":401}""",
        ),
    )
    private val webhook401 = AttemptOutcome.Unauthorized(
        KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","status":"Failure","message":"admission webhook \"x.example.com\" denied the request: no",""" +
                """"reason":"Unauthorized","code":401}""",
        ),
    )

    @Test
    fun executeOnceRunsTheAttemptOnceAndReturnsItsResult() = runTest {
        var attempts = 0
        val result = CredentialExecutor(https, ScriptedSource(tokenA)).executeOnce {
            attempts++
            AttemptOutcome.Done("ok")
        }
        assertEquals("ok" to 1, result to attempts)
    }

    @Test
    fun executeOnceRenewsAfterTheApiServersRejectionButNeverRunsTheAttemptAgain() = runTest {
        val source = ScriptedSource(tokenA, afterUnauthorized = tokenB)
        val seen = mutableListOf<Credentials>()
        val error = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, source).executeOnce<String> {
                seen += it
                apiServer401
            }
        }
        assertEquals(listOf<Credentials>(tokenA), seen)
        assertEquals(listOf<Credentials>(tokenA), source.unauthorizedCalls)
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertTrue(error.credentialsRenewed)
        assertSame(apiServer401.error, error.cause)
    }

    @Test
    fun executeOnceLeavesTheSourceAloneForAnyOther401() = runTest {
        // A webhook's refusal, and a 401 without a Status (a proxy): renewing cannot help, so the source is not asked.
        for (outcome in listOf(webhook401, unauthorized)) {
            val source = ScriptedSource(tokenA, afterUnauthorized = tokenB)
            val error = assertFailsWith<KubeException.Unauthenticated> {
                CredentialExecutor(https, source).executeOnce<String> { outcome }
            }
            assertEquals(UnauthenticatedReason.REJECTED, error.reason)
            assertFalse(error.credentialsRenewed)
            assertTrue(source.unauthorizedCalls.isEmpty())
            assertSame(outcome.error, error.cause)
        }
    }

    @Test
    fun executeOnceSaysWhenTheSourceHadNothingBetterOrNeedsALogin() = runTest {
        val unchanged = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, ScriptedSource(tokenA)).executeOnce<String> { apiServer401 }
        }
        assertEquals(UnauthenticatedReason.REJECTED, unchanged.reason)
        assertFalse(unchanged.credentialsRenewed)

        val certificate = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, NoCredentialSource).executeOnce<String> { apiServer401 }
        }
        assertFalse(certificate.credentialsRenewed)

        val login = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, ScriptedSource(tokenA, Credentials.LoginRequired("log in"))).executeOnce<String> { apiServer401 }
        }
        assertEquals(UnauthenticatedReason.LOGIN_REQUIRED, login.reason)
        assertSame(apiServer401.error, login.cause)

        val broken = IllegalStateException("offline")
        val unavailable = assertFailsWith<KubeException.Unauthenticated> {
            CredentialExecutor(https, ScriptedSource(tokenA, Credentials.Unavailable("offline", broken))).executeOnce<String> {
                apiServer401
            }
        }
        assertEquals(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, unavailable.reason)
        assertSame(apiServer401.error, unavailable.cause)
        assertSame(broken, unavailable.suppressedExceptions.single())
    }

    @Test
    fun theApiServersRejectionIsToldFromAnyOther401() {
        assertTrue(apiServer401.error.isCredentialRejection)
        assertFalse(webhook401.error.isCredentialRejection)
        assertFalse(unauthorized.error.isCredentialRejection)
        assertFalse(
            KubeException.Api.fromResponse(
                403,
                """{"kind":"Status","message":"Unauthorized","reason":"Unauthorized"}""",
            ).isCredentialRejection,
        )
    }
}
