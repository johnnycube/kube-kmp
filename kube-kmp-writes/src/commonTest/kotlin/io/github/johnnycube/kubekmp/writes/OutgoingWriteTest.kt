package io.github.johnnycube.kubekmp.writes

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutgoingWriteTest {
    private fun write(
        kind: WriteKind = WriteKind.PATCH,
        body: ByteArray? = """{"data":{"password":"aHVudGVyMg=="}}""".encodeToByteArray(),
        query: List<Pair<String, String>> = listOf("dryRun" to "All", "fieldManager" to "pock8s"),
        group: String = "",
        attempt: Int = 1,
    ) = OutgoingWrite(
        kind = kind,
        method = "PATCH",
        server = "https://api.example:6443",
        tlsServerName = null,
        trust = ConnectionTrust(TrustKind.SYSTEM_ROOTS),
        group = group,
        version = "v1",
        resource = "secrets",
        subresource = null,
        namespace = "shop",
        name = "db",
        query = query,
        contentType = "application/merge-patch+json",
        body = body,
        attempt = attempt,
    )

    @Test
    fun theBodyCannotChangeAfterTheCheck() {
        val bytes = "{}".encodeToByteArray()
        val outgoing = write(body = bytes)
        bytes[0] = 'x'.code.toByte()
        assertContentEquals("{}".encodeToByteArray(), outgoing.body())
        outgoing.body()!![0] = 'y'.code.toByte()
        assertContentEquals("{}".encodeToByteArray(), outgoing.body())
        assertNull(write(body = null).body())
    }

    @Test
    fun theQueryCannotChangeAfterTheCheck() {
        val query = mutableListOf("dryRun" to "All")
        val outgoing = write(query = query)
        query += "force" to "true"
        assertEquals(listOf("dryRun" to "All"), outgoing.query)
    }

    @Test
    fun toStringNamesThePathButNeitherQueryNorBody() {
        val text = write(query = listOf("command" to "mysql -psecret")).toString()
        assertEquals(
            "OutgoingWrite(PATCH PATCH https://api.example:6443/api/v1/namespaces/shop/secrets/db, SYSTEM_ROOTS, attempt 1, 36 body bytes)",
            text,
        )
        assertFalse("secret" in text.substringAfter("/db"))
        assertFalse("aHVudGVyMg" in text)
        assertTrue("/apis/apps/v1/" in write(group = "apps").toString())
    }

    @Test
    fun attemptsCountFromOne() {
        assertFailsWith<IllegalArgumentException> { write(attempt = 0) }
        assertEquals(3, write(attempt = 3).attempt)
    }

    @Test
    fun alwaysAllowsEveryWrite() {
        for (kind in WriteKind.entries) {
            assertTrue(SendCheck.Always.allows(valid(kind)), "$kind")
        }
    }

    @Test
    fun theMethodIsTheKinds() {
        val methods = mapOf(
            WriteKind.CREATE to "POST",
            WriteKind.UPDATE to "PUT",
            WriteKind.PATCH to "PATCH",
            WriteKind.DELETE to "DELETE",
            WriteKind.DELETE_COLLECTION to "DELETE",
            WriteKind.EXEC to "GET",
            WriteKind.PORT_FORWARD to "GET",
        )
        for (kind in WriteKind.entries) {
            assertEquals(methods.getValue(kind), valid(kind).method)
            for (other in methods.values.toSet() - methods.getValue(kind)) {
                assertFailsWith<IllegalArgumentException>("$kind $other") { valid(kind, method = other) }
            }
        }
    }

    @Test
    fun theTargetFitsTheKind() {
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.CREATE, name = "db") }
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.DELETE_COLLECTION, subresource = "status") }
        for (kind in listOf(WriteKind.UPDATE, WriteKind.PATCH, WriteKind.DELETE)) {
            assertFailsWith<IllegalArgumentException>("$kind") { valid(kind, name = null) }
        }
        assertEquals("scale", valid(WriteKind.PATCH, subresource = "scale").subresource)
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.EXEC, subresource = "portforward") }
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.PORT_FORWARD, resource = "services") }
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.EXEC, group = "apps") }
        assertFailsWith<IllegalArgumentException> { valid(WriteKind.PORT_FORWARD, name = null) }
    }

    /** A write of [kind] as the client would describe it, with one field changed where asked. */
    private fun valid(
        kind: WriteKind,
        method: String = methodOf(kind),
        group: String = "",
        resource: String = if (streamOf(kind) != null) "pods" else "configmaps",
        subresource: String? = streamOf(kind),
        name: String? = if (kind == WriteKind.CREATE || kind == WriteKind.DELETE_COLLECTION) null else "db",
    ) = OutgoingWrite(
        kind = kind,
        method = method,
        server = "https://api.example:6443",
        tlsServerName = null,
        trust = ConnectionTrust(TrustKind.SYSTEM_ROOTS),
        group = group,
        version = "v1",
        resource = resource,
        subresource = subresource,
        namespace = "shop",
        name = name,
        query = emptyList(),
        contentType = null,
        body = null,
        attempt = 1,
    )

    private fun streamOf(kind: WriteKind): String? = when (kind) {
        WriteKind.EXEC -> "exec"
        WriteKind.PORT_FORWARD -> "portforward"
        else -> null
    }

    private fun methodOf(kind: WriteKind): String = when (kind) {
        WriteKind.CREATE -> "POST"
        WriteKind.UPDATE -> "PUT"
        WriteKind.PATCH -> "PATCH"
        WriteKind.DELETE, WriteKind.DELETE_COLLECTION -> "DELETE"
        WriteKind.EXEC, WriteKind.PORT_FORWARD -> "GET"
    }
}
