package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UrlProblem
import io.github.johnnycube.kubekmp.core.WebUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ServerEndpointTest {
    @Test
    fun keepsTheBasePathAndAppendsWithoutResolving() {
        val endpoint = ServerEndpoint.parse("https://Rancher.Example.com/k8s/clusters/c-1/")
        assertEquals("rancher.example.com", endpoint.host)
        assertEquals(443, endpoint.port)
        assertEquals("/k8s/clusters/c-1", endpoint.basePath)
        assertEquals("https://rancher.example.com/k8s/clusters/c-1/api/v1/pods?limit=500", endpoint.url("/api/v1/pods?limit=500"))
        assertFailsWith<IllegalArgumentException> { endpoint.url("//evil.example.com/api") }
        assertFailsWith<IllegalArgumentException> { endpoint.url("api/v1") }
        assertFailsWith<IllegalArgumentException> { endpoint.url("/api v1") }
    }

    @Test
    fun parsesPortsAndAddresses() {
        assertEquals("https://10.0.0.1:6443", ServerEndpoint.parse("https://10.0.0.1:6443").originUrl)
        assertTrue(ServerEndpoint.parse("https://10.0.0.1:6443").isIpAddress)
        val v6 = ServerEndpoint.parse("https://[FD00::1]:6443")
        assertEquals("[fd00::1]", v6.host)
        assertEquals("https://[fd00::1]:6443", v6.originUrl)
        assertTrue(v6.isIpAddress)
        assertFalse(ServerEndpoint.parse("https://k8s.local").isIpAddress)
        assertEquals("https://k8s.local", ServerEndpoint.parse("https://k8s.local:443").toString())
    }

    @Test
    fun rejectsUnsafeUrls() {
        val bad = listOf(
            "http://k8s.local",
            "ftp://k8s.local",
            "k8s.local:6443",
            "https://user:pass@k8s.local",
            "https://k8s.local/?x=1",
            "https://k8s.local/#frag",
            "https://k8s.local:0",
            "https://k8s.local:65536",
            "https://k8s.local:abc",
            "https://",
            "https://k8s.local/a/../b",
            "https://k8s.local/a//b",
            "https://k8s.local/%2e%2e",
            "https://bücher.example",
            "https://k8s.local\\@evil.com",
            "https://k8s.local /x",
            "https://999.1.1.1",
            "https://[fd00::1",
        )
        for (url in bad) {
            val error = assertFailsWith<InvalidServerUrlException>("accepted $url") { ServerEndpoint.parse(url) }
            assertFalse(error.message.orEmpty().contains("pass"))
        }
    }

    @Test
    fun buildsFromCanonicalParts() {
        val endpoint = ServerEndpoint.of("https", "K8S.example.com", 6443, "/k8s/clusters/c-1")
        assertEquals(ServerEndpoint.parse("https://k8s.example.com:6443/k8s/clusters/c-1"), endpoint)
        assertEquals("[fd00::1]", ServerEndpoint.of("https", "[fd00::1]", 443).host)
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.of("http", "k8s.local", 80) }
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.of("https", "k8s.local", 443, "relative") }
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.of("https", "fd00::1", 443) }
        // A dot at the end passed here once, and `origin` threw for it later.
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.of("https", "k8s.example.com.", 6443) }
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.parse("https://k8s.example.com.:6443") }
    }

    @Test
    fun buildsFromCoreUrlTypes() {
        val parsed = WebUrl.parse("https://K8S.example.com:6443/k8s/clusters/c-1/")
        val endpoint = ServerEndpoint.fromWebUrl(parsed)
        assertEquals(ServerEndpoint.parse("https://k8s.example.com:6443/k8s/clusters/c-1"), endpoint)
        assertEquals(parsed.origin, endpoint.origin)
        assertEquals(endpoint, ServerEndpoint.of(ServerOrigin.of("https", "k8s.example.com", 6443), "/k8s/clusters/c-1"))
        for (url in listOf("https://user:secret@k8s.local", "https://k8s.local/?x=1", "https://k8s.local/#frag")) {
            val error = assertFailsWith<InvalidServerUrlException> { ServerEndpoint.fromWebUrl(WebUrl.parse(url)) }
            assertNull(error.urlProblem)
            assertFalse(error.message.orEmpty().contains("secret"))
        }
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.fromWebUrl(WebUrl.parse("http://k8s.local")) }
        fun problemOf(url: String) = assertFailsWith<InvalidServerUrlException> { ServerEndpoint.parse(url) }.urlProblem
        assertEquals(UrlProblem.DOT_SEGMENT, problemOf("https://k8s.local/a/../b"))
        assertEquals(UrlProblem.MISSING_SCHEME, problemOf("k8s.local:6443"))
        assertFailsWith<InvalidServerUrlException> { ServerEndpoint.parse("https://under_score.example") }
    }

    @Test
    fun httpNeedsAnExplicitOptIn() {
        val endpoint = ServerEndpoint.parse("http://homelab.local:8080", allowInsecureHttp = true)
        assertFalse(endpoint.isHttps)
        assertEquals("http://homelab.local:8080", endpoint.originUrl)
    }
}

class TlsTest {
    private val pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"
    private val pinA = Sha256Fingerprint.parse("aa".repeat(32))
    private val pinB = Sha256Fingerprint.parse("bb".repeat(32))

    @Test
    fun customCaAcceptsCertificatesOnly() {
        assertEquals(2, TlsTrust.CustomCa(pem + pem).certificateCount)
        assertFailsWith<IllegalArgumentException> { TlsTrust.CustomCa("not a pem") }
        assertFailsWith<IllegalArgumentException> { TlsTrust.CustomCa(pem + "-----BEGIN PRIVATE KEY-----\nx\n") }
        assertEquals(TlsTrust.CustomCa(pem), TlsTrust.CustomCa(pem))
        assertFalse(TlsTrust.CustomCa(pem).toString().contains("MIIB"))
    }

    @Test
    fun pinsSitOnTopOfVerification() {
        assertFailsWith<IllegalArgumentException> { TlsTrust.Pinned(emptySet()) }
        @OptIn(InsecureTlsApi::class)
        val insecure = TlsTrust.InsecureAcknowledged()
        assertFailsWith<IllegalArgumentException> { TlsTrust.Pinned(setOf(pinA), base = insecure) }
        assertFailsWith<IllegalArgumentException> { TlsTrust.Pinned(setOf(pinA), base = TlsTrust.Pinned(setOf(pinB))) }
    }

    @Test
    fun pinCheckIsPureAndTyped() {
        val trust = TlsTrust.Pinned(setOf(pinA), base = TlsTrust.CustomCa(pem))
        assertNull(CaPinning.check(trust, listOf(pinB, pinA)))
        val failure = CaPinning.check(trust, listOf(pinB))
        val changed = assertIs<TransportFailure.CaChanged>(failure?.failure)
        assertEquals(listOf(pinB), changed.presentedSpkiSha256)
        assertEquals(setOf(pinA), changed.pinnedSpkiSha256)
        assertIs<TransportFailure.CaChanged>(CaPinning.check(trust, emptyList())?.failure)
    }

    @Test
    fun serverNameMustBeADnsName() {
        assertEquals("api.internal", TlsConfig(serverName = "api.internal").serverName)
        assertFailsWith<IllegalArgumentException> { TlsConfig(serverName = "evil host") }
        // What SNIHostName refuses later, inside the handshake: a dot at the end, a label or a name that is too long.
        val label = "a".repeat(63)
        assertEquals("$label.internal", TlsConfig(serverName = "$label.internal").serverName)
        for (name in listOf("", ".", "api.internal.", "a..b", "${label}a.internal", List(5) { label }.joinToString("."), "-a.b")) {
            assertFailsWith<IllegalArgumentException>(name) { TlsConfig(serverName = name) }
        }
    }

    @Test
    fun aPinnedTrustKeepsItsPinsWhateverHappensToTheSetItWasGiven() {
        val pins = mutableSetOf(pinA)
        val trust = TlsTrust.Pinned(pins)
        pins.clear()
        pins += pinB
        assertEquals(setOf(pinA), trust.caSpkiSha256)
        assertEquals(TlsTrust.Pinned(setOf(pinA)), trust)
    }

    @Test
    fun httpConnectionsCannotCarryTlsIdentities() {
        val http = ServerEndpoint.parse("http://homelab.local", allowInsecureHttp = true)
        val identity = object : ClientIdentity {
            override val id: String = "alias-1"
        }
        assertFailsWith<IllegalArgumentException> { ClusterConnection(http, TlsConfig(clientIdentity = identity), NoCredentialSource) }
        assertFailsWith<IllegalArgumentException> { ClusterConnection(http, TlsConfig(trust = TlsTrust.CustomCa(pem)), NoCredentialSource) }
        ClusterConnection(http, TlsConfig(), NoCredentialSource)
    }
}

class RetryPolicyTest {
    private val policy = RetryPolicy(maxAttempts = 3, backoff = Backoff(initial = 100.milliseconds, max = 1.seconds, jitter = 0.0))
    private val random = Random(1)

    private fun transport(failure: TransportFailure) = KubeException.Transport(failure)

    @Test
    fun backoffGrowsIsCappedAndJittered() {
        val backoff = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.0)
        assertEquals(listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds, 8.seconds), (1..5).map { backoff.delay(it, random) })
        val jittered = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.5)
        repeat(50) {
            val delay = jittered.delay(1, random)
            assertTrue(delay >= 500.milliseconds && delay <= 1500.milliseconds, "delay $delay")
        }
        assertFailsWith<IllegalArgumentException> { backoff.delay(0, random) }
    }

    @Test
    fun connectFailuresAreRetriedForEveryMethod() {
        assertIs<RetryDecision.Retry>(policy.decide(1, HttpMethod.POST, transport(TransportFailure.Unreachable), random))
        assertIs<RetryDecision.Retry>(
            policy.decide(1, HttpMethod.PATCH, transport(TransportFailure.Timeout(TimeoutPhase.CONNECT)), random),
        )
    }

    @Test
    fun lostConnectionsAndServerErrorsOnlyForIdempotentMethods() {
        assertIs<RetryDecision.Retry>(policy.decide(1, HttpMethod.GET, transport(TransportFailure.ConnectionLost), random))
        assertEquals(RetryDecision.GiveUp, policy.decide(1, HttpMethod.POST, transport(TransportFailure.ConnectionLost), random))
        assertEquals(
            RetryDecision.GiveUp,
            policy.decide(1, HttpMethod.DELETE, transport(TransportFailure.Timeout(TimeoutPhase.READ)), random),
        )
        val unavailable = KubeException.Api.fromResponse(503, null)
        assertIs<RetryDecision.Retry>(policy.decide(1, HttpMethod.GET, unavailable, random))
        assertEquals(RetryDecision.GiveUp, policy.decide(1, HttpMethod.PUT, unavailable, random))
    }

    @Test
    fun throttlingHonoursRetryAfter() {
        val throttled = KubeException.Api.fromResponse(429, null, retryAfterHeader = "3")
        assertEquals(RetryDecision.Retry(3.seconds), policy.decide(1, HttpMethod.POST, throttled, random))
        val tooLong = KubeException.Api.fromResponse(429, null, retryAfterHeader = "600")
        assertEquals(RetryDecision.GiveUp, policy.decide(1, HttpMethod.GET, tooLong, random))
    }

    @Test
    fun neverRetriesSecurityAndClientFailures() {
        val never = listOf(
            transport(TransportFailure.Tls()),
            transport(TransportFailure.CaChanged(emptySet(), emptyList())),
            transport(TransportFailure.RedirectRefused),
            transport(TransportFailure.InsecureTransportRefused),
            transport(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE)),
            KubeException.Api.fromResponse(403, null),
            KubeException.Api.fromResponse(409, null),
            KubeException.Decode("bad"),
        )
        for (failure in never) assertEquals(RetryDecision.GiveUp, policy.decide(1, HttpMethod.GET, failure, random), "$failure")
    }

    @Test
    fun aWriteTheCheckStoppedIsNeverRetried() {
        for (reason in NotSentReason.entries) {
            for (method in HttpMethod.entries) {
                val notSent = KubeException.NotSent(reason, attempt = 1)
                assertEquals(RetryDecision.GiveUp, policy.decide(1, method, notSent, random), "$reason $method")
            }
        }
    }

    @Test
    fun stopsAfterMaxAttempts() {
        assertEquals(RetryDecision.GiveUp, policy.decide(3, HttpMethod.GET, transport(TransportFailure.Unreachable), random))
    }

    @Test
    fun configValidatesItsValues() {
        assertFailsWith<IllegalArgumentException> { TransportConfig(userAgent = "a\r\nX-Injected: 1") }
        assertFailsWith<IllegalArgumentException> { Timeouts(connect = 0.seconds) }
        assertFailsWith<IllegalArgumentException> { Timeouts(http2Ping = (-1).seconds) }
        assertEquals(0.seconds, Timeouts(http2Ping = 0.seconds).http2Ping)
        assertFailsWith<IllegalArgumentException> { RetryPolicy(maxAttempts = 0) }
        assertEquals(KubeLimits.MAX_BODY_BYTES, TransportLimits().maxBodyBytes)
    }
}

class SensitiveHeadersTest {
    @Test
    fun redactsCredentialsInLogs() {
        assertEquals("***", SensitiveHeaders.redact("Authorization", "Bearer abc"))
        assertEquals("***", SensitiveHeaders.redact("cookie", "a=b"))
        assertEquals("***", SensitiveHeaders.redact("X-Remote-User", "alice"))
        assertEquals("***", SensitiveHeaders.redact("Proxy-Authorization", "Basic x"))
        for (name in listOf("X-Auth-Token", "X-CSRF-Token", "x-client-secret", "X-Api-Key", "ApiKey", "X-Password")) {
            assertEquals("***", SensitiveHeaders.redact(name, "s"), name)
        }
        assertEquals("application/json", SensitiveHeaders.redact("Accept", "application/json"))
        assertEquals(
            "v5.channel.k8s.io, base64url.bearer.authorization.k8s.io.***",
            SensitiveHeaders.redact("Sec-WebSocket-Protocol", "v5.channel.k8s.io, base64url.bearer.authorization.k8s.io.dG9rZW4"),
        )
    }
}

class EnginePoolTest {
    private class FakeEngine(val spec: EngineSpec) : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private val identityA = object : ClientIdentity {
        override val id: String = "a"
    }
    private val identityB = object : ClientIdentity {
        override val id: String = "b"
    }

    private fun spec(tls: TlsConfig) = EngineSpec(tls, Timeouts(), TransportLimits())

    @Test
    fun evictAndCloseFinishWhenTheirCallerIsCancelled() = runTest {
        for (end in listOf<suspend (EnginePool<FakeEngine>) -> Unit>({ it.evict(spec(TlsConfig())) }, { it.close() })) {
            lateinit var pool: EnginePool<FakeEngine>
            lateinit var ending: Job
            pool = EnginePool { spec ->
                // The pool holds its lock here, so the call waits for it, and is cancelled while it waits.
                ending = launch(start = CoroutineStart.UNDISPATCHED) { end(pool) }
                ending.cancel()
                FakeEngine(spec)
            }
            val engine = pool.engineFor(spec(TlsConfig()))
            ending.join()
            assertTrue(engine.closed)
            assertEquals(0, pool.size())
        }
    }

    @Test
    fun oneEnginePerTrustAndIdentity() = runTest {
        val pool = EnginePool { FakeEngine(it) }
        val system = pool.engineFor(spec(TlsConfig()))
        assertSame(system, pool.engineFor(spec(TlsConfig())))
        val withA = pool.engineFor(spec(TlsConfig(clientIdentity = identityA)))
        val withB = pool.engineFor(spec(TlsConfig(clientIdentity = identityB)))
        assertNotSame(withA, withB)
        assertNotSame(system, withA)
        val pinned = pool.engineFor(spec(TlsConfig(trust = TlsTrust.Pinned(setOf(Sha256Fingerprint.parse("aa".repeat(32)))))))
        assertNotSame(system, pinned)
        assertEquals(4, pool.size())
        pool.evict(spec(TlsConfig()))
        assertTrue(system.closed)
        pool.close()
        assertTrue(withA.closed && withB.closed && pinned.closed)
        assertFailsWith<IllegalStateException> { pool.engineFor(spec(TlsConfig())) }
    }
}
