package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlinx.coroutines.flow.Flow

// The exec session: `GET /api/v1/namespaces/{namespace}/pods/{name}/exec` upgraded to a WebSocket with a
// `channel.k8s.io` subprotocol. The call itself is `KubeWriter.exec` in kube-kmp-writes.

/**
 * What to run in a container, and which streams to connect: the server's `PodExecOptions`. Validated like the API
 * server does, so an invalid combination fails here with [IllegalArgumentException] instead of as a 400.
 *
 * [command] runs as is, without a shell: `listOf("sh", "-c", "exit 3")` for shell syntax. With [tty] the container
 * gives the command a terminal: output arrives as stdout only, input is echoed and line-edited by the terminal, and
 * [ExecSession.resize] sets its size. That is what an interactive shell needs.
 *
 * Pass the four stream flags by name. They are in the order stdin, tty, stdout, stderr, because [stderr] depends on
 * [tty]; Kubernetes' own `PodExecOptions` has tty last.
 */
public class ExecOptions(
    /** The command and its arguments. Not empty; the first element is the program. */
    public val command: List<String>,
    /**
     * The container, a DNS-1123 label. Null lets the server pick, which works only for a pod with exactly one
     * container; otherwise the call fails with [ExecFailureReason.CONTAINER_NAME_REQUIRED].
     */
    public val container: String? = null,
    /** Connect the command's input: [ExecSession.write] and [ExecSession.closeStdin]. */
    public val stdin: Boolean = false,
    /**
     * Give the command a terminal. Excludes [stderr]: a terminal has one output, and [stderr] defaults to false
     * with it. Passing `stderr = true` with it fails.
     */
    public val tty: Boolean = false,
    /** Connect the command's output. */
    public val stdout: Boolean = true,
    /** Connect the command's error output. False by default with [tty], which has none. */
    public val stderr: Boolean = !tty,
    /**
     * The terminal size the session sends first, before any input. Only with [tty]. The server applies it
     * asynchronously, so nothing guarantees that the command sees it at its start: a command that asks at once may
     * still see 0x0, and the size arrives a moment later, as a resize (a shell redraws its prompt then). Seen on k3s
     * 1.37 under v5 in about one session of eight.
     */
    public val terminalSize: TerminalSize? = null,
    /**
     * The subprotocols offered, in order of preference. The default offers v5 then v4 in one handshake, and the
     * server picks the first it knows. Offer [ChannelProtocol.V4] alone only for a server that mishandles v5.
     */
    public val protocols: List<ChannelProtocol> = ChannelProtocol.OFFERED,
) {
    init {
        require(command.isNotEmpty() && command.first().isNotEmpty()) { "command must name a program" }
        require(container == null || (container.length <= DNS_LABEL_MAX && DNS_LABEL.matches(container))) {
            "container must be a DNS-1123 label"
        }
        require(stdin || stdout || stderr) { "at least one of stdin, stdout and stderr must be connected" }
        require(!(tty && stderr)) {
            "a terminal has no separate error output: tty excludes stderr (pass stderr = false or leave it out)"
        }
        require(terminalSize == null || tty) { "terminalSize needs tty" }
        require(protocols.isNotEmpty() && protocols.distinct().size == protocols.size) { "protocols must be distinct and not empty" }
    }

    /** Query parameters: one `command` per element, in order. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList {
        command.forEach { add("command" to it) }
        container?.let { add("container" to it) }
        if (stdin) add("stdin" to "true")
        if (stdout) add("stdout" to "true")
        if (stderr) add("stderr" to "true")
        if (tty) add("tty" to "true")
    }

    /** Never prints the command, which may carry a secret on its command line. */
    override fun toString(): String =
        "ExecOptions(${command.size} words, container=$container, stdin=$stdin, tty=$tty, stdout=$stdout, stderr=$stderr, " +
            "terminalSize=$terminalSize, protocols=${protocols.map { it.header }})"

    override fun equals(other: Any?): Boolean = other is ExecOptions &&
        other.command == command &&
        other.container == container &&
        other.stdin == stdin &&
        other.tty == tty &&
        other.stdout == stdout &&
        other.stderr == stderr &&
        other.terminalSize == terminalSize &&
        other.protocols == protocols

    override fun hashCode(): Int {
        var result = command.hashCode()
        result = 31 * result + container.hashCode()
        result = 31 * result + stdin.hashCode()
        result = 31 * result + tty.hashCode()
        result = 31 * result + stdout.hashCode()
        result = 31 * result + stderr.hashCode()
        result = 31 * result + terminalSize.hashCode()
        result = 31 * result + protocols.hashCode()
        return result
    }

    private companion object {
        val DNS_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
        const val DNS_LABEL_MAX = 63
    }
}

/** The size of a terminal in characters. Both between 1 and 65535, the range the server accepts. */
public class TerminalSize(
    /** Characters per line. */
    public val columns: Int,
    /** Lines. */
    public val rows: Int,
) {
    init {
        require(columns in 1..MAX && rows in 1..MAX) { "terminal size must be between 1 and $MAX" }
    }

    override fun equals(other: Any?): Boolean = other is TerminalSize && other.columns == columns && other.rows == rows

    override fun hashCode(): Int {
        var result = columns.hashCode()
        result = 31 * result + rows.hashCode()
        return result
    }

    override fun toString(): String = "TerminalSize(columns=$columns, rows=$rows)"

    private companion object {
        const val MAX = 65_535
    }
}

/**
 * A piece of the command's output, in the order the server sent it. [data] is untrusted bytes, exactly as the
 * command wrote them: not decoded, possibly a part of a UTF-8 sequence or of an escape sequence, which the next piece
 * continues. [toString] names the size only.
 */
public sealed interface ExecOutput {
    /** The bytes. */
    public val data: ByteArray

    /** Output of the command; with a terminal, all of it. */
    public class Stdout(override val data: ByteArray) : ExecOutput {
        override fun toString(): String = "Stdout(${data.size} bytes)"
    }

    /** Error output of the command. Never with a terminal. */
    public class Stderr(override val data: ByteArray) : ExecOutput {
        override fun toString(): String = "Stderr(${data.size} bytes)"
    }
}

/**
 * How the command ended: [code] is its exit code, 0 for success. [status] is the server's `Status` from the error
 * channel: `Success`, or `Failure` with reason `NonZeroExitCode` and the code as the `ExitCode` cause.
 */
public class ExecExit(
    /** The exit code. */
    public val code: Int,
    /** The status the server sent. */
    public val status: KubeStatus,
) {
    /** True when the command exited with 0. */
    public val isSuccess: Boolean get() = code == 0

    override fun equals(other: Any?): Boolean = other is ExecExit && other.code == code && other.status == status

    override fun hashCode(): Int {
        var result = code.hashCode()
        result = 31 * result + status.hashCode()
        return result
    }

    override fun toString(): String = "ExecExit(code=$code, status=$status)"
}

/**
 * One running command in a container, open while the block of `KubeWriter.exec` runs. Every function may be called
 * from any coroutine; [output] is collected once.
 *
 * Lifecycle: the session starts when the server accepted the WebSocket and ends when the command ends (the server
 * sends its exit status), when the connection fails, or when the block returns or is cancelled, which closes the
 * connection. A command still running then loses its input and output; whether the container stops it is up to the
 * command (a shell with a terminal gets a hangup).
 *
 * Backpressure: towards the command, [write] waits while the engine holds more than about 1 MiB of the connection
 * unsent (the client's WebSocket; a fake may differ), so a server or command that does not read makes [write] wait
 * instead of filling memory. A message the engine refuses fails the session with [TransportFailure.ConnectionLost].
 * From the command there is none: output is buffered for a collector that is behind, up to
 * `TransportLimits.maxStreamBacklogBytes` (each piece counts 64 bytes more than its data); past that the session fails
 * with `ResponseTooLarge(STREAM_BACKLOG)` rather than hold more, and its connection is ended at once. The engines read
 * the connection as fast as it delivers, so a slow collector cannot slow the command down.
 *
 * Only kube-kmp implements this interface ([KubeHandleImplementation]): new members come in minor releases.
 */
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface ExecSession {
    /** The subprotocol the server selected. [ChannelProtocol.V4] has no [closeStdin]. */
    public val protocol: ChannelProtocol

    /**
     * The output of the command, stdout and stderr interleaved as the server sent them. A cold view of one buffer:
     * collect it once (a second collection fails with [IllegalStateException]). It completes when the session ends,
     * for any reason; [awaitExit] says which. Output that nobody collects counts against the backlog limit.
     */
    public val output: Flow<ExecOutput>

    /**
     * Sends [data] to the command's input, in frames of at most 32 KiB. Returns when they are handed to the engine,
     * which may take a while when the network is behind; see "Backpressure" above. Writers on several coroutines at once may interleave
     * their frames: one writer at a time keeps the input in order. Throws [IllegalStateException] without
     * [ExecOptions.stdin] or after [closeStdin], and the session's failure once the connection failed. After the
     * command ended, input is dropped.
     */
    public suspend fun write(data: ByteArray)

    /**
     * Ends the command's input, as end of file. Returns false under [ChannelProtocol.V4], which cannot do that: the
     * command then reads until the session is closed. Calling it twice does nothing the second time.
     */
    public suspend fun closeStdin(): Boolean

    /**
     * Sets the terminal size, for example after the screen rotated. Throws [IllegalStateException] without
     * [ExecOptions.tty]. Dropped after the command ended.
     */
    public suspend fun resize(size: TerminalSize)

    /**
     * Waits until the command ends and returns its exit. Throws:
     * - [KubeException.Api] when the server reports a failure instead of an exit code, for example a command that
     *   does not exist; see [execFailureReason].
     * - [KubeException.Transport] when the connection failed ([TransportFailure.ConnectionLost]), a frame was larger
     *   than the frame limit, or output was not collected in time ([SizeLimit.STREAM_BACKLOG]).
     * - [IllegalStateException] when the session was closed before the command ended.
     */
    public suspend fun awaitExit(): ExecExit
}

/**
 * Why an exec failed, read from its [KubeException] with [execFailureReason]. These are the failures an app shows as
 * states rather than as errors: a missing permission, a pod or container that is not there or does not run, a
 * server that does not speak the protocol, a connection that broke. New reasons may be added in a minor release: keep
 * an `else` branch.
 */
public enum class ExecFailureReason {
    /**
     * 403: the caller may not open `pods/exec` of this pod. A WebSocket exec needs `get` on `pods/exec`, and from
     * Kubernetes 1.35 also `create` (`AuthorizePodWebsocketUpgradeCreatePermission`, beta and on by default):
     * measured on 1.34 (`get` alone works, `create` alone is refused) and 1.37 (both needed).
     */
    FORBIDDEN,

    /** 404: the pod does not exist (`pods "p" not found`). */
    POD_NOT_FOUND,

    /** 400: the pod has more than one container and the call named none (`a container name must be specified ...`). */
    CONTAINER_NAME_REQUIRED,

    /** 400: the pod has no container of that name (`container c is not valid for pod p`). */
    UNKNOWN_CONTAINER,

    /**
     * The container does not run: it has not started, has ended, or the pod has no node yet. The kubelet refuses
     * the upgrade with `container not found ("c")` (500, plain text) for a container that is not running, under v5
     * and v4 (seen on 1.37); the API server answers `pod p does not have a host assigned` (400) for a pod that is not
     * scheduled.
     */
    CONTAINER_NOT_RUNNING,

    /**
     * The container runtime could not start the command: the program does not exist or is not executable. The
     * wording is the runtime's (runc: `executable file not found in $PATH`, `no such file or directory`).
     */
    COMMAND_NOT_FOUND,

    /**
     * The server accepted none of the offered subprotocols ([ExecOptions.protocols]), or selected one that was not
     * offered. A server without WebSocket exec, or a proxy in front of it that does not pass WebSockets. Also a
     * call that needs `v5.channel.k8s.io` on a server that speaks `v4.channel.k8s.io` only: `execAndCollect` with
     * input, which must end the input.
     */
    PROTOCOL_NOT_SUPPORTED,

    /** The connection broke, or stopped answering pings, before the command ended. */
    CONNECTION_LOST,
}

/**
 * Why an exec failed, or null when the failure is none of the known ones (then the exception itself is shown).
 *
 * The API server gives most of these answers no machine-readable reason beyond the HTTP code; the message tells
 * them apart. The phrases matched have been stable for years; the runtime's wording of [ExecFailureReason.COMMAND_NOT_FOUND]
 * is seen on containerd with runc. Pod and container names are DNS names without spaces or quotes, so they cannot
 * fake a phrase. The message stays untrusted text.
 */
public val KubeException.execFailureReason: ExecFailureReason?
    get() = when (this) {
        is KubeException.Api -> apiReason(code, status.message.orEmpty())
        is KubeException.Transport -> when (failure) {
            is TransportFailure.Protocol -> ExecFailureReason.PROTOCOL_NOT_SUPPORTED
            TransportFailure.ConnectionLost -> ExecFailureReason.CONNECTION_LOST
            else -> null
        }
        else -> null
    }

private fun apiReason(code: Int, message: String): ExecFailureReason? = when {
    code == FORBIDDEN -> ExecFailureReason.FORBIDDEN
    code == NOT_FOUND -> ExecFailureReason.POD_NOT_FOUND
    "a container name must be specified" in message -> ExecFailureReason.CONTAINER_NAME_REQUIRED
    message.startsWith("container ") && " is not valid for pod " in message -> ExecFailureReason.UNKNOWN_CONTAINER
    "container not found (\"" in message -> ExecFailureReason.CONTAINER_NOT_RUNNING
    " does not have a host assigned" in message -> ExecFailureReason.CONTAINER_NOT_RUNNING
    "executable file not found" in message || "not found in \$PATH" in message -> ExecFailureReason.COMMAND_NOT_FOUND
    "exec failed" in message && "no such file or directory" in message -> ExecFailureReason.COMMAND_NOT_FOUND
    else -> null
}

private const val FORBIDDEN = 403
private const val NOT_FOUND = 404
