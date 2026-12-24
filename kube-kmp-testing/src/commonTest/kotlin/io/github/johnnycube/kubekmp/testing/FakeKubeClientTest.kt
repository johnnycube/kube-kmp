package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientImplementation
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.ServiceProxyFailure
import io.github.johnnycube.kubekmp.client.ServiceProxyGet
import io.github.johnnycube.kubekmp.client.WatchOpenListener
import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.InformerSnapshot
import io.github.johnnycube.kubekmp.client.informer.InformerState
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.informer.tableInformer
import io.github.johnnycube.kubekmp.client.listAll
import io.github.johnnycube.kubekmp.client.serviceProxyFailure
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val podsGvr = GroupVersionResource("", "v1", "pods")
private val pods = ResourceRef(podsGvr, namespaced = true)

private fun pod(name: String, namespace: String = "shop", labels: String = "{}", extra: String = ""): KubeObject =
    KubeObject.parse("""{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"$namespace","labels":$labels$extra}}""")

class FakeKubeClientTest {
    @Test
    fun crudRoundTripWithResourceVersionsAndConflicts() = runTest {
        val client = FakeKubeClient()
        val created = client.writer().create(pods.inNamespace("shop"), pod("a"))
        assertEquals("1", created.resourceVersion)
        assertTrue(created.uid != null)
        assertEquals("a", client.get(pods.obj("a", "shop")).name)
        assertFailsWith<KubeException.Api> {
            client.writer().create(pods.inNamespace("shop"), pod("a"))
        }.also { assertTrue(it.isAlreadyExists) }
        val patched = client.writer().patch(pods.obj("a", "shop"), Patch.Merge("""{"metadata":{"labels":{"x":"y"}}}"""))
        assertEquals(mapOf("x" to "y"), patched.labels)
        assertEquals(created.uid, patched.uid)
        val stale = assertFailsWith<KubeException.Api> { client.writer().update(pods.obj("a", "shop"), created) }
        assertTrue(stale.isConflict)
        client.writer().update(pods.obj("a", "shop"), patched)
        assertIs<DeleteResult.Object>(client.writer().delete(pods.obj("a", "shop"), DeleteOptions(gracePeriodSeconds = 0)))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(pods.obj("a", "shop")) }.isNotFound)
    }

    /** The name of `defaultFieldManager` is not only sent: the fields belong to it, and a conflict names it. */
    @Test
    fun aWriteWithoutAFieldManagerIsOwnedByTheClientsDefault() = runTest {
        fun managers(obj: KubeObject): List<String?> =
            obj.arrayAt("metadata", "managedFields").orEmpty().map { it.jsonObject["manager"]?.jsonPrimitive?.content }

        val client = FakeKubeClient(defaultFieldManager = "app")
        val target = pods.obj("a", "shop")
        val created = client.writer().create(pods.inNamespace("shop"), pod("a", labels = """{"x":"1"}"""))
        assertEquals(listOf<String?>("app"), managers(created))
        val updated = client.writer().update(target, pod("a", labels = """{"x":"2"}"""))
        assertEquals(listOf<String?>("app"), managers(updated))
        val conflict = assertFailsWith<KubeException.Api> {
            client.writer().patch(target, Patch.Apply(pod("a", labels = """{"x":"3"}""").raw.toString(), "other"))
        }
        assertEquals(listOf<String?>("app"), conflict.fieldManagerConflicts.map { it.manager })
    }

    @Test
    fun aRecordedCallDoesNotPrintItsBody() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"))
        client.writer().patch(pods.obj("a", "shop"), Patch.Merge("""{"metadata":{"annotations":{"token":"hunter2"}}}"""))
        val call = client.calls.single()
        assertTrue("hunter2" in call.body.orEmpty())
        assertFalse("hunter2" in call.toString(), call.toString())
        assertFalse("hunter2" in client.calls.toString())
        assertTrue("PATCH" in call.toString() && "/api/v1/namespaces/shop/pods/a" in call.toString(), call.toString())
    }

    @Test
    fun whichResourcesAnswerADeleteWithTheObjectCanBeSet() = runTest {
        val client = FakeKubeClient()
        val widgets = GroupVersionResource("example.com", "v1", "widgets")
        val widget = ResourceRef(widgets, namespaced = true).obj("w", "shop")
        fun seed() = client.put(
            widgets,
            KubeObject.parse("""{"apiVersion":"example.com/v1","kind":"Widget","metadata":{"name":"w","namespace":"shop"}}"""),
        )
        seed()
        assertIs<DeleteResult.Deleted>(client.writer().delete(widget))
        client.setDeleteAnswersWithObject(widgets, true)
        seed()
        val answer = assertIs<DeleteResult.Object>(client.writer().delete(widget))
        assertEquals("w", answer.obj.name)
        assertTrue(client.objects(widgets).isEmpty())
        client.setDeleteAnswersWithObject(podsGvr, false)
        client.put(podsGvr, pod("a"))
        assertIs<DeleteResult.Deleted>(client.writer().delete(pods.obj("a", "shop")))
    }

    @Test
    fun aTerminatingObjectGoesOnlyWhenWhatHoldsItIsGone() = runTest {
        val client = FakeKubeClient()
        val bound = ""","spec":{"nodeName":"node-1"}"""
        client.put(podsGvr, KubeObject.parse(pod("graceful").raw.toString().dropLast(1) + bound + "}"))
        client.put(podsGvr, pod("held", extra = ""","finalizers":["x/y","x/z"]"""), pod("unbound"))
        // A pod on a node waits for its grace period. No write ends that: only a delete without one does.
        val graceful = pods.obj("graceful", "shop")
        assertTrue(assertIs<DeleteResult.Object>(client.writer().delete(graceful)).stillExists)
        client.writer().patch(graceful, Patch.Merge("""{"metadata":{"labels":{"seen":"1"}}}"""))
        assertEquals(30L, client.get(graceful).long("metadata", "deletionGracePeriodSeconds"))
        assertFalse(assertIs<DeleteResult.Object>(client.writer().delete(graceful, DeleteOptions(gracePeriodSeconds = 0))).stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(graceful) }.isNotFound)
        // A pod no node took has no grace period to wait for.
        val unbound = pods.obj("unbound", "shop")
        assertFalse(assertIs<DeleteResult.Object>(client.writer().delete(unbound, DeleteOptions(gracePeriodSeconds = 20))).stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(unbound) }.isNotFound)
        // An object with finalizers goes with the write that removes the last of them, not with any other.
        val held = pods.obj("held", "shop")
        assertTrue(assertIs<DeleteResult.Object>(client.writer().delete(held)).stillExists)
        client.writer().patch(held, Patch.Merge("""{"metadata":{"labels":{"seen":"1"}}}"""))
        client.writer().patch(held, Patch.Merge("""{"metadata":{"finalizers":["x/z"]}}"""))
        assertEquals(listOf("x/z"), client.get(held).finalizers)
        client.writer().patch(held, Patch.Merge("""{"metadata":{"finalizers":null}}"""))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(held) }.isNotFound)
    }

    @Test
    fun aNamespaceWithoutContentsIsGoneAtOnceAndOneWithContentsWhenTheLastIsDeleted() = runTest {
        val client = FakeKubeClient()
        val namespacesGvr = GroupVersionResource("", "v1", "namespaces")
        val namespaces = ResourceRef(namespacesGvr, namespaced = false)
        fun namespace(name: String) = KubeObject.parse("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$name"}}""")
        client.put(namespacesGvr, namespace("empty"), namespace("shop"))
        client.put(podsGvr, pod("a"), pod("b"))
        // The answer is the terminating namespace in both cases; an empty one is gone with it, as a server's is seconds later.
        val empty = assertIs<DeleteResult.Object>(client.writer().delete(namespaces.obj("empty")))
        assertTrue(empty.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(namespaces.obj("empty")) }.isNotFound)
        // There is no namespace controller: the contents stay until the test deletes them, and the namespace with them.
        assertTrue(assertIs<DeleteResult.Object>(client.writer().delete(namespaces.obj("shop"))).stillExists)
        assertEquals(2, client.objects(podsGvr).size)
        client.writer().delete(pods.obj("a", "shop"))
        assertEquals("Terminating", client.get(namespaces.obj("shop")).string("status", "phase"))
        client.writer().deleteCollection(pods.inNamespace("shop"), ListOptions(), everything = true)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(namespaces.obj("shop")) }.isNotFound)
        // A namespace nobody stored is none the fake knows: writes into it are not refused.
        client.writer().create(pods.inNamespace("shop"), pod("c"))
    }

    @Test
    fun deleteHonoursPreconditionsAndFinalizers() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("held", extra = ""","finalizers":["x/y"]"""))
        assertFailsWith<KubeException.Api> {
            client.writer().delete(pods.obj("held", "shop"), DeleteOptions(preconditions = Preconditions(uid = "other")))
        }
        val pending = assertIs<DeleteResult.Object>(client.writer().delete(pods.obj("held", "shop")))
        assertTrue(pending.stillExists)
    }

    @Test
    fun listsPageAndFilterBySelector() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a", labels = """{"app":"x"}"""), pod("b", labels = """{"app":"y"}"""), pod("c", namespace = "other"))
        val page = client.list(pods.allNamespaces(), ListOptions(limit = 2))
        assertEquals(listOf("a", "b"), page.items.map { it.name })
        assertEquals(1L, page.remainingItemCount)
        assertEquals(listOf("a", "b", "c"), client.listAll(pods.allNamespaces(), ListOptions(limit = 1)).items.map { it.name })
        assertEquals(listOf("a"), client.list(pods.inNamespace("shop"), ListOptions(labelSelector = "app=x")).items.map { it.name })
        assertEquals(listOf("b"), client.list(pods.inNamespace("shop"), ListOptions(labelSelector = "app!=x")).items.map { it.name })
        assertEquals("/api/v1/pods?limit=2", client.calls.first().path)
        val table = client.listTable(pods.inNamespace("other"))
        assertFalse(table.serverRendered)
        assertEquals(JsonPrimitive("c"), table.rows.single().cells.first())
    }

    @Test
    @OptIn(KubeClientImplementation::class)
    fun listAllRestartsWhenTheContinueTokenExpires() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"), pod("b"))
        client.failNext(Verb.LIST, KubeException.Api.fromResponse(410, null))
        // The first call fails before any page: listAll only restarts on 410 of a continued page.
        assertFailsWith<KubeException.Api> { client.listAll(pods.allNamespaces(), ListOptions(limit = 1)) }
        var calls = 0
        val flaky = object : KubeClient by client {
            override suspend fun list(target: CollectionRef, options: ListOptions): KubeList {
                if (options.continueToken != null && calls++ == 0) throw KubeException.Api.fromResponse(410, null)
                return client.list(target, options)
            }
        }
        assertEquals(listOf("a", "b"), flaky.listAll(pods.allNamespaces(), ListOptions(limit = 1)).items.map { it.name })
    }

    @Test
    fun bodyLimitsOfListsTablesAndRawGetsHold() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, *Array(20) { pod("pod-$it") })
        val target = pods.inNamespace("shop")
        val small = ListOptions(maxBodyBytes = 500)
        for (call in listOf<suspend () -> Unit>({ client.list(target, small) }, { client.listTable(target, small) })) {
            val error = assertFailsWith<KubeException.Transport> { call() }
            assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 500), error.failure)
        }
        // A page that fits, by a smaller limit of items or a larger one of bytes, is read.
        assertEquals(2, client.list(target, ListOptions(limit = 2, maxBodyBytes = 500)).items.size)
        assertEquals(20, client.list(target, ListOptions(maxBodyBytes = 10_000)).items.size)
        assertEquals(20, client.listTable(target, ListOptions(maxBodyBytes = 10_000)).rows.size)
        val tall = KubeTable(listOf(TableColumn("Name", "string")), List(50) { TableRow(listOf(JsonPrimitive("row-$it")), null) })
        client.setTable(target, tall)
        assertFailsWith<KubeException.Transport> { client.listTable(target, small) }
        client.setRaw("/openapi/v3", RawResponse(200, "application/json", ByteArray(2_000)))
        val raw = assertFailsWith<KubeException.Transport> { client.getRaw(RawGet.of(listOf("openapi", "v3"), maxBodyBytes = 1_999)) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_999), raw.failure)
        assertEquals(2_000, client.getRaw(RawGet.of(listOf("openapi", "v3"), maxBodyBytes = 2_000)).body.size)
    }

    @Test
    fun scriptedFailuresRawAnswersAndClose() = runTest {
        val client = FakeKubeClient()
        client.failNext(Verb.SERVER_VERSION, KubeException.Transport(TransportFailure.Unreachable))
        assertFailsWith<KubeException.Transport> { client.serverVersion() }
        assertEquals("37", client.serverVersion().minor)
        client.setRaw("/version", RawResponse(200, "application/json", """{"major":"1"}""".encodeToByteArray()))
        assertEquals("""{"major":"1"}""", client.getRaw(RawGet.of(listOf("version"))).text())
        assertTrue(assertFailsWith<KubeException.Api> { client.getRaw(RawGet.of(listOf("openapi", "v3"))) }.isNotFound)
        client.close()
        assertFalse(assertFailsWith<KubeClientClosedException> { client.serverVersion() }.maybeSent)
    }

    @Test
    fun serviceProxyAnswersAreScriptedPerPath() = runTest {
        val client = FakeKubeClient()
        val query = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "up"), port = "web")
        val other = ServiceProxyGet.of("monitoring", "grafana", "/api/health")
        assertEquals(
            ServiceProxyFailure.SERVICE_NOT_FOUND,
            assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }.serviceProxyFailure,
        )
        client.setServiceProxy(query, RawResponse(200, "application/json", """{"status":"success"}""".encodeToByteArray()))
        // Any query of the path gets the answer; the call is recorded with the query as the client sends it.
        val again = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "sum(up)"), port = "web")
        assertEquals("""{"status":"success"}""", client.serviceProxyGet(again).text())
        assertEquals(
            "/api/v1/namespaces/monitoring/services/prometheus%3Aweb/proxy/api/v1/query?query=sum%28up%29",
            client.calls.last().path,
        )
        assertEquals(Verb.SERVICE_PROXY_GET, client.calls.last().verb)
        // Another path of a scripted Service is the workload's 404; another Service is the API server's.
        val unknownPath = assertFailsWith<KubeException.Api> {
            client.serviceProxyGet(ServiceProxyGet.of("monitoring", "prometheus", "/x", port = "web"))
        }
        assertTrue(unknownPath.isNotFound)
        assertNull(unknownPath.serviceProxyFailure)
        val otherService = assertFailsWith<KubeException.Api> { client.serviceProxyGet(other) }
        assertEquals(ServiceProxyFailure.SERVICE_NOT_FOUND, otherService.serviceProxyFailure)
        // The request's body limit holds, and failures are scripted as for every verb.
        val small = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", port = "web", maxBodyBytes = 5)
        val tooLarge = assertFailsWith<KubeException.Transport> { client.serviceProxyGet(small) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 5), tooLarge.failure)
        client.failNext(
            Verb.SERVICE_PROXY_GET,
            KubeException.Api(
                KubeStatus(code = 503, reason = "ServiceUnavailable", message = "no endpoints available for service \"prometheus\""),
            ),
        )
        val noEndpoints = assertFailsWith<KubeException.Api> { client.serviceProxyGet(query) }
        assertEquals(ServiceProxyFailure.NO_ENDPOINTS, noEndpoints.serviceProxyFailure)
    }

    @Test
    fun watchesAreFlowsTheTestControls() = runTest {
        val client = FakeKubeClient()
        val received = mutableListOf<WatchEvent<KubeObject>>()
        var failure: Throwable? = null
        val job = launch {
            try {
                client.watch(pods.inNamespace("shop")).collect { received += it }
            } catch (e: KubeException) {
                failure = e
            }
        }
        val watch = client.awaitWatch()
        assertNull(watch.options.resourceVersion)
        watch.send(WatchEvent.Added(pod("a")))
        watch.send(WatchEvent.Bookmark("7"))
        watch.sendError(KubeStatus(code = 410, reason = "Expired"))
        job.join()
        assertEquals(2, received.size)
        assertTrue((failure as KubeException.Api).isGone)
        assertFalse(watch.isActive)
    }

    @Test
    fun aWatchCallsTheOpenListenerUnlessItFails() = runTest {
        val client = FakeKubeClient()
        var opened = 0
        val listener = WatchOpenListener { opened++ }
        client.failNext(Verb.WATCH, KubeException.Api.fromResponse(500, null))
        assertFailsWith<KubeException.Api> { withContext(listener) { client.watch(pods.inNamespace("shop")).toList() } }
        assertEquals(0, opened)
        val job = launch(listener) { client.watch(pods.inNamespace("shop")).collect { } }
        val watch = client.awaitWatch()
        runCurrent()
        assertEquals(1, opened)
        watch.close()
        job.join()
        assertEquals(1, opened)
    }
}

class InformerOverFakeClientTest {
    private val options = InformerOptions(backoff = Backoff(initial = 1.seconds, max = 4.seconds, jitter = 0.0))

    @Test
    fun informerListsWatchesAndRecoversFromGone() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"), pod("b"))
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { client.informer(pods.inNamespace("shop"), options, Random(3)).snapshots.collect { snapshots += it } }
        val first = client.awaitWatch()
        assertEquals("2", first.options.resourceVersion)
        runCurrent()
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })

        val created = client.writer().create(pods.inNamespace("shop"), pod("c"))
        first.send(WatchEvent.Added(created))
        runCurrent()
        assertEquals(listOf("a", "b", "c"), snapshots.last().items.map { it.name })

        client.writer().delete(pods.obj("a", "shop"), DeleteOptions(gracePeriodSeconds = 0))
        first.sendError(KubeStatus(code = 410, reason = "Expired"))
        val second = client.awaitWatch()
        runCurrent()
        assertEquals(listOf("b", "c"), snapshots.last().items.map { it.name })
        assertEquals(client.resourceVersion, second.options.resourceVersion)
        assertEquals(InformerState.Synced, snapshots.last().state)
        job.cancel()
    }

    @Test
    fun transportFailuresReconnectFromTheLastVersionOnVirtualTime() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"))
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { client.informer(pods.inNamespace("shop"), options, Random(3)).snapshots.collect { snapshots += it } }
        val first = client.awaitWatch()
        first.send(WatchEvent.Bookmark("50"))
        first.fail(KubeException.Transport(TransportFailure.ConnectionLost))
        runCurrent()
        assertTrue(snapshots.last().isStale)
        testScheduler.advanceTimeBy(1.seconds)
        val second = client.awaitWatch()
        assertEquals("50", second.options.resourceVersion)
        assertEquals(1, client.calls.count { it.verb == Verb.LIST })
        // The resumed watch stayed open a moment: the data is current again before any event.
        testScheduler.advanceTimeBy(InformerOptions.WATCH_SETTLE)
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        job.cancel()
    }

    @Test
    fun closingTheClientCompletesItsInformers() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"))
        val snapshots = async { client.informer(pods.inNamespace("shop"), options, Random(3)).snapshots.toList() }
        client.awaitWatch()
        runCurrent()
        client.close()
        assertEquals(InformerState.Synced, snapshots.await().last().state)
        assertEquals(1, client.calls.count { it.verb == Verb.WATCH }, "nothing is asked of a closed client")
    }

    @Test
    fun aResourceThatCannotBeWatchedIsPolled() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a"))
        client.failNext(Verb.WATCH, KubeException.Api.fromResponse(405, null))
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { client.informer(pods.inNamespace("shop"), options, Random(3)).snapshots.collect { snapshots += it } }
        runCurrent()
        assertIs<InformerState.Polling>(snapshots.last().state)
        client.put(podsGvr, pod("b"))
        testScheduler.advanceTimeBy(options.parkedRetry * 1.2)
        runCurrent()
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })
        assertEquals(1, client.calls.count { it.verb == Verb.WATCH }, "the watch is not asked for again")
        job.cancel()
    }

    @Test
    fun tableInformerCarriesColumnsAndSlimsRows() = runTest {
        val client = FakeKubeClient()
        client.put(podsGvr, pod("a", extra = ""","managedFields":[{"manager":"x"}]"""))
        val snapshots = mutableListOf<InformerSnapshot<TableRow>>()
        val job = launch { client.tableInformer(pods.inNamespace("shop"), options, Random(3)).snapshots.collect { snapshots += it } }
        val watch = client.awaitTableWatch()
        assertTrue(client.calls.first { it.verb == Verb.LIST_TABLE }.path.contains("includeObject=Object"))
        val columns = listOf(TableColumn("Name", "string", "name"), TableColumn("Status", "string"))
        val row = TableRow(listOf(JsonPrimitive("b"), JsonPrimitive("Running")), pod("b", extra = ""","resourceVersion":"9","uid":"u-b""""))
        watch.send(TableWatchEvent(columns, WatchEvent.Added(row)))
        runCurrent()
        assertEquals(columns, snapshots.last().columns)
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.obj?.name })
        // Listed rows are slimmed by the table source; watched rows by the Table watch decoder of the real client.
        assertNull(snapshots.last().items.first().obj?.objectAt("metadata")?.get("managedFields"))
        job.cancel()
    }

    @Test
    fun unauthenticatedEndsTheInformer() = runTest {
        val client = FakeKubeClient()
        client.failNext(Verb.LIST, KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED))
        val all = client.informer(pods.allNamespaces(), options).snapshots.toList()
        assertIs<InformerState.Unauthenticated>(all.last().state)
    }
}
