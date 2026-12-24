package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.ResourceVersionMatch
import io.github.johnnycube.kubekmp.core.CredentialProblem
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal fun pod(name: String, version: String, uid: String = "uid-$name", namespace: String? = "shop"): KubeObject {
    val ns = namespace?.let { ""","namespace":"$it"""" } ?: ""
    return KubeObject.parse("""{"kind":"Pod","metadata":{"name":"$name"$ns,"uid":"$uid","resourceVersion":"$version"}}""")
}

class KeyedStoreTest {
    @Test
    fun replaceReturnsRemovedKeysAndSkipsNamelessObjects() {
        val store = KeyedStore(KubeObjectIdentity)
        assertEquals(emptySet(), store.replace(listOf(pod("a", "1"), pod("b", "2"))))
        val removed = store.replace(listOf(pod("b", "3"), KubeObject.parse("""{"metadata":{"resourceVersion":"4"}}""")))
        assertEquals(setOf(ObjectKey("shop", "a")), removed)
        assertEquals(1, store.size)
        assertEquals(1, store.dropped)
    }

    @Test
    fun changesAreDetectedByUidAndResourceVersion() {
        val store = KeyedStore(KubeObjectIdentity)
        assertTrue(store.apply(WatchEvent.Added(pod("a", "1"))))
        assertFalse(store.apply(WatchEvent.Modified(pod("a", "1"))))
        assertTrue(store.apply(WatchEvent.Modified(pod("a", "2"))))
        assertTrue(store.apply(WatchEvent.Modified(pod("a", "2", uid = "recreated"))))
        assertFalse(store.apply(WatchEvent.Bookmark("9")))
        assertTrue(store.apply(WatchEvent.Deleted(pod("a", "3"))))
        assertFalse(store.apply(WatchEvent.Deleted(pod("a", "3"))))
        assertFalse(store.apply(WatchEvent.Added(KubeObject.parse("""{"metadata":{}}"""))))
    }

    @Test
    fun clusterScopedAndNamespacedKeysDoNotCollide() {
        val store = KeyedStore(KubeObjectIdentity)
        store.replace(listOf(pod("a", "1", namespace = null), pod("a", "1", namespace = "x")))
        assertEquals(2, store.size)
    }
}

class InformerMachineTest {
    private val options = InformerOptions(
        backoff = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.0),
        watchTimeoutSeconds = 300..300,
    )
    private val watchListOptions = InformerOptions(
        backoff = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.0),
        watchTimeoutSeconds = 300..300,
        useWatchList = true,
    )

    private fun machine(opts: InformerOptions = options) = InformerMachine(KubeObjectIdentity, opts, Random(7))

    private fun page(vararg items: KubeObject, version: String = "10", next: String? = null) =
        InformerPage(items.toList(), version, next)

    private fun event(e: WatchEvent<KubeObject>) = InformerEvent(e)

    private val transportLost = KubeException.Transport(TransportFailure.ConnectionLost)

    @Test
    fun listsAllPagesThenWatchesFromTheListVersion() {
        val m = machine()
        val first = assertIs<InformerMachine.Command.List>(m.start())
        assertEquals(500, first.options.limit)
        assertEquals(InformerState.Loading, m.state)
        val second = assertIs<InformerMachine.Command.List>(m.onListPage(page(pod("a", "5"), next = "c1")))
        assertEquals("c1", second.options.continueToken)
        assertEquals(0, m.snapshot().items.size)
        val watch = assertIs<InformerMachine.Command.Watch>(m.onListPage(page(pod("b", "6"), version = "11")))
        assertEquals("10", watch.options.resourceVersion)
        assertTrue(watch.options.allowWatchBookmarks)
        assertEquals(300, watch.options.timeoutSeconds)
        assertEquals(InformerState.Synced, m.state)
        assertEquals(listOf("a", "b"), m.snapshot().items.map { it.name })
    }

    @Test
    fun tracksTheResumeVersionFromEventsAndBookmarks() {
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5")))
        assertTrue(m.onWatchEvent(event(WatchEvent.Modified(pod("a", "12")))))
        assertEquals("12", m.resourceVersion)
        assertFalse(m.onWatchEvent(event(WatchEvent.Bookmark("20"))))
        assertEquals("20", m.resourceVersion)
        m.onWatchOpened()
        val rewatch = assertIs<InformerMachine.Command.Watch>(m.onWatchClosed())
        assertEquals("20", rewatch.options.resourceVersion)
    }

    @Test
    fun aWatchThatEndsBeforeItSettledBacksOffWithoutBeingAFailure() {
        // A server or proxy that ends every watch right after an event: without a pause this is a loop of requests.
        val m = machine()
        m.start()
        m.onListPage(page())
        repeat(3) {
            m.onWatchEvent(event(WatchEvent.Bookmark("2$it")))
            val wait = assertIs<InformerMachine.Command.Wait>(m.onWatchClosed())
            assertEquals(1.seconds, wait.delay)
            assertEquals("2$it", assertIs<InformerMachine.Command.Watch>(wait.then).options.resourceVersion)
            assertEquals(InformerState.Synced, m.state)
        }
        m.onWatchOpened()
        m.onWatchEvent(event(WatchEvent.Bookmark("30")))
        assertIs<InformerMachine.Command.Watch>(m.onWatchClosed())
        m.onWatchEvent(event(WatchEvent.Bookmark("31")))
        assertIs<InformerMachine.Command.Wait>(m.onWatchClosed(), "each watch has to settle for itself")
    }

    @Test
    fun aListThatDoesNotMoveOnIsNotAskedInALoop() {
        val m = machine()
        m.start()
        val second = assertIs<InformerMachine.Command.List>(m.onListPage(page(pod("a", "1"), next = "c1")))
        assertEquals("c1", second.options.continueToken)
        val empty = assertIs<InformerMachine.Command.Wait>(m.onListPage(page(next = "c2")))
        assertEquals(1.seconds, empty.delay)
        assertEquals("c2", assertIs<InformerMachine.Command.List>(empty.then).options.continueToken)
        val again = assertIs<InformerMachine.Command.Wait>(m.onListPage(page(pod("b", "2"), next = "c2")))
        assertNull(assertIs<InformerMachine.Command.List>(again.then).options.continueToken, "from the first page")
        assertIs<KubeException.Decode>(assertIs<InformerState.Reconnecting>(m.state).cause)
        m.onListPage(page(pod("z", "3")))
        assertEquals(listOf("z"), m.snapshot().items.map { it.name })
    }

    @Test
    fun aResourceWithoutWatchIsListedAgainAndAgain() {
        val refused = KubeException.Api.fromResponse(405, null)
        assertTrue(refused.isMethodNotAllowed)
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5")))
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(refused, InformerMachine.Phase.WATCH))
        assertEquals(1.minutes, wait.delay)
        assertIs<InformerMachine.Command.List>(wait.then)
        assertEquals(InformerState.Polling(refused), m.state)
        assertEquals(listOf("a"), m.snapshot().items.map { it.name })
        assertTrue(m.snapshot().isStale)
        val before = m.version
        val next = assertIs<InformerMachine.Command.Wait>(m.onListPage(page(pod("b", "6"), version = "11")))
        assertIs<InformerMachine.Command.List>(next.then)
        assertEquals(1.minutes, next.delay)
        assertTrue(m.version > before)
        assertEquals(listOf("b"), m.snapshot().items.map { it.name })
        assertEquals(InformerState.Polling(refused), m.state)
        // A failed list between two of them is a failure like any other, and does not bring the watch back.
        assertIs<InformerMachine.Command.List>(
            assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.LIST)).then,
        )
        assertEquals(InformerState.Reconnecting(1, transportLost), m.state)
        m.onListPage(page())
        assertEquals(InformerState.Polling(refused), m.state)
        // Gone and back: it may be another resource.
        m.onFailure(KubeException.Api.fromResponse(404, null), InformerMachine.Phase.LIST)
        assertIs<InformerMachine.Command.Watch>(m.onListPage(page()))
    }

    @Test
    fun aListRefusedWith405IsAnOrdinaryFailure() {
        val m = machine()
        m.start()
        val refused = KubeException.Api.fromResponse(405, null)
        m.onFailure(refused, InformerMachine.Phase.LIST)
        assertEquals(InformerState.Reconnecting(1, refused), m.state)
    }

    @Test
    fun aWatchListRefusedWith405FallsBackToAListFirst() {
        val m = machine(watchListOptions)
        m.start()
        val refused = KubeException.Api.fromResponse(405, null)
        assertIs<InformerMachine.Command.List>(m.onFailure(refused, InformerMachine.Phase.WATCH))
        assertEquals(InformerState.Loading, m.state)
        assertIs<InformerMachine.Command.Watch>(m.onListPage(page()))
        m.onFailure(refused, InformerMachine.Phase.WATCH)
        assertEquals(InformerState.Polling(refused), m.state)
    }

    @Test
    fun withoutCredentialsForTheMomentTheInformerKeepsTrying() {
        // The identity provider is out of reach together with the cluster: a phone without network.
        val offline = KubeException.Unauthenticated(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, "offline", transportLost)
        val m = machine()
        m.start()
        val list = assertIs<InformerMachine.Command.Wait>(m.onFailure(offline, InformerMachine.Phase.LIST))
        assertIs<InformerMachine.Command.List>(list.then)
        m.onListPage(page(pod("a", "5"), version = "10"))
        val watch = assertIs<InformerMachine.Command.Wait>(m.onFailure(offline, InformerMachine.Phase.WATCH))
        assertEquals("10", assertIs<InformerMachine.Command.Watch>(watch.then).options.resourceVersion)
        assertEquals(InformerState.Reconnecting(2, offline), m.state)
        assertEquals(listOf("a"), m.snapshot().items.map { it.name })
    }

    @Test
    fun credentialsThatOnlyAPersonCanFixStopTheInformer() {
        val forGood = setOf(
            CredentialProblem.MALFORMED_TOKEN,
            CredentialProblem.SERVER_NOT_CONFIRMED,
            CredentialProblem.CA_CHANGED,
            CredentialProblem.CA_NOT_VERIFIED,
            CredentialProblem.NOT_HTTPS,
        )
        for (problem in CredentialProblem.entries) {
            val error = KubeException.Unauthenticated(UnauthenticatedReason.CREDENTIALS_UNAVAILABLE, "no", problem = problem)
            for (phase in InformerMachine.Phase.entries) {
                val m = machine()
                m.start()
                val next = m.onFailure(error, phase)
                if (problem in forGood) {
                    assertEquals(InformerMachine.Command.Stop, next, "$problem")
                    assertEquals(InformerState.Unauthenticated(error), m.state)
                } else {
                    assertIs<InformerMachine.Command.Wait>(next, "$problem")
                    assertEquals(InformerState.Reconnecting(1, error), m.state)
                }
            }
        }
    }

    @Test
    fun aWatchThatEndsWithoutEventsBacksOff() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val wait = assertIs<InformerMachine.Command.Wait>(m.onWatchClosed())
        assertEquals(1.seconds, wait.delay)
        assertIs<InformerMachine.Command.Watch>(wait.then)
    }

    @Test
    fun goneDuringWatchRelistsImmediatelyAndReportsRemovedKeys() {
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5"), pod("b", "6")))
        val relist = m.onFailure(KubeException.Api.fromWatchError(KubeStatus(code = 410)), InformerMachine.Phase.WATCH)
        assertIs<InformerMachine.Command.List>(relist)
        assertTrue(m.snapshot().isStale)
        m.onListPage(page(pod("b", "7"), version = "30"))
        assertEquals(setOf(ObjectKey("shop", "a")), m.lastRemovedKeys)
        assertEquals(InformerState.Synced, m.state)
        assertFalse(m.snapshot().isStale)
    }

    @Test
    fun otherStreamErrorsRelistWithBackoff() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val wait = assertIs<InformerMachine.Command.Wait>(
            m.onFailure(KubeException.Api.fromWatchError(KubeStatus(code = 500)), InformerMachine.Phase.WATCH),
        )
        assertIs<InformerMachine.Command.List>(wait.then)
    }

    @Test
    fun expiredContinueTokenRestartsTheListFromTheFirstPage() {
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "1"), next = "c1"))
        val expired = KubeException.Api.fromResponse(410, null)
        val restart = assertIs<InformerMachine.Command.List>(m.onFailure(expired, InformerMachine.Phase.LIST))
        assertNull(restart.options.continueToken)
        m.onListPage(page(pod("z", "2")))
        assertEquals(listOf("z"), m.snapshot().items.map { it.name })
    }

    @Test
    fun transportFailuresDuringWatchRewatchFromTheLastVersionWithGrowingBackoff() {
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5")))
        val first = assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH))
        assertEquals(1.seconds, first.delay)
        assertEquals("10", assertIs<InformerMachine.Command.Watch>(first.then).options.resourceVersion)
        val second = assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH))
        assertEquals(2.seconds, second.delay)
        val state = assertIs<InformerState.Reconnecting>(m.state)
        assertEquals(2, state.attempt)
        assertEquals(listOf("a"), m.snapshot().items.map { it.name })
        assertTrue(m.snapshot().isStale)
        m.onWatchEvent(event(WatchEvent.Bookmark("11")))
        assertEquals(InformerState.Synced, m.state)
        val third = assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH))
        assertEquals(1.seconds, third.delay)
    }

    @Test
    fun goneOnEveryWatchRelistsAtOnceOnlyTheFirstTime() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val gone = KubeException.Api.fromWatchError(KubeStatus(code = 410))
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
        // A relist that works proves nothing about the watch: a server that answers every watch with 410 gets
        // relists with growing backoff, not a loop.
        m.onListPage(page(version = "20"))
        val second = assertIs<InformerMachine.Command.Wait>(m.onFailure(gone, InformerMachine.Phase.WATCH))
        assertEquals(2.seconds, second.delay)
        assertIs<InformerMachine.Command.List>(second.then)
        m.onListPage(page(version = "30"))
        assertEquals(4.seconds, assertIs<InformerMachine.Command.Wait>(m.onFailure(gone, InformerMachine.Phase.WATCH)).delay)
        // An event shows the watch works: the next 410 relists at once again.
        m.onListPage(page(version = "40"))
        m.onWatchEvent(event(WatchEvent.Bookmark("41")))
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
    }

    @Test
    fun theFirstGoneAfterAnOutageRelistsAtOnce() {
        // Five lost connections leave the backoff at its maximum; a 410 after them still means the data is too
        // old to resume, and waiting the backoff first only keeps it stale for longer.
        val m = machine()
        m.start()
        m.onListPage(page())
        repeat(5) { m.onFailure(transportLost, InformerMachine.Phase.WATCH) }
        val gone = KubeException.Api.fromWatchError(KubeStatus(code = 410))
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
    }

    @Test
    fun theFirstGoneAfterThrottlingRelistsAtOnce() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val throttled = KubeException.Api.fromResponse(429, null, "1")
        repeat(2) { assertIs<InformerMachine.Command.Wait>(m.onFailure(throttled, InformerMachine.Phase.WATCH)) }
        val gone = KubeException.Api.fromWatchError(KubeStatus(code = 410))
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
    }

    @Test
    fun aLastingWatchResetsTheBackoff() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val delays = (1..3).map { assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH)).delay }
        assertEquals(listOf(1.seconds, 2.seconds, 4.seconds), delays)
        m.onWatchOpened()
        m.onWatchLasted()
        assertEquals(1.seconds, assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH)).delay)
        assertEquals(InformerState.Reconnecting(1, transportLost), m.state)
    }

    @Test
    fun theIdleEndOfALastingWatchIsAQuietEnd() {
        // A quiet collection on a server without bookmarks: the client's idle timer ends every watch.
        val idle = KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE))
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5"), version = "10"))
        val before = m.version
        repeat(10) {
            m.onWatchOpened()
            m.onWatchLasted()
            val next = assertIs<InformerMachine.Command.Wait>(m.onFailure(idle, InformerMachine.Phase.WATCH))
            assertEquals(1.seconds, next.delay)
            assertEquals("10", assertIs<InformerMachine.Command.Watch>(next.then).options.resourceVersion)
        }
        assertEquals(InformerState.Synced, m.state)
        assertEquals(before, m.version)
        // A watch that went idle before it lasted is a failure as before.
        assertIs<InformerMachine.Command.Wait>(m.onFailure(idle, InformerMachine.Phase.WATCH))
        assertEquals(InformerState.Reconnecting(1, idle), m.state)
    }

    @Test
    fun theIdleEndOfAWatchOnAServerWithBookmarksIsAFailure() {
        // A server that sent a bookmark sends one about once a minute: a silent watch is a dead connection.
        val idle = KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE))
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5"), version = "10"))
        m.onWatchEvent(event(WatchEvent.Bookmark("11")))
        m.onWatchLasted()
        val next = assertIs<InformerMachine.Command.Wait>(m.onFailure(idle, InformerMachine.Phase.WATCH))
        assertEquals("11", assertIs<InformerMachine.Command.Watch>(next.then).options.resourceVersion)
        assertEquals(InformerState.Reconnecting(1, idle), m.state)
    }

    @Test
    fun theInitialEventsEndIsNoSignOfBookmarks() {
        val idle = KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE))
        val m = machine(watchListOptions)
        m.start()
        m.onWatchEvent(event(WatchEvent.Bookmark("3", initialEventsEnd = true)))
        m.onWatchLasted()
        m.onFailure(idle, InformerMachine.Phase.WATCH)
        assertEquals(InformerState.Synced, m.state)
    }

    @Test
    fun goneAfterALastingWatchRelistsAtOnce() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val gone = KubeException.Api.fromWatchError(KubeStatus(code = 410))
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
        m.onListPage(page(version = "20"))
        m.onWatchLasted()
        assertIs<InformerMachine.Command.List>(m.onFailure(gone, InformerMachine.Phase.WATCH))
    }

    @Test
    fun aWatchRefusedAfterEveryListBacksOffLongerEachTime() {
        val m = machine()
        m.start()
        val refused = KubeException.Api.fromResponse(500, null)
        val delays = (1..4).map {
            m.onListPage(page())
            assertIs<InformerMachine.Command.Wait>(m.onFailure(refused, InformerMachine.Phase.WATCH)).delay
        }
        assertEquals(listOf(1.seconds, 2.seconds, 4.seconds, 8.seconds), delays)
        assertEquals(4, assertIs<InformerState.Reconnecting>(m.state).attempt)
    }

    @Test
    fun tooManyRequestsOnAWatchRewatchesFromTheSameVersionAfterRetryAfter() {
        val m = machine()
        m.start()
        m.onListPage(page(version = "10"))
        m.onWatchEvent(event(WatchEvent.Bookmark("12")))
        val throttled = KubeException.Api.fromResponse(429, null, "3")
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(throttled, InformerMachine.Phase.WATCH))
        assertEquals(3.seconds, wait.delay)
        assertEquals("12", assertIs<InformerMachine.Command.Watch>(wait.then).options.resourceVersion)
        // Without Retry-After the backoff decides.
        val again =
            assertIs<InformerMachine.Command.Wait>(m.onFailure(KubeException.Api.fromResponse(429, null), InformerMachine.Phase.WATCH))
        assertEquals(2.seconds, again.delay)
        assertIs<InformerMachine.Command.Watch>(again.then)
    }

    @Test
    fun parkedRetriesAreJittered() {
        val jittered = InformerOptions(backoff = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.2), parkedRetry = 1.minutes)
        val forbidden = KubeException.Api.fromResponse(403, null)
        val delays = (1..20).map { seed ->
            val m = InformerMachine(KubeObjectIdentity, jittered, Random(seed))
            m.start()
            assertIs<InformerMachine.Command.Wait>(m.onFailure(forbidden, InformerMachine.Phase.LIST)).delay
        }
        assertTrue(delays.all { it in 48.seconds..72.seconds }, delays.toString())
        assertTrue(delays.toSet().size > 10, "informers that were refused together retry together: $delays")
    }

    @Test
    fun aResumedWatchIsSyncedWhenTheServerAcceptsItWithoutResettingTheBackoff() {
        val m = machine()
        m.start()
        m.onListPage(page(pod("a", "5")))
        assertFalse(m.onWatchOpened())
        m.onFailure(transportLost, InformerMachine.Phase.WATCH)
        assertTrue(m.onWatchOpened())
        assertEquals(InformerState.Synced, m.state)
        assertFalse(m.snapshot().isStale)
        assertEquals(2.seconds, assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH)).delay)
    }

    @Test
    fun anOpenedWatchListIsNotSyncedBeforeItsInitialEventsEnd() {
        val m = machine(watchListOptions)
        m.start()
        assertFalse(m.onWatchOpened())
        assertEquals(InformerState.Loading, m.state)
        m.onWatchEvent(event(WatchEvent.Bookmark("3", initialEventsEnd = true)))
        m.onFailure(KubeException.Api.fromWatchError(KubeStatus(code = 410)), InformerMachine.Phase.WATCH)
        assertFalse(m.onWatchOpened())
        assertIs<InformerState.Reconnecting>(m.state)
    }

    @Test
    fun backoffIsCapped() {
        val m = machine()
        m.start()
        repeat(10) { m.onFailure(KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.CONNECT)), InformerMachine.Phase.LIST) }
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.LIST))
        assertEquals(8.seconds, wait.delay)
    }

    @Test
    fun forbiddenAndNotFoundParkTheInformer() {
        val m = machine()
        m.start()
        val forbidden = KubeException.Api.fromResponse(403, null)
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(forbidden, InformerMachine.Phase.LIST))
        assertEquals(1.minutes, wait.delay)
        assertEquals(InformerState.Forbidden(forbidden), m.state)
        val notFound = KubeException.Api.fromResponse(404, null)
        m.onFailure(notFound, InformerMachine.Phase.WATCH)
        assertEquals(InformerState.NotFound(notFound), m.state)
    }

    @Test
    fun unauthenticatedStops() {
        for (reason in listOf(UnauthenticatedReason.LOGIN_REQUIRED, UnauthenticatedReason.REJECTED)) {
            val m = machine()
            m.start()
            val error = KubeException.Unauthenticated(reason)
            assertEquals(InformerMachine.Command.Stop, m.onFailure(error, InformerMachine.Phase.LIST))
            assertEquals(InformerState.Unauthenticated(error), m.state)
        }
    }

    @Test
    fun watchListTakesTheVersionOnlyFromTheInitialEventsEndBookmark() {
        val m = machine(watchListOptions)
        val start = assertIs<InformerMachine.Command.Watch>(m.start())
        assertEquals(true, start.options.sendInitialEvents)
        assertEquals(ResourceVersionMatch.NOT_OLDER_THAN, start.options.resourceVersionMatch)
        assertFalse(m.onWatchEvent(event(WatchEvent.Added(pod("a", "3")))))
        assertFalse(m.onWatchEvent(event(WatchEvent.Added(pod("b", "9")))))
        assertFalse(m.onWatchEvent(event(WatchEvent.Bookmark("5"))))
        assertNull(m.resourceVersion)
        assertEquals(InformerState.Loading, m.state)
        assertTrue(m.onWatchEvent(event(WatchEvent.Bookmark("12", initialEventsEnd = true))))
        assertEquals("12", m.resourceVersion)
        assertEquals(InformerState.Synced, m.state)
        assertEquals(listOf("a", "b"), m.snapshot().items.map { it.name })
        m.onWatchEvent(event(WatchEvent.Added(pod("c", "13"))))
        assertEquals("13", m.resourceVersion)
    }

    @Test
    fun watchListBrokenBeforeTheEndRestartsAndRejectedWatchListFallsBack() {
        val m = machine(watchListOptions)
        m.start()
        m.onWatchEvent(event(WatchEvent.Added(pod("a", "3"))))
        val restart = assertIs<InformerMachine.Command.Wait>(m.onFailure(transportLost, InformerMachine.Phase.WATCH))
        assertEquals(true, assertIs<InformerMachine.Command.Watch>(restart.then).options.sendInitialEvents)
        val fallback = m.onFailure(KubeException.Api.fromResponse(422, null), InformerMachine.Phase.WATCH)
        assertIs<InformerMachine.Command.List>(fallback)
        m.onListPage(page(pod("a", "4")))
        val serverError = KubeException.Api.fromResponse(500, null)
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(serverError, InformerMachine.Phase.WATCH))
        assertIs<InformerMachine.Command.List>(wait.then)
    }

    @Test
    fun tableColumnsArePublishedAndChangeTheVersion() {
        val m = InformerMachine(TableRowIdentity, options, Random(1))
        m.start()
        val columns = listOf(TableColumn("Name", "string"))
        m.onListPage(InformerPage(emptyList(), "1", null, columns))
        assertEquals(columns, m.snapshot().columns)
        val before = m.version
        val wider = columns + TableColumn("Age", "date")
        assertTrue(m.onWatchEvent(InformerEvent(WatchEvent.Bookmark("2"), wider)))
        assertTrue(m.version > before)
        assertEquals(wider, m.snapshot().columns)
    }

    @Test
    fun anAnswerPastALimitParksTheInformerAndListsAgain() {
        // Asking again at once gets the same answer: a watch from the same version would stop at the same event for ever.
        for (error in listOf(
            KubeException.Decode("The watch frame nests deeper than 256 levels", overLimit = true),
            KubeException.Transport(TransportFailure.ResponseTooLarge(SizeLimit.WATCH_LINE, 8)),
        )) {
            for (phase in InformerMachine.Phase.entries) {
                val m = machine()
                m.start()
                m.onListPage(page(pod("a", "5"), version = "10"))
                val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(error, phase))
                assertEquals(1.minutes, wait.delay, "$error in $phase")
                assertIs<InformerMachine.Command.List>(wait.then)
                assertEquals(InformerState.OverLimit(error), m.state)
                assertEquals(listOf("a"), m.snapshot().items.map { it.name })
                assertTrue(m.snapshot().isStale)
                m.onListPage(page(pod("a", "12"), version = "12"))
                assertEquals(InformerState.Synced, m.state)
            }
        }
    }

    @Test
    fun anAnswerThatIsNoJsonIsTriedAgainAsALostConnection() {
        val m = machine()
        m.start()
        m.onListPage(page())
        val broken = KubeException.Decode("The watch frame is not valid JSON")
        val wait = assertIs<InformerMachine.Command.Wait>(m.onFailure(broken, InformerMachine.Phase.WATCH))
        assertEquals(1.seconds, wait.delay)
        assertIs<InformerMachine.Command.Watch>(wait.then)
        assertEquals(InformerState.Reconnecting(1, broken), m.state)
    }
}
