package io.github.johnnycube.kubekmp.core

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
        assertFalse(deployment.truncated)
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
    @Test
    fun deepNestingIsReplacedByAPlaceholder() {
        val depth = 300
        val text = "{\"metadata\":{\"name\":\"deep\"},\"spec\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
        val obj = KubeObject.parse(text, JsonLimits(maxDepth = 10))
        assertTrue(obj.truncated)
        assertEquals("deep", obj.name)
        var node = obj.element("spec")
        var levels = 0
        while (node is kotlinx.serialization.json.JsonArray) {
            node = node.firstOrNull()
            levels++
        }
        assertEquals("depth", (node as JsonObject)[JsonLimits.PLACEHOLDER_KEY]?.let { (it as JsonPrimitive).content })
        assertTrue(levels < 10)
    }

    @Test
    fun absurdNestingIsRejectedWithoutStackOverflow() {
        val depth = 100_000
        val text = "{\"spec\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
        assertFailsWith<KubeException.Decode> { KubeObject.parse(text) }
    }

    @Test
    fun elementLimitReplacesTheRest() {
        val items = (1..100).joinToString(",") { "\"v$it\"" }
        val obj = KubeObject.parse("""{"metadata":{"name":"wide"},"spec":{"items":[$items]}}""", JsonLimits(maxElements = 20))
        assertTrue(obj.truncated)
        assertEquals("wide", obj.name)
        val kept = obj.arrayAt("spec", "items")!!
        assertEquals(100, kept.size)
        assertEquals("elements", (kept.last() as JsonObject)[JsonLimits.PLACEHOLDER_KEY]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun documentsWithinLimitsAreKeptAsTheyAre() {
        val obj = KubeObject.parse("""{"metadata":{"name":"ok"},"spec":{"a":[1,2,{"b":3}]}}""", JsonLimits(maxDepth = 5, maxElements = 50))
        assertFalse(obj.truncated)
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
