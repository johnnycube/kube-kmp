package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelCodecTest {
    private val codec = ChannelCodec(ChannelProtocol.V5)

    private fun serverFrame(channel: Int, text: String): ByteArray =
        byteArrayOf(channel.toByte()) + text.encodeToByteArray()

    @Test
    fun encodesStdinWithChannelPrefix() {
        assertContentEquals(byteArrayOf(0, 'l'.code.toByte(), 's'.code.toByte()), codec.encodeStdin("ls".encodeToByteArray()))
    }

    @Test
    fun encodesResizeAsJsonOnChannelFour() {
        val frame = codec.encodeResize(columns = 120, rows = 40)
        assertEquals(4, frame[0].toInt())
        assertEquals("""{"Width":120,"Height":40}""", frame.copyOfRange(1, frame.size).decodeToString())
        assertFailsWith<IllegalArgumentException> { codec.encodeResize(0, 40) }
    }

    @Test
    fun encodesCloseOfStdin() {
        assertContentEquals(byteArrayOf(255.toByte(), 0), codec.encodeClose())
    }

    @Test
    fun decodesOutputChannels() {
        val stdout = codec.decode(serverFrame(1, "hello"))
        assertTrue(stdout is StreamFrame.Stdout)
        assertEquals("hello", stdout.data.decodeToString())
        val stderr = codec.decode(serverFrame(2, "oops"))
        assertTrue(stderr is StreamFrame.Stderr)
        assertEquals("oops", stderr.data.decodeToString())
    }

    @Test
    fun decodesSuccessfulExit() {
        val frame = codec.decode(serverFrame(3, """{"metadata":{},"status":"Success"}"""))
        assertTrue(frame is StreamFrame.Exit)
        assertEquals(0, frame.exitCode)
    }

    @Test
    fun decodesNonZeroExitCode() {
        val body = """
            {"metadata":{},"status":"Failure","message":"command terminated with non-zero exit code",
             "reason":"NonZeroExitCode","details":{"causes":[{"reason":"ExitCode","message":"137"}]}}
        """.trimIndent()
        val frame = codec.decode(serverFrame(3, body))
        assertTrue(frame is StreamFrame.Exit)
        assertEquals(137, frame.exitCode)
        assertEquals("NonZeroExitCode", frame.status.reason)
    }

    @Test
    fun failureWithoutExitCodeKeepsTheMessage() {
        val frame = codec.decode(serverFrame(3, """{"status":"Failure","message":"container not found"}"""))
        assertTrue(frame is StreamFrame.Exit)
        assertNull(frame.exitCode)
        assertEquals("container not found", frame.status.message)
    }

    @Test
    fun plainTextOnTheErrorChannelIsAFailure() {
        val frame = codec.decode(serverFrame(3, "boom"))
        assertTrue(frame is StreamFrame.Exit)
        assertNull(frame.exitCode)
        assertEquals("boom", frame.status.message)
    }

    @Test
    fun aStatusOverTheLimitsIsAFailureAndNeverThrows() {
        val deep = """{"status":"Success","x":""" + "[".repeat(200_000) + "]".repeat(200_000) + "}"
        val large = """{"status":"Success","x":[""" + "0,".repeat(20_000) + "0]}"
        for (body in listOf(deep, large)) {
            val frame = codec.decode(serverFrame(3, body))
            assertTrue(frame is StreamFrame.Exit)
            assertNull(frame.exitCode, "a status that was not read is no success")
        }
    }

    @Test
    fun emptyAndUnknownFramesAreHarmless() {
        assertEquals(StreamFrame.Empty, codec.decode(ByteArray(0)))
        assertEquals(StreamFrame.Empty, codec.decode(byteArrayOf(3)))
        assertEquals(StreamFrame.Unknown(9), codec.decode(byteArrayOf(9, 1, 2)))
    }

    @Test
    fun offersNewestProtocolFirst() {
        assertEquals(listOf("v5.channel.k8s.io", "v4.channel.k8s.io"), ChannelProtocol.OFFERED.map { it.header })
        assertFalse((ChannelProtocol.OFFERED as Any) is MutableList<*>, "one list for the whole process")
    }

    @Test
    fun negotiationAcceptsOnlyOfferedProtocols() {
        assertEquals(ChannelProtocol.V4, ChannelProtocol.negotiated("v4.channel.k8s.io"))
        assertEquals(ChannelProtocol.V5, ChannelProtocol.negotiated(" v5.channel.k8s.io "))
        for (bad in listOf(null, "", "channel.k8s.io", "base64.channel.k8s.io", "v6.channel.k8s.io")) {
            val error = assertFailsWith<KubeException.Transport>("accepted $bad") { ChannelProtocol.negotiated(bad) }
            assertIs<TransportFailure.Protocol>(error.failure)
        }
    }

    @Test
    fun closeIsRefusedOnV4() {
        assertFailsWith<IllegalStateException> { ChannelCodec(ChannelProtocol.V4).encodeClose() }
    }

    /** They are internal, so PublicModelsTest, which reads the dumps, does not see them. */
    @Test
    fun framesAreEqualByWhatTheyHold() {
        val success = """{"metadata":{},"status":"Success"}"""
        val exit = codec.decode(serverFrame(3, success))
        assertEquals(exit, codec.decode(serverFrame(3, success)))
        assertEquals(exit.hashCode(), codec.decode(serverFrame(3, success)).hashCode())
        assertFalse(exit == codec.decode(serverFrame(3, """{"metadata":{},"status":"Failure","message":"no"}""")))
        assertTrue("exitCode=0" in exit.toString(), "$exit")
        val unknown = StreamFrame.Unknown(9)
        assertEquals(unknown.hashCode(), StreamFrame.Unknown(9).hashCode())
        assertFalse(unknown == StreamFrame.Unknown(8))
        assertEquals("Unknown(channel=9)", unknown.toString())
    }
}
