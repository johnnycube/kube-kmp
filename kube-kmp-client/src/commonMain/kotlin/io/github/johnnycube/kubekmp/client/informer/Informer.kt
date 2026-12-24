package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.IncludeObject
import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.SingleAttempt
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.WatchOpenListener
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration

/**
 * Keeps a collection current with list then watch (or WatchList) and publishes consistent snapshots.
 *
 * Guarantees of [snapshots]:
 * - Cold: each collector runs its own list and watch; share it with `stateIn` or `shareIn` if needed.
 *   Cancelling the collector cancels the calls.
 * - Conflated: a slow collector gets the latest snapshot, never a backlog. A snapshot is copied only when the
 *   collector is ready for it, so a busy watch does not cost O(n) per event.
 * - The first snapshot has [InformerState.Loading]. Every later one differs in items, state or columns.
 * - The flow completes after a snapshot with [InformerState.Unauthenticated]: someone has to log in or to correct
 *   something, or the server refused the credentials. Without credentials for the moment it keeps trying, as after a lost connection.
 * - Closing the client ends the flow: it completes normally, with the last snapshot as it was and without a state that
 *   says so. A collector that has to tell the two ends apart looks at the last state, or at its own call of `close`.
 *   With a [io.github.johnnycube.kubekmp.client.KtorKubeClient] it ends at once. With any other client or source it ends at
 *   the next call: an informer that waits for its next try ends after that wait, which may be [InformerOptions.parkedRetry].
 * - It fails only for exceptions that are neither a [KubeException] nor the closed client (bugs). A source that gives a
 *   call up with a cancellation that is not the collector's counts as a lost connection.
 * - A resource that can be listed but not watched is listed again every [InformerOptions.parkedRetry]
 *   ([InformerState.Polling]).
 * - Memory: the whole collection is held, without a limit on its size (see [InformerOptions]).
 * - The work, decoding included, runs in the collector's context: collect on `Dispatchers.Default`, not on a main thread.
 * - Delays use the coroutine's clock, so tests run on virtual time.
 */
@OptIn(InternalKubeKmpApi::class)
public class Informer<T>(
    private val source: InformerSource<T>,
    private val identity: ItemIdentity<T>,
    private val options: InformerOptions = InformerOptions(),
    private val random: Random = Random.Default,
) {
    /** Snapshots of the collection. */
    public val snapshots: Flow<InformerSnapshot<T>> = channelFlow {
        val machine = InformerMachine(identity, options, random)
        val lock = Mutex()
        val changed = Channel<Unit>(Channel.CONFLATED)
        var delivered = machine.version
        send(machine.snapshot())
        launch {
            var command = lock.withLock { machine.start() }
            changed.trySend(Unit)
            while (command != InformerMachine.Command.Stop) {
                command = when (val current = command) {
                    is InformerMachine.Command.List -> list(machine, lock, current)
                    is InformerMachine.Command.Watch -> watch(machine, lock, changed, current)
                    is InformerMachine.Command.Wait -> if (closedDuring(current.delay)) InformerMachine.Command.Stop else current.then
                    InformerMachine.Command.Stop -> current
                }
                changed.trySend(Unit)
            }
            changed.close()
        }
        for (signal in changed) {
            val snapshot = lock.withLock {
                if (machine.version == delivered) null else machine.snapshot().also { delivered = machine.version }
            }
            if (snapshot != null) send(snapshot)
        }
    }.buffer(Channel.RENDEZVOUS)

    /** Waits [wait]. True, at once, when the client is closed meanwhile; always false for a source that does not tell. */
    private suspend fun closedDuring(wait: Duration): Boolean {
        val closing = when (source) {
            is ObjectSource -> source.closing
            is TableSource -> source.closing
            else -> null
        }
        if (closing != null) return withTimeoutOrNull(wait) { closing.join() } != null
        delay(wait)
        return false
    }

    private suspend fun list(
        machine: InformerMachine<T>,
        lock: Mutex,
        command: InformerMachine.Command.List,
    ): InformerMachine.Command = attempt(machine, lock, InformerMachine.Phase.LIST) {
        // The machine has a backoff of its own, and the user should see a lost connection when it happens. But it starts
        // again at the first page, so a later one is left to the client's retry: the pages before it are not lost at once.
        val page = if (command.options.continueToken == null) {
            withContext(SingleAttempt) { source.list(command.options) }
        } else {
            source.list(command.options)
        }
        lock.withLock { machine.onListPage(page) }
    }

    private suspend fun watch(
        machine: InformerMachine<T>,
        lock: Mutex,
        changed: Channel<Unit>,
        command: InformerMachine.Command.Watch,
    ): InformerMachine.Command = coroutineScope {
        // Started when the server accepts the watch, or with the first event of a source that does not tell; stopped
        // before the machine hears how the watch ended.
        var timer: Job? = null
        val startTimer = { if (timer == null) timer = launch { watchTimer(machine, lock, changed) } }
        attempt(machine, lock, InformerMachine.Phase.WATCH, before = { timer?.cancelAndJoin() }) {
            // flowOn, not withContext: only the source sees the listener, not this collector.
            source.watch(command.options).flowOn(WatchOpenListener { startTimer() }).collect { event ->
                startTimer()
                if (lock.withLock { machine.onWatchEvent(event) }) changed.trySend(Unit)
            }
            timer?.cancelAndJoin()
            lock.withLock { machine.onWatchClosed() }
        }
    }

    /** Runs [call] and hands its failure to [machine], after [before]. The closed client ends the informer. */
    private suspend fun attempt(
        machine: InformerMachine<T>,
        lock: Mutex,
        phase: InformerMachine.Phase,
        before: suspend () -> Unit = {},
        call: suspend () -> InformerMachine.Command,
    ): InformerMachine.Command {
        val error = try {
            return call()
        } catch (e: KubeException) {
            e
        } catch (_: KubeClientClosedException) {
            before()
            return InformerMachine.Command.Stop
        } catch (_: CancellationException) {
            // The collector's own cancellation, or one of the source: that would end this coroutine without a word.
            currentCoroutineContext().ensureActive()
            KubeException.Transport(TransportFailure.ConnectionLost, "The source gave the call up")
        }
        before()
        return lock.withLock { machine.onFailure(error, phase) }
    }

    /** Tells [machine] that the open watch settled, then that it lasted; cancelled when the watch ends. */
    private suspend fun watchTimer(machine: InformerMachine<T>, lock: Mutex, changed: Channel<Unit>) {
        delay(InformerOptions.WATCH_SETTLE)
        if (lock.withLock { machine.onWatchOpened() }) changed.trySend(Unit)
        delay(InformerMachine.LASTING_WATCH - InformerOptions.WATCH_SETTLE)
        lock.withLock { machine.onWatchLasted() }
    }
}

/** An informer over objects of [target]. */
public fun KubeClient.informer(
    target: CollectionRef,
    options: InformerOptions = InformerOptions(),
    random: Random = Random.Default,
): Informer<KubeObject> = Informer(ObjectSource(this, target), KubeObjectIdentity, options, random)

/**
 * An informer over Table rows of [target]: the live list of a UI, `kubectl get -w` style. Rows carry the full
 * object (`includeObject=Object`), slimmed on receipt, so detail views open without another call.
 */
public fun KubeClient.tableInformer(
    target: CollectionRef,
    options: InformerOptions = InformerOptions(),
    random: Random = Random.Default,
): Informer<TableRow> = Informer(TableSource(this, target), TableRowIdentity, options, random)

/** [InformerSource] over `list` and `watch`. */
public class ObjectSource(private val client: KubeClient, private val target: CollectionRef) : InformerSource<KubeObject> {
    internal val closing: Job? get() = (client as? KtorKubeClient)?.closing

    override suspend fun list(options: ListOptions): InformerPage<KubeObject> {
        val page = client.list(target, options)
        return InformerPage(page.items, page.resourceVersion, page.continueToken)
    }

    override fun watch(options: WatchOptions): Flow<InformerEvent<KubeObject>> =
        client.watch(target, options).map { InformerEvent(it) }
}

/** [InformerSource] over `listTable` and `watchTable` with full, slimmed objects. */
public class TableSource(private val client: KubeClient, private val target: CollectionRef) : InformerSource<TableRow> {
    internal val closing: Job? get() = (client as? KtorKubeClient)?.closing

    private val table = TableOptions(IncludeObject.OBJECT)

    override suspend fun list(options: ListOptions): InformerPage<TableRow> {
        val page = client.listTable(target, options, table)
        val rows = page.rows.map { row -> row.obj?.let { TableRow(row.cells, it.slimmed()) } ?: row }
        return InformerPage(rows, page.resourceVersion, page.continueToken, page.columns)
    }

    override fun watch(options: WatchOptions): Flow<InformerEvent<TableRow>> =
        client.watchTable(target, options, table).map { InformerEvent(it.event, it.columns) }
}
