package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private const val CONFIG_MAP = """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"c","namespace":"shop"}}"""

/** Holds every GET of a `slow-` object until [release]; answers everything else at once. Records what arrived. */
private class HoldingServer : Dispatcher() {
    val arrived: MutableList<RecordedRequest> = Collections.synchronizedList(ArrayList())
    val held = AtomicInteger()
    private val gate = CountDownLatch(1)

    override fun dispatch(request: RecordedRequest): MockResponse {
        arrived += request
        if (request.method == "GET" && request.target.contains("/slow-")) {
            held.incrementAndGet()
            gate.await(30, TimeUnit.SECONDS)
        }
        return MockResponse.Builder().addHeader("Content-Type", "application/json").body(CONFIG_MAP).build()
    }

    fun release() = gate.countDown()

    fun writes(): List<String> = synchronized(arrived) { arrived.filter { it.method != "GET" }.map { "${it.method} ${it.target}" } }
}

/**
 * A write must not leave after its check turned false while it waited in the engine's queue. The OkHttp engines
 * of kube-kmp run 256 calls per host; with that many reads held by the server, a write waits in the dispatcher's queue
 * after the check said yes before the engine got it. The engine asks the check again when it lets the write out.
 */
class WriteQueueTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val server = MockWebServer()
    private val holding = HoldingServer()
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))

    @AfterTest
    fun tearDown() {
        holding.release()
        runBlocking { engines.close() }
        server.close()
    }

    private suspend fun client(): KubeClient {
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        server.dispatcher = holding
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val connection = ClusterConnection(
            ServerEndpoint.parse("https://localhost:${server.port}"),
            TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
            StaticTokenCredentialSource(Secret("token-1")),
        )
        return KubeClients.create(connection, engines)
    }

    @Test
    fun aWriteQueuedBehindSlowCallsNeverLeavesAfterItsCheckTurnedFalse() = runBlocking<Unit> {
        withTimeout(60.seconds) {
            val client = client()
            val transport = KubeClientConfig().transport
            val spec = EngineSpec(TlsConfig(TlsTrust.CustomCa(root.certificatePem())), transport.timeouts, transport.limits)
            assertTrue(SendGates.covers(engines.tls.engineFor(spec)), "the engine asks where a request leaves its queue")
            // Every slot of the dispatcher for this host is taken by a read the server holds.
            val reads = (0 until SLOTS).map { n -> async(Dispatchers.IO) { client.get(configMaps.obj("slow-$n", "shop")) } }
            while (holding.held.get() < SLOTS) delay(20)

            // The control: a write whose check stays true. The other: one whose check turns false while it waits.
            val controlAsked = AtomicInteger()
            val control = SendCheck {
                controlAsked.incrementAndGet()
                true
            }
            val allowed = AtomicBoolean(true)
            val seen = Collections.synchronizedList(ArrayList<OutgoingWrite>())
            val lapsing = SendCheck { write ->
                seen += write
                allowed.get()
            }
            val kept = async(Dispatchers.IO) { client.writer(control).delete(configMaps.obj("kept", "shop")) }
            val lapsed = async(Dispatchers.IO) { runCatching { client.writer(lapsing).delete(configMaps.obj("lapsed", "shop")) } }
            while (controlAsked.get() < 1 || seen.size < 1) delay(20)
            delay(300)
            assertEquals(emptyList(), holding.writes(), "both writes wait in the queue after their checks said yes")

            allowed.set(false)
            holding.release()
            reads.awaitAll()
            kept.await()
            val error = assertFailsWith<KubeException.NotSent> { lapsed.await().getOrThrow() }
            assertEquals(NotSentReason.REFUSED to 1, error.reason to error.attempt)
            assertEquals(2, seen.size, "asked before the queue and where the write left it")
            assertTrue(seen[0] === seen[1], "the same attempt both times")
            assertEquals(2, controlAsked.get())

            delay(300)
            assertEquals(listOf("DELETE /api/v1/namespaces/shop/configmaps/kept"), holding.writes())
            assertFalse(holding.arrived.any { it.headers[SendGates.HEADER] != null }, "the gate's header never leaves the engine")
        }
    }

    /** A check that says yes before the engine and something else where the write leaves its queue. */
    private fun secondAnswer(second: () -> Boolean): SendCheck {
        val asked = AtomicInteger()
        return SendCheck { if (asked.incrementAndGet() == 1) true else second() }
    }

    @Test
    fun theSecondAskingEndsTheCallAsTheFirstWould() = runBlocking<Unit> {
        withTimeout(30.seconds) {
            val client = client()
            val target = configMaps.obj("c", "shop")

            val refused = assertFailsWith<KubeException.NotSent> { client.writer(secondAnswer { false }).delete(target) }
            assertEquals(NotSentReason.REFUSED to null, refused.reason to refused.cause)

            val failed = assertFailsWith<KubeException.NotSent> { client.writer(secondAnswer { error("broken") }).delete(target) }
            assertEquals(NotSentReason.CHECK_FAILED to "broken", failed.reason to failed.cause?.message)

            // An Error is no refusal: it propagates, carried from the engine's thread to the caller.
            val assertion = assertFailsWith<AssertionError> { client.writer(secondAnswer { throw AssertionError("own") }).delete(target) }
            assertEquals("own", assertion.message)
            assertFailsWith<NotImplementedError> { client.writer(secondAnswer { TODO() }).delete(target) }

            assertEquals(emptyList(), holding.writes(), "nothing of a write the second asking stopped was sent")
            client.writer(secondAnswer { true }).delete(target)
            assertEquals(listOf("DELETE /api/v1/namespaces/shop/configmaps/c"), holding.writes())
        }
    }

    private companion object {
        /** OkHttpEngineFactory's calls per host. */
        const val SLOTS = 256
    }
}
