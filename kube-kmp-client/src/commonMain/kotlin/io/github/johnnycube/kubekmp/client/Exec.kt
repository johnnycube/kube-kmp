package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.stream.ExecExit
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecOutput
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.execFailureReason
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * What a command without interaction produced: its exit and its output, each kept up to the limit of
 * [execAndCollect]. The output is untrusted bytes; [toString] names sizes only.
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
 * Runs a command to its end and collects its output: [KubeClient.exec] for a command without interaction, such as
 * `listOf("sh", "-c", "command -v bash")` to find a shell. [input], if given, is written to the command's input,
 * which is then closed; that needs [ExecOptions.stdin], and the end of input only reaches the command under
 * `v5.channel.k8s.io` (see [ExecSession.closeStdin]).
 *
 * Output past [maxOutputBytes] (stdout and stderr together) is read and dropped, and the result says so. Throws what
 * [KubeClient.exec] and [ExecSession.awaitExit] throw; [execFailureReason] names the known cases.
 */
public suspend fun KubeClient.execAndCollect(
    pod: ObjectRef,
    options: ExecOptions,
    input: ByteArray? = null,
    maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
): ExecResult {
    require(maxOutputBytes >= 0) { "maxOutputBytes must not be negative" }
    require(input == null || options.stdin) { "input needs ExecOptions.stdin" }
    return exec(pod, options) { session ->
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

/** The default output limit of [execAndCollect]: 1 MiB. */
private const val DEFAULT_MAX_OUTPUT_BYTES = 1024 * 1024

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
