package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.execAndCollect
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecFailureReason
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.stream.execFailureReason
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeExecTest {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    private val web = pods.obj("web", "shop")
    private val shell = ExecOptions(listOf("sh"), stdin = true, tty = true, terminalSize = TerminalSize(80, 24))

    @Test
    fun theTestPlaysTheCommand() = runTest {
        val client = FakeKubeClient()
        val command = async {
            val process = client.awaitExec()
            assertEquals(listOf("sh", "-c", "cat"), process.options.command)
            assertEquals(ChannelProtocol.V5, process.protocol)
            assertEquals("hello", process.readStdinText())
            assertTrue(process.isStdinClosed)
            process.writeStdout("hello")
            process.writeStderr("note")
            process.exit(3)
        }
        val result = client.writer().execAndCollect(
            web,
            ExecOptions(listOf("sh", "-c", "cat"), stdin = true),
            input = "hello".encodeToByteArray(),
        )
        command.await()
        assertEquals(3, result.exit.code)
        assertEquals("NonZeroExitCode", result.exit.status.reason)
        assertEquals("hello", result.stdout.decodeToString())
        assertEquals("note", result.stderr.decodeToString())
        val call = client.calls.single()
        assertEquals(Verb.EXEC, call.verb)
        assertEquals(
            "/api/v1/namespaces/shop/pods/web/exec?command=sh&command=-c&command=cat&stdin=true&stdout=true&stderr=true",
            call.path,
        )
    }

    @Test
    fun aTerminalSessionWithResizes() = runTest {
        val client = FakeKubeClient()
        launch {
            val process = client.awaitExec()
            assertEquals(TerminalSize(80, 24), process.awaitResize())
            assertEquals("stty size\n", process.readStdin()?.decodeToString())
            process.writeStdout("24 80\r\n")
            assertEquals(TerminalSize(100, 30), process.awaitResize())
            process.exit(0)
        }
        val (output, exit) = client.writer().exec(web, shell) { session ->
            val collected = async { session.output.toList() }
            session.write("stty size\n".encodeToByteArray())
            session.resize(TerminalSize(100, 30))
            collected.await() to session.awaitExit()
        }
        assertEquals("24 80\r\n", output.single().data.decodeToString())
        assertTrue(exit.isSuccess)
        assertFalse(client.openedExecs.single().isOpen, "the session closed its connection")
    }

    @Test
    fun failuresBeforeTheSessionAreScripted() = runTest {
        val client = FakeKubeClient()
        client.failExec(web, FakeExecErrors.forbidden("web", "shop"))
        val other = pods.obj("db", "shop")
        client.failExec(other, FakeExecErrors.unknownContainer("db", "nope"), container = "nope")
        client.failNext(Verb.EXEC, FakeExecErrors.protocolNotSupported())
        val reasons = listOf(
            assertFailsWith<KubeException.Transport> { client.writer().exec(other, ExecOptions(listOf("ls"))) { error("no session") } },
            assertFailsWith<KubeException.Api> { client.writer().exec(web, ExecOptions(listOf("ls"))) { error("no session") } },
            assertFailsWith<KubeException.Api> {
                client.writer().exec(other, ExecOptions(listOf("ls"), container = "nope")) { error("no session") }
            },
        ).map { it.execFailureReason }
        assertEquals(
            listOf(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, ExecFailureReason.FORBIDDEN, ExecFailureReason.UNKNOWN_CONTAINER),
            reasons,
        )
        assertEquals(3, client.calls.count { it.verb == Verb.EXEC })
        assertTrue(client.openedExecs.isEmpty())
    }

    @Test
    fun aStoppedContainerACommandThatFailsToStartAndALostConnection() = runTest {
        val client = FakeKubeClient()
        val stopped = pods.obj("stopped", "shop")
        client.failExec(stopped, FakeExecErrors.containerNotRunning("app"))
        val notRunning = assertFailsWith<KubeException.Api> { client.writer().exec(stopped, shell) { error("no session") } }
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, notRunning.execFailureReason)

        launch { client.awaitExec().fail(FakeExecErrors.commandNotFound("bash")) }
        val noBash = client.writer().exec(web, ExecOptions(listOf("bash"))) { session ->
            assertFailsWith<KubeException.Api> { session.awaitExit() }
        }
        assertEquals(ExecFailureReason.COMMAND_NOT_FOUND, noBash.execFailureReason)

        launch {
            val process = client.awaitExec()
            process.writeStdout("$ ")
            process.disconnect()
        }
        val lost = client.writer().exec(web, shell) { session ->
            assertEquals("$ ", session.output.toList().single().data.decodeToString())
            assertFailsWith<KubeException.Transport> { session.awaitExit() }
        }
        assertEquals(ExecFailureReason.CONNECTION_LOST, lost.execFailureReason)
    }

    @Test
    fun anOlderServerSpeaksV4Only() = runTest {
        val client = FakeKubeClient().apply { execProtocol = ChannelProtocol.V4 }
        launch {
            val process = client.awaitExec()
            assertEquals(ChannelProtocol.V4, process.protocol)
            assertEquals("data", process.readStdin()?.decodeToString())
            process.exit(0)
        }
        client.writer().exec(web, ExecOptions(listOf("cat"), stdin = true)) { session ->
            assertFalse(session.closeStdin())
            session.write("data".encodeToByteArray())
            session.awaitExit()
        }
        val v5Only = ExecOptions(listOf("ls"), protocols = listOf(ChannelProtocol.V5))
        val refused = assertFailsWith<KubeException.Transport> { client.writer().exec(web, v5Only) { error("no session") } }
        assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, refused.execFailureReason)
    }

    @Test
    fun collectingWithInputNeedsTheEndOfInput() = runTest {
        val client = FakeKubeClient().apply { execProtocol = ChannelProtocol.V4 }
        val cat = ExecOptions(listOf("cat"), stdin = true)
        val v4 = assertFailsWith<KubeException.Transport> { client.writer().execAndCollect(web, cat, input = "x".encodeToByteArray()) }
        assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, v4.execFailureReason)
        assertEquals(emptyList(), client.openedExecs, "the command never starts")
        val v4Only = ExecOptions(listOf("cat"), stdin = true, protocols = listOf(ChannelProtocol.V4))
        assertFailsWith<IllegalArgumentException> { client.writer().execAndCollect(web, v4Only, input = "x".encodeToByteArray()) }

        val tooMuch = ByteArray(1024 * 1024 + 1)
        assertFailsWith<IllegalArgumentException> { client.writer().execAndCollect(web, cat, input = tooMuch) }
        assertEquals(0, client.openedExecs.size, "nothing is opened for input over the limit")

        launch { client.awaitExec { it.options.command == listOf("true") }.exit(0) }
        assertEquals(0, client.writer().execAndCollect(web, ExecOptions(listOf("true"))).exit.code, "without input v4 is fine")
    }

    @Test
    fun exactlyTheInputLimitIsAccepted() = runTest {
        val client = FakeKubeClient()
        val limit = 1024 * 1024
        launch {
            val process = client.awaitExec()
            var received = 0
            while (true) received += process.readStdin()?.size ?: break
            assertTrue(process.isStdinClosed)
            process.writeStdout(received.toString())
            process.exit(0)
        }
        val result = client.writer().execAndCollect(web, ExecOptions(listOf("wc", "-c"), stdin = true), input = ByteArray(limit))
        assertEquals(limit.toString(), result.stdout.decodeToString())
    }

    @Test
    fun aSessionLeftEarlyClosesTheProcessSide() = runTest {
        val client = FakeKubeClient()
        client.writer().exec(web, shell) { }
        val process = client.awaitExec()
        assertFalse(process.isOpen)
        assertEquals(TerminalSize(80, 24), process.awaitResize())
        assertNull(process.awaitResize())
        assertNull(process.readStdin())
    }
}
