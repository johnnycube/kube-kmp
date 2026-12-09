package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.cio.CIO
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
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
    private val client = OkHttpClient.Builder().addInterceptor(SendGateInterceptor()).retryOnConnectionFailure(false).build()

    @AfterTest
    fun tearDown() = server.close()

    private fun call(vararg ids: String) {
        val request = Request.Builder().url(server.url("/x")).apply { ids.forEach { addHeader(SendGates.HEADER, it) } }.build()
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
    private fun marked(method: String, path: String, base: String = "", gate: String? = null, upgrade: Boolean = false) {
        val body = if (method == "GET" || method == "HEAD") null else "{}".toRequestBody()
        val request = Request.Builder().url(server.url(path)).method(method, body).header(SendGates.API_HEADER, SendGates.apiMark(base))
            .apply { if (gate != null) header(SendGates.HEADER, gate) }
            .apply { if (upgrade) header("Upgrade", "websocket") }
            .build()
        client.newCall(request).execute().close()
    }

    @Test
    fun theFenceLetsAMarkedRequestLeaveWithoutAGateOnlyAsARead() {
        repeat(5) { server.enqueue(MockResponse()) }
        marked("GET", "/api/v1/namespaces/shop/configmaps")
        marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
        marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews")
        marked("POST", "/k8s/clusters/c-1/apis/authentication.k8s.io/v1/selfsubjectreviews", base = "/k8s/clusters/c-1")
        assertEquals(4, server.requestCount)
        assertNull(server.takeRequest().headers[SendGates.API_HEADER], "the mark never leaves the engine")

        for ((method, path) in listOf(
            "DELETE" to "/api/v1/namespaces/shop/configmaps/web",
            "PUT" to "/api/v1/namespaces/shop/configmaps/web",
            "PATCH" to "/api/v1/namespaces/shop/configmaps/web",
            "POST" to "/api/v1/namespaces/shop/configmaps",
            "POST" to "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews?dryRun=All",
            "POST" to "/api/v1/namespaces/shop/services/web/proxy/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
            "HEAD" to "/version",
        )) {
            assertFailsWith<SendFenceException>("$method $path") { marked(method, path) }
        }
        // A review path of another base, and an upgrade.
        assertFailsWith<SendFenceException> { marked("POST", "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews", base = "/k8s") }
        assertFailsWith<SendFenceException> { marked("GET", "/api/v1/namespaces/shop/pods/web/exec", upgrade = true) }
        assertEquals(4, server.requestCount, "nothing refused was sent")

        // A write with a gate that says yes leaves; without one, or with one that says no, it does not.
        SendGates.open { true }.use { marked("DELETE", "/api/v1/namespaces/shop/configmaps/web", gate = it.id) }
        SendGates.open { false }.use {
            assertFailsWith<SendGateClosedException> { marked("DELETE", "/api/v1/namespaces/shop/configmaps/web", gate = it.id) }
        }
        assertEquals(5, server.requestCount)
    }

    @Test
    fun anUnmarkedRequestPassesAsItIs() {
        // The OIDC client's token requests share the engines; they carry no mark.
        server.enqueue(MockResponse())
        client.newCall(
            Request.Builder().url(server.url("/token")).post("grant_type=refresh_token".toRequestBody()).build(),
        ).execute().close()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aRequestWithoutAGatePassesUntouched() {
        server.enqueue(MockResponse())
        call()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun onlyTheOkHttpEnginesOfTheFactoryAreCovered() {
        val spec = EngineSpec(TlsConfig(), Timeouts(), TransportLimits())
        OkHttpEngineFactory().create(spec).use { assertTrue(SendGates.covers(it)) }
        PlainHttpEngineFactory().create(spec).use { assertFalse(SendGates.covers(it)) }
        CIO.create().use { assertFalse(SendGates.covers(it)) }
        assertFalse(SendGates.covers("an engine"))
    }
}
