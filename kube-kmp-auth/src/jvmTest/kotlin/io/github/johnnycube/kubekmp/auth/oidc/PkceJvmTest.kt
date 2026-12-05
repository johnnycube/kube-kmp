package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PkceJvmTest {
    private val sha256 = Sha256 { MessageDigest.getInstance("SHA-256").digest(it) }

    @Test
    fun matchesTheVectorOfRfc7636AppendixB() {
        val pkce = Pkce.fromVerifier(Secret("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"), sha256)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", pkce.challenge)
        assertEquals("S256", pkce.method)
    }

    @Test
    fun createsUrlSafeVerifierOfValidLength() {
        val pkce = Pkce.create(random = { size -> ByteArray(size) { (it * 7).toByte() } }, sha256 = sha256)
        assertEquals(43, pkce.verifier.reveal().length)
        assertTrue(pkce.verifier.reveal().all { it.isLetterOrDigit() || it in "-_" })
        assertEquals(43, pkce.challenge.length)
    }
}
