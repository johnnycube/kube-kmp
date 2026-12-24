package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.MockApi.Companion.BASE
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.collectWarnings
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.HttpMethod
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondRedirect
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ServiceProxyTest {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    private val query = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "up"), port = "9090")

    @Test
    fun thePathNamesTheServiceItsPortAndSchemeAndEncodesTheRest() {
        assertEquals("/api/v1/namespaces/monitoring/services/prometheus%3A9090/proxy/api/v1/query", query.path)
        assertEquals("/api/v1/query", query.servicePath)
        assertEquals("/api/v1/namespaces/monitoring/services/prometheus/proxy/", ServiceProxyGet.of("monitoring", "prometheus").path)
        assertEquals(
            "/api/v1/namespaces/m/services/https%3Aprom%3Aweb/proxy/graph/",
            ServiceProxyGet.of("m", "prom", "/graph/", port = "web", scheme = "https").path,
        )
        // A scheme without port keeps an empty port: `http:prom` would name Service `http`, port `prom`.
        assertEquals("/api/v1/namespaces/m/services/http%3Aprom%3A/proxy/x", ServiceProxyGet.of("m", "prom", "/x", scheme = "http").path)
        assertEquals("/api/v1/namespaces/m/services/prom%3A9090/proxy/", ServiceProxyGet.of("m", "prom", port = "9090").path)
        // A segment is text: what would be a query, a fragment or a parameter in a URL is encoded into it.
        assertEquals("/a%20b/c%3Fd%23e/f%3Bg/%E2%82%AC", ServiceProxyGet.of("m", "s", "/a b/c?d#e/f;g/€").servicePath)
        assertEquals("ServiceProxyGet(${query.path})", query.toString())
    }

    @Test
    fun theRequestIsAGetWithTheQueryEncodedByTheLibrary() {
        val spec = KubeRequests.serviceProxy(
            ServiceProxyGet.of("m", "prom", "/api/v1/query", listOf("query" to "sum(rate(x{a=\"b\"}[5m])) & y", "time" to "1")),
        )
        assertEquals(HttpMethod.GET, spec.method)
        assertEquals(null, spec.body)
        assertEquals(true, spec.serviceProxy)
        assertEquals(
            "/api/v1/namespaces/m/services/prom/proxy/api/v1/query?query=sum%28rate%28x%7Ba%3D%22b%22%7D%5B5m%5D%29%29%20%26%20y&time=1",
            spec.pathAndQuery,
        )
        assertEquals(ServiceProxyGet.DEFAULT_MAX_BODY_BYTES, spec.maxBodyBytes)
        assertNull(spec.timeout)
        assertEquals(5.seconds, KubeRequests.serviceProxy(ServiceProxyGet.of("m", "s", timeout = 5.seconds)).timeout)
    }

    @Test
    fun aPathThatCouldLeaveTheServiceIsRefused() {
        for (path in listOf(
            "", "api", "https://evil.example/x", "//evil.example/x", "/..", "/.", "/a/../b", "/a/./b", "/a//b", "/a/%2e%2e/b",
            "/a%2Fb", "/a\\..\\b", "/a\nb", "/a\u0000",
        )) {
            assertFailsWith<InvalidPathException>(path) { ServiceProxyGet.of("m", "s", path) }
        }
        // `..;` is no dot segment for the API server and for most workloads, and is encoded.
        assertEquals("/..%3B/x", ServiceProxyGet.of("m", "s", "/..;/x").servicePath)
    }

    @Test
    fun namesPortsSchemesAndLimitsAreValidated() {
        for (namespace in listOf("", "Shop", "a/b", "..", "a:b")) {
            assertFailsWith<InvalidPathException>(namespace) { ServiceProxyGet.of(namespace, "s") }
        }
        for (service in listOf("", "Prom", "1prom", "a:b", "a/b", "..", "prom-", "a".repeat(64))) {
            assertFailsWith<InvalidPathException>(service) { ServiceProxyGet.of("m", service) }
        }
        for (port in listOf("", "0", "01", "65536", "99999", "-web", "web-", "we--b", "Web", "a:b", "123456", "abcdefghijklmnop")) {
            assertFailsWith<InvalidPathException>(port) { ServiceProxyGet.of("m", "s", port = port) }
        }
        for (port in listOf("1", "9090", "65535", "web", "http-metrics", "h2c")) ServiceProxyGet.of("m", "s", port = port)
        for (scheme in listOf("", "ftp", "HTTP", "https:")) {
            assertFailsWith<InvalidPathException>(scheme) { ServiceProxyGet.of("m", "s", scheme = scheme) }
        }
        assertFailsWith<InvalidPathException> { ServiceProxyGet.of("m", "s", accept = "a\r\nX: y") }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", query = listOf("" to "x")) }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", maxBodyBytes = 0) }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", maxBodyBytes = KubeLimits.MAX_BODY_BYTES + 1) }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", timeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", timeout = Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { ServiceProxyGet.of("m", "s", timeout = 5.minutes + 1.seconds) }
        assertEquals(5.minutes, ServiceProxyGet.of("m", "s", timeout = ServiceProxyGet.MAX_TIMEOUT).timeout)
        assertEquals(ServiceProxyGet.MAX_TIMEOUT, ServiceProxyGet.MAX_TIMEOUT_SECONDS.seconds)
    }

    @Test
    fun rawGetAndGetStillRefuseTheProxy() {
        assertFailsWith<IllegalArgumentException> {
            RawGet.of(listOf("api", "v1", "namespaces", "m", "services", "prom", "proxy", "api", "v1", "query"))
        }
        val services = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true)
        assertFailsWith<IllegalArgumentException> { RawGet.of(services.obj("prom", "m").subresource("proxy")) }
        assertFailsWith<IllegalArgumentException> { KubeRequests.get(services.obj("prom", "m").subresource("proxy"), GetOptions()) }
    }

    @Test
    fun theAnswerIsTheWorkloadsBodyAndContentType() = runTest {
        val api = MockApi(this).reply {
            respond("""{"status":"success"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        val answer = api.client().serviceProxyGet(query)
        assertEquals(200, answer.status)
        assertEquals("""{"status":"success"}""", answer.text())
        assertEquals("application/json", answer.contentType)
        val seen = api.seen.single()
        assertEquals("GET", seen.method)
        assertEquals("$BASE/api/v1/namespaces/monitoring/services/prometheus%3A9090/proxy/api/v1/query", seen.path)
        assertEquals("query=up", seen.query)
        assertEquals("*/*", seen.headers["Accept"])
        assertNull(seen.body)
    }

    @Test
    fun aBodyAboveTheRequestsLimitOrTheClientsFails() = runTest {
        val big = "x".repeat(2_000)
        val api = MockApi(this).reply { respond(big, HttpStatusCode.OK) }.reply { respond(big, HttpStatusCode.OK) }
            .reply { respond(big, HttpStatusCode.OK) }
        val small = ServiceProxyGet.of("m", "s", "/metrics", maxBodyBytes = 1_000)
        val error = assertFailsWith<KubeException.Transport> { api.client().serviceProxyGet(small) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), error.failure)
        // The client's limit is the ceiling.
        val tight = api.client(MockApi.fastConfig(TransportConfig(limits = TransportLimits(maxBodyBytes = 500))))
        val capped = assertFailsWith<KubeException.Transport> { tight.serviceProxyGet(ServiceProxyGet.of("m", "s", "/metrics")) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 500), capped.failure)
        assertEquals(big, api.client().serviceProxyGet(ServiceProxyGet.of("m", "s", "/metrics", maxBodyBytes = 2_000)).text())
        assertEquals(3, api.seen.size, "nothing was tried again")
    }

    @Test
    fun theApiServersFailuresAreToldApartAndNeverRetried() = runTest {
        val api = MockApi(this)
            .json(
                """{"kind":"Status","apiVersion":"v1","status":"Failure","message":"services \"prom\" not found","reason":"NotFound",""" +
                    """"details":{"name":"prom","kind":"services"},"code":404}""",
                404,
            )
            .status(503, "ServiceUnavailable", "no endpoints available for service \\\"prom\\\"")
            .status(503, "ServiceUnavailable", "no service port 81 found for service \\\"prom\\\"")
            .status(500, "InternalError", "Internal error occurred: error trying to reach service: dial tcp 192.0.2.7:9090: refused")
            .reply { respond("""{"status":"error","errorType":"bad_data","error":"parse error"}""", HttpStatusCode.BadRequest) }
            .reply { respond("busy", HttpStatusCode.ServiceUnavailable) }
        val client = api.client()

        suspend fun failure() = assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }
        assertEquals(ServiceProxyFailure.SERVICE_NOT_FOUND, failure().serviceProxyFailure)
        assertEquals(ServiceProxyFailure.NO_ENDPOINTS, failure().serviceProxyFailure)
        assertEquals(ServiceProxyFailure.PORT_NOT_FOUND, failure().serviceProxyFailure)
        assertEquals(ServiceProxyFailure.UNREACHABLE, failure().serviceProxyFailure)
        // The workload's own errors: their codes, no reason of the proxy, and their body is not shown.
        val workload = failure()
        assertEquals(400, workload.code)
        assertNull(workload.serviceProxyFailure)
        val busy = failure()
        assertEquals(503, busy.code)
        assertNull(busy.serviceProxyFailure)
        assertEquals(6, api.seen.size, "no answer was tried again, the 503s and the 500 included")
    }

    @Test
    fun a401ThroughTheProxyIsFinalAndLeavesTheCredentialsAlone() = runTest {
        val source = CountingSource()
        val api = MockApi(this)
            .reply { respond("login first", HttpStatusCode.Unauthorized, headersOf("WWW-Authenticate", "Basic")) }
            // The workload can send the API server's exact refusal of credentials: it must not make the client renew.
            .status(401, "Unauthorized")
        val client = api.client(credentials = source)
        val workload = assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }
        assertEquals(401, workload.code)
        val imitated = assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }
        assertEquals(true, imitated.isCredentialRejection)
        assertEquals(0, source.unauthorizedCalls)
        assertEquals(listOf("Bearer t1", "Bearer t1"), api.seen.map { it.headers["Authorization"] }, "one GET each")
    }

    @Test
    fun theApiServersRefusalIsAnApiErrorAndTheNextReadRenews() = runTest {
        val source = CountingSource()
        val api = MockApi(this).status(401, "Unauthorized").status(401, "Unauthorized").json(pod("a"))
        val client = api.client(credentials = source)
        assertEquals(401, assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }.code)
        // A read that is no proxy read renews the credentials on the same answer, and tries once more.
        assertEquals("a", client.get(pods.obj("a", "shop")).name)
        assertEquals(1, source.unauthorizedCalls)
        assertEquals(listOf("Bearer t1", "Bearer t1", "Bearer t2"), api.seen.map { it.headers["Authorization"] })
    }

    @Test
    fun theWorkloadsHeadersAreNoWarningsAndStayOutOfTheRequestLog() = runTest {
        val events = ArrayList<HttpEvent>()
        val headers = arrayOf("Warning" to "299 - \"forged\"", "X-Session" to "s3ssion")
        val api = MockApi(this).json("{}", 200, *headers).json("{}", 500, *headers)
        val client = api.client(listener = { events += it })
        val collected = collectWarnings {
            client.serviceProxyGet(ServiceProxyGet.of("m", "prom"))
            assertFailsWith<KubeException.Api> { client.serviceProxyGet(ServiceProxyGet.of("m", "prom")) }
        }
        assertEquals(emptyList(), collected.warnings)
        assertEquals(emptyList(), collected.value.warnings)
        for (event in events) {
            val shown = event.responseHeaders.associate { it.first.lowercase() to it.second }
            assertEquals("***", shown["x-session"])
            assertEquals("***", shown["warning"])
            assertEquals("application/json", shown["content-type"])
        }
        assertEquals(2, events.size)
    }

    @Test
    fun aRedirectOfTheWorkloadIsRefused() = runTest {
        val api = MockApi(this).reply { respondRedirect("https://evil.example/steal") }
        val error = assertFailsWith<KubeException.Transport> { api.client().serviceProxyGet(query) }
        assertEquals(TransportFailure.RedirectRefused, error.failure)
        assertEquals(1, api.seen.size)
    }

    private class CountingSource : CredentialSource {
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
