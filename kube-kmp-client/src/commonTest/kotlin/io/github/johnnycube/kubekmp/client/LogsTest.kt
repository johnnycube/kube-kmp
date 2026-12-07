package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ResourceRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

/** Log options, the log request, line framing and the classification of log errors. Pure, no HTTP. */
class LogsTest {
    @Test
    fun everyOptionBecomesItsQueryParameter() {
        assertEquals(emptyList(), LogOptions().toQuery())
        val options = LogOptions(
            container = "nginx",
            follow = true,
            previous = true,
            tailLines = 100,
            sinceSeconds = 300,
            timestamps = true,
            limitBytes = 4096,
        )
        assertEquals(
            listOf(
                "container" to "nginx",
                "follow" to "true",
                "previous" to "true",
                "tailLines" to "100",
                "sinceSeconds" to "300",
                "timestamps" to "true",
                "limitBytes" to "4096",
            ),
            options.toQuery(),
        )
        assertEquals(listOf("tailLines" to "0"), LogOptions(tailLines = 0).toQuery())
    }

    @Test
    fun sinceTimeIsSentInUtcWithWholeSeconds() {
        val since = Instant.parse("2026-12-05T20:37:29.681598799+01:00")
        assertEquals(listOf("sinceTime" to "2026-12-05T19:37:29Z"), LogOptions(sinceTime = since).toQuery())
        assertEquals(listOf("sinceTime" to "1969-12-31T23:59:59Z"), LogOptions(sinceTime = Instant.fromEpochMilliseconds(-1)).toQuery())
    }

    @Test
    fun optionsAreValidatedLikeTheServerDoes() {
        assertFailsWith<IllegalArgumentException> { LogOptions(tailLines = -1) }
        assertFailsWith<IllegalArgumentException> { LogOptions(sinceSeconds = 0) }
        assertFailsWith<IllegalArgumentException> { LogOptions(sinceSeconds = -5) }
        assertFailsWith<IllegalArgumentException> { LogOptions(limitBytes = 0) }
        assertFailsWith<IllegalArgumentException> { LogOptions(limitBytes = -1) }
        assertFailsWith<IllegalArgumentException> { LogOptions(sinceSeconds = 10, sinceTime = Instant.fromEpochSeconds(0)) }
        assertFailsWith<IllegalArgumentException> { LogOptions(container = "") }
        assertFailsWith<IllegalArgumentException> { LogOptions(container = "Nginx") }
        assertFailsWith<IllegalArgumentException> { LogOptions(container = "a/b") }
        assertFailsWith<IllegalArgumentException> { LogOptions(container = "x".repeat(64)) }
        LogOptions(container = "x".repeat(63), sinceSeconds = 1, limitBytes = 1, tailLines = 0)
    }

    @Test
    fun theLogRequestTargetsTheLogSubresourceOfAPod() {
        val plain = KubeRequests.logs(pods.obj("web-1", "shop"), LogOptions(container = "nginx", tailLines = 10))
        assertEquals("/api/v1/namespaces/shop/pods/web-1/log?container=nginx&tailLines=10&timestamps=true", plain.pathAndQuery)
        assertEquals("application/json, */*", plain.accept)
        assertEquals(StreamKind.LOG, plain.stream)
        assertTrue(plain.streaming)
        assertEquals(StreamKind.LOG_FOLLOW, KubeRequests.logs(pods.obj("web-1", "shop"), LogOptions(follow = true)).stream)
    }

    @Test
    fun onlyAPodItselfHasALog() {
        val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
        assertFailsWith<InvalidPathException> { KubeRequests.logs(deployments.obj("web", "shop"), LogOptions()) }
        val otherPods = ResourceRef(GroupVersionResource("example.com", "v1", "pods"), namespaced = true)
        assertFailsWith<InvalidPathException> { KubeRequests.logs(otherPods.obj("web", "shop"), LogOptions()) }
        val clusterPods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = false)
        assertFailsWith<InvalidPathException> { KubeRequests.logs(clusterPods.obj("web"), LogOptions()) }
        assertFailsWith<InvalidPathException> { KubeRequests.logs(pods.obj("web", "shop").subresource("log"), LogOptions()) }
    }

    @Test
    fun linesSplitAcrossChunksAndAMultibyteCharacterSplitBetweenThemAreJoined() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        val bytes = "grüße 🚀\nzwei\n".encodeToByteArray()
        val lines = ArrayList<LogLine>()
        // One byte at a time: every multibyte character is split across chunks.
        for (byte in bytes) lines += framer.push(byteArrayOf(byte))
        assertNull(framer.finish())
        assertEquals(listOf("grüße 🚀", "zwei"), lines.map { it.text })
        assertFalse(lines.any { it.truncated || it.timestamp != null })
    }

    @Test
    fun crlfLosesItsCarriageReturnButOtherCarriageReturnsStay() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        val lines = framer.push("windows\r\nprogress 10%\rprogress 20%\n\r\n\nlast\r".encodeToByteArray())
        assertEquals(listOf("windows", "progress 10%\rprogress 20%", "", ""), lines.map { it.text })
        assertEquals("last", framer.finish()?.text)
    }

    @Test
    fun aCarriageReturnAtAChunkEndWaitsForTheNextChunk() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        assertEquals(emptyList(), framer.push("a\r".encodeToByteArray()))
        assertEquals(listOf("a"), framer.push("\nb\r".encodeToByteArray()).map { it.text })
        assertEquals(listOf("b\rc"), framer.push("c\n".encodeToByteArray()).map { it.text })
    }

    @Test
    fun aFinalLineWithoutNewlineIsEmittedAtTheEnd() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        assertEquals(listOf("one"), framer.push("one\ntwo".encodeToByteArray()).map { it.text })
        assertEquals(LogLine("two"), framer.finish())
        assertNull(framer.finish())
    }

    @Test
    fun invalidUtf8BecomesTheReplacementCharacter() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        val lines = framer.push(byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 0xC3.toByte(), '\n'.code.toByte()))
        assertEquals("a��", lines.single().text)
    }

    @Test
    fun aLineOverTheLimitIsCutFlaggedAndItsRestDropped() {
        val framer = LogLineFramer(maxLineBytes = 8, timestamps = false)
        val first = framer.push("12345678".encodeToByteArray())
        assertEquals(emptyList(), first, "a line exactly at the limit is not truncated yet")
        val cut = framer.push("9abc".encodeToByteArray())
        assertEquals(listOf(LogLine("12345678", truncated = true)), cut, "emitted as soon as the limit is passed")
        assertEquals(listOf(LogLine("next")), framer.push("defg\nnext\n".encodeToByteArray()))
        assertEquals(listOf(LogLine("12345678")), framer.push("12345678\r\n".encodeToByteArray()), "CRLF does not count")
        framer.push("abcdefgh\rX\n".encodeToByteArray()).single().also {
            assertEquals("abcdefgh", it.text)
            assertTrue(it.truncated)
        }
        framer.push("overlong-without-end".encodeToByteArray())
        assertNull(framer.finish(), "the dropped rest of a truncated line is not a line")
    }

    @Test
    fun aTruncatedLineIsCutAtACharacterBoundary() {
        val framer = LogLineFramer(maxLineBytes = 8, timestamps = false)
        // "abcdef" is 6 bytes, "€" 3 more: the limit falls inside the euro sign.
        val line = framer.push("abcdef€xyz\n".encodeToByteArray()).single()
        assertEquals("abcdef", line.text)
        assertTrue(line.truncated)
        val emoji = LogLineFramer(maxLineBytes = 6, timestamps = false).push("ab🚀🚀\n".encodeToByteArray()).single()
        assertEquals("ab🚀", emoji.text)
    }

    @Test
    fun timestampsAreParsedFromTheKubeletPrefix() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = true)
        val lines = framer.push(
            (
                "2026-12-05T19:37:29.681598799Z GET / 200\n" +
                    "2026-12-05T20:37:30.000000001+01:00   indented\n" +
                    "2026-12-05T19:37:31Z \n" +
                    "not a timestamp at all\n" +
                    "2026-13-45T99:99:99Z bad date\n" +
                    "2026-12-05T19:37:29.681598799Z\n"
                ).encodeToByteArray(),
        )
        assertEquals(Instant.parse("2026-12-05T19:37:29.681598799Z"), lines[0].timestamp)
        assertEquals("GET / 200", lines[0].text)
        assertEquals(Instant.parse("2026-12-05T19:37:30.000000001Z"), lines[1].timestamp)
        assertEquals("  indented", lines[1].text)
        assertEquals(LogLine("", Instant.parse("2026-12-05T19:37:31Z")), lines[2])
        assertEquals(LogLine("not a timestamp at all"), lines[3])
        assertEquals(LogLine("2026-13-45T99:99:99Z bad date"), lines[4])
        assertEquals(LogLine("2026-12-05T19:37:29.681598799Z"), lines[5], "no separator, no timestamp")
    }

    @Test
    fun theRequestAlwaysAsksForTimestampsWhateverTheCallerAsked() {
        val plain = KubeRequests.logs(pods.obj("web-1", "shop"), LogOptions())
        assertEquals("/api/v1/namespaces/shop/pods/web-1/log?timestamps=true", plain.pathAndQuery)
        val since = Instant.parse("2026-12-05T19:00:00Z")
        val all = LogOptions(container = "nginx", previous = true, tailLines = 5, sinceTime = since, limitBytes = 10)
        assertEquals(
            "container=nginx&previous=true&tailLines=5&sinceTime=2026-12-05T19%3A00%3A00Z&timestamps=true&limitBytes=10",
            KubeRequests.logs(pods.obj("web-1", "shop"), all).pathAndQuery.substringAfter('?'),
        )
        assertEquals(
            KubeRequests.logs(pods.obj("web-1", "shop"), all.copy(timestamps = true)).pathAndQuery,
            KubeRequests.logs(pods.obj("web-1", "shop"), all).pathAndQuery,
        )
    }

    @Test
    fun withoutTimestampsThePrefixIsStrippedAndALeadingDateInTheTextStays() {
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        val lines = framer.push(
            (
                "2026-12-05T19:37:29.681598799Z 2026-12-05T19:37:29Z app started\n" +
                    "2026-12-05T20:37:30.000000001+01:00   indented\n" +
                    "2026-12-05T19:37:31.000000000Z \n" +
                    "2026-12-05T19:37:32.000000000Z windows\r\n" +
                    "2026-12-05T19:37:33.000000000Z progress 10%\rprogress 20%\n"
                ).encodeToByteArray(),
        )
        assertEquals(
            listOf(
                LogLine("2026-12-05T19:37:29Z app started"),
                LogLine("  indented"),
                LogLine(""),
                LogLine("windows"),
                LogLine("progress 10%\rprogress 20%"),
            ),
            lines,
        )
    }

    @Test
    fun withoutTimestampsALineWithoutPrefixKeepsItsWholeText() {
        // The kubelet leaves the prefix off a line that continues a partial (CRI "P") record whose start was older
        // than since: genuine text, passed on unchanged.
        val framer = LogLineFramer(maxLineBytes = 1024, timestamps = false)
        val lines = framer.push("rest of a long line\n2026-13-45T99:99:99Z bad date\n2026-12-05T19:37:29Z\n".encodeToByteArray())
        assertEquals(
            listOf(LogLine("rest of a long line"), LogLine("2026-13-45T99:99:99Z bad date"), LogLine("2026-12-05T19:37:29Z")),
            lines,
        )
    }

    @Test
    fun withoutTimestampsTheLineLimitCountsTheTextOnly() {
        val stamp = "2026-12-05T19:37:29.681598799Z "
        val framer = LogLineFramer(maxLineBytes = 8, timestamps = false)
        assertEquals(listOf(LogLine("12345678")), framer.push("${stamp}12345678\n".encodeToByteArray()), "the prefix does not count")
        assertEquals(emptyList(), framer.push("${stamp}12345678".encodeToByteArray()))
        assertEquals(listOf(LogLine("12345678", truncated = true)), framer.push("9".encodeToByteArray()), "emitted as soon as passed")
        assertEquals(listOf(LogLine("next")), framer.push("abc\n${stamp}next\n".encodeToByteArray()))
        val euro = framer.push("${stamp}abcdef€xyz\n".encodeToByteArray()).single()
        assertEquals(LogLine("abcdef", truncated = true), euro, "cut at a character boundary")
        assertEquals(listOf(LogLine("12345678", truncated = true)), framer.push("123456789abc\n".encodeToByteArray()), "no prefix")
    }

    @Test
    fun withTimestampsTheLineLimitStillCountsThePrefix() {
        val framer = LogLineFramer(maxLineBytes = 40, timestamps = true)
        val line = framer.push("2026-12-05T19:37:29.681598799Z ${"x".repeat(9)}\n".encodeToByteArray()).single()
        assertEquals(LogLine("x".repeat(9), Instant.parse("2026-12-05T19:37:29.681598799Z")), line)
    }

    @Test
    fun withoutTimestampsALastLineCutInsideItsPrefixIsNoLine() {
        // limitBytes counts the prefix, so the server may stop inside it or right after it.
        assertNull(LogLineFramer(1024, timestamps = false).apply { push("2026-12-05T19:37:2".encodeToByteArray()) }.finish())
        assertNull(LogLineFramer(1024, timestamps = false).apply { push("2026-12-05T19:37:29.681598799Z ".encodeToByteArray()) }.finish())
        assertEquals(
            LogLine("ab"),
            LogLineFramer(1024, timestamps = false).apply { push("2026-12-05T19:37:29.681598799Z ab".encodeToByteArray()) }.finish(),
        )
        // With timestamps the caller gets what the server sent, as before.
        assertEquals(
            LogLine("2026-12-05T19:37:2"),
            LogLineFramer(1024, timestamps = true).apply { push("2026-12-05T19:37:2".encodeToByteArray()) }.finish(),
        )
    }

    @Test
    fun aTruncatedLineKeepsItsTimestamp() {
        val framer = LogLineFramer(maxLineBytes = 40, timestamps = true)
        val line = framer.push("2026-12-05T19:37:29.681598799Z ${"x".repeat(100)}\n".encodeToByteArray()).single()
        assertEquals(Instant.parse("2026-12-05T19:37:29.681598799Z"), line.timestamp)
        assertEquals("x".repeat(9), line.text)
        assertTrue(line.truncated)
    }

    @Test
    fun aLogLinePrintsNoContent() {
        val line = LogLine("password=hunter2", Instant.parse("2026-12-05T19:37:29Z"), truncated = true)
        assertFalse(line.toString().contains("hunter2"), line.toString())
    }

    @Test
    fun logErrorsAreClassifiedFromTheServerMessages() {
        fun badRequest(message: String) = KubeException.Api.fromResponse(
            400,
            """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"$message","reason":"BadRequest","code":400}""",
        )
        assertEquals(
            LogUnavailableReason.CONTAINER_NOT_STARTED,
            badRequest("""container \"main\" in pod \"held\" is waiting to start: PodInitializing""").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.CONTAINER_NOT_STARTED,
            badRequest("""container \"main\" in pod \"badimage\" is waiting to start: image can't be pulled""").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.CONTAINER_NOT_STARTED,
            badRequest("""container \"main\" in pod \"x\" is waiting to start - no logs yet""").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.CONTAINER_NOT_STARTED,
            badRequest("""container \"main\" in pod \"x\" is not available""").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.NO_PREVIOUS_CONTAINER,
            badRequest("""previous terminated container \"nginx\" in pod \"web-77f4c4889-6nd4d\" not found""").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.CONTAINER_NAME_REQUIRED,
            badRequest("a container name must be specified for pod held, choose one of: [gate main side]").logUnavailableReason,
        )
        assertEquals(
            LogUnavailableReason.UNKNOWN_CONTAINER,
            badRequest("container nope is not valid for pod held").logUnavailableReason,
        )
        assertNull(badRequest("something else entirely").logUnavailableReason)
        assertNull(KubeException.Api.fromResponse(400, null).logUnavailableReason)
        val notFound = KubeException.Api(KubeStatus(code = 404, reason = "NotFound", message = "pods \"x\" not found"))
        assertNull(notFound.logUnavailableReason)
        val wrongCode = KubeException.Api(KubeStatus(code = 500, message = "container \"a\" in pod \"b\" is waiting to start: X"))
        assertNull(wrongCode.logUnavailableReason)
    }
}
