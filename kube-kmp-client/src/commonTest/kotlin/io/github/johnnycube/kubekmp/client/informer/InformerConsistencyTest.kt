package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.informer.SimulatedApiServer.RequestFault
import io.github.johnnycube.kubekmp.client.informer.SimulatedApiServer.StreamFault
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)

/**
 * The acceptance test of the informer (M1-5): the store stays consistent through forced disconnects.
 *
 * Each scenario runs `KtorKubeClient` and an informer against a [SimulatedApiServer] of its own, on virtual time,
 * with a seeded random mix of writes and faults: connections lost before an answer, in a stream and in the middle
 * of a watch line, streams that end cleanly in the middle of a line, early closes, 410 and 500 in and before a
 * watch, 403, 404 and 429 (some with a `Retry-After` longer than the backoff), watches that never get an answer
 * (a dead connection), list pages that fail, expire or arrive cut short, compactions, bookmarks or none, WatchList
 * served or refused, and, on some servers, replayed changes, duplicated and out of order across objects, or a
 * lagging second server that answers 504 "Too large resource version". Some scenarios keep the server's watch timeout above the client's watch idle timeout and
 * wait for minutes, so quiet watches without bookmarks end by the idle timer. Small pages make every list a paged
 * one, and writes land between its pages.
 *
 * Checked:
 * - every snapshot after the first sync shows the collection exactly as it was at the snapshot's resource version,
 *   on servers that do not replay; a replay passes through states that never existed, so there each item shown
 *   must be a version its object had at some time, and the end must match;
 * - after the faults stop and ten quiet minutes pass, the informer is synced and its items are the server's: the
 *   same names, uids and resource versions;
 * - in those ten minutes it lists at most twice, watches a bounded number of times and shows reconnecting at most
 *   twice: no request loop, and quiet watches that end by the idle timer are no failures;
 * - one more write after them shows within the maximum backoff and a margin: the informer still watches;
 * - with WatchList asked for, it never lists on a server that has WatchList, and asks a server without it once;
 * - in two minutes in which every watch fails it backs off instead of looping, a 429 gets no relist, and a long
 *   `Retry-After` is waited for;
 * - it never sends a request a server would refuse: a watch without a resource version or from the future, a
 *   list with one, a watch without bookmarks or timeout.
 *
 * A failing scenario prints its seed, its last steps and its last requests; a loop over that seed alone replays it.
 *
 * Not modelled: a server that ends the watch with a 2xx and an `ERROR` later than a moment after it (the informer
 * then shows synced for a moment), changes of one object out of order, and a watch cache that serves a list from
 * a lagging server (lists here always read the newest state).
 */
class InformerConsistencyTest {
    @Test
    fun theStoreEqualsTheServerAfterRandomWritesAndDisconnects() = runTest(timeout = 5.minutes) {
        val failed = ArrayList<String>()
        for (seed in 0 until SCENARIOS) {
            try {
                scenario(seed)
            } catch (e: AssertionError) {
                failed += e.message.orEmpty()
            }
        }
        if (failed.isNotEmpty()) fail("${failed.size} of $SCENARIOS scenarios failed. The first:\n" + failed.take(3).joinToString("\n\n"))
    }

    private suspend fun TestScope.scenario(seed: Int) {
        val random = Random(seed)
        val behaviour = SimulatedApiServer.Behaviour(
            watchList = random.nextBoolean(),
            bookmarks = random.nextInt(4) != 0,
            replays = random.nextInt(3) == 0,
            lagging = random.nextInt(4) == 0,
        )
        val useWatchList = random.nextBoolean()
        val table = random.nextInt(4) == 0
        val server = SimulatedApiServer(this, Random(seed * 7919L + 1), behaviour)
        val log = ArrayDeque<String>()
        fun note(step: String) {
            log.addLast("${testScheduler.currentTime} ms: $step")
            if (log.size > 200) log.removeFirst()
        }
        val names = (0 until 12).map { "cm-$it" }
        repeat(random.nextInt(0, 9)) { server.create(names.filter { it !in server.names }.random(random)) }
        val client = KtorKubeClient(
            ClusterConnection(ServerEndpoint.parse("https://kube.example:6443"), TlsConfig(), NoCredentialSource),
            server.engine,
            KubeClientConfig(),
            Random(seed),
        )
        // Some watches outlast the client's watch idle timeout of three minutes.
        val timeouts = if (random.nextInt(3) == 0) 300..600 else 60..180
        val options = InformerOptions(pageLimit = random.nextInt(1, 5), useWatchList = useWatchList, watchTimeoutSeconds = timeouts)
        val context = "seed $seed, $behaviour, useWatchList=$useWatchList, table=$table, pageLimit=${options.pageLimit}, " +
            "watchTimeoutSeconds=$timeouts"
        var reconnects = 0
        val problems = ArrayList<String>()
        var latest: Shown? = null
        val target = configMaps.inNamespace("shop")
        val collector = launch {
            val shown = if (table) {
                client.tableInformer(target, options, Random(seed)).snapshots.collectShown { it.obj }
            } else {
                client.informer(target, options, Random(seed)).snapshots.collectShown { it }
            }
            shown.collect { snapshot ->
                if (latest?.state != snapshot.state) {
                    note("informer ${snapshot.state} at ${snapshot.resourceVersion}")
                    if (snapshot.state is InformerState.Reconnecting) reconnects++
                }
                latest = snapshot
                val version = snapshot.resourceVersion?.toLongOrNull()
                if (snapshot.hasSynced && problems.size < 5) {
                    if (version == null) {
                        problems += "a synced snapshot without resource version"
                    } else if (behaviour.replays) {
                        val never = snapshot.items.filterNot { (name, shownVersion) -> server.hadVersion(name, shownVersion) }
                        if (never.isNotEmpty()) problems += "snapshot at $version shows versions that never existed: $never"
                    } else if (snapshot.items != server.stateAt(version)) {
                        problems +=
                            "snapshot at $version (${snapshot.state}) shows ${snapshot.items}, the server had ${server.stateAt(version)}"
                    }
                }
            }
        }
        val stormAt = if (random.nextInt(3) == 0) random.nextInt(STEPS) else -1
        try {
            repeat(STEPS) { index ->
                if (index == stormAt) storm(random, server, problems, ::note)
                step(random, server, names, ::note)
            }
            note("calm")
            server.calm()
            server.lagging = false
            runCurrent()
            val lists = server.lists
            val watches = server.watches
            val reconnectsBefore = reconnects
            advanceTimeBy(10.minutes)
            runCurrent()
            val quietReconnects = reconnects - reconnectsBefore
            // One more write: an informer that stopped watching would never show it.
            val last = names.random(random)
            if (last in server.names) server.update(last) else server.create(last)
            note("last write $last")
            advanceTimeBy(options.backoff.max * 1.5)
            runCurrent()
            val shown = latest
            val failures = buildList {
                addAll(problems)
                addAll(server.violations)
                if (shown == null) {
                    add("no snapshot")
                } else {
                    if (shown.state != InformerState.Synced) add("not synced: ${shown.state}")
                    if (shown.items != server.truth()) add("shows ${shown.items}, the server has ${server.truth()}")
                }
                // WatchList where the server has it, else list then watch for good after the first refusal.
                if (useWatchList && behaviour.watchList && server.lists > 0) add("${server.lists} list requests to a server with WatchList")
                if (server.refusedWatchLists > 1) add("WatchList asked again after the server refused it")
                if (server.lists - lists > 2 * PAGES_PER_LIST) add("${server.lists - lists} list requests in ten quiet minutes")
                if (server.watches - watches > 20) add("${server.watches - watches} watch requests in ten quiet minutes")
                if (quietReconnects > 2) add("reconnecting $quietReconnects times in ten quiet minutes")
            }
            if (failures.isNotEmpty()) {
                fail("Scenario $context failed:\n" + failures.joinToString("\n") + "\nLast steps:\n" + log.joinToString("\n"))
            }
        } finally {
            collector.cancel()
            client.close()
            server.close()
        }
    }

    private fun TestScope.step(random: Random, server: SimulatedApiServer, names: List<String>, note: (String) -> Unit) {
        val roll = random.nextInt(100)
        when {
            roll < 35 -> {
                val name = names.random(random)
                when {
                    name !in server.names -> server.create(name).also { note("create $name") }
                    random.nextInt(3) == 0 -> server.delete(name).also { note("delete $name") }
                    else -> server.update(name).also { note("update $name") }
                }
            }
            roll < 40 -> server.noise().also { note("noise") }
            roll < 62 -> {
                val millis = random.nextLong(0, 4_000)
                note("wait $millis ms")
                advanceTimeBy(millis.milliseconds)
            }
            roll < 64 -> {
                note("wait a minute")
                advanceTimeBy(1.minutes)
            }
            roll < 65 -> {
                note("wait five minutes")
                advanceTimeBy(5.minutes)
            }
            roll < 70 -> server.compact().also { note("compact") }
            roll < 85 -> {
                val fault = StreamFault.entries.random(random)
                note("stream $fault")
                server.disturbWatches(fault)
            }
            roll < 93 -> {
                val fault = (RequestFault.entries - RequestFault.NO_ANSWER).random(random)
                val times = random.nextInt(1, 4)
                note("next $times lists $fault")
                repeat(times) { server.failNextList(fault) }
            }
            else -> {
                val fault = RequestFault.entries.random(random)
                note("next watch $fault")
                server.failNextWatch(fault)
            }
        }
        runCurrent()
    }

    /**
     * Two minutes in which every watch fails the same way. The informer backs off: with a backoff from one to 30
     * seconds that is about eight watches, never a loop. A throttled server (429) gets no relist.
     */
    private fun TestScope.storm(random: Random, server: SimulatedApiServer, problems: MutableList<String>, note: (String) -> Unit) {
        val fault = listOf(RequestFault.GONE, RequestFault.INTERNAL_ERROR, RequestFault.TOO_MANY_REQUESTS, RequestFault.CONNECTION_LOST)
            .random(random)
        // A Retry-After longer than the backoff's maximum is cut to it.
        val retryAfter = if (fault == RequestFault.TOO_MANY_REQUESTS) listOf(1, 5, 40).random(random) else 1
        note("storm $fault, Retry-After $retryAfter")
        // Queued list faults would count as lists of the storm.
        server.calm()
        server.retryAfter = retryAfter
        val lists = server.lists
        val watches = server.watches
        server.storm = fault
        server.disturbWatches(StreamFault.CUT)
        advanceTimeBy(2.minutes)
        runCurrent()
        server.storm = null
        server.retryAfter = 1
        val watched = server.watches - watches
        val listed = server.lists - lists
        // The client sends a watch again itself when its connection broke before any answer (RetryPolicy, three
        // attempts), so a storm of lost connections costs up to three requests per watch of the informer.
        val perWatch = if (fault == RequestFault.CONNECTION_LOST) TransportConfig().retry.maxAttempts else 1
        if (watched > 15 * perWatch) problems += "$watched watch requests in a two minute storm of $fault"
        if (retryAfter == 40 && watched > 6) problems += "$watched watch requests in two minutes with Retry-After 40"
        if (fault == RequestFault.TOO_MANY_REQUESTS && listed > PAGES_PER_LIST) {
            problems += "$listed list requests in a storm of 429. The last requests:\n" + server.trace.joinToString("\n")
        }
    }

    /** What a snapshot shows, reduced to what the store compares: name to uid and resource version. */
    private data class Shown(
        val items: Map<String, Version>,
        val state: InformerState,
        val resourceVersion: String?,
        val hasSynced: Boolean,
    )

    private fun <T> Flow<InformerSnapshot<T>>.collectShown(obj: (T) -> KubeObject?): Flow<Shown> =
        flow {
            collect { snapshot ->
                val items = LinkedHashMap<String, Version>()
                for (item in snapshot.items) {
                    val o = obj(item) ?: continue
                    items[o.name.orEmpty()] = Version(o.uid.orEmpty(), o.resourceVersion.orEmpty())
                }
                emit(Shown(items, snapshot.state, snapshot.resourceVersion, snapshot.hasSynced))
            }
        }

    @Test
    fun aQuietCollectionWithoutBookmarksStaysSynced() = runTest {
        // No bookmarks and the default watch timeout of five to ten minutes: the client's watch idle timer of three
        // minutes ends every watch. Each such end is a quiet one, not a failure that counts up for ever.
        val quiet = SimulatedApiServer.Behaviour(watchList = false, bookmarks = false, replays = false)
        val server = SimulatedApiServer(this, Random(3), quiet)
        server.create("a")
        server.create("b")
        val client = KtorKubeClient(
            ClusterConnection(ServerEndpoint.parse("https://kube.example:6443"), TlsConfig(), NoCredentialSource),
            server.engine,
            KubeClientConfig(),
            Random(1),
        )
        val states = ArrayList<InformerState>()
        var items = emptyList<KubeObject>()
        val job = launch {
            client.informer(configMaps.inNamespace("shop"), InformerOptions(), Random(1)).snapshots.collect {
                if (states.lastOrNull() != it.state) states += it.state
                items = it.items
            }
        }
        advanceTimeBy(40.minutes)
        runCurrent()
        assertEquals(listOf(InformerState.Loading, InformerState.Synced), states)
        assertEquals(1, server.lists)
        assertTrue(server.watches in 10..16, "${server.watches} watches in 40 minutes")
        server.create("c")
        advanceTimeBy(InformerOptions().backoff.max * 1.5)
        runCurrent()
        assertEquals(listOf("a", "b", "c"), items.map { it.name })
        job.cancel()
        client.close()
        server.close()
    }

    @Test
    fun theSimulatedServerAnswersAsTheOracleSays() = runTest {
        val server = SimulatedApiServer(this, Random(1), SimulatedApiServer.Behaviour(watchList = true, bookmarks = true, replays = false))
        server.create("a")
        server.create("b")
        server.update("a")
        server.delete("b")
        assertEquals(setOf("a"), server.stateAt(1).keys)
        assertEquals(setOf("a", "b"), server.stateAt(3).keys)
        assertEquals(server.truth(), server.stateAt(4))
        assertEquals(Version("uid-1", "3"), server.truth()["a"])
        server.close()
    }

    private companion object {
        const val SCENARIOS = 500
        const val STEPS = 80

        // A relist of twelve objects with pages of one item: thirteen requests.
        const val PAGES_PER_LIST = 13
    }
}
