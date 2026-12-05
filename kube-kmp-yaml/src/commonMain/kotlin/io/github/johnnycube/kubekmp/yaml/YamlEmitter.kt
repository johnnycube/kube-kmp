package io.github.johnnycube.kubekmp.yaml

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON tree to YAML text in the layout of `kubectl get -o yaml` (go-yaml v2). One instance per document. The rules
 * are documented on [KubeYaml.encode]. Recursive, bounded by [YamlEncodeOptions.maxDepth].
 */
internal class YamlEmitter(private val options: YamlEncodeOptions) {
    private val out = StringBuilder()

    /** A whole document. A string at the root is always quoted: a root literal block could contain `---` at column 0. */
    fun document(element: JsonElement): String {
        when {
            element is JsonObject && element.isNotEmpty() -> mapping(element, indent = 0, inline = false, depth = 1)
            element is JsonArray && element.isNotEmpty() -> sequence(element, indent = 0, inline = false, depth = 1)
            else -> out.append(flow(element)).append('\n')
        }
        return out.toString()
    }

    private fun entries(mapping: JsonObject): Collection<Map.Entry<String, JsonElement>> =
        if (options.sortKeys) mapping.entries.sortedWith { a, b -> compareCodePoints(a.key, b.key) } else mapping.entries

    private fun mapping(mapping: JsonObject, indent: Int, inline: Boolean, depth: Int) {
        checkDepth(depth)
        var first = true
        for ((key, value) in entries(mapping)) {
            if (!(first && inline)) spaces(indent)
            first = false
            val renderedKey = scalar(key)
            if (renderedKey.length > MAX_IMPLICIT_KEY) {
                // Implicit keys are limited to 1024 characters; longer ones need the explicit `? key` form.
                out.append("? ").append(renderedKey).append('\n')
                spaces(indent)
            } else {
                out.append(renderedKey)
            }
            out.append(':')
            when {
                value is JsonObject && value.isNotEmpty() -> {
                    out.append('\n')
                    mapping(value, indent + 2, inline = false, depth = depth + 1)
                }
                value is JsonArray && value.isNotEmpty() -> {
                    out.append('\n')
                    sequence(value, indent, inline = false, depth = depth + 1)
                }
                value is JsonPrimitive && value.isString && literalAllowed(value.content) -> {
                    out.append(' ')
                    literal(value.content, indent + 2)
                }
                else -> out.append(' ').append(flow(value)).append('\n')
            }
        }
    }

    private fun sequence(sequence: JsonArray, indent: Int, inline: Boolean, depth: Int) {
        checkDepth(depth)
        sequence.forEachIndexed { index, item ->
            if (!(index == 0 && inline)) spaces(indent)
            out.append("- ")
            when {
                item is JsonObject && item.isNotEmpty() -> mapping(item, indent + 2, inline = true, depth = depth + 1)
                item is JsonArray && item.isNotEmpty() -> sequence(item, indent + 2, inline = true, depth = depth + 1)
                item is JsonPrimitive && item.isString && literalAllowed(item.content) -> literal(item.content, indent + 2)
                else -> out.append(flow(item)).append('\n')
            }
        }
    }

    private fun checkDepth(depth: Int) {
        require(depth <= options.maxDepth) { "The tree is nested deeper than ${options.maxDepth}" }
    }

    /** A value on the same line as its key or dash. */
    private fun flow(element: JsonElement): String = when (element) {
        is JsonObject -> "{}"
        is JsonArray -> "[]"
        JsonNull -> "null"
        is JsonPrimitive -> if (element.isString) scalar(element.content) else number(element.content)
    }

    private fun number(content: String): String {
        require(content == "true" || content == "false" || JSON_NUMBER.matches(content)) { "A non-string primitive is not a JSON number" }
        return content
    }

    /** `|`, `|-` or `|+`, with an indentation indicator when the text starts with a space or a line break. */
    private fun literal(text: String, indent: Int) {
        val body = text.trimEnd('\n')
        val trailingBreaks = text.length - body.length
        out.append('|')
        if (text[0] == ' ' || text[0] == '\n') out.append('2')
        out.append(
            when (trailingBreaks) {
                0 -> "-"
                1 -> ""
                else -> "+"
            },
        )
        out.append('\n')
        for (line in body.split('\n')) {
            if (line.isNotEmpty()) spaces(indent).append(line)
            out.append('\n')
        }
        repeat(trailingBreaks - 1) { out.append('\n') }
    }

    private fun spaces(count: Int): StringBuilder {
        repeat(count) { out.append(' ') }
        return out
    }

    /** A string scalar in the safest style that keeps it a string for every YAML reader. */
    private fun scalar(text: String): String = when {
        text.any(::mustEscape) || hasLoneSurrogate(text) -> doubleQuoted(text)
        ScalarResolver.looksLikeNonString(text) -> doubleQuoted(text)
        plainAllowed(text) -> text
        else -> "'" + text.replace("'", "''") + "'"
    }

    private fun literalAllowed(text: String): Boolean {
        if (!text.contains('\n') || text.trim('\n').isEmpty()) return false
        if (text.any { it != '\n' && mustEscape(it) } || hasLoneSurrogate(text)) return false
        // go-yaml refuses a block scalar when a line ends in a blank; trailing blanks would be invisible anyway.
        return text.split('\n').none { it.endsWith(' ') }
    }

    private fun plainAllowed(text: String): Boolean {
        if (text.isEmpty() || text[0] == ' ' || text[text.length - 1] == ' ') return false
        if (text[0] in INDICATORS) return false
        if (text[0] in "-?:" && (text.length == 1 || text[1] == ' ')) return false
        if (text.startsWith("---") || text.startsWith("...")) return false
        return !(text.contains(": ") || text.contains(" #") || text.endsWith(":"))
    }

    private fun hasLoneSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                index += 2
                continue
            }
            if (char.isSurrogate()) return true
            index++
        }
        return false
    }

    private fun doubleQuoted(text: String): String {
        val result = StringBuilder(text.length + 2).append('"')
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char == '"' -> result.append("\\\"")
                char == '\\' -> result.append("\\\\")
                char == '\n' -> result.append("\\n")
                char == '\t' -> result.append("\\t")
                char == '\r' -> result.append("\\r")
                char.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate() -> {
                    result.append(char).append(text[index + 1])
                    index++
                }
                char.isSurrogate() || mustEscape(char) -> result.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                else -> result.append(char)
            }
            index++
        }
        return result.append('"').toString()
    }

    private companion object {
        const val INDICATORS = "#,[]{}&*!|>'\"%@`"
        const val MAX_IMPLICIT_KEY = 1000
        val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][-+]?[0-9]+)?")

        /**
         * Characters that are never written raw: C0 controls (tab and line feed included), DEL, C1 controls, the Arabic
         * letter mark, zero-width characters and directional marks, line and paragraph separators, bidi embeddings,
         * overrides and isolates, and the byte order mark.
         */
        fun mustEscape(char: Char): Boolean {
            val code = char.code
            return code < 0x20 || code in 0x7F..0x9F || code == 0x061C || code in 0x200B..0x200F || code in 0x2028..0x202E ||
                code in 0x2066..0x2069 || code == 0xFEFF
        }

        /** Code point order, which is Go's byte order of UTF-8 and therefore kubectl's key order. */
        fun compareCodePoints(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val x = codePointAt(a, i)
                val y = codePointAt(b, j)
                if (x != y) return x.compareTo(y)
                i += if (x > 0xFFFF) 2 else 1
                j += if (y > 0xFFFF) 2 else 1
            }
            return (a.length - i).compareTo(b.length - j)
        }

        fun codePointAt(text: String, index: Int): Int {
            val high = text[index]
            if (high.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) {
                return 0x10000 + ((high.code - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
            }
            return high.code
        }
    }
}
