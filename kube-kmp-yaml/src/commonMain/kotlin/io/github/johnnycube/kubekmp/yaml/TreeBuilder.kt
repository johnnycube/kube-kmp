package io.github.johnnycube.kubekmp.yaml

import io.github.johnnycube.kubekmp.yaml.YamlDecodeException.Kind
import it.krzeminski.snakeyaml.engine.kmp.events.AliasEvent
import it.krzeminski.snakeyaml.engine.kmp.events.DocumentEndEvent
import it.krzeminski.snakeyaml.engine.kmp.events.DocumentStartEvent
import it.krzeminski.snakeyaml.engine.kmp.events.Event
import it.krzeminski.snakeyaml.engine.kmp.events.MappingEndEvent
import it.krzeminski.snakeyaml.engine.kmp.events.MappingStartEvent
import it.krzeminski.snakeyaml.engine.kmp.events.ScalarEvent
import it.krzeminski.snakeyaml.engine.kmp.events.SequenceEndEvent
import it.krzeminski.snakeyaml.engine.kmp.events.SequenceStartEvent
import it.krzeminski.snakeyaml.engine.kmp.exceptions.Mark
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val YAML_TAG = "tag:yaml.org,2002:"

/** A closed anchored node and the number of nodes it expands to. */
private class Anchored(val element: JsonElement, val nodes: Long)

private sealed class Frame(val anchor: String?, val mark: Mark?, val pointer: String) {
    var nodes: Long = 1
}

private class MapFrame(anchor: String?, mark: Mark?, pointer: String) : Frame(anchor, mark, pointer) {
    val entries = LinkedHashMap<String, JsonElement>()

    /** Keys that came from a merge key. An explicit key may replace them once, as in YAML 1.1 and kubectl. */
    val merged = HashSet<String>()
    var pendingKey: String? = null
    var pendingKeyMark: Mark? = null
    var pendingMerge = false
}

private class SeqFrame(anchor: String?, mark: Mark?, pointer: String) : Frame(anchor, mark, pointer) {
    val items = ArrayList<JsonElement>()
}

/**
 * Builds JSON trees from parser events with one explicit stack, so nesting depth costs heap, never call stack, and
 * enforces every [YamlLimits] bound, the duplicate-key rule, scalar keys, core tags and same-document anchors.
 *
 * Anchors are registered when their node closes, so `&x [*x]` is an alias to an undefined anchor rather than a
 * cycle, and anchors are forgotten at every document start.
 */
internal class TreeBuilder(private val limits: YamlLimits, private val schema: YamlSchema, withPositions: Boolean) {
    val documents = ArrayList<JsonElement>()
    val positions = ArrayList<Map<String, YamlPosition>>()
    private val current: HashMap<String, YamlPosition>? = if (withPositions) HashMap() else null
    private val stack = ArrayList<Frame>()
    private val anchors = HashMap<String, Anchored>()
    private var root: JsonElement? = null
    private var totalNodes = 0L
    private var aliasNodes = 0L

    fun accept(event: Event) {
        when (event) {
            is DocumentStartEvent -> startDocument(event.startMark)
            is DocumentEndEvent -> {
                documents += root ?: JsonNull
                current?.let { positions += HashMap(it) }
            }
            is ScalarEvent -> {
                count(1, event.startMark)
                val element = scalar(event)
                event.anchor?.let { anchors[it.value] = Anchored(element, 1) }
                deliver(element, 1, event.startMark, keyText = event.value, isMergeKey = isMergeKey(event))
            }
            is AliasEvent -> alias(event)
            is MappingStartEvent -> {
                checkCollectionTag(event.tag, "map", event.startMark)
                open(MapFrame(event.anchor?.value, event.startMark, childPointer()))
            }
            is SequenceStartEvent -> {
                checkCollectionTag(event.tag, "seq", event.startMark)
                open(SeqFrame(event.anchor?.value, event.startMark, childPointer()))
            }
            is MappingEndEvent -> {
                val frame = stack.removeAt(stack.lastIndex) as MapFrame
                if (frame.pendingKey != null) fail(Kind.SYNTAX, event.startMark, "mapping key without value")
                close(frame, JsonObject(frame.entries))
            }
            is SequenceEndEvent -> {
                val frame = stack.removeAt(stack.lastIndex) as SeqFrame
                close(frame, JsonArray(frame.items))
            }
            // Stream start and end, and comments (which are not requested from the parser).
            else -> Unit
        }
    }

    private fun startDocument(mark: Mark?) {
        if (documents.size >= limits.maxDocuments) fail(Kind.LIMIT, mark, "more than ${limits.maxDocuments} documents")
        anchors.clear()
        root = null
        current?.clear()
    }

    private fun alias(event: AliasEvent) {
        val target = event.anchor?.value?.let(anchors::get) ?: fail(Kind.SYNTAX, event.startMark, "alias to an undefined anchor")
        aliasNodes += target.nodes
        if (aliasNodes > limits.maxAliasExpandedNodes) {
            fail(Kind.LIMIT, event.startMark, "aliases expand to more than ${limits.maxAliasExpandedNodes} nodes")
        }
        count(target.nodes, event.startMark)
        val keyText = (target.element as? JsonPrimitive)?.let { if (it is JsonNull) "null" else it.content }
        deliver(target.element, target.nodes, event.startMark, keyText, isMergeKey = false)
    }

    private fun open(frame: Frame) {
        val top = stack.lastOrNull()
        if (top is MapFrame && top.pendingKey == null) fail(Kind.UNSUPPORTED, frame.mark, "a mapping key must be a scalar")
        if (stack.size >= limits.maxDepth) fail(Kind.LIMIT, frame.mark, "nesting deeper than ${limits.maxDepth}")
        count(1, frame.mark)
        stack += frame
    }

    private fun close(frame: Frame, element: JsonElement) {
        frame.anchor?.let { anchors[it] = Anchored(element, frame.nodes) }
        deliver(element, frame.nodes, frame.mark, keyText = null, isMergeKey = false)
    }

    /** JSON pointer of the value delivered next to the innermost open collection. Only used with positions. */
    private fun childPointer(): String {
        if (current == null) return ""
        return when (val top = stack.lastOrNull()) {
            null -> ""
            is SeqFrame -> top.pointer + "/" + top.items.size
            is MapFrame -> top.pointer + "/" + (top.pendingKey ?: "").replace("~", "~0").replace("/", "~1")
        }
    }

    private fun deliver(element: JsonElement, nodes: Long, mark: Mark?, keyText: String?, isMergeKey: Boolean) {
        val top = stack.lastOrNull()
        val isKey = top is MapFrame && top.pendingKey == null
        if (!isKey && mark != null) current?.put(childPointer(), YamlPosition(mark.line + 1, mark.column + 1))
        when (top) {
            null -> root = element
            is SeqFrame -> {
                top.nodes += nodes
                top.items += element
            }
            is MapFrame -> {
                top.nodes += nodes
                val key = top.pendingKey
                if (key == null) {
                    if (keyText == null) fail(Kind.UNSUPPORTED, mark, "a mapping key must be a scalar")
                    if (keyText.length > limits.maxKeyChars) fail(Kind.LIMIT, mark, "mapping key longer than ${limits.maxKeyChars}")
                    top.pendingKey = keyText
                    top.pendingKeyMark = mark
                    top.pendingMerge = isMergeKey
                    return
                }
                if (top.pendingMerge) merge(top, element, mark) else put(top, key, element, top.pendingKeyMark)
                top.pendingKey = null
                top.pendingMerge = false
            }
        }
    }

    private fun put(frame: MapFrame, key: String, value: JsonElement, mark: Mark?) {
        // The key is deliberately not named: it is input text. The position identifies it.
        if (key in frame.entries && key !in frame.merged) fail(Kind.DUPLICATE_KEY, mark, "duplicate mapping key")
        frame.merged.remove(key)
        frame.entries[key] = value
    }

    private fun merge(frame: MapFrame, value: JsonElement, mark: Mark?) {
        val sources = when (value) {
            is JsonObject -> listOf(value)
            is JsonArray -> value.map { it as? JsonObject ?: fail(Kind.INVALID_VALUE, mark, "a merge key needs mappings") }
            else -> fail(Kind.INVALID_VALUE, mark, "a merge key needs a mapping")
        }
        // Earlier sources win over later ones, explicit keys over all of them.
        for (source in sources) {
            for ((key, entry) in source) {
                if (key !in frame.entries) {
                    frame.entries[key] = entry
                    frame.merged += key
                }
            }
        }
    }

    private fun isMergeKey(event: ScalarEvent): Boolean =
        schema == YamlSchema.KUBERNETES && event.plain && event.tag == null && event.value == "<<"

    private fun count(nodes: Long, mark: Mark?) {
        totalNodes += nodes
        if (totalNodes > limits.maxNodes) fail(Kind.LIMIT, mark, "more than ${limits.maxNodes} nodes")
    }

    private fun checkCollectionTag(tag: String?, expected: String, mark: Mark?) {
        if (tag == null || tag == "!" || tag == YAML_TAG + expected) return
        fail(Kind.UNSUPPORTED, mark, "unsupported tag")
    }

    private fun scalar(event: ScalarEvent): JsonElement {
        val tag = event.tag
        val text = event.value
        val mark = event.startMark
        return when (tag) {
            null -> if (event.plain) {
                ScalarResolver.resolvePlain(text, schema) ?: fail(Kind.INVALID_VALUE, mark, "a non-finite number cannot be JSON")
            } else {
                JsonPrimitive(text)
            }
            "!", YAML_TAG + "str", YAML_TAG + "binary", YAML_TAG + "timestamp" -> JsonPrimitive(text)
            YAML_TAG + "null" -> if (text in NULL_SPELLINGS) JsonNull else fail(Kind.INVALID_VALUE, mark, "value is not null")
            YAML_TAG + "bool" -> ScalarResolver.resolvePlain(text, schema)?.takeIf { it.isBoolean() }
                ?: fail(Kind.INVALID_VALUE, mark, "value is not a boolean")
            YAML_TAG + "int", YAML_TAG + "float" -> ScalarResolver.resolvePlain(text, schema)?.takeIf { it.isNumber() }
                ?: fail(Kind.INVALID_VALUE, mark, "value is not a number")
            else -> fail(Kind.UNSUPPORTED, mark, "unsupported tag")
        }
    }

    private fun JsonElement.isBoolean(): Boolean =
        this is JsonPrimitive && this !is JsonNull && !isString && (content == "true" || content == "false")

    private fun JsonElement.isNumber(): Boolean = this is JsonPrimitive && this !is JsonNull && !isString && !isBoolean()

    private fun fail(kind: Kind, mark: Mark?, reason: String): Nothing =
        throw YamlDecodeException(kind, mark.line1(), mark.column1(), reason)

    private companion object {
        val NULL_SPELLINGS = setOf("", "~", "null", "Null", "NULL")
    }
}

internal fun Mark?.line1(): Int = if (this == null) 0 else line + 1

internal fun Mark?.column1(): Int = if (this == null) 0 else column + 1
