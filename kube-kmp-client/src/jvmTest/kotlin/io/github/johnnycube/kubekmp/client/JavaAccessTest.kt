package io.github.johnnycube.kubekmp.client

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What Java code sees of the Service proxy limits: plain static fields, no name mangled by an inline class. */
class JavaAccessTest {
    @Test
    fun theLimitsOfTheServiceProxyAreStaticFields() {
        val type = ServiceProxyGet::class.java
        for ((name, value) in listOf("MAX_TIMEOUT_SECONDS" to 300L, "DEFAULT_MAX_BODY_BYTES" to 4L * 1024 * 1024)) {
            val field = type.getField(name)
            assertTrue(Modifier.isStatic(field.modifiers) && Modifier.isFinal(field.modifiers), name)
            assertEquals(Long::class.javaPrimitiveType, field.type, name)
            assertEquals(value, field.getLong(null), name)
        }
    }
}
