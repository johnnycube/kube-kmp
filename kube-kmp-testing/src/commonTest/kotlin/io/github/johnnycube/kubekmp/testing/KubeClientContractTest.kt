package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LogLine
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.LogUnavailableReason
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
import io.github.johnnycube.kubekmp.client.logUnavailableReason
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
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
import kotlin.time.Instant

private val podsGvr = GroupVersionResource("", "v1", "pods")
private val pods = ResourceRef(podsGvr, namespaced = true)
private val widgetsGvr = GroupVersionResource("example.com", "v1alpha1", "widgets")
private val widgets = ResourceRef(widgetsGvr, namespaced = false)
private val web = pods.obj("web-1", "shop")
private val t0 = Instant.parse("2026-12-05T19:37:29.681598799Z")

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
        val created = client.writer().create(pods.inNamespace("shop"), pod("a"))
        assertEquals("a", created.name)
        assertTrue(created.uid != null)
        assertEquals(created.uid, client.get(pods.obj("a", "shop")).uid)
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().create(pods.inNamespace("shop"), pod("a")) }.isAlreadyExists)

        val patched = client.writer().patch(pods.obj("a", "shop"), Patch.Merge("""{"metadata":{"labels":{"x":"y"}}}"""))
        assertEquals(mapOf("x" to "y"), patched.labels)
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().update(pods.obj("a", "shop"), created) }.isConflict)
        // An update that changes nothing is not a write: the resource version stays.
        assertEquals(patched.resourceVersion, client.writer().update(pods.obj("a", "shop"), patched).resourceVersion)
        val relabelled = KubeObject.parse(patched.raw.toString().replace(""""x":"y"""", """"x":"z""""))
        assertTrue(client.writer().update(pods.obj("a", "shop"), relabelled).resourceVersion != patched.resourceVersion)

        // The answer to the delete of a pod is the pod. This one was never on a node, so it has no grace period to
        // wait for and is gone; WriteContract has the pod that waits.
        val deleted = assertIs<DeleteResult.Object>(client.writer().delete(pods.obj("a", "shop")))
        assertTrue(deleted.obj.isTerminating)
        assertFalse(deleted.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(pods.obj("a", "shop")) }.isNotFound)
    }

    @Test
    fun dryRunWritesChangeNothing() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("a"))
        val client = connect(backing)
        val before = client.get(pods.obj("a", "shop"))
        client.writer().update(pods.obj("a", "shop"), pod("a", labels = """{"dry":"run"}"""), UpdateOptions(WriteOptions(dryRun = true)))
        assertEquals(before.resourceVersion, client.get(pods.obj("a", "shop")).resourceVersion)
    }

    @Test
    fun deleteHonoursPreconditionsAndFinalizers() = runTest {
        val backing = FakeKubeClient()
        backing.put(podsGvr, pod("held", extra = ""","finalizers":["x/y"]"""))
        val client = connect(backing)
        val conflict = assertFailsWith<KubeException.Api> {
            client.writer().delete(pods.obj("held", "shop"), DeleteOptions(preconditions = Preconditions(uid = "other")))
        }
        assertEquals(409, conflict.code)
        val pending = assertIs<DeleteResult.Object>(client.writer().delete(pods.obj("held", "shop")))
        assertTrue(pending.stillExists)
        assertTrue(client.get(pods.obj("held", "shop")).isTerminating)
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
        val selected = ListOptions(labelSelector = "tmp=1", limit = null)
        val gone = client.writer().deleteCollection(pods.inNamespace("shop"), selected, DeleteOptions(gracePeriodSeconds = 0))
        assertEquals(listOf("a"), assertIs<DeleteCollectionResult.Objects>(gone).items.map { it.name })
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

        val created = backing.writer().create(pods.inNamespace("shop"), pod("c"))
        first.send(WatchEvent.Added(created))
        runCurrent()
        assertEquals(listOf("a", "b", "c"), snapshots.last().items.map { it.name })

        backing.writer().delete(pods.obj("a", "shop"), DeleteOptions(gracePeriodSeconds = 0))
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
    fun logsServeTheirLinesWithTailAndTimestamps() = runTest {
        val backing = FakeKubeClient()
        val lines = listOf(LogLine("one", t0), LogLine("", t0 + 1.seconds), LogLine("  grüße 🚀", t0 + 2.seconds))
        backing.setLogs(web, lines)
        val client = connect(backing)
        assertEquals(lines.drop(1), client.logs(web, LogOptions(container = "nginx", tailLines = 2, timestamps = true)).toList())
        assertEquals(listOf(LogLine("one"), LogLine(""), LogLine("  grüße 🚀")), client.logs(web).toList())
        val call = backing.calls.first { it.verb == Verb.LOGS }
        assertEquals("/api/v1/namespaces/shop/pods/web-1/log?container=nginx&tailLines=2&timestamps=true", call.path)
        assertEquals(LogOptions(container = "nginx", tailLines = 2, timestamps = true), call.options)
    }

    @Test
    fun aFollowedLogDeliversLinesUntilTheServerEndsIt() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val received = mutableListOf<LogLine>()
        val job = launch { client.logs(web, LogOptions(container = "nginx", follow = true, timestamps = true)).collect { received += it } }
        val stream = backing.awaitLogStream()
        assertEquals(web, stream.pod)
        assertEquals(LogOptions(container = "nginx", follow = true, timestamps = true), stream.options)
        stream.send(LogLine("started", t0))
        stream.send("without timestamp")
        runCurrent()
        assertEquals(listOf(LogLine("started", t0), LogLine("without timestamp")), received)
        // The container stopped: the server ends the stream and the flow completes; reconnecting is the caller's call.
        stream.close()
        job.join()
        assertFalse(job.isCancelled)
        assertFalse(stream.isActive)
    }

    @Test
    fun logErrorsTellWhyThereIsNoLog() = runTest {
        val backing = FakeKubeClient()
        backing.failLogs(web, FakeLogErrors.containerNotStarted("web-1", "nginx"), container = "nginx")
        backing.failLogs(web, FakeLogErrors.noPreviousContainer("web-1", "nginx"), container = "nginx", previous = true)
        backing.failLogs(pods.obj("gone", "shop"), FakeLogErrors.podNotFound("gone"))
        backing.failNext(Verb.LOGS, KubeException.Api(KubeStatus(code = 403, reason = "Forbidden", message = "cannot get pods/log")))
        val client = connect(backing)
        assertTrue(assertFailsWith<KubeException.Api> { client.logs(web).toList() }.isForbidden)
        val waiting = assertFailsWith<KubeException.Api> { client.logs(web, LogOptions(container = "nginx")).toList() }
        assertEquals(400, waiting.code)
        assertEquals(LogUnavailableReason.CONTAINER_NOT_STARTED, waiting.logUnavailableReason)
        val previous = assertFailsWith<KubeException.Api> { client.logs(web, LogOptions(container = "nginx", previous = true)).toList() }
        assertEquals(LogUnavailableReason.NO_PREVIOUS_CONTAINER, previous.logUnavailableReason)
        assertTrue(assertFailsWith<KubeException.Api> { client.logs(pods.obj("gone", "shop")).toList() }.isNotFound)
        assertFailsWith<InvalidPathException> { client.logs(widgets.obj("w1")) }
    }

    @Test
    fun thePreviousLogDuringACrashLoopBackOffIsNotRetrievable() = runTest {
        val backing = FakeKubeClient()
        backing.failLogs(web, FakeLogErrors.logNotRetrievable(), container = "app", previous = true)
        val client = connect(backing)
        val error = assertFailsWith<KubeException.Api> { client.logs(web, LogOptions(container = "app", previous = true)).toList() }
        assertEquals(400, error.code)
        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, error.logUnavailableReason)
    }

    @Test
    fun aFollowedLogThatIsOnlyTheKubeletsErrorFails() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        var failure: Throwable? = null
        val job = launch {
            try {
                client.logs(web, LogOptions(follow = true)).collect { }
            } catch (e: KubeException) {
                failure = e
            }
        }
        backing.awaitLogStream().fail(FakeLogErrors.logNotRetrievable("containerd://5b1f"))
        job.join()
        val error = assertIs<KubeException.Api>(failure)
        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, error.logUnavailableReason)
        assertEquals("unable to retrieve container logs for containerd://5b1f", error.status.message)
    }

    @Test
    fun theKubeletsErrorTextAfterLinesIsALine() = runTest {
        // The kubelet sends its error only as the whole answer; after lines the client reads the text as a line.
        val backing = FakeKubeClient()
        val client = connect(backing)
        val received = mutableListOf<LogLine>()
        val job = launch { client.logs(web, LogOptions(follow = true)).collect { received += it } }
        val stream = backing.awaitLogStream()
        stream.send(LogLine("before", t0))
        runCurrent()
        stream.fail(FakeLogErrors.logNotRetrievable("containerd://5b1f"))
        job.join()
        assertFalse(job.isCancelled)
        assertEquals(listOf(LogLine("before"), LogLine("unable to retrieve container logs for containerd://5b1f")), received)
    }

    @Test
    fun aBrokenLogStreamFailsAfterTheLinesBeforeIt() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val received = mutableListOf<LogLine>()
        var failure: Throwable? = null
        val job = launch {
            try {
                client.logs(web, LogOptions(follow = true)).collect { received += it }
            } catch (e: KubeException) {
                failure = e
            }
        }
        val stream = backing.awaitLogStream()
        stream.send("before")
        runCurrent()
        stream.fail(KubeException.Transport(TransportFailure.ConnectionLost))
        job.join()
        assertEquals(listOf(LogLine("before")), received)
        assertEquals(TransportFailure.ConnectionLost, assertIs<KubeException.Transport>(failure).failure)
    }

    @Test
    fun stoppingTheCollectorEndsTheLogStreamOnTheServer() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val first = async { client.logs(web, LogOptions(follow = true)).first() }
        val stream = backing.awaitLogStream()
        stream.send("a")
        assertEquals("a", first.await().text)
        // Like an API server, the HTTP side notices the closed connection at its next write.
        stream.send("b")
        runCurrent()
        assertFalse(stream.isActive)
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
        assertFalse(assertFailsWith<KubeClientClosedException> { client.serverVersion() }.maybeSent, "nothing was sent")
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
