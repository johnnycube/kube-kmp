package io.github.johnnycube.kubekmp.stream

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelCodecTest {
    private fun serverFrame(channel: Int, text: String): ByteArray =
        byteArrayOf(channel.toByte()) + text.encodeToByteArray()

    @Test
    fun encodesStdinWithChannelPrefix() {
        assertContentEquals(byteArrayOf(0, 'l'.code.toByte(), 's'.code.toByte()), ChannelCodec.encodeStdin("ls".encodeToByteArray()))
    }

    @Test
    fun encodesResizeAsJsonOnChannelFour() {
        val frame = ChannelCodec.encodeResize(columns = 120, rows = 40)
        assertEquals(4, frame[0].toInt())
        assertEquals("""{"Width":120,"Height":40}""", frame.copyOfRange(1, frame.size).decodeToString())
        assertFailsWith<IllegalArgumentException> { ChannelCodec.encodeResize(0, 40) }
    }

    @Test
    fun encodesCloseOfStdin() {
        assertContentEquals(byteArrayOf(255.toByte(), 0), ChannelCodec.encodeClose())
    }

    @Test
    fun decodesOutputChannels() {
        val stdout = ChannelCodec.decode(serverFrame(1, "hello"))
        assertTrue(stdout is StreamFrame.Stdout)
        assertEquals("hello", stdout.data.decodeToString())
        val stderr = ChannelCodec.decode(serverFrame(2, "oops"))
        assertTrue(stderr is StreamFrame.Stderr)
        assertEquals("oops", stderr.data.decodeToString())
    }

    @Test
    fun decodesSuccessfulExit() {
        val frame = ChannelCodec.decode(serverFrame(3, """{"metadata":{},"status":"Success"}"""))
        assertTrue(frame is StreamFrame.Exit)
        assertEquals(0, frame.exitCode)
    }

    @Test
    fun decodesNonZeroExitCode() {
        val body = """
            {"metadata":{},"status":"Failure","message":"command terminated with non-zero exit code",
             "reason":"NonZeroExitCode","details":{"causes":[{"reason":"ExitCode","message":"137"}]}}
        """.trimIndent()
        val frame = ChannelCodec.decode(serverFrame(3, body))
        assertTrue(frame is StreamFrame.Exit)
        assertEquals(137, frame.exitCode)
        assertEquals("NonZeroExitCode", frame.status.reason)
    }

    @Test
    fun failureWithoutExitCodeKeepsTheMessage() {
        val frame = ChannelCodec.decode(serverFrame(3, """{"status":"Failure","message":"container not found"}"""))
        assertTrue(frame is StreamFrame.Exit)
        assertNull(frame.exitCode)
        assertEquals("container not found", frame.status.message)
    }

    @Test
    fun plainTextOnTheErrorChannelIsAFailure() {
        val frame = ChannelCodec.decode(serverFrame(3, "boom"))
        assertTrue(frame is StreamFrame.Exit)
        assertNull(frame.exitCode)
        assertEquals("boom", frame.status.message)
    }

    @Test
    fun emptyAndUnknownFramesAreHarmless() {
        assertEquals(StreamFrame.Empty, ChannelCodec.decode(ByteArray(0)))
        assertEquals(StreamFrame.Empty, ChannelCodec.decode(byteArrayOf(3)))
        assertEquals(StreamFrame.Unknown(9), ChannelCodec.decode(byteArrayOf(9, 1, 2)))
    }

    @Test
    fun offersNewestProtocolFirst() {
        assertEquals(listOf("v5.channel.k8s.io", "v4.channel.k8s.io"), ChannelCodec.OFFERED_PROTOCOLS)
    }
}
