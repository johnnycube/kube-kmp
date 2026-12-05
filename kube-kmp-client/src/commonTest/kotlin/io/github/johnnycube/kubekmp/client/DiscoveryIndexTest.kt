package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscoveryIndexTest {
    private fun parse(text: String) = Json.parseToJsonElement(text) as JsonObject

    private val core = parse(
        """
        {"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[
          {"metadata":{},"versions":[{"version":"v1","resources":[
            {"resource":"pods","responseKind":{"group":"","version":"","kind":"Pod"},"scope":"Namespaced",
             "singularResource":"pod","verbs":["create","delete","get","list","patch","update","watch"],
             "shortNames":["po"],"categories":["all"],
             "subresources":[{"subresource":"log","verbs":["get"]},{"subresource":"exec","verbs":["create","get"]}]},
            {"resource":"nodes","responseKind":{"kind":"Node"},"scope":"Cluster","singularResource":"node",
             "verbs":["get","list","watch"],"shortNames":["no"]},
            {"resource":"events","responseKind":{"kind":"Event"},"scope":"Namespaced","singularResource":"event",
             "verbs":["get","list","watch"],"shortNames":["ev"]}
          ]}]}
        ]}
        """.trimIndent(),
    )

    private val groups = parse(
        """
        {"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[
          {"metadata":{"name":"apps"},"versions":[{"version":"v1","resources":[
            {"resource":"deployments","responseKind":{"kind":"Deployment"},"scope":"Namespaced",
             "singularResource":"deployment","verbs":["get","list","patch","watch"],"shortNames":["deploy"],
             "categories":["all"],"subresources":[{"subresource":"scale"},{"subresource":"status"}]}
          ]}]},
          {"metadata":{"name":"events.k8s.io"},"versions":[{"version":"v1","resources":[
            {"resource":"events","responseKind":{"kind":"Event"},"scope":"Namespaced","singularResource":"event",
             "verbs":["get","list","watch"],"shortNames":["ev"]}
          ]}]},
          {"metadata":{"name":"helm.toolkit.fluxcd.io"},"versions":[
            {"version":"v2","resources":[
              {"resource":"helmreleases","responseKind":{"kind":"HelmRelease"},"scope":"Namespaced",
               "singularResource":"helmrelease","verbs":["get","list","patch","watch"],"shortNames":["hr"]}
            ]},
            {"version":"v2beta2","resources":[
              {"resource":"helmreleases","responseKind":{"kind":"HelmRelease"},"scope":"Namespaced","verbs":["get"]}
            ]}
          ]}
        ]}
        """.trimIndent(),
    )

    private val index = DiscoveryIndex.fromAggregated(core, groups)

    @Test
    fun indexesOnlyThePreferredVersionOfEachGroup() {
        assertEquals(6, index.resources.size)
        assertEquals("v2", index.resolve("hr")?.resource?.version)
    }

    @Test
    fun resolvesAllNameForms() {
        val pods = GroupVersionResource("", "v1", "pods")
        assertEquals(pods, index.resolve("po")?.resource)
        assertEquals(pods, index.resolve("pods")?.resource)
        assertEquals(pods, index.resolve("pod")?.resource)
        assertEquals(pods, index.resolve(" Pod ")?.resource)
        assertEquals("deployments", index.resolve("deploy")?.resource?.resource)
        assertEquals("helmreleases", index.resolve("HelmRelease")?.resource?.resource)
        assertNull(index.resolve("nope"))
        assertNull(index.resolve(""))
    }

    @Test
    fun coreGroupWinsAmbiguousNames() {
        assertEquals("", index.resolve("ev")?.resource?.group)
        assertEquals("", index.resolve("events")?.resource?.group)
    }

    @Test
    fun qualifiedNamesSelectTheGroup() {
        assertEquals("events.k8s.io", index.resolve("events.events.k8s.io")?.resource?.group)
        assertEquals("apps", index.resolve("deployments.apps")?.resource?.group)
        assertEquals("apps", index.resolve("deploy.v1.apps")?.resource?.group)
        assertEquals("helm.toolkit.fluxcd.io", index.resolve("hr.helm.toolkit.fluxcd.io")?.resource?.group)
    }

    @Test
    fun exposesScopeVerbsSubresourcesAndCategories() {
        val pods = index.resolve("po")!!
        assertTrue(pods.namespaced)
        assertTrue(pods.supports("delete"))
        assertEquals(setOf("log", "exec"), pods.subresources)
        val nodes = index.resolve("no")!!
        assertFalse(nodes.namespaced)
        assertFalse(nodes.supports("delete"))
        assertEquals(listOf("pods", "deployments"), index.category("all").map { it.resource.resource })
        assertEquals("scale", index.find(GroupVersionResource("apps", "v1", "deployments"))?.subresources?.first())
    }
}
