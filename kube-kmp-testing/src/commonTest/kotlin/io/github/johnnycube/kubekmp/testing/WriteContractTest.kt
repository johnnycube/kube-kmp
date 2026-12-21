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
import io.github.johnnycube.kubekmp.client.writer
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
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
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
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)

// Pinned by digest; the compatibility workflow pulls it into the node before the tests (compatibility/images.sh).
private const val IMAGE = "registry.k8s.io/pause:3.10@sha256:ee6521f290b2168b6e0935a181d4cff9be1ac3f505666ef0e3c98fae8199917a"
private const val WAIT_ATTEMPTS = 150
private val WAIT_PAUSE = 200.milliseconds
private const val TMP = ""","labels":{"tmp":"1"}"""
private val background = DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND)

/** [background] with a grace period or as a dry run. */
private fun backgroundWith(gracePeriodSeconds: Long? = null, dryRun: Boolean = false) =
    DeleteOptions(gracePeriodSeconds, PropagationPolicy.BACKGROUND, dryRun = dryRun)

/**
 * A copy of a Deployment of [World.deployment] whose container runs [image]. Only for scenarios of the fake: no pod of
 * a cluster may start an image that compatibility/images.sh does not pull.
 */
private fun KubeObject.withImage(image: String): KubeObject = KubeObject.parse(raw.toString().replace(IMAGE, image))

private fun managedFields(obj: KubeObject): List<JsonObject> =
    obj.arrayAt("metadata", "managedFields").orEmpty().mapNotNull { it.asObjectOrNull() }

/**
 * The field managers of [obj] with the top-level data keys each owns, read from `metadata.managedFields` as an app
 * would. A server also writes `.` for a manager that created the map itself; that is not a key.
 */
private fun dataOwners(obj: KubeObject): Map<String, Set<String>> = managedFields(obj)
    .filter { it.obj("fieldsV1")?.obj("f:data") != null }
    .associate { entry ->
        val owned = entry.obj("fieldsV1")?.obj("f:data")?.keys.orEmpty().filter { it.startsWith("f:") }.map { it.removePrefix("f:") }
        entry.string("manager").orEmpty() to owned.toSet()
    }

/** The top-level fields [manager] owns in [obj]. */
private fun owned(obj: KubeObject, manager: String): Set<String> = managedFields(obj)
    .filter { it.string("manager") == manager }
    .flatMap { it.obj("fieldsV1")?.keys.orEmpty() }
    .toSet()

/**
 * Where one scenario runs: the [client] under test, a [namespace] of its own, and the fake behind the client when
 * there is one. Against a real cluster [backing] is null, and what a scenario asserts about the fake's records is
 * skipped.
 */
internal class World(val client: KubeClient, val namespace: String, val backing: FakeKubeClient?) {
    val settings: ObjectRef get() = configMaps.obj("settings", namespace)
    val web: ObjectRef get() = deployments.obj("web", namespace)

    /** Runs [block] with the fake, when the world has one. */
    inline fun fake(block: (FakeKubeClient) -> Unit) {
        backing?.let(block)
    }

    fun configMap(data: String, name: String = "settings", metadata: String = "", namespace: String = this.namespace): KubeObject =
        KubeObject.parse(
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"$name","namespace":"$namespace"$metadata},"data":$data}""",
        )

    /** A Deployment a real server accepts. Its pods are pause containers. */
    fun deployment(replicas: Int, extra: String = ""): KubeObject = KubeObject.parse(
        """
        {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"$namespace"},
         "spec":{"replicas":$replicas,"selector":{"matchLabels":{"app":"web"}},
          "template":{"metadata":{"labels":{"app":"web"}},"spec":{"containers":[{"name":"web","image":"$IMAGE"}]}}}$extra}
        """.trimIndent(),
    )

    fun scale(replicas: Int, name: String = "web"): KubeObject = KubeObject.parse(
        """{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":"$name","namespace":"$namespace"},"spec":{"replicas":$replicas}}""",
    )

    fun service(name: String): KubeObject = KubeObject.parse(
        """
        {"apiVersion":"v1","kind":"Service","metadata":{"name":"$name","namespace":"$namespace"},
         "spec":{"ports":[{"port":80}],"selector":{"app":"$name"}}}
        """.trimIndent(),
    )

    /** A pod of one pause container. With [schedulable] false no node takes it, so it never gets one. */
    fun pod(name: String, schedulable: Boolean = true): KubeObject {
        val nowhere = if (schedulable) "" else """"nodeSelector":{"kube-kmp.test/no-such-node":"true"},"""
        return KubeObject.parse(
            """
            {"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"$namespace"},
             "spec":{$nowhere"containers":[{"name":"c","image":"$IMAGE"}]}}
            """.trimIndent(),
        )
    }

    /** The names of the ConfigMaps with the label `tmp=1`. */
    suspend fun temporary(): List<String?> =
        client.list(configMaps.inNamespace(namespace), ListOptions(labelSelector = "tmp=1")).items.map { it.name }

    /** Waits until [target] is gone: a server needs a moment for what its controllers do, the longest for a namespace. */
    suspend fun awaitGone(target: ObjectRef, attempts: Int = WAIT_ATTEMPTS) {
        repeat(attempts) {
            try {
                client.get(target)
            } catch (e: KubeException.Api) {
                if (e.isNotFound) return
                throw e
            }
            delay(WAIT_PAUSE)
        }
        fail("${target.name} is still there")
    }

    /**
     * Waits until the pod [target] has a node: a pod without one has no grace period. The fake has no scheduler, so
     * there the test binds the pod, as a scheduler would.
     */
    suspend fun awaitScheduled(target: ObjectRef) {
        if (backing != null) {
            backing.writer().patch(target, Patch.Merge("""{"spec":{"nodeName":"node-1"}}"""))
            return
        }
        repeat(WAIT_ATTEMPTS) {
            if (client.get(target).string("spec", "nodeName") != null) return
            delay(WAIT_PAUSE)
        }
        fail("${target.name} was not scheduled")
    }
}

/**
 * Server-side apply, dry run, write errors and delete answers: the scenarios every [KubeClient] must pass. They run
 * three times: against [FakeKubeClient] directly, against `KtorKubeClient` over HTTP with a [FakeApiServer] in front
 * of a [FakeKubeClient], and, when `KUBEKMP_IT_KUBECONFIG` names a throwaway cluster, against a real API server
 * (`LiveWriteContractTest`). The third run is what keeps the fake honest: a scenario states what a server does, and
 * the fake has to do the same. Where the fake cannot, the difference is documented at [FakeKubeClient].
 *
 * A scenario seeds through the client, never through the fake, and works in the namespace of its [World].
 */
abstract class WriteContract {
    /** Runs [scenario] in a fresh world. */
    internal abstract fun world(scenario: suspend World.() -> Unit): TestResult

    @Test
    fun applyCreatesTheObjectAndOwnsItsFields() = world {
        val configuration = configMap("""{"a":"1","b":"2"}""")
        val applied = client.writer().serverSideApply(settings, configuration, ApplyOptions("pock8s"))
        assertEquals("settings", applied.name)
        assertEquals(namespace, applied.namespace)
        assertTrue(applied.uid != null)
        assertTrue(applied.resourceVersion != null)
        assertEquals(mapOf("a" to "1", "b" to "2"), applied.stringMap("data"))
        assertEquals(mapOf("pock8s" to setOf("a", "b")), dataOwners(applied))
        val entry = managedFields(applied).single()
        assertEquals("Apply", entry.string("operation"))
        assertEquals("FieldsV1", entry.string("fieldsType"))
        assertEquals("v1", entry.string("apiVersion"))
        assertEquals(applied.uid, client.get(settings).uid)
        fake { backing ->
            val call = backing.calls.first { it.verb == Verb.PATCH }
            assertEquals("/api/v1/namespaces/$namespace/configmaps/settings?fieldManager=pock8s", call.path)
            assertEquals("application/apply-patch+yaml", call.contentType)
            assertEquals(configuration.raw.toString(), call.body)
        }
    }

    @Test
    fun applyUpdatesAndRemovesTheFieldsOfItsOwnManager() = world {
        val first = client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("pock8s"))
        // The same manager applies again: a changes, b is no longer applied and goes, c is new.
        val second = client.writer().serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions("pock8s"))
        assertEquals(mapOf("a" to "changed", "c" to "3"), second.stringMap("data"))
        assertEquals(mapOf("pock8s" to setOf("a", "c")), dataOwners(second))
        assertEquals(first.uid, second.uid)
        assertTrue(first.resourceVersion != second.resourceVersion)
        // Applying what is already there changes nothing, the resource version included.
        val again = client.writer().serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions("pock8s"))
        assertEquals(second.resourceVersion, again.resourceVersion)
    }

    @Test
    fun anotherManagersFieldIsAConflictWithFieldAndOwner() = world {
        client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        // bob patches b: an update takes the field without asking.
        client.writer().patch(settings, Patch.Merge("""{"data":{"b":"bob"}}"""), PatchOptions(WriteOptions(fieldManager = "bob")))
        client.writer().serverSideApply(settings, configMap("""{"c":"3"}"""), ApplyOptions("carol"))
        val before = client.get(settings)

        val error = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(settings, configMap("""{"a":"mine","b":"mine","c":"mine","d":"new"}"""), ApplyOptions("pock8s"))
        }
        assertEquals(409, error.code)
        assertTrue(error.isFieldManagerConflict)
        assertTrue(error.isConflict)
        assertFalse(error.isStaleConflict)
        assertEquals(
            setOf(
                FieldManagerConflict(".data.a", "alice", message = "conflict with \"alice\""),
                FieldManagerConflict(".data.b", "bob", apiVersion = "v1", message = "conflict with \"bob\" using v1"),
                FieldManagerConflict(".data.c", "carol", message = "conflict with \"carol\""),
            ),
            error.fieldManagerConflicts.toSet(),
        )
        assertEquals(3, error.fieldManagerConflicts.size)
        assertTrue(error.causes.all { it.reason == StatusCauseReasons.FIELD_MANAGER_CONFLICT })
        assertTrue(error.status.message.orEmpty().startsWith("Apply failed with 3 conflicts: "), error.status.message)
        // A refused apply changes nothing.
        assertEquals(before.resourceVersion, client.get(settings).resourceVersion)
    }

    @Test
    fun theSameValueIsSharedAndNeverAConflict() = world {
        client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        val shared = client.writer().serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s"))
        assertEquals(mapOf("alice" to setOf("a", "b"), "pock8s" to setOf("a")), dataOwners(shared))
        // alice lets go of a: the field stays, because pock8s still owns it.
        val released = client.writer().serverSideApply(settings, configMap("""{"b":"2"}"""), ApplyOptions("alice"))
        assertEquals(mapOf("a" to "1", "b" to "2"), released.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(released))
    }

    @Test
    fun forceTakesTheFieldsFromTheirOwners() = world {
        client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
        val configuration = configMap("""{"a":"mine"}""")
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(settings, configuration, ApplyOptions("pock8s"))
            }.isFieldManagerConflict,
        )
        val forced = client.writer().serverSideApply(settings, configuration, ApplyOptions("pock8s", force = true))
        assertEquals(mapOf("a" to "mine", "b" to "2"), forced.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(forced))
        fake { assertTrue(it.calls.last().path.endsWith("?fieldManager=pock8s&force=true")) }
        // Now alice is the one who conflicts.
        val back =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("alice"))
            }
        assertEquals(listOf(".data.a" to "pock8s"), back.fieldManagerConflicts.map { it.field to it.manager })
    }

    /**
     * What an editor does with an object it did not create, and the three rules of server-side apply that decide
     * what its save does.
     */
    @Test
    fun anEditOfSomeoneElsesObjectConflictsKeepsWhatItDroppedAndSharesWhatItSent() = world {
        // The object comes from a create, as with `kubectl create`: its creator owns every field, as an update.
        val creator = CreateOptions(WriteOptions(fieldManager = "kubectl-create"))
        client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1","b":"2","c":"3"}"""), creator)
        // The editor reads the object, changes one value, drops one key, and applies the whole object.
        val live = client.get(settings)
        val edited = KubeObject.parse(live.raw.toString().replace(""""a":"1"""", """"a":"edited"""").replace(""","c":"3"""", ""))
        assertEquals(mapOf("a" to "edited", "b" to "2"), edited.stringMap("data"))
        // 1. A changed value of a field somebody else wrote is a conflict, always: for an object made by another
        //    tool, force is the ordinary way to save an edit.
        val conflict =
            assertFailsWith<KubeException.Api> { client.writer().serverSideApply(settings, edited, ApplyOptions("pock8s", dryRun = true)) }
        assertEquals(listOf(".data.a" to "kubectl-create"), conflict.fieldManagerConflicts.map { it.field to it.manager })
        val saved = client.writer().serverSideApply(settings, edited, ApplyOptions("pock8s", force = true))
        // 2. The key the editor dropped is still there. An apply removes only what its own manager applied before;
        //    leaving out a field of somebody else removes nothing, and the apply succeeds all the same.
        assertEquals(mapOf("a" to "edited", "b" to "2", "c" to "3"), saved.stringMap("data"))
        // 3. The editor now owns every field it sent: a, taken over, and b, shared with the creator.
        assertEquals(mapOf("kubectl-create" to setOf("b", "c"), "pock8s" to setOf("a", "b")), dataOwners(saved))

        // The other way to save: update. It replaces the object, so the dropped key goes; it never conflicts with a
        // field manager; and only the resource version protects the writes of others.
        val current = client.get(settings)
        val dropped = KubeObject.parse(current.raw.toString().replace(""","c":"3"""", ""))
        val replaced = client.writer().update(settings, dropped, UpdateOptions(WriteOptions(fieldManager = "pock8s")))
        assertEquals(mapOf("a" to "edited", "b" to "2"), replaced.stringMap("data"))
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().update(settings, dropped) }.isStaleConflict)
    }

    /** The price of rule 3: a field an editor shares is no longer removed when its first owner stops applying it. */
    @Test
    fun aSharedFieldSurvivesItsFirstOwnerLettingGo() = world {
        // An owner that applies its manifest, as a GitOps controller does.
        client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions("gitops"))
        // An editor saves the live object without changing a value: no conflict, and it co-owns both keys.
        val saved = client.writer().serverSideApply(settings, client.get(settings), ApplyOptions("pock8s"))
        assertEquals(mapOf("gitops" to setOf("a", "b"), "pock8s" to setOf("a", "b")), dataOwners(saved))
        // The manifest drops b. Without the editor that would remove the key; now it stays, owned by the editor alone.
        val synced = client.writer().serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("gitops"))
        assertEquals(mapOf("a" to "1", "b" to "2"), synced.stringMap("data"))
        assertEquals(mapOf("gitops" to setOf("a"), "pock8s" to setOf("a", "b")), dataOwners(synced))
    }

    @Test
    fun aDryRunReturnsTheResultAndChangesNothing() = world {
        val dry = WriteOptions(dryRun = true)
        // Create and apply of an object that does not exist: the answer has a uid and no resource version.
        val wouldCreate = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""), CreateOptions(dry))
        assertEquals(mapOf("a" to "1"), wouldCreate.stringMap("data"))
        assertTrue(wouldCreate.uid != null)
        assertNull(wouldCreate.resourceVersion)
        val wouldApply = client.writer().serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s", dryRun = true))
        assertEquals(mapOf("pock8s" to setOf("a")), dataOwners(wouldApply))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)
        fake { assertEquals("0", it.resourceVersion) }

        val live = client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}""", metadata = TMP), ApplyOptions("alice"))
        val version = live.resourceVersion
        // Update, patch, apply with force, and a conflict: each answers as the real call would.
        val updated = client.writer().update(
            settings,
            configMap("""{"a":"updated"}""", metadata = ""","resourceVersion":"$version""""),
            UpdateOptions(dry),
        )
        assertEquals(mapOf("a" to "updated"), updated.stringMap("data"))
        val patched = client.writer().patch(settings, Patch.Merge("""{"data":{"b":null,"c":"3"}}"""), PatchOptions(dry))
        assertEquals(mapOf("a" to "1", "c" to "3"), patched.stringMap("data"))
        val jsonPatched = client.writer().patch(settings, Patch.Json("""[{"op":"remove","path":"/data/b"}]"""), PatchOptions(dry))
        assertEquals(mapOf("a" to "1"), jsonPatched.stringMap("data"))
        val conflict = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(settings, configMap("""{"a":"mine"}"""), ApplyOptions("pock8s", dryRun = true))
        }
        assertEquals(listOf(".data.a"), conflict.fieldManagerConflicts.map { it.field })
        val forced = client.writer().serverSideApply(
            settings,
            configMap("""{"a":"mine"}"""),
            ApplyOptions("pock8s", force = true, dryRun = true),
        )
        assertEquals(mapOf("a" to "mine", "b" to "2"), forced.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("b"), "pock8s" to setOf("a")), dataOwners(forced))
        assertEquals(version, forced.resourceVersion)
        // Delete and delete collection: the answer of the real call, nothing gone.
        val deleted = assertIs<DeleteResult.Deleted>(client.writer().delete(settings, backgroundWith(dryRun = true)))
        assertEquals(live.uid, deleted.status.details?.uid)
        val selected = ListOptions(labelSelector = "tmp=1")
        val wouldGo = client.writer().deleteCollection(configMaps.inNamespace(namespace), selected, backgroundWith(dryRun = true))
        assertEquals(listOf("settings"), assertIs<DeleteCollectionResult.Objects>(wouldGo).items.map { it.name })

        val after = client.get(settings)
        assertEquals(version, after.resourceVersion)
        assertEquals(mapOf("a" to "1", "b" to "2"), after.stringMap("data"))
        assertEquals(mapOf("alice" to setOf("a", "b")), dataOwners(after))
        fake { backing ->
            assertEquals(version, backing.resourceVersion)
            val writes = backing.calls.filter { it.verb !in setOf(Verb.GET, Verb.LIST) && "fieldManager=alice" !in it.path }
            assertEquals(9, writes.size)
            assertTrue(writes.all { "dryRun=All" in it.path }, writes.joinToString { it.path })
        }
    }

    @Test
    fun anInvalidObjectFailsWithItsFieldsAlsoOnADryRun() = world {
        fake { backing ->
            backing.setValidator(deploymentsGvr) { obj ->
                val replicas = obj.long("spec", "replicas") ?: 0
                val message = "Invalid value: $replicas: must be greater than or equal to 0"
                if (replicas >= 0) emptyList() else listOf(StatusCause(StatusCauseReasons.FIELD_VALUE_INVALID, message, "spec.replicas"))
            }
        }
        client.writer().serverSideApply(web, deployment(1), ApplyOptions("pock8s"))
        for (dryRun in listOf(true, false)) {
            val error =
                assertFailsWith<KubeException.Api> {
                    client.writer().serverSideApply(web, deployment(-1), ApplyOptions("pock8s", dryRun = dryRun))
                }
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
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().update(web, deployment(-3)) }.isInvalid)
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().patch(web, Patch.Merge("""{"spec":{"replicas":-3}}""")) }.isInvalid)
        assertEquals(1L, client.get(web).long("spec", "replicas"))
        // A create without a name is invalid without any rule.
        val nameless = KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{}}""")
        val required = assertFailsWith<KubeException.Api> { client.writer().create(configMaps.inNamespace(namespace), nameless) }
        assertEquals(StatusCauseReasons.FIELD_VALUE_REQUIRED, required.causes.single().reason)
        assertEquals("metadata.name", required.causes.single().field)
    }

    @Test
    fun aMalformedApplyConfigurationIsABadRequest() = world {
        val untyped = KubeObject.parse("""{"metadata":{"name":"settings"},"data":{}}""")
        val typeless = assertFailsWith<KubeException.Api> { client.writer().serverSideApply(settings, untyped, ApplyOptions("pock8s")) }
        assertTrue(typeless.isBadRequest)
        assertEquals("invalid object type: /, Kind=", typeless.status.message)
        val misnamed =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(settings, configMap("{}", name = "other"), ApplyOptions("pock8s"))
            }
        assertEquals("the name of the object (other) does not match the name on the URL (settings)", misnamed.status.message)
        // A configuration of another version or kind than the target's.
        client.writer().create(deployments.inNamespace(namespace), deployment(0))
        fun retyped(apiVersion: String, kind: String) = KubeObject.parse(
            deployment(
                0,
            ).raw.toString().replace(""""apiVersion":"apps/v1","kind":"Deployment"""", """"apiVersion":"$apiVersion","kind":"$kind""""),
        )
        for ((configuration, type) in listOf(
            retyped("v1", "Deployment") to "/v1, Kind=Deployment",
            retyped("apps/v1beta1", "Deployment") to "apps/v1beta1, Kind=Deployment",
            retyped("apps/v1", "ReplicaSet") to "apps/v1, Kind=ReplicaSet",
        )) {
            val mistyped =
                assertFailsWith<KubeException.Api> {
                    client.writer().serverSideApply(web, configuration, ApplyOptions("pock8s", dryRun = true))
                }
            assertTrue(mistyped.isBadRequest, "${mistyped.code} $type")
            assertEquals("invalid object type: $type", mistyped.status.message)
        }
        // A field the kind does not have. The fake has no schema, so there the server's answer is scripted.
        val bogus = KubeObject.parse(deployment(0).raw.toString().replace(""""replicas":0""", """"replicas":0,"bogus":true"""))
        fake { it.failNext(Verb.PATCH, FakeWriteErrors.applySchemaError(bogus, ".spec.bogus: field not declared in schema")) }
        val schema =
            assertFailsWith<KubeException.Api> { client.writer().serverSideApply(web, bogus, ApplyOptions("pock8s", force = true)) }
        assertTrue(schema.isApplySchemaError)
        assertFalse(schema.isRetryable)
        assertEquals(500, schema.code)
        assertTrue(
            schema.status.message.orEmpty().endsWith(
                "($namespace/web; apps/v1, Kind=Deployment): .spec.bogus: field not declared in schema",
            ),
            schema.status.message,
        )
        // Through a subresource nothing is created.
        val missing = deployments.obj("missing", namespace).subresource("scale")
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(missing, scale(1, "missing"), ApplyOptions("pock8s"))
            }.isNotFound,
        )
    }

    @Test
    fun aStaleResourceVersionIsAConflictWithoutFieldManagers() = world {
        val first = client.writer().serverSideApply(settings, configMap("""{"a":"1"}"""), ApplyOptions("pock8s"))
        client.writer().patch(settings, Patch.Merge("""{"data":{"b":"2"}}"""))
        val stale = configMap("""{"a":"2"}""", metadata = ""","resourceVersion":"${first.resourceVersion}"""")
        val writes = listOf<suspend () -> KubeObject>(
            { client.writer().update(settings, stale) },
            { client.writer().serverSideApply(settings, stale, ApplyOptions("pock8s")) },
        )
        for (write in writes) {
            val error = assertFailsWith<KubeException.Api> { write() }
            assertTrue(error.isConflict)
            assertTrue(error.isStaleConflict)
            assertFalse(error.isFieldManagerConflict)
            assertTrue(error.causes.isEmpty())
            assertEquals("settings", error.details?.name)
            assertTrue(error.status.message.orEmpty().contains("the object has been modified"))
        }
    }

    @Test
    fun theGenerationCountsChangesOfTheSpecAndAWriteThatChangesNothingIsNone() = world {
        val created = client.writer().create(deployments.inNamespace(namespace), deployment(0))
        assertEquals(1L, created.generation)
        assertEquals(1L, client.writer().patch(web, Patch.Merge("""{"metadata":{"labels":{"x":"y"}}}""")).generation)
        assertEquals(2L, client.writer().patch(web, Patch.Merge("""{"spec":{"paused":true}}""")).generation)
        assertEquals(2L, client.writer().patch(web, Patch.Merge("""{"spec":{"paused":true}}""")).generation)
        // A write through the scale subresource changes the spec.
        client.writer().patch(web.subresource("scale"), Patch.Merge("""{"spec":{"replicas":1}}"""))
        assertEquals(3L, client.get(web).generation)
        // An object without a spec has no generation.
        val plain = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""))
        assertNull(plain.generation)
        val changed = client.writer().patch(settings, Patch.Merge("""{"data":{"a":"2"}}"""))
        assertNull(changed.generation)
        assertTrue(changed.resourceVersion != plain.resourceVersion)
        // The same patch again, and the object put back as it is: nothing changes, the resource version included.
        val again = client.writer().patch(settings, Patch.Merge("""{"data":{"a":"2"}}"""))
        assertEquals(changed.resourceVersion, again.resourceVersion)
        assertEquals(changed.resourceVersion, client.writer().update(settings, again).resourceVersion)
    }

    @Test
    fun theMainResourceNeitherWritesNorOwnsStatus() = world {
        fun withStatus(replicas: Int) = deployment(0, extra = ""","status":{"replicas":$replicas}""")
        // Create, apply and patch: status in the body is ignored, and nobody comes to own it.
        val created = client.writer().create(
            deployments.inNamespace(namespace),
            withStatus(5),
            CreateOptions(WriteOptions(fieldManager = "creator")),
        )
        assertTrue(created.long("status", "replicas") != 5L)
        assertEquals(setOf("f:spec"), owned(created, "creator"))
        val applied = client.writer().serverSideApply(web, withStatus(7), ApplyOptions("applier", force = true))
        assertTrue(applied.long("status", "replicas") != 7L)
        assertEquals(setOf("f:spec"), owned(applied, "applier"))
        val patched = client.writer().patch(
            web,
            Patch.Merge("""{"status":{"replicas":9}}"""),
            PatchOptions(WriteOptions(fieldManager = "patcher")),
        )
        assertTrue(patched.long("status", "replicas") != 9L)
        assertEquals(emptySet(), owned(patched, "patcher"))
        // The status subresource is the way in, and it leaves the spec alone.
        val status = deployment(9, extra = ""","status":{"replicas":3}""")
        val viaStatus = client.writer().serverSideApply(web.subresource("status"), status, ApplyOptions("statuser", force = true))
        assertEquals("Deployment", viaStatus.kind)
        assertEquals(3L, viaStatus.long("status", "replicas"))
        assertEquals(0L, viaStatus.long("spec", "replicas"))
        assertEquals(setOf("f:status"), owned(viaStatus, "statuser"))
        assertEquals("status", managedFields(viaStatus).single { it.string("manager") == "statuser" }.string("subresource"))
    }

    @Test
    fun scaleIsReadAndWrittenThroughItsSubresource() = world {
        val created = client.writer().serverSideApply(web, deployment(1), ApplyOptions("kubectl"))
        val scaleRef = web.subresource("scale")
        val read = client.get(scaleRef)
        assertEquals("Scale", read.kind)
        assertEquals("autoscaling/v1", read.apiVersion)
        assertEquals(1L, read.long("spec", "replicas"))
        assertEquals(created.uid, read.uid)
        // The action of an app: a merge patch of the Scale.
        val scaler = WriteOptions(fieldManager = "pock8s")
        val patched = client.writer().patch(scaleRef, Patch.Merge("""{"spec":{"replicas":2}}"""), PatchOptions(scaler))
        assertEquals("Scale", patched.kind)
        assertEquals(2L, patched.long("spec", "replicas"))
        val scaled = client.get(web)
        assertEquals(2L, scaled.long("spec", "replicas"))
        assertEquals(IMAGE, scaled.string("spec", "template", "spec", "containers", "0", "image"))
        val owner = managedFields(scaled).single { it.string("manager") == "pock8s" }
        assertEquals("scale", owner.string("subresource"))
        assertEquals("Update", owner.string("operation"))
        // The Scale as a whole, with its resource version as a compare-and-swap. The version is the workload's, which
        // a controller bumps with every status it writes: such an update must expect to be stale, and try again.
        var updated: KubeObject? = null
        var attempts = 0
        while (updated == null) {
            val current = client.get(scaleRef)
            val wanted = KubeObject.parse(current.raw.toString().replace(""""replicas":2""", """"replicas":3"""))
            try {
                updated = client.writer().update(scaleRef, wanted, UpdateOptions(scaler))
            } catch (e: KubeException.Api) {
                if (!e.isStaleConflict || ++attempts > WAIT_ATTEMPTS) throw e
            }
        }
        assertEquals(3L, updated.long("spec", "replicas"))
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().update(scaleRef, patched) }.isStaleConflict)
        // The owner of the manifest applies its replicas again: the scaler owns them now.
        val conflict = assertFailsWith<KubeException.Api> { client.writer().serverSideApply(web, deployment(1), ApplyOptions("kubectl")) }
        val lost = conflict.fieldManagerConflicts.single()
        assertEquals(".spec.replicas", lost.field)
        assertEquals("pock8s", lost.manager)
        assertEquals("scale", lost.subresource)
        // Apply through the subresource, as an autoscaler does, and negative replicas.
        val applied = client.writer().serverSideApply(scaleRef, scale(2), ApplyOptions("hpa", force = true))
        assertEquals(2L, applied.long("spec", "replicas"))
        assertEquals(2L, client.get(web).long("spec", "replicas"))
        val negative = assertFailsWith<KubeException.Api> { client.writer().patch(scaleRef, Patch.Merge("""{"spec":{"replicas":-1}}""")) }
        assertTrue(negative.isInvalid)
        assertEquals("spec.replicas", negative.causes.single().field)
        fake { assertEquals("/apis/apps/v1/namespaces/$namespace/deployments/web/scale", it.calls.last().path) }
    }

    @Test
    fun deletePreconditionsAndOptionsReachTheServer() = world {
        val created = client.writer().create(configMaps.inNamespace(namespace), configMap("{}"))
        val recreated =
            assertFailsWith<KubeException.Api> {
                client.writer().delete(settings, DeleteOptions(preconditions = Preconditions(uid = "00000000-0000-0000-0000-000000000000")))
            }
        assertTrue(recreated.isStaleConflict)
        assertTrue(recreated.causes.isEmpty())
        assertTrue(
            recreated.status.message.orEmpty().contains(
                "the UID in the precondition (00000000-0000-0000-0000-000000000000) does not match",
            ),
            recreated.status.message,
        )
        val changed =
            assertFailsWith<KubeException.Api> {
                client.writer().delete(settings, DeleteOptions(preconditions = Preconditions(resourceVersion = "0")))
            }
        assertTrue(changed.isStaleConflict)
        assertTrue(changed.status.message.orEmpty().contains("The object might have been modified"), changed.status.message)

        val options = DeleteOptions(
            gracePeriodSeconds = 0,
            propagationPolicy = PropagationPolicy.BACKGROUND,
            preconditions = Preconditions(uid = created.uid, resourceVersion = created.resourceVersion),
        )
        val deleted = assertIs<DeleteResult.Deleted>(client.writer().delete(settings, options))
        assertEquals("settings", deleted.status.details?.name)
        assertEquals(created.uid, deleted.status.details?.uid)
        fake { backing ->
            val call = backing.calls.last()
            assertEquals(Verb.DELETE, call.verb)
            assertEquals(options, call.options)
            assertEquals(
                """{"kind":"DeleteOptions","apiVersion":"v1","gracePeriodSeconds":0,"propagationPolicy":"Background",""" +
                    """"preconditions":{"uid":"${created.uid}","resourceVersion":"${created.resourceVersion}"}}""",
                call.body,
            )
        }
    }

    @Test
    fun aDeleteCollectionDeletesEveryMatchWhateverThePageSize() = world {
        for (i in 1..3) client.writer().create(configMaps.inNamespace(namespace), configMap("{}", name = "tmp-$i", metadata = TMP))
        client.writer().create(configMaps.inNamespace(namespace), configMap("{}", name = "keep"))
        // A page size belongs to lists. A server that got one with a delete would delete that page and stop.
        val paged = ListOptions(labelSelector = "tmp=1", limit = 1)
        val preview = client.writer().deleteCollection(configMaps.inNamespace(namespace), paged, backgroundWith(dryRun = true))
        assertEquals(listOf("tmp-1", "tmp-2", "tmp-3"), assertIs<DeleteCollectionResult.Objects>(preview).items.map { it.name })
        assertEquals(listOf<String?>("tmp-1", "tmp-2", "tmp-3"), temporary())
        val gone =
            assertIs<DeleteCollectionResult.Objects>(client.writer().deleteCollection(configMaps.inNamespace(namespace), paged, background))
        assertEquals(listOf("tmp-1", "tmp-2", "tmp-3"), gone.items.map { it.name })
        assertEquals(emptyList(), temporary())
        assertEquals("keep", client.get(configMaps.obj("keep", namespace)).name)
        fake { backing ->
            assertEquals(background, backing.calls.last { it.verb == Verb.DELETE_COLLECTION }.options)
            assertEquals(
                "/api/v1/namespaces/$namespace/configmaps?labelSelector=tmp%3D1",
                backing.calls.last { it.verb == Verb.DELETE_COLLECTION }.path,
            )
        }
        // Nothing matches any more: still a list, an empty one. That is not the same as an answer without a list.
        val nothing = client.writer().deleteCollection(configMaps.inNamespace(namespace), paged, background)
        assertEquals(emptyList(), assertIs<DeleteCollectionResult.Objects>(nothing).items)
    }

    @Test
    fun aDeleteAnswersWithAStatusOrWithTheObject() = world {
        // A ConfigMap: a Status, and the object is gone.
        client.writer().create(configMaps.inNamespace(namespace), configMap("{}"))
        assertIs<DeleteResult.Deleted>(client.writer().delete(settings, background))
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)

        // A Service: the object as it was, and it is gone all the same.
        val service = services.obj("web", namespace)
        client.writer().create(services.inNamespace(namespace), service("web"))
        val wouldGo = assertIs<DeleteResult.Object>(client.writer().delete(service, backgroundWith(dryRun = true)))
        assertEquals("web", wouldGo.obj.name)
        assertEquals("web", client.get(service).name)
        val gone = assertIs<DeleteResult.Object>(client.writer().delete(service, background))
        assertEquals("Service", gone.obj.kind)
        assertNull(gone.obj.deletionTimestamp)
        assertFalse(gone.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(service) }.isNotFound)

        // A Pod: the object with a deletion timestamp. With a grace period it terminates; with none it is gone.
        val pod = pods.obj("once", namespace)
        client.writer().create(pods.inNamespace(namespace), pod("once"))
        awaitScheduled(pod)
        val preview = assertIs<DeleteResult.Object>(client.writer().delete(pod, backgroundWith(gracePeriodSeconds = 20, dryRun = true)))
        assertEquals(20L, preview.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertTrue(preview.stillExists)
        assertNull(client.get(pod).deletionTimestamp)
        val graceful = assertIs<DeleteResult.Object>(client.writer().delete(pod, backgroundWith(gracePeriodSeconds = 20)))
        assertTrue(graceful.stillExists)
        assertTrue(client.get(pod).isTerminating)
        val killed = assertIs<DeleteResult.Object>(client.writer().delete(pod, backgroundWith(gracePeriodSeconds = 0)))
        assertTrue(killed.obj.deletionTimestamp != null)
        assertEquals(0L, killed.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertFalse(killed.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(pod) }.isNotFound)

        // A Pod that no node took has nothing to wait for: its grace period is 0 whatever the delete asks for.
        val nowhere = pods.obj("nowhere", namespace)
        client.writer().create(pods.inNamespace(namespace), pod("nowhere", schedulable = false))
        val unbound =
            assertIs<DeleteResult.Object>(client.writer().delete(nowhere, backgroundWith(gracePeriodSeconds = 20, dryRun = true)))
        assertEquals(0L, unbound.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertFalse(unbound.stillExists)
        assertNull(client.get(nowhere).deletionTimestamp)
        val dropped = assertIs<DeleteResult.Object>(client.writer().delete(nowhere, backgroundWith(gracePeriodSeconds = 20)))
        assertEquals(0L, dropped.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertFalse(dropped.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(nowhere) }.isNotFound)

        // Foreground and orphan deletion: the object with the finalizer of the policy.
        client.writer().create(configMaps.inNamespace(namespace), configMap("{}"))
        val foreground =
            assertIs<DeleteResult.Object>(client.writer().delete(settings, DeleteOptions(propagationPolicy = PropagationPolicy.FOREGROUND)))
        assertEquals(listOf("foregroundDeletion"), foreground.obj.finalizers)
        assertTrue(foreground.stillExists)
        awaitGone(settings)
        client.writer().create(configMaps.inNamespace(namespace), configMap("{}"))
        val orphan =
            assertIs<DeleteResult.Object>(client.writer().delete(settings, DeleteOptions(propagationPolicy = PropagationPolicy.ORPHAN)))
        assertEquals(listOf("orphan"), orphan.obj.finalizers)
        awaitGone(settings)
    }

    @Test
    fun anObjectWithFinalizersStaysUntilTheyAreRemoved() = world {
        val held = configMaps.obj("held", namespace)
        client.writer().create(
            configMaps.inNamespace(namespace),
            configMap("{}", name = "held", metadata = ""","finalizers":["kube-kmp.test/hold"]"""),
        )
        try {
            val answer = assertIs<DeleteResult.Object>(client.writer().delete(held, background))
            assertEquals(listOf("kube-kmp.test/hold"), answer.obj.finalizers)
            assertEquals(0L, answer.obj.long("metadata", "deletionGracePeriodSeconds"))
            assertTrue(answer.stillExists)
            // A write that leaves the finalizer alone leaves the object.
            assertEquals(mapOf("seen" to "1"), client.writer().patch(held, Patch.Merge("""{"metadata":{"labels":{"seen":"1"}}}""")).labels)
            val terminating = client.get(held)
            assertTrue(terminating.isTerminating)
            assertEquals(answer.obj.deletionTimestamp, terminating.deletionTimestamp)
        } finally {
            // Whoever owns the finalizer removes it; the object goes with it.
            client.writer().patch(held, Patch.Merge("""{"metadata":{"finalizers":null}}"""))
        }
        awaitGone(held)
    }

    /**
     * A Namespace is the delete answer that says least: a deletion timestamp, no grace period and no finalizers in
     * its metadata, although it stays until all that is in it is gone.
     */
    @Test
    fun aDeletedNamespaceStaysUntilItsContentsAreGone() = world {
        val name = "$namespace-doomed"
        val doomed = namespaces.obj(name)
        val inside = configMaps.obj("inside", name)
        client.writer().create(
            namespaces.clusterWide(),
            KubeObject.parse("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$name"}}"""),
        )
        try {
            // Something in it that cannot go by itself, so that the namespace cannot either.
            val holding = ""","finalizers":["kube-kmp.test/hold"]"""
            client.writer().create(configMaps.inNamespace(name), configMap("{}", name = "inside", metadata = holding, namespace = name))
            val preview = assertIs<DeleteResult.Object>(client.writer().delete(doomed, backgroundWith(dryRun = true)))
            assertTrue(preview.stillExists)
            assertNull(client.get(doomed).deletionTimestamp)

            val answer = assertIs<DeleteResult.Object>(client.writer().delete(doomed, background))
            assertEquals("Namespace", answer.obj.kind)
            assertTrue(answer.obj.deletionTimestamp != null)
            assertNull(answer.obj.long("metadata", "deletionGracePeriodSeconds"))
            assertEquals(emptyList(), answer.obj.finalizers)
            assertEquals(listOf("kubernetes"), answer.obj.arrayAt("spec", "finalizers")?.map { it.jsonPrimitive.content })
            assertEquals("Terminating", answer.obj.string("status", "phase"))
            assertTrue(answer.stillExists)
            // It is still there, a second delete answers the same, and nothing new gets in.
            val terminating = client.get(doomed)
            assertEquals("Terminating", terminating.string("status", "phase"))
            assertEquals(answer.obj.deletionTimestamp, terminating.deletionTimestamp)
            assertTrue(assertIs<DeleteResult.Object>(client.writer().delete(doomed, background)).stillExists)
            val late = configMap("{}", name = "late", namespace = name)
            val refusals = listOf(
                assertFailsWith<KubeException.Api> { client.writer().create(configMaps.inNamespace(name), late) },
                assertFailsWith<KubeException.Api> {
                    client.writer().create(configMaps.inNamespace(name), late, CreateOptions(WriteOptions(dryRun = true)))
                },
                assertFailsWith<KubeException.Api> {
                    client.writer().serverSideApply(configMaps.obj("late", name), late, ApplyOptions("pock8s"))
                },
            )
            for (refused in refusals) {
                assertTrue(refused.isForbidden, refused.status.toString())
                assertEquals("NamespaceTerminating", refused.causes.single().reason)
                assertEquals("metadata.namespace", refused.causes.single().field)
                assertEquals(
                    "configmaps \"late\" is forbidden: unable to create new content in namespace $name because it is being terminated",
                    refused.status.message,
                )
            }
            // What is in it can still be changed, and deleted: that is how it empties.
            client.writer().patch(inside, Patch.Merge("""{"data":{"a":"1"}}"""))
            assertTrue(assertIs<DeleteResult.Object>(client.writer().delete(inside, background)).stillExists)
            assertEquals("Terminating", client.get(doomed).string("status", "phase"))
        } finally {
            // Let the content go, and make sure the namespace was told to go whatever failed above.
            try {
                client.writer().patch(inside, Patch.Merge("""{"metadata":{"finalizers":null}}"""))
            } catch (e: KubeException.Api) {
                if (!e.isNotFound) throw e
            }
            try {
                client.writer().delete(doomed, background)
            } catch (e: KubeException.Api) {
                if (!e.isNotFound) throw e
            }
        }
        awaitGone(inside)
        awaitGone(doomed, attempts = 3 * WAIT_ATTEMPTS)
    }

    @Test
    fun jsonPatchesAndStrategicMergePatchesChangeTheObject() = world {
        client.writer().create(deployments.inNamespace(namespace), deployment(0))
        // Rollout undo, the way kubectl does it: replace the pod template.
        val template =
            """{"metadata":{"labels":{"app":"web"}},"spec":{"terminationGracePeriodSeconds":5,"containers":[{"name":"web","image":"$IMAGE"}]}}"""
        val undone = client.writer().patch(
            web,
            Patch.Json("""[{"op":"test","path":"/spec/replicas","value":0},{"op":"replace","path":"/spec/template","value":$template}]"""),
        )
        assertEquals(5L, undone.long("spec", "template", "spec", "terminationGracePeriodSeconds"))
        fake { assertEquals("application/json-patch+json", it.calls.last().contentType) }
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.writer().patch(web, Patch.Json("""[{"op":"remove","path":"/spec/nothing"}]"""))
            }.isInvalid,
        )
        // Rollout restart and pause.
        val restart = """{"spec":{"template":{"metadata":{"annotations":{"kubectl.kubernetes.io/restartedAt":"2026-12-07T10:00:00Z"}}}}}"""
        val restarted = client.writer().patch(web, Patch.StrategicMerge(restart))
        assertEquals(
            "2026-12-07T10:00:00Z",
            restarted.string("spec", "template", "metadata", "annotations", "kubectl.kubernetes.io/restartedAt"),
        )
        fake { backing ->
            assertEquals("application/strategic-merge-patch+json", backing.calls.last().contentType)
            assertEquals(restart, backing.calls.last().body)
        }
        assertEquals(true, client.writer().patch(web, Patch.Merge("""{"spec":{"paused":true}}""")).boolean("spec", "paused"))
    }
}

/** The write contract with a [FakeKubeClient] behind the client, and the scenarios that need to seed the fake. */
abstract class FakeBackedWriteContract : WriteContract() {
    /** The client under test for [backing]. */
    internal abstract fun TestScope.connect(backing: FakeKubeClient): KubeClient

    override fun world(scenario: suspend World.() -> Unit): TestResult = runTest {
        val backing = FakeKubeClient()
        World(connect(backing), "shop", backing).scenario()
    }

    @Test
    fun seededManagedFieldsNameTheOwnersOfAnObjectCopiedFromACluster() = world {
        val fake = checkNotNull(backing)
        fake.put(
            deploymentsGvr,
            KubeObject.parse(
                """
                {"apiVersion":"apps/v1","kind":"Deployment",
                 "metadata":{"name":"web","namespace":"shop","managedFields":[
                   {"manager":"kubectl-client-side-apply","operation":"Update","apiVersion":"apps/v1","fieldsType":"FieldsV1",
                    "fieldsV1":{"f:spec":{"f:replicas":{},"f:template":{"f:spec":{"f:containers":{"k:{\"name\":\"web\"}":{".":{},"f:image":{}}}}}}}},
                   {"manager":"kube-controller-manager","operation":"Update","apiVersion":"apps/v1","subresource":"status","fieldsType":"FieldsV1",
                    "fieldsV1":{"f:status":{"f:replicas":{}}}}]},
                 "spec":{"replicas":2,"selector":{"matchLabels":{"app":"web"}},
                  "template":{"metadata":{"labels":{"app":"web"}},"spec":{"containers":[{"name":"web","image":"$IMAGE"}]}}},
                 "status":{"replicas":2}}
                """.trimIndent(),
            ),
        )
        // Unchanged fields are shared, so the edited copy of a live object applies cleanly.
        client.writer().serverSideApply(web, deployment(2), ApplyOptions("pock8s", dryRun = true))
        val error =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, deployment(5).withImage("web:2"), ApplyOptions("pock8s"))
            }
        assertEquals(
            listOf(".spec.replicas" to "kubectl-client-side-apply", ".spec.template.spec.containers" to "kubectl-client-side-apply"),
            error.fieldManagerConflicts.map { it.field to it.manager },
        )
        assertEquals(listOf("apps/v1", "apps/v1"), error.fieldManagerConflicts.map { it.apiVersion })
    }
}

/** The write contract against the fake itself. */
class FakeWriteContractTest : FakeBackedWriteContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient = backing
}

/** The write contract against the Ktor client over HTTP, with the fake as the API server. */
class KtorWriteContractTest : FakeBackedWriteContract() {
    override fun TestScope.connect(backing: FakeKubeClient): KubeClient {
        val server = FakeApiServer(backing, this, namespacedResources = setOf("configmaps", "deployments", "services", "pods"))
        val connection =
            ClusterConnection(ServerEndpoint.parse("https://kube.example"), TlsConfig(), StaticTokenCredentialSource(Secret("token")))
        return KtorKubeClient(connection, server.engine, KubeClientConfig(), Random(1))
    }
}
