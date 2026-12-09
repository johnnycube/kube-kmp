package io.github.johnnycube.kubekmp.writes

import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** On the JVM a Kotlin list may be a java.util list that a cast changes; the query of an OutgoingWrite must not be. */
class OutgoingWriteQueryTest {
    private val write = OutgoingWrite(
        kind = WriteKind.EXEC,
        method = "GET",
        server = "https://a.example",
        tlsServerName = null,
        group = "",
        version = "v1",
        resource = "pods",
        subresource = "exec",
        namespace = "ns",
        name = "p",
        query = listOf("command" to "ls", "container" to "c"),
        contentType = null,
        body = null,
        attempt = 1,
    )

    @Test
    fun aCheckCannotChangeTheQueryItIsGiven() {
        // Review probe 4: a check that rewrites the command of the instance it is given. Kotlin refuses the cast to a
        // mutable list of a read-only Kotlin list, and the java.util.List methods, which Java code or reflection
        // reach, throw.
        assertFailsWith<ClassCastException> {
            @Suppress("UNCHECKED_CAST")
            (write.query as MutableList<Pair<String, String>>)[0] = "command" to "rm"
        }
        val list = java.util.List::class.java
        val rm = "command" to "rm"
        assertRefused { list.getMethod("set", Int::class.javaPrimitiveType, Any::class.java).invoke(write.query, 0, rm) }
        assertRefused { list.getMethod("add", Any::class.java).invoke(write.query, rm) }
        assertRefused { list.getMethod("remove", Int::class.javaPrimitiveType).invoke(write.query, 0) }
        assertRefused { list.getMethod("clear").invoke(write.query) }
        assertRefused { list.getMethod("clear").invoke(write.query.subList(0, 1)) }
        val iterator = write.query.iterator().also { it.next() }
        assertRefused { java.util.Iterator::class.java.getMethod("remove").invoke(iterator) }
        val listIterator = write.query.listIterator().also { it.next() }
        assertRefused { java.util.ListIterator::class.java.getMethod("set", Any::class.java).invoke(listIterator, rm) }
        assertEquals(listOf("command" to "ls", "container" to "c"), write.query)
    }

    private fun assertRefused(mutation: () -> Unit) {
        val thrown = assertFailsWith<InvocationTargetException> { mutation() }
        assertIs<UnsupportedOperationException>(thrown.cause)
    }
}
