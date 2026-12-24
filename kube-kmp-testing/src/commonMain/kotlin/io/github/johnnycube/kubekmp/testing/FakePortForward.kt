package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.FrameSocket
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.PortForwardSessions
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.Volatile

/**
 * The pod's side of one port-forward connection a [FakeKubeClient] opened: the application listening on the port,
 * played by the test. The connection the code under test holds is the library's real one, running over the frames
 * of `v4.channel.k8s.io`, so buffering, the end of the stream and the errors behave as against a server.
 *
 * The test reads what the code sent with [read], answers with [write], and ends the connection with [close] (the
 * application closes it), [refuse] (nothing listens on the port, reported on the error channel) or [disconnect]
 * (a broken connection).
 */
public class FakePortForward internal constructor(
    /** The pod the connection was opened to. */
    public val pod: ObjectRef,
    /** Options of the call: the port. */
    public val options: PortForwardOptions,
) {
    private val toClient = Channel<Any>(Channel.UNLIMITED)
    private val fromClient = Channel<ByteArray>(Channel.UNLIMITED)

    /** True until the code under test closed the connection: the block of `portForward` ended, or was cancelled. */
    @Volatile
    public var isOpen: Boolean = true
        private set

    @Volatile
    private var ended = false

    /** The port, as the call asked for it. */
    public val port: Int get() = options.port

    internal val socket: FrameSocket = object : FrameSocket {
        override val subprotocol: String = PortForwardSessions.SUBPROTOCOL

        override suspend fun receive(): ByteArray? {
            val next = toClient.receiveCatching().getOrNull() ?: return null
            if (next is Throwable) throw next
            return next as ByteArray
        }

        override suspend fun send(frame: ByteArray) {
            if (!isOpen || ended) throw KubeException.Transport(TransportFailure.ConnectionLost, "The fake connection is closed")
            if (frame.firstOrNull()?.toInt() == DATA) fromClient.send(frame.copyOfRange(1, frame.size))
        }

        override suspend fun close() {
            isOpen = false
            fromClient.close()
            toClient.close()
        }

        override fun abort() {
            isOpen = false
            fromClient.close()
            toClient.close()
        }
    }

    init {
        // The server opens both channels of the port first, as the kubelet does.
        val portBytes = byteArrayOf((options.port and 0xFF).toByte(), (options.port shr 8).toByte())
        toClient.trySend(byteArrayOf(DATA.toByte()) + portBytes)
        toClient.trySend(byteArrayOf(ERROR.toByte()) + portBytes)
    }

    /** The next bytes the code under test sent, as framed (at most 32 KiB). Null once the connection is closed. */
    public suspend fun read(): ByteArray? = fromClient.receiveCatching().getOrNull()

    /** Reads what the code under test sent until [text] arrived, and returns all of it as UTF-8. */
    public suspend fun readUntil(text: String): String = buildString {
        while (text !in this) append((read() ?: break).decodeToString())
    }

    /** The application sends [data]. */
    public fun write(data: ByteArray) {
        check(!ended) { "The connection has ended" }
        toClient.trySend(byteArrayOf(DATA.toByte()) + data)
    }

    /** The application sends [text] as UTF-8. */
    public fun write(text: String) {
        write(text.encodeToByteArray())
    }

    /** The application closes the connection: `read` of the code under test returns null after the data before. */
    public fun close() {
        ended = true
        toClient.close()
    }

    /**
     * Nothing listens on the port: the kubelet reports a refused connection on the error channel, with the words of
     * containerd, and closes. `read` of the code under test throws it ([FakePortForwardErrors.portNotListening]).
     */
    public fun refuse() {
        fail(FakePortForwardErrors.portNotListening(pod.name, options.port).status.message.orEmpty())
    }

    /** The kubelet reports [message] on the error channel and closes the connection. */
    public fun fail(message: String) {
        check(!ended) { "The connection has ended" }
        toClient.trySend(byteArrayOf(ERROR.toByte()) + message.encodeToByteArray())
        ended = true
        toClient.close()
    }

    /** The connection breaks: `read` of the code under test throws `TransportFailure.ConnectionLost`. */
    public fun disconnect() {
        ended = true
        toClient.trySend(FakePortForwardErrors.connectionLost())
        toClient.close()
    }

    override fun toString(): String = "FakePortForward(${pod.key}, port ${options.port})"

    private companion object {
        const val DATA = 0
        const val ERROR = 1
    }
}

/**
 * The failures of a port-forward with the server's own wording (Kubernetes 1.37, containerd), so that
 * `portForwardFailureReason` classifies them as it classifies the real ones. Before the connection: script them with
 * [FakeKubeClient.failPortForward] or [FakeKubeClient.failNext]. After it started: [FakePortForward.refuse].
 */
public object FakePortForwardErrors {
    /**
     * 403: [user] may not open `pods/portforward` in [namespace]. The wording when `get` is missing; from 1.35 a
     * caller with `get` but without `create` gets `pods "p" is forbidden: ` without more.
     */
    public fun forbidden(pod: String, namespace: String, user: String = "system:serviceaccount:$namespace:default"): KubeException.Api =
        KubeException.Api(
            KubeStatus(
                code = 403,
                status = "Failure",
                reason = "Forbidden",
                message = "pods \"$pod\" is forbidden: User \"$user\" cannot get resource \"pods/portforward\" in API group \"\" " +
                    "in the namespace \"$namespace\"",
                details = StatusDetails(name = pod, kind = "pods"),
            ),
        )

    /** 404: the pod does not exist. */
    public fun podNotFound(pod: String): KubeException.Api = FakeLogErrors.podNotFound(pod)

    /** 400: the pod has no node yet. */
    public fun podNotScheduled(pod: String): KubeException.Api = KubeException.Api(
        KubeStatus(code = 400, status = "Failure", reason = "BadRequest", message = "pod $pod does not have a host assigned"),
    )

    /** 500 from the kubelet, plain text: the pod ended and its sandbox is gone. */
    public fun podEnded(pod: String, namespace: String): KubeException.Api =
        KubeException.Api(KubeStatus(code = 500, status = "Failure", message = "pod not found (\"${pod}_$namespace\")"))

    /** The kubelet's report on the error channel when nothing listens on [port], as `read` throws it. */
    public fun portNotListening(pod: String, port: Int): KubeException.Api = KubeException.Api(
        KubeStatus(
            code = 500,
            status = "Failure",
            message = "error forwarding port $port to pod $pod, uid : failed to execute portforward in network namespace " +
                "\"/var/run/netns/cni-0\": failed to connect to localhost:$port inside namespace \"$pod\", IPv4: dial tcp4 " +
                "127.0.0.1:$port: connect: connection refused IPv6 dial tcp6 [::1]:$port: connect: connection refused",
        ),
    )

    /** The server does not accept `v4.channel.k8s.io` for port-forward. */
    public fun protocolNotSupported(): KubeException.Transport = FakeExecErrors.protocolNotSupported()

    /** The connection broke. */
    public fun connectionLost(): KubeException.Transport = KubeException.Transport(TransportFailure.ConnectionLost)
}
