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
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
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

/** A credential source that hands out `token-1`, and `token-2` after a 401. */
private class Refreshing : CredentialSource {
    override suspend fun credentials(): Credentials = Credentials.Bearer(Secret("token-1"))

    override suspend fun onUnauthorized(rejected: Credentials): Credentials = Credentials.Bearer(Secret("token-2"))
}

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
        val writer = api.client(MockApi.fastConfig().copy(defaultFieldManager = "pock8s")).writer(check)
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
    fun theCheckSeesTheClientsTrust() = runTest {
        // Two CERTIFICATE blocks whose DER is "abc" and "a": their SHA-256 are the test vectors of FIPS 180-2.
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val a = "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb"
        val bundle = "# the cluster CA\n-----BEGIN CERTIFICATE-----\nYWJj\n-----END CERTIFICATE-----\n" +
            "-----BEGIN CERTIFICATE-----\r\nYQ==\r\n-----END CERTIFICATE-----\n"
        val pin = Sha256Fingerprint.parse("11".repeat(32))
        val https = ServerEndpoint.parse("https://10.0.0.1:6443")

        @OptIn(InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        val cases = listOf(
            https to TlsConfig() to ConnectionTrust(TrustKind.SYSTEM_ROOTS),
            https to TlsConfig(TlsTrust.CustomCa(bundle)) to ConnectionTrust(TrustKind.CUSTOM_CA, listOf(abc, a)),
            https to TlsConfig(TlsTrust.Pinned(setOf(pin), TlsTrust.CustomCa(bundle))) to
                ConnectionTrust(TrustKind.CUSTOM_CA, listOf(abc, a), setOf(pin.hex)),
            https to TlsConfig(TlsTrust.Pinned(setOf(pin))) to ConnectionTrust(TrustKind.SYSTEM_ROOTS, pinnedCaSpkiSha256 = setOf(pin.hex)),
            https to TlsConfig(insecure) to ConnectionTrust(TrustKind.INSECURE_SKIP_VERIFY),
            ServerEndpoint.parse("http://10.0.0.1:8080", allowInsecureHttp = true) to TlsConfig() to ConnectionTrust(TrustKind.PLAIN_HTTP),
        )
        for ((connection, expected) in cases) {
            val (endpoint, tls) = connection
            val api = MockApi(this).status(429, "TooManyRequests", "slow down", "Retry-After" to "1").json(DEPLOYMENT)
            val check = Recording(true)
            val connection = ClusterConnection(endpoint, tls, NoCredentialSource)
            KtorKubeClient(connection, api.engine, MockApi.fastConfig(), Random(7)).writer(check).delete(web)
            assertEquals(listOf(expected, expected), check.seen.map { it.trust }, "every attempt, from $tls")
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
    fun aRetryAfter429AsksAgainAfterTheWait() = runTest {
        val api = MockApi(this).status(429, "TooManyRequests", "slow down", "Retry-After" to "3")
        val askedAt = ArrayList<Long>()
        val check = SendCheck { write ->
            askedAt += currentTime
            write.attempt == 1
        }
        val error = assertFailsWith<KubeException.NotSent> { api.client().writer(check).delete(web) }
        assertEquals(NotSentReason.REFUSED to 2, error.reason to error.attempt)
        assertEquals(listOf(0L, 3_000L), askedAt, "the second time after the Retry-After")
        assertEquals(1, api.seen.size, "the second attempt was not sent")
        assertEquals(429, assertIs<KubeException.Api>(error.suppressedExceptions.single()).status.code)
    }

    @Test
    fun aRetryAfter401AsksAgainWithTheNewCredentials() = runTest {
        val api = MockApi(this).status(401, "Unauthorized").json(DEPLOYMENT)
        val check = Recording(true)
        api.client(credentials = Refreshing()).writer(check).patch(web, Patch.Merge("{}"))
        assertEquals(listOf(1, 2), check.seen.map { it.attempt }, "the retry after a 401 is an attempt of its own")
        assertEquals(listOf("Bearer token-1", "Bearer token-2"), api.seen.map { it.headers[HttpHeaders.Authorization] })

        val refused = MockApi(this).status(401, "Unauthorized")
        val error = assertFailsWith<KubeException.NotSent> {
            refused.client(credentials = Refreshing()).writer(Recording(true, false)).patch(web, Patch.Merge("{}"))
        }
        assertEquals(2, error.attempt)
        assertEquals(1, refused.seen.size)
        assertEquals(401, assertIs<KubeException.Api>(error.suppressedExceptions.single()).status.code)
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
        val api = MockApi(this).status(429, "TooManyRequests", "later", "Retry-After" to "1").json(DEPLOYMENT)
        api.client().writer().delete(web)
        assertEquals(2, api.seen.size)
    }

    @Test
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
