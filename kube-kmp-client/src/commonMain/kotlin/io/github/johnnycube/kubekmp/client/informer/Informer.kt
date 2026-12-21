package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.client.IncludeObject
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.WatchOpenListener
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.TableRow
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * Keeps a collection current with list then watch (or WatchList) and publishes consistent snapshots.
 *
 * Guarantees of [snapshots]:
 * - Cold: each collector runs its own list and watch; share it with `stateIn` or `shareIn` if needed.
 *   Cancelling the collector cancels the calls.
 * - Conflated: a slow collector gets the latest snapshot, never a backlog. A snapshot is copied only when the
 *   collector is ready for it, so a busy watch does not cost O(n) per event.
 * - The first snapshot has [InformerState.Loading]. Every later one differs in items, state or columns.
 * - The flow completes after a snapshot with [InformerState.Unauthenticated]. It fails only for exceptions
 *   that are not [KubeException] (bugs); every [KubeException] is handled by the [InformerMachine] rules.
 * - Delays use the coroutine's clock, so tests run on virtual time.
 */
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
                    is InformerMachine.Command.List -> try {
                        val page = source.list(current.options)
                        lock.withLock { machine.onListPage(page) }
                    } catch (e: KubeException) {
                        lock.withLock { machine.onFailure(e, InformerMachine.Phase.LIST) }
                    }
                    is InformerMachine.Command.Watch -> {
                        // Started when the server accepts the watch; stopped before the machine hears how it ended.
                        var timer: Job? = null
                        val opened = WatchOpenListener {
                            if (timer == null) timer = launch { watchTimer(machine, lock, changed) }
                        }
                        try {
                            // flowOn, not withContext: only the source sees the listener, not this collector.
                            source.watch(current.options).flowOn(opened).collect { event ->
                                if (lock.withLock { machine.onWatchEvent(event) }) changed.trySend(Unit)
                            }
                            timer?.cancelAndJoin()
                            lock.withLock { machine.onWatchClosed() }
                        } catch (e: KubeException) {
                            timer?.cancelAndJoin()
                            lock.withLock { machine.onFailure(e, InformerMachine.Phase.WATCH) }
                        } finally {
                            timer?.cancel()
                        }
                    }
                    is InformerMachine.Command.Wait -> {
                        delay(current.delay)
                        current.then
                    }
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

    /** Tells [machine] that the open watch settled, then that it lasted; cancelled when the watch ends. */
    private suspend fun watchTimer(machine: InformerMachine<T>, lock: Mutex, changed: Channel<Unit>) {
        delay(InformerMachine.WATCH_SETTLE)
        if (lock.withLock { machine.onWatchOpened() }) changed.trySend(Unit)
        delay(InformerMachine.LASTING_WATCH - InformerMachine.WATCH_SETTLE)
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
    override suspend fun list(options: ListOptions): InformerPage<KubeObject> {
        val page = client.list(target, options)
        return InformerPage(page.items, page.resourceVersion, page.continueToken)
    }

    override fun watch(options: WatchOptions): Flow<InformerEvent<KubeObject>> =
        client.watch(target, options).map { InformerEvent(it) }
}

/** [InformerSource] over `listTable` and `watchTable` with full, slimmed objects. */
public class TableSource(private val client: KubeClient, private val target: CollectionRef) : InformerSource<TableRow> {
    private val table = TableOptions(IncludeObject.OBJECT)

    override suspend fun list(options: ListOptions): InformerPage<TableRow> {
        val page = client.listTable(target, options, table)
        val rows = page.rows.map { row -> row.obj?.let { TableRow(row.cells, it.slimmed()) } ?: row }
        return InformerPage(rows, page.resourceVersion, page.continueToken, page.columns)
    }

    override fun watch(options: WatchOptions): Flow<InformerEvent<TableRow>> =
        client.watchTable(target, options, table).map { InformerEvent(it.event, it.columns) }
}
