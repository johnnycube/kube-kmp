package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Timeouts of one client. Each expiry fails with [KubeException.Transport] and [TransportFailure.Timeout]
 * naming the phase.
 */
public data class Timeouts(
    /** TCP plus TLS setup. */
    val connect: Duration = 10.seconds,
    /**
     * Longest silence between two reads of a response, including a pod log without follow. Applied to a watch only
     * until its headers arrive (see [watchIdle] for its body), and not to a followed log, which stays open while the
     * container is quiet.
     */
    val read: Duration = 30.seconds,
    /** A whole non-streaming request, body included. Not applied to watches, logs and WebSockets. */
    val request: Duration = 60.seconds,
    /**
     * Longest silence on a watch. Servers send a bookmark about once a minute when bookmarks are allowed,
     * so a silent watch is a dead connection.
     */
    val watchIdle: Duration = 3.minutes,
    /**
     * Interval of the WebSocket pings of exec sessions, so that a connection that died without a word (a phone that
     * lost its network) ends the session instead of waiting for ever: a ping without pong within the interval fails
     * it. Zero sends no pings. Applied by the OkHttp engine; the CIO and Darwin engines send none.
     */
    val webSocketPing: Duration = 30.seconds,
) {
    init {
        require(connect.isPositive() && read.isPositive() && request.isPositive() && watchIdle.isPositive()) {
            "timeouts must be positive"
        }
        require(!webSocketPing.isNegative()) { "webSocketPing must not be negative" }
    }
}

/**
 * Exponential backoff with jitter: attempt `n` waits `min(max, initial * multiplier^(n-1))`, then
 * multiplied by a random factor in `[1 - jitter, 1 + jitter]`. The random source is injected, so tests are
 * deterministic.
 */
public data class Backoff(
    /** Delay before the first retry. */
    val initial: Duration = 1.seconds,
    /** Upper bound before jitter. */
    val max: Duration = 30.seconds,
    /** Growth per attempt. */
    val multiplier: Double = 2.0,
    /** Relative jitter, 0 to 1. */
    val jitter: Double = 0.2,
) {
    init {
        require(initial.isPositive() && max >= initial) { "need 0 < initial <= max" }
        require(multiplier >= 1.0) { "multiplier must be at least 1" }
        require(jitter in 0.0..1.0) { "jitter must be between 0 and 1" }
    }

    /** The delay before retry number [attempt], counted from 1. */
    public fun delay(attempt: Int, random: Random): Duration {
        require(attempt >= 1) { "attempts are counted from 1" }
        val exponent = (attempt - 1).coerceAtMost(MAX_EXPONENT)
        val raw = initial * multiplier.pow(exponent)
        val capped = if (raw > max) max else raw
        val factor = 1.0 - jitter + 2.0 * jitter * random.nextDouble()
        return capped * factor
    }

    private companion object {
        const val MAX_EXPONENT = 30
    }
}

/** HTTP methods the client uses. */
public enum class HttpMethod(
    /** GET and HEAD can be repeated without side effects. */
    public val idempotent: Boolean,
) {
    /** Read. */
    GET(true),

    /** Read headers. */
    HEAD(true),

    /** Create, and subresources such as eviction. */
    POST(false),

    /** Update. */
    PUT(false),

    /** Patch and apply. */
    PATCH(false),

    /** Delete and delete collection. */
    DELETE(false),
}

/** What [RetryPolicy.decide] concluded. */
public sealed interface RetryDecision {
    /** Retry after [delay]. */
    public data class Retry(val delay: Duration) : RetryDecision

    /** Give up and throw the failure. */
    public data object GiveUp : RetryDecision
}

/**
 * Automatic retries of single requests. Watches are never retried here; the informer owns that.
 *
 * Writes. The client never sends a write (a request of a `KubeWriter`, dry runs included) again after the server
 * answered it, whatever the answer, nor after a failure it cannot prove came before the request left: it asks this
 * policy about a write only after an attempt whose engine failure proves nothing was sent (`EngineErrors.neverSent`:
 * the connect failed), and then only for the number of attempts and the wait. A 429 or a 401 of a write is its
 * failure: an admission webhook may refuse with either, and runs again on a resend.
 *
 * Rules, all applied by [decide], for the reads (GET, and the POST of a self-subject review) and the writes the client
 * asks about:
 * - At most [maxAttempts] attempts in total.
 * - A connection that was never established ([TransportFailure.Unreachable], connect timeout) is retried for
 *   every method, because nothing reached the server.
 * - 429 is retried for every method the client asks about: priority and fairness rejects before executing. The client
 *   never asks about a write's 429.
 * - Lost connections, read and request timeouts, 5xx and server timeouts are retried for idempotent methods
 *   only.
 * - The server's `Retry-After` is honoured as a lower bound; if it exceeds [maxRetryAfter], the client gives up.
 * - TLS failures, CA changes, refused redirects, insecure transport, size limits, authentication and decoding
 *   failures are never retried, nor a write that the caller's last-moment check stopped
 *   ([KubeException.NotSent]).
 */
public data class RetryPolicy(
    /** Attempts in total, including the first. 1 disables retries. */
    val maxAttempts: Int = 3,
    /** Delay between attempts. */
    val backoff: Backoff = Backoff(initial = 500.milliseconds, max = 5.seconds),
    /** Longest `Retry-After` the client waits for. */
    val maxRetryAfter: Duration = 30.seconds,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    /** Whether attempt number [attempt] (from 1) of a [method] request that failed with [failure] is retried. */
    public fun decide(attempt: Int, method: HttpMethod, failure: KubeException, random: Random): RetryDecision {
        if (attempt >= maxAttempts) return RetryDecision.GiveUp
        val retryable = when (failure) {
            is KubeException.Api -> failure.isTooManyRequests || (method.idempotent && failure.isRetryable)
            is KubeException.Transport -> when (val kind = failure.failure) {
                TransportFailure.Unreachable -> true
                is TransportFailure.Timeout ->
                    kind.phase == TimeoutPhase.CONNECT || (method.idempotent && kind.phase != TimeoutPhase.WATCH_IDLE)
                TransportFailure.ConnectionLost -> method.idempotent
                else -> false
            }
            is KubeException.Unauthenticated, is KubeException.Decode -> false
            // The caller's last-moment check stopped the write. That is final: never sent again, whatever the wait.
            is KubeException.NotSent -> false
        }
        if (!retryable) return RetryDecision.GiveUp
        val backoffDelay = backoff.delay(attempt, random)
        val retryAfter = (failure as? KubeException.Api)?.retryAfterSeconds?.seconds
        if (retryAfter != null && retryAfter > maxRetryAfter) return RetryDecision.GiveUp
        return RetryDecision.Retry(if (retryAfter != null && retryAfter > backoffDelay) retryAfter else backoffDelay)
    }
}

/** Size limits per client. Exceeding one fails with [TransportFailure.ResponseTooLarge]; JSON limits truncate. */
public data class TransportLimits(
    /** Largest response body read into memory. */
    val maxBodyBytes: Long = KubeLimits.MAX_BODY_BYTES,
    /** Longest watch line. */
    val maxWatchLineBytes: Int = KubeLimits.MAX_WATCH_LINE_BYTES,
    /**
     * Largest WebSocket frame. The exec session checks every frame it receives against it; the OkHttp engine has no
     * frame limit of its own and has read the frame into memory by then.
     */
    val maxWebSocketFrameBytes: Int = KubeLimits.MAX_WEBSOCKET_FRAME_BYTES,
    /** Depth and element limits applied before any `KubeObject` is built. */
    val json: JsonLimits = JsonLimits(),
    /** Longest pod log line kept. Longer lines are cut and flagged as truncated instead of failing the stream. */
    val maxLogLineBytes: Int = KubeLimits.MAX_LOG_LINE_BYTES,
    /**
     * Most output of an exec session held for a consumer that has not read it yet. More fails the session with
     * `ResponseTooLarge(STREAM_BACKLOG)`.
     */
    val maxStreamBacklogBytes: Int = KubeLimits.MAX_STREAM_BACKLOG_BYTES,
) {
    init {
        require(
            maxBodyBytes > 0 && maxWatchLineBytes > 0 && maxWebSocketFrameBytes > 0 && maxLogLineBytes > 0 && maxStreamBacklogBytes > 0,
        ) {
            "limits must be positive"
        }
    }
}

/** Transport settings shared by all requests of one client. */
public data class TransportConfig(
    /** Timeouts. */
    val timeouts: Timeouts = Timeouts(),
    /** Retries of single requests. */
    val retry: RetryPolicy = RetryPolicy(),
    /** Size limits. */
    val limits: TransportLimits = TransportLimits(),
    /** `User-Agent` header. Printable ASCII, at most 256 characters. */
    val userAgent: String = DEFAULT_USER_AGENT,
    /** Ask for gzip responses. Decompressed size still counts against [TransportLimits.maxBodyBytes]. */
    val gzip: Boolean = true,
) {
    init {
        require(userAgent.isNotEmpty() && userAgent.length <= MAX_USER_AGENT && userAgent.all { it.code in 0x20..0x7E }) {
            "userAgent must be 1 to 256 printable ASCII characters"
        }
    }

    public companion object {
        /** Default `User-Agent`. */
        public const val DEFAULT_USER_AGENT: String = "kube-kmp/0.1.0"
        private const val MAX_USER_AGENT = 256
    }
}

/**
 * Header redaction for logs (transport requirements 16 and 20). Engines pass every logged header through
 * [redact]; bodies are never logged.
 */
public object SensitiveHeaders {
    private val EXACT = setOf("authorization", "proxy-authorization", "cookie", "set-cookie")
    private const val BEARER_SUBPROTOCOL = "base64url.bearer.authorization.k8s.io."

    /** True for headers whose value must never be logged. */
    public fun isSensitive(name: String): Boolean {
        val lower = name.lowercase()
        return lower in EXACT || lower.startsWith("x-remote-") || lower.startsWith("impersonate-")
    }

    /**
     * The value to log for header [name]: `***` for sensitive headers, and for `Sec-WebSocket-Protocol` the
     * list with any bearer token subprotocol replaced.
     */
    public fun redact(name: String, value: String): String = when {
        isSensitive(name) -> REDACTED
        name.equals("sec-websocket-protocol", ignoreCase = true) -> value.split(',').joinToString(",") { part ->
            val trimmed = part.trim()
            if (trimmed.startsWith(BEARER_SUBPROTOCOL)) part.substringBefore(trimmed) + BEARER_SUBPROTOCOL + REDACTED else part
        }
        else -> value
    }

    private const val REDACTED = "***"
}
