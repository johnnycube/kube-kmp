package io.github.johnnycube.kubekmp.yaml

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/** Resolution of plain scalars to JSON values, and the reverse question the emitter asks: would this string survive? */
internal object ScalarResolver {
    private val NULLS = setOf("", "~", "null", "Null", "NULL")
    private val TRUE_12 = setOf("true", "True", "TRUE")
    private val FALSE_12 = setOf("false", "False", "FALSE")

    // The go-yaml v2 resolve table, used by sigs.k8s.io/yaml and therefore by kubectl and client-go.
    private val TRUE_11 = TRUE_12 + setOf("y", "Y", "yes", "Yes", "YES", "on", "On", "ON")
    private val FALSE_11 = FALSE_12 + setOf("n", "N", "no", "No", "NO", "off", "Off", "OFF")
    private val NON_FINITE = setOf(
        ".nan", ".NaN", ".NAN", ".inf", ".Inf", ".INF", "+.inf", "+.Inf", "+.INF", "-.inf", "-.Inf", "-.INF",
    )

    // go-yaml v2 yamlStyleFloat, which is also the YAML 1.2 core float without .inf and .nan.
    private val FLOAT = Regex("^[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?$")
    private val CORE_INT_DEC = Regex("^[-+]?[0-9]+$")
    private val CORE_INT_OCT = Regex("^0o[0-7]+$")
    private val CORE_INT_HEX = Regex("^0x[0-9a-fA-F]+$")
    private const val NUMBER_START = "+-.0123456789"

    /** The JSON value of a plain scalar, or null for a non-finite float, which JSON cannot hold. */
    fun resolvePlain(text: String, schema: YamlSchema): JsonElement? = when (schema) {
        YamlSchema.KUBERNETES -> resolveKubernetes(text)
        YamlSchema.CORE -> resolveCore(text)
    }

    private fun resolveKubernetes(text: String): JsonElement? {
        if (text in NULLS) return JsonNull
        if (text in TRUE_11) return JsonPrimitive(true)
        if (text in FALSE_11) return JsonPrimitive(false)
        if (text in NON_FINITE) return null
        if (text[0] !in NUMBER_START) return JsonPrimitive(text)
        val plain = text.replace("_", "")
        goParseInt(plain)?.let { return it }
        if (FLOAT.matches(plain)) {
            // Go's ParseFloat fails with ErrRange on overflow, so go-yaml keeps such a value as a string.
            plain.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return number(it) }
        }
        return JsonPrimitive(text)
    }

    private fun resolveCore(text: String): JsonElement? {
        if (text in NULLS) return JsonNull
        if (text in TRUE_12) return JsonPrimitive(true)
        if (text in FALSE_12) return JsonPrimitive(false)
        if (text in NON_FINITE) return null
        if (CORE_INT_DEC.matches(text)) {
            val negative = text[0] == '-'
            return integer(text.trimStart('+', '-'), 10, negative) ?: JsonPrimitive(text)
        }
        if (CORE_INT_OCT.matches(text)) return integer(text.substring(2), 8, negative = false) ?: JsonPrimitive(text)
        if (CORE_INT_HEX.matches(text)) return integer(text.substring(2), 16, negative = false) ?: JsonPrimitive(text)
        if (FLOAT.matches(text)) {
            text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return number(it) }
        }
        return JsonPrimitive(text)
    }

    /** `strconv.ParseInt(s, 0, 64)`, then `ParseUint`, as go-yaml v2 does: `0x`, `0o`, `0b` and a leading `0` (octal). */
    private fun goParseInt(text: String): JsonElement? {
        val negative = text.startsWith('-')
        val body = if (text.startsWith('-') || text.startsWith('+')) text.substring(1) else text
        if (body.isEmpty()) return null
        val (digits, radix) = when {
            body.startsWith("0x") || body.startsWith("0X") -> body.substring(2) to 16
            body.startsWith("0o") || body.startsWith("0O") -> body.substring(2) to 8
            body.startsWith("0b") || body.startsWith("0B") -> body.substring(2) to 2
            body.length > 1 && body[0] == '0' -> body.substring(1) to 8
            else -> body to 10
        }
        if (digits.isEmpty() || digits.any { it.digitToIntOrNull(radix) == null }) return null
        return integer(digits, radix, negative)
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun integer(digits: String, radix: Int, negative: Boolean): JsonElement? {
        val signed = if (negative) "-$digits" else digits
        signed.toLongOrNull(radix)?.let { return JsonPrimitive(it) }
        // Beyond 64 bits. go-yaml rounds through float64 and loses digits; the exact decimal digits are kept here,
        // which is what an API server would receive as JSON anyway. Other radixes that large are left as strings.
        if (radix != 10) return null
        val trimmed = digits.trimStart('0').ifEmpty { "0" }
        return JsonUnquotedLiteral(if (negative) "-$trimmed" else trimmed)
    }

    /**
     * A float as Go's `encoding/json` writes it, which is what `kubectl ... -o json` shows: `1e3` and `1.0` become
     * `1000` and `1`, `0.0000001` becomes `1e-7`. Kotlin would write `1000.0` and `1.0E-7`: the same numbers, but
     * different [JsonPrimitive]s, so trees would not compare equal to kubectl's.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun number(value: Double): JsonElement = JsonUnquotedLiteral(GoFloat.format(value))

    // ---- for the emitter

    private val TIMESTAMP = Regex(
        "^[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}(([Tt]|[ \\t]+)[0-9]{1,2}:[0-9]{2}:[0-9]{2}(\\.[0-9]*)?([ \\t]*(Z|[-+][0-9]{1,2}(:[0-9]{2})?))?)?$",
    )
    private val YAML11_FLOAT = Regex("^[-+]?([0-9][0-9_]*)?\\.[0-9_]*([eE][-+]?[0-9]+)?$")
    private val ANY_INT = Regex("^[-+]?(0[xX][0-9a-fA-F_]+|0[oO][0-7_]+|0[bB][01_]+|[0-9][0-9_]*)$")

    /**
     * True when a plain [text] could be read as anything but this string by a YAML 1.1 reader (kubectl, go-yaml) or
     * a YAML 1.2 reader: every boolean and null spelling, every integer and float form, timestamps, sexagesimal
     * numbers, the merge key `<<` and the value key `=`.
     */
    fun looksLikeNonString(text: String): Boolean {
        if (text in NULLS || text in TRUE_11 || text in FALSE_11 || text in NON_FINITE) return true
        if (text == "<<" || text == "=") return true
        if (text[0] !in NUMBER_START) return false
        if (resolveKubernetes(text).let { it !is JsonPrimitive || !it.isString }) return true
        if (resolveCore(text).let { it !is JsonPrimitive || !it.isString }) return true
        if (FLOAT.matches(text) || YAML11_FLOAT.matches(text) || ANY_INT.matches(text)) return true
        return TIMESTAMP.matches(text) || isSexagesimal(text)
    }

    /**
     * `[-+]?[0-9][0-9_]*(:[0-5]?[0-9])+(\.[0-9_]*)?`, such as `1:30:00`. Written out, because the JVM's regular
     * expressions recurse once per repeated group: a long value would overflow the stack.
     */
    private fun isSexagesimal(text: String): Boolean {
        fun digit(index: Int, last: Char = '9') = index < text.length && text[index] in '0'..last
        var index = if (text[0] == '-' || text[0] == '+') 1 else 0
        if (!digit(index)) return false
        while (digit(index) || (index < text.length && text[index] == '_')) index++
        val firstColon = index
        while (index < text.length && text[index] == ':' && digit(index + 1)) {
            index += if (digit(index + 1, last = '5') && digit(index + 2)) 3 else 2
        }
        if (index == firstColon) return false
        if (index < text.length && text[index] == '.') {
            index++
            while (digit(index) || (index < text.length && text[index] == '_')) index++
        }
        return index == text.length
    }
}
