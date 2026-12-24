package io.github.johnnycube.kubekmp.yaml

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EncodeTest {
    private fun string(value: String): String =
        KubeYaml.encode(JsonObject(mapOf("v" to JsonPrimitive(value)))).removePrefix("v: ").removeSuffix("\n")

    private fun assertRoundTrips(element: JsonElement) {
        val text = KubeYaml.encode(element)
        for (schema in YamlSchema.entries) {
            assertEquals(element, KubeYaml.decodeAll(text, YamlLimits.Manifests, schema).single(), "$schema:\n$text")
        }
        assertEquals(element, KubeYaml.decodeAll(KubeYaml.encode(element, YamlEncodeOptions(sortKeys = true))).single())
    }

    private fun withoutManagedFields(json: String): JsonObject {
        val root = Json.parseToJsonElement(json).jsonObject
        // kubectl hides managedFields unless --show-managed-fields is given.
        return JsonObject(root + ("metadata" to JsonObject(root["metadata"]!!.jsonObject - "managedFields")))
    }

    @Test
    fun deploymentAndSecretRenderExactlyAsKubectlWithSortedKeys() {
        val sorted = YamlEncodeOptions(sortKeys = true)
        assertEquals(Kubectl.DEPLOYMENT_KUBECTL_YAML, KubeYaml.encode(withoutManagedFields(Kubectl.DEPLOYMENT_JSON), sorted))
        assertEquals(Kubectl.SECRET_KUBECTL_YAML, KubeYaml.encode(withoutManagedFields(Kubectl.SECRET_JSON), sorted))
    }

    @Test
    fun keepsTheTreeOrderByDefault() {
        val text = KubeYaml.encode(Json.parseToJsonElement(Kubectl.DEPLOYMENT_JSON))
        assertTrue(text.startsWith("kind: Deployment\napiVersion: apps/v1\nmetadata:\n  name: web\n  namespace: shop\n"), text)
        assertTrue("  managedFields:\n  - manager: kubectl-client-side-apply\n" in text, text)
    }

    @Test
    fun quotesStringsAYaml11Or12ReaderWouldTakeForSomethingElse() {
        val doubleQuoted = listOf(
            "yes", "Yes", "on", "OFF", "y", "N", "true", "False", "null", "~", "", "0777", "0o17", "0x1F", "0b101", "1_000", "1e3",
            "1.20", ".5", "+12", "-7", "12", ".inf", "-.Inf", ".nan", "2024-01-01", "2024-01-01T00:00:00Z", "2001-12-14 21:59:43.10 -5",
            "1:20", "<<", "=", "12345678901234567890",
        )
        for (value in doubleQuoted) assertEquals("\"$value\"", string(value), value)
    }

    @Test
    fun sexagesimalNumbersAreQuotedAndWhatOnlyLooksLikeOneIsNot() {
        for (value in listOf("1:2", "-1:02:59", "+1_0:5:5.5", "0:59.", "12:30:45.6_7")) assertEquals("\"$value\"", string(value), value)
        for (value in listOf("1:60", "1:2:", "1:2:345", "1:a", "1:2.x", "1:2.3.4", "1:2-3")) {
            assertEquals(false, ScalarResolver.looksLikeNonString(value), value)
        }
    }

    /** A value from a cluster can be a megabyte of anything: no check of a string may recurse over it or go over it again and again. */
    @Test
    fun longStringsThatLookLikeNumbersAreWritten() {
        val n = 100_000
        for (value in listOf(
            "1" + ":1".repeat(
                n,
            ),
            "1" + ":1".repeat(n) + "x", "1".repeat(n), "1_".repeat(n), "1".repeat(n) + "x", "1." + "1".repeat(n) + "x",
            "2024-01-01" + " ".repeat(n) + "x", "0x" + "f".repeat(n), "1e" + "1".repeat(n), "-".repeat(n), "." + "1".repeat(n) + "e",
        )) {
            val element = JsonObject(mapOf("v" to JsonPrimitive(value)))
            assertEquals(element, KubeYaml.decode(KubeYaml.encode(element), YamlLimits.Manifests), value.take(20))
        }
    }

    @Test
    fun singleQuotesStringsThatIndicatorsKeepFromBeingPlain() {
        val singleQuoted = listOf(
            "*", "&a", "!tag", "- x", "-", "? x", ": x", "a: b", "# x", "a #b", "x:", " lead", "trail ", "[a]", "{a}", "|", ">",
            "'q'", "\"q\"", "%x", "@x", "`x`", ",x", "---", "...x",
        )
        for (value in singleQuoted) assertEquals("'" + value.replace("'", "''") + "'", string(value), value)
    }

    @Test
    fun leavesOrdinaryStringsPlain() {
        val plain = listOf(
            "web", "-Xmx512m", "--port=8080", "500m", "25%", "app.kubernetes.io/name", "it's \"q\"", "a:b", "a#b", "héllo ✓",
            "1.4.0", "v1", "0x", "1-2", "https://example.com:6443/path?q=1#f", ".status.conditions[?(@.type==\"Ready\")].status", "😀",
        )
        for (value in plain) assertEquals(value, string(value), value)
    }

    @Test
    fun escapesControlBidiAndZeroWidthCharacters() {
        assertEquals("\"admin\\u202egnp.exe\"", string("admin\u202Egnp.exe"))
        assertEquals("\"ad\\u200bmin\"", string("ad\u200Bmin"))
        assertEquals("\"a\\u0007b\"", string("a\u0007b"))
        assertEquals("\"a\\tb\"", string("a\tb"))
        assertEquals("\"a\\r\\nb\"", string("a\r\nb"))
        assertEquals("\"\\ufeffbom\"", string("\uFEFFbom"))
        assertEquals("\"line\\u2028sep\"", string("line\u2028sep"))
        assertEquals("\"\\u2066isolate\\u2069\"", string("\u2066isolate\u2069"))
        assertEquals("\"\\u061cmark\"", string("\u061Cmark"))
        assertEquals("\"c1\\u0085\"", string("c1\u0085"))
        assertEquals("\"del\\u007f\"", string("del\u007F"))
        assertEquals("\"lone\\ud800\"", string("lone\uD800"))
        assertEquals("\"multi\\nline\\u202e\\n\"", string("multi\nline\u202E\n"))
        assertEquals("\"back\\\\slash \\\"quoted\\\"\\t\"", string("back\\slash \"quoted\"\t"))
    }

    @Test
    fun writesMultiLineStringsAsLiteralBlocks() {
        assertEquals("|\n  line1\n  line2", string("line1\nline2\n"))
        assertEquals("|-\n  line1\n  line2", string("line1\nline2"))
        assertEquals("|+\n  line1\n", string("line1\n\n"))
        assertEquals("|2-\n    lead\n  x", string("  lead\nx"))
        assertEquals("|2\n\n  x", string("\nx\n"))
        assertEquals("|-\n  a\n\n  b", string("a\n\nb"))
        assertEquals("|-\n  ---\n  # not a comment", string("---\n# not a comment"))
        // A line that ends in a blank cannot be a block scalar.
        assertEquals("\"a \\nb\"", string("a \nb"))
        assertEquals("\"\\n\\n\"", string("\n\n"))
    }

    @Test
    fun writesEmptyCollectionsAndNestedSequencesLikeKubectl() {
        val element = Json.parseToJsonElement("""{"list":[{"name":"a","x":[1,2,[3,4],{}]},[],{}],"n":1.5,"b":true,"nil":null,"e":{}}""")
        assertEquals(
            """
            list:
            - name: a
              x:
              - 1
              - 2
              - - 3
                - 4
              - {}
            - []
            - {}
            "n": 1.5
            b: true
            nil: null
            e: {}
            """.trimIndent() + "\n",
            KubeYaml.encode(element),
        )
    }

    @Test
    fun quotesKeysLikeValues() {
        val element = JsonObject(listOf("y", "on", "a: b", "").mapIndexed { index, key -> key to JsonPrimitive(index + 1) }.toMap())
        assertEquals("\"y\": 1\n\"on\": 2\n'a: b': 3\n\"\": 4\n", KubeYaml.encode(element))
        assertRoundTrips(element)
    }

    @Test
    fun sortsKeysByCodePoint() {
        val element = JsonObject(listOf("b", "B", "a", "\uFF41", "😀", "_").associateWith { JsonPrimitive(1) })
        assertEquals(
            listOf("B", "_", "a", "b", "\uFF41", "😀"),
            KubeYaml.encode(element, YamlEncodeOptions(sortKeys = true)).lines()
                .filter { it.isNotEmpty() }.map { it.substringBefore(":") },
        )
    }

    @Test
    fun writesRootValuesAndStreams() {
        assertEquals("{}\n", KubeYaml.encode(JsonObject(emptyMap())))
        assertEquals("[]\n", KubeYaml.encode(JsonArray(emptyList())))
        assertEquals("null\n", KubeYaml.encode(JsonNull))
        assertEquals("\"a\\n---\\nb\"\n", KubeYaml.encode(JsonPrimitive("a\n---\nb")))
        assertEquals("- 1\n- a\n", KubeYaml.encode(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive("a")))))
        val stream = listOf(JsonObject(mapOf("a" to JsonPrimitive(1))), JsonNull, JsonObject(mapOf("b" to JsonPrimitive(2))))
        assertEquals("a: 1\n---\nnull\n---\nb: 2\n", KubeYaml.encodeAll(stream))
        assertEquals(stream, KubeYaml.decodeAll(KubeYaml.encodeAll(stream)))
        assertEquals("", KubeYaml.encodeAll(emptyList()))
    }

    @Test
    fun roundTripsTrickyContentUnderBothSchemas() {
        val values = listOf(
            "yes", "on", "0777", "1e3", "null", "~", "", "2024-01-01T00:00:00Z", "1:20", "1.20", "0x1F", ".inf", "*", "a: b", "# x",
            "- x", "-Xmx512m", "it's \"q\"", "line1\nline2\n", "  lead\nx", "a \nb", "a\tb", "a\r\nb", "a\u0007b", "admin\u202Egnp.exe",
            "<<", "\n\nx\n\n\n", "x\n  indented\n", "#!/bin/sh\nexec \"$@\"\n", "😀 emoji\nsecond", " ", "\\", "'", "\"",
        )
        val element = JsonObject(
            mapOf(
                "data" to JsonObject(values.mapIndexed { index, value -> "k$index" to JsonPrimitive(value) }.toMap()),
                "keys" to JsonObject(values.filter { '\n' !in it }.associateWith { JsonPrimitive(it) }),
                "list" to JsonArray(values.map(::JsonPrimitive) + JsonArray(values.map(::JsonPrimitive))),
                "nested" to JsonArray(listOf(JsonObject(mapOf("script" to JsonPrimitive("  a\nb\n"), "x" to JsonPrimitive(1))))),
                "numbers" to Json.parseToJsonElement("""[0, -1, 1.5, 1e-7, 1e+21, 0.000001, 12345678901234567890, true, false, null]"""),
            ),
        )
        assertRoundTrips(element)
        assertRoundTrips(Json.parseToJsonElement(Kubectl.DEPLOYMENT_JSON))
        assertRoundTrips(Json.parseToJsonElement(Kubectl.SECRET_JSON))
        assertRoundTrips(KubeYaml.decode(Kubectl.SCALARS_YAML, YamlLimits.Manifests))
    }

    @Test
    fun writesKeysLongerThanAnImplicitKeyInExplicitForm() {
        val key = "k".repeat(2_000)
        val nested = JsonArray(listOf(JsonObject(mapOf(key to JsonArray(listOf(JsonNull))))))
        val element = JsonObject(mapOf(key to JsonPrimitive("v"), "list" to nested))
        assertTrue(KubeYaml.encode(element).startsWith("? $key\n: v\n"))
        assertRoundTrips(element)
    }

    @Test
    fun rejectsTreesDeeperThanTheLimit() {
        var deep: JsonElement = JsonPrimitive(1)
        repeat(300) { deep = JsonArray(listOf(deep)) }
        assertFailsWith<IllegalArgumentException> { KubeYaml.encode(deep) }
        KubeYaml.encode(deep, YamlEncodeOptions(maxDepth = 300))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun rejectsPrimitivesThatAreNotJson() {
        assertFailsWith<IllegalArgumentException> { KubeYaml.encode(JsonObject(mapOf("a" to JsonUnquotedLiteral("1\nkind: Secret")))) }
        assertFailsWith<IllegalArgumentException> { KubeYaml.encode(JsonObject(mapOf("a" to JsonPrimitive(Double.NaN)))) }
        assertEquals("a: 1e+21\n", KubeYaml.encode(JsonObject(mapOf("a" to JsonUnquotedLiteral("1e+21")))))
    }
}
