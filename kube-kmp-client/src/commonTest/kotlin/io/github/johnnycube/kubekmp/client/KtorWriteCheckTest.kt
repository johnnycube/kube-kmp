package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.MockApi.Companion.BASE
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.InsecureTlsApi
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.github.johnnycube.kubekmp.writes.WriteKind
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
private const val SERVER = "https://kube.example:6443$BASE"
private const val DEPLOYMENT =
    """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":3}}"""

/** A check that records what it saw and answers from [answers], one per call, the last one for every call after. */
private class Recording(vararg answers: Boolean) : SendCheck {
    private val answers = answers.toList()
    val seen = ArrayList<OutgoingWrite>()

    override fun allows(write: OutgoingWrite): Boolean {
        seen += write
        return answers.getOrElse(seen.size - 1) { answers.last() }
    }
}

/** A credential source that hands out `token-1`, and `token-2` from the 401 on, as an OIDC session renews its token. */
private class Refreshing : CredentialSource {
    var renewals = 0
    private var token = "token-1"

    override suspend fun credentials(): Credentials = Credentials.Bearer(Secret(token))

    override suspend fun onUnauthorized(rejected: Credentials): Credentials {
        renewals++
        token = "token-2"
        return credentials()
    }
}

/** The API server's own answer to credentials it does not accept, as a 1.3x server sends it. */
private const val API_SERVER_401 = "Unauthorized"

/** An admission webhook's refusal with code 401, as the API server passes it on. */
private const val WEBHOOK_401 = """admission webhook \"deny.example.com\" denied the request: not today"""

/**
 * The writer of [KtorKubeClient] and its `SendCheck` (M4-5): when the check is asked, what it sees, and that a refusal
 * sends nothing. Against a scripted MockEngine; the upgrades of exec and port-forward are in the JVM tests.
 */
class KtorWriteCheckTest {
    private val web = deployments.obj("web", "shop")

    @Test
    fun aRefusalSendsNothing() = runTest {
        val api = MockApi(this)
        val check = Recording(false)
        val error =
            assertFailsWith<KubeException.NotSent> {
                api.client().writer(check).create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT))
            }
        assertEquals(NotSentReason.REFUSED, error.reason)
        assertEquals(1, error.attempt)
        assertTrue(error.suppressedExceptions.isEmpty())
        assertTrue(api.seen.isEmpty(), "nothing reached the server")
        assertEquals(1, check.seen.size)
    }

    @Test
    fun theCheckSeesExactlyWhatLeaves() = runTest {
        val api = MockApi(this)
        repeat(5) { api.json(DEPLOYMENT) }
        val check = Recording(true)
        val writer = api.client(MockApi.fastConfig(defaultFieldManager = "pock8s")).writer(check)
        writer.create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT), CreateOptions(WriteOptions(dryRun = true)))
        writer.update(web.subresource("scale"), KubeObject.parse(DEPLOYMENT))
        writer.patch(web, Patch.Merge("""{"spec":{"replicas":2}}"""), PatchOptions(WriteOptions(fieldValidation = FieldValidation.STRICT)))
        writer.delete(web, DeleteOptions(propagationPolicy = PropagationPolicy.FOREGROUND, dryRun = true))
        writer.deleteCollection(deployments.inNamespace("shop"), ListOptions(labelSelector = "app=web"))
        val kinds = listOf(WriteKind.CREATE, WriteKind.UPDATE, WriteKind.PATCH, WriteKind.DELETE, WriteKind.DELETE_COLLECTION)
        assertEquals(kinds, check.seen.map { it.kind })
        for ((outgoing, sent) in check.seen.zip(api.seen)) {
            assertEquals(sent.method, outgoing.method)
            assertEquals(SERVER, outgoing.server)
            assertNull(outgoing.tlsServerName)
            val path = buildString {
                append("$BASE/apis/${outgoing.group}/${outgoing.version}/namespaces/${outgoing.namespace}/${outgoing.resource}")
                outgoing.name?.let { append("/$it") }
                outgoing.subresource?.let { append("/$it") }
            }
            assertEquals(path, sent.path)
            assertEquals(sent.url.parameters.entries().flatMap { (k, v) -> v.map { k to it } }, outgoing.query, "$outgoing")
            assertEquals(sent.contentType, outgoing.contentType)
            assertContentEquals(sent.body?.encodeToByteArray(), outgoing.body(), "$outgoing")
            assertEquals(1, outgoing.attempt)
        }
        val (create, update, patch, delete, collection) = check.seen
        assertEquals(listOf("dryRun" to "All", "fieldManager" to "pock8s"), create.query)
        assertNull(create.name)
        assertEquals("scale" to "web", update.subresource to update.name)
        assertEquals("application/merge-patch+json", patch.contentType)
        assertTrue(delete.body()!!.decodeToString().contains("Foreground"))
        assertEquals("labelSelector" to "app=web", collection.query.first())
    }

    @Test
    fun theCheckSeesTheConfiguredServerName() = runTest {
        val endpoint = ServerEndpoint.parse("https://10.0.0.1:6443")
        val named = TlsConfig(TlsTrust.SystemRoots, serverName = "API.Cluster.Internal")

        @OptIn(InsecureTlsApi::class)
        val insecure = TlsConfig(TlsTrust.InsecureAcknowledged(), serverName = "api.cluster.internal")
        for ((tls, expected) in listOf(named to "api.cluster.internal", insecure to null, TlsConfig() to null)) {
            val api = MockApi(this).json(DEPLOYMENT)
            val check = Recording(true)
            val client = KtorKubeClient(ClusterConnection(endpoint, tls, Refreshing()), api.engine, MockApi.fastConfig(), Random(7))
            client.writer(check).delete(web)
            assertEquals("https://10.0.0.1:6443", check.seen.single().server)
            assertEquals(expected, check.seen.single().tlsServerName)
        }
    }

    @Test
    fun anEngineKubeKmpDidNotBuildReportsAnUnknownTrustWhateverTheConnectionSays() = runTest {
        // MockEngine stands for any engine a consumer builds: its TLS setup is not kube-kmp's to describe, so the trust
        // is UNKNOWN, never what the connection claims. TrustDescriptionTest has the engines of kube-kmp's factories.
        val bundle = "-----BEGIN CERTIFICATE-----\nYWJj\n-----END CERTIFICATE-----\n"
        val pin = Sha256Fingerprint.parse("11".repeat(32))
        val https = ServerEndpoint.parse("https://10.0.0.1:6443")

        @OptIn(InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        val cases = listOf(
            https to TlsConfig(),
            https to TlsConfig(TlsTrust.CustomCa(bundle)),
            https to TlsConfig(TlsTrust.Pinned(setOf(pin), TlsTrust.CustomCa(bundle))),
            https to TlsConfig(insecure),
            ServerEndpoint.parse("http://10.0.0.1:8080", allowInsecureHttp = true) to TlsConfig(),
        )
        for ((endpoint, tls) in cases) {
            val api = MockApi(this).json(DEPLOYMENT)
            val check = Recording(true)
            val connection = ClusterConnection(endpoint, tls, NoCredentialSource)
            KtorKubeClient(connection, api.engine, MockApi.fastConfig(), Random(7)).writer(check).delete(web)
            val unknown = ConnectionTrust(TrustKind.UNKNOWN)
            assertEquals(listOf(unknown), check.seen.map { it.trust }, "from $tls")
        }
    }

    @Test
    fun aWriteTheCloseCatchesBeforeItsRequestLeftSentNothing() = runTest {
        val api = MockApi(this)
        val check = Recording(true)
        val waiting = CompletableDeferred<Unit>()
        val slow = object : CredentialSource {
            override suspend fun credentials(): Credentials {
                waiting.complete(Unit)
                awaitCancellation()
            }

            override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
        }
        val client = api.client(credentials = slow)
        val write = async { runCatching { client.writer(check).delete(web) }.exceptionOrNull() }
        waiting.await()
        client.close()
        val closed = assertIs<KubeClientClosedException>(write.await())
        assertFalse(closed.maybeSent, "the credentials were still being resolved")
        assertTrue(check.seen.isEmpty())
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun aWriteTheCloseCutsShortInFlightMayHaveBeenSent() = runTest {
        val api = MockApi(this)
        val arrived = CompletableDeferred<Unit>()
        api.reply {
            arrived.complete(Unit)
            awaitCancellation()
        }
        val check = Recording(true)
        val client = api.client()
        val write = async { runCatching { client.writer(check).delete(web) }.exceptionOrNull() }
        arrived.await()
        client.close()
        val closed = assertIs<KubeClientClosedException>(write.await())
        assertTrue(closed.maybeSent, "the request had reached the server")
        assertIs<IllegalStateException>(closed, "a catch of IllegalStateException still catches it")
        assertEquals(1, api.seen.size)
        assertEquals(1, check.seen.size)
    }

    @Test
    fun a429IsTheWritesAnswerSentOnceWithoutWaiting() = runTest {
        val api = MockApi(this).status(429, "TooManyRequests", "slow down", "Retry-After" to "3").json(DEPLOYMENT)
        val askedAt = ArrayList<Long>()
        val check = SendCheck { write ->
            askedAt += currentTime
            true
        }
        val error = assertFailsWith<KubeException.Api> { api.client().writer(check).delete(web) }
        assertTrue(error.isTooManyRequests)
        assertEquals(listOf(0L), askedAt, "asked once, and no wait for the Retry-After")
        assertEquals(1, api.seen.size, "not sent again")
    }

    @Test
    fun anApiServer401RenewsTheCredentialsForTheNextRequestAndSendsTheWriteOnce() = runTest {
        val api = MockApi(this).status(401, "Unauthorized", API_SERVER_401).json(DEPLOYMENT).json(DEPLOYMENT)
        val source = Refreshing()
        val check = Recording(true)
        val client = api.client(credentials = source)
        val error = assertFailsWith<KubeException.Unauthenticated> { client.writer(check).patch(web, Patch.Merge("{}")) }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertTrue(error.credentialsRenewed, "the source handed out a new token")
        val answer = assertIs<KubeException.Api>(error.cause)
        assertTrue(answer.isCredentialRejection)
        assertEquals(API_SERVER_401, answer.status.message)
        assertEquals(1, source.renewals)
        assertEquals(listOf(1), check.seen.map { it.attempt })
        assertEquals(listOf("Bearer token-1"), api.seen.map { it.headers[HttpHeaders.Authorization] }, "sent once")

        // The next request goes out with the renewed credentials, a read or a write the caller sends anew.
        client.get(web)
        client.writer(check).patch(web, Patch.Merge("{}"))
        assertEquals(listOf("Bearer token-1", "Bearer token-2", "Bearer token-2"), api.seen.map { it.headers[HttpHeaders.Authorization] })
        assertEquals(1, source.renewals)
        assertEquals(listOf(1, 1), check.seen.map { it.attempt })
    }

    @Test
    fun aWebhooks401IsSentOnceAndLeavesTheCredentialsAlone() = runTest {
        val api = MockApi(this).status(401, "Unauthorized", WEBHOOK_401).json(DEPLOYMENT)
        val source = Refreshing()
        val check = Recording(true)
        val error = assertFailsWith<KubeException.Unauthenticated> {
            api.client(credentials = source).writer(check).create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT))
        }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertFalse(error.credentialsRenewed)
        val answer = assertIs<KubeException.Api>(error.cause)
        assertFalse(answer.isCredentialRejection)
        assertEquals(WEBHOOK_401.replace("\\", ""), answer.status.message, "the webhook's Status, for the caller to read")
        assertEquals(0, source.renewals, "a webhook cannot make the source drop a valid token")
        assertEquals(1, api.seen.size)
        assertEquals(1, check.seen.size)
    }

    @Test
    fun aTokenAndACertificateStayAsTheyWereAfterA401() = runTest {
        for (source in listOf(StaticTokenCredentialSource(Secret("static")), NoCredentialSource)) {
            val api = MockApi(this).status(401, "Unauthorized", API_SERVER_401).json(DEPLOYMENT)
            val error = assertFailsWith<KubeException.Unauthenticated>("$source") {
                api.client(credentials = source).writer(Recording(true)).delete(web)
            }
            assertEquals(UnauthenticatedReason.REJECTED, error.reason)
            assertFalse(error.credentialsRenewed, "$source has nothing better")
            assertTrue(assertIs<KubeException.Api>(error.cause).isCredentialRejection)
            assertEquals(1, api.seen.size, "$source: sent once")
        }
    }

    @Test
    fun aSourceThatCannotRenewAfterTheRejectionSaysWhyWithTheAnswerAsCause() = runTest {
        val cases = listOf(
            Credentials.LoginRequired("log in again") to UnauthenticatedReason.LOGIN_REQUIRED,
            Credentials.Unavailable("offline", IllegalStateException("no network")) to UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
        )
        for ((answer, reason) in cases) {
            val api = MockApi(this).status(401, "Unauthorized", API_SERVER_401)
            val source = object : CredentialSource {
                override suspend fun credentials(): Credentials = Credentials.Bearer(Secret("token-1"))

                override suspend fun onUnauthorized(rejected: Credentials): Credentials = answer
            }
            val error =
                assertFailsWith<KubeException.Unauthenticated> { api.client(credentials = source).writer(Recording(true)).delete(web) }
            assertEquals(reason, error.reason)
            assertFalse(error.credentialsRenewed)
            assertEquals(401, assertIs<KubeException.Api>(error.cause).code)
            assertEquals(1, api.seen.size)
        }
    }

    @Test
    fun noErrorAnswerOfAnyWriteIsSentAgain() = runTest {
        val answers = listOf(
            Triple(401, "Unauthorized", WEBHOOK_401),
            Triple(401, "Unauthorized", API_SERVER_401),
            Triple(429, "TooManyRequests", """admission webhook \"rate.example.com\" denied the request: busy"""),
            Triple(429, "TooManyRequests", "too many requests"),
            Triple(500, "InternalError", "etcdserver: request timed out"),
            Triple(503, "ServiceUnavailable", "unavailable"),
            Triple(504, "Timeout", "timed out"),
        )
        val dryRun = WriteOptions(dryRun = true)
        val writes: List<suspend (KubeWriter) -> Unit> = listOf(
            { it.create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT)) },
            { it.create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT), CreateOptions(dryRun)) },
            { it.update(web, KubeObject.parse(DEPLOYMENT)) },
            { it.patch(web, Patch.Merge("{}")) },
            { it.patch(web, Patch.Apply.of(KubeObject.parse(DEPLOYMENT), "pock8s")) },
            { it.delete(web) },
            { it.delete(web, DeleteOptions(dryRun = true)) },
            { it.deleteCollection(deployments.inNamespace("shop")) },
        )
        for ((code, reason, message) in answers) {
            for ((index, write) in writes.withIndex()) {
                val api = MockApi(this).status(code, reason, message, "Retry-After" to "1").json(DEPLOYMENT)
                val source = Refreshing()
                val check = Recording(true)
                assertFailsWith<KubeException>("$code $message, write $index") { write(api.client(credentials = source).writer(check)) }
                assertEquals(1, api.seen.size, "$code $message, write $index: sent once")
                assertEquals(1, check.seen.size, "$code $message, write $index: asked once")
            }
        }
    }

    @Test
    fun aCheckThatTurnsFalseWhileTheCredentialSourceWaitsSendsNothing() = runTest {
        val api = MockApi(this)
        var allowed = true
        val events = ArrayList<String>()
        val slow = object : CredentialSource {
            override suspend fun credentials(): Credentials {
                events += "credentials"
                delay(10_000)
                allowed = false
                return Credentials.Bearer(Secret("token-1"))
            }

            override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
        }
        val check = SendCheck {
            events += "check"
            allowed
        }
        assertFailsWith<KubeException.NotSent> { api.client(credentials = slow).writer(check).delete(web) }
        assertEquals(listOf("credentials", "check"), events, "asked after the credentials, not before")
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun aCheckThatThrowsCountsAsARefusal() = runTest {
        val api = MockApi(this)
        val thrown = IllegalStateException("the ticket store is gone")
        val error = assertFailsWith<KubeException.NotSent> { api.client().writer { throw thrown }.delete(web) }
        assertEquals(NotSentReason.CHECK_FAILED, error.reason)
        assertSame(thrown, error.cause)
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun aCancellationFromTheCheckStaysACancellation() = runTest {
        val api = MockApi(this)
        val error = assertFailsWith<CancellationException> {
            api.client().writer { throw CancellationException("stop") }.delete(web)
        }
        assertEquals("stop", error.message)
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun anErrorFromTheCheckPropagatesUnchangedAndNothingIsSent() = runTest {
        val api = MockApi(this)
        val assertion = AssertionError("a test's own assertion")
        // The same error, or the copy that coroutines' stack trace recovery makes of it; never a NotSent.
        assertEquals(assertion.message, assertFailsWith<AssertionError> { api.client().writer { throw assertion }.delete(web) }.message)
        assertFailsWith<NotImplementedError> { api.client().writer { TODO("no policy yet") }.delete(web) }
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun aRefusalIsNotTheCredentialSourcesBusiness() = runTest {
        // A refused attempt is never a 401: the credential source is not asked again, and no login follows.
        var refreshed = 0
        val source = object : CredentialSource {
            override suspend fun credentials(): Credentials = Credentials.Bearer(Secret("token-1"))

            override suspend fun onUnauthorized(rejected: Credentials): Credentials {
                refreshed++
                return Credentials.Bearer(Secret("token-2"))
            }
        }
        val api = MockApi(this)
        assertFailsWith<KubeException.NotSent> { api.client(credentials = source).writer(Recording(false)).delete(web) }
        assertEquals(0, refreshed)
    }

    @Test
    fun argumentsAreRefusedBeforeTheCheck() = runTest {
        val api = MockApi(this)
        val check = Recording(true)
        val writer = api.client().writer(check)
        val truncated = KubeObject.parse(DEPLOYMENT).let { KubeObject(it.raw, truncated = true) }
        assertFailsWith<IllegalArgumentException> { writer.create(deployments.inNamespace("shop"), truncated) }
        assertFailsWith<InvalidPathException> { writer.create(deployments.allNamespaces(), KubeObject.parse(DEPLOYMENT)) }
        assertFailsWith<InvalidPathException> { writer.deleteCollection(deployments.allNamespaces()) }
        assertTrue(check.seen.isEmpty())
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun theWriterOfAClosedClientFailsAsTheClientDoesBeforeTheCheck() = runTest {
        val api = MockApi(this)
        val client = api.client()
        val check = Recording(true)
        val writer = client.writer(check)
        client.close()
        assertFalse(assertFailsWith<KubeClientClosedException> { writer.delete(web) }.maybeSent)
        assertFalse(assertFailsWith<KubeClientClosedException> { client.writer(check).delete(web) }.maybeSent)
        assertTrue(check.seen.isEmpty())
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun readsNeverAskTheCheck() = runTest {
        val api = MockApi(this).json(pod("a")).json(podList("2", null, "a"))
        val check = Recording(false)
        val client = api.client()
        client.writer(check)
        client.get(pods.obj("a", "shop"))
        client.list(pods.inNamespace("shop"))
        assertTrue(check.seen.isEmpty())
        assertEquals(2, api.seen.size)
    }

    @Test
    fun withoutACheckEveryAttemptIsAllowed() = runTest {
        val api = MockApi(this).json(DEPLOYMENT)
        api.client().writer().delete(web)
        assertEquals(1, api.seen.size)
    }

    @Test
    @OptIn(KubeClientImplementation::class)
    fun aClientOfItsOwnWritesOnlyAsAProvider() = runTest {
        val real = MockApi(this).client()
        val plain = object : KubeClient by real {}
        val error = assertFailsWith<IllegalArgumentException> { plain.writer() }
        assertTrue("cannot write" in error.message.orEmpty())
        val writer = real.writer()
        val provider = object : KubeClient by real, KubeWriterProvider {
            override fun writer(check: SendCheck) = writer
        }
        assertSame(writer, provider.writer(SendCheck.Always))
        assertSame(writer, (provider as KubeClient).writer())
    }

    @Test
    fun aReviewIsAPostToItsPathAndAsksNoCheck() = runTest {
        val review = """{"apiVersion":"authorization.k8s.io/v1","kind":"SelfSubjectAccessReview",""" +
            """"spec":{"resourceAttributes":{"verb":"delete","resource":"pods","namespace":"shop"}}}"""
        val api = MockApi(this)
        repeat(3) { api.json(review.dropLast(1) + ""","status":{"allowed":true}}""", 201) }
        val client = api.client()
        val answers = ReviewResource.entries.map { client.review(it, KubeObject.parse(review)) }
        assertEquals(
            listOf(
                "$BASE/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
                "$BASE/apis/authorization.k8s.io/v1/selfsubjectrulesreviews",
                "$BASE/apis/authentication.k8s.io/v1/selfsubjectreviews",
            ),
            api.seen.map { it.toString().substringAfter(' ') },
        )
        assertTrue(api.seen.all { it.method == "POST" && it.body == review && it.contentType == "application/json" })
        assertTrue(answers.all { """"status":{"allowed":true}""" in it.raw.toString() })
        val truncated = KubeObject(KubeObject.parse(review).raw, truncated = true)
        assertFailsWith<IllegalArgumentException> { client.review(ReviewResource.SELF_SUBJECT_REVIEWS, truncated) }
        assertEquals(3, api.seen.size)
    }

    @Test
    fun aSourceThatNeedsALoginFailsBeforeTheCheck() = runTest {
        // A source that needs a login fails before the check: nothing is asked, nothing is sent.
        val api = MockApi(this)
        val check = Recording(true)
        val login = object : CredentialSource {
            override suspend fun credentials(): Credentials = Credentials.LoginRequired("expired")

            override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
        }
        val error = assertFailsWith<KubeException.Unauthenticated> { api.client(credentials = login).writer(check).delete(web) }
        assertEquals(UnauthenticatedReason.LOGIN_REQUIRED, error.reason)
        assertTrue(check.seen.isEmpty())
        assertTrue(api.seen.isEmpty())
    }
}
