package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PkceJvmTest {
    private val sha256 = PlatformCrypto.sha256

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

    /** The set guards `state`, `nonce` and the PKCE parameters: nobody in the process may take one out of it. */
    @Test
    fun theReservedParametersCannotBeChangedThroughACast() {
        assertFails {
            @Suppress("UNCHECKED_CAST")
            (AuthorizationRequest.RESERVED_PARAMETERS as MutableSet<String>).remove("state")
        }
        assertTrue("state" in AuthorizationRequest.RESERVED_PARAMETERS)
        assertTrue("code_challenge" in AuthorizationRequest.RESERVED_PARAMETERS)
    }

    @Test
    fun platformRandomGivesFreshVerifiers() {
        val random = PlatformCrypto.secureRandom
        assertNotEquals(Pkce.create(random, sha256).verifier, Pkce.create(random, sha256).verifier)
    }
}
