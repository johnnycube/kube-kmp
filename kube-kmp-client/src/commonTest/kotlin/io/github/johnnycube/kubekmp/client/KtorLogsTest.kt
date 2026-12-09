package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val web = pods.obj("web-1", "shop")

/** The kubelet's text when the container runtime no longer knows the container: the 200 answer's last bytes. */
private const val KUBELET_ERROR =
    "unable to retrieve container logs for containerd://5b1f0a3c9e8d7f6a4b2c1d0e9f8a7b6c5d4e3f2a1b0c9d8e7f6a5b4c3d2e1f0a"

/** A log body the test writes bytes into, as the kubelet streams them through the API server. */
private class LogBody {
    val channel = ByteChannel(autoFlush = true)

    suspend fun text(text: String) {
        channel.writeStringUtf8(text)
    }

    suspend fun bytes(bytes: ByteArray) {
        channel.writeFully(bytes)
    }

    fun end() {
        channel.close()
    }
}

private fun MockApi.log(body: LogBody): MockApi = reply {
    respond(body.channel, HttpStatusCode.OK, headersOf("Content-Type", "text/plain"))
}

private fun MockApi.logError(code: Int, reason: String, message: String): MockApi = json(
    """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"$message","reason":"$reason","code":$code}""",
    code,
)

/** Collects [flow] in the background, recording lines and the failure. */
private class Collected(scope: TestScope, flow: Flow<LogLine>) {
    val lines = ArrayList<LogLine>()
    var failure: Throwable? = null
    val job = scope.launch {
        try {
            flow.collect { lines += it }
        } catch (e: CancellationException) {
            // On the JVM a CancellationException is an IllegalStateException: never record it as a failure.
            throw e
        } catch (e: KubeException) {
            failure = e
        } catch (e: IllegalStateException) {
            failure = e
        }
    }
}

/** Pod logs of [KtorKubeClient] on a scripted MockEngine: request, streaming, timeouts, errors, cancellation. */
class KtorLogsTest {
    @Test
    fun theRequestCarriesEveryOptionTheTokenAndAnAcceptForStatusErrors() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        body.text("2026-12-05T19:00:01.000000000Z one\n2026-12-05T19:00:02.000000000Z two\n")
        body.end()
        val since = Instant.parse("2026-12-05T19:00:00Z")
        val options =
            LogOptions(container = "nginx", previous = true, tailLines = 5, sinceTime = since, timestamps = false, limitBytes = 100)
        assertEquals(listOf(LogLine("one"), LogLine("two")), api.client().logs(web, options).toList())
        val request = api.seen.single()
        assertEquals("${MockApi.BASE}/api/v1/namespaces/shop/pods/web-1/log", request.path)
        assertEquals(
            "container=nginx&previous=true&tailLines=5&sinceTime=2026-12-05T19%3A00%3A00Z&timestamps=true&limitBytes=100",
            request.query,
            "timestamps are always asked for, and stripped for a caller who did not ask",
        )
        assertEquals("application/json, */*", request.headers["Accept"])
        assertEquals("Bearer ${MockApi.TOKEN}", request.headers["Authorization"])
    }

    @Test
    fun aWrongReferenceFailsAtTheCallBeforeAnyRequest() = runTest {
        val api = MockApi(this)
        val client = api.client()
        assertFailsWith<InvalidPathException> { client.logs(web.subresource("status")) }
        assertTrue(api.seen.isEmpty())
    }

    @Test
    fun aFollowStreamIsFramedAcrossChunksIncludingASplitCharacter() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true, timestamps = true)))
        val first = "2026-12-05T19:37:29.681598799Z grüße\r\n".encodeToByteArray()
        // Split inside the timestamp, then inside the two bytes of "ü".
        val umlaut = first.indexOfFirst { it == 0xC3.toByte() }
        body.bytes(first.copyOfRange(0, 12))
        runCurrent()
        body.bytes(first.copyOfRange(12, umlaut + 1))
        runCurrent()
        assertTrue(collected.lines.isEmpty())
        body.bytes(first.copyOfRange(umlaut + 1, first.size))
        runCurrent()
        assertEquals(listOf(LogLine("grüße", Instant.parse("2026-12-05T19:37:29.681598799Z"))), collected.lines)
        body.text("2026-12-05T19:37:30Z second\n2026-12-05T19:37:31Z last without newline")
        runCurrent()
        assertEquals(2, collected.lines.size)
        body.end()
        collected.job.join()
        assertNull(collected.failure)
        assertEquals(listOf("grüße", "second", "last without newline"), collected.lines.map { it.text })
        assertEquals("follow=true&timestamps=true", api.seen.single().query)
    }

    @Test
    fun aFollowStreamHasNoRequestReadOrIdleTimeout() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true)))
        body.text("before\n")
        advanceTimeBy(30.minutes)
        runCurrent()
        assertTrue(collected.job.isActive, "a quiet container is not a dead stream")
        body.text("after half an hour\n")
        runCurrent()
        assertEquals(listOf("before", "after half an hour"), collected.lines.map { it.text })
        body.end()
        collected.job.join()
        assertNull(collected.failure)
    }

    @Test
    fun withoutFollowTheReadTimeoutBoundsSilenceAndClosesTheResponse() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web))
        body.text("partial\n")
        advanceTimeBy(29.seconds)
        runCurrent()
        assertNull(collected.failure)
        advanceTimeBy(2.seconds)
        runCurrent()
        collected.job.join()
        assertEquals(listOf("partial"), collected.lines.map { it.text })
        assertEquals(TransportFailure.Timeout(TimeoutPhase.READ), assertIs<KubeException.Transport>(collected.failure).failure)
        assertTrue(body.channel.isClosedForWrite, "the response body must be cancelled")
    }

    @Test
    fun theLineLimitComesFromTheTransportLimits() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val client = api.client(MockApi.fastConfig(TransportConfig(limits = TransportLimits(maxLogLineBytes = 4))))
        body.text("2026-12-05T19:00:01.000000000Z short\n2026-12-05T19:00:02.000000000Z ok\n")
        body.end()
        assertEquals(listOf(LogLine("shor", truncated = true), LogLine("ok")), client.logs(web).toList(), "the prefix does not count")
    }

    @Test
    fun noContentIsAnEmptyLog() = runTest {
        // What the API server answers for a pod that is not scheduled yet, with or without follow.
        val api = MockApi(this).reply { respond("", HttpStatusCode.NoContent) }
        assertEquals(emptyList(), api.client().logs(web, LogOptions(follow = true)).toList())
    }

    @Test
    fun aContainerThatHasNotStartedIsABadRequestTheAppCanTellApart() = runTest {
        val api = MockApi(
            this,
        ).logError(400, "BadRequest", """container \"nginx\" in pod \"web-1\" is waiting to start: ContainerCreating""")
        val error = assertFailsWith<KubeException.Api> { api.client().logs(web, LogOptions(container = "nginx")).toList() }
        assertEquals(400, error.code)
        assertTrue(error.isBadRequest)
        assertEquals(LogUnavailableReason.CONTAINER_NOT_STARTED, error.logUnavailableReason)
    }

    @Test
    fun aMissingPreviousContainerIsABadRequestTheAppCanTellApart() = runTest {
        val api = MockApi(this).logError(400, "BadRequest", """previous terminated container \"nginx\" in pod \"web-1\" not found""")
        val error = assertFailsWith<KubeException.Api> { api.client().logs(web, LogOptions(previous = true)).toList() }
        assertEquals(LogUnavailableReason.NO_PREVIOUS_CONTAINER, error.logUnavailableReason)
    }

    @Test
    fun theKubeletsErrorInsteadOfThePreviousLogIsLogNotRetrievable() = runTest {
        // The previous log of a crash-looping container during its back-off: a 200 whose whole body is the error.
        val api = MockApi(this)
        repeat(2) {
            val body = LogBody()
            api.log(body)
            body.text(KUBELET_ERROR)
            body.end()
        }
        for (timestamps in listOf(false, true)) {
            val collected = Collected(this, api.client().logs(web, LogOptions(container = "app", previous = true, timestamps = timestamps)))
            collected.job.join()
            assertEquals(emptyList(), collected.lines)
            val error = assertIs<KubeException.Api>(collected.failure)
            assertEquals(400, error.code)
            assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, error.logUnavailableReason)
            assertEquals(KUBELET_ERROR, error.status.message)
        }
    }

    @Test
    fun aFollowedLogThatIsOnlyTheKubeletsErrorFailsWhenItEnds() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true)))
        body.text("unable to retrieve ")
        runCurrent()
        body.text("container logs for containerd://5b1f")
        runCurrent()
        assertTrue(collected.job.isActive, "the error is known only when the stream ends")
        body.end()
        collected.job.join()
        assertEquals(emptyList(), collected.lines)
        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, assertIs<KubeException.Api>(collected.failure).logUnavailableReason)
    }

    @Test
    fun theErrorTextAfterLinesOfAFollowedLogIsALine() = runTest {
        // Errors come before any line: after lines the text is the container's, not the kubelet's.
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true)))
        body.text("2026-12-05T19:37:29.681598799Z first\n")
        runCurrent()
        body.text("unable to retrieve container logs for containerd://5b1f")
        body.end()
        collected.job.join()
        assertNull(collected.failure)
        assertEquals(listOf(LogLine("first"), LogLine("unable to retrieve container logs for containerd://5b1f")), collected.lines)
    }

    @Test
    fun callersWithTimestampsGetEveryLineAsBefore() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        body.text("2026-12-05T19:37:29.681598799Z one\nwithout prefix\n2026-12-05T19:37:30.000000000Z $KUBELET_ERROR")
        body.end()
        assertEquals(
            listOf(
                LogLine("one", Instant.parse("2026-12-05T19:37:29.681598799Z")),
                LogLine("without prefix"),
                LogLine(KUBELET_ERROR, Instant.parse("2026-12-05T19:37:30Z")),
            ),
            api.client().logs(web, LogOptions(timestamps = true)).toList(),
        )
    }

    @Test
    fun forbiddenAndNotFoundAreApiErrors() = runTest {
        val api = MockApi(this)
            .logError(
                403,
                "Forbidden",
                """pods \"web-1\" is forbidden: User \"reader\" cannot get resource \"pods/log\" in the namespace \"shop\"""",
            )
            .logError(404, "NotFound", """pods \"web-1\" not found""")
        val client = api.client()
        val forbidden = assertFailsWith<KubeException.Api> { client.logs(web).toList() }
        assertTrue(forbidden.isForbidden)
        assertNull(forbidden.logUnavailableReason)
        val missing = assertFailsWith<KubeException.Api> { client.logs(web).toList() }
        assertTrue(missing.isNotFound)
    }

    @Test
    fun logsAreNeverRetried() = runTest {
        val api = MockApi(this).logError(503, "ServiceUnavailable", "the kubelet is unreachable")
        val error = assertFailsWith<KubeException.Api> { api.client().logs(web).toList() }
        assertEquals(503, error.code)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun aBrokenStreamFailsWithTransportAfterTheLinesBeforeItAndWithoutTheirContent() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true)))
        body.text("secret-line\nhalf a li")
        runCurrent()
        body.channel.cancel(KubeException.Transport(TransportFailure.ConnectionLost))
        collected.job.join()
        assertEquals(listOf("secret-line"), collected.lines.map { it.text })
        val failure = assertIs<KubeException.Transport>(collected.failure)
        assertEquals(TransportFailure.ConnectionLost, failure.failure)
        assertFalse(failure.message.orEmpty().contains("secret"), failure.message)
        assertFalse(failure.message.orEmpty().contains("half a li"), failure.message)
    }

    @Test
    fun stoppingTheCollectorClosesTheResponse() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        body.text("first\nsecond\n")
        assertEquals(LogLine("first"), api.client().logs(web, LogOptions(follow = true)).first())
        runCurrent()
        assertTrue(body.channel.isClosedForWrite)
    }

    @Test
    fun cancellingAFollowClosesTheResponsePromptly() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val collected = Collected(this, api.client().logs(web, LogOptions(follow = true)))
        body.text("line\n")
        runCurrent()
        collected.job.cancel()
        runCurrent()
        assertTrue(collected.job.isCancelled)
        assertNull(collected.failure)
        assertTrue(body.channel.isClosedForWrite)
    }

    @Test
    fun closingTheClientEndsAFollowWithIllegalState() = runTest {
        val body = LogBody()
        val api = MockApi(this).log(body)
        val client = api.client()
        val collected = Collected(this, client.logs(web, LogOptions(follow = true)))
        runCurrent()
        client.close()
        collected.job.join()
        assertTrue(assertIs<KubeClientClosedException>(collected.failure).maybeSent, "the request had left")
        assertTrue(body.channel.isClosedForWrite)
    }
}
