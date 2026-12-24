package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal fun json(text: String): JsonObject = KubeJson.parseObject(text)

internal object Fixtures {
    val aggregatedCore = json(
        """
        {"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[
          {"metadata":{},"versions":[{"version":"v1","resources":[
            {"resource":"pods","responseKind":{"group":"","version":"","kind":"Pod"},"scope":"Namespaced",
             "singularResource":"pod","verbs":["create","delete","get","list","patch","update","watch"],
             "shortNames":["po"],"categories":["all"],
             "subresources":[{"subresource":"log","responseKind":{"kind":"Pod"},"verbs":["get"]},
                             {"subresource":"exec","verbs":["create","get"]}]},
            {"resource":"nodes","responseKind":{"kind":"Node"},"scope":"Cluster","singularResource":"node",
             "verbs":["get","list","watch"],"shortNames":["no"]},
            {"resource":"events","responseKind":{"kind":"Event"},"scope":"Namespaced","singularResource":"event",
             "verbs":["get","list","watch"],"shortNames":["ev"]},
            {"resource":"..","responseKind":{"kind":"Evil"},"scope":"Namespaced","verbs":["get"]}
          ]}]}
        ]}
        """.trimIndent(),
    )

    val aggregatedGroups = json(
        """
        {"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[
          {"metadata":{"name":"apps"},"versions":[{"version":"v1","resources":[
            {"resource":"deployments","responseKind":{"kind":"Deployment"},"scope":"Namespaced",
             "singularResource":"deployment","verbs":["get","list","patch","watch"],"shortNames":["deploy"],
             "categories":["all"],"subresources":[{"subresource":"scale","responseKind":{"group":"autoscaling","kind":"Scale"},
             "verbs":["get","patch","update"]},{"subresource":"status"}]}
          ]}]},
          {"metadata":{"name":"events.k8s.io"},"versions":[{"version":"v1","resources":[
            {"resource":"events","responseKind":{"kind":"Event"},"scope":"Namespaced","singularResource":"event",
             "verbs":["get","list","watch"],"shortNames":["ev"]}
          ]}]},
          {"metadata":{"name":"example.com"},"versions":[{"version":"v1","resources":[
            {"resource":"po","responseKind":{"kind":"Potato"},"scope":"Namespaced","singularResource":"potato","verbs":["get","list"]},
            {"resource":"pods","responseKind":{"kind":"PodSet"},"scope":"Namespaced","singularResource":"podset",
             "shortNames":["svc"],"verbs":["get","list"]}
          ]}]},
          {"metadata":{"name":"helm.toolkit.fluxcd.io"},"versions":[
            {"version":"v2","resources":[
              {"resource":"helmreleases","responseKind":{"kind":"HelmRelease"},"scope":"Namespaced",
               "singularResource":"helmrelease","verbs":["get","list","patch","watch"],"shortNames":["hr"]}
            ]},
            {"version":"v2beta2","freshness":"Stale","resources":[
              {"resource":"helmreleases","responseKind":{"kind":"HelmRelease"},"scope":"Namespaced","verbs":["get"]}
            ]}
          ]}
        ]}
        """.trimIndent(),
    )

    val legacyVersions = json("""{"kind":"APIVersions","versions":["v1"],"serverAddressByClientCIDRs":[]}""")
    val legacyCoreResources = json(
        """
        {"kind":"APIResourceList","groupVersion":"v1","resources":[
          {"name":"pods","singularName":"pod","namespaced":true,"kind":"Pod","verbs":["get","list","watch"],"shortNames":["po"]},
          {"name":"pods/log","singularName":"","namespaced":true,"kind":"Pod","verbs":["get"]},
          {"name":"pods/exec","singularName":"","namespaced":true,"kind":"PodExecOptions","verbs":["create","get"]},
          {"name":"nodes","singularName":"node","namespaced":false,"kind":"Node","verbs":["get","list"]}
        ]}
        """.trimIndent(),
    )
    val legacyGroups = json(
        """
        {"kind":"APIGroupList","groups":[
          {"name":"apps","versions":[{"groupVersion":"apps/v1","version":"v1"}],
           "preferredVersion":{"groupVersion":"apps/v1","version":"v1"}},
          {"name":"metrics.k8s.io","versions":[{"groupVersion":"metrics.k8s.io/v1beta1","version":"v1beta1"}]},
          {"name":"batch","versions":[{"version":"v1beta1"},{"version":"v1"}],"preferredVersion":{"version":"v1"}}
        ]}
        """.trimIndent(),
    )
    val legacyApps = json(
        """
        {"kind":"APIResourceList","groupVersion":"apps/v1","resources":[
          {"name":"deployments","singularName":"deployment","namespaced":true,"kind":"Deployment",
           "verbs":["get","list"],"shortNames":["deploy"]},
          {"name":"deployments/scale","namespaced":true,"group":"autoscaling","kind":"Scale","verbs":["get","patch"]}
        ]}
        """.trimIndent(),
    )
    val legacyBatchV1 = json(
        """{"kind":"APIResourceList","groupVersion":"batch/v1","resources":[
           {"name":"jobs","singularName":"job","namespaced":true,"kind":"Job","verbs":["get","list"]}]}""",
    )
    val legacyBatchV1beta1 = json(
        """{"kind":"APIResourceList","groupVersion":"batch/v1beta1","resources":[
           {"name":"cronjobs","singularName":"cronjob","namespaced":true,"kind":"CronJob","verbs":["get","list"]}]}""",
    )
}

class DiscoveryIndexTest {
    private val index = DiscoveryIndex.fromAggregated(Fixtures.aggregatedCore, Fixtures.aggregatedGroups)

    @Test
    fun indexesEveryVersionAndMarksThePreferredOne() {
        val versions = index.versionsOf("helm.toolkit.fluxcd.io", "helmreleases")
        assertEquals(listOf("v2", "v2beta2"), versions.map { it.resource.version })
        assertEquals(listOf(true, false), versions.map { it.preferred })
        assertEquals("v2", index.resolve("hr")?.resource?.version)
        assertEquals("v2beta2", index.resolve("hr.v2beta2.helm.toolkit.fluxcd.io")?.resource?.version)
        assertEquals(setOf(GroupVersion("helm.toolkit.fluxcd.io", "v2beta2")), index.staleGroupVersions)
        assertFalse(index.isComplete)
    }

    @Test
    fun rejectsEntriesWithUnsafeNames() {
        assertEquals(1, index.rejectedEntries)
        assertTrue(index.resources.none { it.resource.resource == ".." })
    }

    @Test
    fun resolvesAllNameForms() {
        val pods = GroupVersionResource("", "v1", "pods")
        assertEquals(pods, index.resolve("pods")?.resource)
        assertEquals(pods, index.resolve("pod")?.resource)
        assertEquals(pods, index.resolve(" Pod ")?.resource)
        assertEquals("deployments", index.resolve("deploy")?.resource?.resource)
        assertEquals("helmreleases", index.resolve("HelmRelease")?.resource?.resource)
        assertNull(index.resolve("nope"))
        assertNull(index.resolve(""))
    }

    @Test
    fun fullNamesWinOverShortNamesAndTheCoreGroupWinsTies() {
        // The plural "po" of a CRD comes before the core short name, as in kubectl.
        assertEquals(GroupVersionResource("example.com", "v1", "po"), index.resolve("po")?.resource)
        assertEquals(listOf("example.com", ""), index.resolveAll("po").map { it.resource.group })
        assertEquals("example.com", index.resolve("svc")?.resource?.group)
        // The short names of a CRD take over neither the plural nor the singular of a core resource.
        val greedy = json(
            """{"kind":"APIGroupDiscoveryList","items":[{"metadata":{"name":"example.com"},"versions":[{"version":"v1","resources":[
            {"resource":"traps","responseKind":{"kind":"Trap"},"scope":"Namespaced","singularResource":"trap",
             "shortNames":["pods","pod","nodes"],"verbs":["get","list"]}]}]}]}""",
        )
        val shadowed = DiscoveryIndex.fromAggregated(Fixtures.aggregatedCore, greedy)
        for (name in listOf("pods", "pod", "nodes", "Pod")) assertEquals("", shadowed.resolve(name)?.resource?.group, name)
        assertEquals("example.com", shadowed.resolve("pods.example.com")?.resource?.group)
        // Equal plurals: the core group first, then the server's group order.
        assertEquals(listOf("", "example.com"), index.resolveAll("pods").map { it.resource.group })
        assertEquals(listOf("", "events.k8s.io"), index.resolveAll("ev").map { it.resource.group })
    }

    @Test
    fun qualifiedNamesSelectTheGroup() {
        assertEquals("events.k8s.io", index.resolve("events.events.k8s.io")?.resource?.group)
        assertEquals("apps", index.resolve("deployments.apps")?.resource?.group)
        assertEquals("apps", index.resolve("deploy.v1.apps")?.resource?.group)
        assertEquals("example.com", index.resolve("pods.example.com")?.resource?.group)
    }

    @Test
    fun exposesScopeVerbsSubresourcesAndCategories() {
        val pods = index.resolve("pods")!!
        assertTrue(pods.namespaced)
        assertTrue(pods.supports("delete"))
        assertEquals(setOf("get"), pods.subresource("log")?.verbs)
        assertEquals(setOf("create", "get"), pods.subresource("exec")?.verbs)
        val scale = index.find(GroupVersionResource("apps", "v1", "deployments"))?.subresource("scale")
        assertEquals(ApiSubresource("scale", setOf("get", "patch", "update"), "Scale"), scale)
        val nodes = index.resolve("no")!!
        assertFalse(nodes.namespaced)
        assertFalse(nodes.supports("delete"))
        assertEquals(listOf("pods", "deployments"), index.category("all").map { it.resource.resource })
    }

    @Test
    fun unknownDocumentShapesFailLoudly() {
        assertFailsWith<KubeException.Decode> { DiscoveryDocuments.parse(json("""{"kind":"Something","items":[]}""")) }
        assertFailsWith<KubeException.Decode> { DiscoveryDocuments.parse(json("""{"items":[]}""")) }
        assertFailsWith<KubeException.Decode> { DiscoveryIndex.fromAggregated(Fixtures.legacyGroups) }
        assertFailsWith<KubeException.Decode> { DiscoveryDocuments.parse(json("""{"kind":"APIGroupDiscoveryList"}""")) }
    }

    @Test
    fun parsesLegacyDocuments() {
        assertEquals(DiscoveryDocument.LegacyVersions(listOf("v1")), DiscoveryDocuments.parse(Fixtures.legacyVersions))
        val groups = assertIs<DiscoveryDocument.LegacyGroups>(DiscoveryDocuments.parse(Fixtures.legacyGroups))
        assertEquals(LegacyApiGroup("batch", listOf("v1beta1", "v1"), "v1"), groups.groups[2])
        val core = assertIs<DiscoveryDocument.ResourceList>(DiscoveryDocuments.parse(Fixtures.legacyCoreResources))
        assertEquals(listOf("pods", "nodes"), core.resources.map { it.resource.resource })
        assertEquals(listOf("log", "exec"), core.resources[0].subresources.map { it.name })
        assertEquals("PodExecOptions", core.resources[0].subresource("exec")?.kind)
    }
}

/** A discovery server with scripted documents, ETags and failures. Counts requests per path. */
private class FakeDiscoveryServer(var documents: Map<String, JsonObject>) : DiscoveryFetcher {
    val requests = mutableListOf<Pair<String, String?>>()
    val failures = mutableMapOf<String, KubeException>()
    var generation = 1
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun fetch(path: String, accept: String, etag: String?): DiscoveryFetch {
        requests += path to etag
        gate?.await()
        failures[path]?.let { throw it }
        val document = documents[path] ?: throw KubeException.Api.fromResponse(404, null)
        val current = "\"$path-$generation\""
        if (path == "/api") assertEquals(KubeMediaTypes.AGGREGATED_DISCOVERY, accept)
        return if (etag == current) DiscoveryFetch.NotModified else DiscoveryFetch.Fetched(document, current)
    }
}

class DiscoveryCacheTest {
    private val aggregated = mapOf("/api" to Fixtures.aggregatedCore, "/apis" to Fixtures.aggregatedGroups)

    @Test
    fun loadsOnceAndRevalidatesWithEtags() = runTest {
        val server = FakeDiscoveryServer(aggregated)
        val cache = DefaultDiscoveryCache(server, timeSource = testTimeSource)
        val first = cache.index()
        assertEquals(first, cache.index())
        assertEquals(2, server.requests.size)
        cache.refresh()
        assertEquals(listOf("/api" to "\"/api-1\"", "/apis" to "\"/apis-1\""), server.requests.drop(2))
    }

    @Test
    fun refreshesOnAMissAtMostOncePerInterval() = runTest {
        val emptyGroups = json("""{"kind":"APIGroupDiscoveryList","items":[]}""")
        val server = FakeDiscoveryServer(mapOf("/api" to Fixtures.aggregatedCore, "/apis" to emptyGroups))
        val cache = DefaultDiscoveryCache(server, refreshOnMissInterval = 30.seconds, timeSource = testTimeSource)
        assertNull(cache.resolve("deploy"))
        assertEquals(2, server.requests.size)
        server.documents = aggregated
        server.generation = 2
        assertNull(cache.resolve("deploy"))
        assertEquals(2, server.requests.size)
        testScheduler.advanceTimeBy(31.seconds)
        assertEquals("deployments", cache.resolve("deploy")?.resource?.resource)
        assertEquals(4, server.requests.size)
        assertEquals("pods", cache.resolve("pod")?.resource?.resource)
        assertEquals(4, server.requests.size)
    }

    @Test
    fun fallsBackToLegacyDiscoveryAndRecordsFailedGroups() = runTest {
        val server = FakeDiscoveryServer(
            mapOf(
                "/api" to Fixtures.legacyVersions,
                "/api/v1" to Fixtures.legacyCoreResources,
                "/apis" to Fixtures.legacyGroups,
                "/apis/apps/v1" to Fixtures.legacyApps,
                "/apis/batch/v1" to Fixtures.legacyBatchV1,
                "/apis/batch/v1beta1" to Fixtures.legacyBatchV1beta1,
            ),
        )
        server.failures["/apis/metrics.k8s.io/v1beta1"] = KubeException.Api.fromResponse(503, null)
        val index = DefaultDiscoveryCache(server, timeSource = testTimeSource).index()
        assertEquals("deployments", index.resolve("deploy")?.resource?.resource)
        assertEquals(setOf("scale"), index.resolve("deploy")?.subresources?.map { it.name }?.toSet())
        assertEquals("v1", index.resolve("jobs")?.resource?.version)
        assertTrue(index.resolve("jobs")!!.preferred)
        assertFalse(index.resolve("cronjobs.v1beta1.batch")!!.preferred)
        assertEquals(setOf(GroupVersion("metrics.k8s.io", "v1beta1")), index.failedGroupVersions.keys)
        assertFalse(index.isComplete)
    }

    private fun legacy(vararg groups: Pair<String, JsonObject>) =
        mapOf("/api" to Fixtures.legacyVersions, "/api/v1" to Fixtures.legacyCoreResources) + groups

    @Test
    fun aServerThatIsGoneFailsALegacyLoadAndKeepsTheIndexBefore() = runTest {
        val server = FakeDiscoveryServer(
            legacy("/apis" to Fixtures.legacyGroups, "/apis/apps/v1" to Fixtures.legacyApps),
        )
        val cache = DefaultDiscoveryCache(server, timeSource = testTimeSource)
        val before = cache.index()
        for (failure in listOf(
            TransportFailure.Unreachable,
            TransportFailure.ConnectionLost,
            TransportFailure.Timeout(TimeoutPhase.CONNECT),
        )) {
            server.failures["/apis/apps/v1"] = KubeException.Transport(failure)
            assertEquals(failure, assertFailsWith<KubeException.Transport> { cache.refresh() }.failure)
            assertEquals(before, cache.index())
        }
        // An extension that hangs is one group's failure.
        server.failures["/apis/apps/v1"] = KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.READ))
        assertTrue(GroupVersion("apps", "v1") in cache.refresh().failedGroupVersions)
    }

    @Test
    fun aLegacyLoadIsCappedAndForgetsTheGroupsThatAreGone() = runTest {
        fun groups(count: Int) = json(
            """{"kind":"APIGroupList","groups":[""" +
                (1..count).joinToString(",") { """{"name":"g$it.example","versions":[{"version":"v1"}]}""" } + "]}",
        )
        val server = FakeDiscoveryServer(legacy("/apis" to groups(5_000)))
        val index = DefaultDiscoveryCache(server, timeSource = testTimeSource).index()
        assertEquals(1_002, server.requests.size, "/api, /apis and 1,000 group versions")
        assertTrue(index.failedGroupVersions.getValue(GroupVersion("g1000.example", "v1")).startsWith("not read"))
        assertEquals(1_000, index.failedGroupVersions.size)

        val changing = FakeDiscoveryServer(legacy("/apis" to Fixtures.legacyGroups, "/apis/apps/v1" to Fixtures.legacyApps))
        val cache = DefaultDiscoveryCache(changing, timeSource = testTimeSource)
        cache.index()
        changing.documents = legacy("/apis" to groups(1))
        changing.generation = 2
        cache.refresh()
        changing.documents = legacy("/apis" to Fixtures.legacyGroups, "/apis/apps/v1" to Fixtures.legacyApps)
        changing.generation = 3
        changing.requests.clear()
        cache.refresh()
        assertEquals(null, changing.requests.single { it.first == "/apis/apps/v1" }.second, "no ETag of a document that was dropped")
        assertEquals("\"/api/v1-2\"", changing.requests.single { it.first == "/api/v1" }.second)
    }

    @Test
    fun waitingCallersShareAFailedLoad() = runTest {
        val server = FakeDiscoveryServer(aggregated)
        server.failures["/api"] = KubeException.Transport(TransportFailure.Unreachable)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        val cache = DefaultDiscoveryCache(server, timeSource = testTimeSource)
        val callers = List(5) { async { runCatching { cache.index() } } }
        testScheduler.runCurrent()
        gate.complete(Unit)
        assertTrue(callers.awaitAll().all { it.exceptionOrNull() is KubeException.Transport })
        assertEquals(1, server.requests.size)
        server.failures.clear()
        assertTrue(cache.index().resources.isNotEmpty(), "the failure is not kept")
    }

    @Test
    fun aCancelledLoadIsNoFailureOfTheCallersThatWait() = runTest {
        val server = FakeDiscoveryServer(aggregated)
        val gate = CompletableDeferred<Unit>().also { server.gate = it }
        val cache = DefaultDiscoveryCache(server, timeSource = testTimeSource)
        val first = launch { cache.index() }
        testScheduler.runCurrent()
        val second = async { cache.index() }
        testScheduler.runCurrent()
        first.cancel()
        gate.complete(Unit)
        assertTrue(second.await().resources.isNotEmpty())
    }

    @Test
    fun anETagThatNoHeaderCarriesIsNotSentBack() = runTest {
        val etags = ArrayList<String?>()
        val cache = DefaultDiscoveryCache({ path, _, etag ->
            etags += etag
            DiscoveryFetch.Fetched(aggregated.getValue(path), "\"a\u0001\u00e9\"")
        })
        cache.index()
        cache.refresh()
        assertEquals(List<String?>(4) { null }, etags)
    }

    @Test
    fun unauthenticatedFailsTheWholeLoad() = runTest {
        val server = FakeDiscoveryServer(aggregated)
        server.failures["/api"] = KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED)
        assertFailsWith<KubeException.Unauthenticated> { DefaultDiscoveryCache(server, timeSource = testTimeSource).index() }
    }
}
