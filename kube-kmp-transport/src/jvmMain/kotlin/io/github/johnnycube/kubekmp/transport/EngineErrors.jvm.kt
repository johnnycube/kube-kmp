package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

/**
 * JVM and Android: OkHttp, CIO and JSSE exceptions. The outermost recognisable exception decides, except that
 * a TLS exception anywhere means TLS: JSSE wraps handshake failures in socket exceptions, and OkHttp reports
 * the TLS failure of one address as suppressed by the connect failure of another.
 */
internal actual fun platformFailure(related: List<Throwable>): TransportFailure? {
    val chain = related
    if (chain.any { it is SSLException || it is CertificateException }) return TransportFailure.Tls
    for (cause in chain) {
        when (cause) {
            // OkHttp on Android: the network security config forbids cleartext for this host.
            is UnknownServiceException -> return TransportFailure.InsecureTransportRefused
            is SocketTimeoutException -> return TransportFailure.Timeout(
                if (cause.message.orEmpty().contains("connect", ignoreCase = true)) TimeoutPhase.CONNECT else TimeoutPhase.READ,
            )
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> return TransportFailure.Unreachable
            is EOFException -> return TransportFailure.ConnectionLost
            is ProtocolException -> return TransportFailure.Protocol("invalid HTTP response")
        }
    }
    return if (chain.any { it is IOException }) TransportFailure.ConnectionLost else null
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
