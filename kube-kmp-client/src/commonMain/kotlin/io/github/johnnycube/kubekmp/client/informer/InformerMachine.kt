package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import kotlinx.coroutines.flow.Flow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Where an informer stands. Shown to the user as a banner or badge. */
public sealed interface InformerState {
    /** The first list is running; there is no data yet. */
    public data object Loading : InformerState

    /** The data is current: listed and the watch is running. */
    public data object Synced : InformerState

    /**
     * The connection failed; the informer retries with backoff. Data from the last sync is kept but stale
     * (see [InformerSnapshot.isStale]). [attempt] counts failures since the last success.
     */
    public class Reconnecting(public val attempt: Int, public val cause: KubeException) : InformerState {
        override fun equals(other: Any?): Boolean = other is Reconnecting && other.attempt == attempt && other.cause == cause

        override fun hashCode(): Int {
            var result = attempt.hashCode()
            result = 31 * result + cause.hashCode()
            return result
        }

        override fun toString(): String = "Reconnecting(attempt=$attempt, cause=$cause)"
    }

    /** RBAC denies list or watch. The informer retries rarely, because permissions can change. */
    public class Forbidden(public val error: KubeException.Api) : InformerState {
        override fun equals(other: Any?): Boolean = other is Forbidden && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "Forbidden(error=$error)"
    }

    /** The resource does not exist (any more), for example a deleted CRD. The informer retries rarely. */
    public class NotFound(public val error: KubeException.Api) : InformerState {
        override fun equals(other: Any?): Boolean = other is NotFound && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "NotFound(error=$error)"
    }

    /** No usable credentials. Terminal: the snapshot flow completes after this state. */
    public class Unauthenticated(public val error: KubeException.Unauthenticated) : InformerState {
        override fun equals(other: Any?): Boolean = other is Unauthenticated && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "Unauthenticated(error=$error)"
    }
}

/** One consistent view of a collection. */
public class InformerSnapshot<out T>(
    /** Items in insertion order. */
    public val items: List<T>,
    /** Where the informer stands. */
    public val state: InformerState,
    /** Resource version the data corresponds to, if known. */
    public val resourceVersion: String?,
    /** Table columns for Table informers; empty for object informers. */
    public val columns: List<TableColumn> = emptyList(),
    /** True once the first sync completed. */
    public val hasSynced: Boolean = false,
) {
    /** True when data from an earlier sync is shown while the informer is not synced. */
    public val isStale: Boolean get() = hasSynced && state != InformerState.Synced

    override fun equals(other: Any?): Boolean = other is InformerSnapshot<*> &&
        other.items == items &&
        other.state == state &&
        other.resourceVersion == resourceVersion &&
        other.columns == columns &&
        other.hasSynced == hasSynced

    override fun hashCode(): Int {
        var result = items.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + columns.hashCode()
        result = 31 * result + hasSynced.hashCode()
        return result
    }

    override fun toString(): String = "InformerSnapshot(items=$items, state=$state, resourceVersion=$resourceVersion, columns=$columns, " +
        "hasSynced=$hasSynced)"
}

/** One page of the list an informer starts from. */
public class InformerPage<out T>(
    /** Items of the page. */
    public val items: List<T>,
    /** Resource version of the list. */
    public val resourceVersion: String?,
    /** Token for the next page. */
    public val continueToken: String?,
    /** Table columns, for Table sources. */
    public val columns: List<TableColumn> = emptyList(),
) {
    override fun equals(other: Any?): Boolean = other is InformerPage<*> &&
        other.items == items &&
        other.resourceVersion == resourceVersion &&
        other.continueToken == continueToken &&
        other.columns == columns

    override fun hashCode(): Int {
        var result = items.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + continueToken.hashCode()
        result = 31 * result + columns.hashCode()
        return result
    }

    override fun toString(): String = "InformerPage(items=$items, resourceVersion=$resourceVersion, continueToken=$continueToken, " +
        "columns=$columns)"
}

/** One watch event for an informer, with the Table columns in force for Table sources. */
public class InformerEvent<out T>(
    /** The event. */
    public val event: WatchEvent<T>,
    /** Table columns, empty for object sources. */
    public val columns: List<TableColumn> = emptyList(),
) {
    override fun equals(other: Any?): Boolean = other is InformerEvent<*> && other.event == event && other.columns == columns

    override fun hashCode(): Int {
        var result = event.hashCode()
        result = 31 * result + columns.hashCode()
        return result
    }

    override fun toString(): String = "InformerEvent(event=$event, columns=$columns)"
}

/** What an informer lists and watches. Adapters exist for objects and for Tables on top of `KubeClient`. */
public interface InformerSource<T> {
    /** One page. Throws [KubeException]. */
    public suspend fun list(options: ListOptions): InformerPage<T>

    /**
     * A cold watch, with the semantics of `KubeClient.watch`. The informer gives the flow a
     * [io.github.johnnycube.kubekmp.client.WatchOpenListener] with `flowOn`. A source that calls the listener when
     * the server accepted the watch, as the adapters over `KtorKubeClient` do, lets the informer show a resumed
     * watch as synced a moment later, before its first event; without, it shows reconnecting until then. The
     * informer heeds only the first call per watch, so a source that opens other watches before its own must
     * hide the listener from them (see the listener's documentation).
     */
    public fun watch(options: WatchOptions): Flow<InformerEvent<T>>
}

/** Settings of an informer. */
public class InformerOptions(
    /** Label selector of list and watch. */
    public val labelSelector: String? = null,
    /** Field selector of list and watch. */
    public val fieldSelector: String? = null,
    /** Page size of the list. */
    public val pageLimit: Int = KubeLimits.DEFAULT_PAGE_LIMIT,
    /**
     * Start with a WatchList (`sendInitialEvents=true`) instead of list then watch. Falls back to list then
     * watch for the informer's lifetime when the server rejects it with 400 or 422.
     */
    public val useWatchList: Boolean = false,
    /** Backoff after failures. */
    public val backoff: Backoff = Backoff(initial = 1.seconds, max = 30.seconds),
    /** Delay before retrying after 403 or 404, varied by the jitter of [backoff]. */
    public val parkedRetry: Duration = 1.minutes,
    /** Server-side watch timeout, chosen at random from this range per watch so clients do not reconnect in step. */
    public val watchTimeoutSeconds: IntRange = 300..600,
) {
    init {
        require(pageLimit > 0) { "pageLimit must be positive" }
        require(!watchTimeoutSeconds.isEmpty() && watchTimeoutSeconds.first > 0) { "watchTimeoutSeconds must be a positive range" }
        require(parkedRetry.isPositive()) { "parkedRetry must be positive" }
    }

    override fun equals(other: Any?): Boolean = other is InformerOptions &&
        other.labelSelector == labelSelector &&
        other.fieldSelector == fieldSelector &&
        other.pageLimit == pageLimit &&
        other.useWatchList == useWatchList &&
        other.backoff == backoff &&
        other.parkedRetry == parkedRetry &&
        other.watchTimeoutSeconds == watchTimeoutSeconds

    override fun hashCode(): Int {
        var result = labelSelector.hashCode()
        result = 31 * result + fieldSelector.hashCode()
        result = 31 * result + pageLimit.hashCode()
        result = 31 * result + useWatchList.hashCode()
        result = 31 * result + backoff.hashCode()
        result = 31 * result + parkedRetry.hashCode()
        result = 31 * result + watchTimeoutSeconds.hashCode()
        return result
    }

    override fun toString(): String = "InformerOptions(labelSelector=$labelSelector, fieldSelector=$fieldSelector, pageLimit=$pageLimit, " +
        "useWatchList=$useWatchList, backoff=$backoff, parkedRetry=$parkedRetry, watchTimeoutSeconds=$watchTimeoutSeconds)"
}

/**
 * The informer as a pure state machine: inputs are the results of list and watch calls, outputs are the next
 * [Command] and a new [version] whenever the visible snapshot changed. It performs no I/O and has no clock;
 * randomness for jitter is injected. [Informer] runs it against an [InformerSource].
 *
 * Rules:
 * - List pages are collected and applied in one [KeyedStore.replace] when the last page arrives.
 * - The resume version is explicit: the list's version, then the version of each event and bookmark. During
 *   the initial events of a WatchList no version is taken from events; only the initial-events-end bookmark
 *   sets it, because the events carry the versions of individual objects, not of the collection.
 * - 410 Gone during a watch, or any `ERROR` in the stream: relist (WatchList: restart the initial events).
 *   410 on a continue token: restart the list from the first page. Only the first 410 since the last watch event
 *   or lasting watch relists at once, whatever failed before it; later ones back off, so a server that answers
 *   every watch with 410 is not relisted in a loop.
 * - Transport failures during a watch: re-watch from the resume version after backoff, keeping the data.
 * - 429 on a watch: re-watch from the resume version after backoff, or after `Retry-After` when that is longer (at
 *   most the backoff's maximum). A throttled server gets no relist. Other API errors of a watch relist after backoff.
 * - A watch that ends normally re-watches at once; one that ends without any event backs off first.
 * - A watch that resumes after a failure counts as synced once the server kept it open for a moment
 *   ([onWatchOpened]); a 2xx alone is not enough, because the server may still send an `ERROR` event at once.
 * - A watch that stays open for a minute ([onWatchLasted]) resets the backoff, even without events. When such a
 *   watch ends by the client's watch idle timeout and the informer has never had a bookmark outside the initial
 *   events of a WatchList, the server sends none: a quiet collection there is silent for longer than the idle
 *   timeout, so the informer re-watches from the resume version and stays synced, as after a normal end. Once a
 *   bookmark arrived, the server sends one about once a minute, so a silent watch is a dead connection and its
 *   idle end a failure like any other.
 * - 403 and 404 park the informer and retry after [InformerOptions.parkedRetry], with the backoff's jitter.
 *   Unauthenticated stops it.
 * - Backoff grows with consecutive failures and resets only when a watch delivers an event or bookmark, or
 *   lasts: a list that works while every watch fails does not reset it.
 */
public class InformerMachine<T>(
    private val identity: ItemIdentity<T>,
    private val options: InformerOptions = InformerOptions(),
    private val random: Random = Random.Default,
) {
    /** What the runner does next. */
    public sealed interface Command {
        /** Call list with [options]. */
        public class List(public val options: ListOptions) : Command {
            override fun equals(other: Any?): Boolean = other is List && other.options == options

            override fun hashCode(): Int = options.hashCode()

            override fun toString(): String = "List(options=$options)"
        }

        /** Open a watch with [options]. */
        public class Watch(public val options: WatchOptions) : Command {
            override fun equals(other: Any?): Boolean = other is Watch && other.options == options

            override fun hashCode(): Int = options.hashCode()

            override fun toString(): String = "Watch(options=$options)"
        }

        /** Wait [delay], then do [then]. */
        public class Wait(public val delay: Duration, public val then: Command) : Command {
            override fun equals(other: Any?): Boolean = other is Wait && other.delay == delay && other.then == then

            override fun hashCode(): Int {
                var result = delay.hashCode()
                result = 31 * result + then.hashCode()
                return result
            }

            override fun toString(): String = "Wait(delay=$delay, then=$then)"
        }

        /** Stop; the informer is finished. */
        public data object Stop : Command
    }

    /** Phase in which a failure happened. */
    public enum class Phase {
        /** A list call. */
        LIST,

        /** A watch call or its stream. */
        WATCH,
    }

    private val store = KeyedStore(identity)
    private var pendingPages: MutableList<T>? = null
    private var pendingVersion: String? = null
    private var initialEvents: KeyedStore<T>? = null
    private var watchListSupported = options.useWatchList
    private var eventsInWatch = 0
    private var failures = 0
    private var gones = 0
    private var watchLasted = false
    private var bookmarksSeen = false

    /** Current state. */
    public var state: InformerState = InformerState.Loading
        private set

    /** Version to resume a watch from, or null before the first sync. */
    public var resourceVersion: String? = null
        private set

    /** Table columns in force. */
    public var columns: List<TableColumn> = emptyList()
        private set

    /** True once a sync completed. */
    public var hasSynced: Boolean = false
        private set

    /** Increases on every change of the visible snapshot: items, state or columns. */
    public var version: Long = 0
        private set

    /** Keys removed by the last relist, for consumers that animate removals. */
    public var lastRemovedKeys: Set<ObjectKey> = emptySet()
        private set

    /** The current snapshot. O(n): call it only when publishing. */
    public fun snapshot(): InformerSnapshot<T> = InformerSnapshot(store.snapshot(), state, resourceVersion, columns, hasSynced)

    /** The first command. */
    public fun start(): Command = restart()

    /** A list page arrived. */
    public fun onListPage(page: InformerPage<T>): Command {
        val pages = pendingPages ?: ArrayList<T>().also {
            pendingPages = it
            pendingVersion = page.resourceVersion
        }
        pages += page.items
        if (page.columns.isNotEmpty()) setColumns(page.columns)
        page.continueToken?.let { return Command.List(listOptions().nextPage(it)) }
        pendingPages = null
        lastRemovedKeys = store.replace(pages)
        resourceVersion = pendingVersion
        markSynced()
        return watchFrom(resourceVersion)
    }

    /** A watch event arrived. Returns true when the visible snapshot changed. */
    public fun onWatchEvent(event: InformerEvent<T>): Boolean {
        val before = version
        eventsInWatch++
        failures = 0
        gones = 0
        if (event.columns.isNotEmpty()) setColumns(event.columns)
        val initial = initialEvents
        if (initial != null) {
            val payload = event.event
            if (payload is WatchEvent.Bookmark) {
                if (payload.initialEventsEnd) {
                    initialEvents = null
                    lastRemovedKeys = store.replace(initial.snapshot())
                    resourceVersion = payload.resourceVersion
                    markSynced()
                }
            } else {
                initial.apply(payload)
            }
            return version != before
        }
        if (event.event is WatchEvent.Bookmark) bookmarksSeen = true
        if (store.apply(event.event)) version++
        when (val payload = event.event) {
            is WatchEvent.Bookmark -> resourceVersion = payload.resourceVersion
            is WatchEvent.Added -> versionOf(payload.obj)?.let { resourceVersion = it }
            is WatchEvent.Modified -> versionOf(payload.obj)?.let { resourceVersion = it }
            is WatchEvent.Deleted -> versionOf(payload.obj)?.let { resourceVersion = it }
        }
        if (state != InformerState.Synced) markSynced()
        return version != before
    }

    /**
     * The server accepted the watch (see [io.github.johnnycube.kubekmp.client.WatchOpenListener]) and kept it open
     * for [WATCH_SETTLE] without an error. Returns true when the visible snapshot changed: a watch that resumes
     * from the resume version after a failure makes the data current again, so the state is
     * [InformerState.Synced] before the first event, which on a quiet collection may take minutes. Changes nothing
     * during the initial events of a WatchList, and leaves the backoff as it is: only an event or
     * [onWatchLasted] shows that the watch also lasts.
     */
    public fun onWatchOpened(): Boolean {
        if (initialEvents != null || !hasSynced || resourceVersion == null || state !is InformerState.Reconnecting) return false
        markSynced()
        return true
    }

    /**
     * The watch has been open for a minute (see [LASTING_WATCH]). Resets the backoff, as an event does: a quiet
     * collection on a server without bookmarks may send nothing for longer than the watch idle timeout, and its
     * watches must not count as failures for ever. Changes nothing visible. On a server that has sent a bookmark,
     * the idle end of the watch still counts as a failure.
     */
    public fun onWatchLasted() {
        failures = 0
        gones = 0
        watchLasted = true
    }

    /** The watch ended without error (server timeout). */
    public fun onWatchClosed(): Command {
        val hadEvents = eventsInWatch > 0
        eventsInWatch = 0
        watchLasted = false
        if (initialEvents != null) {
            initialEvents = null
            return backoffThen(restart())
        }
        val next = watchFrom(resourceVersion)
        return if (hadEvents) next else backoffThen(next)
    }

    /** A call failed with [error] in [phase]. */
    public fun onFailure(error: KubeException, phase: Phase): Command {
        val hadEvents = eventsInWatch > 0
        eventsInWatch = 0
        // Without bookmarks a quiet collection outlasts the idle timer; with them, silence means a dead connection.
        val quietEnd = watchLasted && !bookmarksSeen && phase == Phase.WATCH && error is KubeException.Transport &&
            error.failure == TransportFailure.Timeout(TimeoutPhase.WATCH_IDLE)
        watchLasted = false
        val wasInitialEvents = initialEvents != null
        initialEvents = null
        pendingPages = null
        if (error is KubeException.Unauthenticated) {
            setState(InformerState.Unauthenticated(error))
            return Command.Stop
        }
        if (error is KubeException.Api) {
            when {
                error.isForbidden -> return park(InformerState.Forbidden(error))
                error.isNotFound -> return park(InformerState.NotFound(error))
                wasInitialEvents && (error.isBadRequest || error.isInvalid) -> {
                    watchListSupported = false
                    return restart()
                }
            }
        }
        if (quietEnd && !wasInitialEvents && resourceVersion != null && state == InformerState.Synced) {
            val next = watchFrom(resourceVersion)
            return if (hadEvents) next else backoffThen(next)
        }
        failures++
        setState(InformerState.Reconnecting(failures, error))
        val gone = error is KubeException.Api && error.isGone
        if (gone) gones++
        val goneOnce = gone && gones == 1
        val throttled = error is KubeException.Api && error.isTooManyRequests
        return when {
            phase == Phase.LIST -> if (goneOnce) restart() else backoffThen(restart(), error)
            throttled && !wasInitialEvents && resourceVersion != null -> backoffThen(watchFrom(resourceVersion), error)
            error is KubeException.Api -> if (goneOnce) restart() else backoffThen(restart(), error)
            wasInitialEvents || resourceVersion == null -> backoffThen(restart())
            else -> backoffThen(watchFrom(resourceVersion))
        }
    }

    private fun restart(): Command {
        pendingPages = null
        if (watchListSupported) {
            initialEvents = KeyedStore(identity)
            return Command.Watch(
                WatchOptions.initialEvents(options.labelSelector, options.fieldSelector, watchTimeout()),
            )
        }
        return Command.List(listOptions())
    }

    private fun watchFrom(version: String?): Command = Command.Watch(
        WatchOptions(
            labelSelector = options.labelSelector,
            fieldSelector = options.fieldSelector,
            resourceVersion = version,
            allowWatchBookmarks = true,
            timeoutSeconds = watchTimeout(),
        ),
    )

    private fun listOptions() = ListOptions(
        labelSelector = options.labelSelector,
        fieldSelector = options.fieldSelector,
        limit = options.pageLimit,
    )

    private fun park(newState: InformerState): Command {
        failures = 0
        setState(newState)
        // Informers refused together (one RBAC change, one deleted CRD) must not retry together for ever.
        val jitter = options.backoff.jitter
        return Command.Wait(options.parkedRetry * (1.0 - jitter + 2.0 * jitter * random.nextDouble()), restart())
    }

    /** Waits the backoff, or the error's `Retry-After` when that is longer, at most the backoff's maximum. */
    private fun backoffThen(next: Command, error: KubeException? = null): Command {
        val backoff = options.backoff.delay(maxOf(failures, 1), random)
        val retryAfter = (error as? KubeException.Api)?.retryAfterSeconds?.seconds?.coerceAtMost(options.backoff.max)
        return Command.Wait(if (retryAfter != null && retryAfter > backoff) retryAfter else backoff, next)
    }

    private fun watchTimeout(): Int = random.nextInt(options.watchTimeoutSeconds.first, options.watchTimeoutSeconds.last + 1)

    private fun markSynced() {
        hasSynced = true
        state = InformerState.Synced
        version++
    }

    private fun setState(newState: InformerState) {
        if (newState != state) {
            state = newState
            version++
        }
    }

    private fun setColumns(newColumns: List<TableColumn>) {
        if (newColumns != columns) {
            columns = newColumns
            version++
        }
    }

    private fun versionOf(item: T): String? = identity.resourceVersion(item)

    /** Timing the runner applies around [onWatchOpened] and [onWatchLasted]. */
    public companion object {
        /** How long a watch must stay open before the informer shows a resumed watch as synced. */
        public val WATCH_SETTLE: Duration = 1.seconds

        /** How long a watch must stay open to reset the backoff. */
        public val LASTING_WATCH: Duration = 1.minutes
    }
}
