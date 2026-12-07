package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.ApplyOptions
import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.serverSideApply
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.StatusCauseReasons
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

private val configMapsGvr = GroupVersionResource("", "v1", "configmaps")
private val configMaps = ResourceRef(configMapsGvr, namespaced = true)
private val deploymentsGvr = GroupVersionResource("apps", "v1", "deployments")
private val deployments = ResourceRef(deploymentsGvr, namespaced = true)
private val services = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true)
private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val settings = configMaps.obj("settings", "shop")
private const val IMAGE = "registry.k8s.io/pause:3.10"
private const val GONE_ATTEMPTS = 100
private val GONE_PAUSE = 200.milliseconds

private fun service(name: String): KubeObject = KubeObject.parse(
    """{"apiVersion":"v1","kind":"Service","metadata":{"name":"$name","namespace":"shop"},"spec":{"ports":[{"port":80}],"selector":{"app":"$name"}}}""",
)

private fun pod(name: String): KubeObject = KubeObject.parse(
    """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"shop"},"spec":{"containers":[{"name":"c","image":"$IMAGE"}]}}""",
)
private val web = deployments.obj("web", "shop")

private fun configMap(data: String, name: String = "settings", metadata: String = ""): KubeObject =
    KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"$name","namespace":"shop"$metadata},"data":$data}""")

private fun deployment(replicas: Int, image: String = "web:1"): KubeObject = KubeObject.parse(
    """
    {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop"},
     "spec":{"replicas":$replicas,"template":{"spec":{"containers":[{"name":"web","image":"$image"}]}}}}
    """.trimIndent(),
)

private fun scale(replicas: Int): KubeObject = KubeObject.parse(
    """{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":$replicas}}""",
)

/** The field managers of [obj] with the top-level data keys each owns, read from `metadata.managedFields` as an app would. */
private fun dataOwners(obj: KubeObject): Map<String, Set<String>> = obj.arrayAt("metadata", "managedFields").orEmpty()
    .mapNotNull { it.asObjectOrNull() }
    .associate { entry ->
        val owned = entry.obj("fieldsV1")?.obj("f:data")?.keys.orEmpty().map { it.removePrefix("f:") }.toSet()
        entry.string("manager").orEmpty() to owned
    }

/**
 * Server-side apply, dry run, write errors and delete options: the scenarios every [KubeClient] must pass, run
 * against [FakeKubeClient] directly and against `KtorKubeClient` over HTTP with a [FakeApiServer] in front of a
 * [FakeKubeClient]. What the fake models of field ownership is documented at [FakeKubeClient]; the live tests in
 * `kube-kmp-client` hold the same scenarios against a real API server.
 */
abstract class WriteContract {
    /** The client under test for [backing]. */
    internal abstract fun TestScope.connect(backing: FakeKubeClient): KubeClient

    @Test
    fun applyCreatesTheObjectAndOwnsItsFields() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val applied = client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("pock8s"))
        assertEquals("settings", applied.name)
        assertEquals("shop", applied.namespace)
        assertTrue(applied.uid != null)
        assertTrue(applied.resourceVersion != null)
        assertEquals(mapOf("a" to "1", "b" to "2"), applied.stringMap("data"))
        assertEquals(mapOf("pock8s" to setOf("a", "b")), dataOwners(applied))
        val entry = applied.arrayAt("metadata", "managedFields")!!.single().asObjectOrNull()!!
        assertEquals("Apply", entry.string("operation"))
        assertEquals("FieldsV1", entry.string("fieldsType"))
        assertEquals("v1", entry.string("apiVersion"))
        assertEquals(applied.uid, client.get(settings).uid)
        val call = backing.calls.first { it.verb == Verb.PATCH }
        assertEquals("/api/v1/namespaces/shop/configmaps/settings?fieldManager=pock8s", call.path)
        assertEquals("application/apply-patch+yaml", call.contentType)
        assertEquals(configMap("""{"a":"1","b":"2"}""").raw.toString(), call.body)
    }

    @Test
    fun applyUpdatesAndRemovesTheFieldsOfItsOwnManager() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val first = client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("pock8s"))
        // The same manager applies again: a changes, b is no longer applied and goes, c is new.
        val second = client.serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions("pock8s"))
        assertEquals(mapOf("a" to "changed", "c" to "3"), second.stringMap("data"))
        assertEquals(mapOf("pock8s" to setOf("a", "c")), dataOwners(second))
        assertEquals(first.uid, second.uid)
        assertTrue(first.resourceVersion != second.resourceVersion)
        // Applying what is already there changes nothing, the resource version included.
        val again = client.serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions("pock8s"))
        assertEquals(second.resourceVersion, again.resourceVersion)
    }

    @Test
    fun anotherManagersFieldIsAConflictWithFieldAndOwner() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        // bob patches b: an update takes the field without asking.
        client.patch(settings, Patch.Merge("""{"data":{"b":"bob"}}"""), PatchOptions(WriteOptions(fieldManager = "bob")))
        client.serverSideApply(settings, configMap("""{"c":"3"}"""), ApplyOptions("carol"))
        val before = client.get(settings)

        val error = assertFailsWith<KubeException.Api> {
            client.serverSideApply(settings, configMap("""{"a":"mine","b":"mine","c":"mine","d":"new"}"""), ApplyOptions("pock8s"))
        }
        assertEquals(409, error.code)
        assertTrue(error.isFieldManagerConflict)
        assertTrue(error.isConflict)
        assertEquals(
            listOf(
                FieldManagerConflict(".data.a", "alice", message = "conflict with \"alice\""),
                FieldManagerConflict(".data.b", "bob", apiVersion = "v1", message = "conflict with \"bob\" using v1"),
                FieldManagerConflict(".data.c", "carol", message = "conflict with \"carol\""),
            ),
            error.fieldManagerConflicts,
        )
        assertTrue(error.causes.all { it.reason == StatusCauseReasons.FIELD_MANAGER_CONFLICT })
        assertTrue(error.status.message.orEmpty().startsWith("Apply failed with 3 conflicts: "), error.status.message)
        // A refused apply changes nothing.
        assertEquals(before.resourceVersion, client.get(settings).resourceVersion)
    }

    @Test
    fun theSameValueIsSharedAndNeverAConflict() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        val shared = client.serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s"))
        assertEquals(mapOf("alice" to setOf("a", "b"), "pock8s" to setOf("a")), dataOwners(shared))
        // alice lets go of a: the field stays, because pock8s still owns it.
        val released = client.serverSideApply(settings, configMap("""{"b":"2"}"""), ApplyOptions("alice"))
        assertEquals(mapOf("a" to "1", "b" to "2"), released.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(released))
    }

    @Test
    fun forceTakesTheFieldsFromTheirOwners() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        val configuration = configMap("""{"a":"mine"}""")
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.serverSideApply(settings, configuration, ApplyOptions("pock8s"))
            }.isFieldManagerConflict,
        )
        val forced = client.serverSideApply(settings, configuration, ApplyOptions("pock8s", force = true))
        assertEquals(mapOf("a" to "mine", "b" to "2"), forced.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(forced))
        assertTrue(backing.calls.last().path.endsWith("?fieldManager=pock8s&force=true"))
        // Now alice is the one who conflicts.
        val back =
            assertFailsWith<KubeException.Api> {
                client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
            }
        assertEquals(listOf(".data.a" to "pock8s"), back.fieldManagerConflicts.map { it.field to it.manager })
    }

    @Test
    fun aDryRunReturnsTheResultAndChangesNothing() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val dry = WriteOptions(dryRun = true)
        // Create and apply of an object that does not exist: the answer has a uid and no resource version.
        val wouldCreate = client.create(configMaps.inNamespace("shop"), configMap("""{"a":"1"}"""), CreateOptions(dry))
        assertEquals(mapOf("a" to "1"), wouldCreate.stringMap("data"))
        assertTrue(wouldCreate.uid != null)
        assertNull(wouldCreate.resourceVersion)
        val wouldApply = client.serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s", dryRun = true))
        assertEquals(mapOf("pock8s" to setOf("a")), dataOwners(wouldApply))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)
        assertEquals("0", backing.resourceVersion)

        val live = client.serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        val version = live.resourceVersion
        // Update, patch, apply with force, and a conflict: each answers as the real call would.
        val updated = client.update(
            settings,
            configMap("""{"a":"updated"}""", metadata = ""","resourceVersion":"$version""""),
            UpdateOptions(dry),
        )
        assertEquals(mapOf("a" to "updated"), updated.stringMap("data"))
        val patched = client.patch(settings, Patch.Merge("""{"data":{"b":null,"c":"3"}}"""), PatchOptions(dry))
        assertEquals(mapOf("a" to "1", "c" to "3"), patched.stringMap("data"))
        val conflict = assertFailsWith<KubeException.Api> {
            client.serverSideApply(settings, configMap("""{"a":"mine"}"""), ApplyOptions("pock8s", dryRun = true))
        }
        assertEquals(listOf(".data.a"), conflict.fieldManagerConflicts.map { it.field })
        val forced = client.serverSideApply(settings, configMap("""{"a":"mine"}"""), ApplyOptions("pock8s", force = true, dryRun = true))
        assertEquals(mapOf("a" to "mine", "b" to "2"), forced.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(forced))
        assertEquals(version, forced.resourceVersion)
        // Delete and delete collection: the answer of the real call, nothing gone.
        val deleted = assertIs<DeleteResult.Deleted>(client.delete(settings, DeleteOptions(dryRun = true)))
        assertEquals(live.uid, deleted.status.details?.uid)
        val wouldGo = client.deleteCollection(configMaps.inNamespace("shop"), options = DeleteOptions(dryRun = true))
        assertEquals(listOf("settings"), assertIs<DeleteCollectionResult.Objects>(wouldGo).items.map { it.name })

        val after = client.get(settings)
        assertEquals(version, after.resourceVersion)
        assertEquals(mapOf("a" to "1", "b" to "2"), after.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("a", "b")), dataOwners(after))
        assertEquals(version, backing.resourceVersion)
        val writes = backing.calls.filter {
            it.verb in setOf(Verb.CREATE, Verb.UPDATE, Verb.PATCH) &&
                it != backing.calls.first { call -> "alice" in call.path }
        }
        assertTrue(writes.all { "dryRun=All" in it.path }, writes.joinToString { it.path })
    }

    @Test
    fun anInvalidObjectFailsWithItsFieldsAlsoOnADryRun() = runTest {
        val backing = FakeKubeClient()
        backing.setValidator(deploymentsGvr) { obj ->
            val replicas = obj.long("spec", "replicas") ?: 0
            if (replicas >= 0) {
                emptyList()
            } else {
                listOf(
                    StatusCause(
                        StatusCauseReasons.FIELD_VALUE_INVALID,
                        "Invalid value: $replicas: must be greater than or equal to 0",
                        "spec.replicas",
                    ),
                )
            }
        }
        val client = connect(backing)
        client.serverSideApply(web, deployment(2), ApplyOptions("pock8s"))
        for (dryRun in listOf(true, false)) {
            val error =
                assertFailsWith<KubeException.Api> { client.serverSideApply(web, deployment(-1), ApplyOptions("pock8s", dryRun = dryRun)) }
            assertEquals(422, error.code)
            assertTrue(error.isInvalid)
            assertFalse(error.isConflict)
            assertEquals(
                StatusCause(
                    StatusCauseReasons.FIELD_VALUE_INVALID,
                    "Invalid value: -1: must be greater than or equal to 0",
                    "spec.replicas",
                ),
                error.causes.single(),
            )
            assertEquals("web", error.details?.name)
            assertEquals("Deployment", error.details?.kind)
            assertEquals("apps", error.details?.group)
            assertEquals(
                "Deployment.apps \"web\" is invalid: spec.replicas: Invalid value: -1: must be greater than or equal to 0",
                error.status.message,
            )
        }
        assertTrue(assertFailsWith<KubeException.Api> { client.update(web, deployment(-3)) }.isInvalid)
        assertTrue(assertFailsWith<KubeException.Api> { client.patch(web, Patch.Merge("""{"spec":{"replicas":-3}}""")) }.isInvalid)
        assertEquals(2L, client.get(web).long("spec", "replicas"))
        // A create without a name is invalid without any rule.
        val nameless = KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{}}""")
        val required = assertFailsWith<KubeException.Api> { client.create(configMaps.inNamespace("shop"), nameless) }
        assertEquals(StatusCauseReasons.FIELD_VALUE_REQUIRED, required.causes.single().reason)
        assertEquals("metadata.name", required.causes.single().field)
    }

    @Test
    fun aMalformedApplyConfigurationIsABadRequest() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val untyped = KubeObject.parse("""{"metadata":{"name":"settings"},"data":{}}""")
        assertTrue(assertFailsWith<KubeException.Api> { client.serverSideApply(settings, untyped, ApplyOptions("pock8s")) }.isBadRequest)
        val misnamed =
            assertFailsWith<KubeException.Api> { client.serverSideApply(settings, configMap("{}", name = "other"), ApplyOptions("pock8s")) }
        assertEquals("the name of the object (other) does not match the name on the URL (settings)", misnamed.status.message)
        // Scripted: what the server says to a field its schema does not have.
        backing.failNext(Verb.PATCH, FakeWriteErrors.applySchemaError(deployment(1), ".spec.bogus: field not declared in schema"))
        val schema = assertFailsWith<KubeException.Api> { client.serverSideApply(web, deployment(1), ApplyOptions("pock8s")) }
        assertTrue(schema.isApplySchemaError)
        assertEquals(500, schema.code)
        assertTrue(
            schema.status.message.orEmpty().endsWith("(shop/web; apps/v1, Kind=Deployment): .spec.bogus: field not declared in schema"),
        )
        // Through a subresource nothing is created.
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.serverSideApply(web.subresource("scale"), scale(1), ApplyOptions("pock8s"))
            }.isNotFound,
        )
    }

    @Test
    fun aStaleResourceVersionIsAConflictWithoutFieldManagers() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val first = client.serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s"))
        client.patch(settings, Patch.Merge("""{"data":{"b":"2"}}"""))
        val stale = configMap("""{"a":"2"}""", metadata = ""","resourceVersion":"${first.resourceVersion}"""")
        for (write in listOf<suspend () -> KubeObject>({
            client.update(settings, stale)
        }, { client.serverSideApply(settings, stale, ApplyOptions("pock8s")) })) {
            val error = assertFailsWith<KubeException.Api> { write() }
            assertTrue(error.isConflict)
            assertFalse(error.isFieldManagerConflict)
            assertTrue(error.causes.isEmpty())
            assertEquals("settings", error.details?.name)
            assertTrue(error.status.message.orEmpty().contains("the object has been modified"))
        }
    }

    @Test
    fun scaleIsReadAndWrittenThroughItsSubresource() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val created = client.serverSideApply(web, deployment(1), ApplyOptions("kubectl"))
        val scaleRef = web.subresource("scale")
        val read = client.get(scaleRef)
        assertEquals("Scale", read.kind)
        assertEquals("autoscaling/v1", read.apiVersion)
        assertEquals(1L, read.long("spec", "replicas"))
        assertEquals(created.uid, read.uid)
        // The action of an app: a merge patch of the Scale.
        val patched = client.patch(
            scaleRef,
            Patch.Merge("""{"spec":{"replicas":3}}"""),
            PatchOptions(WriteOptions(fieldManager = "pock8s")),
        )
        assertEquals("Scale", patched.kind)
        assertEquals(3L, patched.long("spec", "replicas"))
        val scaled = client.get(web)
        assertEquals(3L, scaled.long("spec", "replicas"))
        assertEquals("web:1", scaled.string("spec", "template", "spec", "containers", "0", "image"))
        val owner = scaled.arrayAt("metadata", "managedFields")!!.mapNotNull { it.asObjectOrNull() }.single {
            it.string("manager") ==
                "pock8s"
        }
        assertEquals("scale", owner.string("subresource"))
        assertEquals("Update", owner.string("operation"))
        // The Scale as a whole, and with its resource version as a compare-and-swap.
        val updated = client.update(scaleRef, KubeObject.parse(patched.raw.toString().replace(""""replicas":3""", """"replicas":4""")))
        assertEquals(4L, updated.long("spec", "replicas"))
        assertTrue(assertFailsWith<KubeException.Api> { client.update(scaleRef, patched) }.isConflict)
        // The owner of the manifest applies its replicas again: the scaler owns them now.
        val conflict = assertFailsWith<KubeException.Api> { client.serverSideApply(web, deployment(1), ApplyOptions("kubectl")) }
        val lost = conflict.fieldManagerConflicts.single()
        assertEquals(".spec.replicas", lost.field)
        assertEquals("scale", lost.subresource)
        // Apply through the subresource, as an autoscaler does, and negative replicas.
        val applied = client.serverSideApply(scaleRef, scale(5), ApplyOptions("hpa", force = true))
        assertEquals(5L, applied.long("spec", "replicas"))
        assertEquals(5L, client.get(web).long("spec", "replicas"))
        val negative = assertFailsWith<KubeException.Api> { client.patch(scaleRef, Patch.Merge("""{"spec":{"replicas":-1}}""")) }
        assertTrue(negative.isInvalid)
        assertEquals("spec.replicas", negative.causes.single().field)
        assertEquals("/apis/apps/v1/namespaces/shop/deployments/web/scale", backing.calls.last().path)
    }

    @Test
    fun statusIsAppliedThroughItsSubresourceAndTouchesNothingElse() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        client.serverSideApply(web, deployment(2), ApplyOptions("kubectl"))
        val status = KubeObject.parse(
            """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":9},"status":{"replicas":2}}""",
        )
        val applied = client.serverSideApply(web.subresource("status"), status, ApplyOptions("controller"))
        assertEquals("Deployment", applied.kind)
        assertEquals(2L, applied.long("status", "replicas"))
        assertEquals(2L, applied.long("spec", "replicas"))
        val entry = applied.arrayAt("metadata", "managedFields")!!.mapNotNull { it.asObjectOrNull() }.single {
            it.string("manager") ==
                "controller"
        }
        assertEquals("status", entry.string("subresource"))
        assertEquals(setOf("f:status"), entry.obj("fieldsV1")?.keys)
    }

    @Test
    fun deleteOptionsReachTheServer() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val created = client.create(configMaps.inNamespace("shop"), configMap("{}"))
        client.create(configMaps.inNamespace("shop"), configMap("{}", name = "tmp-1", metadata = ""","labels":{"tmp":"1"}"""))
        client.create(configMaps.inNamespace("shop"), configMap("{}", name = "tmp-2", metadata = ""","labels":{"tmp":"1"}"""))
        val recreated =
            assertFailsWith<KubeException.Api> {
                client.delete(settings, DeleteOptions(preconditions = Preconditions(uid = "another-uid")))
            }
        assertTrue(recreated.isConflict)
        assertFalse(recreated.isFieldManagerConflict)
        assertTrue(
            recreated.status.message.orEmpty().contains("the UID in the precondition (another-uid) does not match"),
            recreated.status.message,
        )
        val changed =
            assertFailsWith<KubeException.Api> {
                client.delete(settings, DeleteOptions(preconditions = Preconditions(resourceVersion = "0")))
            }
        assertTrue(changed.status.message.orEmpty().contains("The object might have been modified"))

        val options = DeleteOptions(
            gracePeriodSeconds = 0,
            propagationPolicy = PropagationPolicy.BACKGROUND,
            preconditions = Preconditions(uid = created.uid, resourceVersion = created.resourceVersion),
        )
        val deleted = assertIs<DeleteResult.Deleted>(client.delete(settings, options))
        assertEquals("settings", deleted.status.details?.name)
        assertEquals(created.uid, deleted.status.details?.uid)
        val call = backing.calls.last()
        assertEquals(Verb.DELETE, call.verb)
        assertEquals(options, call.options)
        assertEquals(
            """{"kind":"DeleteOptions","apiVersion":"v1","gracePeriodSeconds":0,"propagationPolicy":"Background",""" +
                """"preconditions":{"uid":"${created.uid}","resourceVersion":"${created.resourceVersion}"}}""",
            call.body,
        )
        val selected = ListOptions(labelSelector = "tmp=1", limit = null)
        val bulk = DeleteOptions(gracePeriodSeconds = 5, propagationPolicy = PropagationPolicy.BACKGROUND)
        val gone = assertIs<DeleteCollectionResult.Objects>(client.deleteCollection(configMaps.inNamespace("shop"), selected, bulk))
        assertEquals(listOf("tmp-1", "tmp-2"), gone.items.map { it.name })
        assertEquals(bulk, backing.calls.last().options)
        assertEquals("/api/v1/namespaces/shop/configmaps?labelSelector=tmp%3D1", backing.calls.last().path)
        assertTrue(backing.objects(configMapsGvr).isEmpty())
        // Nothing matches any more: still a list, an empty one. That is not the same as an answer without a list.
        val nothing = client.deleteCollection(configMaps.inNamespace("shop"), selected, bulk)
        assertEquals(emptyList(), assertIs<DeleteCollectionResult.Objects>(nothing).items)
    }

    @Test
    fun aDeleteAnswersWithAStatusOrWithTheObject() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val background = DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND)
        // A ConfigMap: a Status, and the object is gone.
        client.create(configMaps.inNamespace("shop"), configMap("{}"))
        assertIs<DeleteResult.Deleted>(client.delete(settings, background))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)

        // A Service: the object as it was, and it is gone all the same.
        val service = services.obj("web", "shop")
        client.create(services.inNamespace("shop"), service("web"))
        val wouldGo = assertIs<DeleteResult.Object>(client.delete(service, background.copy(dryRun = true)))
        assertEquals("web", wouldGo.obj.name)
        assertEquals("web", client.get(service).name)
        val gone = assertIs<DeleteResult.Object>(client.delete(service, background))
        assertEquals("Service", gone.obj.kind)
        assertNull(gone.obj.deletionTimestamp)
        assertFalse(gone.isTerminating)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(service) }.isNotFound)

        // A Pod: the object with a deletion timestamp. With a grace period it would terminate; with none it is gone.
        val pod = pods.obj("once", "shop")
        client.create(pods.inNamespace("shop"), pod("once"))
        val graceful = assertIs<DeleteResult.Object>(client.delete(pod, background.copy(gracePeriodSeconds = 30, dryRun = true)))
        assertEquals(30L, graceful.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertTrue(graceful.isTerminating)
        val killed = assertIs<DeleteResult.Object>(client.delete(pod, background.copy(gracePeriodSeconds = 0)))
        assertTrue(killed.obj.deletionTimestamp != null)
        assertEquals(0L, killed.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertFalse(killed.isTerminating)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(pod) }.isNotFound)

        // Foreground and orphan deletion: the object with the finalizer of the policy.
        client.create(configMaps.inNamespace("shop"), configMap("{}"))
        val foreground =
            assertIs<DeleteResult.Object>(client.delete(settings, DeleteOptions(propagationPolicy = PropagationPolicy.FOREGROUND)))
        assertEquals(listOf("foregroundDeletion"), foreground.obj.finalizers)
        assertTrue(foreground.isTerminating)
        awaitGone(client, settings)
        client.create(configMaps.inNamespace("shop"), configMap("{}"))
        val orphan = assertIs<DeleteResult.Object>(client.delete(settings, DeleteOptions(propagationPolicy = PropagationPolicy.ORPHAN)))
        assertEquals(listOf("orphan"), orphan.obj.finalizers)
        awaitGone(client, settings)
    }

    @Test
    fun anObjectWithFinalizersStaysUntilTheyAreRemoved() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        val held = configMaps.obj("held", "shop")
        client.create(configMaps.inNamespace("shop"), configMap("{}", name = "held", metadata = ""","finalizers":["kube-kmp.test/hold"]"""))
        try {
            val answer = assertIs<DeleteResult.Object>(client.delete(held, DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND)))
            assertEquals(listOf("kube-kmp.test/hold"), answer.obj.finalizers)
            assertTrue(answer.isTerminating)
            val terminating = client.get(held)
            assertTrue(terminating.isTerminating)
            assertEquals(answer.obj.deletionTimestamp, terminating.deletionTimestamp)
        } finally {
            // Whoever owns the finalizer removes it; the object goes with it.
            client.patch(held, Patch.Merge("""{"metadata":{"finalizers":null}}"""))
        }
        awaitGone(client, held)
    }

    /** Waits until [target] is gone: a server needs a moment for what its garbage collector does. */
    private suspend fun awaitGone(client: KubeClient, target: ObjectRef) {
        repeat(GONE_ATTEMPTS) {
            try {
                client.get(target)
            } catch (e: KubeException.Api) {
                if (e.isNotFound) return
                throw e
            }
            delay(GONE_PAUSE)
        }
        fail("${target.name} is still there")
    }

    @Test
    fun aDeleteCollectionDeletesEveryMatchWhateverThePageSize() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        for (i in 1..3) {
            client.create(configMaps.inNamespace("shop"), configMap("{}", name = "tmp-$i", metadata = ""","labels":{"tmp":"1"}"""))
        }
        client.create(configMaps.inNamespace("shop"), configMap("{}", name = "keep"))
        // A page size belongs to lists. A server that got one with a delete would delete that page and stop.
        val paged = ListOptions(labelSelector = "tmp=1", limit = 1)
        val preview = client.deleteCollection(configMaps.inNamespace("shop"), paged, DeleteOptions(dryRun = true))
        assertEquals(listOf("tmp-1", "tmp-2", "tmp-3"), assertIs<DeleteCollectionResult.Objects>(preview).items.map { it.name })
        assertEquals(4, backing.objects(configMapsGvr).size)
        val gone = assertIs<DeleteCollectionResult.Objects>(client.deleteCollection(configMaps.inNamespace("shop"), paged))
        assertEquals(listOf("tmp-1", "tmp-2", "tmp-3"), gone.items.map { it.name })
        assertEquals(listOf("keep"), backing.objects(configMapsGvr).map { it.name })
    }

    @Test
    fun jsonPatchesAndStrategicMergePatchesChangeTheObject() = runTest {
        val backing = FakeKubeClient()
        val client = connect(backing)
        client.create(deployments.inNamespace("shop"), deployment(2))
        // Rollout undo, the way kubectl does it: replace the pod template.
        val template = """{"spec":{"containers":[{"name":"web","image":"web:0"}]}}"""
        val undone = client.patch(
            web,
            Patch.Json("""[{"op":"test","path":"/spec/replicas","value":2},{"op":"replace","path":"/spec/template","value":$template}]"""),
        )
        assertEquals("web:0", undone.string("spec", "template", "spec", "containers", "0", "image"))
        assertEquals("application/json-patch+json", backing.calls.last().contentType)
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.patch(web, Patch.Json("""[{"op":"remove","path":"/spec/nothing"}]"""))
            }.isInvalid,
        )
        // Rollout restart and pause.
        val restart = """{"spec":{"template":{"metadata":{"annotations":{"kubectl.kubernetes.io/restartedAt":"2026-12-07T10:00:00Z"}}}}}"""
        val restarted = client.patch(web, Patch.StrategicMerge(restart))
        assertEquals(
            "2026-12-07T10:00:00Z",
            restarted.string("spec", "template", "metadata", "annotations", "kubectl.kubernetes.io/restartedAt"),
        )
        assertEquals("application/strategic-merge-patch+json", backing.calls.last().contentType)
        assertEquals(restart, backing.calls.last().body)
        assertEquals(true, client.patch(web, Patch.Merge("""{"spec":{"paused":true}}""")).boolean("spec", "paused"))
    }

    @Test
    fun seededManagedFieldsNameTheOwnersOfAnObjectCopiedFromACluster() = runTest {
        val backing = FakeKubeClient()
        backing.put(
            deploymentsGvr,
            KubeObject.parse(
                """
                {"apiVersion":"apps/v1","kind":"Deployment",
                 "metadata":{"name":"web","namespace":"shop","managedFields":[
                   {"manager":"kubectl-client-side-apply","operation":"Update","apiVersion":"apps/v1","fieldsType":"FieldsV1",
                    "fieldsV1":{"f:spec":{"f:replicas":{},"f:template":{"f:spec":{"f:containers":{"k:{\"name\":\"web\"}":{".":{},"f:image":{}}}}}}}},
                   {"manager":"kube-controller-manager","operation":"Update","apiVersion":"apps/v1","subresource":"status","fieldsType":"FieldsV1",
                    "fieldsV1":{"f:status":{"f:replicas":{}}}}]},
                 "spec":{"replicas":2,"template":{"spec":{"containers":[{"name":"web","image":"web:1"}]}}},"status":{"replicas":2}}
                """.trimIndent(),
            ),
        )
        val client = connect(backing)
        // Unchanged fields are shared, so the edited copy of a live object applies cleanly.
        client.serverSideApply(web, deployment(2), ApplyOptions("pock8s", dryRun = true))
        val error =
            assertFailsWith<KubeException.Api> { client.serverSideApply(web, deployment(5, image = "web:2"), ApplyOptions("pock8s")) }
        assertEquals(
            listOf(".spec.replicas" to "kubectl-client-side-apply", ".spec.template.spec.containers" to "kubectl-client-side-apply"),
            error.fieldManagerConflicts.map { it.field to it.manager },
        )
        assertEquals(listOf("apps/v1", "apps/v1"), error.fieldManagerConflicts.map { it.apiVersion })
    }
}

/** The write contract against the fake itself. */
class FakeWriteContractTest : WriteContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient = backing
}

/** The write contract against the Ktor client over HTTP, with the fake as the API server. */
class KtorWriteContractTest : WriteContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient {
        val server = FakeApiServer(backing, this, namespacedResources = setOf("configmaps", "deployments", "services", "pods"))
        val connection =
            ClusterConnection(ServerEndpoint.parse("https://kube.example"), TlsConfig(), StaticTokenCredentialSource(Secret("token")))
        return KtorKubeClient(connection, server.engine, KubeClientConfig(), Random(1))
    }
}
