package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TlsProblem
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
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.crypto.AEADBadTagException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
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

    private fun failure(error: Throwable) = (EngineErrors.classify(error) as KubeException.Transport).failure

    @Test
    fun aConnectionThatBreaksWhileEncryptedIsLostNotATlsRefusal() {
        for (error in listOf(
            // Conscrypt: the network went away in the middle of an answer.
            SSLException("Read error: ssl=0x7b1c: I/O error during system call, Software caused connection abort"),
            SSLException("Connection reset", SocketException("Connection reset")),
            // The JDK: the peer closed without close_notify, or a record was damaged.
            SSLException("closing inbound before receiving peer's close_notify"),
            SSLProtocolException("Unexpected plaintext packet received"),
            SSLException("Tag mismatch", AEADBadTagException("Tag mismatch")),
            IOException("canceled", SSLException("Socket is closed")),
        )) {
            assertEquals(TransportFailure.ConnectionLost, failure(error), "$error")
            // The request may have left, so a write is not sent again.
            assertFalse(EngineErrors.neverSent(error), "$error")
        }
        assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), failure(SSLException("read", SocketTimeoutException("Read timed out"))))
    }

    /** Named as the call of `SSLSocket` that OkHttp makes the handshake with, for the stack trace of what is thrown in it. */
    private fun startHandshake(cause: Throwable? = null) = SSLException("Unsupported or unrecognized SSL message", cause)

    @Test
    fun aTlsFailureInsideTheHandshakeIsTlsUnlessTheNetworkBroke() {
        for (error in listOf(
            startHandshake(),
            IOException("wrapped", startHandshake()),
            // OkHttp tried two addresses: nothing listens on one, and the server on the other does not speak TLS.
            ConnectException("refused").apply { addSuppressed(startHandshake()) },
        )) {
            assertEquals(TransportFailure.Tls(), failure(error), "$error")
            assertFalse(EngineErrors.neverSent(error), "$error")
        }
        for (cause in listOf(SocketException("Connection reset"), EOFException("closed"), SocketException("Broken pipe"))) {
            assertEquals(TransportFailure.ConnectionLost, failure(startHandshake(cause)), "$cause")
        }
        assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), failure(startHandshake(SocketTimeoutException("Read timed out"))))
    }

    @Test
    fun aRefusedHandshakeOrCertificateIsTlsWithItsReason() {
        fun handshake(cause: Throwable? = null) = SSLHandshakeException("handshake").apply { cause?.let(::initCause) }
        // Android's trust manager gives no reason with a missing anchor, only these words.
        val noAnchor = CertPathValidatorException("Trust anchor for certification path not found.")
        val noAnchorReason = CertPathValidatorException("path", null, null, -1, PKIXReason.NO_TRUST_ANCHOR)
        val cases = listOf(
            handshake() to TlsProblem.UNKNOWN,
            handshake(CertificateException("bad")) to TlsProblem.UNKNOWN,
            handshake(CertificateException(CertPathValidatorException("other"))) to TlsProblem.UNKNOWN,
            handshake(CertificateException(noAnchor)) to TlsProblem.UNTRUSTED_ISSUER,
            handshake(CertificateException(noAnchorReason)) to TlsProblem.UNTRUSTED_ISSUER,
            handshake(CertificateException(CertPathBuilderException("no path"))) to TlsProblem.UNTRUSTED_ISSUER,
            handshake(CertPathValidatorException("validity", CertificateExpiredException("in 2025"))) to TlsProblem.CERTIFICATE_EXPIRED,
            handshake(CertificateNotYetValidException("from 2030")) to TlsProblem.CERTIFICATE_NOT_YET_VALID,
            SSLPeerUnverifiedException("Hostname kube.example not verified") to TlsProblem.HOST_NAME_MISMATCH,
            // The TLS failure of one address, suppressed by the connect failure of the other.
            ConnectException("refused").apply { addSuppressed(handshake(noAnchor)) } to TlsProblem.UNTRUSTED_ISSUER,
            // Conscrypt, TLS 1.3: the server refuses the client's certificate after the handshake.
            SSLProtocolException("Read error: ssl=0x7b: Failure in SSL library\nerror:10000: SSL routines:TLSV1_ALERT_UNKNOWN_CA") to
                TlsProblem.UNKNOWN,
            SSLProtocolException("SSL_read: SSLV3_ALERT_CERTIFICATE_EXPIRED") to TlsProblem.UNKNOWN,
        )
        for ((error, reason) in cases) {
            assertEquals(TransportFailure.Tls(reason), failure(error), "$error")
            assertFalse(EngineErrors.neverSent(error), "$error")
        }
    }
}
