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

private const val MAX_CAUSES = 16

/**
 * JVM and Android: OkHttp, CIO and JSSE exceptions. The outermost recognisable exception decides, except that
 * a TLS exception anywhere in the chain means TLS, because JSSE wraps handshake failures in socket exceptions.
 */
internal actual fun platformFailure(error: Throwable): TransportFailure? {
    val chain = generateSequence(error) { it.cause }.take(MAX_CAUSES).toList()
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
