package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What Java code sees: static fields for the Service proxy limits, and no method named after a word of the language. */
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

    @Test
    fun noMethodHasTheNameOfAJavaKeyword() {
        val keywords = "boolean byte char double float int long short void null true false class interface enum default switch case new"
            .split(' ').toSet()
        val types = listOf(KubeObject::class, ResourceRef::class, KubeException.Api::class, KubeClient::class, DeleteOptions::class)
        for (type in types) {
            assertEquals(emptySet(), type.java.methods.map { it.name }.toSet() intersect keywords, type.java.name)
        }
        val obj = KubeObject.parse("""{"spec":{"replicas":3,"paused":true}}""")
        assertEquals(3L, KubeObject::class.java.getMethod("longAt", Array<String>::class.java).invoke(obj, arrayOf("spec", "replicas")))
        assertEquals(true, KubeObject::class.java.getMethod("booleanAt", Array<String>::class.java).invoke(obj, arrayOf("spec", "paused")))
    }
}
