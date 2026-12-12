package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.client.network.sockets.ConnectTimeoutException
import kotlinx.coroutines.CancellationException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [EngineErrors.neverSent] on the JVM: the failures that prove nothing of a request left, which alone let the client
 * send a write again, and the ones that do not. Widening it to any other failure must fail here.
 */
class EngineErrorsTest {
    @Test
    fun aFailedConnectProvesNothingLeft() {
        for (error in listOf(
            UnknownHostException("kube.example"),
            ConnectException("Failed to connect to kube.example/10.0.0.1:6443"),
            NoRouteToHostException("No route to host"),
            // Ktor's OkHttp and CIO engines throw it for a timeout of the TCP connect; it is a ConnectException.
            ConnectTimeoutException("Connect timeout has expired", null),
            // OkHttp tried several addresses: the last refusal, the earlier ones suppressed.
            ConnectException("refused").apply { addSuppressed(ConnectException("refused too")) },
            // The connect failure is the outermost one; what caused it does not matter.
            ConnectException("refused").apply { initCause(IOException("the route")) },
        )) {
            assertTrue(EngineErrors.neverSent(error), "$error")
        }
    }

    @Test
    fun everyOtherFailureMayHaveComeAfterTheRequestLeft() {
        for (error in listOf(
            // A timeout of the socket, whatever its message says: the client reports it as a read timeout.
            SocketTimeoutException("Read timed out"),
            SocketTimeoutException("connect timed out"),
            SocketTimeoutException("timeout"),
            // A connection that was made and broke, even when an earlier connect failure is its cause or suppressed.
            SocketException("Connection reset").apply { initCause(ConnectException("an earlier route")) },
            IOException("unexpected end of stream").apply { addSuppressed(ConnectException("another address")) },
            EOFException("\\n not found: limit=0"),
            IOException("Canceled"),
            // TLS anywhere: a connection was made, whatever is outermost.
            SSLHandshakeException("handshake"),
            ConnectException("refused").apply { addSuppressed(SSLHandshakeException("the other address")) },
            ConnectException("refused").apply { initCause(CertificateException("bad")) },
            UnknownHostException("kube.example").apply { initCause(SSLHandshakeException("handshake")) },
            // Not an engine failure at all, or a cancellation, which never counts.
            IllegalStateException("a bug"),
            CancellationException("cancelled"),
            // The fence refused it: nothing was sent, but it is a fault of kube-kmp, never tried again.
            SendFenceException("DELETE"),
            // OkHttp was about to send it a second time: the first went out.
            SentAgainException(),
        )) {
            assertFalse(EngineErrors.neverSent(error), "$error")
        }
    }

    @Test
    fun theClassificationOfAReadIsTheWholeChains() {
        // What a read is told; a write is told Unreachable only when neverSent holds, which the client checks.
        val reset = SocketException("Connection reset").apply { initCause(ConnectException("an earlier route")) }
        assertEquals(TransportFailure.Unreachable, (EngineErrors.classify(reset) as KubeException.Transport).failure)
        assertFalse(EngineErrors.neverSent(reset))
        assertEquals(
            TransportFailure.Timeout(TimeoutPhase.CONNECT),
            (EngineErrors.classify(SocketTimeoutException("connect timed out")) as KubeException.Transport).failure,
        )
        assertEquals(
            TransportFailure.ConnectionLost,
            (EngineErrors.classify(SentAgainException()) as KubeException.Transport).failure,
        )
    }
}
