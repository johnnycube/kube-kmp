package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.collectWarnings
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val configMapsGvr = GroupVersionResource("", "v1", "configmaps")
private val configMaps = ResourceRef(configMapsGvr, namespaced = true)

/** [FakeKubeClient.warnings]: the fake answers with `Warning` headers as a server with a webhook or a policy does. */
class FakeWarningsTest {
    private val settings = configMaps.obj("settings", "shop")

    private fun seeded(): Pair<FakeKubeClient, KubeObject> {
        val fake = FakeKubeClient()
        fake.put(configMapsGvr, configMap(""""a":"1""""))
        return fake to fake.objects(configMapsGvr).single()
    }

    private fun configMap(data: String, extraMetadata: String = ""): KubeObject = KubeObject.parse(
        """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop"$extraMetadata},"data":{$data}}""",
    )

    private fun edited(base: KubeObject, value: String): KubeObject =
        configMap(""""a":"$value"""", ""","resourceVersion":"${base.resourceVersion}","uid":"${base.uid}"""")

    @Test
    fun warningsReachTheCollectorAndTheErrors() = runTest {
        val (fake, base) = seeded()
        fake.warnings(Verb.UPDATE, listOf("""quoted "text", with a comma""", "second"))
        fake.warnings(Verb.GET, listOf("read warning"))
        val dry = collectWarnings { fake.writer().update(settings, edited(base, "2"), UpdateOptions(WriteOptions(dryRun = true))) }
        assertEquals(listOf("""quoted "text", with a comma""", "second"), dry.warnings.map { it.text })
        assertEquals(listOf(299), dry.warnings.map { it.code }.distinct())
        assertEquals(listOf("read warning"), collectWarnings { fake.get(settings) }.warnings.map { it.text })
        // A stale update: the error carries them, and so does the collector.
        fake.writer().update(settings, edited(base, "2"))
        val failed = collectWarnings { assertFailsWith<KubeException.Api> { fake.writer().update(settings, edited(base, "3")) } }
        assertEquals(listOf("""quoted "text", with a comma""", "second"), failed.value.warnings.map { it.text })
        assertTrue(failed.value.isStaleConflict)
        // Once per answer: the update before had them too, but it ran outside the collector.
        assertEquals(2, failed.warnings.size)
        // A verb without warnings, and removing them.
        assertEquals(emptyList(), collectWarnings { fake.writer().patch(settings, Patch.Merge("{}")) }.warnings)
        fake.warnings(Verb.UPDATE, emptyList())
        val latest = fake.objects(configMapsGvr).single()
        assertEquals(emptyList(), collectWarnings { fake.writer().update(settings, edited(latest, "4")) }.warnings)
    }

    @Test
    fun aThrottledAttemptCarriesTheWarningsToo() = runTest {
        val (fake, base) = seeded()
        fake.warnings(Verb.UPDATE, listOf("w"))
        fake.throttleNext(Verb.UPDATE)
        // A write is sent once: the 429 is its failure, with the warnings of that answer.
        val failed = collectWarnings { assertFailsWith<KubeException.Api> { fake.writer().update(settings, edited(base, "2")) } }
        assertEquals(429, failed.value.code)
        assertEquals(listOf("w"), failed.value.warnings.map { it.text })
        assertEquals(listOf("w"), failed.warnings.map { it.text })
        val collected = collectWarnings { fake.writer().update(settings, edited(base, "2")) }
        assertEquals(listOf("w"), collected.warnings.map { it.text })
    }

    @Test
    fun fakeWarningsAreHeldToTheClientsLimits() = runTest {
        val (fake, _) = seeded()
        fake.warnings(Verb.GET, listOf("control\u0001char", "x".repeat(KubeLimits.MAX_WARNING_TEXT_CHARS + 1), "fine"))
        val collected = collectWarnings { fake.get(settings) }
        assertEquals(listOf(KubeLimits.MAX_WARNING_TEXT_CHARS, 4), collected.warnings.map { it.text.length })
        assertTrue(collected.truncated)
        // A scripted failure is answered as scripted.
        val scripted = KubeException.Api(KubeStatus(code = 403))
        fake.failNext(Verb.GET, scripted)
        val failed = collectWarnings { assertFailsWith<KubeException.Api> { fake.get(settings) } }
        assertSame(scripted, failed.value)
        assertFalse(failed.truncated)
        assertEquals(emptyList(), failed.warnings)
    }
}
