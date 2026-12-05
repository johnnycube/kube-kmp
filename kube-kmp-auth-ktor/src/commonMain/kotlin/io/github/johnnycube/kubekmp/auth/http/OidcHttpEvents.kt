package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.transport.SensitiveHeaders
import kotlin.time.Duration

/**
 * One HTTP exchange with an identity provider, for diagnostics. The library logs nothing by itself.
 *
 * What an event never contains: bodies (they carry codes, verifiers and tokens), the query string, and the
 * values of sensitive headers; every header value went through [SensitiveHeaders.redact], so the `Authorization`
 * of a confidential client reads `***`.
 */
public class OidcHttpEvent(
    /** Which call. */
    public val operation: OidcOperation,
    /** Host of the endpoint. */
    public val host: String,
    /** Path of the endpoint, without query. */
    public val path: String,
    /** HTTP status, or null when no answer arrived. */
    public val status: Int?,
    /** The problem when the call failed, else null. */
    public val problem: OidcHttpProblem?,
    /** Time until the exchange finished or failed. */
    public val elapsed: Duration,
    /** Request headers, redacted. */
    public val requestHeaders: List<Pair<String, String>>,
) {
    override fun toString(): String = "$operation $host$path -> ${status ?: problem} in $elapsed"
}

/** Receives an [OidcHttpEvent] per exchange. Must be fast and must not throw. Debug builds only, or INFO at most. */
public fun interface OidcHttpListener {
    /** One exchange finished. */
    public fun onEvent(event: OidcHttpEvent)
}
