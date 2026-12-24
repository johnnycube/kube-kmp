package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.ServerOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OidcIdentityTest {
    private val identity = OidcIdentity(ISSUER, CLIENT_ID, setOf("openid", "offline_access"))

    @Test
    fun keyIgnoresScopeOrderAndAlwaysContainsOpenid() {
        val other = OidcIdentity(ISSUER, CLIENT_ID, setOf("offline_access"))
        assertEquals(identity.key, other.key)
        assertEquals(identity, other)
        assertEquals(setOf("offline_access", "openid"), other.scopes)
    }

    @Test
    fun keyNormalisesTheIssuerButKeepsTheConfiguredForm() {
        val other = OidcIdentity("HTTPS://IDP.Example:443/", CLIENT_ID, setOf("offline_access"))
        assertEquals(identity.key, other.key)
        assertEquals("https://idp.example", other.canonicalIssuer)
        // Protocol comparisons use the issuer exactly as configured.
        assertEquals("HTTPS://IDP.Example:443/", other.issuer)
        assertNotEquals(identity.key, OidcIdentity("https://idp.example/realms/a", CLIENT_ID, emptySet()).key)
        assertNotEquals(identity.key, OidcIdentity("https://idp.example:8443", CLIENT_ID, emptySet()).key)
    }

    @Test
    fun keyIsUnambiguous() {
        // With a plain separator these two would share the key "https://idp.example|a|b openid".
        val a = OidcIdentity(ISSUER, "a|b", setOf("x"))
        val b = OidcIdentity(ISSUER, "a", setOf("b|x"))
        assertNotEquals(a.key, b.key)
        val c = OidcIdentity(ISSUER, "a", setOf("b", "c"))
        val d = OidcIdentity(ISSUER, "a", setOf("b:c"))
        assertNotEquals(c.key, d.key)
    }

    @Test
    fun anImportedSessionIsAnotherIdentity() {
        val imported = identity.imported("import-0123456789abcdef")
        assertTrue(imported.isImported)
        assertNotEquals(identity.key, imported.key)
        assertNotEquals(identity, imported)
        assertFailsWith<IllegalArgumentException> { identity.imported("short") }
    }

    @Test
    fun rejectsInsecureOrMalformedIssuersAndScopes() {
        for (issuer in listOf("http://idp.example", "https://u:p@idp.example", "https://idp.example?a=b", "https://idp.example#x", "idp")) {
            assertFailsWith<InvalidUrlException>(issuer) { OidcIdentity(issuer, CLIENT_ID, emptySet()) }
        }
        assertFailsWith<IllegalArgumentException> { OidcIdentity(ISSUER, " ", emptySet()) }
        assertFailsWith<IllegalArgumentException> { OidcIdentity(ISSUER, CLIENT_ID, setOf("a b")) }
        assertFailsWith<IllegalArgumentException> { OidcIdentity(ISSUER, CLIENT_ID, setOf("")) }
    }
}

class ServerAllowListTest {
    private val identity = OidcIdentity(ISSUER, CLIENT_ID, emptySet())
    private val pin = "ab".repeat(32)
    private val otherPin = "cd".repeat(32)
    private val prod = ServerOrigin.of("https", "k8s.example.com", 443, pin)

    @Test
    fun aNewServerNeedsConsent() {
        val list = ServerAllowList(identity.key, listOf(ServerOrigin.of("https", "other.example.com", 443, pin)))
        assertEquals(ServerBinding.ConsentRequired(prod, ConsentReason.NEW_SERVER, 1), list.check(identity, prod))
        assertEquals(ServerBinding.Allowed(null), list.allow(prod).check(identity, prod))
    }

    @Test
    fun aChangedCaNeedsConsentAgain() {
        val list = ServerAllowList(identity.key, listOf(prod))
        val changed = prod.withCaSpkiSha256(otherPin)
        assertEquals(ServerBinding.ConsentRequired(changed, ConsentReason.CA_CHANGED, 1), list.check(identity, changed))
        // Consent replaces the old entry rather than adding a second one.
        assertEquals(listOf(changed), list.allow(changed).servers)
    }

    @Test
    fun anEntryWithoutCaLearnsTheFingerprint() {
        val list = ServerAllowList(identity.key, listOf(prod.withCaSpkiSha256(null)))
        assertEquals(ServerBinding.Allowed(ServerAllowList(identity.key, listOf(prod))), list.check(identity, prod))
    }

    @Test
    fun tokensGoNeitherToPlainHttpNorPastAPinThatWasNotSeen() {
        val list = ServerAllowList(identity.key, listOf(prod))
        assertEquals(ServerBinding.Refused(RefusalReason.CA_NOT_VERIFIED), list.check(identity, prod.withCaSpkiSha256(null)))
        val http = ServerOrigin.of("http", "k8s.example.com", 80)
        assertEquals(ServerBinding.Refused(RefusalReason.NOT_HTTPS), list.allow(http).check(identity, http))
    }

    @Test
    fun aListBelongsToOneIdentity() {
        val list = ServerAllowList(identity.key, listOf(prod))
        assertFailsWith<IllegalArgumentException> { list.check(identity.imported("import-0123456789abcdef"), prod) }
        assertFalse(pin in list.toString())
    }
}
