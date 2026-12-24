package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure

// Port-forward: `GET /api/v1/namespaces/{namespace}/pods/{name}/portforward?ports={port}` upgraded to a WebSocket
// with `v4.channel.k8s.io`. The call itself is `KubeWriter.portForward` in kube-kmp-writes.

/**
 * One connection to a port of a pod: which port, and how much of the pod's data may wait for the reader.
 *
 * One WebSocket carries one TCP connection to the port. The protocol (`v4.channel.k8s.io`) gives each port of a
 * WebSocket one data channel and one error channel and has no way to open a second connection on it, so a client
 * that needs several connections, a browser for example, opens one WebSocket each. kubectl does the same thing with
 * streams inside one SPDY connection; see `docs/COMPATIBILITY.md` for why this client does not speak SPDY.
 */
public class PortForwardOptions(
    /** The port in the pod's network namespace, 1 to 65535. Nothing checks that a container declares it. */
    public val port: Int,
    /**
     * Most bytes from the pod held for a reader that is behind; each message counts 64 bytes more than its data. Past
     * it the connection fails with `ResponseTooLarge(STREAM_BACKLOG)`; the limit of the client
     * (`TransportLimits.maxStreamBacklogBytes`) caps it. See "Backpressure" at [PortForwardConnection].
     */
    public val maxBufferedBytes: Int = DEFAULT_MAX_BUFFERED_BYTES,
) {
    init {
        require(port in 1..MAX_PORT) { "port must be between 1 and $MAX_PORT" }
        require(maxBufferedBytes > 0) { "maxBufferedBytes must be positive" }
    }

    /** Query parameters: `ports` with the one port. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = listOf("ports" to port.toString())

    override fun equals(other: Any?): Boolean = other is PortForwardOptions &&
        other.port == port &&
        other.maxBufferedBytes == maxBufferedBytes

    override fun hashCode(): Int {
        var result = port.hashCode()
        result = 31 * result + maxBufferedBytes.hashCode()
        return result
    }

    override fun toString(): String = "PortForwardOptions(port=$port, maxBufferedBytes=$maxBufferedBytes)"

    public companion object {
        /** The default of [maxBufferedBytes]: 4 MiB per connection. */
        public const val DEFAULT_MAX_BUFFERED_BYTES: Int = 4 * 1024 * 1024

        /** The highest TCP port. */
        private const val MAX_PORT = 65_535
    }
}

/**
 * One TCP connection to a port of a pod, open while the block of `KubeWriter.portForward` runs. The pod's side is
 * the application listening on that port; this side is the caller.
 *
 * Lifecycle: the connection opens when the server accepted the WebSocket; the kubelet then connects to the port in
 * the pod. It ends when the application closes its side ([read] returns null), when the kubelet reports a failure,
 * such as a port nobody listens on ([read] throws it), when the WebSocket fails, or when the block returns or is
 * cancelled, which closes the WebSocket and so the connection in the pod.
 *
 * There is no half-close: `v4.channel.k8s.io` cannot tell the pod that this side sent all it will send. The
 * application sees the end of input only when the connection ends.
 *
 * Backpressure: towards the pod, [write] waits while the engine holds more than about 1 MiB of the connection unsent
 * (the client's WebSocket; a fake may differ), so a pod that reads slowly slows the writer down. From the pod, the session reads the WebSocket on its own and keeps unread data up to
 * [PortForwardOptions.maxBufferedBytes]; more fails the connection with `ResponseTooLarge(STREAM_BACKLOG)` rather
 * than hold more. The OkHttp engine reads a WebSocket as fast as the network delivers and has no way to pause it, so
 * a reader that stops reading cannot slow the pod down: it loses the connection instead.
 *
 * Only kube-kmp implements this interface ([KubeHandleImplementation]): new members come in minor releases.
 */
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface PortForwardConnection {
    /** The pod's port. */
    public val port: Int

    /**
     * The next bytes the application in the pod sent, in order, or null once it closed the connection. Suspends until
     * there are some. Throws the failure of the connection once the data before it was read: [KubeException.Api] for
     * a failure the kubelet reported (see [portForwardFailureReason], for example a port nobody listens on), or
     * [KubeException.Transport] for a lost connection, a frame over the frame limit, or a reader too far behind
     * ([SizeLimit.STREAM_BACKLOG]). One reader at a time. After the block ended, null.
     */
    public suspend fun read(): ByteArray?

    /**
     * Sends [data] to the application in the pod, in frames of at most 32 KiB. Returns when they are handed to the
     * engine, which waits while the network is behind; see "Backpressure" above. One writer at a time keeps the data in order. Throws the connection's failure
     * once it failed; after the application closed its side, the data is dropped, as a closed TCP connection drops it.
     */
    public suspend fun write(data: ByteArray)
}

/**
 * Why a port-forward failed, read from its [KubeException] with [portForwardFailureReason]. These are the failures an
 * app shows as states rather than as errors. New reasons may be added in a minor release: keep an `else` branch.
 */
public enum class PortForwardFailureReason {
    /**
     * 403: the caller may not open `pods/portforward` of this pod. A WebSocket port-forward is a GET, which the API
     * server authorizes as `get` on `pods/portforward`, and from Kubernetes 1.35 also as `create`
     * (`AuthorizePodWebsocketUpgradeCreatePermission`): measured on 1.37; `get` alone works on k3s 1.34.11, see
     * `docs/COMPATIBILITY.md`.
     */
    FORBIDDEN,

    /** 404: the pod does not exist (`pods "p" not found`). */
    POD_NOT_FOUND,

    /**
     * The pod does not run: it has no node yet (`pod p does not have a host assigned`, 400 from the API server), or
     * its sandbox is gone because it ended (`pod not found ("p_namespace")`, 500 in plain text from the kubelet).
     */
    POD_NOT_RUNNING,

    /**
     * Nothing listens on the port in the pod: the kubelet reports on the error channel that the connection was
     * refused (`error forwarding port 81 to pod ...: connect: connection refused`). [PortForwardConnection.read]
     * throws it, right after the start.
     */
    PORT_NOT_LISTENING,

    /**
     * The server did not accept `v4.channel.k8s.io` for port-forward: a server without WebSocket port-forward, or a
     * proxy in front of it that does not pass WebSockets. Also an answer this client cannot read as that protocol.
     */
    PROTOCOL_NOT_SUPPORTED,

    /** The connection broke, or stopped answering pings, before the application in the pod closed it. */
    CONNECTION_LOST,
}

/**
 * Why a port-forward failed, or null when the failure is none of the known ones (then the exception itself is shown).
 *
 * The API server and the kubelet give these answers no machine-readable reason beyond the HTTP code; the message
 * tells them apart. A refused connection is matched in the wording of containerd (`connect: connection refused`) and
 * of CRI-O, which runs socat (`Connection refused`). The message stays untrusted text.
 */
public val KubeException.portForwardFailureReason: PortForwardFailureReason?
    get() = when (this) {
        is KubeException.Api -> portForwardApiReason(code, status.message.orEmpty())
        is KubeException.Transport -> when (failure) {
            is TransportFailure.Protocol -> PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED
            TransportFailure.ConnectionLost -> PortForwardFailureReason.CONNECTION_LOST
            else -> null
        }
        else -> null
    }

private fun portForwardApiReason(code: Int, message: String): PortForwardFailureReason? = when {
    code == FORBIDDEN -> PortForwardFailureReason.FORBIDDEN
    code == NOT_FOUND -> PortForwardFailureReason.POD_NOT_FOUND
    " does not have a host assigned" in message -> PortForwardFailureReason.POD_NOT_RUNNING
    message.startsWith("pod not found (\"") -> PortForwardFailureReason.POD_NOT_RUNNING
    message.startsWith(PortForwardFraming.ERROR_PREFIX) && message.contains("connection refused", ignoreCase = true) ->
        PortForwardFailureReason.PORT_NOT_LISTENING
    else -> null
}

private const val FORBIDDEN = 403
private const val NOT_FOUND = 404
