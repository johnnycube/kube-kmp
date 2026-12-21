package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Channels of the remote command protocol. The first byte of every WebSocket frame names one. */
public enum class StreamChannel(
    /** The channel byte. */
    public val id: Int,
) {
    /** Client to server: input of the command. */
    STDIN(0),

    /** Server to client: output of the command. */
    STDOUT(1),

    /** Server to client: error output of the command. */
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
    /** Output of the command. */
    public class Stdout(public val data: ByteArray) : StreamFrame

    /** Error output of the command. */
    public class Stderr(public val data: ByteArray) : StreamFrame

    /** The command ended. [exitCode] is 0 on success and null when the server gave none. */
    public class Exit(public val exitCode: Int?, public val status: KubeStatus) : StreamFrame {
        override fun equals(other: Any?): Boolean = other is Exit && other.exitCode == exitCode && other.status == status

        override fun hashCode(): Int {
            var result = exitCode.hashCode()
            result = 31 * result + status.hashCode()
            return result
        }

        override fun toString(): String = "Exit(exitCode=$exitCode, status=$status)"
    }

    /** A frame on a channel this client does not know. It is ignored, never fatal. */
    public class Unknown(public val channel: Int) : StreamFrame {
        override fun equals(other: Any?): Boolean = other is Unknown && other.channel == channel

        override fun hashCode(): Int = channel.hashCode()

        override fun toString(): String = "Unknown(channel=$channel)"
    }

    /** An empty frame. Servers send these as channel openers. */
    public data object Empty : StreamFrame
}

/**
 * The `channel.k8s.io` subprotocols, in order of preference. kubectl defaults to WebSocket with v5 since
 * Kubernetes 1.31; v4 is the fallback for older clusters.
 */
public enum class ChannelProtocol(
    /** Value of `Sec-WebSocket-Protocol`. */
    public val header: String,
    /** True when the protocol has the [StreamChannel.CLOSE] half-close. */
    public val supportsClose: Boolean,
) {
    /** `v5.channel.k8s.io`: adds the close channel. */
    V5("v5.channel.k8s.io", supportsClose = true),

    /** `v4.channel.k8s.io`: no half-close; ending input means closing the connection. */
    V4("v4.channel.k8s.io", supportsClose = false),
    ;

    public companion object {
        /** Subprotocols to offer, in order of preference. */
        public val OFFERED: List<ChannelProtocol> = listOf(V5, V4)

        /**
         * The protocol the server selected, from its `Sec-WebSocket-Protocol` answer. Throws
         * [KubeException.Transport] with [TransportFailure.Protocol] when the server selected none or one that
         * was not offered: the session must then be aborted, never guessed (transport requirement 18).
         */
        public fun negotiated(selected: String?): ChannelProtocol {
            val value = selected?.trim()
            return OFFERED.firstOrNull { it.header == value }
                ?: throw KubeException.Transport(
                    TransportFailure.Protocol("The server selected a subprotocol that was not offered"),
                    "WebSocket subprotocol not offered: ${value?.take(64) ?: "none"}",
                )
        }
    }
}

/**
 * Encodes and decodes frames of the negotiated `channel.k8s.io` WebSocket subprotocol used by exec and attach.
 * Pure byte work without I/O, so it is tested without a server.
 *
 * Contract for the WebSocket session built on it (next phase):
 * - Offer [ChannelProtocol.OFFERED]; build the codec from [ChannelProtocol.negotiated] and abort the session
 *   when that throws.
 * - Use the same TLS configuration, engine and credentials as REST calls of the cluster, and set the
 *   engine's maximum frame size to `TransportLimits.maxWebSocketFrameBytes`.
 * - A bearer token in `Sec-WebSocket-Protocol` (`base64url.bearer.authorization.k8s.io.`) is a secret; log
 *   headers only through `SensitiveHeaders.redact`.
 */
public class ChannelCodec(
    /** The protocol the server selected. */
    public val protocol: ChannelProtocol,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** A stdin frame. */
    public fun encodeStdin(data: ByteArray): ByteArray = frame(StreamChannel.STDIN, data)

    /** A resize frame with the terminal size in characters. */
    public fun encodeResize(columns: Int, rows: Int): ByteArray {
        require(columns > 0 && rows > 0) { "Terminal size must be positive" }
        return frame(StreamChannel.RESIZE, """{"Width":$columns,"Height":$rows}""".encodeToByteArray())
    }

    /**
     * Signals end of input for [channel]. Throws [IllegalStateException] under [ChannelProtocol.V4], which has
     * no half-close: the caller has to close the whole connection instead.
     */
    public fun encodeClose(channel: StreamChannel = StreamChannel.STDIN): ByteArray {
        check(protocol.supportsClose) { "${protocol.header} has no close channel; close the connection instead" }
        return frame(StreamChannel.CLOSE, byteArrayOf(channel.id.toByte()))
    }

    /** Decodes one frame from the server. Never throws: unknown channels and garbage on the error channel are tolerated. */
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
        val parsed = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: return StreamFrame.Exit(exitCode = null, status = KubeStatus(code = 0, status = "Failure", message = text))
        val status = KubeStatus.fromJson(parsed)
        if (status.isSuccess) return StreamFrame.Exit(exitCode = 0, status = status)
        val exitCode = status.details?.causes
            ?.firstOrNull { it.reason == "ExitCode" }
            ?.message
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
