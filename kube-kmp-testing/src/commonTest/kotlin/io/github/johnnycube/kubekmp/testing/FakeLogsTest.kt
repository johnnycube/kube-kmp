package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.LogLine
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.LogUnavailableReason
import io.github.johnnycube.kubekmp.client.logUnavailableReason
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val web = pods.obj("web-1", "shop")
private val api = pods.obj("api-1", "payments")
private val t0 = Instant.parse("2026-12-05T19:37:29.681598799Z")

/** What [FakeKubeClient] offers for logs beyond the shared contract. */
class FakeLogsTest {
    @Test
    fun scriptsMatchContainerAndPreviousAndFallBackToAnyContainer() = runTest {
        val client = FakeKubeClient()
        client.setLogs(web, listOf(LogLine("any container")))
        client.setLogs(web, listOf(LogLine("sidecar")), container = "sidecar")
        client.setLogs(web, listOf(LogLine("before the restart")), container = "nginx", previous = true)
        assertEquals(listOf("any container"), client.logs(web, LogOptions(container = "nginx")).toList().map { it.text })
        assertEquals(listOf("sidecar"), client.logs(web, LogOptions(container = "sidecar")).toList().map { it.text })
        val previous = client.logs(web, LogOptions(container = "nginx", previous = true)).toList()
        assertEquals(listOf("before the restart"), previous.map { it.text })
        assertEquals(3, client.openedLogStreams.size)
        assertFalse(client.openedLogStreams.any { it.isActive })
    }

    @Test
    fun cannedLinesHonourTailSinceTimeAndTimestamps() = runTest {
        val client = FakeKubeClient()
        val lines = listOf(LogLine("a", t0), LogLine("b", t0 + 1.seconds), LogLine("untimed"), LogLine("c", t0 + 2.seconds))
        client.setLogs(web, lines)
        assertEquals(lines.takeLast(2), client.logs(web, LogOptions(tailLines = 2, timestamps = true)).toList())
        assertEquals(emptyList(), client.logs(web, LogOptions(tailLines = 0)).toList())
        // sinceTime counts whole seconds, as the kubelet does; lines without a timestamp stay.
        val since = client.logs(web, LogOptions(sinceTime = t0 + 1.seconds, timestamps = true)).toList()
        assertEquals(listOf("b", "untimed", "c"), since.map { it.text })
        assertTrue(client.logs(web).toList().all { it.timestamp == null }, "no timestamps unless asked for")
    }

    @Test
    fun aFollowedScriptSendsItsLinesThenStaysOpenForTheTest() = runTest {
        val client = FakeKubeClient()
        client.setLogs(api, listOf(LogLine("starting"), LogLine("database unreachable")))
        val received = mutableListOf<String>()
        val job = launch { client.logs(api, LogOptions(follow = true)).collect { received += it.text } }
        val stream = client.awaitLogStream { it.pod == api }
        runCurrent()
        assertEquals(listOf("starting", "database unreachable"), received)
        assertTrue(stream.isActive)
        stream.send(LogLine("starting"))
        stream.close()
        job.join()
        assertEquals(3, received.size)
    }

    @Test
    fun aStreamWithoutScriptIsDrivenByTheTestAlsoWithoutFollow() = runTest {
        val client = FakeKubeClient()
        val received = mutableListOf<LogLine>()
        val job = launch { client.logs(web, LogOptions(container = "nginx", tailLines = 10)).collect { received += it } }
        val stream = client.awaitLogStream()
        assertEquals(LogOptions(container = "nginx", tailLines = 10), stream.options)
        stream.send(LogLine("one", t0))
        stream.close()
        job.join()
        assertEquals(listOf(LogLine("one")), received, "the timestamp was not asked for")
    }

    @Test
    fun aScriptReplacesTheOneBeforeIt() = runTest {
        val client = FakeKubeClient()
        client.failLogs(web, FakeLogErrors.containerNotStarted("web-1", "nginx", "PodInitializing"))
        val error = assertFailsWith<KubeException.Api> { client.logs(web).toList() }
        assertEquals(LogUnavailableReason.CONTAINER_NOT_STARTED, error.logUnavailableReason)
        assertEquals("""container "nginx" in pod "web-1" is waiting to start: PodInitializing""", error.status.message)
        client.setLogs(web, listOf(LogLine("up")))
        assertEquals(listOf(LogLine("up")), client.logs(web).toList())
    }

    @Test
    fun theErrorBuildersCarryTheServerMessages() {
        assertEquals(
            LogUnavailableReason.CONTAINER_NAME_REQUIRED,
            FakeLogErrors.containerNameRequired("held", listOf("gate", "main")).logUnavailableReason,
        )
        assertEquals(
            "a container name must be specified for pod held, choose one of: [gate main]",
            FakeLogErrors.containerNameRequired("held", listOf("gate", "main")).status.message,
        )
        assertEquals(LogUnavailableReason.UNKNOWN_CONTAINER, FakeLogErrors.unknownContainer("held", "nope").logUnavailableReason)
        assertEquals(LogUnavailableReason.NO_PREVIOUS_CONTAINER, FakeLogErrors.noPreviousContainer("a", "b").logUnavailableReason)
        assertTrue(FakeLogErrors.podNotFound("gone").isNotFound)
        val gone = FakeLogErrors.logNotRetrievable("containerd://5b1f")
        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, gone.logUnavailableReason)
        assertEquals("unable to retrieve container logs for containerd://5b1f", gone.status.message)
        assertEquals(400, gone.code)
        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, FakeLogErrors.logNotRetrievable().logUnavailableReason)
        assertFailsWith<IllegalArgumentException> { FakeLogErrors.logNotRetrievable("containerd://5B1F") }
        assertFailsWith<IllegalArgumentException> { FakeLogErrors.logNotRetrievable("\u001b]52;c;aGk=\u0007") }
    }

    @Test
    fun scriptedFailuresWrongReferencesAndClose() = runTest {
        val client = FakeKubeClient()
        client.failNext(Verb.LOGS, FakeLogErrors.podNotFound("web-1"))
        assertTrue(assertFailsWith<KubeException.Api> { client.logs(web).toList() }.isNotFound)
        assertEquals("/api/v1/namespaces/shop/pods/web-1/log?timestamps=true", client.calls.single().path, "as the client sends it")
        assertFailsWith<InvalidPathException> { client.logs(web.subresource("log")) }
        client.close()
        assertFalse(assertFailsWith<KubeClientClosedException> { client.logs(web).toList() }.maybeSent)
    }
}
