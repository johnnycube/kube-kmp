package io.github.johnnycube.kubekmp.core

import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One warning the API server sent with an answer, in a `Warning` header: a deprecated API version, a field that strict
 * validation would refuse, an admission webhook or a `ValidatingAdmissionPolicy` with the `Warn` action, a duplicate
 * environment variable. The server sends one header value per warning, `299 - "text"` (RFC 7234 `warn-value`:
 * three digits, an agent, a quoted text), on reads, writes and dry runs alike, and on error answers too.
 *
 * [text] is untrusted cluster content, decoded from the quoted string: whoever runs a webhook or writes a policy chooses
 * it. Show it as such (escape controls and bidirectional characters); never build a message, a log line or an
 * exception from it. `toString` names its length only. A text longer than [KubeLimits.MAX_WARNING_TEXT_CHARS] was cut
 * to that length, and the collection it came in says so (`WarningsCollected.truncated`).
 *
 * Read them with [collectWarnings]; an error answer also carries its own on `KubeException.Api.warnings`.
 */
public class KubeWarning(
    /** The warn-code, `299` ("miscellaneous persistent warning") for everything a Kubernetes server sends. 0 to 999. */
    public val code: Int,
    /** The warn-agent: `-` from a Kubernetes server, else a host or a pseudonym. Untrusted, like [text]. */
    public val agent: String,
    /** The warning, unquoted. Untrusted cluster content. */
    public val text: String,
) {
    init {
        require(code in 0..MAX_CODE) { "A warn-code has three digits" }
    }

    override fun equals(other: Any?): Boolean = other is KubeWarning && other.code == code && other.agent == agent && other.text == text

    override fun hashCode(): Int = (code * 31 + agent.hashCode()) * 31 + text.hashCode()

    /** The code and the length of the text, never the text. */
    override fun toString(): String = "KubeWarning($code, ${text.length} characters)"

    private companion object {
        const val MAX_CODE = 999
    }
}

/**
 * What [collectWarnings] returns: the [value] of its block and the warnings of every answer the block's calls got, in
 * the order they arrived.
 *
 * [truncated] is true when anything was left out: a header value that was not a valid `warn-value`, a warning past
 * [KubeLimits.MAX_WARNINGS], or a text cut at [KubeLimits.MAX_WARNING_TEXT_CHARS]. An app that shows warnings before a
 * confirmation says then that there were more than it shows.
 *
 * `toString` names the number of warnings, not their texts and not the value.
 */
public class WarningsCollected<out R>(
    /** What the block returned. */
    public val value: R,
    warnings: List<KubeWarning>,
    /** True when a warning was dropped or cut. */
    public val truncated: Boolean,
) {
    /** The warnings, oldest first. The same warning twice when two answers carried it, for example a retried 429. */
    public val warnings: List<KubeWarning> = warnings.toList()

    override fun toString(): String = "WarningsCollected(${warnings.size} warnings, truncated=$truncated)"
}

/**
 * Runs [block] and collects the warnings of every answer its calls of a kube-kmp client get: reads, writes and dry
 * runs; successes and error answers; every attempt the client made, so a 429 that was tried again counts with its
 * warnings, as does the 401 before a credential refresh. The signatures of the client and the writer stay as they are:
 * the client finds the collector in the coroutine context of the call.
 *
 * ```kotlin
 * val preview = collectWarnings { writer.update(target, edited, UpdateOptions(WriteOptions(dryRun = true))) }
 * show(preview.value, preview.warnings, preview.truncated)
 * ```
 *
 * - **Innermost only.** A call inside a nested `collectWarnings` reports to the inner one; the outer does not see those
 *   warnings.
 * - **Calls in the block's coroutine context.** Calls in coroutines the block starts with `launch` or `async` count, as
 *   their context inherits the collector; calls in another scope (an informer started elsewhere, `GlobalScope`) do not.
 *   A flow is collected in the collector's context, so a watch or a log collected inside the block reports the warnings
 *   of its answer's headers.
 * - **When the block throws**, the warnings are lost with it, except those of the failing answer itself, which
 *   `KubeException.Api.warnings` carries.
 * - **Bounded**: at most [KubeLimits.MAX_WARNINGS] warnings of at most [KubeLimits.MAX_WARNING_TEXT_CHARS] characters
 *   each; [WarningsCollected.truncated] says when something was left out.
 * - **Sends nothing.** It only adds an element to the coroutine context; it makes no call of its own.
 *
 * `FakeKubeClient.warnings` makes the fake answer with warnings.
 */
public suspend fun <R> collectWarnings(block: suspend () -> R): WarningsCollected<R> {
    val collector = WarningCollector()
    val value = try {
        withContext(collector) { block() }
    } finally {
        collector.close()
    }
    val state = collector.state
    return WarningsCollected(value, state.warnings, state.truncated)
}

/**
 * The warnings of one answer, parsed from its `Warning` header values: [warnings] as far as they were valid and within
 * the limits, [dropped] the values or warnings that were not, [shortened] the texts cut to the length limit.
 */
@InternalKubeKmpApi
public class ParsedWarnings(
    /** The valid warnings, in header order. */
    public val warnings: List<KubeWarning>,
    /** Malformed warnings, and warnings past [KubeLimits.MAX_WARNINGS]; a lower bound once the limit was reached. */
    public val dropped: Int,
    /** Texts cut at [KubeLimits.MAX_WARNING_TEXT_CHARS]. */
    public val shortened: Int,
) {
    /** Whether anything was dropped or cut. */
    public val truncated: Boolean get() = dropped > 0 || shortened > 0

    override fun toString(): String = "ParsedWarnings(${warnings.size} warnings, dropped=$dropped, shortened=$shortened)"

    /** Shared plumbing, like its class. */
    @InternalKubeKmpApi
    public companion object {
        /** No warnings. */
        public val NONE: ParsedWarnings = ParsedWarnings(emptyList(), 0, 0)
    }
}

/**
 * Reads `Warning` headers and hands them to the innermost [collectWarnings] of a call. Shared plumbing of the client
 * and the fake. Never throws on any header value: what is not a valid `warn-value` is dropped and counted.
 */
@InternalKubeKmpApi
public object KubeWarnings {
    /** The name of the header. */
    public const val HEADER: String = "Warning"

    /** A header value longer than this is dropped whole, unread: 64 Ki characters. */
    public const val MAX_HEADER_VALUE_CHARS: Int = 64 * 1024

    /** A warn-agent longer than this makes its warning malformed. */
    public const val MAX_AGENT_CHARS: Int = 256

    /**
     * Parses the values of every `Warning` header of one answer, in order. A value may hold several warnings separated
     * by commas (RFC 7230 lists), and a text may hold commas, escaped quotes and backslashes. Each warning is a three
     * digit code, one space, an agent without spaces, quotes or commas, one space, and a quoted string; an optional
     * quoted date after it is skipped. The first malformed warning of a value ends that value: what follows it in the
     * same value is dropped, as client-go does, since the reader cannot know where the next one starts.
     */
    public fun parse(values: List<String>): ParsedWarnings {
        if (values.isEmpty()) return ParsedWarnings.NONE
        val out = ArrayList<KubeWarning>()
        val counts = IntArray(2)
        for (value in values) {
            if (value.isBlank()) continue
            if (out.size >= KubeLimits.MAX_WARNINGS) {
                counts[DROPPED]++
                break
            }
            if (value.length > MAX_HEADER_VALUE_CHARS) {
                counts[DROPPED]++
                continue
            }
            WarnValueReader(value, out, counts).readAll()
        }
        return ParsedWarnings(out, counts[DROPPED], counts[SHORTENED])
    }

    /** Hands [parsed] to the innermost [collectWarnings] of [context], if there is one, and only while it runs. */
    public fun deliver(context: CoroutineContext, parsed: ParsedWarnings) {
        if (parsed.warnings.isEmpty() && !parsed.truncated) return
        context[WarningCollector]?.add(parsed)
    }

    internal const val DROPPED = 0
    internal const val SHORTENED = 1
}

/** The collector of one [collectWarnings], found by the client in the context of its call. */
@OptIn(ExperimentalAtomicApi::class)
internal class WarningCollector : AbstractCoroutineContextElement(WarningCollector) {
    internal companion object Key : CoroutineContext.Key<WarningCollector>

    class State(val warnings: List<KubeWarning>, val truncated: Boolean, val open: Boolean)

    private val current = AtomicReference(State(emptyList(), truncated = false, open = true))

    val state: State get() = current.load()

    /** Adds what fits; anything past the limit, or after [close], is left out. Safe from any thread. */
    fun add(parsed: ParsedWarnings) {
        while (true) {
            val before = current.load()
            if (!before.open) return
            val room = (KubeLimits.MAX_WARNINGS - before.warnings.size).coerceAtLeast(0)
            val taken = parsed.warnings.take(room)
            val after =
                State(before.warnings + taken, before.truncated || parsed.truncated || taken.size < parsed.warnings.size, open = true)
            if (current.compareAndSet(before, after)) return
        }
    }

    /** Ends the collection: [collectWarnings] returned, and a call still under way elsewhere adds nothing more. */
    fun close() {
        while (true) {
            val before = current.load()
            if (current.compareAndSet(before, State(before.warnings, before.truncated, open = false))) return
        }
    }
}

/**
 * Reads the warn-values of one header value into [out], counting what it drops and cuts in [counts]. Never throws: every
 * index is checked before it is read.
 */
private class WarnValueReader(private val text: String, private val out: MutableList<KubeWarning>, private val counts: IntArray) {
    private var at = 0

    fun readAll() {
        while (true) {
            skipSeparators()
            if (at >= text.length) return
            if (out.size >= KubeLimits.MAX_WARNINGS) {
                counts[KubeWarnings.DROPPED]++
                return
            }
            val warning = readOne()
            if (warning == null) {
                counts[KubeWarnings.DROPPED]++
                return
            }
            out += warning
        }
    }

    /** One warn-value and what may end it (spaces, then a comma or the end), or null when it is malformed. */
    private fun readOne(): KubeWarning? {
        val code = readCode() ?: return null
        if (!take(' ')) return null
        val agent = readAgent() ?: return null
        if (!take(' ')) return null
        val quoted = readQuoted() ?: return null
        // An optional warn-date: one space and a quoted HTTP date, not read further.
        if (at + 1 < text.length && text[at] == ' ' && text[at + 1] == '"') {
            at++
            readQuoted() ?: return null
        }
        skipSpaces()
        if (at < text.length && text[at] != ',') return null
        return KubeWarning(code, agent, shorten(quoted))
    }

    private fun readCode(): Int? {
        if (at + CODE_DIGITS > text.length) return null
        var code = 0
        repeat(CODE_DIGITS) {
            val char = text[at + it]
            if (char !in '0'..'9') return null
            code = code * 10 + (char - '0')
        }
        at += CODE_DIGITS
        return code
    }

    private fun readAgent(): String? {
        val start = at
        while (at < text.length && text[at].isAgentChar()) {
            at++
            if (at - start > KubeWarnings.MAX_AGENT_CHARS) return null
        }
        return if (at == start) null else text.substring(start, at)
    }

    /** A quoted-string, decoded: `\` escapes the next character, which must be a tab, a space or visible. */
    private fun readQuoted(): String? {
        if (!take('"')) return null
        val decoded = StringBuilder()
        while (at < text.length) {
            val char = text[at++]
            when {
                char == '"' -> return decoded.toString()
                char == '\\' -> {
                    if (at >= text.length) return null
                    val escaped = text[at++]
                    if (!escaped.isTextChar() && escaped != '"' && escaped != '\\') return null
                    decoded.append(escaped)
                }
                char.isTextChar() -> decoded.append(char)
                else -> return null
            }
        }
        return null
    }

    private fun shorten(value: String): String {
        if (value.length <= KubeLimits.MAX_WARNING_TEXT_CHARS) return value
        counts[KubeWarnings.SHORTENED]++
        var end = KubeLimits.MAX_WARNING_TEXT_CHARS
        // Never half a surrogate pair.
        if (value[end - 1].isHighSurrogate()) end--
        return value.substring(0, end)
    }

    private fun take(char: Char): Boolean {
        if (at < text.length && text[at] == char) {
            at++
            return true
        }
        return false
    }

    private fun skipSpaces() {
        while (at < text.length && (text[at] == ' ' || text[at] == '\t')) at++
    }

    private fun skipSeparators() {
        while (at < text.length && (text[at] == ' ' || text[at] == '\t' || text[at] == ',')) at++
    }

    /** qdtext of RFC 7230 without the quote and the backslash: tab, space, visible ASCII, and everything past ASCII. */
    private fun Char.isTextChar(): Boolean =
        this == '\t' || this == ' ' || (this in '!'..'~' && this != '"' && this != '\\') || this.code >= 0x80

    /** A host, a port or a pseudonym: visible ASCII but the quote and the comma. */
    private fun Char.isAgentChar(): Boolean = this in '!'..'~' && this != '"' && this != ','

    private companion object {
        const val CODE_DIGITS = 3
    }
}
