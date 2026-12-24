package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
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
public class Timeouts(
    /**
     * The TCP connection. With the OkHttp engine the TLS handshake that follows counts against the read timeout of the call,
     * and one that does not go on is reported as a timeout of `TimeoutPhase.READ`. A followed log has no read timeout, so
     * nothing bounds a stalled handshake there.
     */
    public val connect: Duration = 10.seconds,
    /**
     * Longest silence between two reads of a response, including a pod log without follow. Applied to a watch only
     * until its headers arrive (see [watchIdle] for its body), and not to a followed log, which stays open while the
     * container is quiet.
     */
    public val read: Duration = 30.seconds,
    /** A whole non-streaming request, body included. Not applied to watches, logs and WebSockets. */
    public val request: Duration = 60.seconds,
    /**
     * Longest silence on a watch. Servers send a bookmark about once a minute when bookmarks are allowed,
     * so a silent watch is a dead connection.
     */
    public val watchIdle: Duration = 3.minutes,
    /**
     * Interval of the WebSocket pings of exec sessions, so that a connection that died without a word (a phone that
     * lost its network) ends the session instead of waiting for ever: a ping without pong within the interval fails
     * it. Zero sends no pings. Applied by the OkHttp engine; the CIO and Darwin engines send none.
     */
    public val webSocketPing: Duration = 30.seconds,
    /**
     * Interval of the pings on HTTP/2 connections, which carry the requests, the watches and the followed logs. A
     * connection that died without a word (a phone back from sleep, a VPN or a firewall that dropped it) is found by a
     * ping that is not answered within the interval: what runs on it fails with `ConnectionLost`, and the next request
     * takes a new connection. Without it a followed log waits on such a connection for as long as the system keeps
     * the connection, about 15 minutes. Pings start after the TLS handshake: they do not find a server that accepts the
     * connection and never answers the handshake (see [connect]).
     *
     * Zero sends no pings. A connection is pinged also while it is idle in the pool, which wakes the radio of a phone: a
     * longer interval costs less battery and finds a dead connection later. Applied by the OkHttp engine, and only
     * where the server speaks HTTP/2, as a Kubernetes API server does.
     */
    public val http2Ping: Duration = 30.seconds,
) {
    init {
        require(connect.isPositive() && read.isPositive() && request.isPositive() && watchIdle.isPositive()) {
            "timeouts must be positive"
        }
        require(!webSocketPing.isNegative()) { "webSocketPing must not be negative" }
        require(!http2Ping.isNegative()) { "http2Ping must not be negative" }
    }

    override fun equals(other: Any?): Boolean = other is Timeouts &&
        other.connect == connect &&
        other.read == read &&
        other.request == request &&
        other.watchIdle == watchIdle &&
        other.webSocketPing == webSocketPing &&
        other.http2Ping == http2Ping

    override fun hashCode(): Int {
        var result = connect.hashCode()
        result = 31 * result + read.hashCode()
        result = 31 * result + request.hashCode()
        result = 31 * result + watchIdle.hashCode()
        result = 31 * result + webSocketPing.hashCode()
        result = 31 * result + http2Ping.hashCode()
        return result
    }

    override fun toString(): String = "Timeouts(connect=$connect, read=$read, request=$request, watchIdle=$watchIdle, " +
        "webSocketPing=$webSocketPing, http2Ping=$http2Ping)"
}

/**
 * Exponential backoff with jitter: attempt `n` waits `min(max, initial * multiplier^(n-1))`, then
 * multiplied by a random factor in `[1 - jitter, 1 + jitter]`. The random source is injected, so tests are
 * deterministic.
 */
public class Backoff(
    /** Delay before the first retry. */
    public val initial: Duration = 1.seconds,
    /** Upper bound before jitter. */
    public val max: Duration = 30.seconds,
    /** Growth per attempt. */
    public val multiplier: Double = 2.0,
    /** Relative jitter, 0 to 1. */
    public val jitter: Double = 0.2,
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

    override fun equals(other: Any?): Boolean = other is Backoff &&
        other.initial == initial &&
        other.max == max &&
        other.multiplier.compareTo(multiplier) == 0 &&
        other.jitter.compareTo(jitter) == 0

    override fun hashCode(): Int {
        var result = initial.hashCode()
        result = 31 * result + max.hashCode()
        result = 31 * result + multiplier.hashCode()
        result = 31 * result + jitter.hashCode()
        return result
    }

    override fun toString(): String = "Backoff(initial=$initial, max=$max, multiplier=$multiplier, jitter=$jitter)"

    private companion object {
        const val MAX_EXPONENT = 30
    }
}

/** HTTP methods the client uses. New methods may be added; keep an `else` branch. */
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
@InternalKubeKmpApi
public sealed interface RetryDecision {
    /** Retry after [delay]. */
    @InternalKubeKmpApi
    public class Retry(public val delay: Duration) : RetryDecision {
        override fun equals(other: Any?): Boolean = other is Retry && other.delay == delay

        override fun hashCode(): Int = delay.hashCode()

        override fun toString(): String = "Retry(delay=$delay)"
    }

    /** Give up and throw the failure. */
    @InternalKubeKmpApi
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
 * Rules, for the reads (GET, and the POST of a self-subject review) and the writes the client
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
public class RetryPolicy(
    /** Attempts in total, including the first. 1 disables retries. */
    public val maxAttempts: Int = 3,
    /** Delay between attempts. */
    public val backoff: Backoff = Backoff(initial = 500.milliseconds, max = 5.seconds),
    /** Longest `Retry-After` the client waits for. */
    public val maxRetryAfter: Duration = 30.seconds,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    /** Whether attempt number [attempt] (from 1) of a [method] request that failed with [failure] is retried. Shared plumbing. */
    @InternalKubeKmpApi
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

    override fun equals(other: Any?): Boolean = other is RetryPolicy &&
        other.maxAttempts == maxAttempts &&
        other.backoff == backoff &&
        other.maxRetryAfter == maxRetryAfter

    override fun hashCode(): Int {
        var result = maxAttempts.hashCode()
        result = 31 * result + backoff.hashCode()
        result = 31 * result + maxRetryAfter.hashCode()
        return result
    }

    override fun toString(): String = "RetryPolicy(maxAttempts=$maxAttempts, backoff=$backoff, maxRetryAfter=$maxRetryAfter)"
}

/**
 * Size limits per client. A response past [maxBodyBytes], [maxWatchLineBytes], [maxWebSocketFrameBytes] or
 * [maxStreamBacklogBytes] fails with [TransportFailure.ResponseTooLarge], one past [json] with [KubeException.Decode]. A log
 * line past [maxLogLineBytes] is cut. Any positive value is accepted.
 */
public class TransportLimits(
    /** Largest response body read into memory. */
    public val maxBodyBytes: Long = KubeLimits.MAX_BODY_BYTES,
    /** Longest watch line. */
    public val maxWatchLineBytes: Int = KubeLimits.MAX_WATCH_LINE_BYTES,
    /**
     * Largest WebSocket message. The exec session checks every one it receives against it. The OkHttp engine has no limit
     * of its own and has read the message into memory by then; it takes no compressed ones, so a server has to send every
     * byte that it makes the client hold. The engine of plain http clusters refuses a larger frame by its header.
     */
    public val maxWebSocketFrameBytes: Int = KubeLimits.MAX_WEBSOCKET_FRAME_BYTES,
    /** Depth and element limits of every JSON document. One past them fails, it is never cut. */
    public val json: JsonLimits = JsonLimits(),
    /** Longest pod log line kept. Longer lines are cut and flagged as truncated instead of failing the stream. */
    public val maxLogLineBytes: Int = KubeLimits.MAX_LOG_LINE_BYTES,
    /**
     * Most output of an exec session held for a consumer that has not read it yet. More fails the session with
     * `ResponseTooLarge(STREAM_BACKLOG)`.
     */
    public val maxStreamBacklogBytes: Int = KubeLimits.MAX_STREAM_BACKLOG_BYTES,
) {
    init {
        require(
            maxBodyBytes > 0 && maxWatchLineBytes > 0 && maxWebSocketFrameBytes > 0 && maxLogLineBytes > 0 && maxStreamBacklogBytes > 0,
        ) {
            "limits must be positive"
        }
    }

    override fun equals(other: Any?): Boolean = other is TransportLimits &&
        other.maxBodyBytes == maxBodyBytes &&
        other.maxWatchLineBytes == maxWatchLineBytes &&
        other.maxWebSocketFrameBytes == maxWebSocketFrameBytes &&
        other.json == json &&
        other.maxLogLineBytes == maxLogLineBytes &&
        other.maxStreamBacklogBytes == maxStreamBacklogBytes

    override fun hashCode(): Int {
        var result = maxBodyBytes.hashCode()
        result = 31 * result + maxWatchLineBytes.hashCode()
        result = 31 * result + maxWebSocketFrameBytes.hashCode()
        result = 31 * result + json.hashCode()
        result = 31 * result + maxLogLineBytes.hashCode()
        result = 31 * result + maxStreamBacklogBytes.hashCode()
        return result
    }

    override fun toString(): String = "TransportLimits(maxBodyBytes=$maxBodyBytes, maxWatchLineBytes=$maxWatchLineBytes, " +
        "maxWebSocketFrameBytes=$maxWebSocketFrameBytes, json=$json, maxLogLineBytes=$maxLogLineBytes, " +
        "maxStreamBacklogBytes=$maxStreamBacklogBytes)"
}

/** Transport settings shared by all requests of one client. */
public class TransportConfig(
    /** Timeouts. */
    public val timeouts: Timeouts = Timeouts(),
    /** Retries of single requests. */
    public val retry: RetryPolicy = RetryPolicy(),
    /** Size limits. */
    public val limits: TransportLimits = TransportLimits(),
    /** `User-Agent` header, `kube-kmp/<version>` by default. Printable ASCII, at most 256 characters. */
    public val userAgent: String = "kube-kmp/$KUBE_KMP_VERSION",
    /** Ask for gzip responses. Decompressed size still counts against [TransportLimits.maxBodyBytes]. */
    public val gzip: Boolean = true,
) {
    init {
        require(userAgent.isNotEmpty() && userAgent.length <= MAX_USER_AGENT && userAgent.all { it.code in 0x20..0x7E }) {
            "userAgent must be 1 to 256 printable ASCII characters"
        }
    }

    override fun equals(other: Any?): Boolean = other is TransportConfig &&
        other.timeouts == timeouts &&
        other.retry == retry &&
        other.limits == limits &&
        other.userAgent == userAgent &&
        other.gzip == gzip

    override fun hashCode(): Int {
        var result = timeouts.hashCode()
        result = 31 * result + retry.hashCode()
        result = 31 * result + limits.hashCode()
        result = 31 * result + userAgent.hashCode()
        result = 31 * result + gzip.hashCode()
        return result
    }

    override fun toString(): String = "TransportConfig(timeouts=$timeouts, retry=$retry, limits=$limits, userAgent=$userAgent, gzip=$gzip)"

    private companion object {
        const val MAX_USER_AGENT = 256
    }
}

/**
 * Header redaction for logs (transport requirements 16 and 20). Engines pass every logged header through
 * [redact]; bodies are never logged.
 *
 * The rule goes by the name of a header alone. It cannot know a secret that a server sends under a name of its own.
 */
public object SensitiveHeaders {
    private val EXACT = setOf("authorization", "proxy-authorization", "cookie", "set-cookie")
    private val PARTS = listOf("token", "secret", "password", "api-key", "apikey")
    private const val BEARER_SUBPROTOCOL = "base64url.bearer.authorization.k8s.io."

    /**
     * True for headers whose value must never be logged: the authorization and cookie headers, those of an authenticating
     * proxy (`X-Remote-*`) and of impersonation (`Impersonate-*`), and every header whose name contains `token`, `secret`,
     * `password` or `api-key`.
     */
    public fun isSensitive(name: String): Boolean {
        val lower = name.lowercase()
        return lower in EXACT || lower.startsWith("x-remote-") || lower.startsWith("impersonate-") || PARTS.any { it in lower }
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
