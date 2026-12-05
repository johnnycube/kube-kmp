package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        assertFailsWith<IllegalArgumentException> { GroupVersion.parse("") }
        assertFailsWith<IllegalArgumentException> { GroupVersion.parse("a/b/c") }
        assertFailsWith<IllegalArgumentException> { GroupVersion.parse("/v1") }
        assertFailsWith<IllegalArgumentException> { GroupVersion.parse("apps/") }
    }
}

class ResourcePathsTest {
    private val pods = GroupVersionResource("", "v1", "pods")
    private val deployments = GroupVersionResource("apps", "v1", "deployments")

    @Test
    fun buildsCorePaths() {
        assertEquals("/api/v1/pods", ResourcePaths.collection(pods))
        assertEquals("/api/v1/namespaces/shop/pods", ResourcePaths.collection(pods, "shop"))
        assertEquals("/api/v1/namespaces/shop/pods/api-1", ResourcePaths.item(pods, "shop", "api-1"))
        assertEquals("/api/v1/namespaces/shop/pods/api-1/log", ResourcePaths.item(pods, "shop", "api-1", "log"))
    }

    @Test
    fun buildsGroupPaths() {
        assertEquals("/apis/apps/v1/deployments", ResourcePaths.collection(deployments))
        assertEquals(
            "/apis/apps/v1/namespaces/shop/deployments/api/scale",
            ResourcePaths.item(deployments, "shop", "api", "scale"),
        )
    }

    @Test
    fun buildsClusterScopedItemPath() {
        val nodes = GroupVersionResource("", "v1", "nodes")
        assertEquals("/api/v1/nodes/pi-4", ResourcePaths.item(nodes, null, "pi-4"))
    }

    @Test
    fun encodesUnsafeCharacters() {
        assertEquals("/api/v1/namespaces/a%2Fb/pods", ResourcePaths.collection(pods, "a/b"))
        assertEquals("/api/v1/pods/x%20y", ResourcePaths.item(pods, null, "x y"))
    }

    @Test
    fun encodesQuery() {
        val options = ListOptions(labelSelector = "app=api,tier!=db", limit = 500, watch = true)
        assertEquals(
            "/api/v1/pods?labelSelector=app%3Dapi%2Ctier%21%3Ddb&limit=500&watch=true",
            ResourcePaths.withQuery(ResourcePaths.collection(pods), options.toQuery()),
        )
        assertEquals("/api/v1/pods", ResourcePaths.withQuery("/api/v1/pods", ListOptions().toQuery()))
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
            "annotations": {"note": "x"},
            "finalizers": ["example.com/hold"],
            "ownerReferences": [
              {"apiVersion": "helm.toolkit.fluxcd.io/v2", "kind": "HelmRelease", "name": "api", "uid": "u-0", "controller": true}
            ]
          },
          "spec": {"replicas": 2},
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
        assertEquals("shop/api", deployment.key)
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
    fun toleratesMissingAndMistypedFields() {
        val odd = KubeObject(JsonObject(mapOf("metadata" to JsonPrimitive("not an object"))))
        assertNull(odd.name)
        assertNull(odd.groupVersionKind)
        assertEquals(emptyMap(), odd.labels)
        assertEquals(emptyList(), odd.conditions)
        assertEquals("", odd.key)
    }

    @Test
    fun clusterScopedKeyIsTheName() {
        val node = KubeObject.parse("""{"kind":"Node","apiVersion":"v1","metadata":{"name":"pi-4"}}""")
        assertEquals("pi-4", node.key)
    }
}

class WatchAndStoreTest {
    private fun pod(name: String, version: String, phase: String = "Running") =
        """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"shop","resourceVersion":"$version"},"status":{"phase":"$phase"}}"""

    @Test
    fun parsesEvents() {
        val added = WatchEvents.parseLine("""{"type":"ADDED","object":${pod("a", "1")}}""")
        assertTrue(added is WatchEvent.Added)
        val bookmark = WatchEvents.parseLine(
            """{"type":"BOOKMARK","object":{"kind":"Pod","apiVersion":"v1","metadata":{"resourceVersion":"99"}}}""",
        )
        assertEquals(WatchEvent.Bookmark("99"), bookmark)
        val error = WatchEvents.parseLine(
            """{"type":"ERROR","object":{"kind":"Status","code":410,"reason":"Expired","message":"too old"}}""",
        )
        assertTrue(error is WatchEvent.Error)
        assertTrue(KubeApiException(error.status).isGone)
        assertFailsWith<IllegalArgumentException> { WatchEvents.parseLine("""{"type":"NOPE","object":{}}""") }
    }

    @Test
    fun storeFollowsListAndWatch() {
        val store = ResourceStore()
        store.replace(listOf(KubeObject.parse(pod("a", "1")), KubeObject.parse(pod("b", "2"))), "2")
        assertEquals(2, store.size)
        assertEquals("2", store.resourceVersion)

        assertTrue(store.apply(WatchEvents.parseLine("""{"type":"MODIFIED","object":${pod("a", "3", "Failed")}}""")))
        assertEquals("3", store.resourceVersion)
        assertEquals("Failed", store["shop/a"]?.status?.string("phase"))

        // The same object again changes nothing that a list would show.
        assertFalse(store.apply(WatchEvents.parseLine("""{"type":"MODIFIED","object":${pod("a", "3", "Failed")}}""")))

        assertTrue(store.apply(WatchEvents.parseLine("""{"type":"DELETED","object":${pod("b", "4")}}""")))
        assertEquals(listOf("shop/a"), store.snapshot().map { it.key })
        assertEquals("4", store.resourceVersion)

        assertFalse(store.apply(WatchEvent.Bookmark("10")))
        assertEquals("10", store.resourceVersion)
    }
}

class TableTest {
    @Test
    fun parsesTable() {
        val json = Json.parseToJsonElement(
            """
            {
              "kind": "Table",
              "apiVersion": "meta.k8s.io/v1",
              "metadata": {"resourceVersion": "77", "continue": ""},
              "columnDefinitions": [
                {"name": "Name", "type": "string", "format": "name", "priority": 0},
                {"name": "Ready", "type": "string"},
                {"name": "Node", "type": "string", "priority": 1}
              ],
              "rows": [
                {"cells": ["api-1", "1/1", "pi-4"], "object": {"kind": "PartialObjectMetadata", "metadata": {"name": "api-1", "namespace": "shop"}}}
              ]
            }
            """.trimIndent(),
        ) as JsonObject
        val table = KubeTable.fromJson(json)
        assertEquals(listOf("Name", "Ready", "Node"), table.columns.map { it.name })
        assertEquals(1, table.columns[2].priority)
        assertEquals("shop/api-1", table.rows.single().obj?.key)
        assertEquals("77", table.resourceVersion)
        assertNull(table.continueToken)
    }

    @Test
    fun rejectsOtherKinds() {
        assertFailsWith<IllegalArgumentException> {
            KubeTable.fromJson(JsonObject(mapOf("kind" to JsonPrimitive("PodList"))))
        }
    }
}
