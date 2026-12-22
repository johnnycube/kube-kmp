package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.cio.CIO
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [SendGateInterceptor] and [SendGates]: a request with a gate leaves only when its gate says yes, without the header. */
class SendGatesTest {
    private val server = MockWebServer().apply { start() }
    private val client = client(withClientCertificate = false)

    private fun client(withClientCertificate: Boolean) =
        OkHttpClient.Builder().addInterceptor(SendGateInterceptor(withClientCertificate)).retryOnConnectionFailure(false).build()

    @AfterTest
    fun tearDown() = server.close()

    private fun call(vararg ids: String) {
        val request = Request.Builder().url(server.url("/x")).header(SendGates.MARK_HEADER, SendGates.apiMark(""))
            .apply { ids.forEach { addHeader(SendGates.HEADER, it) } }.build()
        client.newCall(request).execute().close()
    }

    @Test
    fun anOpenGateLetsTheRequestOutWithoutTheHeader() {
        server.enqueue(MockResponse())
        var asked = 0
        SendGates.open {
            asked++
            true
        }.use { call(it.id) }
        assertEquals(1, asked)
        assertNull(server.takeRequest().headers[SendGates.HEADER])
    }

    @Test
    fun aClosedOrUnknownOrThrowingGateSendsNothing() {
        val no = SendGates.open { false }
        val throwing = SendGates.open { error("broken") }
        val closed = SendGates.open { true }.also { it.close() }
        for (id in listOf(no.id, throwing.id, closed.id, "g-unknown")) {
            assertFailsWith<SendGateClosedException> { call(id) }
        }
        val two = SendGates.open { true }
        assertFailsWith<IOException> { call(two.id, two.id) }
        listOf(no, throwing, two).forEach { it.close() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aGateIsAskedOnceSoARequestSentAgainWithItsIdIsRefused() {
        server.enqueue(MockResponse())
        server.enqueue(MockResponse())
        var asked = 0
        SendGates.open {
            asked++
            true
        }.use { gate ->
            call(gate.id)
            assertFailsWith<SendGateClosedException> { call(gate.id) }
        }
        assertEquals(1 to 1, asked to server.requestCount)
    }

    /** Sends [method] to [path] as a Kubernetes client of a server at [base] does, with [gate] if any. */
    private fun marked(
        method: String,
        path: String,
        base: String = "",
        gate: String? = null,
        upgrade: Boolean = false,
        mark: String? = SendGates.apiMark(base),
        headers: List<Pair<String, String>> = emptyList(),
        via: OkHttpClient = client,
    ) {
        val body = if (method == "GET" || method == "HEAD") null else "{}".toRequestBody()
        val request = Request.Builder().url(server.url(path)).method(method, body)
            .apply { if (mark != null) header(SendGates.MARK_HEADER, mark) }
            .apply { if (gate != null) header(SendGates.HEADER, gate) }
            .apply { if (upgrade) header("Upgrade", "websocket") }
            .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
            .build()
        via.newCall(request).execute().close()
    }

    @Test
    fun theFenceLetsAMarkedRequestLeaveWithoutAGateOnlyAsARead() {
        repeat(5) { server.enqueue(MockResponse()) }
        marked("GET", "/api/v1/namespaces/shop/configmaps")
        marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
        marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews")
        marked("POST", "/k8s/clusters/c-1/apis/authentication.k8s.io/v1/selfsubjectreviews", base = "/k8s/clusters/c-1")
        assertEquals(4, server.requestCount)
        assertNull(server.takeRequest().headers[SendGates.MARK_HEADER], "the mark never leaves the engine")

        for ((method, path) in listOf(
            "DELETE" to "/api/v1/namespaces/shop/configmaps/web",
            "PUT" to "/api/v1/namespaces/shop/configmaps/web",
            "PATCH" to "/api/v1/namespaces/shop/configmaps/web",
            "POST" to "/api/v1/namespaces/shop/configmaps",
            "POST" to "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews?dryRun=All",
            "POST" to "/api/v1/namespaces/shop/services/web/proxy/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
            "HEAD" to "/version",
            // Into a pod or a node, also behind an encoded slash, which the server decodes before it routes.
            "GET" to "/api/v1/namespaces/shop/services/web/proxy/shutdown",
            "GET" to "/api/v1/nodes/n1/proxy/metrics",
            "GET" to "/api/v1/namespaces/shop/pods/web/exec?command=ls",
            "GET" to "/api/v1/namespaces/shop/pods/web%2Fattach",
            "GET" to "/api/v1/proxy/namespaces/shop/services/web",
            "GET" to "/apis/example.com/v1/namespaces/shop/widgets/w/portforward",
        )) {
            assertFailsWith<SendFenceException>("$method $path") { marked(method, path) }
        }
        // A review path of another base, and an upgrade.
        assertFailsWith<SendFenceException> { marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews", base = "/k8s") }
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/pods/web/exec", upgrade = true) }
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/pods", upgrade = true) }
        // A GET that asks to be taken for another method.
        for (name in listOf("X-HTTP-Method-Override", "X-HTTP-Method", "X-Method-Override")) {
            assertFailsWith<SendFenceException> {
                marked("GET", "/api/v1/namespaces/shop/configmaps/web", headers = listOf(name to "DELETE"))
            }
        }
        // Forged and unmarked: a mark is a random value of this process, not the header's name.
        for (mark in listOf(null, "", "api", "api  ", "api 00 ", "api 0 base=", "oidc 00")) {
            assertFailsWith<SendFenceException>("mark $mark") { marked("GET", "/version", mark = mark) }
        }
        // Two marks, even two valid ones.
        assertFailsWith<SendFenceException> { marked("GET", "/version", headers = listOf(SendGates.MARK_HEADER to SendGates.apiMark(""))) }
        assertEquals(4, server.requestCount, "nothing refused was sent")

        // A write with a gate that says yes leaves; without one, or with one that says no, it does not.
        SendGates.open { true }.use { marked("DELETE", "/api/v1/namespaces/shop/configmaps/web", gate = it.id) }
        SendGates.open { false }.use {
            assertFailsWith<SendGateClosedException> { marked("DELETE", "/api/v1/namespaces/shop/configmaps/web", gate = it.id) }
        }
        assertEquals(5, server.requestCount)
    }

    @Test
    fun theServiceProxyMarkLetsOutOnlyAGetThroughAServiceProxy() {
        repeat(5) { server.enqueue(MockResponse()) }
        val proxy = SendGates.serviceProxyMark("")
        marked("GET", "/api/v1/namespaces/monitoring/services/prometheus:9090/proxy/api/v1/query?query=up", mark = proxy)
        marked("GET", "/api/v1/namespaces/monitoring/services/https:prometheus:web/proxy", mark = proxy)
        marked("GET", "/api/v1/namespaces/monitoring/services/https%3Aprometheus%3A/proxy/", mark = proxy)
        // What follows proxy is the workload's path, whatever its words.
        marked("GET", "/api/v1/namespaces/shop/services/web/proxy/exec", mark = proxy)
        marked(
            "GET",
            "/k8s/clusters/c-1/api/v1/namespaces/shop/services/web/proxy/metrics",
            mark = SendGates.serviceProxyMark("/k8s/clusters/c-1"),
        )
        assertEquals(5, server.requestCount)
        assertNull(server.takeRequest().headers[SendGates.MARK_HEADER], "the mark never leaves the engine")

        for ((method, path) in listOf(
            "POST" to "/api/v1/namespaces/shop/services/web/proxy/api/v1/query",
            // Names the API server would not route as a namespace and a Service, and too many parts.
            "GET" to "/api/v1/namespaces/Shop/services/web/proxy/x",
            "GET" to "/api/v1/namespaces/shop/services/1web/proxy/x",
            "GET" to "/api/v1/namespaces/shop/services/http:Web:80/proxy/x",
            "GET" to "/api/v1/namespaces/shop/services/a:web:80:x/proxy/x",
            "GET" to "/api/v1/namespaces/shop/services/%2E%2E/proxy/x",
            "DELETE" to "/api/v1/namespaces/shop/services/web/proxy/api/v1/admin/tsdb/delete_series",
            "PUT" to "/api/v1/namespaces/shop/services/web/proxy/x",
            "HEAD" to "/api/v1/namespaces/shop/services/web/proxy/x",
            // Not a Service proxy: a pod's, a node's, the old proxy path, another resource, a plain read.
            "GET" to "/api/v1/namespaces/shop/pods/web/proxy/metrics",
            "GET" to "/api/v1/nodes/n1/proxy/metrics",
            "GET" to "/api/v1/proxy/namespaces/shop/services/web",
            "GET" to "/api/v1/namespaces/shop/services/web",
            "GET" to "/api/v1/namespaces/shop/services/web/proxx/x",
            "GET" to "/apis/apps/v1/namespaces/shop/services/web/proxy/x",
            "GET" to "/api/v1/namespaces/shop/configmaps",
            // A dot segment after proxy, encoded so OkHttp keeps it: the server would clean it to another path.
            "GET" to "/api/v1/namespaces/shop/services/web/proxy/a/%2E%2E%2F%2E%2E/b",
        )) {
            assertFailsWith<SendFenceException>("$method $path") { marked(method, path, mark = proxy) }
        }
        // Another base, an upgrade, a method override, and the API mark on a Service proxy path.
        assertFailsWith<SendFenceException> {
            marked("GET", "/api/v1/namespaces/shop/services/web/proxy/x", mark = SendGates.serviceProxyMark("/k8s"))
        }
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/services/web/proxy/x", mark = proxy, upgrade = true) }
        assertFailsWith<SendFenceException> {
            val override = listOf("X-HTTP-Method-Override" to "POST")
            marked("GET", "/api/v1/namespaces/shop/services/web/proxy/x", mark = proxy, headers = override)
        }
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/services/web/proxy/x") }
        // A forged mark of the right shape.
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/services/web/proxy/x", mark = "proxy 00 base=") }
        assertEquals(5, server.requestCount, "nothing refused was sent")
    }

    @Test
    fun anUnmarkedRequestIsRefusedWhateverItIs() {
        // The review's P1: a DELETE through another HttpClient on the client's engine had no mark and left.
        for (method in listOf("GET", "POST", "DELETE")) {
            assertFailsWith<SendFenceException>(method) { marked(method, "/api/v1/namespaces/shop/configmaps/web", mark = null) }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theOidcMarkLetsOutGetAndPostWithoutABearerTokenOnAnEngineWithoutClientCertificate() {
        repeat(3) { server.enqueue(MockResponse()) }
        val oidc = SendGates.oidcMark()
        marked("GET", "/.well-known/openid-configuration", mark = oidc)
        val form = "Content-Type" to "application/x-www-form-urlencoded"
        marked("POST", "/token", mark = oidc, headers = listOf("Authorization" to "Basic Y2xpZW50OnNlY3JldA==", form))
        marked("POST", "/revoke", mark = oidc, headers = listOf(form))
        assertEquals(3, server.requestCount)
        assertNull(server.takeRequest().headers[SendGates.MARK_HEADER])
        assertFailsWith<SendFenceException> { marked("DELETE", "/api/v1/namespaces/shop/configmaps/web", mark = oidc) }
        assertFailsWith<SendFenceException> { marked("PUT", "/token", mark = oidc) }
        assertFailsWith<SendFenceException> {
            marked("POST", "/api/v1/namespaces/shop/configmaps", mark = oidc, headers = listOf("Authorization" to "Bearer token-1"))
        }
        assertFailsWith<SendFenceException> { marked("GET", "/x", mark = oidc, upgrade = true) }
        assertFailsWith<SendFenceException> {
            marked("POST", "/token", mark = oidc, headers = listOf(form), via = client(withClientCertificate = true))
        }
        // The client's mark lets out a GET on an engine with a client certificate.
        server.enqueue(MockResponse())
        marked("GET", "/version", via = client(withClientCertificate = true))
        assertEquals(4, server.requestCount)
    }

    /** The confirmation pass's R1: the decoded segments hid an encoded slash, an encoded letter and empty segments. */
    @Test
    fun aReviewPostMustBeExactlyTheReviewPathAsSent() {
        for ((path, base) in listOf(
            "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews%2F" to "",
            "/apis/authorization.k8s.io%2Fv1/selfsubjectaccessreviews" to "",
            "/apis/authorization.k8s.io/v1/%73elfsubjectaccessreviews" to "",
            "//apis/authorization.k8s.io/v1/selfsubjectaccessreviews" to "",
            "/apis//authorization.k8s.io/v1/selfsubjectaccessreviews" to "",
            "/k8s//apis/authorization.k8s.io/v1/selfsubjectaccessreviews" to "/k8s",
            "/k8s%2Fapis/authorization.k8s.io/v1/selfsubjectaccessreviews" to "/k8s",
        )) {
            assertFailsWith<SendFenceException>(path) { marked("POST", path, base = base) }
        }
        assertEquals(0, server.requestCount)
    }

    /** R2 and R3: every Authorization value counts, an OIDC POST is a form, and no cookie or method override. */
    @Test
    fun theOidcMarkChecksEveryAuthorizationValueAndOnlyLetsFormsPost() {
        val oidc = SendGates.oidcMark()
        fun raw(method: String, path: String, vararg headers: Pair<String, String>, type: String? = "application/x-www-form-urlencoded") {
            val body = if (method == "GET") null else "a=b".toRequestBody(type?.toMediaType())
            val request = Request.Builder().url(server.url(path)).method(method, body).header(SendGates.MARK_HEADER, oidc)
                .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
                .build()
            client.newCall(request).execute().close()
        }
        val refused = listOf<() -> Unit>(
            // Two Authorization headers, the bearer token first, and a bearer token after a comma.
            { raw("POST", "/api/v1/namespaces/shop/configmaps", "Authorization" to "Bearer token-1", "Authorization" to "Basic eDp5") },
            { raw("POST", "/api/v1/namespaces/shop/configmaps", "Authorization" to "Basic eDp5, Bearer token-1") },
            // Any body but a form, and no body.
            { raw("POST", "/api/v1/namespaces/shop/configmaps", type = "application/json") },
            { raw("POST", "/api/v1/namespaces/shop/configmaps", type = null) },
            { raw("POST", "/token", "Content-Type" to "application/json") },
            // A cookie, or a method override.
            { raw("POST", "/token", "Cookie" to "session=1") },
            { raw("GET", "/.well-known/openid-configuration", "Cookie" to "session=1") },
            { raw("POST", "/api/v1/namespaces/shop/configmaps/web", "X-HTTP-Method-Override" to "DELETE") },
        )
        refused.forEachIndexed { i, send -> assertFailsWith<SendFenceException>("case $i") { send() } }
        assertEquals(0, server.requestCount)
        repeat(2) { server.enqueue(MockResponse()) }
        raw("POST", "/token", "Authorization" to "Basic Y2xpZW50OnNlY3JldA==")
        raw("POST", "/revoke", type = "application/x-www-form-urlencoded; charset=UTF-8")
        assertEquals(2, server.requestCount)
    }

    @Test
    fun gateIdsAndMarksAreRandom() {
        val ids = List(3) { SendGates.open { true }.use { it.id } }
        assertEquals(3, ids.toSet().size)
        assertTrue(ids.all { it.length == 32 }, ids.toString())
        assertTrue(SendGates.apiMark("/b").matches(Regex("api [0-9a-f]{32} base=/b")))
        assertTrue(SendGates.oidcMark().matches(Regex("oidc [0-9a-f]{32}")))
    }

    @Test
    fun aFenceRefusalIsToldApartFromATransportFailure() {
        val refused = assertFailsWith<SendFenceException> { marked("DELETE", "/x") }
        assertTrue(EngineErrors.refusedByFence(refused))
        assertTrue(EngineErrors.refusedByFence(IllegalStateException("wrapped", refused)))
        assertNull(EngineErrors.classify(refused), "never ConnectionLost")
        assertFalse(EngineErrors.refusedByFence(IOException("broken pipe")))
        assertFalse(EngineErrors.refusedByFence(SendGateClosedException()))
    }

    @Test
    fun onlyTheOkHttpEnginesOfTheFactoryAreCovered() {
        val spec = EngineSpec(TlsConfig(), Timeouts(), TransportLimits())
        OkHttpEngineFactory().create(spec).use { assertTrue(SendGates.covers(it)) }
        PlainHttpEngineFactory().create(spec).use { assertFalse(SendGates.covers(it)) }
        CIO.create().use { assertFalse(SendGates.covers(it)) }
        assertFalse(SendGates.covers("an engine"))
    }

    /** A gated request of [method] (with a body unless GET), as the client sends a write or an upgrade. */
    private fun gated(method: String, upgrade: Boolean = false, body: Boolean = method != "GET") {
        SendGates.open { true }.use { gate ->
            val request = Request.Builder().url(server.url("/api/v1/namespaces/shop/pods/web"))
                .method(method, if (body) "{}".toRequestBody() else null)
                .header(SendGates.MARK_HEADER, SendGates.apiMark(""))
                .header(SendGates.HEADER, gate.id)
                .apply { if (upgrade) header("Upgrade", "websocket") }
                .build()
            client.newCall(request).execute().close()
        }
    }

    private fun unavailableRetryAfter0() = MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("busy").build()

    /**
     * OkHttp follows a 503 with `Retry-After: 0` by sending the request again, below the application interceptors, unless
     * its body is one-shot. An upgrade has no body; the jar of [SendsOnce] stops the second one before it is written.
     */
    @Test
    fun anUpgradeAnswered503WithRetryAfter0IsNotSentAgainAndFailsAsThe503() {
        server.enqueue(unavailableRetryAfter0())
        server.enqueue(MockResponse())
        val refused = assertFailsWith<UpgradeRefusedException> { gated("GET", upgrade = true) }
        assertEquals(503, refused.status)
        assertEquals(1, server.requestCount, "the upgrade left once")
    }

    @Test
    fun aGatedRequestWithoutAOneShotBodyIsNotSentAgainEither() {
        // A DELETE without a body: no gated request of the client has one, which is why the jar is the second layer.
        server.enqueue(unavailableRetryAfter0())
        server.enqueue(MockResponse())
        assertFailsWith<SentAgainException> { gated("DELETE", body = false) }
        assertEquals(1, server.requestCount)
        assertNull(server.takeRequest().headers["Cookie"], "the jar hands out no cookies")
    }

    @Test
    fun aGatedRequestWithABodyGetsTheAnswerAndAReadStillFollowsIt() {
        server.enqueue(unavailableRetryAfter0())
        gated("PATCH")
        assertEquals(1, server.requestCount)
        // Reads are as before: OkHttp sends a GET again after a 503 with Retry-After: 0.
        server.enqueue(unavailableRetryAfter0())
        server.enqueue(MockResponse())
        marked("GET", "/api/v1/namespaces/shop/configmaps")
        assertEquals(3, server.requestCount)
    }
}
