package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.HttpMethod
import io.github.johnnycube.kubekmp.transport.SensitiveHeaders
import kotlin.time.Duration

/**
 * One HTTP exchange of a [KtorKubeClient], for diagnostics. The library logs nothing by itself; a consumer that
 * wants a request log installs an [HttpEventListener] and decides where it goes.
 *
 * What an event can never contain (security review, requirements 16, 17 and 20): bodies, the query string
 * (it can carry selectors and continue tokens), and the values of sensitive headers. Every header value has
 * passed through [SensitiveHeaders.redact], so `Authorization` reads `***`.
 */
public class HttpEvent(
    /** Method. */
    public val method: HttpMethod,
    /** Request path below the server base path, without query. */
    public val path: String,
    /** HTTP status, or null when no answer arrived. */
    public val status: Int?,
    /** Short description of the failure when no answer arrived, for example `Timeout(phase=CONNECT)`. */
    public val failure: String?,
    /** Time until the response headers arrived or the exchange failed. */
    public val elapsed: Duration,
    /** Request headers, redacted. */
    public val requestHeaders: List<Pair<String, String>>,
    /** Response headers, redacted; empty without an answer. */
    public val responseHeaders: List<Pair<String, String>>,
) {
    override fun toString(): String = buildString {
        append(method).append(' ').append(path).append(" -> ")
        append(status ?: failure).append(" in ").append(elapsed)
    }

    internal companion object {
        fun redacted(headers: List<Pair<String, String>>): List<Pair<String, String>> =
            headers.map { (name, value) -> name to SensitiveHeaders.redact(name, value) }
    }
}

/**
 * Receives an [HttpEvent] per HTTP exchange. Called on the requesting coroutine's thread; must be fast and must
 * not throw. Intended for debug builds: release builds should log at INFO at most, if at all.
 */
public fun interface HttpEventListener {
    /** One exchange finished its header phase or failed. */
    public fun onEvent(event: HttpEvent)
}
