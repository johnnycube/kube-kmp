package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.StatusReasons
import kotlin.time.Instant

// Pod logs: the options of `GET /api/v1/namespaces/{namespace}/pods/{name}/log`, the lines it streams and the
// errors it answers with. The call itself is KubeClient.logs.

/**
 * Options of a log call, the server's `PodLogOptions`. Validated like the API server does, so an invalid
 * combination fails here with [IllegalArgumentException] instead of as a 422 from the server.
 *
 * Without [follow] the server sends the log as it is and ends the stream. With [follow] it keeps the stream open
 * and sends new lines as the container writes them, until the container stops or restarts.
 */
public class LogOptions(
    /**
     * The container to read, a DNS-1123 label. Null lets the server pick, which works only for a pod with exactly
     * one container; otherwise the call fails with [LogUnavailableReason.CONTAINER_NAME_REQUIRED]. Init and
     * ephemeral containers are named the same way.
     */
    public val container: String? = null,
    /** Keep the stream open and send new lines as they are written. */
    public val follow: Boolean = false,
    /**
     * Read the previous instance of the container, the one that terminated before the last restart. Fails with
     * [LogUnavailableReason.NO_PREVIOUS_CONTAINER] when there is none.
     */
    public val previous: Boolean = false,
    /** Only the last lines of the log, then (with [follow]) new ones. Zero or more. Null means the whole log. */
    public val tailLines: Long? = null,
    /** Only lines written in the last seconds. Positive. Excludes [sinceTime]. */
    public val sinceSeconds: Long? = null,
    /**
     * Only lines written at or after this instant. Excludes [sinceSeconds]. Sent in UTC with whole seconds, the
     * precision the kubelet compares with, so a stream resumed from the last line's timestamp repeats the lines of
     * that second rather than missing any.
     */
    public val sinceTime: Instant? = null,
    /**
     * Hand the timestamp of every line to the caller in [LogLine.timestamp]. The server is asked for timestamps
     * either way (`KubeClient.logs` needs them to tell the kubelet's error from a line); without this the prefix is
     * dropped.
     */
    public val timestamps: Boolean = false,
    /**
     * Stop after this many bytes of log. Positive. The server cuts wherever the limit falls, so the last line may be
     * incomplete; it is still emitted. The server counts the timestamp prefix of every line, about 31 bytes, which
     * it always sends: without [timestamps] fewer bytes of text arrive than the limit says, and a last line cut
     * inside its prefix is dropped.
     */
    public val limitBytes: Long? = null,
) {
    init {
        require(container == null || (container.length <= DNS_LABEL_MAX && DNS_LABEL.matches(container))) {
            "container must be a DNS-1123 label"
        }
        require(tailLines == null || tailLines >= 0) { "tailLines must not be negative" }
        require(sinceSeconds == null || sinceSeconds > 0) { "sinceSeconds must be positive" }
        require(limitBytes == null || limitBytes > 0) { "limitBytes must be positive" }
        require(sinceSeconds == null || sinceTime == null) { "sinceSeconds and sinceTime exclude each other" }
    }

    /** The same options with timestamps, which the client always asks for. */
    internal fun withTimestamps(): LogOptions =
        LogOptions(container, follow, previous, tailLines, sinceSeconds, sinceTime, timestamps = true, limitBytes)

    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList {
        container?.let { add("container" to it) }
        if (follow) add("follow" to "true")
        if (previous) add("previous" to "true")
        tailLines?.let { add("tailLines" to it.toString()) }
        sinceSeconds?.let { add("sinceSeconds" to it.toString()) }
        sinceTime?.let { add("sinceTime" to Instant.fromEpochSeconds(it.epochSeconds).toString()) }
        if (timestamps) add("timestamps" to "true")
        limitBytes?.let { add("limitBytes" to it.toString()) }
    }

    override fun equals(other: Any?): Boolean = other is LogOptions &&
        other.container == container &&
        other.follow == follow &&
        other.previous == previous &&
        other.tailLines == tailLines &&
        other.sinceSeconds == sinceSeconds &&
        other.sinceTime == sinceTime &&
        other.timestamps == timestamps &&
        other.limitBytes == limitBytes

    override fun hashCode(): Int {
        var result = container.hashCode()
        result = 31 * result + follow.hashCode()
        result = 31 * result + previous.hashCode()
        result = 31 * result + tailLines.hashCode()
        result = 31 * result + sinceSeconds.hashCode()
        result = 31 * result + sinceTime.hashCode()
        result = 31 * result + timestamps.hashCode()
        result = 31 * result + limitBytes.hashCode()
        return result
    }

    override fun toString(): String = "LogOptions(container=$container, follow=$follow, previous=$previous, tailLines=$tailLines, " +
        "sinceSeconds=$sinceSeconds, sinceTime=$sinceTime, timestamps=$timestamps, limitBytes=$limitBytes)"

    private companion object {
        val DNS_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
        const val DNS_LABEL_MAX = 63
    }
}

/**
 * One line of a container log.
 *
 * [text] is what the container wrote, decoded as UTF-8 (invalid bytes become U+FFFD), without the line break: the
 * stream is split at `\n` and one `\r` before it is dropped. It is untrusted cluster content and is passed on as is:
 * it may contain ANSI escape sequences, other control characters and anything else a process prints. Escape it
 * for the display, and never interpret it as markup. [toString] never prints it.
 */
public class LogLine(
    /** The text of the line, without line break and without the timestamp prefix. Untrusted. */
    public val text: String,
    /**
     * When the container runtime received the line, parsed from the RFC 3339 prefix the kubelet adds, with
     * [LogOptions.timestamps]. Null without timestamps, and for a line without a prefix that parses; such a line
     * keeps its whole text. The kubelet leaves the prefix off a line that continues a partial record whose start was
     * older than `since`, and off its own error text at the end of an answer.
     */
    public val timestamp: Instant? = null,
    /**
     * True when the line was longer than the line limit (`TransportLimits.maxLogLineBytes`, by default
     * [KubeLimits.MAX_LOG_LINE_BYTES] bytes; with [LogOptions.timestamps] including the timestamp prefix). [text]
     * then holds its beginning, cut at a character boundary, and the rest of the line was dropped.
     */
    public val truncated: Boolean = false,
) {
    override fun toString(): String = buildString {
        append("LogLine(").append(text.length).append(" chars")
        timestamp?.let { append(", ").append(it) }
        if (truncated) append(", truncated")
        append(')')
    }

    override fun equals(other: Any?): Boolean = other is LogLine &&
        other.text == text &&
        other.timestamp == timestamp &&
        other.truncated == truncated

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + truncated.hashCode()
        return result
    }
}

/**
 * Why the server has no log to stream for a container: the answer to a log call that failed with a 400, read with
 * [logUnavailableReason]. These are states of the container rather than errors of the caller, and an app shows
 * them as such.
 *
 * New reasons may be added; keep an `else` branch.
 */
public enum class LogUnavailableReason {
    /**
     * The container has not started yet: it is being created, waits for init containers, or its image cannot be
     * pulled (`container "c" in pod "p" is waiting to start: <reason>`), or the kubelet has no status for it yet
     * (`... is not available`). Try again once it runs. A pod that is not scheduled to a node yet is not reported
     * this way: the server answers with an empty log (204 No Content) instead.
     */
    CONTAINER_NOT_STARTED,

    /** `previous` was asked for, but the container has not terminated before (`previous terminated container ... not found`). */
    NO_PREVIOUS_CONTAINER,

    /** The pod has more than one container and the call named none (`a container name must be specified for pod ...`). */
    CONTAINER_NAME_REQUIRED,

    /** The pod has no container of that name (`container c is not valid for pod p`). */
    UNKNOWN_CONTAINER,

    /**
     * The kubelet names a container instance that the container runtime cannot report on (`unable to retrieve
     * container logs for containerd://<id>`): it is removed, or the runtime does not answer. Not a 400 from the
     * server: the kubelet has already started a 200 answer when it finds out, and sends this text as its last bytes;
     * [KubeClient.logs] reads it and fails with the 400 the kubelet meant to send.
     *
     * Most often `previous` right after a crash: until the kubelet reports the container as waiting for its
     * restart, it reports the instance that just exited as the current one, so `previous` names the one before it,
     * which is already removed. That lasts about as long as the back-off, at most about 85 seconds (seen on
     * Kubernetes 1.37 with containerd). "Not available yet": try again later.
     */
    LOG_NOT_RETRIEVABLE,
}

/**
 * Why a log call failed with this 400, or null when it is not one of the known log states.
 *
 * The API server gives these answers reason `BadRequest` and no details; only the message, which the kubelet or the
 * API server writes, tells them apart. The phrases matched here have been stable for years. Pod and container
 * names are DNS names without spaces or quotes, so they cannot fake a phrase. Only the HTTP code and the message are
 * read; the message stays untrusted text. [LogUnavailableReason.LOG_NOT_RETRIEVABLE] comes from the end of a 200
 * answer, which `KubeClient.logs` turns into this 400; a server that sent it as a 400 would be read the same way.
 */
public val KubeException.Api.logUnavailableReason: LogUnavailableReason?
    get() {
        if (code != BAD_REQUEST) return null
        val message = status.message ?: return null
        return when {
            "previous terminated container" in message && "not found" in message -> LogUnavailableReason.NO_PREVIOUS_CONTAINER
            "is waiting to start" in message -> LogUnavailableReason.CONTAINER_NOT_STARTED
            message.startsWith("container ") && message.endsWith(" is not available") -> LogUnavailableReason.CONTAINER_NOT_STARTED
            "a container name must be specified" in message -> LogUnavailableReason.CONTAINER_NAME_REQUIRED
            message.startsWith("container ") && " is not valid for pod " in message -> LogUnavailableReason.UNKNOWN_CONTAINER
            message.startsWith("unable to retrieve container logs for ") -> LogUnavailableReason.LOG_NOT_RETRIEVABLE
            else -> null
        }
    }

private const val BAD_REQUEST = 400

/**
 * Splits the bytes of a log stream into [LogLine]s, bounded by [maxLineBytes], and recognises the kubelet's error at
 * its end. Pure: the engine pushes whatever chunks it reads.
 *
 * The server is always asked for timestamps (see `KubeRequests.logs`), so every line the kubelet writes starts with
 * its RFC 3339 timestamp and a space. [timestamps] says whether the caller asked for them:
 *
 * - With [timestamps], the prefix of each line is parsed into [LogLine.timestamp], and [maxLineBytes] counts the
 *   whole line, prefix included, exactly as when the caller asked for timestamps before they were always requested.
 * - Without, the prefix is dropped and [maxLineBytes] counts the text only, so the caller gets the lines it got when
 *   the server was asked without timestamps. A line without prefix keeps its whole text. A last line cut inside its
 *   prefix, or right after it, by `limitBytes` is no line.
 *
 * Framing:
 * - A line ends at `\n`; one `\r` right before it is dropped, any other `\r` is text. Empty lines are kept.
 * - Bytes are buffered until the line ends, so a character split across chunks is decoded whole.
 * - A line longer than the limit is emitted as soon as the limit is passed, cut at a character boundary and flagged
 *   as truncated; the rest of it, up to the next `\n`, is dropped. A followed stream therefore shows a runaway line
 *   at once instead of waiting for its end.
 *
 * The kubelet's error: when the container runtime cannot report on the container after the kubelet has started its
 * 200 answer, the kubelet writes `unable to retrieve container logs for <runtime>://<id>`, without timestamp and
 * without line break, before any line: it is the whole answer. [finish] throws that as [KubeException.Api] with
 * code 400 and [LogUnavailableReason.LOG_NOT_RETRIEVABLE]. Only an answer that is nothing but that text counts: no
 * line before it, no timestamp, no line break, not truncated, a runtime name of a lowercase letter and up to 31 of
 * `a-z0-9.+-`, and an ID of 1 to 128 lowercase hex digits. Anything else is the container's and passed on: a
 * container can write the same text only where the kubelet leaves the prefix off a line, and then not with control
 * characters.
 *
 * Two answers differ without timestamps from what the server sent without them: a last line that is only `\r` is
 * no line, and a line the kubelet left without prefix (the rest of a partial record whose start `since` skipped)
 * loses a beginning that reads like a timestamp and a space.
 */
@InternalKubeKmpApi
public class LogLineFramer(private val maxLineBytes: Int, private val timestamps: Boolean) {
    // Without timestamps the limit counts the text only, so a line may need room for its prefix as well.
    private val capacity = minOf(maxLineBytes.toLong() + if (timestamps) 0 else PREFIX_MAX, Int.MAX_VALUE - 8L).toInt()
    private var buffer = ByteArray(minOf(INITIAL, capacity))
    private var size = 0
    private var pendingCarriageReturn = false
    private var skipping = false

    // Without timestamps: where the text of the current line starts in buffer, 0 for a line without prefix, or
    // UNDECIDED while the bytes so far may still be a timestamp.
    private var textStart = UNDECIDED

    // True once a line, whole or truncated, was emitted: the kubelet's error is the whole answer or nothing.
    private var linesBefore = false

    init {
        require(maxLineBytes > 0) { "maxLineBytes must be positive" }
    }

    /** Adds [length] bytes of [chunk] from [offset] and returns the lines completed by them. */
    public fun push(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<LogLine> {
        val lines = ArrayList<LogLine>()
        for (index in offset until offset + length) accept(chunk[index], lines)
        return lines
    }

    /**
     * The end of the stream: returns a last line without newline, if any byte of one arrived. Throws
     * [KubeException.Api] when that line is the kubelet's error (see the class). Either way the framer starts over.
     */
    public fun finish(): LogLine? {
        val any = !skipping && (size > 0 || pendingCarriageReturn)
        val cutPrefix = !timestamps && (textStart == UNDECIDED || textStart == size)
        val last = if (any && !cutPrefix) line(size, truncated = false) else null
        val prefixed = if (timestamps) last?.timestamp != null else textStart > 0
        val whole = !linesBefore
        reset()
        linesBefore = false
        if (last != null && whole && !prefixed && KUBELET_ERROR.matches(last.text)) throw kubeletError(last.text)
        return last
    }

    private fun accept(byte: Byte, lines: MutableList<LogLine>) {
        if (byte == NEWLINE) {
            if (!skipping) lines += line(size, truncated = false)
            linesBefore = true
            reset()
            return
        }
        if (skipping) return
        if (pendingCarriageReturn) {
            // Not followed by \n: the \r is text.
            pendingCarriageReturn = false
            if (!append(CARRIAGE_RETURN, lines)) return
        }
        if (byte == CARRIAGE_RETURN) pendingCarriageReturn = true else append(byte, lines)
    }

    /** Appends [byte]; returns false when the line had reached the limit and was emitted truncated instead. */
    private fun append(byte: Byte, lines: MutableList<LogLine>): Boolean {
        if (!timestamps && textStart == UNDECIDED) decide(byte)
        val limit = when {
            timestamps -> minOf(maxLineBytes, capacity)
            textStart == UNDECIDED -> Int.MAX_VALUE // at most PREFIX_MAX bytes, see decide
            else -> minOf(textStart.toLong() + maxLineBytes, capacity.toLong()).toInt()
        }
        if (size >= limit) {
            val start = textStart.coerceAtLeast(0)
            lines += line(start + completeCharacters(buffer, start, limit), truncated = true)
            linesBefore = true
            size = 0
            skipping = true
            return false
        }
        if (size == buffer.size) buffer = buffer.copyOf(minOf(buffer.size * 2L, capacity.toLong()).toInt())
        buffer[size++] = byte
        return true
    }

    /** Decides from the next [byte] whether the line starts with the kubelet's timestamp, as far as it can. */
    private fun decide(byte: Byte) {
        val index = size
        textStart = when {
            byte == SPACE -> if (index >= SHORTEST_TIMESTAMP && parseTimestamp(buffer, index) != null) index + 1 else 0
            index >= LONGEST_TIMESTAMP || !isTimestampByte(byte, index) -> 0
            else -> UNDECIDED
        }
    }

    private fun line(end: Int, truncated: Boolean): LogLine {
        if (timestamps) return withTimestamp(buffer.decodeToString(0, end), truncated)
        // A line that ends while undecided has no space after its digits: no prefix.
        val start = textStart.coerceAtLeast(0)
        return LogLine(buffer.decodeToString(start, maxOf(start, end)), null, truncated)
    }

    private fun reset() {
        size = 0
        pendingCarriageReturn = false
        skipping = false
        textStart = UNDECIDED
    }

    private companion object {
        const val INITIAL = 4096
        const val NEWLINE: Byte = 10
        const val CARRIAGE_RETURN: Byte = 13
        const val SPACE: Byte = 32
        const val UNDECIDED = -1

        // The longest timestamp and its space.
        const val PREFIX_MAX = LONGEST_TIMESTAMP + 1

        // The kubelet's text, and only it: it names the container by containerID.String(), "<runtime>://<hex id>".
        val KUBELET_ERROR = Regex("unable to retrieve container logs for [a-z][a-z0-9.+-]{0,31}://[0-9a-f]{1,128}")

        fun isTimestampByte(byte: Byte, index: Int): Boolean {
            val char = byte.toInt().toChar()
            return char in '0'..'9' || (index > 0 && char in TIMESTAMP_PUNCTUATION)
        }

        const val TIMESTAMP_PUNCTUATION = "-:.TZ+"

        fun kubeletError(message: String): KubeException.Api =
            KubeException.Api(KubeStatus(code = BAD_REQUEST, status = "Failure", reason = StatusReasons.BAD_REQUEST, message = message))
    }
}

// The kubelet writes "2006-01-02T15:04:05.000000000Z07:00 " in front of each line: RFC 3339 with nine fraction digits
// and the offset of the container runtime's clock, usually Z.
private const val SHORTEST_TIMESTAMP = 20 // 2006-01-02T15:04:05Z
private const val LONGEST_TIMESTAMP = 35 // 2006-01-02T15:04:05.000000000+07:00

/** Splits the kubelet's timestamp from [line]; a line without a parseable one keeps its whole text. */
internal fun withTimestamp(line: String, truncated: Boolean): LogLine {
    val space = line.indexOf(' ')
    if (space < SHORTEST_TIMESTAMP || space > LONGEST_TIMESTAMP || !line[0].isDigit()) return LogLine(line, null, truncated)
    val instant = Instant.parseOrNull(line.substring(0, space)) ?: return LogLine(line, null, truncated)
    return LogLine(line.substring(space + 1), instant, truncated)
}

/** The timestamp in the first [length] bytes of [bytes], which are ASCII when it is one. */
private fun parseTimestamp(bytes: ByteArray, length: Int): Instant? = Instant.parseOrNull(bytes.decodeToString(0, length))

/**
 * The length of the longest part of [bytes] from [start] up to [end] that does not end inside a UTF-8 sequence,
 * counted from [start].
 */
private fun completeCharacters(bytes: ByteArray, start: Int, end: Int): Int {
    val length = end - start
    var lead = end - 1
    var continuation = 0
    while (lead >= start && continuation < MAX_CONTINUATION && (bytes[lead].toInt() and 0xC0) == 0x80) {
        lead--
        continuation++
    }
    if (lead < start) return length
    val first = bytes[lead].toInt() and 0xFF
    val needed = when {
        first < 0x80 -> 1
        (first and 0xE0) == 0xC0 -> 2
        (first and 0xF0) == 0xE0 -> 3
        (first and 0xF8) == 0xF0 -> 4
        else -> return length
    }
    return if (continuation + 1 < needed) lead - start else length
}

private const val MAX_CONTINUATION = 3
