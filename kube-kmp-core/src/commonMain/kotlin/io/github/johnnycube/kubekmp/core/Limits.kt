package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Default bounds on what a server may send. A hostile or broken API server must not be able to exhaust the
 * memory or the stack of the app. Every value can be overridden per client through the transport
 * configuration; these are the defaults.
 */
public object KubeLimits {
    /** Largest response body read into memory: 32 MiB. A page of 500 full objects stays well below. */
    public const val MAX_BODY_BYTES: Long = 32L * 1024 * 1024

    /** Longest line of a watch stream: 8 MiB. etcd caps one object at about 1.5 MiB. */
    public const val MAX_WATCH_LINE_BYTES: Int = 8 * 1024 * 1024

    /**
     * Longest pod log line kept: 64 KiB. A longer line is cut at this size and flagged as truncated, and the rest of
     * it is dropped, so one runaway line cannot hold more memory than this.
     */
    public const val MAX_LOG_LINE_BYTES: Int = 64 * 1024

    /** Largest WebSocket frame of exec, attach and port-forward: 4 MiB. */
    public const val MAX_WEBSOCKET_FRAME_BYTES: Int = 4 * 1024 * 1024

    /**
     * Most output of an exec session (later attach) held for a consumer that has not read it yet: 16 MiB. A
     * port-forward connection holds less by default (`PortForwardOptions.maxBufferedBytes`, 4 MiB) and never more. The OkHttp engine reads a WebSocket as fast as the network delivers and cannot hold the server back, so
     * a consumer that falls this far behind ends the session instead of the app's memory.
     */
    public const val MAX_STREAM_BACKLOG_BYTES: Int = 16 * 1024 * 1024

    /**
     * Deepest JSON nesting kept: 256, the same as the YAML adapter's maxDepth. Deeper subtrees are replaced by a
     * placeholder. Deep CRD schemas stay intact.
     */
    public const val MAX_JSON_DEPTH: Int = 256

    /** Most JSON elements kept per document. Elements past the limit are replaced by placeholders. */
    public const val MAX_JSON_ELEMENTS: Int = 2_000_000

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
 * Depth and element limits applied to every JSON document before a [KubeObject] is built from it.
 *
 * A subtree that is nested deeper than [maxDepth], or that starts after [maxElements] elements were kept,
 * is replaced by a placeholder object `{"kubekmp.io/truncated": "depth"}` (or `"elements"`). The rest of the
 * document stays usable, which matters more for a browser than rejecting the whole page.
 *
 * The JSON parser has its own bound of about 400 levels and rejects deeper documents as a whole with
 * [KubeException.Decode]. Neither path can overflow the stack.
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

    public companion object {
        /** Key of the placeholder object that replaces a truncated subtree. */
        public const val PLACEHOLDER_KEY: String = "kubekmp.io/truncated"
    }
}

/** A parsed JSON document and whether [JsonLimits] cut anything from it. */
@InternalKubeKmpApi
public class LimitedJson(public val element: JsonElement, public val truncated: Boolean)

/**
 * The one JSON entry point of the library. Parses, then applies [JsonLimits].
 *
 * Parsing errors become [KubeException.Decode] without the input text and without the parser exception as
 * cause, because both would carry response content (possibly Secret data) into logs.
 */
@InternalKubeKmpApi
public object KubeJson {
    /** Lenient on unknown keys, strict on syntax. */
    public val format: Json = Json { ignoreUnknownKeys = true }

    /** Parses any JSON value. Throws [KubeException.Decode] when [text] is not JSON. */
    public fun parse(text: String, limits: JsonLimits = JsonLimits(), what: String = "response"): LimitedJson {
        val element = try {
            format.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw KubeException.Decode("The $what is not valid JSON")
        } catch (e: IllegalArgumentException) {
            throw KubeException.Decode("The $what is not valid JSON")
        }
        return limit(element, limits)
    }

    /** Parses a JSON object. Throws [KubeException.Decode] when [text] is not a JSON object. */
    public fun parseObject(text: String, limits: JsonLimits = JsonLimits(), what: String = "response"): LimitedJsonObject {
        val parsed = parse(text, limits, what)
        val element = parsed.element as? JsonObject ?: throw KubeException.Decode("The $what is not a JSON object")
        return LimitedJsonObject(element, parsed.truncated)
    }

    /**
     * Applies [limits] to an already parsed tree. Returns the same instance when nothing exceeds them. The
     * check walks the tree with an explicit stack, so arbitrarily deep input cannot overflow the call stack.
     */
    public fun limit(element: JsonElement, limits: JsonLimits): LimitedJson {
        if (withinLimits(element, limits)) return LimitedJson(element, truncated = false)
        val counter = IntArray(1)
        return LimitedJson(prune(element, depth = 1, limits, counter), truncated = true)
    }

    private fun withinLimits(root: JsonElement, limits: JsonLimits): Boolean {
        val stack = ArrayList<Pair<JsonElement, Int>>()
        stack.add(root to 1)
        var count = 0
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeAt(stack.lastIndex)
            count++
            if (depth > limits.maxDepth || count > limits.maxElements) return false
            when (node) {
                is JsonObject -> node.values.forEach { stack.add(it to depth + 1) }
                is JsonArray -> node.forEach { stack.add(it to depth + 1) }
                is JsonPrimitive -> Unit
            }
        }
        return true
    }

    // Recursion is bounded by maxDepth, because deeper subtrees are replaced without descending.
    private fun prune(node: JsonElement, depth: Int, limits: JsonLimits, counter: IntArray): JsonElement {
        if (depth > limits.maxDepth) return placeholder("depth")
        counter[0]++
        if (counter[0] > limits.maxElements) return placeholder("elements")
        return when (node) {
            is JsonObject -> JsonObject(node.mapValues { (_, child) -> prune(child, depth + 1, limits, counter) })
            is JsonArray -> JsonArray(node.map { prune(it, depth + 1, limits, counter) })
            is JsonPrimitive -> node
        }
    }

    private fun placeholder(reason: String): JsonObject = JsonObject(mapOf(JsonLimits.PLACEHOLDER_KEY to JsonPrimitive(reason)))
}

/** A parsed JSON object and whether [JsonLimits] cut anything from it. */
@InternalKubeKmpApi
public class LimitedJsonObject(public val element: JsonObject, public val truncated: Boolean)
