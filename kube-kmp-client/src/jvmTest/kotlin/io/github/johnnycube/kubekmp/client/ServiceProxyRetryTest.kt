package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.client.network.sockets.ConnectTimeoutException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A GET through a Service's proxy is tried again only when the engine's failure proves that nothing of it left, as a
 * write: the workload may have worked on anything that reached it. The failures are thrown as the JVM engines throw them.
 */
class ServiceProxyRetryTest {
    private val request = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "up"), port = "web")

    @Test
    fun aConnectThatFailedIsTriedAgain() = runTest {
        for (thrown in listOf(
            ConnectException("Connection refused"),
            UnknownHostException("kube.example"),
            ConnectTimeoutException("Connect timeout has expired", null),
        )) {
            val api = MockApi(this).reply { throw thrown }.json("""{"status":"success"}""")
            assertEquals("""{"status":"success"}""", api.client().serviceProxyGet(request).text())
            assertEquals(2, api.seen.size, "$thrown")
        }
    }

    @Test
    fun aFailureThatMayComeAfterTheRequestLeftIsFinal() = runTest {
        // A reset whose cause is a refused connect of an earlier route is classified Unreachable, yet the request may
        // have left on this connection; a lost connection likewise.
        val reset = SocketException("Connection reset").apply { initCause(ConnectException("an earlier route")) }
        val resetApi = MockApi(this).reply { throw reset }
        val error = assertFailsWith<KubeException.Transport> { resetApi.client().serviceProxyGet(request) }
        assertEquals(TransportFailure.Unreachable, error.failure)
        assertEquals(1, resetApi.seen.size, "never tried again")

        val lost = MockApi(this).reply { throw IOException("unexpected end of stream") }
        assertFailsWith<KubeException.Transport> { lost.client().serviceProxyGet(request) }
        assertEquals(1, lost.seen.size)
    }

    @Test
    fun aConnectThatNeverWorksEndsAfterThePolicysAttempts() = runTest {
        val api = MockApi(this)
        repeat(3) { api.reply { throw ConnectTimeoutException("Connect timeout has expired", null) } }
        val error = assertFailsWith<KubeException.Transport> { api.client().serviceProxyGet(request) }
        assertEquals(TransportFailure.Timeout(TimeoutPhase.CONNECT), error.failure)
        assertEquals(3, api.seen.size)
    }
}
