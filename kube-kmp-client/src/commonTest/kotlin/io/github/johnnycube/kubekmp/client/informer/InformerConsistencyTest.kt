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
 * watch, list pages that fail, expire or arrive cut short, compactions, bookmarks or none, WatchList served or
 * refused, and, on some servers, replayed changes, duplicated and out of order across objects. Small pages make
 * every list a paged one, and writes land between its pages.
 *
 * Checked:
 * - every snapshot after the first sync shows the collection exactly as it was at the snapshot's resource version,
 *   on servers that do not replay; a replay passes through states that never existed, so there only the end counts;
 * - after the faults stop and ten quiet minutes pass, the informer is synced and its items are the server's: the
 *   same names, uids and resource versions;
 * - in those ten minutes it lists at most twice and watches a bounded number of times: no request loop;
 * - with WatchList asked for, it never lists on a server that has WatchList, and asks a server without it once;
 * - in two minutes in which every watch fails it backs off instead of looping, and a 429 gets no relist;
 * - it never sends a request a server would refuse: a watch without a resource version or from the future, a
 *   list with one, a watch without bookmarks or timeout.
 *
 * A failing scenario prints its seed, its last steps and its last requests; a loop over that seed alone replays it.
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
        val options = InformerOptions(pageLimit = random.nextInt(1, 5), useWatchList = useWatchList, watchTimeoutSeconds = 60..180)
        val context = "seed $seed, $behaviour, useWatchList=$useWatchList, table=$table, pageLimit=${options.pageLimit}"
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
                if (latest?.state != snapshot.state) note("informer ${snapshot.state} at ${snapshot.resourceVersion}")
                latest = snapshot
                val version = snapshot.resourceVersion?.toLongOrNull()
                if (snapshot.hasSynced && !behaviour.replays && problems.size < 5) {
                    if (version == null) {
                        problems += "a synced snapshot without resource version"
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
            runCurrent()
            val lists = server.lists
            val watches = server.watches
            advanceTimeBy(10.minutes)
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
            roll < 65 -> {
                note("wait a minute")
                advanceTimeBy(1.minutes)
            }
            roll < 70 -> server.compact().also { note("compact") }
            roll < 85 -> {
                val fault = StreamFault.entries.random(random)
                note("stream $fault")
                server.disturbWatches(fault)
            }
            roll < 93 -> {
                val fault = RequestFault.entries.random(random)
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
        note("storm $fault")
        // Queued list faults would count as lists of the storm.
        server.calm()
        val lists = server.lists
        val watches = server.watches
        server.storm = fault
        server.disturbWatches(StreamFault.CUT)
        advanceTimeBy(2.minutes)
        runCurrent()
        server.storm = null
        val watched = server.watches - watches
        val listed = server.lists - lists
        if (watched > 15) problems += "$watched watch requests in a two minute storm of $fault"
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
        const val SCENARIOS = 400
        const val STEPS = 80

        // A relist of twelve objects with pages of one item: thirteen requests.
        const val PAGES_PER_LIST = 13
    }
}
