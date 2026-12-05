package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.array
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.string
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Channels of the remote command protocol. The first byte of every WebSocket frame names one. */
public enum class StreamChannel(public val id: Int) {
    STDIN(0),
    STDOUT(1),
    STDERR(2),

    /** Carries one `Status` object when the command ends. */
    ERROR(3),

    /** Client to server: terminal size as JSON. */
    RESIZE(4),

    /** Client to server, `v5.channel.k8s.io` only: half-closes the channel named in the payload. */
    CLOSE(255),
}

/** A decoded frame received from the server. */
public sealed interface StreamFrame {
    public class Stdout(public val data: ByteArray) : StreamFrame
    public class Stderr(public val data: ByteArray) : StreamFrame

    /** The command ended. [exitCode] is 0 on success and null when the server gave none. */
    public data class Exit(val exitCode: Int?, val status: KubeStatus) : StreamFrame

    /** A frame on a channel this client does not know. It is ignored, never fatal. */
    public data class Unknown(val channel: Int) : StreamFrame

    /** An empty frame. Servers send these as channel openers. */
    public data object Empty : StreamFrame
}

/**
 * Encodes and decodes frames of the `channel.k8s.io` WebSocket subprotocols used by exec
 * and attach. It is pure byte work without any I/O, so it is tested without a server.
 */
public object ChannelCodec {
    public const val PROTOCOL_V5: String = "v5.channel.k8s.io"
    public const val PROTOCOL_V4: String = "v4.channel.k8s.io"

    /** Subprotocols to offer, in order of preference. */
    public val OFFERED_PROTOCOLS: List<String> = listOf(PROTOCOL_V5, PROTOCOL_V4)

    private val json = Json { ignoreUnknownKeys = true }

    public fun encodeStdin(data: ByteArray): ByteArray = frame(StreamChannel.STDIN, data)

    public fun encodeResize(columns: Int, rows: Int): ByteArray {
        require(columns > 0 && rows > 0) { "Terminal size must be positive" }
        return frame(StreamChannel.RESIZE, """{"Width":$columns,"Height":$rows}""".encodeToByteArray())
    }

    /**
     * Signals end of input for [channel]. Only valid when the server selected [PROTOCOL_V5].
     * With v4 there is no half-close and the caller has to close the whole connection.
     */
    public fun encodeClose(channel: StreamChannel = StreamChannel.STDIN): ByteArray =
        frame(StreamChannel.CLOSE, byteArrayOf(channel.id.toByte()))

    public fun decode(frame: ByteArray): StreamFrame {
        if (frame.isEmpty()) return StreamFrame.Empty
        val channel = frame[0].toInt() and 0xFF
        val payload = frame.copyOfRange(1, frame.size)
        return when (channel) {
            StreamChannel.STDOUT.id -> StreamFrame.Stdout(payload)
            StreamChannel.STDERR.id -> StreamFrame.Stderr(payload)
            StreamChannel.ERROR.id -> if (payload.isEmpty()) StreamFrame.Empty else decodeExit(payload)
            else -> StreamFrame.Unknown(channel)
        }
    }

    private fun decodeExit(payload: ByteArray): StreamFrame {
        val text = payload.decodeToString()
        val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return StreamFrame.Exit(exitCode = null, status = KubeStatus(code = 0, status = "Failure", message = text))
        val status = KubeStatus.fromJson(parsed)
        if (status.isSuccess) return StreamFrame.Exit(exitCode = 0, status = status)
        val exitCode = status.details?.array("causes")
            ?.mapNotNull { it.asObjectOrNull() }
            ?.firstOrNull { it.string("reason") == "ExitCode" }
            ?.string("message")
            ?.toIntOrNull()
        return StreamFrame.Exit(exitCode = exitCode, status = status)
    }

    private fun frame(channel: StreamChannel, payload: ByteArray): ByteArray {
        val result = ByteArray(payload.size + 1)
        result[0] = channel.id.toByte()
        payload.copyInto(result, destinationOffset = 1)
        return result
    }
}
