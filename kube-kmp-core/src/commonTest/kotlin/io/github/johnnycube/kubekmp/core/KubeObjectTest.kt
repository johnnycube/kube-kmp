package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GroupVersionTest {
    @Test
    fun parsesCoreGroup() {
        val groupVersion = GroupVersion.parse("v1")
        assertEquals(GroupVersion("", "v1"), groupVersion)
        assertTrue(groupVersion.isCore)
        assertEquals("v1", groupVersion.apiVersion)
    }

    @Test
    fun parsesNamedGroup() {
        val groupVersion = GroupVersion.parse("kustomize.toolkit.fluxcd.io/v1")
        assertEquals("kustomize.toolkit.fluxcd.io", groupVersion.group)
        assertEquals("v1", groupVersion.version)
        assertEquals("kustomize.toolkit.fluxcd.io/v1", groupVersion.apiVersion)
    }

    @Test
    fun rejectsMalformedValues() {
        for (bad in listOf("", " ", "a/b/c", "/v1", "apps/")) {
            assertFailsWith<IllegalArgumentException> { GroupVersion.parse(bad) }
            assertNull(GroupVersion.parseOrNull(bad))
        }
    }
}

class KubeObjectTest {
    private val deployment = KubeObject.parse(
        """
        {
          "apiVersion": "apps/v1",
          "kind": "Deployment",
          "metadata": {
            "name": "api",
            "namespace": "shop",
            "uid": "u-1",
            "resourceVersion": "42",
            "generation": 3,
            "labels": {"app": "api"},
            "annotations": {"note": "x", "kubectl.kubernetes.io/last-applied-configuration": "{\"secret\":1}"},
            "managedFields": [{"manager": "kubectl"}],
            "finalizers": ["example.com/hold"],
            "ownerReferences": [
              {"apiVersion": "helm.toolkit.fluxcd.io/v2", "kind": "HelmRelease", "name": "api", "uid": "u-0", "controller": true}
            ]
          },
          "spec": {"replicas": 2, "paused": false, "template": {"spec": {"containers": [{"name": "c", "image": "nginx:1"}]}},
                   "selector": {"matchLabels": {"app": "api"}}},
          "status": {
            "observedGeneration": 2,
            "conditions": [
              {"type": "Available", "status": "True", "reason": "MinimumReplicasAvailable"},
              {"type": "Progressing", "status": "True"},
              {"status": "broken entry without type"}
            ]
          }
        }
        """.trimIndent(),
    )

    @Test
    fun readsMetadata() {
        assertEquals("api", deployment.name)
        assertEquals("shop", deployment.namespace)
        assertEquals(ObjectKey("shop", "api"), deployment.key)
        assertEquals("shop/api", deployment.key.toString())
        assertEquals("42", deployment.resourceVersion)
        assertEquals(3L, deployment.generation)
        assertEquals(mapOf("app" to "api"), deployment.labels)
        assertEquals(listOf("example.com/hold"), deployment.finalizers)
        assertEquals(GroupVersionKind("apps", "v1", "Deployment"), deployment.groupVersionKind)
        assertFalse(deployment.isTerminating)
    }

    @Test
    fun readsOwnersAndConditions() {
        assertEquals("HelmRelease", deployment.controller?.kind)
        assertEquals(2, deployment.conditions.size)
        assertEquals("True", deployment.condition("Available")?.status)
        assertEquals("MinimumReplicasAvailable", deployment.condition("Available")?.reason)
        assertNull(deployment.condition("Ready"))
        assertEquals(2L, deployment.observedGeneration)
    }

    @Test
    fun dynamicAccessorsReadAnyPath() {
        assertEquals(2L, deployment.long("spec", "replicas"))
        assertEquals(false, deployment.boolean("spec", "paused"))
        assertEquals("nginx:1", deployment.string("spec", "template", "spec", "containers", "0", "image"))
        assertEquals(mapOf("app" to "api"), deployment.stringMap("spec", "selector", "matchLabels"))
        assertEquals(1, deployment.arrayAt("spec", "template", "spec", "containers")?.size)
        assertTrue(deployment.objectAt("spec", "template") is JsonObject)
        assertEquals(listOf("example.com/hold"), deployment.stringList("metadata", "finalizers"))
    }

    @Test
    fun dynamicAccessorsNeverThrow() {
        assertNull(deployment.string("spec", "template", "spec", "containers", "7", "image"))
        assertNull(deployment.string("spec", "template", "spec", "containers", "-1", "image"))
        assertNull(deployment.string("spec", "replicas", "deeper"))
        assertNull(deployment.long("metadata", "name"))
        assertNull(deployment.boolean("spec", "replicas"))
        assertNull(deployment.objectAt("spec", "replicas"))
        assertEquals(emptyMap(), deployment.stringMap("nope"))
        assertEquals(emptyList(), deployment.stringList("spec"))
    }

    @Test
    fun toleratesMissingAndMistypedFields() {
        val odd = KubeObject(JsonObject(mapOf("metadata" to JsonPrimitive("not an object"))))
        assertNull(odd.name)
        assertNull(odd.groupVersionKind)
        assertEquals(emptyMap(), odd.labels)
        assertEquals(emptyList(), odd.conditions)
        assertNull(odd.key)
    }

    @Test
    fun objectsWithoutNameHaveNoKeyInsteadOfAnEmptyOne() {
        assertNull(KubeObject.parse("""{"metadata":{"name":""}}""").key)
        assertNull(KubeObject.parse("""{"metadata":{}}""").key)
    }

    @Test
    fun clusterScopedKeyIsTheName() {
        val node = KubeObject.parse("""{"kind":"Node","apiVersion":"v1","metadata":{"name":"pi-4"}}""")
        assertEquals(ObjectKey(null, "pi-4"), node.key)
        assertEquals("pi-4", node.key.toString())
    }

    @Test
    fun equalityIsIdentityAndVersionsCompareByUidAndResourceVersion() {
        val text = """{"metadata":{"name":"a","uid":"u","resourceVersion":"1"}}"""
        val first = KubeObject.parse(text)
        val second = KubeObject.parse(text)
        assertNotEquals(first, second)
        assertTrue(first.isSameVersionAs(second))
        assertFalse(first.isSameVersionAs(KubeObject.parse("""{"metadata":{"name":"a","uid":"u","resourceVersion":"2"}}""")))
        assertFalse(first.isSameVersionAs(KubeObject.parse("""{"metadata":{"name":"a","uid":"v","resourceVersion":"1"}}""")))
        val noVersion = KubeObject.parse("""{"metadata":{"name":"a"}}""")
        assertFalse(noVersion.isSameVersionAs(noVersion))
    }

    @Test
    fun slimmingDropsManagedFieldsAndLastApplied() {
        val slim = deployment.slimmed()
        assertNull(slim.objectAt("metadata")?.get("managedFields"))
        assertEquals(mapOf("note" to "x"), slim.annotations)
        assertEquals("api", slim.name)
        assertEquals(2L, slim.long("spec", "replicas"))
        val alreadySlim = KubeObject.parse("""{"metadata":{"name":"a"}}""")
        assertSame(alreadySlim, alreadySlim.slimmed())
        val onlyLastApplied = KubeObject.parse(
            """{"metadata":{"name":"a","annotations":{"kubectl.kubernetes.io/last-applied-configuration":"{}"}}}""",
        ).slimmed()
        assertNull(onlyLastApplied.objectAt("metadata", "annotations"))
    }

    @Test
    fun parseFailuresAreDecodeExceptionsWithoutTheInput() {
        val secretText = """{"data":{"password":"aHVudGVyMg=="""
        val error = assertFailsWith<KubeException.Decode> { KubeObject.parse(secretText) }
        assertFalse(error.message.orEmpty().contains("aHVudGVyMg"))
        assertNull(error.cause)
        assertFailsWith<KubeException.Decode> { KubeObject.parse("[1,2]") }
    }
}

class JsonLimitsTest {
    private fun refused(text: String, limits: JsonLimits): String =
        assertFailsWith<KubeException.Decode>(text.take(60)) { KubeObject.parse(text, limits) }.message.orEmpty()

    @Test
    fun onlyADocumentPastALimitSaysSo() {
        fun overLimit(text: String, limits: JsonLimits = JsonLimits()) =
            assertFailsWith<KubeException.Decode> { KubeObject.parse(text, limits) }.overLimit
        val deep = """{"spec":${"[".repeat(3_000)}${"]".repeat(3_000)}}"""
        assertTrue(overLimit(deep))
        assertTrue(overLimit("""{"spec":[1,2,3]}""", JsonLimits(maxElements = 3)))
        // Past the bound of the parser itself.
        assertTrue(overLimit(deep, JsonLimits(maxDepth = 10_000)))
        for (broken in listOf("", "{", "[1]", "<html></html>", """{"spec":[1,2""")) assertFalse(overLimit(broken), broken)
    }

    @Test
    fun aDocumentPastALimitIsRefusedWholeAndNeverCut() {
        val deep = "{\"metadata\":{\"name\":\"deep\"},\"spec\":" + "[".repeat(300) + "]".repeat(300) + "}"
        assertTrue("10 levels" in refused(deep, JsonLimits(maxDepth = 10)))
        val items = (1..100).joinToString(",") { "\"v$it\"" }
        val wide = """{"metadata":{"name":"wide"},"spec":{"items":[$items]}}"""
        val message = refused(wide, JsonLimits(maxElements = 20))
        assertTrue("20 JSON values" in message)
        assertFalse("v1" in message, "the text is not quoted")
        // A placeholder of an earlier version is data like any other.
        assertEquals("depth", KubeObject.parse("""{"spec":{"kubekmp.io/truncated":"depth"}}""").string("spec", "kubekmp.io/truncated"))
    }

    @Test
    fun theLimitsCountExactlyWhatTheTreeHolds() {
        fun values(element: JsonElement): Int = 1 + when (element) {
            is JsonObject -> element.values.sumOf(::values)
            is JsonArray -> element.sumOf(::values)
            is JsonPrimitive -> 0
        }

        fun levels(element: JsonElement): Int = 1 + when (element) {
            is JsonObject -> element.values.maxOfOrNull(::levels) ?: 0
            is JsonArray -> element.maxOfOrNull(::levels) ?: 0
            is JsonPrimitive -> 0
        }
        val documents = listOf(
            """{}""",
            """{ }""",
            "{\n\t}",
            """{"a":1}""",
            """{"a":[],"b":{},"c":[[]]}""",
            """{"a":[1, 2,{"b" : "x,y"}],"c":"[{,\\\"}]","d\\":"\\\\","e":null}""",
            """{ "a" : { "b" : [ { "c" : [ "d" , "e" ] } , [ ] ] } }""",
            """{"a,b[":"{","f":[true,false,-1.5e3]}""",
        )
        for (text in documents) {
            val tree = KubeObject.parse(text).raw
            val exact = JsonLimits(maxDepth = levels(tree), maxElements = values(tree))
            assertEquals(tree, KubeObject.parse(text, exact).raw, text)
            if (exact.maxElements > 1) refused(text, JsonLimits(exact.maxDepth, exact.maxElements - 1))
            if (exact.maxDepth > 1) refused(text, JsonLimits(exact.maxDepth - 1, exact.maxElements))
        }
    }

    @Test
    fun aListOfMillionsOfValuesIsRefusedBeforeATreeIsBuilt() {
        // 8 MB of text, some 4 million values: a tree of them would take a hundred times that.
        val text = "{\"items\":[" + "0,".repeat(4_000_000) + "0]}"
        assertTrue("1000000 JSON values" in refused(text, JsonLimits()))
    }

    @Test
    fun absurdNestingIsRejectedWithoutStackOverflow() {
        val depth = 100_000
        val text = "{\"spec\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
        assertFailsWith<KubeException.Decode> { KubeObject.parse(text) }
    }

    @Test
    fun documentsWithinLimitsAreKeptAsTheyAre() {
        val obj = KubeObject.parse("""{"metadata":{"name":"ok"},"spec":{"a":[1,2,{"b":3}]}}""", JsonLimits(maxDepth = 5, maxElements = 50))
        assertEquals(3L, obj.long("spec", "a", "2", "b"))
    }

    @Test
    fun defaultsAreLibraryConstants() {
        assertEquals(KubeLimits.MAX_JSON_DEPTH, JsonLimits().maxDepth)
        assertEquals(KubeLimits.MAX_JSON_ELEMENTS, JsonLimits().maxElements)
        assertEquals(500, KubeLimits.DEFAULT_PAGE_LIMIT)
        assertTrue(KubeLimits.MAX_WATCH_LINE_BYTES < KubeLimits.MAX_BODY_BYTES)
        assertFailsWith<IllegalArgumentException> { JsonLimits(maxDepth = 0) }
    }
}
