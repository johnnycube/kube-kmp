package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.FieldValidation
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ManagedFields
import io.github.johnnycube.kubekmp.core.PathStep
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val configMapsGvr = GroupVersionResource("", "v1", "configmaps")
private val configMaps = ResourceRef(configMapsGvr, namespaced = true)

private fun configMap(data: String, extraMetadata: String = ""): KubeObject = KubeObject.parse(
    """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop"$extraMetadata},"data":$data}""",
)

/**
 * What an editor needs from [FakeKubeClient]: the preconditions of an update (uid, resource version), dry runs that store
 * nothing, a stale apply, and the exact bytes of an update and an apply.
 */
class FakeEditTest {
    private val settings = configMaps.obj("settings", "shop")

    private fun seeded(): Pair<FakeKubeClient, KubeObject> {
        val fake = FakeKubeClient()
        fake.put(configMapsGvr, configMap("""{"a":"1"}"""))
        return fake to fake.objects(configMapsGvr).single()
    }

    /** [base] with `data.a` set to [value], uid and resource version as read. */
    private fun edited(base: KubeObject, value: String): KubeObject =
        configMap("""{"a":"$value"}""", ""","resourceVersion":"${base.resourceVersion}","uid":"${base.uid}"""")

    @Test
    fun anUpdateWithTheReadVersionSavesAndAStaleOneIsAStaleConflict() = runTest {
        val (fake, base) = seeded()
        val saved = fake.writer().update(settings, edited(base, "2"))
        assertEquals("2", saved.string("data", "a"))
        // The base is stale now: the edit of the same base fails, on the dry run as for real.
        for (dryRun in listOf(true, false)) {
            val error = assertFailsWith<KubeException.Api> {
                fake.writer().update(settings, edited(base, "3"), UpdateOptions(WriteOptions(dryRun = dryRun)))
            }
            assertEquals(409, error.code)
            assertTrue(error.isStaleConflict)
        }
        assertEquals("2", fake.objects(configMapsGvr).single().string("data", "a"))
    }

    @Test
    fun anUpdateNamingAnotherUidIsAConflictEvenWithTheCurrentVersion() = runTest {
        val (fake, base) = seeded()
        val recreated = configMap("""{"a":"x"}""", ""","resourceVersion":"${base.resourceVersion}","uid":"someone-else"""")
        val error = assertFailsWith<KubeException.Api> { fake.writer().update(settings, recreated) }
        assertEquals(409, error.code)
        assertTrue(error.isStaleConflict)
        assertTrue("UID in precondition: someone-else" in error.status.message.orEmpty())
        assertEquals("1", fake.objects(configMapsGvr).single().string("data", "a"))
        // The control: the right uid saves.
        assertEquals("x", fake.writer().update(settings, edited(base, "x")).string("data", "a"))
    }

    @Test
    fun aDryRunUpdateAnswersTheResultAndStoresNothing() = runTest {
        val (fake, base) = seeded()
        val version = fake.resourceVersion
        val options = UpdateOptions(WriteOptions(dryRun = true, fieldManager = "pock8s"))
        val preview = fake.writer().update(settings, edited(base, "2"), options)
        assertEquals("2", preview.string("data", "a"))
        assertEquals(base.resourceVersion, preview.resourceVersion, "a dry run keeps the live version")
        val a = listOf(PathStep.Field("data"), PathStep.Field("a"))
        assertEquals(listOf("pock8s"), ManagedFields.owners(preview, a).map { it.entry.manager })
        assertEquals(version, fake.resourceVersion)
        assertSame(base, fake.objects(configMapsGvr).single())
    }

    @Test
    fun aDryRunApplyWithAStaleVersionIsAStaleConflict() = runTest {
        val (fake, base) = seeded()
        fake.writer().update(settings, edited(base, "2"))
        val stale = configMap("""{"a":"3"}""", ""","resourceVersion":"${base.resourceVersion}"""").raw.toString()
        for (dryRun in listOf(true, false)) {
            val error = assertFailsWith<KubeException.Api> {
                fake.writer().patch(settings, Patch.Apply(stale, "pock8s", force = true), PatchOptions(WriteOptions(dryRun = dryRun)))
            }
            assertTrue(error.isStaleConflict, "dryRun=$dryRun")
        }
        // The control: without the version the apply goes through.
        val fresh = configMap("""{"a":"3"}""").raw.toString()
        assertEquals("3", fake.writer().patch(settings, Patch.Apply(fresh, "pock8s", force = true)).string("data", "a"))
    }

    @Test
    fun theCheckAndTheCallSeeExactlyTheBytesGiven() = runTest {
        val (fake, base) = seeded()
        val seen = ArrayList<OutgoingWrite>()
        val writer = fake.writer {
            seen += it
            true
        }
        val body = edited(base, "2")
        val options = WriteOptions(dryRun = true, fieldManager = "pock8s", fieldValidation = FieldValidation.STRICT)
        writer.update(settings, body, UpdateOptions(options))
        // An apply body in a spelling no serializer of the library would produce: the bytes go as they are.
        val text = """{ "apiVersion" : "v1", "kind":"ConfigMap","metadata":{"name":"settings"},"data":{"a":"3"} }"""
        writer.patch(settings, Patch.Apply(text, "pock8s", force = true), PatchOptions(options))
        assertEquals(body.raw.toString(), seen[0].body()!!.decodeToString())
        assertEquals(text, seen[1].body()!!.decodeToString())
        assertEquals(listOf(body.raw.toString(), text), fake.calls.filter { it.verb != Verb.GET }.map { it.body })
        assertEquals(listOf("dryRun" to "All", "fieldManager" to "pock8s", "fieldValidation" to "Strict"), seen[0].query)
        assertEquals(
            listOf("dryRun" to "All", "fieldManager" to "pock8s", "fieldValidation" to "Strict", "force" to "true"),
            seen[1].query,
        )
    }
}
