package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TlsProblem
import io.github.johnnycube.kubekmp.core.TransportFailure
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * JVM and Android: OkHttp, CIO and JSSE exceptions. The outermost recognisable exception decides, except that
 * a failed handshake or verification anywhere means TLS: JSSE wraps handshake failures in socket exceptions, and OkHttp
 * reports the TLS failure of one address as suppressed by the connect failure of another.
 *
 * So does any other [SSLException] from inside the handshake ([brokeInHandshake]): the JDK has no more to say about a server
 * that does not speak TLS, such as plain HTTP on the port. OkHttp makes the handshake before it writes a request.
 *
 * Any other [SSLException] is a connection that broke while it was encrypted: Conscrypt reports a reset or a lost network
 * in the middle of an answer as `SSLException: Read error`, the JDK a connection closed without `close_notify`. A read may
 * be tried again then, and it says nothing about the server's certificate.
 */
internal actual fun platformFailure(related: List<Throwable>): TransportFailure? {
    val chain = related
    if (chain.any(::isTlsRefusal) || brokeInHandshake(chain)) return TransportFailure.Tls(tlsProblem(chain))
    for (cause in chain) {
        when (cause) {
            // OkHttp on Android: the network security config forbids cleartext for this host.
            is UnknownServiceException -> return TransportFailure.InsecureTransportRefused
            is SocketTimeoutException -> return TransportFailure.Timeout(
                if (cause.message.orEmpty().contains("connect", ignoreCase = true)) TimeoutPhase.CONNECT else TimeoutPhase.READ,
            )
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> return TransportFailure.Unreachable
            is EOFException -> return TransportFailure.ConnectionLost
            // Its cause may be a timeout of the socket, which says more.
            is SSLException -> if (chain.none { it is SocketTimeoutException }) return TransportFailure.ConnectionLost
            is ProtocolException -> return TransportFailure.Protocol("invalid HTTP response")
        }
    }
    return if (chain.any { it is IOException }) TransportFailure.ConnectionLost else null
}

/** A handshake or a verification that failed: the two sides did not accept each other, and will not the next time. */
private fun isTlsRefusal(error: Throwable): Boolean = error is SSLHandshakeException ||
    error is SSLPeerUnverifiedException ||
    error is CertificateException ||
    // With TLS 1.3 a server refuses the client's certificate after the handshake. The JDK still reports a handshake failure
    // then, Conscrypt an SSLProtocolException with the name BoringSSL has for the alert.
    (error is SSLException && REFUSAL_ALERT.containsMatchIn(error.message.orEmpty()))

/**
 * Whether a handshake failed for what the server sent, and not because the network broke under it, which has a socket's
 * exception as its cause; one of another address of the host says nothing here. Only the stack trace tells: OkHttp hands on
 * what `SSLSocket.startHandshake` threw as it is, and no listener or interceptor of it sees the connect of a WebSocket.
 * Without stack traces it is a lost connection.
 */
private fun brokeInHandshake(chain: List<Throwable>): Boolean = chain.any { error ->
    error is SSLException && error.stackTrace.any { it.methodName == "startHandshake" } &&
        generateSequence(error.cause) { it.cause }.take(MAX_CAUSES)
            .none { it is SocketException || it is SocketTimeoutException || it is EOFException }
}

/** Causes can form a circle. */
private const val MAX_CAUSES = 16

private val REFUSAL_ALERT = Regex("ALERT_[A-Z_]*(CERTIFICATE|UNKNOWN_CA|ACCESS_DENIED|HANDSHAKE_FAILURE)")

/** Why, from the exception types of JSSE, Conscrypt and OkHttp. Their messages name the server and are not kept. */
private fun tlsProblem(chain: List<Throwable>): TlsProblem = when {
    chain.any { it is CertificateExpiredException } -> TlsProblem.CERTIFICATE_EXPIRED
    chain.any { it is CertificateNotYetValidException } -> TlsProblem.CERTIFICATE_NOT_YET_VALID
    // The JDK finds no path to an anchor; Android's trust manager says so in its message only.
    chain.any { it is CertPathBuilderException } -> TlsProblem.UNTRUSTED_ISSUER
    chain.any {
        it is CertPathValidatorException &&
            (it.reason == PKIXReason.NO_TRUST_ANCHOR || it.message.orEmpty().startsWith("Trust anchor for certification path not found"))
    } -> TlsProblem.UNTRUSTED_ISSUER
    // OkHttp's own check of the host name, after a handshake that succeeded.
    chain.any { it is SSLPeerUnverifiedException } -> TlsProblem.HOST_NAME_MISMATCH
    else -> TlsProblem.UNKNOWN
}

/**
 * JVM and Android: the outermost failure is one of making the connection, and no TLS failure is in it. OkHttp and CIO
 * resolve and connect before they write a request, and a request on a pooled connection never connects, so these come
 * only before anything left: [UnknownHostException], [ConnectException] and [NoRouteToHostException]. Ktor's
 * `ConnectTimeoutException`, which its OkHttp and CIO engines throw for a timeout of the TCP connect, is a
 * [ConnectException]. A bare `SocketTimeoutException` is not taken, whatever its message: the client reports it as a
 * read timeout. A TLS failure means a connection was made; its handshake comes before the request too, but it is never
 * retried anyway.
 */
internal actual fun platformNeverSent(related: List<Throwable>): Boolean {
    if (related.any { it is SSLException || it is CertificateException }) return false
    val outer = related.first()
    return outer is UnknownHostException || outer is ConnectException || outer is NoRouteToHostException
}

/** OkHttp's message for a refused WebSocket upgrade: `Expected HTTP 101 response but was '403 Forbidden'`. */
private val EXPECTED_101 = Regex("""^Expected HTTP 101 response but was '(\d{3})[ ']""")

/**
 * JVM and Android: the answer [UpgradeRefusalInterceptor] kept, or else the status of OkHttp's own message for an
 * OkHttp engine that was not built by [OkHttpEngineFactory].
 */
internal actual fun platformUpgradeRefusal(related: List<Throwable>): UpgradeRefusal? {
    related.firstNotNullOfOrNull { it as? UpgradeRefusedException }?.let { return UpgradeRefusal(it.status, it.body) }
    for (cause in related) {
        if (cause !is ProtocolException) continue
        val match = EXPECTED_101.find(cause.message.orEmpty()) ?: continue
        return UpgradeRefusal(match.groupValues[1].toInt(), null)
    }
    return null
}

/**
 * A WebSocket upgrade answered with [status] instead of 101, with the start of the answer. Thrown by
 * [UpgradeRefusalInterceptor] inside OkHttp; the message never carries the body.
 */
internal class UpgradeRefusedException(
    val status: Int,
    val body: String?,
) : IOException("The WebSocket upgrade was refused with HTTP $status")
