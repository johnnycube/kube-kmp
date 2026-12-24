package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

private const val TABLE_COLUMNS =
    """"columnDefinitions":[{"name":"Name","type":"string","format":"name"},{"name":"Ready","type":"string"}]"""

private fun tableEvent(type: String, name: String, withColumns: Boolean): String =
    """{"type":"$type","object":{"kind":"Table","apiVersion":"meta.k8s.io/v1",""" +
        (if (withColumns) "$TABLE_COLUMNS," else "") +
        """"rows":[{"cells":["$name","1/1"],"object":${pod(name)}}]}}"""

/** Watches, Table lists and discovery of [KtorKubeClient]: framing, limits, timeouts, cancellation, ETags. */
class KtorStreamingTest {
    @Test
    fun watchFramesLinesAcrossChunksSkipsUnknownTypesAndReadsALastLineWithoutNewline() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val events = ArrayList<WatchEvent<KubeObject>>()
        val job = launch { api.client().watch(pods.inNamespace("shop"), WatchOptions(resourceVersion = "5")).collect { events += it } }
        val added = event("ADDED", "a", "6")
        body.raw(added.take(20))
        runCurrent()
        assertTrue(events.isEmpty())
        body.raw(added.drop(20) + "\r\n\n")
        body.line("""{"type":"SOMETHING_NEW","object":{}}""")
        body.line("""{"type":"BOOKMARK","object":{"kind":"Pod","metadata":{"resourceVersion":"9"}}}""")
        body.raw(event("DELETED", "a", "10"))
        body.end()
        job.join()
        assertEquals(3, events.size)
        assertEquals("a", assertIs<WatchEvent.Added<KubeObject>>(events[0]).obj.name)
        assertEquals("9", assertIs<WatchEvent.Bookmark>(events[1]).resourceVersion)
        assertIs<WatchEvent.Deleted<KubeObject>>(events[2])
        val request = api.seen.single()
        assertEquals("5", request.url.parameters["resourceVersion"])
        assertEquals("true", request.url.parameters["allowWatchBookmarks"])
    }

    @Test
    fun theOpenListenerHearsOfAnAcceptedWatchBeforeItsFirstEventAndNeverOfARefusedOne() = runTest {
        val body = WatchBody()
        val api = MockApi(this).status(500, "InternalError").stream(body.channel)
        val opened = ArrayList<Int>()
        val events = ArrayList<WatchEvent<TableRow>>()
        val listener = WatchOpenListener { opened.add(events.size) }
        assertFailsWith<KubeException.Api> { withContext(listener) { api.client().watch(pods.inNamespace("shop")).toList() } }
        assertTrue(opened.isEmpty())
        val job = launch(listener) { api.client().watchTable(pods.inNamespace("shop")).collect { events += it.event } }
        runCurrent()
        assertEquals(listOf(0), opened)
        body.line(event("ADDED", "a"))
        body.end()
        job.join()
        assertEquals(listOf(0), opened)
        assertEquals(1, events.size)
    }

    @Test
    fun theOpenListenerHearsOfAnAcceptedObjectWatchBeforeItsFirstEvent() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val opened = ArrayList<Int>()
        val events = ArrayList<WatchEvent<KubeObject>>()
        val job = launch {
            api.client().watch(pods.inNamespace("shop")).flowOn(WatchOpenListener { opened.add(events.size) }).collect { events += it }
        }
        runCurrent()
        assertEquals(listOf(0), opened)
        body.line(event("ADDED", "a"))
        body.end()
        job.join()
        assertEquals(listOf(0), opened)
        assertEquals(1, events.size)
    }

    @Test
    fun aWatchWhoseHeadersNeverArriveFailsAfterTheReadTimeout() = runTest {
        // A watch sent over a dead connection: the watch idle timer only starts with the body.
        val api = MockApi(this).reply { awaitCancellation() }.reply { awaitCancellation() }
        val client = api.client(MockApi.fastConfig(TransportConfig(timeouts = Timeouts(read = 5.seconds))))
        val failures = ArrayList<Throwable>()
        launch { runCatching { client.watch(pods.inNamespace("shop")).collect { } }.onFailure { failures += it } }
        launch { runCatching { client.watchTable(pods.inNamespace("shop")).collect { } }.onFailure { failures += it } }
        testScheduler.advanceTimeBy(5.seconds - 1.milliseconds)
        runCurrent()
        assertTrue(failures.isEmpty())
        testScheduler.advanceTimeBy(2.milliseconds)
        runCurrent()
        assertEquals(2, failures.size)
        for (failure in failures) {
            assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), assertIs<KubeException.Transport>(failure).failure)
        }
        // Not retried: over the same dead connection a retry would only wait again.
        assertEquals(2, api.seen.size)
    }

    @Test
    fun theReadTimeoutDoesNotEndAWatchOnceItsHeadersArrived() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client(MockApi.fastConfig(TransportConfig(timeouts = Timeouts(read = 5.seconds, watchIdle = 1.minutes))))
        val events = ArrayList<WatchEvent<KubeObject>>()
        val job = launch { client.watch(pods.inNamespace("shop")).collect { events += it } }
        testScheduler.advanceTimeBy(50.seconds)
        runCurrent()
        assertTrue(job.isActive)
        body.line(event("ADDED", "a"))
        body.end()
        job.join()
        assertEquals(1, events.size)
    }

    @Test
    fun aListenerGivenWithFlowOnIsNotHeardByAWatchTheCollectorOpens() = runTest {
        val outer = WatchBody()
        val inner = WatchBody()
        val api = MockApi(this).stream(outer.channel).stream(inner.channel)
        val client = api.client()
        var opened = 0
        outer.line(event("ADDED", "a"))
        outer.end()
        inner.end()
        client.watch(pods.inNamespace("shop")).flowOn(WatchOpenListener { opened++ }).collect {
            client.watch(pods.inNamespace("shop")).toList()
        }
        assertEquals(1, opened)
        assertEquals(2, api.seen.size)
    }

    @Test
    fun anErrorEventFailsTheWatchWithTheStatus() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        body.line(event("ADDED", "a"))
        val status = """{"kind":"Status","status":"Failure","reason":"Expired","message":"too old resource version","code":410}"""
        body.line("""{"type":"ERROR","object":$status}""")
        val received = ArrayList<WatchEvent<KubeObject>>()
        val error = assertFailsWith<KubeException.Api> { api.client().watch(pods.allNamespaces()).collect { received += it } }
        assertTrue(error.isGone)
        assertEquals(1, received.size)
    }

    @Test
    fun aWatchLineLongerThanTheLimitFails() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client(MockApi.fastConfig(TransportConfig(limits = TransportLimits(maxWatchLineBytes = 64))))
        body.line(event("ADDED", "a-name-that-makes-this-line-long"))
        val error = assertFailsWith<KubeException.Transport> { client.watch(pods.allNamespaces()).toList() }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.WATCH_LINE, 64), error.failure)
    }

    @Test
    fun aSilentWatchFailsAfterTheIdleTimeoutAndClosesTheConnection() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client(MockApi.fastConfig(TransportConfig(timeouts = Timeouts(watchIdle = 10.seconds))))
        var failure: Throwable? = null
        val job = launch {
            try {
                client.watch(pods.allNamespaces()).collect { }
            } catch (e: KubeException) {
                failure = e
            }
        }
        body.line(event("ADDED", "a"))
        advanceTimeBy(9.seconds)
        runCurrent()
        assertNull(failure)
        advanceTimeBy(2.seconds)
        runCurrent()
        job.join()
        assertEquals(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE), (failure as KubeException.Transport).failure)
        assertTrue(body.channel.isClosedForWrite, "the response body must be cancelled")
    }

    @Test
    fun cancellingTheCollectorClosesTheResponse() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        body.line(event("ADDED", "a"))
        val first = api.client().watch(pods.allNamespaces()).first()
        assertIs<WatchEvent.Added<KubeObject>>(first)
        runCurrent()
        assertTrue(body.channel.isClosedForWrite)
    }

    @Test
    fun closingTheClientEndsAWatchInFlightWithIllegalState() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        val client = api.client()
        var failure: Throwable? = null
        val job = launch {
            try {
                client.watch(pods.allNamespaces()).collect { }
            } catch (e: IllegalStateException) {
                failure = e
            }
        }
        runCurrent()
        client.close()
        job.join()
        assertTrue(assertIs<KubeClientClosedException>(failure).maybeSent, "the watch had been sent")
        assertTrue(body.channel.isClosedForWrite)
    }

    @Test
    fun watchTableCarriesColumnsForwardAndAsksForObjects() = runTest {
        val body = WatchBody()
        val api = MockApi(this).stream(body.channel)
        body.line(tableEvent("ADDED", "a", withColumns = true))
        body.line(tableEvent("MODIFIED", "a", withColumns = false))
        body.end()
        val table = TableOptions(IncludeObject.OBJECT)
        val events: List<TableWatchEvent> = api.client().watchTable(pods.inNamespace("shop"), table = table).toList()
        assertEquals(2, events.size)
        assertEquals(listOf("Name", "Ready"), events[1].columns.map { it.name })
        assertEquals("a", assertIs<WatchEvent.Modified<TableRow>>(events[1].event).obj.obj?.name)
        val request = api.seen.single()
        assertEquals(KubeMediaTypes.TABLE, request.headers["Accept"])
        assertEquals("Object", request.url.parameters["includeObject"])
    }

    @Test
    fun aTableAndItsWatchAskForTheSameRowsByDefault() = runTest {
        val body = WatchBody()
        body.end()
        val api = MockApi(this)
            .json("""{"kind":"Table","apiVersion":"meta.k8s.io/v1","metadata":{},$TABLE_COLUMNS,"rows":[]}""")
            .stream(body.channel)
        api.client().listTable(pods.inNamespace("shop"))
        api.client().watchTable(pods.inNamespace("shop")).toList()
        assertEquals(listOf<String?>("Metadata", "Metadata"), api.seen.map { it.url.parameters["includeObject"] })
    }

    @Test
    fun listTableReadsAServerTable() = runTest {
        val api = MockApi(this).json(
            """{"kind":"Table","apiVersion":"meta.k8s.io/v1","metadata":{"resourceVersion":"7","continue":"c"},$TABLE_COLUMNS,""" +
                """"rows":[{"cells":["a","1/1"],"object":{"kind":"PartialObjectMetadata","metadata":{"name":"a"}}}]}""",
        )
        val table = api.client().listTable(pods.inNamespace("shop"))
        assertTrue(table.serverRendered)
        assertEquals(listOf("Name", "Ready"), table.columns.map { it.name })
        assertEquals("c", table.continueToken)
        assertEquals("Metadata", api.seen.single().url.parameters["includeObject"])
        assertEquals(KubeMediaTypes.TABLE, api.seen.single().headers["Accept"])
    }

    @Test
    fun listTableFallsBackToAPlainList() = runTest {
        val api = MockApi(this).json(podList("8", null, "a", "b"))
        val table = api.client().listTable(pods.inNamespace("shop"))
        assertFalse(table.serverRendered)
        assertEquals(listOf("a", "b"), table.rows.map { it.obj?.name })
        assertEquals("8", table.resourceVersion)
    }

    @Test
    fun discoveryUsesAggregatedDocumentsAndRevalidatesWithETags() = runTest {
        val core = """{"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[{"metadata":{"name":""},""" +
            """"versions":[{"version":"v1","resources":[{"resource":"pods","responseKind":{"group":"","version":"v1","kind":"Pod"},""" +
            """"scope":"Namespaced","singularResource":"pod","shortNames":["po"],"verbs":["get","list","watch"]}]}]}]}"""
        val groups = """{"kind":"APIGroupDiscoveryList","apiVersion":"apidiscovery.k8s.io/v2","items":[]}"""
        val api = MockApi(this)
            .json(core, 200, "ETag" to "\"core-1\"")
            .json(groups, 200, "ETag" to "\"apis-1\"")
            .reply { respond("", HttpStatusCode.NotModified) }
            .reply { respond("", HttpStatusCode.NotModified) }
        val client = api.client()
        assertEquals("pods", client.discovery().resolve("po")?.resource?.resource)
        assertEquals("pods", client.discoveryCache.refresh().resolve("po")?.resource?.resource)
        assertEquals(listOf("/api", "/apis", "/api", "/apis"), api.seen.map { it.path.removePrefix(MockApi.BASE) })
        assertEquals(KubeMediaTypes.AGGREGATED_DISCOVERY, api.seen[0].headers["Accept"])
        assertNull(api.seen[0].headers["If-None-Match"])
        assertEquals("\"core-1\"", api.seen[2].headers["If-None-Match"])
        assertEquals("\"apis-1\"", api.seen[3].headers["If-None-Match"])
    }
}
