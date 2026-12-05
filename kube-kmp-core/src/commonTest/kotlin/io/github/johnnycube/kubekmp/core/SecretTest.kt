package io.github.johnnycube.kubekmp.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecretTest {
    private data class Holder(val token: Secret)

    @Test
    fun toStringNeverContainsTheValue() {
        val secret = Secret("s3cr3t-refresh-token")
        assertFalse("s3cr3t" in secret.toString())
        assertFalse("s3cr3t" in Holder(secret).toString())
    }

    @Test
    fun revealReturnsTheValue() {
        assertEquals("abc", Secret("abc").reveal())
    }

    @Test
    fun equalityComparesValues() {
        assertEquals(Secret("abc"), Secret("abc"))
        assertNotEquals(Secret("abc"), Secret("abd"))
        assertNotEquals(Secret("abc"), Secret("abcd"))
        assertTrue(Secret("").isEmpty)
    }
}
