package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeWarning
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.collectWarnings
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)

private const val CONFIG_MAP =
    """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop","resourceVersion":"7","uid":"u-1"},""" +
        """"data":{"a":"1"}}"""

/**
 * The `Warning` headers of every answer reach the innermost `collectWarnings` of the call and the `KubeException.Api` of
 * an error answer: reads, writes, dry runs, watches, retried attempts. Against a scripted MockEngine; the same over a real
 * local server and the OkHttp and CIO engines is `WarningsWireTest`.
 */
class KtorWarningsTest {
    private val settings = configMaps.obj("settings", "shop")

    private fun MockApi.answer(body: String, status: Int, vararg warnings: String, extra: Pair<String, String>? = null): MockApi = reply {
        val headers = listOfNotNull(
            "Content-Type" to listOf("application/json"),
            ("Warning" to warnings.toList()).takeIf { warnings.isNotEmpty() },
            extra?.let { it.first to listOf(it.second) },
        )
        respond(body, HttpStatusCode.fromValue(status), headersOf(*headers.toTypedArray()))
    }

    private fun status(code: Int, reason: String) =
        """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"$reason","message":"$reason","code":$code}"""

    private fun texts(warnings: List<KubeWarning>) = warnings.map { it.text }

    @Test
    fun aReadReportsEveryWarningOfItsAnswer() = runTest {
        val api = MockApi(this).answer(
            CONFIG_MAP,
            200,
            """299 - "v1 ConfigMap is fine, really"""",
            """299 - "second", 299 - "third, with a comma"""",
        )
        val client = api.client()
        val read = collectWarnings { client.get(settings) }
        assertEquals("settings", read.value.name)
        assertEquals(listOf("v1 ConfigMap is fine, really", "second", "third, with a comma"), texts(read.warnings))
        assertFalse(read.truncated)
        assertEquals(KubeWarning(299, "-", "second"), read.warnings[1])
    }

    @Test
    fun anUpdateAndAnApplyReportThemOnTheDryRunAndForReal() = runTest {
        val api = MockApi(this)
        for (text in listOf("dry update", "update", "dry apply", "apply")) api.answer(CONFIG_MAP, 200, """299 - "$text"""")
        val client = api.client()
        val obj = KubeObject.parse(CONFIG_MAP)
        val dry = UpdateOptions(WriteOptions(dryRun = true, fieldManager = "pock8s", fieldValidation = FieldValidation.STRICT))
        val collected = listOf(
            collectWarnings { client.writer().update(settings, obj, dry) },
            collectWarnings { client.writer().update(settings, obj) },
            collectWarnings {
                client.writer().patch(settings, Patch.Apply(CONFIG_MAP, "pock8s"), PatchOptions(WriteOptions(dryRun = true)))
            },
            collectWarnings { client.writer().patch(settings, Patch.Apply(CONFIG_MAP, "pock8s")) },
        )
        assertEquals(listOf("dry update", "update", "dry apply", "apply"), collected.map { texts(it.warnings).single() })
        assertEquals(
            listOf("dryRun=All&fieldManager=pock8s&fieldValidation=Strict", "", "dryRun=All&fieldManager=pock8s", "fieldManager=pock8s"),
            api.seen.map { it.query },
        )
    }

    @Test
    fun anErrorAnswerCarriesItsWarningsAndTheCollectorGetsThemToo() = runTest {
        val api = MockApi(this).answer(status(422, "Invalid"), 422, """299 - "policy warn-only says hi"""")
        val client = api.client()
        val collected = collectWarnings {
            assertFailsWith<KubeException.Api> { client.writer().update(settings, KubeObject.parse(CONFIG_MAP)) }
        }
        val error = collected.value
        assertTrue(error.isInvalid)
        assertEquals(listOf("policy warn-only says hi"), texts(error.warnings))
        assertFalse("policy" in error.message.orEmpty())
        assertEquals(listOf("policy warn-only says hi"), texts(collected.warnings))
    }

    @Test
    fun aRetried429AndTheSuccessAfterItBothReport() = runTest {
        val api = MockApi(this)
            .answer(status(429, "TooManyRequests"), 429, """299 - "throttled"""", extra = "Retry-After" to "1")
            .answer(CONFIG_MAP, 200, """299 - "accepted"""")
        val client = api.client()
        val collected = collectWarnings { client.get(settings) }
        assertEquals(2, api.seen.size)
        assertEquals(listOf("throttled", "accepted"), texts(collected.warnings))
    }

    @Test
    fun aWritesThrottledAnswerReportsItsWarningsAndIsNotSentAgain() = runTest {
        val api = MockApi(this)
            .answer(status(429, "TooManyRequests"), 429, """299 - "throttled"""", extra = "Retry-After" to "1")
        val client = api.client()
        val collected = collectWarnings {
            assertFailsWith<KubeException.Api> { client.writer().patch(settings, Patch.Merge("""{"data":{"a":"2"}}""")) }
        }
        assertEquals(1, api.seen.size)
        assertEquals(listOf("throttled"), texts(collected.warnings))
        assertEquals(listOf("throttled"), texts(collected.value.warnings))
    }

    @Test
    fun aWatchReportsTheWarningsOfItsAnswer() = runTest {
        val body = WatchBody()
        val api = MockApi(this).reply {
            respond(
                body.channel,
                HttpStatusCode.OK,
                headersOf("Content-Type" to listOf("application/json"), "Warning" to listOf("""299 - "watching a deprecated version"""")),
            )
        }
        val client = api.client()
        body.line(event("ADDED", "a"))
        val collected = collectWarnings { client.watch(configMaps.inNamespace("shop")).first() }
        body.end()
        assertEquals(listOf("watching a deprecated version"), texts(collected.warnings))
    }

    @Test
    fun theInnermostCollectorGetsTheWarningsOfItsCalls() = runTest {
        val api = MockApi(this).answer(CONFIG_MAP, 200, """299 - "outer"""").answer(CONFIG_MAP, 200, """299 - "inner"""")
        val client = api.client()
        lateinit var inner: List<KubeWarning>
        val outer = collectWarnings {
            client.get(settings)
            inner = collectWarnings { client.get(settings) }.warnings
        }
        assertEquals(listOf("outer"), texts(outer.warnings))
        assertEquals(listOf("inner"), texts(inner))
    }

    @Test
    fun withoutACollectorCallsWorkAsBefore() = runTest {
        val api = MockApi(
            this,
        ).answer(CONFIG_MAP, 200, """299 - "nobody listens"""").answer(status(404, "NotFound"), 404, """299 - "gone"""")
        val client = api.client()
        assertEquals("settings", client.get(settings).name)
        val error = assertFailsWith<KubeException.Api> { client.get(settings) }
        assertEquals(listOf("gone"), texts(error.warnings))
    }

    @Test
    fun malformedHeadersAreDroppedAndFlagged() = runTest {
        val api = MockApi(this).answer(CONFIG_MAP, 200, """299 - "kept"""", "299 - not quoted", "\"just text\"")
        val client = api.client()
        val read = collectWarnings { client.get(settings) }
        assertEquals(listOf("kept"), texts(read.warnings))
        assertTrue(read.truncated)
    }

    @Test
    fun collectingSendsNothingByItself() = runTest {
        val api = MockApi(this)
        api.client()
        val collected = collectWarnings { "nothing" }
        assertEquals("nothing", collected.value)
        assertEquals(emptyList(), api.seen)
    }
}
