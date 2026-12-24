package io.github.johnnycube.kubekmp.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResourcePathsTest {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
    private val nodes = ResourceRef(GroupVersionResource("", "v1", "nodes"), namespaced = false)

    @Test
    fun buildsCorePaths() {
        assertEquals("/api/v1/pods", ResourcePaths.collection(pods.allNamespaces()))
        assertEquals("/api/v1/namespaces/shop/pods", ResourcePaths.collection(pods.inNamespace("shop")))
        assertEquals("/api/v1/namespaces/shop/pods/api-1", ResourcePaths.item(pods.obj("api-1", "shop")))
        assertEquals("/api/v1/namespaces/shop/pods/api-1/log", ResourcePaths.item(pods.obj("api-1", "shop").subresource("log")))
    }

    @Test
    fun buildsGroupPaths() {
        assertEquals("/apis/apps/v1/deployments", ResourcePaths.collection(deployments.allNamespaces()))
        assertEquals(
            "/apis/apps/v1/namespaces/shop/deployments/api/scale",
            ResourcePaths.item(deployments.inNamespace("shop").obj("api").subresource("scale")),
        )
    }

    @Test
    fun buildsClusterScopedPaths() {
        assertEquals("/api/v1/nodes", ResourcePaths.collection(nodes.clusterWide()))
        assertEquals("/api/v1/nodes/pi-4", ResourcePaths.item(nodes.obj("pi-4")))
    }

    @Test
    fun encodesEverythingOutsideUnreserved() {
        val roles = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "clusterroles"), namespaced = false)
        assertEquals(
            "/apis/rbac.authorization.k8s.io/v1/clusterroles/system%3Acontroller%3Ax",
            ResourcePaths.item(roles.obj("system:controller:x")),
        )
        assertEquals("/api/v1/nodes/x%20y~_.-", ResourcePaths.item(nodes.obj("x y~_.-")))
        assertEquals("/api/v1/nodes/%C3%BC", ResourcePaths.item(nodes.obj("ü")))
    }

    @Test
    fun rejectsDangerousNames() {
        for (bad in listOf("", ".", "..", "a/b", "%2e%2e", "%2F", "a%20b", "a\u0000b", "line\nbreak", "\u007f")) {
            val error = assertFailsWith<InvalidPathException>("accepted '$bad'") { nodes.obj(bad) }
            assertEquals(PathComponent.NAME, error.component)
            assertFalse(error.message.orEmpty().contains('\n'))
        }
    }

    @Test
    fun rejectsDangerousSubresourcesAndResourceSegments() {
        assertFailsWith<InvalidPathException> { nodes.obj("a").subresource("..") }
        // The API server reads this as every pod of the namespace, and a delete of it deletes them.
        val shop = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false).obj("shop")
        for (collection in listOf("pods", "secrets", "Status")) {
            val error = assertFailsWith<InvalidPathException> { shop.subresource(collection) }
            assertEquals(PathComponent.SUBRESOURCE, error.component)
        }
        assertEquals("/api/v1/namespaces/shop/finalize", ResourcePaths.item(shop.subresource("finalize")))
        assertEquals("/api/v1/namespaces/shop/status", ResourcePaths.item(shop.subresource("status")))
        assertEquals(listOf("", "v1", "namespaces"), listOf(shop.group, shop.version, shop.plural))
        assertFailsWith<InvalidPathException> { nodes.obj("a").subresource("status/../x") }
        for (bad in listOf(
            GroupVersionResource("..", "v1", "x"),
            GroupVersionResource("apps", "%2e%2e", "x"),
            GroupVersionResource("apps", "v1", "pods/log"),
            GroupVersionResource("apps", "", "x"),
            GroupVersionResource("apps", "v1", "."),
        )) {
            assertFailsWith<InvalidPathException>("accepted $bad") { ResourceRef(bad, namespaced = true) }
        }
        assertFailsWith<InvalidPathException> { ResourcePaths.groupVersionRoot(GroupVersion("a/b", "v1")) }
    }

    @Test
    fun namespacesMustBeDns1123Labels() {
        assertTrue(ResourcePaths.isValidNamespace("kube-system"))
        for (bad in listOf("", "Shop", "-a", "a-", "a.b", "a_b", "x".repeat(64), "..", "%2e%2e")) {
            val error = assertFailsWith<InvalidPathException>("accepted '$bad'") { pods.inNamespace(bad) }
            assertEquals(PathComponent.NAMESPACE, error.component)
            assertFalse(ResourcePaths.isValidNamespace(bad))
        }
    }

    @Test
    fun scopeMistakesAreImpossible() {
        assertFailsWith<InvalidPathException> { nodes.inNamespace("shop") }
        assertFailsWith<InvalidPathException> { nodes.allNamespaces() }
        assertFailsWith<InvalidPathException> { pods.clusterWide() }
        assertFailsWith<InvalidPathException> { pods.obj("a") }
        assertFailsWith<InvalidPathException> { nodes.obj("a", "shop") }
        assertFailsWith<InvalidPathException> { pods.obj("a", "") }
        assertFailsWith<InvalidPathException> { pods.allNamespaces().obj("a") }
        assertEquals(pods.obj("a", "shop"), pods.inNamespace("shop").obj("a"))
    }

    @Test
    fun objectRefFromAnExistingObject() {
        val pod = KubeObject.parse("""{"metadata":{"name":"a","namespace":"shop"}}""")
        assertEquals(pods.obj("a", "shop"), pods.of(pod))
        assertEquals(pods.inNamespace("shop"), pods.of(pod).collection)
        assertFailsWith<InvalidPathException> { pods.of(KubeObject.parse("""{"metadata":{"name":"a"}}""")) }
        assertFailsWith<InvalidPathException> { nodes.of(KubeObject.parse("""{"metadata":{}}""")) }
    }

    @Test
    fun rawPathsValidateEverySegment() {
        assertEquals("/openapi/v3/apis/apps/v1", ResourcePaths.raw(listOf("openapi", "v3", "apis", "apps", "v1")))
        assertEquals("/version", ResourcePaths.raw(listOf("version")))
        assertFailsWith<InvalidPathException> { ResourcePaths.raw(listOf("api", "..", "secrets")) }
        assertFailsWith<InvalidPathException> { ResourcePaths.raw(listOf("api/v1")) }
    }

    @Test
    fun encodesQuery() {
        val query = listOf("labelSelector" to "app=api,tier!=db", "limit" to "500", "watch" to "true")
        assertEquals(
            "/api/v1/pods?labelSelector=app%3Dapi%2Ctier%21%3Ddb&limit=500&watch=true",
            ResourcePaths.withQuery("/api/v1/pods", query),
        )
        assertEquals("/api/v1/pods", ResourcePaths.withQuery("/api/v1/pods", emptyList()))
    }
}
