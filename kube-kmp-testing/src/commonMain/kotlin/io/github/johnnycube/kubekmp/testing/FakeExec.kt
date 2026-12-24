package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.FrameSocket
import io.github.johnnycube.kubekmp.stream.StreamChannel
import io.github.johnnycube.kubekmp.stream.TerminalSize
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

/**
 * The server side of one exec a [FakeKubeClient] opened: the command in the container, played by the test. The
 * session the code under test holds is the library's real one, running over this process with the frames of the
 * negotiated protocol, so buffering, the exit status, `closeStdin` under v4 and the errors behave as against a
 * server.
 *
 * The test writes output with [writeStdout] and [writeStderr], reads what the code sent with [readStdin] and
 * [awaitResize], and ends the command with [exit], [fail] (a failure on the error channel, as the server reports a
 * container that does not run) or [disconnect] (a broken connection).
 */
public class FakeExecProcess internal constructor(
    /** The pod the exec was opened for. */
    public val pod: ObjectRef,
    /** Options of the call: command, container, stdin, tty, the offered subprotocols. */
    public val options: ExecOptions,
    /** The subprotocol the fake server selected. */
    public val protocol: ChannelProtocol,
) {
    private val toClient = Channel<Any>(Channel.UNLIMITED)
    private val stdin = Channel<ByteArray>(Channel.UNLIMITED)
    private val resizes = Channel<TerminalSize>(Channel.UNLIMITED)

    /** True after the session sent the end of input (`closeStdin` under v5). */
    @Volatile
    public var isStdinClosed: Boolean = false
        private set

    /** True until the session closed the connection: the block of `exec` ended, or was cancelled. */
    @Volatile
    public var isOpen: Boolean = true
        private set

    @Volatile
    private var ended = false

    internal val socket: FrameSocket = object : FrameSocket {
        override val subprotocol: String = protocol.header

        override suspend fun receive(): ByteArray? {
            val next = toClient.receiveCatching().getOrNull() ?: return null
            if (next is Throwable) throw next
            return next as ByteArray
        }

        override suspend fun send(frame: ByteArray) {
            if (!isOpen || ended) throw KubeException.Transport(TransportFailure.ConnectionLost, "The fake connection is closed")
            val payload = frame.copyOfRange(1, frame.size)
            when (frame[0].toInt() and 0xFF) {
                StreamChannel.STDIN.id -> stdin.send(payload)
                StreamChannel.RESIZE.id -> {
                    val size = Json.parseToJsonElement(payload.decodeToString()) as JsonObject
                    resizes.send(TerminalSize(intOf(size, "Width"), intOf(size, "Height")))
                }
                StreamChannel.CLOSE.id -> if (payload.firstOrNull()?.toInt() == StreamChannel.STDIN.id) {
                    isStdinClosed = true
                    stdin.close()
                }
            }
        }

        override suspend fun close() {
            isOpen = false
            stdin.close()
            resizes.close()
            toClient.close()
        }

        override fun abort() {
            isOpen = false
            stdin.close()
            resizes.close()
            toClient.close()
        }
    }

    /** Writes [data] to the command's output. */
    public fun writeStdout(data: ByteArray) {
        frame(StreamChannel.STDOUT, data)
    }

    /** Writes [text] as UTF-8 to the command's output. */
    public fun writeStdout(text: String) {
        writeStdout(text.encodeToByteArray())
    }

    /** Writes [data] to the command's error output. */
    public fun writeStderr(data: ByteArray) {
        frame(StreamChannel.STDERR, data)
    }

    /** Writes [text] as UTF-8 to the command's error output. */
    public fun writeStderr(text: String) {
        writeStderr(text.encodeToByteArray())
    }

    /** The command ends with exit [code]: `Success` for 0, else `NonZeroExitCode` with the code, as the server sends. */
    public fun exit(code: Int) {
        val status = if (code == 0) {
            KubeStatus(code = 0, status = "Success")
        } else {
            KubeStatus(
                code = 0,
                status = "Failure",
                reason = "NonZeroExitCode",
                message = "command terminated with non-zero exit code: error executing command, exit code $code",
                details = StatusDetails(causes = listOf(StatusCause(reason = "ExitCode", message = code.toString()))),
            )
        }
        end(status)
    }

    /**
     * The server reports [error] on the error channel instead of an exit code, as it does for a command that cannot
     * start (see [FakeExecErrors]). `awaitExit` then throws it.
     */
    public fun fail(error: KubeException.Api) {
        end(error.status)
    }

    /** The connection breaks: `awaitExit` throws `TransportFailure.ConnectionLost`. */
    public fun disconnect() {
        ended = true
        toClient.trySend(FakeExecErrors.connectionLost())
        toClient.close()
    }

    /**
     * The next piece of input the session sent, as it was framed (at most 32 KiB). Null once the input was closed
     * and read, or the session is closed.
     */
    public suspend fun readStdin(): ByteArray? = stdin.receiveCatching().getOrNull()

    /** All input until it is closed (`closeStdin` under v5) or the session ends, as UTF-8. */
    public suspend fun readStdinText(): String = buildString {
        while (true) append((readStdin() ?: break).decodeToString())
    }

    /** The next terminal size the session sent, the initial one first. Null once the session is closed. */
    public suspend fun awaitResize(): TerminalSize? = resizes.receiveCatching().getOrNull()

    override fun toString(): String = "FakeExecProcess(${pod.key}, $options, ${protocol.header})"

    private fun frame(channel: StreamChannel, data: ByteArray) {
        check(!ended) { "The command has ended" }
        toClient.trySend(byteArrayOf(channel.id.toByte()) + data)
    }

    private fun end(status: KubeStatus) {
        frame(StreamChannel.ERROR, statusJson(status).toString().encodeToByteArray())
        ended = true
        toClient.close()
    }

    private companion object {
        fun intOf(json: JsonObject, key: String): Int = (json[key] as? JsonPrimitive)?.intOrNull ?: 0

        fun statusJson(status: KubeStatus): JsonObject = buildJsonObject {
            put("metadata", buildJsonObject { })
            put("status", status.status ?: "Failure")
            status.message?.let { put("message", it) }
            status.reason?.let { put("reason", it) }
            status.details?.let { details ->
                put(
                    "details",
                    buildJsonObject {
                        put(
                            "causes",
                            buildJsonArray {
                                for (cause in details.causes) {
                                    add(
                                        buildJsonObject {
                                            cause.reason?.let { put("reason", it) }
                                            cause.message?.let { put("message", it) }
                                        },
                                    )
                                }
                            },
                        )
                    },
                )
            }
            if (status.code != 0) put("code", status.code)
        }
    }
}

/**
 * The failures of an exec with the server's own wording (Kubernetes 1.37, containerd with runc), so that
 * `execFailureReason` classifies them as it classifies the real ones. Before the session: script them with
 * [FakeKubeClient.failExec] or [FakeKubeClient.failNext]. On the error channel, as the server reports
 * [commandNotFound]: pass them to [FakeExecProcess.fail].
 */
public object FakeExecErrors {
    /** 403: [user] may not open `pods/exec` in [namespace]; the wording of 1.35 and newer, which ask for `create`. */
    public fun forbidden(pod: String, namespace: String, user: String = "system:serviceaccount:$namespace:default"): KubeException.Api =
        KubeException.Api(
            KubeStatus(
                code = 403,
                status = "Failure",
                reason = "Forbidden",
                message = "pods \"$pod\" is forbidden: User \"$user\" cannot create resource \"pods/exec\" in API group \"\" " +
                    "in the namespace \"$namespace\"",
                details = StatusDetails(name = pod, kind = "pods"),
            ),
        )

    /** 404: the pod does not exist. */
    public fun podNotFound(pod: String): KubeException.Api = FakeLogErrors.podNotFound(pod)

    /** 400: the pod has several [containers] and the call named none. */
    public fun containerNameRequired(pod: String, containers: List<String>): KubeException.Api =
        FakeLogErrors.containerNameRequired(pod, containers)

    /** 400: the pod has no container named [container]. */
    public fun unknownContainer(pod: String, container: String): KubeException.Api = FakeLogErrors.unknownContainer(pod, container)

    /**
     * 500 before the session: [container] does not run, the kubelet does not find it among the running ones and
     * refuses the upgrade in plain text, which the client keeps as the message. Script it with [FakeKubeClient.failExec].
     */
    public fun containerNotRunning(container: String): KubeException.Api =
        KubeException.Api(KubeStatus(code = 500, status = "Failure", message = "container not found (\"$container\")"))

    /** 500 on the error channel, after the session started: the runtime (runc) cannot find [program]. */
    public fun commandNotFound(program: String): KubeException.Api = internalError(
        "error executing command in container: failed to exec in container: failed to start exec: OCI runtime exec failed: " +
            "exec failed: unable to start container process: exec: \"$program\": executable file not found in \$PATH: unknown",
    )

    /** The server accepts none of the offered subprotocols. */
    public fun protocolNotSupported(): KubeException.Transport = KubeException.Transport(
        TransportFailure.Protocol("The server accepted none of the offered subprotocols"),
        "WebSocket upgrade refused",
    )

    /** The connection broke. */
    public fun connectionLost(): KubeException.Transport = KubeException.Transport(TransportFailure.ConnectionLost)

    private fun internalError(cause: String): KubeException.Api = KubeException.Api(
        KubeStatus(
            code = 500,
            status = "Failure",
            reason = "InternalError",
            message = "Internal error occurred: $cause",
            details = StatusDetails(causes = listOf(StatusCause(message = cause))),
        ),
    )
}
