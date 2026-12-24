package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.TransportLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A WebSocket in memory: the test plays the server with raw frames of the `channel.k8s.io` protocol. */
private class ScriptedSocket(override val subprotocol: String? = ChannelProtocol.V5.header) : FrameSocket {
    private val toClient = Channel<Any>(Channel.UNLIMITED)
    val sent = Channel<ByteArray>(Channel.UNLIMITED)
    var closed = false
        private set

    /** Frames the server sent that nobody took: what an engine with an unbounded queue would hold. */
    var held = 0
        private set
    var aborted = false
        private set

    override suspend fun receive(): ByteArray? {
        val next = toClient.receiveCatching().getOrNull() ?: return null
        held--
        if (next is Throwable) throw next
        return next as ByteArray
    }

    override suspend fun send(frame: ByteArray) {
        if (closed) throw KubeException.Transport(TransportFailure.ConnectionLost)
        sent.send(frame)
    }

    override suspend fun close() {
        closed = true
        toClient.close()
    }

    /** The server keeps sending all the same: the worst an engine can do after an abort. */
    override fun abort() {
        aborted = true
    }

    fun frame(channel: Int, payload: ByteArray) {
        if (toClient.trySend(byteArrayOf(channel.toByte()) + payload).isSuccess) held++
    }

    fun stdout(text: String) = frame(1, text.encodeToByteArray())

    fun stderr(text: String) = frame(2, text.encodeToByteArray())

    fun status(json: String) = frame(3, json.encodeToByteArray())

    fun exit(code: Int) = if (code == 0) {
        status("""{"metadata":{},"status":"Success"}""")
    } else {
        status(
            """{"metadata":{},"status":"Failure","message":"command terminated with non-zero exit code: exit code $code",
            "reason":"NonZeroExitCode","details":{"causes":[{"reason":"ExitCode","message":"$code"}]}}""",
        )
    }

    /** The server closes the connection. */
    fun hangUp() {
        toClient.close()
    }

    fun breakWith(error: Throwable) {
        held++
        toClient.trySend(error)
    }

    fun sentFrames(): List<ByteArray> = buildList {
        while (true) add(sent.tryReceive().getOrNull() ?: break)
    }
}

private fun text(frame: ByteArray): String = frame.copyOfRange(1, frame.size).decodeToString()

class ExecSessionTest {
    private val limits = TransportLimits()
    private val shell = ExecOptions(listOf("sh"), stdin = true, tty = true)

    private suspend fun <R> exec(
        socket: ScriptedSocket,
        options: ExecOptions = ExecOptions(listOf("sh", "-c", "exit 3")),
        limits: TransportLimits = this.limits,
        block: suspend (ExecSession) -> R,
    ): R = ExecSessions.run(socket, options, limits, block)

    @Test
    fun theExitCodeComesFromTheErrorChannel() = runTest {
        val socket = ScriptedSocket()
        socket.stdout("partial ")
        socket.stderr("warning")
        socket.stdout("output")
        socket.exit(3)
        val (output, exit) = exec(socket) { session -> session.output.toList() to session.awaitExit() }
        assertEquals(3, exit.code)
        assertFalse(exit.isSuccess)
        assertEquals("NonZeroExitCode", exit.status.reason)
        assertEquals(listOf("Stdout", "Stderr", "Stdout"), output.map { it::class.simpleName })
        assertEquals("partial warningoutput", output.joinToString("") { it.data.decodeToString() })
        assertTrue(socket.closed, "the connection is closed when the block returns")
    }

    @Test
    fun successIsExitCodeZero() = runTest {
        val socket = ScriptedSocket(ChannelProtocol.V4.header)
        socket.exit(0)
        val exit = exec(socket) { it.awaitExit() }
        assertEquals(0, exit.code)
        assertTrue(exit.isSuccess)
    }

    @Test
    fun theExitIsReadWhileNobodyCollectsTheOutput() = runTest {
        val socket = ScriptedSocket()
        repeat(100) { socket.stdout("x".repeat(1000)) }
        socket.exit(0)
        assertEquals(0, exec(socket) { it.awaitExit() }.code)
    }

    @Test
    fun inputIsFramedOnStdinAndClosedWithTheCloseChannel() = runTest {
        val socket = ScriptedSocket()
        exec(socket, ExecOptions(listOf("cat"), stdin = true)) { session ->
            session.write("abc".encodeToByteArray())
            assertTrue(session.closeStdin())
            assertTrue(session.closeStdin(), "a second close does nothing")
            assertFailsWith<IllegalStateException> { session.write("late".encodeToByteArray()) }
            socket.exit(0)
            session.awaitExit()
        }
        val frames = socket.sentFrames()
        assertEquals(2, frames.size)
        assertContentEquals(byteArrayOf(0) + "abc".encodeToByteArray(), frames[0])
        assertContentEquals(byteArrayOf(255.toByte(), 0), frames[1])
    }

    @Test
    fun largeInputIsSplitIntoFrames() = runTest {
        val socket = ScriptedSocket()
        val data = ByteArray(80 * 1024) { (it % 251).toByte() }
        exec(socket, ExecOptions(listOf("cat"), stdin = true)) { session ->
            session.write(data)
            socket.exit(0)
            session.awaitExit()
        }
        val frames = socket.sentFrames()
        assertEquals(listOf(32 * 1024 + 1, 32 * 1024 + 1, 16 * 1024 + 1), frames.map { it.size })
        assertTrue(frames.all { it[0] == 0.toByte() })
        assertContentEquals(data, frames.fold(ByteArray(0)) { all, frame -> all + frame.copyOfRange(1, frame.size) })
    }

    @Test
    fun v4HasNoHalfClose() = runTest {
        val socket = ScriptedSocket(ChannelProtocol.V4.header)
        exec(socket, ExecOptions(listOf("cat"), stdin = true)) { session ->
            assertEquals(ChannelProtocol.V4, session.protocol)
            assertFalse(session.closeStdin())
            session.write("still open".encodeToByteArray())
            socket.exit(0)
            session.awaitExit()
        }
        assertEquals(listOf("still open"), socket.sentFrames().map(::text))
    }

    @Test
    fun theTerminalSizeIsSentFirstAndOnEveryResize() = runTest {
        val socket = ScriptedSocket()
        exec(socket, ExecOptions(listOf("sh"), stdin = true, tty = true, terminalSize = TerminalSize(80, 24))) { session ->
            session.resize(TerminalSize(120, 40))
            session.write("exit\n".encodeToByteArray())
            socket.exit(0)
            session.awaitExit()
        }
        val frames = socket.sentFrames()
        assertEquals(listOf(4, 4, 0), frames.map { it[0].toInt() })
        assertEquals("""{"Width":80,"Height":24}""", text(frames[0]))
        assertEquals("""{"Width":120,"Height":40}""", text(frames[1]))
    }

    @Test
    fun inputAndResizeNeedTheirOptions() = runTest {
        val socket = ScriptedSocket()
        exec(socket, ExecOptions(listOf("ls"))) { session ->
            assertFailsWith<IllegalStateException> { session.write(byteArrayOf(1)) }
            assertFailsWith<IllegalStateException> { session.closeStdin() }
            assertFailsWith<IllegalStateException> { session.resize(TerminalSize(80, 24)) }
        }
    }

    @Test
    fun aFailureOnTheErrorChannelIsAnApiErrorAndTheOutputStillCompletes() = runTest {
        val socket = ScriptedSocket()
        socket.status(
            """{"metadata":{},"status":"Failure","message":"Internal error occurred: unable to upgrade connection: container not found (\"app\")",
            "reason":"InternalError","details":{"causes":[{"message":"unable to upgrade connection: container not found (\"app\")"}]},"code":500}""",
        )
        val error = exec(socket, shell) { session ->
            assertEquals(emptyList(), session.output.toList())
            assertFailsWith<KubeException.Api> { session.awaitExit() }
        }
        assertEquals(500, error.code)
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, error.execFailureReason)
    }

    @Test
    fun aFailureWithoutCodeOrJsonBecomesA500() = runTest {
        val socket = ScriptedSocket()
        socket.status("boom")
        val error = exec(socket) { session -> assertFailsWith<KubeException.Api> { session.awaitExit() } }
        assertEquals(500, error.code)
        assertEquals("boom", error.status.message)
    }

    @Test
    fun aConnectionThatEndsWithoutStatusIsLost() = runTest {
        val socket = ScriptedSocket()
        socket.stdout("half")
        socket.hangUp()
        val (output, error) = exec(socket, shell) { session ->
            session.output.toList() to assertFailsWith<KubeException.Transport> { session.awaitExit() }
        }
        assertEquals("half", output.single().data.decodeToString())
        assertEquals(TransportFailure.ConnectionLost, error.failure)
        assertEquals(ExecFailureReason.CONNECTION_LOST, error.execFailureReason)
    }

    @Test
    fun aBrokenConnectionFailsTheSessionAndLaterWrites() = runTest {
        val socket = ScriptedSocket()
        socket.breakWith(KubeException.Transport(TransportFailure.ConnectionLost))
        exec(socket, shell) { session ->
            val error = assertFailsWith<KubeException.Transport> { session.awaitExit() }
            assertEquals(ExecFailureReason.CONNECTION_LOST, error.execFailureReason)
            assertFailsWith<KubeException.Transport> { session.write("ls\n".encodeToByteArray()) }
        }
    }

    @Test
    fun anUnexpectedExceptionOfTheSocketIsALostConnection() = runTest {
        val socket = ScriptedSocket()
        socket.breakWith(IllegalStateException("engine bug"))
        val error = exec(socket) { session -> assertFailsWith<KubeException.Transport> { session.awaitExit() } }
        assertEquals(TransportFailure.ConnectionLost, error.failure)
    }

    @Test
    fun inputAfterTheExitIsDropped() = runTest {
        val socket = ScriptedSocket()
        socket.exit(0)
        exec(socket, shell) { session ->
            session.awaitExit()
            session.write("too late".encodeToByteArray())
            session.resize(TerminalSize(10, 10))
        }
        assertEquals(emptyList(), socket.sentFrames())
    }

    @Test
    fun aSubprotocolThatWasNotOfferedIsRefusedBeforeTheBlock() = runTest {
        for (selected in listOf(null, "", "channel.k8s.io", "base64.channel.k8s.io")) {
            val socket = ScriptedSocket(selected)
            val error = assertFailsWith<KubeException.Transport> { exec(socket) { error("the block must not run") } }
            assertIs<TransportFailure.Protocol>(error.failure)
            assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, error.execFailureReason)
            assertTrue(socket.closed)
        }
        val v5WhenOnlyV4WasOffered = ScriptedSocket(ChannelProtocol.V5.header)
        val options = ExecOptions(listOf("ls"), protocols = listOf(ChannelProtocol.V4))
        assertFailsWith<KubeException.Transport> { exec(v5WhenOnlyV4WasOffered, options) { error("the block must not run") } }
    }

    @Test
    fun aFrameOverTheLimitFailsTheSession() = runTest {
        val socket = ScriptedSocket()
        socket.frame(1, ByteArray(1025))
        val small = TransportLimits(maxWebSocketFrameBytes = 1024)
        val error = exec(socket, limits = small) { session -> assertFailsWith<KubeException.Transport> { session.awaitExit() } }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.WEBSOCKET_FRAME, 1024), error.failure)
    }

    @Test
    fun outputNobodyCollectsIsBoundedByTheBacklogLimit() = runTest {
        val socket = ScriptedSocket()
        repeat(5) { socket.stdout("x".repeat(300)) }
        socket.exit(0)
        val small = TransportLimits(maxStreamBacklogBytes = 1000)
        val error = exec(socket, limits = small) { session -> assertFailsWith<KubeException.Transport> { session.awaitExit() } }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, 1000), error.failure)
    }

    @Test
    fun aServerThatKeepsSendingAfterTheBacklogFailureFillsNothing() = runTest {
        val socket = ScriptedSocket()
        exec(socket, limits = TransportLimits(maxStreamBacklogBytes = 1000)) { session ->
            repeat(5) { socket.stdout("x".repeat(300)) }
            assertFailsWith<KubeException.Transport> { session.awaitExit() }
            repeat(100) { socket.stdout("x".repeat(300)) }
            testScheduler.advanceUntilIdle()
            assertEquals(0, socket.held, "frames nobody takes stay in the engine's queue")
            assertTrue(socket.aborted, "a connection that failed here is ended at once")
            assertFalse(socket.closed, "the block still runs")
        }
    }

    @Test
    fun aServerThatKeepsSendingAfterTheExitFillsNothing() = runTest {
        val socket = ScriptedSocket()
        exec(socket) { session ->
            socket.stdout("before")
            socket.exit(0)
            assertEquals(0, session.awaitExit().code)
            repeat(100) { socket.stdout("after") }
            testScheduler.advanceUntilIdle()
            assertEquals(0, socket.held)
            assertFalse(socket.aborted, "the server closes after the exit, nothing is wrong")
            assertEquals(listOf("before"), session.output.toList().map { it.data.decodeToString() })
        }
    }

    @Test
    fun aConnectionThatBreaksAfterTheExitIsEndedAndChangesNothing() = runTest {
        val socket = ScriptedSocket()
        exec(socket) { session ->
            socket.stdout("before")
            socket.exit(0)
            assertEquals(0, session.awaitExit().code)
            socket.breakWith(IllegalStateException("reset"))
            testScheduler.advanceUntilIdle()
            assertTrue(socket.aborted, "nobody reads this connection any more")
            assertEquals(0, session.awaitExit().code)
            assertEquals(listOf("before"), session.output.toList().map { it.data.decodeToString() })
        }
    }

    @Test
    fun smallFramesCountWithTheirOverhead() = runTest {
        val socket = ScriptedSocket()
        repeat(100) { socket.stdout("x") }
        val small = TransportLimits(maxStreamBacklogBytes = 1000)
        val error = exec(socket, limits = small) { session -> assertFailsWith<KubeException.Transport> { session.awaitExit() } }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.STREAM_BACKLOG, 1000), error.failure)
    }

    @Test
    fun theLargestBacklogLimitDoesNotOverflow() = runTest {
        val socket = ScriptedSocket()
        socket.stdout("x")
        socket.exit(0)
        val largest = TransportLimits(maxStreamBacklogBytes = Int.MAX_VALUE, maxWebSocketFrameBytes = Int.MAX_VALUE)
        assertEquals(0, exec(socket, limits = largest) { it.awaitExit() }.code)
    }

    @Test
    fun collectedOutputFreesTheBacklog() = runTest {
        val socket = ScriptedSocket()
        val small = TransportLimits(maxStreamBacklogBytes = 1000)
        val exit = exec(socket, limits = small) { session ->
            val received = Channel<Int>(Channel.UNLIMITED)
            val collector = launch { session.output.collect { received.send(it.data.size) } }
            repeat(5) {
                socket.stdout("x".repeat(300))
                received.receive()
            }
            socket.exit(0)
            session.awaitExit().also { collector.join() }
        }
        assertEquals(0, exit.code)
    }

    @Test
    fun theOutputIsCollectedOnce() = runTest {
        val socket = ScriptedSocket()
        socket.exit(0)
        exec(socket) { session ->
            session.output.toList()
            assertFailsWith<IllegalStateException> { session.output.toList() }
        }
    }

    @Test
    fun leavingTheBlockAbandonsTheCommand() = runTest {
        val socket = ScriptedSocket()
        val session = exec(socket, shell) { it }
        assertTrue(socket.closed)
        assertFailsWith<IllegalStateException> { session.awaitExit() }
        assertEquals(emptyList(), session.output.toList())
    }

    @Test
    fun cancellingTheCallerClosesTheConnection() = runTest {
        val socket = ScriptedSocket()
        val started = CompletableDeferred<Unit>()
        val job = async {
            exec(socket, shell) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        assertFalse(socket.closed)
        job.cancel()
        job.join()
        assertTrue(socket.closed)
    }

    @Test
    fun unknownAndEmptyFramesAreSkipped() = runTest {
        val socket = ScriptedSocket()
        socket.frame(1, ByteArray(0))
        socket.frame(9, byteArrayOf(1, 2))
        socket.frame(3, ByteArray(0))
        socket.stdout("ok")
        socket.exit(0)
        val output = exec(socket) { session -> session.output.toList().also { session.awaitExit() } }
        assertEquals(listOf("ok"), output.map { it.data.decodeToString() })
    }

    @Test
    fun optionsAreValidatedAndBecomeTheQuery() {
        val options = ExecOptions(listOf("sh", "-c", "echo a b"), container = "app", stdin = true, tty = true)
        assertEquals(
            listOf(
                "command" to "sh",
                "command" to "-c",
                "command" to "echo a b",
                "container" to "app",
                "stdin" to "true",
                "stdout" to "true",
                "tty" to "true",
            ),
            options.toQuery(),
        )
        assertEquals(listOf("command" to "ls", "stdout" to "true", "stderr" to "true"), ExecOptions(listOf("ls")).toQuery())
        assertFalse("echo" in options.toString(), "the command may carry a secret")
        assertFailsWith<IllegalArgumentException> { ExecOptions(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("")) }
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("ls"), container = "Not_A_Label") }
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("ls"), stdout = false, stderr = false) }
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("ls"), tty = true, stderr = true) }
        val both = assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("sh"), tty = true, stderr = true) }
        assertTrue("stderr = false" in both.message.orEmpty(), "the message says what to pass")
        assertEquals(ExecOptions(listOf("sh"), tty = true), ExecOptions(listOf("sh"), tty = true, stderr = false))
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("ls"), terminalSize = TerminalSize(80, 24)) }
        assertFailsWith<IllegalArgumentException> { ExecOptions(listOf("ls"), protocols = emptyList()) }
        assertFailsWith<IllegalArgumentException> { TerminalSize(0, 24) }
        assertFailsWith<IllegalArgumentException> { TerminalSize(80, 65_536) }
        assertNull(ExecOptions(listOf("ls")).terminalSize)
    }
}
