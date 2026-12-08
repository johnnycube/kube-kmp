package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.channels.UnsupportedAddressTypeException

/**
 * Forwards a local port on a loopback address to a port of [pod] while [block] runs, the way `kubectl port-forward`
 * does: every connection a local client opens becomes its own WebSocket and its own connection in the pod
 * ([KubeClient.portForward]). Returns what [block] returns; when [block] returns, throws or is cancelled, the listener
 * and every connection are closed. For a forward that runs until it is stopped, let [block] wait
 * (`awaitCancellation()`) and cancel the coroutine.
 *
 * The listener binds [LocalPortForwardOptions.address], `127.0.0.1` or `::1`, and nothing else; the bound address
 * is checked to be a loopback address. Throws [LocalBindException] before [block] runs when the address and port
 * cannot be bound, for example a port in use. Nothing is sent to the cluster before the first local connection.
 *
 * Any process on the same device can connect to a loopback port, on Android every other app too: while the forward
 * runs, they reach the pod with this client's credentials. Keep forwards short-lived and visible.
 *
 * Failures of one connection end that connection only; [LocalPortForward.state] counts them and keeps the last, for
 * example [PortForwardFailureReason.PORT_NOT_LISTENING]. A failure that every further connection would repeat ends
 * the forward: it cancels [block] and is thrown here. These are a 403 ([PortForwardFailureReason.FORBIDDEN]), a
 * pod that is gone or does not run ([PortForwardFailureReason.POD_NOT_FOUND],
 * [PortForwardFailureReason.POD_NOT_RUNNING]), a server without the protocol
 * ([PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED]), [KubeException.Unauthenticated], and TLS failures. A local
 * client whose connection could not be forwarded sees it closed without data.
 *
 * Each connection uses a thread of `Dispatchers.IO` for the local socket while it waits for data, so
 * [LocalPortForwardOptions.maxConnections] connections use as many threads.
 */
public suspend fun <R> KubeClient.forwardLocalPort(
    pod: ObjectRef,
    options: LocalPortForwardOptions,
    block: suspend (LocalPortForward) -> R,
): R {
    val listener = JvmLoopbackListener.bind(options.address, options.localPort, backlog = options.maxConnections)
    @OptIn(InternalKubeKmpApi::class)
    return LocalPortForwards.run(this, pod, options, listener, block)
}

/**
 * The local address and port of a port-forward could not be bound: the port is in use, needs privileges, or the
 * device has no such loopback address (`::1` without IPv6). The system's own exception is not kept.
 */
public class LocalBindException(
    /** The address. */
    public val address: LoopbackAddress,
    /** The port asked for, 0 for any. */
    public val port: Int,
    /** What the system said, without addresses of other hosts: the class of its exception and its message. */
    detail: String,
) : Exception("Cannot listen on ${address.literal} port $port: $detail")

/** A [LoopbackListener] on a `ServerSocketChannel` in blocking mode; accept and read are interruptible. */
@OptIn(InternalKubeKmpApi::class)
internal class JvmLoopbackListener private constructor(
    override val address: LoopbackAddress,
    private val channel: ServerSocketChannel,
) : LoopbackListener {
    override val localPort: Int = (channel.localAddress as InetSocketAddress).port

    override suspend fun accept(): LocalSocket {
        val accepted = try {
            runInterruptible(Dispatchers.IO) { channel.accept() }
        } catch (e: IOException) {
            // Cancelling interrupts the thread, which closes the channel: that is the cancellation, not a failure.
            currentCoroutineContext().ensureActive()
            throw e
        }
        accepted.setOption(StandardSocketOptions.TCP_NODELAY, true)
        return JvmLocalSocket(accepted)
    }

    override fun close() {
        try {
            channel.close()
        } catch (e: IOException) {
            // Closed already.
        }
    }

    companion object {
        /**
         * Binds [address] and [port] (0 for any) and checks that the bound address is loopback. `open()` without a
         * protocol family: `open(ProtocolFamily)` is JDK 15 and Android 34. The channel is dual-stack where the
         * system has IPv6 and binds either address; on an IPv4-only stack, `::1` fails to bind.
         */
        fun bind(address: LoopbackAddress, port: Int, backlog: Int): JvmLoopbackListener {
            val inet = inetAddress(address)
            val channel = try {
                ServerSocketChannel.open()
            } catch (e: IOException) {
                throw LocalBindException(address, port, e::class.simpleName.orEmpty())
            }
            try {
                channel.bind(InetSocketAddress(inet, port), backlog)
                val bound = (channel.localAddress as InetSocketAddress).address
                check(bound.isLoopbackAddress) { "The listener is bound to a non-loopback address" }
            } catch (e: IOException) {
                channel.close()
                throw LocalBindException(address, port, "${e::class.simpleName}: ${e.message?.take(MAX_DETAIL)}")
            } catch (e: UnsupportedAddressTypeException) {
                channel.close()
                throw LocalBindException(address, port, "${e::class.simpleName}: the device has no ${address.literal}")
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
            return JvmLoopbackListener(address, channel)
        }

        /** The address from its bytes: no name lookup, and no way to name another one. */
        internal fun inetAddress(address: LoopbackAddress): InetAddress = when (address) {
            LoopbackAddress.IPV4 -> Inet4Address.getByAddress(byteArrayOf(127, 0, 0, 1))
            LoopbackAddress.IPV6 -> Inet6Address.getByAddress(ByteArray(15) + byteArrayOf(1))
        }

        private const val MAX_DETAIL = 200
    }
}

/** A local connection on a blocking `SocketChannel`. */
@OptIn(InternalKubeKmpApi::class)
private class JvmLocalSocket(private val channel: SocketChannel) : LocalSocket {
    override suspend fun read(buffer: ByteArray): Int = try {
        runInterruptible(Dispatchers.IO) { channel.read(ByteBuffer.wrap(buffer)) }
    } catch (e: IOException) {
        -1
    }

    override suspend fun write(data: ByteArray): Boolean = try {
        runInterruptible(Dispatchers.IO) {
            val bytes = ByteBuffer.wrap(data)
            while (bytes.hasRemaining()) channel.write(bytes)
        }
        true
    } catch (e: IOException) {
        false
    }

    override fun close() {
        try {
            channel.close()
        } catch (e: IOException) {
            // Closed already.
        }
    }
}
