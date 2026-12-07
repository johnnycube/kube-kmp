package io.github.johnnycube.kubekmp.testing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The RFC 6902 subset of the fake, on the examples of the RFC's appendix A. */
class JsonPatchTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun patch(document: String, operations: String): String =
        JsonPatch.apply(json(document), json(operations) as JsonArray).toString()

    @Test
    fun addRemoveReplaceOnObjectsAndArrays() {
        assertEquals("""{"foo":"bar","baz":"qux"}""", patch("""{"foo":"bar"}""", """[{"op":"add","path":"/baz","value":"qux"}]"""))
        assertEquals(
            """{"foo":["bar","qux","baz"]}""",
            patch("""{"foo":["bar","baz"]}""", """[{"op":"add","path":"/foo/1","value":"qux"}]"""),
        )
        assertEquals("""{"foo":["bar","baz"]}""", patch("""{"foo":["bar"]}""", """[{"op":"add","path":"/foo/-","value":"baz"}]"""))
        assertEquals("""{"foo":"bar"}""", patch("""{"baz":"qux","foo":"bar"}""", """[{"op":"remove","path":"/baz"}]"""))
        assertEquals("""{"foo":["bar","baz"]}""", patch("""{"foo":["bar","qux","baz"]}""", """[{"op":"remove","path":"/foo/1"}]"""))
        assertEquals(
            """{"baz":"boo","foo":"bar"}""",
            patch("""{"baz":"qux","foo":"bar"}""", """[{"op":"replace","path":"/baz","value":"boo"}]"""),
        )
        assertEquals(
            """{"foo":["bar",{"a":1}]}""",
            patch("""{"foo":["bar","baz"]}""", """[{"op":"replace","path":"/foo/1","value":{"a":1}}]"""),
        )
        assertEquals("""{"a":{"b":{"c":2}}}""", patch("""{"a":{"b":{"c":1}}}""", """[{"op":"replace","path":"/a/b/c","value":2}]"""))
    }

    @Test
    fun moveCopyTestAndEscapedPointers() {
        assertEquals(
            """{"foo":{"bar":"baz"},"qux":{"corge":"grault","thud":"fred"}}""",
            patch(
                """{"foo":{"bar":"baz","waldo":"fred"},"qux":{"corge":"grault"}}""",
                """[{"op":"move","from":"/foo/waldo","path":"/qux/thud"}]""",
            ),
        )
        assertEquals(
            """{"foo":["all","cows","eat","grass"]}""",
            patch("""{"foo":["all","grass","cows","eat"]}""", """[{"op":"move","from":"/foo/1","path":"/foo/3"}]"""),
        )
        assertEquals("""{"a":1,"b":1}""", patch("""{"a":1}""", """[{"op":"copy","from":"/a","path":"/b"}]"""))
        assertEquals(
            """{"a/b":2,"m~n":1}""",
            patch("""{"a/b":1,"m~n":1}""", """[{"op":"test","path":"/m~0n","value":1},{"op":"replace","path":"/a~1b","value":2}]"""),
        )
        assertEquals("""[1]""", patch("""{"a":1}""", """[{"op":"replace","path":"","value":[1]}]""".replace("replace", "add")))
    }

    @Test
    fun failedOperationsAndMalformedPatchesThrow() {
        for (operations in listOf(
            """[{"op":"test","path":"/a","value":2}]""",
            """[{"op":"remove","path":"/missing"}]""",
            """[{"op":"replace","path":"/missing","value":1}]""",
            """[{"op":"add","path":"/missing/child","value":1}]""",
            """[{"op":"add","path":"/list/5","value":1}]""",
            """[{"op":"add","path":"a","value":1}]""",
            """[{"op":"add","path":"/a"}]""",
            """[{"op":"frobnicate","path":"/a"}]""",
            """[{"path":"/a"}]""",
            """["remove"]""",
        )) {
            assertFailsWith<IllegalArgumentException>(operations) { patch("""{"a":1,"list":[1]}""", operations) }
        }
    }
}
