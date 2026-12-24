package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.ktor.client.network.sockets.ConnectTimeoutException
import kotlinx.coroutines.test.runTest
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
private const val DEPLOYMENT =
    """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":3}}"""

/**
 * A write is tried again only when the engine's failure proves that nothing of the attempt left (the connect failed),
 * and the check of the next attempt is told why (`OutgoingWrite.earlierFailures`). Every other failure ends the write:
 * the server may have read it. The engine failures are thrown as the JVM engines throw them; MockEngine stands for the
 * engine, so "seen" counts the attempts handed to it.
 */
class WriteSentOnceTest {
    private val web = deployments.obj("web", "shop")

    private class Recording : SendCheck {
        val seen = ArrayList<OutgoingWrite>()

        override fun allows(write: OutgoingWrite): Boolean {
            seen += write
            return true
        }
    }

    /** Failures of the connect, which happen before the request is written. */
    private val beforeTheRequest: List<Pair<Throwable, TransportFailure>> = listOf(
        ConnectException("Failed to connect to kube.example/10.0.0.1:6443") to TransportFailure.Unreachable,
        UnknownHostException("kube.example") to TransportFailure.Unreachable,
        NoRouteToHostException("No route to host") to TransportFailure.Unreachable,
        ConnectTimeoutException("Connect timeout has expired", null) to TransportFailure.Timeout(TimeoutPhase.CONNECT),
    )

    @Test
    fun aWriteWhoseConnectFailedIsTriedAgainAndTheCheckIsToldWhy() = runTest {
        for ((thrown, failure) in beforeTheRequest) {
            val api = MockApi(this).reply { throw thrown }.json(DEPLOYMENT)
            val check = Recording()
            api.client().writer(check).patch(web, Patch.Merge("{}"))
            assertEquals(2, api.seen.size, "$thrown")
            assertEquals(listOf(1, 2), check.seen.map { it.attempt }, "$thrown")
            assertEquals(emptyList(), check.seen[0].earlierFailures)
            val earlier = assertIs<KubeException.Transport>(check.seen[1].earlierFailures.single(), "$thrown")
            assertEquals(failure, earlier.failure, "$thrown")
        }
    }

    @Test
    fun aCheckThatRefusesKnowingWhyEndsTheWriteWithTheEarlierFailures() = runTest {
        val api = MockApi(this).reply { throw ConnectException("Connection refused") }
        val check = SendCheck { it.earlierFailures.isEmpty() }
        val error = assertFailsWith<KubeException.NotSent> { api.client().writer(check).delete(web) }
        assertEquals(NotSentReason.REFUSED to 2, error.reason to error.attempt)
        assertEquals(TransportFailure.Unreachable, assertIs<KubeException.Transport>(error.suppressedExceptions.single()).failure)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun aWriteWhoseConnectNeverWorksEndsAfterThePolicysAttempts() = runTest {
        val api = MockApi(this)
        repeat(3) { api.reply { throw ConnectException("Connection refused") } }
        val check = Recording()
        val error = assertFailsWith<KubeException.Transport> { api.client().writer(check).delete(web) }
        assertEquals(TransportFailure.Unreachable, error.failure)
        assertEquals(3, api.seen.size)
        assertEquals(listOf(0, 1, 2), check.seen.map { it.earlierFailures.size })
    }

    @Test
    fun aFailureThatMayComeAfterTheRequestLeftEndsTheWrite() = runTest {
        val broken = SocketException("Connection reset").apply { initCause(ConnectException("an earlier route")) }
        val tls = SSLHandshakeException("handshake").apply { addSuppressed(ConnectException("another address")) }
        val cases: List<Pair<Throwable, TransportFailure>> = listOf(
            SocketTimeoutException("Read timed out") to TransportFailure.Timeout(TimeoutPhase.READ),
            // The engines turn the timeout of a connect into Ktor's ConnectTimeoutException; a bare one is a read's.
            SocketTimeoutException("Connect timed out") to TransportFailure.Timeout(TimeoutPhase.READ),
            SocketTimeoutException("timeout") to TransportFailure.Timeout(TimeoutPhase.READ),
            EOFException("\\n not found: limit=0") to TransportFailure.ConnectionLost,
            IOException("unexpected end of stream") to TransportFailure.ConnectionLost,
            // A read would call it unreachable by the cause it carries, yet the outermost failure is of a connection that
            // was made: for a write the outcome is not known, so it is a lost connection, never "nothing was sent".
            broken to TransportFailure.ConnectionLost,
            tls to TransportFailure.Tls(),
        )
        for ((thrown, failure) in cases) {
            val api = MockApi(this).reply { throw thrown }.json(DEPLOYMENT)
            val check = Recording()
            val error = assertFailsWith<KubeException.Transport>("$thrown") { api.client().writer(check).patch(web, Patch.Merge("{}")) }
            assertEquals(failure, error.failure, "$thrown")
            assertEquals(1, api.seen.size, "$thrown: not sent again")
            assertEquals(1, check.seen.size)
        }
    }

    @Test
    fun aWriteIsUnreachableOnlyWhenTheEngineProvesNothingLeft() = runTest {
        // A read keeps the engine's classification; a write gets it only when proven (exec and port-forward alike).
        val reset = { SocketException("Connection reset").apply { initCause(ConnectException("an earlier route")) } }
        val read = MockApi(this)
        repeat(3) { read.reply { throw reset() } }
        assertEquals(TransportFailure.Unreachable, assertFailsWith<KubeException.Transport> { read.client().get(web) }.failure)
        val write = MockApi(this).reply { throw reset() }
        val lost = assertFailsWith<KubeException.Transport> { write.client().writer().delete(web) }
        assertEquals(TransportFailure.ConnectionLost, lost.failure)
        assertEquals(1, write.seen.size)
        // Proven: the connect was refused.
        val refused = MockApi(this)
        repeat(3) { refused.reply { throw ConnectException("Connection refused") } }
        assertEquals(
            TransportFailure.Unreachable,
            assertFailsWith<KubeException.Transport> {
                refused.client().writer().delete(web)
            }.failure,
        )
    }

    @Test
    fun aReadIsStillTriedAgainAfterAConnectFailureAndALostConnection() = runTest {
        for (thrown in listOf(ConnectException("Connection refused"), IOException("unexpected end of stream"))) {
            val api = MockApi(this).reply { throw thrown }.json(DEPLOYMENT)
            assertEquals("web", api.client().get(web).name)
            assertEquals(2, api.seen.size, "$thrown")
        }
    }

    @Test
    fun aCreateWhoseConnectFailedIsSentOnceWhenItLeaves() = runTest {
        val api = MockApi(this).reply { throw UnknownHostException("kube.example") }.json(DEPLOYMENT)
        api.client().writer().create(deployments.inNamespace("shop"), KubeObject.parse(DEPLOYMENT))
        assertTrue(api.seen.all { it.method == "POST" })
        assertEquals(2, api.seen.size, "the failed connect and the one attempt that left")
    }
}
