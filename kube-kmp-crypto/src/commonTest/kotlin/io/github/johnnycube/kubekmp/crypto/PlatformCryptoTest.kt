package io.github.johnnycube.kubekmp.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class PlatformCryptoTest {
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun sha256(text: String): String = hex(PlatformCrypto.sha256.digest(text.encodeToByteArray()))

    @Test
    fun sha256MatchesTheFips180Vectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256("abc"))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
        assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", sha256("a".repeat(1_000_000)))
    }

    @Test
    fun secureRandomReturnsTheRequestedNumberOfFreshBytes() {
        val random = PlatformCrypto.secureRandom
        assertEquals(0, random.next(0).size)
        assertEquals(32, random.next(32).size)
        assertEquals(4096, random.next(4096).size)
        // 2^-256 chance of a false failure.
        assertFalse(random.next(32).contentEquals(random.next(32)))
        assertFailsWith<IllegalArgumentException> { random.next(-1) }
    }
}
