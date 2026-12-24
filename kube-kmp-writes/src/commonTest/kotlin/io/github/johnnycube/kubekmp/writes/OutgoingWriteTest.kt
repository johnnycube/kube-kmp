package io.github.johnnycube.kubekmp.writes

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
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
        server: String = "https://api.example:6443",
        version: String = "v1",
        resource: String = "secrets",
        body: ByteArray? = """{"data":{"password":"aHVudGVyMg=="}}""".encodeToByteArray(),
        query: List<Pair<String, String>> = listOf("dryRun" to "All", "fieldManager" to "pock8s"),
        group: String = "",
        subresource: String? = null,
        attempt: Int = 1,
        earlierFailures: List<KubeException> = emptyList(),
    ) = OutgoingWrite(
        kind = kind,
        method = "PATCH",
        server = server,
        tlsServerName = null,
        trust = ConnectionTrust(TrustKind.SYSTEM_ROOTS),
        group = group,
        version = version,
        resource = resource,
        subresource = subresource,
        namespace = "shop",
        name = "db",
        query = query,
        contentType = "application/merge-patch+json",
        body = body,
        attempt = attempt,
        earlierFailures = earlierFailures,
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
    fun aWriteNamesItsServerVersionAndResource() {
        assertFailsWith<IllegalArgumentException> { write(server = "") }
        assertFailsWith<IllegalArgumentException> { write(version = "") }
        assertFailsWith<IllegalArgumentException> { write(resource = "") }
    }

    @Test
    fun anObjectWriteNamesNoSubresourceThatLeadsIntoAWorkload() {
        for (name in listOf("exec", "attach", "portforward", "proxy")) {
            assertFailsWith<IllegalArgumentException>(name) { write(resource = "pods", subresource = name) }
        }
        assertEquals("scale", write(resource = "replicasets", group = "apps", subresource = "scale").subresource)
    }

    @Test
    fun attemptsCountFromOne() {
        assertFailsWith<IllegalArgumentException> { write(attempt = 0) }
        assertEquals(3, write(attempt = 3).attempt)
    }

    @Test
    fun theEarlierFailuresAreACopyOnePerEarlierAttempt() {
        val refused = KubeException.Transport(TransportFailure.Unreachable, "Connection refused")
        val failures = mutableListOf<KubeException>(refused)
        val outgoing = write(attempt = 2, earlierFailures = failures)
        failures += KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.CONNECT))
        assertEquals(listOf<KubeException>(refused), outgoing.earlierFailures)
        assertFalse(outgoing.earlierFailures is MutableList<*>, "read-only, also to a cast")
        assertEquals(emptyList(), write().earlierFailures)
        assertFailsWith<IllegalArgumentException> { write(attempt = 1, earlierFailures = listOf(refused)) }
        assertFailsWith<IllegalArgumentException> { write(attempt = 2, earlierFailures = listOf(refused, refused)) }
        assertEquals(write().toString(), write(attempt = 1).toString())
        assertFalse("refused" in write(attempt = 2, earlierFailures = listOf(refused)).toString())
    }

    @Test
    fun theConstructorOf040StillBuildsAWriteWithoutEarlierFailures() {
        val outgoing = OutgoingWrite(
            WriteKind.DELETE, "DELETE", "https://api.example:6443", null, ConnectionTrust(TrustKind.SYSTEM_ROOTS),
            "", "v1", "configmaps", null, "shop", "db", emptyList(), null, null, 2,
        )
        assertEquals(2, outgoing.attempt)
        assertEquals(emptyList(), outgoing.earlierFailures)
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
