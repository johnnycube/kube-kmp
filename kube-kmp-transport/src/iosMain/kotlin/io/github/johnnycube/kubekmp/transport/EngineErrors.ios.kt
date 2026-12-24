package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TlsProblem
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSURLErrorDomain

// NSURLError codes, from NSURLError.h.
private const val TIMED_OUT = -1001L
private const val CANNOT_FIND_HOST = -1003L
private const val CANNOT_CONNECT_TO_HOST = -1004L
private const val NETWORK_CONNECTION_LOST = -1005L
private const val DNS_LOOKUP_FAILED = -1006L
private const val NOT_CONNECTED_TO_INTERNET = -1009L
private const val BAD_SERVER_RESPONSE = -1011L
private const val APP_TRANSPORT_SECURITY_REQUIRES_SECURE_CONNECTION = -1022L

// -1200 secure connection failed to -1206 client certificate required: every TLS and certificate failure.
private const val TLS_LOWEST = -1206L
private const val TLS_HIGHEST = -1200L
private const val SERVER_CERTIFICATE_HAS_BAD_DATE = -1201L
private const val SERVER_CERTIFICATE_HAS_UNKNOWN_ROOT = -1203L
private const val SERVER_CERTIFICATE_NOT_YET_VALID = -1204L

/**
 * iOS: the `NSError` inside Ktor's [DarwinHttpRequestException]. Untested on a device or simulator: the codes
 * follow `NSURLError.h`. Pin mismatches never get here, because the challenge handler of
 * [DarwinEngineFactory] throws the `KubeException` itself and Ktor rethrows it.
 */
internal actual fun platformFailure(related: List<Throwable>): TransportFailure? {
    val darwin = related.filterIsInstance<DarwinHttpRequestException>().firstOrNull() ?: return null
    val nsError = darwin.origin
    if (nsError.domain != NSURLErrorDomain) return TransportFailure.ConnectionLost
    return when (val code = nsError.code) {
        TIMED_OUT -> TransportFailure.Timeout(TimeoutPhase.READ)
        CANNOT_FIND_HOST, CANNOT_CONNECT_TO_HOST, DNS_LOOKUP_FAILED, NOT_CONNECTED_TO_INTERNET -> TransportFailure.Unreachable
        NETWORK_CONNECTION_LOST -> TransportFailure.ConnectionLost
        BAD_SERVER_RESPONSE -> TransportFailure.Protocol("invalid HTTP response")
        APP_TRANSPORT_SECURITY_REQUIRES_SECURE_CONNECTION -> TransportFailure.InsecureTransportRefused
        in TLS_LOWEST..TLS_HIGHEST -> TransportFailure.Tls(tlsProblem(code))
        else -> TransportFailure.ConnectionLost
    }
}

/** `HasBadDate` is an expired certificate. `Untrusted` (-1202) may be a wrong host name as well, so it says nothing. */
private fun tlsProblem(code: Long): TlsProblem = when (code) {
    SERVER_CERTIFICATE_HAS_BAD_DATE -> TlsProblem.CERTIFICATE_EXPIRED
    SERVER_CERTIFICATE_NOT_YET_VALID -> TlsProblem.CERTIFICATE_NOT_YET_VALID
    SERVER_CERTIFICATE_HAS_UNKNOWN_ROOT -> TlsProblem.UNTRUSTED_ISSUER
    else -> TlsProblem.UNKNOWN
}

/**
 * iOS: a host NSURLSession could not find or connect to, which it reports only for a connection it could not make.
 * Not `NSURLErrorNotConnectedToInternet` (also mapped to `Unreachable`), which it may report for a request under way
 * when the network goes. Untested on a device or simulator, as [platformFailure].
 */
internal actual fun platformNeverSent(related: List<Throwable>): Boolean {
    val darwin = related.firstOrNull() as? DarwinHttpRequestException ?: return false
    val nsError = darwin.origin
    return nsError.domain == NSURLErrorDomain && nsError.code in setOf(CANNOT_FIND_HOST, CANNOT_CONNECT_TO_HOST, DNS_LOOKUP_FAILED)
}

/**
 * iOS: none known. How the Darwin engine reports a refused WebSocket upgrade is untested; the client falls back to
 * [platformFailure] then.
 */
internal actual fun platformUpgradeRefusal(related: List<Throwable>): UpgradeRefusal? = null
