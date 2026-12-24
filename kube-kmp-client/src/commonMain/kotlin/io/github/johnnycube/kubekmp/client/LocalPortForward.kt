package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The loopback address a local port-forward listens on. There is no other choice: a forward on any other address
 * would hand the pod, with the user's credentials, to every host that can reach the device.
 */
public enum class LoopbackAddress(
    /** The address as text. */
    public val literal: String,
) {
    /** `127.0.0.1`. */
    IPV4("127.0.0.1"),

    /** `::1`. Fails to bind on a device without IPv6 on its loopback interface. */
    IPV6("::1"),
}

/**
 * What a local port-forward listens on and forwards to. The port in the pod comes first, because it is the one that is
 * always needed; `kubectl port-forward` writes the pair the other way round (`local:pod`), so pass both ports by name.
 */
public class LocalPortForwardOptions(
    /** The port in the pod, 1 to 65535. */
    public val podPort: Int,
    /** The local port, 1 to 65535, or 0 for a free port the system picks. [LocalPortForward.localPort] names it. */
    public val localPort: Int = 0,
    /** The loopback address to listen on. */
    public val address: LoopbackAddress = LoopbackAddress.IPV4,
    /**
     * Most connections forwarded at once. Each holds one WebSocket. A local client past the limit waits in the
     * listen backlog of the system until a connection ends.
     */
    public val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    /**
     * How long a connection stays open after the local client ended its input while the pod sends nothing: at least
     * this, at most twice this after the pod's last data. The
     * protocol cannot pass the end of input on (see `PortForwardConnection`), and a local client that closed its
     * connection looks the same as one that only ended its input; so without this, a connection to a server that
     * keeps idle connections open would hold its slot until that server gives up.
     */
    public val inputEndGrace: Duration = DEFAULT_INPUT_END_GRACE,
    /** Most bytes from the pod held per connection for a local client that is behind; see [PortForwardOptions]. */
    public val maxBufferedBytes: Int = PortForwardOptions.DEFAULT_MAX_BUFFERED_BYTES,
) {
    init {
        require(podPort in 1..MAX_PORT) { "podPort must be between 1 and $MAX_PORT" }
        require(localPort in 0..MAX_PORT) { "localPort must be between 0 and $MAX_PORT" }
        require(maxConnections in 1..MAX_CONNECTIONS) { "maxConnections must be between 1 and $MAX_CONNECTIONS" }
        require(inputEndGrace.isPositive()) { "inputEndGrace must be positive" }
        require(maxBufferedBytes > 0) { "maxBufferedBytes must be positive" }
    }

    override fun equals(other: Any?): Boolean = other is LocalPortForwardOptions &&
        other.podPort == podPort &&
        other.localPort == localPort &&
        other.address == address &&
        other.maxConnections == maxConnections &&
        other.inputEndGrace == inputEndGrace &&
        other.maxBufferedBytes == maxBufferedBytes

    override fun hashCode(): Int {
        var result = podPort.hashCode()
        result = 31 * result + localPort.hashCode()
        result = 31 * result + address.hashCode()
        result = 31 * result + maxConnections.hashCode()
        result = 31 * result + inputEndGrace.hashCode()
        result = 31 * result + maxBufferedBytes.hashCode()
        return result
    }

    override fun toString(): String = "LocalPortForwardOptions(podPort=$podPort, localPort=$localPort, address=$address, " +
        "maxConnections=$maxConnections, inputEndGrace=$inputEndGrace, maxBufferedBytes=$maxBufferedBytes)"

    public companion object {
        /** The default of [maxConnections]: 16, more than a browser opens to one host. */
        public const val DEFAULT_MAX_CONNECTIONS: Int = 16

        /** The highest [maxConnections]: 64. */
        public const val MAX_CONNECTIONS: Int = 64

        /** The default of [inputEndGrace]: 10 seconds. */
        public val DEFAULT_INPUT_END_GRACE: Duration = 10.seconds

        private const val MAX_PORT = 65_535
    }
}

/** What a local port-forward did so far. */
public class LocalPortForwardState(
    /** Connections forwarded now. */
    public val activeConnections: Int = 0,
    /** Connections accepted since the start. */
    public val acceptedConnections: Long = 0,
    /** Connections that ended with a failure since the start. */
    public val failedConnections: Long = 0,
    /**
     * The failure of the last connection that failed, or null. [portForwardFailureReason] names the known ones; a
     * [PortForwardFailureReason.PORT_NOT_LISTENING] here means the pod's application does not listen (yet).
     */
    public val lastFailure: KubeException? = null,
) {
    override fun equals(other: Any?): Boolean = other is LocalPortForwardState &&
        other.activeConnections == activeConnections &&
        other.acceptedConnections == acceptedConnections &&
        other.failedConnections == failedConnections &&
        other.lastFailure == lastFailure

    override fun hashCode(): Int {
        var result = activeConnections.hashCode()
        result = 31 * result + acceptedConnections.hashCode()
        result = 31 * result + failedConnections.hashCode()
        result = 31 * result + lastFailure.hashCode()
        return result
    }

    override fun toString(): String = "LocalPortForwardState(activeConnections=$activeConnections, " +
        "acceptedConnections=$acceptedConnections, failedConnections=$failedConnections, lastFailure=$lastFailure)"
}

/**
 * A running local port-forward, open while the block of `forwardLocalPort` runs.
 *
 * Only kube-kmp implements this interface ([KubeHandleImplementation]): new members come in minor releases.
 */
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface LocalPortForward {
    /** The pod. */
    public val pod: ObjectRef

    /** The port in the pod. */
    public val podPort: Int

    /** The loopback address it listens on. */
    public val address: LoopbackAddress

    /** The local port it listens on: the one asked for, or the one the system picked for 0. */
    public val localPort: Int

    /** Connections and failures so far. */
    public val state: StateFlow<LocalPortForwardState>
}

/**
 * A listening socket on a loopback address: the port between the forwarding of [LocalPortForwards] and the platform.
 * The JVM implements it with a `ServerSocketChannel`; iOS has none yet.
 *
 * Contract: [accept] suspends until a local client connects and is cancellable (cancelling may close the listener);
 * it throws when the listener is closed. [close] never throws and may be called more than once.
 */
@InternalKubeKmpApi
public interface LoopbackListener {
    /** The address it listens on. */
    public val address: LoopbackAddress

    /** The port it listens on. */
    public val localPort: Int

    /** The next local connection. */
    public suspend fun accept(): LocalSocket

    /** Stops listening. Connections accepted before stay open. */
    public fun close()
}

/**
 * One accepted local connection. Its failures are not the client's business: a local client that went away is the
 * end of the connection, not an error.
 *
 * Contract: [read] fills [read]'s buffer from the start and returns the count, or -1 at the end of the input or when
 * the connection failed; it is cancellable. [write] writes all bytes and returns false when the connection is gone.
 * [close] never throws.
 */
@InternalKubeKmpApi
public interface LocalSocket {
    /** Reads into [buffer]; -1 at the end. */
    public suspend fun read(buffer: ByteArray): Int

    /** Writes all of [data]; false when the local client is gone. */
    public suspend fun write(data: ByteArray): Boolean

    /** Closes the connection. */
    public fun close()
}

/**
 * Forwards every connection [listener] accepts to [options]`.podPort` of [pod], each over its own WebSocket
 * ([KubeWriter.portForward], so each connection asks this writer's check before its upgrade). Runs [block] meanwhile;
 * closes the listener and every connection when [block] returns, throws or is cancelled, and returns what [block]
 * returns. Throws the failure of a connection that ends the forward (see `forwardLocalPort`), after cancelling [block].
 *
 * The platform entry points (`forwardLocalPort` on the JVM) bind the listener and call this; tests call it with a
 * listener in memory.
 */
@InternalKubeKmpApi
@KubeWriteApi
public suspend fun <R> KubeWriter.forwardLocalPort(
    listener: LoopbackListener,
    pod: ObjectRef,
    options: LocalPortForwardOptions,
    block: suspend (LocalPortForward) -> R,
): R = LocalPortForwards.run(this, pod, options, listener, block)

/** The forwarding of [forwardLocalPort], common to every platform. */
@KubeWriteApi
internal object LocalPortForwards {
    suspend fun <R> run(
        writer: KubeWriter,
        pod: ObjectRef,
        options: LocalPortForwardOptions,
        listener: LoopbackListener,
        block: suspend (LocalPortForward) -> R,
    ): R {
        val forward = Forward(writer, pod, options, listener)
        try {
            return coroutineScope {
                val accepting = launch { forward.acceptLoop() }
                try {
                    block(forward)
                } finally {
                    accepting.cancel()
                    listener.close()
                }
            }
        } finally {
            listener.close()
            forward.closeAll()
        }
    }

    /**
     * True for a failure that ends the whole forward, not one connection: the pod is gone, does not run or may not
     * be forwarded to, the server does not speak the protocol, or the credentials or the TLS settings do not work.
     * Every further connection would fail the same way. A connection that the caller's last-moment check refused
     * ends the forward too: the caller withdrew its permission, and the forward does not wait for it to come back.
     */
    internal fun endsForward(error: KubeException): Boolean = when (error) {
        is KubeException.Unauthenticated -> true
        is KubeException.NotSent -> true
        is KubeException.Api -> when (error.portForwardFailureReason) {
            PortForwardFailureReason.FORBIDDEN, PortForwardFailureReason.POD_NOT_FOUND, PortForwardFailureReason.POD_NOT_RUNNING -> true
            else -> false
        }
        is KubeException.Transport -> when (error.failure) {
            is TransportFailure.Protocol, is TransportFailure.Tls, is TransportFailure.CaChanged, TransportFailure.RedirectRefused,
            TransportFailure.InsecureTransportRefused,
            -> true
            else -> false
        }
        else -> false
    }

    @OptIn(ExperimentalAtomicApi::class, KubeHandleImplementation::class)
    private class Forward(
        private val writer: KubeWriter,
        override val pod: ObjectRef,
        private val options: LocalPortForwardOptions,
        private val listener: LoopbackListener,
    ) : LocalPortForward {
        private val mutableState = MutableStateFlow(LocalPortForwardState())
        private val connectionOptions = PortForwardOptions(options.podPort, options.maxBufferedBytes)

        override val podPort: Int get() = options.podPort
        override val address: LoopbackAddress get() = listener.address
        override val localPort: Int get() = listener.localPort
        override val state: StateFlow<LocalPortForwardState> = mutableState.asStateFlow()

        /** The local connections accepted and not closed yet. */
        private val open = AtomicReference(emptySet<LocalSocket>())

        suspend fun acceptLoop() = coroutineScope {
            val slots = Semaphore(options.maxConnections)
            while (true) {
                slots.acquire()
                val local = try {
                    listener.accept()
                } catch (e: Throwable) {
                    slots.release()
                    throw e
                }
                open.update { it + local }
                mutableState.update {
                    it.changed(activeConnections = it.activeConnections + 1, acceptedConnections = it.acceptedConnections + 1)
                }
                // ATOMIC: the finally runs even when the forward is cancelled before the coroutine starts, so the
                // socket is closed and the slot freed.
                launch(start = CoroutineStart.ATOMIC) {
                    try {
                        serve(local)
                    } finally {
                        local.close()
                        open.update { it - local }
                        mutableState.update { it.changed(activeConnections = it.activeConnections - 1) }
                        slots.release()
                    }
                }
            }
        }

        /** Closes the local connections still open: none after a normal end, this is the backstop. */
        fun closeAll() {
            open.exchange(emptySet()).forEach { it.close() }
        }

        /** One local connection over one WebSocket. A failure that ends the forward is thrown, any other recorded. */
        private suspend fun serve(local: LocalSocket) {
            try {
                writer.portForward(pod, connectionOptions) { remote -> pump(local, remote) }
            } catch (e: KubeException) {
                mutableState.update { it.changed(failedConnections = it.failedConnections + 1, lastFailure = e) }
                if (endsForward(e)) throw e
            }
        }

        /**
         * Copies both ways until the pod closes its side, the local client goes away, or the local input ended and
         * the pod then sent nothing for a whole [LocalPortForwardOptions.inputEndGrace] (checked once per grace, so
         * the end comes between one and two graces after the last data from the pod).
         */
        private suspend fun pump(local: LocalSocket, remote: PortForwardConnection) = coroutineScope {
            val done = CompletableDeferred<Unit>()
            val fromPod = Activity()
            launch {
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val count = local.read(buffer)
                    if (count < 0) break
                    if (count > 0) remote.write(buffer.copyOf(count))
                }
                // The end of the local input cannot be passed on: wait for the pod to answer and close, but not for ever.
                while (true) {
                    val seen = fromPod.count
                    delay(options.inputEndGrace)
                    if (fromPod.count == seen) break
                }
                done.complete(Unit)
            }
            launch {
                while (true) {
                    val data = remote.read() ?: break
                    fromPod.count++
                    if (!local.write(data)) break
                }
                done.complete(Unit)
            }
            done.await()
            coroutineContext.cancelChildren()
        }
    }

    /** Counts the pieces of data from the pod; only the coroutine that reads them writes it. */
    private class Activity {
        @Volatile
        var count: Long = 0
    }

    /** Local input is read in pieces of at most this size. */
    private const val CHUNK = 32 * 1024
}

/** The state with the named counts changed. */
private fun LocalPortForwardState.changed(
    activeConnections: Int = this.activeConnections,
    acceptedConnections: Long = this.acceptedConnections,
    failedConnections: Long = this.failedConnections,
    lastFailure: KubeException? = this.lastFailure,
): LocalPortForwardState = LocalPortForwardState(activeConnections, acceptedConnections, failedConnections, lastFailure)
