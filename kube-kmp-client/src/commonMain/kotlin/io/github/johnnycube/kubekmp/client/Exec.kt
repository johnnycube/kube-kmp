package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecExit
import io.github.johnnycube.kubekmp.stream.ExecFailureReason
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecOutput
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.execFailureReason
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * What a command without interaction produced: its exit and its output, each kept up to the limit of
 * [execAndCollect]. The output is untrusted bytes; [toString] names sizes only. Two results are equal only when they are
 * the same instance: compare the fields, the bytes with `contentEquals`.
 */
public class ExecResult(
    /** How the command ended. */
    public val exit: ExecExit,
    /** The start of its output. */
    public val stdout: ByteArray,
    /** The start of its error output. */
    public val stderr: ByteArray,
    /** True when output was dropped because it passed the limit. */
    public val truncated: Boolean,
) {
    override fun toString(): String =
        "ExecResult(exit=${exit.code}, stdout=${stdout.size} bytes, stderr=${stderr.size} bytes, truncated=$truncated)"
}

/**
 * Runs a command to its end and collects its output: [KubeWriter.exec] for a command without interaction, such as
 * `listOf("sh", "-c", "command -v bash")` to find a shell. [input], if given, is written to the command's input,
 * which is then closed; that needs [ExecOptions.stdin]. [input] is at most 1 MiB: it waits in memory until the
 * network takes it (see "Backpressure" at [ExecSession]), and a command fed more belongs in [KubeWriter.exec] with
 * input in steps. The end of input reaches the command only under `v5.channel.k8s.io`, so a call with [input] offers
 * that protocol alone, whatever else [ExecOptions.protocols] names, and [ExecOptions.protocols] must contain it. A
 * server that speaks `v4.channel.k8s.io` only (before Kubernetes 1.30) then refuses the upgrade: the call fails with
 * [KubeException.Transport] and [TransportFailure.Protocol] ([ExecFailureReason.PROTOCOL_NOT_SUPPORTED]), and the
 * command never started.
 *
 * Output past [maxOutputBytes] (stdout and stderr together) is read and dropped, and the result says so. Throws what
 * [KubeWriter.exec] and [ExecSession.awaitExit] throw; [execFailureReason] names the known cases.
 */
@KubeWriteApi
public suspend fun KubeWriter.execAndCollect(
    pod: ObjectRef,
    options: ExecOptions,
    input: ByteArray? = null,
    maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
): ExecResult {
    require(maxOutputBytes >= 0) { "maxOutputBytes must not be negative" }
    require(input == null || options.stdin) { "input needs ExecOptions.stdin" }
    require(input == null || input.size <= MAX_INPUT_BYTES) { "input must be at most $MAX_INPUT_BYTES bytes" }
    require(input == null || ChannelProtocol.V5 in options.protocols) {
        "input needs ${ChannelProtocol.V5.header} in ExecOptions.protocols"
    }
    return exec(pod, if (input == null) options else options.offering(ChannelProtocol.V5)) { session ->
        // A second line only: with v5 alone on offer no other protocol is accepted.
        if (input != null && !session.protocol.supportsClose) {
            throw KubeException.Transport(
                TransportFailure.Protocol("The server speaks ${session.protocol.header}, which cannot end the input"),
                "execAndCollect with input needs v5.channel.k8s.io",
            )
        }
        coroutineScope {
            if (input != null) {
                launch {
                    session.write(input)
                    session.closeStdin()
                }
            }
            val stdout = OutputBuffer()
            val stderr = OutputBuffer()
            var kept = 0
            var truncated = false
            session.output.collect { piece ->
                val room = maxOutputBytes - kept
                val take = minOf(room, piece.data.size)
                if (take < piece.data.size) truncated = true
                if (take > 0) {
                    (if (piece is ExecOutput.Stdout) stdout else stderr).add(piece.data, take)
                    kept += take
                }
            }
            ExecResult(session.awaitExit(), stdout.bytes(), stderr.bytes(), truncated)
        }
    }
}

/** The same command with [protocol] alone on offer. Every property of [ExecOptions] is named here: add a new one. */
private fun ExecOptions.offering(protocol: ChannelProtocol): ExecOptions = ExecOptions(
    command = command,
    container = container,
    stdin = stdin,
    tty = tty,
    stdout = stdout,
    stderr = stderr,
    terminalSize = terminalSize,
    protocols = listOf(protocol),
)

/** The default output limit of [execAndCollect]: 1 MiB. */
private const val DEFAULT_MAX_OUTPUT_BYTES = 1024 * 1024

/**
 * The input limit of [execAndCollect]: 1 MiB, like the output. Input waits in memory until the network takes it,
 * and OkHttp closes a WebSocket with more than 16 MiB queued; this stays far below that.
 */
private const val MAX_INPUT_BYTES = 1024 * 1024

private class OutputBuffer {
    private val parts = ArrayList<ByteArray>()

    fun add(data: ByteArray, count: Int) {
        parts += if (count == data.size) data else data.copyOf(count)
    }

    fun bytes(): ByteArray {
        val result = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(result, offset)
            offset += part.size
        }
        return result
    }
}
