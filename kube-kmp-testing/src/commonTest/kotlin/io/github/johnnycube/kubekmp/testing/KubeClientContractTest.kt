package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.InformerSnapshot
import io.github.johnnycube.kubekmp.client.informer.InformerState
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.informer.tableInformer
import io.github.johnnycube.kubekmp.client.listAll
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val podsGvr = GroupVersionResource("", "v1", "pods")
private val pods = ResourceRef(podsGvr, namespaced = true)
private val widgetsGvr = GroupVersionResource("example.com", "v1alpha1", "widgets")
private val widgets = ResourceRef(widgetsGvr, namespaced = false)

private fun pod(name: String, namespace: String = "shop", labels: String = "{}", extra: String = ""): KubeObject =
    KubeObject.parse("""{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"$namespace","labels":$labels$extra}}""")

/**
 * The scenarios every [KubeClient] must pass, run once against [FakeKubeClient] directly and once against
 * `KtorKubeClient` talking HTTP to a [FakeApiServer] backed by a [FakeKubeClient]. The test always seeds, scripts
 * and drives watches through the backing fake; only the client under test differs.
 */
abstract class KubeClientContract {
    /** The client under test for [backing]. */
    internal abstract fun TestScope.connect(backing: FakeKubeClient): KubeClient

    private val informerOptions = InformerOptions(backoff = Backoff(initial = 1.seconds, max = 4.seconds, jitter = 0.0))

    @Test
    fun crudRoundTrip() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val created = client.create(pods.inNamespace("shop"), pod("a"))
        assertEquals("a", created.name)
        assertTrue(created.uid != null)
        assertEquals(created.uid, client.get(pods.obj("a", "shop")).uid)
        assertTrue(assertFailsWith<KubeException.Api> { client.create(pods.inNamespace("shop"), pod("a")) }.isAlreadyExists)

        val patched = client.patch(pods.obj("a", "shop"), Patch.Merge("""{"metadata":{"labels":{"x":"y"}}}"""))
        assertEquals(mapOf("x" to "y"), patched.labels)
        assertTrue(assertFailsWith<KubeException.Api> { client.update(pods.obj("a", "shop"), created) }.isConflict)
        val updated = client.update(pods.obj("a", "shop"), patched)
        assertTrue(updated.resourceVersion != patched.resourceVersion)

        assertIs<DeleteResult.Deleted>(client.delete(pods.obj("a", "shop")))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(pods.obj("a", "shop")) }.isNotFound)
    }

    @Test
    fun dryRunWritesChangeNothing() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"))
        val client = connect(backing)
        val before = client.get(pods.obj("a", "shop"))
        client.update(pods.obj("a", "shop"), pod("a", labels = """{"dry":"run"}"""), UpdateOptions(WriteOptions(dryRun = true)))
        assertEquals(before.resourceVersion, client.get(pods.obj("a", "shop")).resourceVersion)
    }

    @Test
    fun deleteHonoursPreconditionsAndFinalizers() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("held", extra = ""","finalizers":["x/y"]"""))
        val client = connect(backing)
        val conflict = assertFailsWith<KubeException.Api> {
            client.delete(pods.obj("held", "shop"), DeleteOptions(preconditions = Preconditions(uid = "other")))
        }
        assertEquals(409, conflict.code)
        val pending = assertIs<DeleteResult.Pending>(client.delete(pods.obj("held", "shop")))
        assertTrue(pending.obj.isTerminating)
    }

    @Test
    fun listsPageFilterAndCoverClusterScopedCustomResources() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a", labels = """{"app":"x"}"""), pod("b", labels = """{"app":"y"}"""), pod("c", namespace = "other"))
        backing.put(widgetsGvr, KubeObject.parse("""{"apiVersion":"example.com/v1alpha1","kind":"Widget","metadata":{"name":"w1"}}"""))
        val client = connect(backing)
        val page = client.list(pods.allNamespaces(), ListOptions(limit = 2))
        assertEquals(listOf("a", "b"), page.items.map { it.name })
        assertEquals(1L, page.remainingItemCount)
        assertTrue(page.continueToken != null)
        assertEquals(listOf("a", "b", "c"), client.listAll(pods.allNamespaces(), ListOptions(limit = 1)).items.map { it.name })
        assertEquals(listOf("a"), client.list(pods.inNamespace("shop"), ListOptions(labelSelector = "app=x")).items.map { it.name })
        assertEquals(listOf("w1"), client.list(widgets.clusterWide()).items.map { it.name })
        assertEquals("/api/v1/pods?limit=2", backing.calls.first().path)
        assertEquals("/apis/example.com/v1alpha1/widgets?limit=500", backing.calls.last().path)
    }

    @Test
    fun deleteCollectionRemovesTheSelection() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a", labels = """{"tmp":"1"}"""), pod("b"))
        val client = connect(backing)
        client.deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "tmp=1", limit = null))
        assertEquals(listOf("b"), backing.objects(podsGvr).map { it.name })
    }

    @Test
    fun listTableUsesTheServerTableOrSynthesizesOne() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"), pod("c", namespace = "other"))
        val columns = listOf(TableColumn("Name", "string", "name"), TableColumn("Status", "string"))
        val row = TableRow(listOf(JsonPrimitive("a"), JsonPrimitive("Running")), pod("a"))
        backing.setTable(pods.inNamespace("shop"), KubeTable(columns, listOf(row)))
        val client = connect(backing)
        val served = client.listTable(pods.inNamespace("shop"))
        assertTrue(served.serverRendered)
        assertEquals(columns, served.columns)
        assertEquals(JsonPrimitive("Running"), served.rows.single().cells[1])
        val synthesized = client.listTable(pods.inNamespace("other"))
        assertFalse(synthesized.serverRendered)
        assertEquals(JsonPrimitive("c"), synthesized.rows.single().cells.first())
    }

    @Test
    fun watchesDeliverEventsAndFailOnAnErrorFrame() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val received = mutableListOf<WatchEvent<KubeObject>>()
        var failure: Throwable? = null
        val job = launch {
            try {
                client.watch(pods.inNamespace("shop"), WatchOptions(resourceVersion = "3")).collect { received += it }
            } catch (e: KubeException) {
                failure = e
            }
        }
        val watch = backing.awaitWatch()
        assertEquals("3", watch.options.resourceVersion)
        watch.send(WatchEvent.Added(pod("a", extra = ""","resourceVersion":"4"""")))
        watch.send(WatchEvent.Bookmark("7"))
        watch.sendError(KubeStatus(code = 410, reason = "Expired", message = "too old"))
        job.join()
        assertEquals(listOf("a"), received.filterIsInstance<WatchEvent.Added<KubeObject>>().map { it.obj.name })
        assertEquals("7", received.filterIsInstance<WatchEvent.Bookmark>().single().resourceVersion)
        assertTrue((failure as KubeException.Api).isGone)
    }

    @Test
    fun aWatchEndsNormallyWhenTheServerClosesIt() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val job = launch { client.watch(pods.allNamespaces()).collect { } }
        backing.awaitWatch().close()
        job.join()
        assertFalse(job.isCancelled)
    }

    @Test
    fun stoppingTheCollectorEndsTheWatchOnTheServer() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val first = async { client.watch(pods.allNamespaces()).first() }
        val watch = backing.awaitWatch()
        watch.send(WatchEvent.Added(pod("a")))
        assertEquals("a", (first.await() as WatchEvent.Added).obj.name)
        // Like an API server, the HTTP side notices the closed connection at its next write.
        watch.send(WatchEvent.Added(pod("b")))
        runCurrent()
        assertFalse(watch.isActive)
    }

    @Test
    fun theInformerListsWatchesAndRelistsAfterGone() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"), pod("b"))
        val client = connect(backing)
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { client.informer(pods.inNamespace("shop"), informerOptions, Random(3)).snapshots.collect { snapshots += it } }
        val first = backing.awaitWatch()
        assertEquals("2", first.options.resourceVersion)
        runCurrent()
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })

        val created = backing.create(pods.inNamespace("shop"), pod("c"))
        first.send(WatchEvent.Added(created))
        runCurrent()
        assertEquals(listOf("a", "b", "c"), snapshots.last().items.map { it.name })

        backing.delete(pods.obj("a", "shop"))
        first.sendError(KubeStatus(code = 410, reason = "Expired"))
        val second = backing.awaitWatch()
        runCurrent()
        assertEquals(listOf("b", "c"), snapshots.last().items.map { it.name })
        assertEquals(backing.resourceVersion, second.options.resourceVersion)
        assertEquals(InformerState.Synced, snapshots.last().state)
        assertEquals(2, backing.calls.count { it.verb == Verb.LIST })
        job.cancel()
    }

    @Test
    fun theTableInformerCarriesColumns() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"))
        val client = connect(backing)
        val snapshots = mutableListOf<InformerSnapshot<TableRow>>()
        val informer = client.tableInformer(pods.inNamespace("shop"), informerOptions, Random(3))
        val job = launch { informer.snapshots.collect { snapshots += it } }
        val watch = backing.awaitTableWatch()
        assertTrue(backing.calls.first { it.verb == Verb.LIST_TABLE }.path.contains("includeObject=Object"))
        val columns = listOf(TableColumn("Name", "string", "name"), TableColumn("Status", "string"))
        val row = TableRow(listOf(JsonPrimitive("b"), JsonPrimitive("Running")), pod("b", extra = ""","resourceVersion":"9","uid":"u-b""""))
        watch.send(TableWatchEvent(columns, WatchEvent.Added(row)))
        runCurrent()
        assertEquals(columns, snapshots.last().columns)
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.obj?.name })
        job.cancel()
    }

    @Test
    fun scriptedApiFailuresReachTheCaller() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"))
        backing.failNext(Verb.GET, KubeException.Api(KubeStatus(code = 403, reason = "Forbidden", message = "rbac says no")))
        val client = connect(backing)
        val error = assertFailsWith<KubeException.Api> { client.get(pods.obj("a", "shop")) }
        assertTrue(error.isForbidden)
        assertEquals("rbac says no", error.status.message)
        assertEquals("a", client.get(pods.obj("a", "shop")).name)
    }

    @Test
    fun rawGetsVersionAndClose() = runTest {
        val backing = FakeKubeClient()
        backing.setRaw("/openapi/v3", RawResponse(200, "application/json", """{"paths":{}}""".encodeToByteArray()))
        val client = connect(backing)
        assertEquals("""{"paths":{}}""", client.getRaw(RawGet.of(listOf("openapi", "v3"))).text())
        assertTrue(assertFailsWith<KubeException.Api> { client.getRaw(RawGet.of(listOf("openapi", "v2"))) }.isNotFound)
        assertEquals("31", client.serverVersion().minor)
        client.close()
        assertFailsWith<IllegalStateException> { client.serverVersion() }
    }
}

/** The contract against the fake itself. */
class FakeKubeClientContractTest : KubeClientContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient = backing
}

/** The contract against the Ktor client over HTTP, with the fake as the API server. */
class KtorKubeClientContractTest : KubeClientContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient {
        val server = FakeApiServer(backing, this, namespacedResources = setOf("pods"))
        val connection = ClusterConnection(
            ServerEndpoint.parse("https://kube.example"),
            TlsConfig(),
            StaticTokenCredentialSource(Secret("token")),
        )
        return KtorKubeClient(connection, server.engine, KubeClientConfig(), Random(1))
    }
}
