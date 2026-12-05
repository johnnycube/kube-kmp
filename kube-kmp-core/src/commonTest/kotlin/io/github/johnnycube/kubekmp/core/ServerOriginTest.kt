package io.github.johnnycube.kubekmp.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerOriginTest {
    @Test
    fun canonicalisesSchemeHostAndDefaultPort() {
        val url = WebUrl.parse("HTTPS://K8S.Example.com:443/base/path")
        assertEquals("https", url.scheme)
        assertEquals("k8s.example.com", url.host)
        assertEquals(443, url.port)
        assertEquals("/base/path", url.path)
        assertEquals("https://k8s.example.com/base/path", url.toString())
        assertEquals(ServerOrigin.of("https", "k8s.example.com", 443), url.origin)
        assertEquals("https://k8s.example.com", url.origin.endpoint)
    }

    @Test
    fun keepsExplicitPortsAndIpv6Brackets() {
        assertEquals("https://10.0.0.10:6443", WebUrl.parse("https://10.0.0.10:6443").toString())
        val v6 = WebUrl.parse("https://[FD00::1]:6443")
        assertEquals("[fd00::1]", v6.host)
        assertEquals(6443, v6.port)
        assertEquals(80, WebUrl.parse("http://localhost").port)
    }

    @Test
    fun userInfoIsDetectedButNeverKept() {
        val url = WebUrl.parse("https://admin:hunter2@k8s.example.com")
        assertTrue(url.hasUserInfo)
        assertFalse("hunter2" in url.toString())
    }

    @Test
    fun rejectsWhatABrowserWouldRepair() {
        val cases = mapOf(
            "" to UrlProblem.EMPTY,
            "k8s.example.com" to UrlProblem.MISSING_SCHEME,
            "ftp://k8s.example.com" to UrlProblem.UNSUPPORTED_SCHEME,
            "https://k8s.example.com /x" to UrlProblem.ILLEGAL_CHARACTER,
            "https://k8s.example.com\\@evil" to UrlProblem.ILLEGAL_CHARACTER,
            "https://k8s.exämple.com" to UrlProblem.ILLEGAL_CHARACTER,
            "https://k8s.example.com/a%zz" to UrlProblem.ILLEGAL_CHARACTER,
            "https://" to UrlProblem.INVALID_HOST,
            "https://-bad.example.com" to UrlProblem.INVALID_HOST,
            "https://k8s.example.com:0" to UrlProblem.INVALID_PORT,
            "https://k8s.example.com:70000" to UrlProblem.INVALID_PORT,
            "https://k8s.example.com:" to UrlProblem.INVALID_PORT,
            "https://k8s.example.com/a/../b" to UrlProblem.DOT_SEGMENT,
            "https://k8s.example.com/a/%2E%2e/b" to UrlProblem.DOT_SEGMENT,
        )
        for ((input, problem) in cases) {
            val error = assertFailsWith<InvalidUrlException>(input) { WebUrl.parse(input) }
            assertEquals(problem, error.problem, input)
        }
    }

    @Test
    fun exceptionsNeverContainTheInput() {
        val error = assertFailsWith<InvalidUrlException> { WebUrl.parse("https://user:s3cr3t@host:99999") }
        assertFalse("s3cr3t" in error.message.orEmpty())
        assertNull(WebUrl.parseOrNull("nope"))
    }

    @Test
    fun separatesQueryAndFragment() {
        val url = WebUrl.parse("https://idp.example/auth?tenant=a#frag")
        assertEquals("/auth", url.path)
        assertEquals("tenant=a", url.query)
        assertEquals("frag", url.fragment)
    }

    @Test
    fun originEqualityIncludesTheCaFingerprint() {
        val pin = "AB".repeat(32)
        val a = ServerOrigin.of("https", "k8s.example.com", 443, pin)
        val b = ServerOrigin.of("HTTPS", "K8S.example.com", 443, pin.lowercase().chunked(2).joinToString(":"))
        assertEquals(a, b)
        assertEquals("ab".repeat(32), a.caSpkiSha256)
        assertNotEquals(a, a.withCaSpkiSha256(null))
        assertTrue(a.sameEndpoint(a.withCaSpkiSha256(null)))
        assertFailsWith<IllegalArgumentException> { ServerOrigin.of("https", "h", 443, "abc") }
        assertFailsWith<InvalidUrlException> { ServerOrigin.of("ftp", "h", 21) }
    }
}
