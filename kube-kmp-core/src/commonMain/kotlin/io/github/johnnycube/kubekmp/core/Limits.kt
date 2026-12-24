package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Default bounds on what a server may send. A hostile or broken API server must not be able to exhaust the
 * memory or the stack of the app. Every value can be overridden per client through the transport
 * configuration; these are the defaults.
 *
 * The constants keep their values in every 1.x release, because the compiler copies them into the code that names them. A
 * default that changes does so in the constructor that uses it ([JsonLimits], `TransportLimits`), with a new constant.
 */
public object KubeLimits {
    /** Largest response body read into memory: 32 MiB. A page of 500 full objects stays well below. */
    public const val MAX_BODY_BYTES: Long = 32L * 1024 * 1024

    /** Longest line of a watch stream: 4 MiB. etcd caps one object at about 1.5 MiB. */
    public const val MAX_WATCH_LINE_BYTES: Int = 4 * 1024 * 1024

    /**
     * Longest pod log line kept: 64 KiB. A longer line is cut at this size and flagged as truncated, and the rest of
     * it is dropped, so one runaway line cannot hold more memory than this.
     */
    public const val MAX_LOG_LINE_BYTES: Int = 64 * 1024

    /**
     * Largest WebSocket message of exec, attach and port-forward: 4 MiB. A larger one ends the session. The OkHttp engine
     * reads a message whole before its size is checked, so on the JVM this bounds what is kept, not what is received.
     */
    public const val MAX_WEBSOCKET_FRAME_BYTES: Int = 4 * 1024 * 1024

    /**
     * Most output of an exec session (later attach) held for a consumer that has not read it yet: 16 MiB. A
     * port-forward connection holds less by default (`PortForwardOptions.maxBufferedBytes`, 4 MiB) and never more. The OkHttp engine reads a WebSocket as fast as the network delivers and cannot hold the server back, so
     * a consumer that falls this far behind ends the session instead of the app's memory.
     */
    public const val MAX_STREAM_BACKLOG_BYTES: Int = 16 * 1024 * 1024

    /**
     * Deepest JSON nesting accepted: 256, the same as the YAML adapter's maxDepth. A document that goes deeper is refused.
     * Deep CRD schemas stay below it. One object that goes deeper blocks every list it is in, see [JsonLimits].
     */
    public const val MAX_JSON_DEPTH: Int = 256

    /**
     * Most JSON values accepted per document: 1,000,000. A document with more is refused. A page of 500 large pods has
     * some 250,000; a list of denser objects needs a smaller page.
     */
    public const val MAX_JSON_ELEMENTS: Int = 1_000_000

    /** Page size of list calls when the caller sets none. Matches what kubectl uses. */
    public const val DEFAULT_PAGE_LIMIT: Int = 500

    /**
     * Most warnings `collectWarnings` keeps, over all the answers of its block, and `KubeException.Api.warnings` per
     * answer: 64. A Kubernetes server sends a handful; more are dropped and flagged as truncated.
     */
    public const val MAX_WARNINGS: Int = 64

    /**
     * Longest warning text kept: 1,024 characters. A longer one is cut there and flagged as truncated. A Kubernetes
     * server already shortens the warnings of one answer once they pass 4 Ki characters in all.
     */
    public const val MAX_WARNING_TEXT_CHARS: Int = 1024
}

/**
 * Depth and element limits of every JSON document a [KubeObject], a list or a table is read from.
 *
 * A document that nests deeper than [maxDepth] or has more than [maxElements] values fails with [KubeException.Decode] and
 * a message that says which limit it was. It is refused whole, never cut: an object with parts missing could be shown, or
 * written back, as if it were complete.
 *
 * A list is one document, so one object that nests too deep blocks its whole collection, whatever the page size: every list
 * and watch that contains it fails, for everyone who uses these limits, until it is changed or deleted. Whoever may write
 * one free-form object of a resource can do that to every view that contains its namespace; a view of another namespace
 * still works. An informer then waits in the state `OverLimit`. Against too many values, a smaller page of the list helps.
 *
 * The limits are checked on the text, before a tree is built from it, so a document past them costs no more memory than its
 * text. The JSON parser has a bound of its own of about 400 levels, which fails the same way, so a [maxDepth] above that has
 * no effect. Neither path can overflow the stack.
 */
public class JsonLimits(
    public val maxDepth: Int = KubeLimits.MAX_JSON_DEPTH,
    public val maxElements: Int = KubeLimits.MAX_JSON_ELEMENTS,
) {
    init {
        require(maxDepth > 0) { "maxDepth must be positive" }
        require(maxElements > 0) { "maxElements must be positive" }
    }

    override fun equals(other: Any?): Boolean = other is JsonLimits && other.maxDepth == maxDepth && other.maxElements == maxElements

    override fun hashCode(): Int {
        var result = maxDepth.hashCode()
        result = 31 * result + maxElements.hashCode()
        return result
    }

    override fun toString(): String = "JsonLimits(maxDepth=$maxDepth, maxElements=$maxElements)"
}

/**
 * The one JSON entry point of the library. Applies [JsonLimits] to the text, then parses it.
 *
 * Parsing errors become [KubeException.Decode] without the input text and without the parser exception as
 * cause, because both would carry response content (possibly Secret data) into logs.
 */
@InternalKubeKmpApi
public object KubeJson {
    /** Lenient on unknown keys, strict on syntax. */
    public val format: Json = Json { ignoreUnknownKeys = true }

    /** Parses any JSON value. Throws [KubeException.Decode] when [text] is not JSON or exceeds [limits]. */
    public fun parse(text: String, limits: JsonLimits = JsonLimits(), what: String = "response"): JsonElement {
        val deepest = checkLimits(text, limits, what)
        return try {
            format.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw notJson(what, deepest)
        } catch (e: IllegalArgumentException) {
            throw notJson(what, deepest)
        }
    }

    /** The parser gives the same error for its own bound, which only a [JsonLimits.maxDepth] above the default lets it reach. */
    private fun notJson(what: String, deepest: Int): KubeException.Decode = if (deepest > KubeLimits.MAX_JSON_DEPTH) {
        KubeException.Decode("The $what is not valid JSON, or nests deeper than the parser reads", overLimit = true)
    } else {
        KubeException.Decode("The $what is not valid JSON")
    }

    /** Like [parse], and throws [KubeException.Decode] when [text] is not a JSON object. */
    public fun parseObject(text: String, limits: JsonLimits = JsonLimits(), what: String = "response"): JsonObject =
        parse(text, limits, what) as? JsonObject ?: throw KubeException.Decode("The $what is not a JSON object")

    /**
     * Counts the values and the nesting of [text] without parsing it. A value is counted at what is written once for each:
     * the comma between two, and the first of a container that is not empty. For valid JSON the count is exact; anything else
     * fails here or in the parser. Reads each character once and allocates nothing. Returns the deepest nesting.
     */
    private fun checkLimits(text: String, limits: JsonLimits, what: String): Int {
        var elements = 1
        var depth = 0
        var deepest = 0
        var index = 0
        // True right after a `{` or `[`: the next character that is no space opens its first value, unless it closes it.
        var opened = false
        while (index < text.length) {
            val char = text[index]
            val value = char != ' ' && char != '\n' && char != '\r' && char != '\t'
            if (opened && value) {
                opened = false
                if (char != '}' && char != ']') {
                    elements++
                    // The values of a container are one level below it.
                    if (depth + 1 > limits.maxDepth) {
                        throw KubeException.Decode("The $what nests deeper than ${limits.maxDepth} levels", overLimit = true)
                    }
                }
            }
            when (char) {
                '"' -> index = endOfString(text, index)
                '{', '[' -> {
                    depth++
                    if (depth > deepest) deepest = depth
                    opened = true
                }
                '}', ']' -> depth--
                ',' -> elements++
            }
            if (elements > limits.maxElements) {
                throw KubeException.Decode("The $what has more than ${limits.maxElements} JSON values", overLimit = true)
            }
            index++
        }
        return deepest
    }

    /** The index of the quote that ends the string which starts at [start], or the end of [text]. */
    private fun endOfString(text: String, start: Int): Int {
        var index = start + 1
        while (index < text.length) {
            when (text[index]) {
                '"' -> return index
                '\\' -> index++
            }
            index++
        }
        return index
    }
}
