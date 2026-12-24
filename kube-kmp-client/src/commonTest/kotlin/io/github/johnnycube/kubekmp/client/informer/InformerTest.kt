package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.MockApi
import io.github.johnnycube.kubekmp.client.WatchBody
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.podList
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A hand-written source: lists answer from a queue of scripted results, every watch is a channel the test
 * pushes into. Records the options of every call.
 */
private class FakeSource : InformerSource<KubeObject> {
    val listCalls = mutableListOf<ListOptions>()
    val watchCalls = mutableListOf<WatchOptions>()
    val listResults = ArrayDeque<() -> InformerPage<KubeObject>>()
    val watches = Channel<Channel<Any>>(Channel.UNLIMITED)

    override suspend fun list(options: ListOptions): InformerPage<KubeObject> {
        listCalls += options
        return listResults.removeFirst().invoke()
    }

    override fun watch(options: WatchOptions): Flow<InformerEvent<KubeObject>> = flow {
        watchCalls += options
        val channel = Channel<Any>(Channel.UNLIMITED)
        watches.send(channel)
        for (item in channel) {
            when (item) {
                is Throwable -> throw item
                is WatchEvent<*> ->
                    @Suppress("UNCHECKED_CAST")
                    emit(InformerEvent(item as WatchEvent<KubeObject>))
            }
        }
    }
}

private const val FLOOD = 50_000

class InformerTest {
    private val options = InformerOptions(
        backoff = Backoff(initial = 1.seconds, max = 4.seconds, jitter = 0.0),
        watchTimeoutSeconds = 300..300,
    )

    @Test
    fun listsWatchesAndPublishesConflatedSnapshots() = runTest {
        val source = FakeSource()
        source.listResults += { InformerPage(listOf(pod("a", "1")), "10", null) }
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect { snapshots += it } }
        val watch = source.watches.receive()
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        assertEquals(listOf("a"), snapshots.last().items.map { it.name })
        assertEquals("10", source.watchCalls.single().resourceVersion)

        watch.send(WatchEvent.Added(pod("b", "11")))
        watch.send(WatchEvent.Modified(pod("a", "12")))
        runCurrent()
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })
        assertEquals("12", snapshots.last().items.first().resourceVersion)
        assertEquals("12", snapshots.last().resourceVersion)
        assertEquals(InformerState.Loading, snapshots.first().state)
        job.cancel()
    }

    @Test
    fun reconnectsAfterATransportFailureOnVirtualTime() = runTest {
        val source = FakeSource()
        source.listResults += { InformerPage(listOf(pod("a", "1")), "10", null) }
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect { snapshots += it } }
        val first = source.watches.receive()
        first.send(WatchEvent.Bookmark("15"))
        first.send(KubeException.Transport(TransportFailure.ConnectionLost))
        runCurrent()
        assertIs<InformerState.Reconnecting>(snapshots.last().state)
        assertTrue(snapshots.last().isStale)
        assertEquals(1, source.watchCalls.size)
        testScheduler.advanceTimeBy(999)
        runCurrent()
        assertEquals(1, source.watchCalls.size)
        testScheduler.advanceTimeBy(2)
        val second = source.watches.receive()
        assertEquals("15", source.watchCalls.last().resourceVersion)
        second.send(WatchEvent.Bookmark("16"))
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        assertEquals(1, source.listCalls.size)
        job.cancel()
    }

    @Test
    fun aReopenedWatchIsSyncedBeforeItsFirstEvent() = runTest {
        // A quiet collection on a server without bookmarks: after a lost connection the new watch may stay silent
        // for minutes. Once the server accepted it, the data is current again.
        val first = WatchBody()
        val second = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(first.channel)
            .stream(second.channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { snapshots += it } }
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        first.channel.cancel(KubeException.Transport(TransportFailure.ConnectionLost))
        runCurrent()
        assertIs<InformerState.Reconnecting>(snapshots.last().state)
        testScheduler.advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(3, api.seen.size)
        assertEquals("10", api.seen.last().url.parameters["resourceVersion"])
        // A 2xx alone is not enough: the server may still refuse the watch with an ERROR event.
        assertIs<InformerState.Reconnecting>(snapshots.last().state)
        testScheduler.advanceTimeBy(InformerOptions.WATCH_SETTLE)
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        assertFalse(snapshots.last().isStale)
        job.cancel()
    }

    @Test
    fun aReWatchThatTheServerNeverAnswersFailsAfterTheReadTimeout() = runTest {
        // A quiet watch without bookmarks ends by the idle timer; the next one goes out over a dead connection and
        // never gets its headers. It must fail, not leave the informer synced without a watch.
        val first = WatchBody()
        val third = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(first.channel)
            .reply { awaitCancellation() }
            .stream(third.channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val states = mutableListOf<InformerState>()
        val job = launch {
            api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { states += it.state }
        }
        testScheduler.advanceTimeBy(3.minutes + 1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(3, api.seen.size)
        assertEquals(InformerState.Synced, states.last())
        testScheduler.advanceTimeBy(30.seconds)
        runCurrent()
        val reconnecting = assertIs<InformerState.Reconnecting>(states.last())
        assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), assertIs<KubeException.Transport>(reconnecting.cause).failure)
        testScheduler.advanceTimeBy(1.seconds + InformerOptions.WATCH_SETTLE)
        runCurrent()
        assertEquals(4, api.seen.size)
        assertEquals(InformerState.Synced, states.last())
        job.cancel()
    }

    @Test
    fun aSilentWatchOnAServerThatSendsBookmarksIsADeadConnection() = runTest {
        // The server sent a bookmark, so it sends one about once a minute; three silent minutes mean the
        // connection died without a word, even though the watch had lasted.
        val first = WatchBody()
        val second = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(first.channel)
            .stream(second.channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val states = mutableListOf<InformerState>()
        val job = launch {
            api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { states += it.state }
        }
        runCurrent()
        first.line("""{"type":"BOOKMARK","object":{"kind":"Pod","apiVersion":"v1","metadata":{"resourceVersion":"11"}}}""")
        testScheduler.advanceTimeBy(3.minutes + 1.milliseconds)
        runCurrent()
        val reconnecting = assertIs<InformerState.Reconnecting>(states.last())
        assertEquals(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE), assertIs<KubeException.Transport>(reconnecting.cause).failure)
        testScheduler.advanceTimeBy(1.seconds + InformerOptions.WATCH_SETTLE)
        runCurrent()
        assertEquals("11", api.seen.last().url.parameters["resourceVersion"])
        assertEquals(InformerState.Synced, states.last())
        job.cancel()
    }

    @Test
    fun aResumedWatchThatTheServerRefusesInItsStreamIsNeverShownSynced() = runTest {
        // The watch cache answers a too old version with 200, then an ERROR event with 410.
        val first = WatchBody()
        val second = WatchBody()
        val third = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(first.channel)
            .stream(second.channel)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"50"},"items":[]}""")
            .stream(third.channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val states = mutableListOf<Pair<InformerState, String?>>()
        val job = launch {
            api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect {
                states += it.state to it.resourceVersion
            }
        }
        runCurrent()
        first.channel.cancel(KubeException.Transport(TransportFailure.ConnectionLost))
        runCurrent()
        testScheduler.advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        val expired = """{"kind":"Status","status":"Failure","reason":"Expired","message":"too old resource version","code":410}"""
        testScheduler.advanceTimeBy(InformerOptions.WATCH_SETTLE / 2)
        second.line("""{"type":"ERROR","object":$expired}""")
        second.end()
        runCurrent()
        testScheduler.advanceTimeBy(InformerOptions.WATCH_SETTLE)
        runCurrent()
        val afterTheFailure = states.drop(states.indexOfFirst { it.first is InformerState.Reconnecting })
        assertEquals(listOf(InformerState.Synced to "50"), afterTheFailure.filter { it.first == InformerState.Synced }, "$states")
        // The first 410 relisted at once, without a backoff.
        assertEquals(5, api.seen.size)
        job.cancel()
    }

    @Test
    fun relistsOnGoneInTheStream() = runTest {
        val source = FakeSource()
        source.listResults += { InformerPage(listOf(pod("a", "1"), pod("b", "2")), "10", null) }
        source.listResults += { InformerPage(listOf(pod("b", "3")), "40", null) }
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect { snapshots += it } }
        source.watches.receive().send(KubeException.Api.fromWatchError(KubeStatus(code = 410, reason = "Expired")))
        source.watches.receive()
        runCurrent()
        assertEquals(2, source.listCalls.size)
        assertEquals(listOf("b"), snapshots.last().items.map { it.name })
        assertEquals("40", source.watchCalls.last().resourceVersion)
        job.cancel()
    }

    @Test
    fun completesAfterUnauthenticated() = runTest {
        val source = FakeSource()
        source.listResults += { throw KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED, "login") }
        val all = Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.toList()
        assertIs<InformerState.Unauthenticated>(all.last().state)
    }

    @Test
    fun aClosedClientCompletesTheSnapshotsWhereverItIsFound() = runTest {
        val closedOnList = FakeSource()
        closedOnList.listResults += { throw KubeClientClosedException(maybeSent = false) }
        val first = Informer(closedOnList, KubeObjectIdentity, options, Random(1)).snapshots.toList()
        assertEquals(listOf<InformerState>(InformerState.Loading), first.map { it.state })

        val closedOnWatch = FakeSource()
        closedOnWatch.listResults += { InformerPage(listOf(pod("a", "1")), "10", null) }
        val second = async { Informer(closedOnWatch, KubeObjectIdentity, options, Random(1)).snapshots.toList() }
        closedOnWatch.watches.receive().send(KubeClientClosedException(maybeSent = true))
        assertEquals(InformerState.Synced, second.await().last().state)
        assertEquals(1, closedOnWatch.watchCalls.size)
    }

    @Test
    fun closingTheRealClientCompletesTheSnapshots() = runTest {
        val watch = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(watch.channel)
        val client = api.client()
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val snapshots = async { client.informer(pods.inNamespace("shop"), options, Random(1)).snapshots.toList() }
        runCurrent()
        assertEquals(2, api.seen.size)
        client.close()
        assertEquals(InformerState.Synced, snapshots.await().last().state)
        assertEquals(2, api.seen.size)
    }

    @Test
    fun closingTheRealClientEndsAWaitAtOnce() = runTest {
        val table = """{"kind":"Table","metadata":{"resourceVersion":"10"},"columnDefinitions":[],"rows":[]}"""
        val refused = MockApi(this).status(403, "Forbidden")
        val broken = MockApi(this).status(500, "InternalError")
        val unwatchable = MockApi(this).json(table).status(405, "MethodNotAllowed").json(table)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true).inNamespace("shop")
        val long = InformerOptions(backoff = Backoff(initial = 1.minutes, max = 1.minutes), parkedRetry = 10.minutes)
        val waits = mapOf<String, Pair<MockApi, (KubeClient) -> Informer<*>>>(
            "forbidden" to (refused to { it.informer(pods, long, Random(1)) }),
            "backoff" to (broken to { it.informer(pods, long, Random(1)) }),
            "polling" to (unwatchable to { it.tableInformer(pods, long, Random(1)) }),
        )
        for ((name, wait) in waits) {
            val (api, informer) = wait
            val client = api.client()
            val snapshots = async { informer(client).snapshots.toList() }
            runCurrent()
            val asked = api.seen.size
            val before = testScheduler.currentTime
            client.close()
            val last = snapshots.await().last()
            assertEquals(before, testScheduler.currentTime, "$name: no time passed")
            assertEquals(asked, api.seen.size, name)
            assertTrue(last.state != InformerState.Loading && last.state != InformerState.Synced, "$name: ${last.state}")
        }
    }

    @Test
    fun aFailedLaterPageIsAskedAgainAndTheEarlierPagesAreKept() = runTest {
        val api = MockApi(this)
            .json(podList("10", "next", "a"))
            .status(429, "TooManyRequests", "slow down", "Retry-After" to "2")
            .json(podList("10", null, "b"))
            .stream(WatchBody().channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { snapshots += it } }
        testScheduler.advanceTimeBy(2.seconds - 1.milliseconds)
        runCurrent()
        assertEquals(2, api.seen.size, "Retry-After counts")
        testScheduler.advanceTimeBy(2.milliseconds)
        runCurrent()
        assertEquals(listOf(null, "next", "next"), api.seen.take(3).map { it.url.parameters["continue"] })
        assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })
        assertEquals(listOf(InformerState.Loading, InformerState.Synced), snapshots.map { it.state })
        job.cancel()
    }

    @Test
    fun aCancellationOfTheSourceIsALostConnectionAndNoSilentEnd() = runTest {
        val source = FakeSource()
        source.listResults += { throw CancellationException("the source's own") }
        source.listResults += { InformerPage(listOf(pod("a", "1")), "10", null) }
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect { snapshots += it } }
        runCurrent()
        assertIs<InformerState.Reconnecting>(snapshots.last().state)
        testScheduler.advanceTimeBy(1.seconds + 1.milliseconds)
        source.watches.receive().send(CancellationException("the source's own"))
        runCurrent()
        assertIs<InformerState.Reconnecting>(snapshots.last().state)
        testScheduler.advanceTimeBy(2.seconds + 1.milliseconds)
        source.watches.receive().send(WatchEvent.Bookmark("11"))
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        job.cancel()
    }

    @Test
    fun aFailedListIsShownAtOnceAndNotRepeatedUnderneath() = runTest {
        val api = MockApi(this).status(503, "ServiceUnavailable")
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(WatchBody().channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val states = mutableListOf<InformerState>()
        val job = launch { api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { states += it.state } }
        runCurrent()
        assertIs<InformerState.Reconnecting>(states.last())
        assertEquals(1, api.seen.size)
        testScheduler.advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(InformerState.Synced, states.last())
        job.cancel()
    }

    @Test
    fun forbiddenRetriesAfterTheParkedDelay() = runTest {
        val source = FakeSource()
        source.listResults += { throw KubeException.Api.fromResponse(403, null) }
        source.listResults += { InformerPage(listOf(pod("a", "1")), "10", null) }
        val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch { Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect { snapshots += it } }
        runCurrent()
        assertIs<InformerState.Forbidden>(snapshots.last().state)
        testScheduler.advanceTimeBy(61.seconds)
        source.watches.receive()
        runCurrent()
        assertEquals(InformerState.Synced, snapshots.last().state)
        job.cancel()
    }

    @Test
    fun aSlowCollectorGetsTheLatestSnapshotNotABacklog() = runTest {
        val source = FakeSource()
        source.listResults += { InformerPage(emptyList(), "1", null) }
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch {
            Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect {
                seen += it
                if (it.state == InformerState.Synced && seen.size == 2) gate.await()
            }
        }
        val watch = source.watches.receive()
        runCurrent()
        repeat(100) { watch.send(WatchEvent.Added(pod("p$it", "${it + 2}"))) }
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(seen.size <= 4, "got ${seen.size} snapshots")
        assertEquals(100, seen.last().items.size)
        job.cancel()
    }

    @Test
    fun aFloodOfEventsIsAppliedAsItComesWithoutABacklog() = runTest {
        var produced = 0
        val source = object : InformerSource<KubeObject> {
            override suspend fun list(options: ListOptions) = InformerPage<KubeObject>(emptyList(), "1", null)

            override fun watch(options: WatchOptions): Flow<InformerEvent<KubeObject>> = flow {
                repeat(FLOOD) {
                    emit(InformerEvent(WatchEvent.Modified(pod("p${it % 10}", "${it + 2}"))))
                    produced = it + 1
                }
                awaitCancellation()
            }
        }
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<InformerSnapshot<KubeObject>>()
        val job = launch {
            Informer(source, KubeObjectIdentity, options, Random(1)).snapshots.collect {
                seen += it
                gate.await()
            }
        }
        runCurrent()
        // The collector is stuck on the first snapshot, and still the informer read the whole flood: nothing waits
        // in a buffer, and the store holds one copy per object.
        assertEquals(FLOOD, produced)
        assertEquals(1, seen.size)
        gate.complete(Unit)
        runCurrent()
        assertTrue(seen.size <= 3, "got ${seen.size} snapshots")
        assertEquals(10, seen.last().items.size)
        assertEquals("${FLOOD + 1}", seen.last().resourceVersion)
        job.cancel()
    }

    @Test
    fun theFirstSnapshotIsLoadingAndCancellingStopsAllCalls() = runTest {
        val source = FakeSource()
        source.listResults += { InformerPage(emptyList(), "1", null) }
        val informer = Informer(source, KubeObjectIdentity, options, Random(1))
        assertEquals(InformerState.Loading, informer.snapshots.first().state)
        advanceUntilIdle()
        assertEquals(0, source.listCalls.size)
        assertEquals(0, source.watchCalls.size)
    }

    @Test
    fun oneObjectPastTheDepthLimitParksTheInformerUntilItIsGone() = runTest {
        val deep = """{"kind":"Pod","metadata":{"name":"deep","resourceVersion":"11"},"spec":${"[".repeat(300)}${"]".repeat(300)}}"""
        val watch = WatchBody()
        val last = WatchBody()
        val api = MockApi(this)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"10"},"items":[]}""")
            .stream(watch.channel)
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"11"},"items":[$deep]}""")
            .json("""{"kind":"PodList","metadata":{"resourceVersion":"12"},"items":[]}""")
            .stream(last.channel)
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
        val states = mutableListOf<InformerState>()
        val job = launch {
            api.client().informer(pods.inNamespace("shop"), options, Random(1)).snapshots.collect { states += it.state }
        }
        runCurrent()
        watch.line("""{"type":"ADDED","object":$deep}""")
        runCurrent()
        assertIs<KubeException.Decode>(assertIs<InformerState.OverLimit>(states.last()).error)
        testScheduler.advanceTimeBy(59.seconds)
        runCurrent()
        assertEquals(2, api.seen.size, "nothing is asked again meanwhile")
        testScheduler.advanceTimeBy(1.seconds + 1.milliseconds)
        runCurrent()
        assertEquals(3, api.seen.size, "a list, which has the object too")
        assertIs<InformerState.OverLimit>(states.last())
        testScheduler.advanceTimeBy(1.minutes + 1.milliseconds)
        runCurrent()
        assertEquals("12", api.seen.last().url.parameters["resourceVersion"])
        assertEquals(InformerState.Synced, states.last())
        job.cancel()
    }
}
