package io.github.johnnycube.kubekmp.yaml

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DecodeTest {
    private fun obj(text: String, schema: YamlSchema = YamlSchema.Kubernetes): JsonObject =
        KubeYaml.decode(text, YamlLimits.Manifests, schema).jsonObject

    @Test
    fun meansWhatKubectlMeans() {
        val expected = Json.parseToJsonElement(Kubectl.SCALARS_KUBECTL_JSON)
        assertEquals(expected, KubeYaml.decode(Kubectl.SCALARS_YAML, YamlLimits.Manifests))
    }

    @Test
    fun quotedAndBlockScalarsStayStrings() {
        val value = obj("a: \"8080\"\nb: 'true'\nc: |\n  0644\nd: !!str yes\ne: \"\"\n")
        assertEquals(JsonPrimitive("8080"), value["a"])
        assertEquals(JsonPrimitive("true"), value["b"])
        assertEquals(JsonPrimitive("0644\n"), value["c"])
        assertEquals(JsonPrimitive("yes"), value["d"])
        assertEquals(JsonPrimitive(""), value["e"])
    }

    @Test
    fun keepsTheDigitsOfIntegersBeyond64Bits() {
        val value = obj("big: 12345678901234567890\nnegative: -12345678901234567890\nmax: 9223372036854775807\n")
        assertEquals("12345678901234567890", value["big"]!!.jsonPrimitive.content)
        assertEquals("-12345678901234567890", value["negative"]!!.jsonPrimitive.content)
        assertEquals(Long.MAX_VALUE, value["max"]!!.jsonPrimitive.content.toLong())
        assertTrue(!value["big"]!!.jsonPrimitive.isString)
    }

    @Test
    fun keepsBinaryAndTimestampTagsAsText() {
        // go-yaml would decode !!binary into raw bytes; JSON strings cannot hold arbitrary bytes, so the text stays.
        val value = obj("b: !!binary aGk=\nt: !!timestamp 2024-01-01\n")
        assertEquals(JsonPrimitive("aGk="), value["b"])
        assertEquals(JsonPrimitive("2024-01-01"), value["t"])
    }

    @Test
    fun coreSchemaFollowsYaml12() {
        val value = obj("a: yes\nb: 0644\nc: 0o17\nd: 1_000\n<<: {e: 1}\nf: 0x1F\ng: True\n", YamlSchema.Core)
        assertEquals(JsonPrimitive("yes"), value["a"])
        assertEquals(JsonPrimitive(644), value["b"])
        assertEquals(JsonPrimitive(15), value["c"])
        assertEquals(JsonPrimitive("1_000"), value["d"])
        assertEquals(JsonObject(mapOf("e" to JsonPrimitive(1))), value["<<"])
        assertEquals(JsonPrimitive(31), value["f"])
        assertEquals(JsonPrimitive(true), value["g"])
    }

    @Test
    fun explicitKeysWinOverMergedKeysInAnyOrder() {
        val value = obj("base: &b {a: 1, b: 2}\nx:\n  <<: *b\n  b: 3\ny:\n  b: 3\n  <<: [*b, {c: 4, a: 9}]\n")
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1), "b" to JsonPrimitive(3))), value["x"])
        assertEquals(JsonObject(mapOf("b" to JsonPrimitive(3), "a" to JsonPrimitive(1), "c" to JsonPrimitive(4))), value["y"])
    }

    @Test
    fun aMergeKeyNeedsMappings() {
        val error = assertFailsWith<YamlDecodeException> { obj("x:\n  <<: 1\n") }
        assertEquals(YamlDecodeException.Kind.InvalidValue, error.kind)
        assertFailsWith<YamlDecodeException> { obj("x:\n  <<: [1]\n") }
    }

    @Test
    fun allowsModestAnchorUse() {
        val value = obj("base: &b {cpu: 100m}\nweb: *b\napi: *b\nname: &n extra\nalso: *n\n*n : key from alias\n")
        assertEquals(value["base"], value["api"])
        assertEquals(JsonPrimitive("extra"), value["also"])
        assertEquals(JsonPrimitive("key from alias"), value["extra"])
    }

    @Test
    fun readsEveryDocumentOfAStream() {
        val stream = "a: 1\n---\n---\nb: 2\n...\n--- 3\n"
        assertEquals(
            listOf(JsonObject(mapOf("a" to JsonPrimitive(1))), JsonNull, JsonObject(mapOf("b" to JsonPrimitive(2))), JsonPrimitive(3)),
            KubeYaml.decodeAll(stream),
        )
        assertEquals(emptyList(), KubeYaml.decodeAll(""))
        assertEquals(emptyList(), KubeYaml.decodeAll("# only a comment\n"))
    }

    @Test
    fun decodeAcceptsAtMostOneDocument() {
        assertEquals(JsonNull, KubeYaml.decode(""))
        assertEquals(JsonPrimitive(1), KubeYaml.decode("--- 1\n"))
        val error = assertFailsWith<YamlDecodeException> { KubeYaml.decode("a: 1\n---\nb: 2\n") }
        assertEquals(YamlDecodeException.Kind.Unsupported, error.kind)
    }

    @Test
    fun acceptsCoreTagsAndRejectsValuesThatContradictThem() {
        val value = obj("i: !!int \"42\"\nf: !!float 1.5\nb: !!bool yes\nn: !!null ~\nm: !!map {a: 1}\ns: !!seq [1]\nx: ! 12\n")
        assertEquals(JsonPrimitive(42), value["i"])
        assertEquals(JsonPrimitive(1.5), value["f"])
        assertEquals(JsonPrimitive(true), value["b"])
        assertEquals(JsonNull, value["n"])
        assertEquals(JsonArray(listOf(JsonPrimitive(1))), value["s"])
        assertEquals(JsonPrimitive("12"), value["x"])
        for (text in listOf("a: !!int abc\n", "a: !!bool 1\n", "a: !!float yes\n", "a: !!null 0\n")) {
            assertEquals(YamlDecodeException.Kind.InvalidValue, assertFailsWith<YamlDecodeException>(text) { obj(text) }.kind)
        }
    }

    @Test
    fun rejectsNumbersJsonCannotHold() {
        for (text in listOf("x: .inf\n", "x: -.Inf\n", "x: .nan\n")) {
            val error = assertFailsWith<YamlDecodeException>(text) { obj(text) }
            assertEquals(YamlDecodeException.Kind.InvalidValue, error.kind)
            assertEquals(1, error.line)
            assertEquals(4, error.column)
        }
        assertEquals(JsonPrimitive(".inf"), obj("x: '.inf'\n")["x"])
    }

    @Test
    fun keepsKeyOrder() {
        val value = obj("kind: x\napiVersion: v1\nmetadata: {}\nb: 1\na: 2\n")
        assertEquals(listOf("kind", "apiVersion", "metadata", "b", "a"), value.keys.toList())
    }

    @Test
    fun mapsJsonPointersToPositions() {
        val descriptor = """
            apiVersion: descriptors.example.com/v1alpha1
            kind: ResourceDescriptor
            spec:
              columns:
                - { name: Ready, path: '.status.conditions[?(@.type=="Ready")].status', as: status }
                - name: Revision
                  path: .status.lastAppliedRevision
              "a/b~c": 1
            ---
            kind: Second
        """.trimIndent()
        val documents = KubeYaml.decodeAllWithPositions(descriptor, YamlLimits.Descriptor)
        val positions = documents[0].positions
        assertEquals(YamlPosition(1, 1), positions[""])
        assertEquals(YamlPosition(5, 7), positions["/spec/columns/0"])
        assertEquals(YamlPosition(5, 28), positions["/spec/columns/0/path"])
        assertEquals(YamlPosition(7, 13), positions["/spec/columns/1/path"])
        assertEquals(YamlPosition(8, 12), positions["/spec/a~1b~0c"])
        assertEquals(YamlPosition(10, 7), documents[1].positions["/kind"])
        assertEquals(KubeYaml.decodeAll(descriptor, YamlLimits.Descriptor), documents.map { it.element })
    }

    @Test
    fun limitsPresetsAreOrdered() {
        assertTrue(YamlLimits.Kubeconfig.maxInputChars < YamlLimits.Manifests.maxInputChars)
        assertTrue(YamlLimits.Descriptor.maxInputChars < YamlLimits.Kubeconfig.maxInputChars)
        assertEquals(256, YamlLimits.Manifests.maxDepth)
        assertEquals(64, YamlLimits.Kubeconfig.maxDepth)
        assertFailsWith<IllegalArgumentException> { YamlLimits.Manifests.changed(maxDepth = 0) }
        val shallow = YamlLimits.Manifests.changed(maxDepth = 2)
        assertEquals(JsonArray(listOf(JsonArray(listOf(JsonPrimitive(1))))), KubeYaml.decodeAll("[[1]]\n", shallow).single())
        assertEquals(YamlDecodeException.Kind.Limit, assertFailsWith<YamlDecodeException> { KubeYaml.decodeAll("[[[1]]]\n", shallow) }.kind)
    }
}

/** These limits with [maxDepth] and [maxNodes] changed. */
internal fun YamlLimits.changed(maxDepth: Int = this.maxDepth, maxNodes: Int = this.maxNodes): YamlLimits =
    YamlLimits(maxInputChars, maxDepth, maxNodes, maxAliasExpandedNodes, maxDocuments, maxKeyChars)
