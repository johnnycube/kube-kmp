package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal val contractConfigMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

internal fun configMap(name: String): KubeObject =
    KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"$name","namespace":"shop"},"data":{"k":"v"}}""")

/**
 * How a writer honours its check, held equally for the client's writer (`KtorKubeClient` over a local TLS server) and
 * for [FakeKubeClient]'s: a test that writes through the fake sees what the client would do. The same cases as
 * talos-kmp's `TalosWriterContract`, with a 429 where talos-kmp has an unreachable endpoint: kube-kmp never sends a
 * write again after an answer, so a 429 ends the write, where talos-kmp tries the next endpoint of one that could not
 * be reached.
 *
 * A check may be asked more than once per attempt (the client's OkHttp engines ask again where the request leaves
 * their queue), always with the same [OutgoingWrite] for one attempt; the cases look at the attempts, the distinct
 * [OutgoingWrite]s, in order.
 */
abstract class KubeWriterContract {
    /** A client under test and what reached its server. */
    internal interface Subject : AutoCloseable {
        val client: KubeClient

        /** `OutgoingWrite.server` of the subject's writes. */
        val server: String

        /** `OutgoingWrite.trust` of the subject's writes: the TLS trust of its connection, worked out apart. */
        val trust: ConnectionTrust

        /** Every request that reached the server, as `METHOD target`, attempts the server refused with 429 included. */
        fun reached(): List<String>

        /** The bodies of the requests that reached the server, in order; empty for a request without one. */
        fun bodies(): List<String>

        /** Lets the connects of a subject made with `unreachable` succeed from now on. Idempotent. */
        fun reachable()
    }

    /**
     * A client whose server answers the first [throttled] write attempts with 429, as priority and fairness does; with
     * [unreachable], the server cannot be reached (its connects are refused) until [Subject.reachable] is called.
     * [fieldManager] is the client's `defaultFieldManager`.
     */
    internal abstract fun subject(throttled: Int = 0, unreachable: Boolean = false, fieldManager: String? = null): Subject

    /** A check that records what it is asked and answers with [answer]. Asked from any thread. */
    private class Recording(private val answer: (OutgoingWrite) -> Boolean = { true }) : SendCheck {
        val asked = CopyOnWriteArrayList<OutgoingWrite>()

        override fun allows(write: OutgoingWrite): Boolean {
            asked += write
            return answer(write)
        }

        /** The attempts the check was asked about: the distinct [OutgoingWrite]s, in order. */
        fun attempts(): List<OutgoingWrite> = asked.fold(emptyList()) { seen, it -> if (seen.any { s -> s === it }) seen else seen + it }
    }

    private fun contract(block: suspend () -> Unit) = runBlocking { withTimeout(30.seconds) { block() } }

    /** [thrown] itself, or the copy that coroutines' stack trace recovery makes of it, with [thrown] as its cause. */
    private fun assertIsOrRecovered(thrown: Throwable, actual: Throwable) {
        assertTrue(actual === thrown || (actual::class == thrown::class && actual.cause === thrown), "$actual is not $thrown")
    }

    @Test
    fun `an allowed write is sent once, as the check saw it`() = contract {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            val c = contractConfigMaps.obj("c", "shop")
            writer.create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            writer.update(c, configMap("c"))
            writer.patch(c, Patch.Merge("""{"data":{"k":"w"}}"""))
            writer.delete(c)
            writer.deleteCollection(contractConfigMaps.inNamespace("shop"), ListOptions(), everything = true)

            val path = "/api/v1/namespaces/shop/configmaps"
            assertEquals(listOf("POST $path", "PUT $path/c", "PATCH $path/c", "DELETE $path/c", "DELETE $path"), s.reached())
            val attempts = check.attempts()
            assertEquals(
                listOf(
                    listOf(WriteKind.CREATE, "POST", null),
                    listOf(WriteKind.UPDATE, "PUT", "c"),
                    listOf(WriteKind.PATCH, "PATCH", "c"),
                    listOf(WriteKind.DELETE, "DELETE", "c"),
                    listOf(WriteKind.DELETE_COLLECTION, "DELETE", null),
                ),
                attempts.map { listOf(it.kind, it.method, it.name) },
            )
            for (it in attempts) {
                assertEquals(
                    listOf(s.server, null, s.trust, "", "v1", "configmaps", null, "shop", 1),
                    listOf(
                        it.server,
                        it.tlsServerName,
                        it.trust,
                        it.group,
                        it.version,
                        it.resource,
                        it.subresource,
                        it.namespace,
                        it.attempt,
                    ),
                )
            }
            assertEquals(s.bodies(), attempts.map { it.body()?.decodeToString().orEmpty() }, "the bodies as the check saw them")
            assertEquals(listOf(emptyList()), attempts.map { it.query }.distinct())
        }
    }

    @Test
    fun `a write without a field manager names the client's`() = contract {
        subject(fieldManager = "app").use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            val c = contractConfigMaps.obj("c", "shop")
            val own = WriteOptions(fieldManager = "own")
            writer.create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            writer.update(c, configMap("c"), UpdateOptions(own))
            writer.update(c, configMap("c"))
            writer.patch(c, Patch.Merge("""{"data":{"k":"w"}}"""))
            writer.patch(c, Patch.Apply.of(configMap("c"), "applier", force = true))
            writer.delete(c)

            val managers = check.attempts().map { it.query.toMap()["fieldManager"] }
            assertEquals(listOf("app", "own", "app", "app", "applier", null), managers)
            assertEquals(managers, s.reached().map { r -> r.substringAfter("fieldManager=", "").substringBefore('&').ifEmpty { null } })
        }
    }

    @Test
    fun `a refusal at the first attempt sends nothing and is not tried again`() = contract {
        subject().use { s ->
            val check = Recording { false }
            val e =
                assertFailsWith<KubeException.NotSent> {
                    s.client.writer(check).create(contractConfigMaps.inNamespace("shop"), configMap("c"))
                }
            assertEquals(NotSentReason.REFUSED to 1, e.reason to e.attempt)
            assertEquals(0, e.suppressed.size)
            assertEquals(listOf(1), check.attempts().map { it.attempt })
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a throttled write is sent once and fails with the 429`() = contract {
        subject(throttled = 1).use { s ->
            val check = Recording()
            val e =
                assertFailsWith<KubeException.Api> {
                    s.client.writer(check).create(contractConfigMaps.inNamespace("shop"), configMap("c"))
                }
            assertEquals(429, e.code)
            assertEquals(listOf(1), check.attempts().map { it.attempt })
            assertEquals(listOf(emptyList()), check.attempts().map { it.earlierFailures })
            assertEquals(listOf("POST /api/v1/namespaces/shop/configmaps"), s.reached(), "sent once, not again")
        }
    }

    @Test
    fun `a write whose connect failed is tried again, and the check sees why`() = contract {
        subject(unreachable = true).use { s ->
            // The second attempt finds the server: its check makes it reachable, as a network that comes back.
            val check = Recording {
                if (it.attempt == 2) s.reachable()
                true
            }
            s.client.writer(check).create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            val attempts = check.attempts()
            assertEquals(listOf(1, 2), attempts.map { it.attempt })
            assertEquals(listOf(0, 1), attempts.map { it.earlierFailures.size })
            assertEquals(
                TransportFailure.Unreachable,
                (attempts[1].earlierFailures.single() as KubeException.Transport).failure,
            )
            assertEquals(listOf("POST /api/v1/namespaces/shop/configmaps"), s.reached(), "only the attempt that connected")
        }
    }

    @Test
    fun `a check that refuses after a failed connect sends nothing and keeps the failure`() = contract {
        subject(unreachable = true).use { s ->
            val check = Recording { it.earlierFailures.isEmpty() }
            val e = assertFailsWith<KubeException.NotSent> {
                s.client.writer(check).create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            }
            assertEquals(NotSentReason.REFUSED to 2, e.reason to e.attempt)
            assertEquals(TransportFailure.Unreachable, (e.suppressed.single() as KubeException.Transport).failure)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `after a throttled write the caller's next call is a write of its own`() = contract {
        subject(throttled = 1).use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            assertFailsWith<KubeException.Api> { writer.create(contractConfigMaps.inNamespace("shop"), configMap("c")) }
            writer.create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            assertEquals(listOf(1, 1), check.attempts().map { it.attempt }, "each call is a first attempt")
            assertEquals(List(2) { "POST /api/v1/namespaces/shop/configmaps" }, s.reached())
        }
    }

    @Test
    fun `a check that throws an exception sends nothing`() = contract {
        subject().use { s ->
            val thrown = IllegalStateException("no session")
            val check = Recording { throw thrown }
            val e = assertFailsWith<KubeException.NotSent> { s.client.writer(check).delete(contractConfigMaps.obj("c", "shop")) }
            assertEquals(NotSentReason.CHECK_FAILED to 1, e.reason to e.attempt)
            assertTrue(e.cause === thrown)
            assertEquals(1, check.asked.size)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `an error from the check leaves the write unchanged, and nothing is sent`() = contract {
        for (thrown in listOf<Error>(AssertionError("a test's check"), NotImplementedError())) {
            subject().use { s ->
                val check = Recording { throw thrown }
                val e = assertFailsWith<Error> { s.client.writer(check).delete(contractConfigMaps.obj("c", "shop")) }
                assertIsOrRecovered(thrown, e)
                assertEquals(1, check.asked.size, "not tried again")
                assertEquals(emptyList(), s.reached())
            }
        }
    }

    @Test
    fun `a cancellation from the check stays itself, and nothing is sent`() = contract {
        subject().use { s ->
            val thrown = CancellationException("the screen left")
            val check = Recording { throw thrown }
            val e = assertFailsWith<CancellationException> { s.client.writer(check).delete(contractConfigMaps.obj("c", "shop")) }
            assertIsOrRecovered(thrown, e)
            assertEquals(1, check.asked.size)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `the writer of a closed client fails before it asks the check`() = contract {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            s.client.close()
            val delete = assertFailsWith<KubeClientClosedException> { writer.delete(contractConfigMaps.obj("c", "shop")) }
            val exec = assertFailsWith<KubeClientClosedException> { writer.exec(pods.obj("web", "shop"), ExecOptions(listOf("true"))) { } }
            assertEquals(listOf(false, false), listOf(delete.maybeSent, exec.maybeSent), "nothing was sent")
            assertEquals(emptyList(), check.asked)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `arguments are refused before the check is asked`() = contract {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            assertFailsWith<InvalidPathException> { writer.create(contractConfigMaps.allNamespaces(), configMap("c")) }
            assertFailsWith<InvalidPathException> {
                writer.deleteCollection(contractConfigMaps.allNamespaces(), ListOptions(labelSelector = "a=b"))
            }
            assertEquals(emptyList(), check.asked)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a check that turns false between two writes stops the second only`() = contract {
        subject().use { s ->
            var allowed = true
            val writer = s.client.writer { allowed }
            writer.create(contractConfigMaps.inNamespace("shop"), configMap("c1"))
            allowed = false
            assertFailsWith<KubeException.NotSent> { writer.create(contractConfigMaps.inNamespace("shop"), configMap("c2")) }
            assertEquals(listOf("POST /api/v1/namespaces/shop/configmaps"), s.reached())
        }
    }

    @Test
    fun `an exec and a port-forward refused send no upgrade`() = contract {
        subject().use { s ->
            val check = Recording { false }
            val web = pods.obj("web", "shop")
            assertFailsWith<KubeException.NotSent> { s.client.writer(check).exec(web, ExecOptions(listOf("true"))) { } }
            assertFailsWith<KubeException.NotSent> { s.client.writer(check).portForward(web, PortForwardOptions(8080)) { } }
            assertEquals(
                listOf(WriteKind.EXEC to "exec", WriteKind.PORT_FORWARD to "portforward"),
                check.attempts().map {
                    it.kind to
                        it.subresource
                },
            )
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `with the default check every write is sent`() = contract {
        subject().use { s ->
            s.client.writer().create(contractConfigMaps.inNamespace("shop"), configMap("c"))
            assertEquals(listOf("POST /api/v1/namespaces/shop/configmaps"), s.reached())
        }
    }
}
