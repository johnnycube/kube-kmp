package io.github.johnnycube.kubekmp.yaml

import io.github.johnnycube.kubekmp.yaml.YamlDecodeException.Kind
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import it.krzeminski.snakeyaml.engine.kmp.api.lowlevel.Parse
import it.krzeminski.snakeyaml.engine.kmp.exceptions.MarkedYamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.exceptions.ReaderException
import it.krzeminski.snakeyaml.engine.kmp.exceptions.YamlEngineException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * YAML for Kubernetes: decoding to and encoding from the kotlinx.serialization JSON tree.
 *
 * Exists because YAML is the format of kubeconfigs, manifests and descriptors, and because every general-purpose
 * YAML library either gets Kubernetes semantics wrong (`on` versus `"on"`, `0644`) or is unsafe on hostile input
 * (stack overflow on deep nesting, billion laughs, input echoed in error messages). See decision 0002.
 *
 * Decoding uses only the event parser of snakeyaml-engine-kmp. Everything else is this library's: an iterative tree
 * builder that enforces [YamlLimits], the scalar schema, and error messages that never contain input. Nothing is
 * ever constructed from a tag; the result is only JSON. Decoding is CPU-bound and synchronous; call it off the main
 * thread for large inputs.
 *
 * Accepted: YAML 1.1 and 1.2 streams, anchors and aliases within one document, merge keys (with
 * [YamlSchema.Kubernetes]), the core tags `!!str`, `!!int`, `!!float`, `!!bool`, `!!null`, `!!map`, `!!seq`, and
 * `!!binary` and `!!timestamp` as strings. Rejected: duplicate keys, non-scalar keys, every other tag, aliases to
 * anchors in other documents or to nodes that are still open, and numbers JSON cannot hold (`.inf`, `.nan`).
 */
public object KubeYaml {
    /**
     * Decodes a stream that holds at most one document, such as a kubeconfig or a descriptor. An empty stream gives
     * `JsonNull`. Throws [YamlDecodeException] of kind [YamlDecodeException.Kind.Unsupported] for several documents.
     */
    public fun decode(text: String, limits: YamlLimits = YamlLimits.Kubeconfig, schema: YamlSchema = YamlSchema.Kubernetes): JsonElement {
        val documents = build(text, limits, schema, withPositions = false).documents
        if (documents.size > 1) throw YamlDecodeException(Kind.Unsupported, 0, 0, "expected one document, found ${documents.size}")
        return documents.firstOrNull() ?: JsonNull
    }

    /** Decodes every document of a `---` separated stream, in order. An empty document becomes `JsonNull`. */
    public fun decodeAll(
        text: String,
        limits: YamlLimits = YamlLimits.Manifests,
        schema: YamlSchema = YamlSchema.Kubernetes,
    ): List<JsonElement> = build(text, limits, schema, withPositions = false).documents

    /**
     * Like [decodeAll], plus the position of every value, so that errors found later on the JSON tree can name a
     * line. Costs one map entry per value.
     */
    public fun decodeAllWithPositions(
        text: String,
        limits: YamlLimits = YamlLimits.Manifests,
        schema: YamlSchema = YamlSchema.Kubernetes,
    ): List<YamlDocument> {
        val builder = build(text, limits, schema, withPositions = true)
        return builder.documents.mapIndexed { index, element -> YamlDocument(element, builder.positions[index]) }
    }

    /**
     * Writes [element] as YAML in the style of `kubectl get -o yaml`, for viewers and for copying back into kubectl.
     *
     * Block style with two-space indentation, sequences inside mappings not indented, `{}` and `[]` for empty
     * collections. A string is double-quoted when a YAML 1.1 or 1.2 reader could take it for anything else (`"yes"`,
     * `"0777"`, `"1.20"`, `"2024-01-01"`, `"<<"`), single-quoted when YAML indicators prevent a plain scalar
     * (`'*'`, `'a: b'`), and written as a literal block when it spans lines. Control, bidi and zero-width characters
     * are always escaped, so a viewer never shows invisible or reordered text (`"admin‮gnp.exe"`); kubectl
     * writes some of them raw. Long lines are not folded. Every output decodes back to an equal tree with either
     * schema.
     *
     * Throws [IllegalArgumentException] for a tree deeper than [YamlEncodeOptions.maxDepth] or a non-string
     * primitive that is not a JSON number or boolean.
     */
    public fun encode(element: JsonElement, options: YamlEncodeOptions = YamlEncodeOptions()): String =
        YamlEmitter(options).document(element)

    /** Writes [elements] as one stream, separated by `---` lines. An empty list gives an empty string. */
    public fun encodeAll(elements: List<JsonElement>, options: YamlEncodeOptions = YamlEncodeOptions()): String =
        elements.joinToString("---\n") { encode(it, options) }

    private fun build(text: String, limits: YamlLimits, schema: YamlSchema, withPositions: Boolean): TreeBuilder {
        // codePointLimit of the parser is per document; this bound covers the whole stream and costs nothing.
        if (text.length > limits.maxInputChars) {
            throw YamlDecodeException(Kind.Limit, 0, 0, "input exceeds ${limits.maxInputChars} characters")
        }
        val settings = LoadSettings(
            label = "yaml",
            codePointLimit = limits.maxInputChars,
            parseComments = false,
            envConfig = null,
            useMarks = true,
        )
        val builder = TreeBuilder(limits, schema, withPositions)
        try {
            for (event in Parse(settings).parse(text)) builder.accept(event)
        } catch (e: YamlDecodeException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: MarkedYamlEngineException) {
            val mark = e.problemMark ?: e.contextMark
            throw YamlDecodeException(Kind.Syntax, mark.line1(), mark.column1(), ParserErrors.reason(e.problem))
        } catch (e: ReaderException) {
            val (line, column) = ParserErrors.position(text, e.position)
            throw YamlDecodeException(Kind.Syntax, line, column, "special characters are not allowed")
        } catch (_: YamlEngineException) {
            throw YamlDecodeException(Kind.Syntax, 0, 0, "malformed YAML")
        } catch (_: Exception) {
            // Anything else from the parser is a defect there. Its message may quote input, so none of it is kept.
            throw YamlDecodeException(Kind.Syntax, 0, 0, "malformed YAML")
        }
        return builder
    }
}
