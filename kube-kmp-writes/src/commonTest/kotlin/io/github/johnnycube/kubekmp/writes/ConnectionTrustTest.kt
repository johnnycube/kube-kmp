package io.github.johnnycube.kubekmp.writes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ConnectionTrustTest {
    private val a = "0f".repeat(32)
    private val b = "e1".repeat(32)

    @Test
    fun aCustomCaNamesItsCertificatesInOrderAndOnlyIt() {
        val trust = ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b))
        assertEquals(listOf(a, b), trust.caCertificatesSha256, "lowercased, in order")
        assertFailsWith<IllegalArgumentException> { ConnectionTrust(TrustKind.CUSTOM_CA) }
        for (kind in TrustKind.entries - TrustKind.CUSTOM_CA) {
            assertFailsWith<IllegalArgumentException>("$kind") { ConnectionTrust(kind, listOf(a)) }
            assertEquals(emptyList(), ConnectionTrust(kind).caCertificatesSha256)
        }
    }

    @Test
    fun pinsGoWithVerificationOnly() {
        assertEquals(setOf(a), ConnectionTrust(TrustKind.SYSTEM_ROOTS, pinnedCaSpkiSha256 = setOf(a)).pinnedCaSpkiSha256)
        assertEquals(setOf(b), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a), setOf(b)).pinnedCaSpkiSha256)
        for (kind in listOf(TrustKind.INSECURE_SKIP_VERIFY, TrustKind.PLAIN_HTTP)) {
            assertFailsWith<IllegalArgumentException>("$kind") { ConnectionTrust(kind, pinnedCaSpkiSha256 = setOf(a)) }
        }
    }

    @Test
    fun aDigestIsSha256InHex() {
        for (bad in listOf("", "ab", "0f".repeat(31), "0g".repeat(32), "sha256:" + a, a.chunked(2).joinToString(":"))) {
            assertFailsWith<IllegalArgumentException>(bad) { ConnectionTrust(TrustKind.CUSTOM_CA, listOf(bad)) }
        }
    }

    @Test
    fun equalByValueWithTheOrderOfTheBundle() {
        assertEquals(ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b)))
        assertEquals(
            ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)).hashCode(),
            ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b)).hashCode(),
        )
        assertNotEquals(ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(b, a)))
        assertNotEquals(ConnectionTrust(TrustKind.SYSTEM_ROOTS), ConnectionTrust(TrustKind.SYSTEM_ROOTS, pinnedCaSpkiSha256 = setOf(a)))
        assertEquals("ConnectionTrust(CUSTOM_CA, ca=[$a])", ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a)).toString())
    }
}
