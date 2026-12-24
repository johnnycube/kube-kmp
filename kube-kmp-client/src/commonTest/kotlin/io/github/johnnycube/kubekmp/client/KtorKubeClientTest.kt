package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.MockApi.Companion.BASE
import io.github.johnnycube.kubekmp.client.MockApi.Companion.TOKEN
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.HttpMethod
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.engine.ClientEngineClosedException
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.respondRedirect
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)

/** Request mapping, credentials, retries and error handling of [KtorKubeClient] against a scripted MockEngine. */
class KtorKubeClientTest {
    @Test
    fun getAppendsThePathToTheBasePathAndSendsTheToken() = runTest {
        val api = MockApi(this).json(pod("a"))
        val obj = api.client().get(pods.obj("a", "shop"))
        assertEquals("a", obj.name)
        val request = api.seen.single()
        assertEquals("GET", request.method)
        assertEquals("$BASE/api/v1/namespaces/shop/pods/a", request.path)
        assertEquals("kube.example", request.url.host)
        assertEquals(6443, request.url.port)
        assertEquals("Bearer $TOKEN", request.headers["Authorization"])
        assertEquals("application/json", request.headers["Accept"])
        val agent = request.headers["User-Agent"].orEmpty()
        assertTrue(Regex("""kube-kmp/\d+\.\d+\.\d+(-[A-Za-z0-9.]+)?""").matches(agent), agent)
    }

    @Test
    fun listSendsTheDefaultPageLimitAndDecodesTheContinueToken() = runTest {
        val api = MockApi(this).json(podList("10", "next-1", "a", "b"))
        val page = api.client().list(deployments.inNamespace("shop"), ListOptions(labelSelector = "app=web"))
        assertEquals(listOf("a", "b"), page.items.map { it.name })
        assertEquals("10", page.resourceVersion)
        assertEquals("next-1", page.continueToken)
        assertEquals("$BASE/apis/apps/v1/namespaces/shop/deployments", api.seen.single().path)
        assertEquals("app", api.seen.single().url.parameters["labelSelector"]?.substringBefore('='))
        assertEquals("500", api.seen.single().url.parameters["limit"])
    }

    @Test
    fun aServerThatRepeatsItsContinueTokenDoesNotKeepListAllGoingForEver() = runTest {
        val api = MockApi(this).json(podList("1", "t", "a")).json(podList("1", "t", "b"))
        assertFailsWith<KubeException.Decode> { api.client().listAll(pods.allNamespaces()) }
        assertEquals(2, api.seen.size)
    }

    @Test
    fun listAllFollowsContinueTokensAndRestartsWhenOneExpires() = runTest {
        val api = MockApi(this)
            .json(podList("10", "c1", "a"))
            .status(410, "Expired", "continue token expired")
            .json(podList("20", "c2", "a"))
            .json(podList("20", null, "b"))
        val all = api.client().listAll(pods.allNamespaces())
        assertEquals(listOf("a", "b"), all.items.map { it.name })
        assertEquals("20", all.resourceVersion)
        assertEquals(listOf(null, "c1", null, "c2"), api.seen.map { it.url.parameters["continue"] })
        assertEquals("$BASE/api/v1/pods", api.seen.first().path)
    }

    @Test
    fun writesUseTheirVerbContentTypeBodyAndDefaultFieldManager() = runTest {
        val api = MockApi(this).json(pod("a"), 201).json(pod("a", "2")).json(pod("a", "3")).json(pod("a", "4"))
        val client = api.client(MockApi.fastConfig(defaultFieldManager = "pock8s"))
        val target = pods.obj("a", "shop")
        client.writer().create(pods.inNamespace("shop"), KubeObject.parse(pod("a")))
        client.writer().update(target, KubeObject.parse(pod("a")), UpdateOptions(WriteOptions(dryRun = true)))
        client.writer().patch(target, Patch.Merge("""{"metadata":{"labels":{"x":"y"}}}"""))
        client.writer().patch(target, Patch.Apply("kind: Pod", fieldManager = "apply-manager", force = true))
        val (create, update, merge, apply) = api.seen
        assertEquals("POST", create.method)
        assertEquals("$BASE/api/v1/namespaces/shop/pods", create.path)
        assertEquals("pock8s", create.url.parameters["fieldManager"])
        assertEquals("a", KubeObject.parse(create.body!!).name)
        assertEquals("PUT", update.method)
        assertEquals("All", update.url.parameters["dryRun"])
        assertEquals("PATCH", merge.method)
        assertTrue(merge.contentType.orEmpty().startsWith("application/merge-patch+json"))
        assertEquals("""{"metadata":{"labels":{"x":"y"}}}""", merge.body)
        assertTrue(apply.contentType.orEmpty().startsWith("application/apply-patch+yaml"))
        assertEquals("apply-manager", apply.url.parameters["fieldManager"])
        assertEquals("true", apply.url.parameters["force"])
    }

    @Test
    fun deleteTellsAStatusFromAnObjectStillTerminating() = runTest {
        val api = MockApi(this)
            .json("""{"kind":"Status","apiVersion":"v1","status":"Success","details":{"name":"a"}}""")
            .json(pod("b"), 202)
            .json("""{"kind":"Status","status":"Success"}""")
        val client = api.client()
        val gone = client.writer().delete(pods.obj("a", "shop"), DeleteOptions(propagationPolicy = PropagationPolicy.FOREGROUND))
        assertIs<DeleteResult.Deleted>(gone)
        assertEquals(200, gone.status.code)
        assertIs<DeleteResult.Object>(client.writer().delete(pods.obj("b", "shop")))
        client.writer().deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "tmp=1", limit = null))
        assertEquals("DELETE", api.seen[0].method)
        assertTrue(api.seen[0].body.orEmpty().contains("Foreground"))
        assertEquals("$BASE/api/v1/namespaces/shop/pods", api.seen[2].path)
        assertEquals("tmp=1", api.seen[2].url.parameters["labelSelector"])
    }

    @Test
    fun errorsTakeTheCodeFromTheStatusLineNotFromTheBody() = runTest {
        val body = """{"kind":"Status","status":"Failure","reason":"NotFound","message":"pods \"a\" not found","code":200}"""
        val api = MockApi(this).json(body, 404)
        val error = assertFailsWith<KubeException.Api> { api.client().get(pods.obj("a", "shop")) }
        assertEquals(404, error.code)
        assertTrue(error.isNotFound)
        assertEquals("pods \"a\" not found", error.status.message)
    }

    @Test
    fun anErrorWithoutAStatusBodyStillCarriesTheCode() = runTest {
        val api = MockApi(this).reply { respondError(HttpStatusCode.Forbidden, "<html>nope</html>") }
        val error = assertFailsWith<KubeException.Api> { api.client().get(pods.obj("a", "shop")) }
        assertTrue(error.isForbidden)
        assertTrue("html" !in error.message.orEmpty())
    }

    @Test
    fun a401IsRetriedOnceWithTheCredentialsFromOnUnauthorized() = runTest {
        val source = RotatingSource()
        val api = MockApi(this).status(401, "Unauthorized").json(pod("a"))
        assertEquals("a", api.client(credentials = source).get(pods.obj("a", "shop")).name)
        assertEquals(listOf("Bearer t1", "Bearer t2"), api.seen.map { it.headers["Authorization"] })
        assertEquals(1, source.unauthorizedCalls)
    }

    @Test
    fun aSecond401EndsInRejectedWithoutALoop() = runTest {
        val source = RotatingSource()
        val api = MockApi(this).status(401, "Unauthorized").status(401, "Unauthorized")
        val error = assertFailsWith<KubeException.Unauthenticated> { api.client(credentials = source).get(pods.obj("a", "shop")) }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertEquals(2, api.seen.size)
        assertEquals(1, source.unauthorizedCalls)
    }

    @Test
    fun aStaticTokenRejectedWith401IsNotRetried() = runTest {
        val api = MockApi(this).status(401, "Unauthorized")
        val error = assertFailsWith<KubeException.Unauthenticated> { api.client().get(pods.obj("a", "shop")) }
        assertEquals(UnauthenticatedReason.REJECTED, error.reason)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun aTokenIsNeverSentOverHttp() = runTest {
        val api = MockApi(this)
        val error = assertFailsWith<KubeException.Transport> {
            api.client(endpoint = ServerEndpoint.parse("http://homelab.local:8080", allowInsecureHttp = true)).get(pods.obj("a", "shop"))
        }
        assertEquals(TransportFailure.InsecureTransportRefused, error.failure)
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun anOptedInHttpClusterWithoutCredentialsIsServed() = runTest {
        val api = MockApi(this).json(pod("a"))
        val endpoint = ServerEndpoint.parse("http://homelab.local:8080", allowInsecureHttp = true)
        val client = api.client(credentials = NoCredentialSource, endpoint = endpoint)
        assertEquals("a", client.get(pods.obj("a", "shop")).name)
        assertNull(api.seen.single().headers["Authorization"])
        assertEquals("http", api.seen.single().url.protocol.name)
    }

    @Test
    fun tooManyRequestsIsRetriedAfterRetryAfterForReadsAndNeverForWrites() = runTest {
        val api = MockApi(this).status(429, "TooManyRequests", "slow down", "Retry-After" to "3").json(pod("a"))
        val started = currentTime
        assertEquals("a", api.client().get(pods.obj("a", "shop")).name)
        assertEquals(2, api.seen.size)
        assertTrue(currentTime - started >= 3_000, "waited ${currentTime - started} ms")

        // A write's 429 is its answer: an admission webhook may refuse with it, and would run again on a resend.
        val writes = MockApi(this).status(429, "TooManyRequests", "slow down", "Retry-After" to "3").json(pod("a"))
        val error = assertFailsWith<KubeException.Api> {
            writes.client().writer().create(pods.inNamespace("shop"), KubeObject.parse(pod("a")))
        }
        assertTrue(error.isTooManyRequests)
        assertEquals(3L, error.retryAfterSeconds)
        assertEquals(1, writes.seen.size)
    }

    @Test
    fun serverErrorsAreRetriedForReadsOnly() = runTest {
        val reads = MockApi(this).status(503, "ServiceUnavailable").status(503, "ServiceUnavailable").json(pod("a"))
        assertEquals("a", reads.client().get(pods.obj("a", "shop")).name)
        assertEquals(3, reads.seen.size)

        val writes = MockApi(this).status(503, "ServiceUnavailable")
        assertFailsWith<KubeException.Api> { writes.client().writer().create(pods.inNamespace("shop"), KubeObject.parse(pod("a"))) }
        assertEquals(1, writes.seen.size)
    }

    @Test
    fun aRetryAfterBeyondTheLimitIsNotWaitedFor() = runTest {
        val api = MockApi(this).status(429, "TooManyRequests", "later", "Retry-After" to "3600")
        val error = assertFailsWith<KubeException.Api> { api.client().get(pods.obj("a", "shop")) }
        assertEquals(3600L, error.retryAfterSeconds)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun redirectsAreRefusedAndNotFollowed() = runTest {
        val api = MockApi(this).reply { respondRedirect("https://evil.example/steal") }
        val error = assertFailsWith<KubeException.Transport> { api.client().get(pods.obj("a", "shop")) }
        assertEquals(TransportFailure.RedirectRefused, error.failure)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun bodiesLargerThanTheLimitFail() = runTest {
        val limits = TransportLimits(maxBodyBytes = 1_000)
        val api = MockApi(this).json(podList("1", null, *Array(40) { "pod-$it" }))
        val client = api.client(MockApi.fastConfig(TransportConfig(limits = limits)))
        val error = assertFailsWith<KubeException.Transport> { client.list(pods.inNamespace("shop")) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), error.failure)
    }

    @Test
    fun aBodyWithoutLengthIsCountedWhileReading() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client(MockApi.fastConfig(TransportConfig(limits = TransportLimits(maxBodyBytes = 1_000))))
        body.raw("{\"items\":[" + "1,".repeat(2_000))
        body.end()
        val error = assertFailsWith<KubeException.Transport> { client.list(pods.inNamespace("shop")) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), error.failure)
    }

    @Test
    fun aListATableOrARawGetTakesASmallerLimitOfItsOwn() = runTest {
        val page = podList("1", null, *Array(40) { "pod-$it" })
        val api = MockApi(this).json(page).json(page).json(page).json(page).json(page)
        val client = api.client()
        val small = ListOptions(maxBodyBytes = 1_000)
        val list = assertFailsWith<KubeException.Transport> { client.list(pods.inNamespace("shop"), small) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), list.failure)
        val table = assertFailsWith<KubeException.Transport> { client.listTable(pods.inNamespace("shop"), small) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), table.failure)
        val raw = assertFailsWith<KubeException.Transport> { client.getRaw(RawGet.of(listOf("api", "v1", "pods"), maxBodyBytes = 1_000)) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), raw.failure)
        assertEquals(3, api.seen.size, "a body that is too large is not tried again")
        // Enough room reads the page; the client's own limit stays the ceiling.
        assertEquals(40, client.list(pods.inNamespace("shop"), ListOptions(maxBodyBytes = page.length.toLong())).items.size)
        val tight = api.client(MockApi.fastConfig(TransportConfig(limits = TransportLimits(maxBodyBytes = 500))))
        val capped = assertFailsWith<KubeException.Transport> { tight.list(pods.inNamespace("shop"), ListOptions(maxBodyBytes = 100_000)) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 500), capped.failure)
    }

    @Test
    fun theEventListenerSeesRedactedHeadersAndNoQuery() = runTest {
        val events = ArrayList<HttpEvent>()
        val api = MockApi(this).json(podList("1", null, "a"))
        api.client(listener = { events += it }).list(pods.inNamespace("shop"), ListOptions(labelSelector = "secret=label"))
        val event = events.single()
        assertEquals(HttpMethod.GET, event.method)
        assertEquals(200, event.status)
        assertEquals("/api/v1/namespaces/shop/pods", event.path)
        assertEquals("***", event.requestHeaders.single { it.first.equals("Authorization", ignoreCase = true) }.second)
        assertTrue(TOKEN !in event.toString() + event.requestHeaders.toString())
        assertTrue("secret" !in event.toString())
    }

    @Test
    fun rawGetReturnsTheBodyAndContentType() = runTest {
        val api = MockApi(this).json("""{"openapi":"3.0.0"}""")
        val raw = api.client().getRaw(RawGet.of(listOf("openapi", "v3")))
        assertEquals(200, raw.status)
        assertEquals("""{"openapi":"3.0.0"}""", raw.text())
        assertTrue(raw.contentType.orEmpty().startsWith("application/json"))
        assertEquals("$BASE/openapi/v3", api.seen.single().path)
    }

    @Test
    fun serverVersionReadsVersion() = runTest {
        val api = MockApi(this).json("""{"major":"1","minor":"37","gitVersion":"v1.37.3+k3s1","platform":"linux/amd64"}""")
        val version = api.client().serverVersion()
        assertEquals(37, version.minorNumber)
        assertEquals("$BASE/version", api.seen.single().path)
    }

    @Test
    fun callsAfterCloseFail() = runTest {
        val client = MockApi(this).client()
        client.close()
        assertFalse(assertFailsWith<KubeClientClosedException> { client.get(pods.obj("a", "shop")) }.maybeSent, "nothing was sent")
    }

    @Test
    fun anEngineClosedUnderTheClientIsAClosedClient() = runTest {
        val api = MockApi(this)
        repeat(4) { api.reply { throw ClientEngineClosedException() } }
        val client = api.client()
        val calls = listOf<suspend () -> Unit>(
            { client.get(pods.obj("a", "shop")) },
            { client.watch(pods.inNamespace("shop")).collect { } },
            { client.logs(pods.obj("a", "shop"), LogOptions()).collect { } },
            { client.writer().create(pods.inNamespace("shop"), KubeObject.parse(pod("a"))) },
        )
        for (call in calls) assertFalse(assertFailsWith<KubeClientClosedException> { call() }.maybeSent, "nothing was sent")
        assertEquals(4, api.seen.size, "not tried again")
    }

    @Test
    fun aRequestTheEngineGaveUpIsALostConnectionAndNoCancellation() = runTest {
        val api = MockApi(this)
        repeat(3) { api.reply { throw CancellationException("the engine's own") } }
        val error = assertFailsWith<KubeException.Transport> { api.client().watch(pods.inNamespace("shop")).collect { } }
        assertEquals(TransportFailure.ConnectionLost, error.failure)
    }

    @Test
    fun aRequestThatCannotBeBuiltFailsWithoutTheToken() = runTest {
        val original = IllegalArgumentException("Header value 'Bearer $TOKEN' has an illegal character", RuntimeException(TOKEN))
        original.addSuppressed(IllegalStateException(TOKEN))
        val error = assertFailsWith<KubeException.Transport> { buildingRequest { throw original } }
        assertIs<TransportFailure.Protocol>(error.failure)
        assertNull(error.cause)
        assertEquals(emptyList(), error.suppressedExceptions)
        assertFalse(TOKEN in error.stackTraceToString() + error)
    }

    @Test
    fun anErrorOfAStreamDoesNotWaitForABodyThatStalls() = runTest {
        for (code in listOf(500, 410, 404)) {
            val api = MockApi(this).stream(WatchBody().channel, code)
            val error = assertFailsWith<KubeException.Api> { api.client().watch(pods.inNamespace("shop")).collect { } }
            assertEquals(code, error.code)
            assertEquals(code == 410, error.isGone)
        }
        val stalled = MockApi(this).stream(WatchBody().channel, 401)
        assertFailsWith<KubeException.Unauthenticated> { stalled.client().watch(pods.inNamespace("shop")).collect { } }
    }

    @Test
    fun aDeclaredLengthReservesNoMemoryAndTheLargestLimitsDoNotOverflow() = runTest {
        assertEquals("abc", BoundedBody.read(ByteReadChannel("abc"), Long.MAX_VALUE, 2_000_000_000).decodeToString())
        assertNull(BoundedBody.readOrNull(ByteReadChannel("abc"), 100, 101))
        val lines = LogLineFramer(Int.MAX_VALUE, timestamps = false).push("2026-01-01T00:00:00Z hello\n".encodeToByteArray())
        assertEquals("hello", lines.single().text)
    }

    @Test
    fun watchEventsAreSeenWhileTheStreamIsOpen() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client()
        val received = ArrayList<WatchEvent<KubeObject>>()
        body.line(event("ADDED", "a"))
        body.end()
        client.watch(pods.inNamespace("shop")).collect { received += it }
        assertIs<WatchEvent.Added<KubeObject>>(received.single())
        assertEquals("true", api.seen.single().url.parameters["watch"])
    }

    private class RotatingSource : CredentialSource {
        var unauthorizedCalls = 0
        private var current = 1

        override suspend fun credentials(): Credentials = Credentials.Bearer(Secret("t$current"))

        override suspend fun onUnauthorized(rejected: Credentials): Credentials {
            unauthorizedCalls++
            current++
            return Credentials.Bearer(Secret("t$current"))
        }
    }
}
