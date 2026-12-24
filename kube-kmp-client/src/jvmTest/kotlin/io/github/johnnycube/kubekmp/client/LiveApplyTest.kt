package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.FieldSet
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ManagedFields
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.Owner
import io.github.johnnycube.kubekmp.core.PathStep
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.StatusCauseReasons
import io.github.johnnycube.kubekmp.core.WarningsCollected
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.collectWarnings
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val nodes = ResourceRef(GroupVersionResource("", "v1", "nodes"), namespaced = false)
private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
private val replicaSets = ResourceRef(GroupVersionResource("apps", "v1", "replicasets"), namespaced = true)
private val cronJobs = ResourceRef(GroupVersionResource("batch", "v1", "cronjobs"), namespaced = true)
private val jobs = ResourceRef(GroupVersionResource("batch", "v1", "jobs"), namespaced = true)
private val policies =
    ResourceRef(GroupVersionResource("admissionregistration.k8s.io", "v1", "validatingadmissionpolicies"), namespaced = false)
private val policyBindings =
    ResourceRef(GroupVersionResource("admissionregistration.k8s.io", "v1", "validatingadmissionpolicybindings"), namespaced = false)

// Pinned by digest; the compatibility workflow pulls it into the node before the tests (compatibility/images.sh).
private const val IMAGE = "registry.k8s.io/pause:3.10@sha256:ee6521f290b2168b6e0935a181d4cff9be1ac3f505666ef0e3c98fae8199917a"
private const val MANAGER = "kube-kmp-it"

/**
 * Server-side apply, dry run, write errors, delete options and the calls behind the standard actions of an admin
 * app, against a real, throwaway cluster. Gated like [LiveConformanceTest]: it runs only when
 * `KUBEKMP_IT_KUBECONFIG` names a kubeconfig file whose current context is on a loopback address.
 *
 * Everything it creates lives in a namespace named `kk-apply-<random>`, deleted afterwards. The requests that leave
 * the namespace are a dry-run patch of a node (cordon), which persists nothing, and the ValidatingAdmissionPolicies of
 * [aValidatingAdmissionPolicyWarnsOnDryRunsAndApplies], named after the namespace, bound to it alone and deleted in a
 * `finally`. [objectsMadeWithKubectlReadAsTheServerWroteThem] runs the `kubectl` on the `PATH`, with this kubeconfig
 * only (`--kubeconfig`, a temporary `HOME`, `KUBERC=off`), and is skipped without one.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveApplyTest*'`
 */
class LiveApplyTest {
    private lateinit var cluster: LiveCluster
    private lateinit var kubeconfig: File
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kk-apply-" + (100_000..999_999).random()
    private val settings: ObjectRef get() = configMaps.obj("settings", namespace)
    private val web: ObjectRef get() = deployments.obj("web", namespace)

    @BeforeTest
    fun setUp() {
        val path = System.getenv("KUBEKMP_IT_KUBECONFIG")
        assumeTrue("KUBEKMP_IT_KUBECONFIG is not set", !path.isNullOrBlank())
        kubeconfig = File(path!!)
        cluster = LiveCluster.load(kubeconfig)
        runBlocking {
            admin().writer().create(
                namespaces.clusterWide(),
                obj("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}"""),
            )
        }
    }

    @AfterTest
    fun tearDown() {
        if (!::cluster.isInitialized) return
        runBlocking {
            runCatching { admin().writer().delete(namespaces.obj(namespace)) }
            engines.close()
        }
    }

    private suspend fun admin(): KubeClient =
        KubeClients.create(ClusterConnection(cluster.endpoint, cluster.adminTls(), NoCredentialSource), engines)

    @Test
    fun applyCreatesThenUpdatesAndRemovesItsOwnFields() = runBlocking<Unit> {
        val client = admin()
        val created = client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2"}"""), ApplyOptions(MANAGER))
        assertEquals(mapOf("a" to "1", "b" to "2"), created.stringMap("data"))
        assertNotNull(created.uid)
        assertEquals(mapOf(MANAGER to setOf("a", "b")), dataOwners(created))
        val entry = managedFields(created).single()
        assertEquals("Apply", entry.string("operation"))
        assertEquals("FieldsV1", entry.string("fieldsType"))
        assertNull(entry.string("subresource"))

        val updated = client.writer().serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions(MANAGER))
        assertEquals(mapOf("a" to "changed", "c" to "3"), updated.stringMap("data"))
        assertEquals(mapOf(MANAGER to setOf("a", "c")), dataOwners(updated))
        assertEquals(created.uid, updated.uid)
        assertTrue(created.resourceVersion != updated.resourceVersion)

        val again = client.writer().serverSideApply(settings, configMap("""{"a":"changed","c":"3"}"""), ApplyOptions(MANAGER))
        assertEquals(updated.resourceVersion, again.resourceVersion, "an apply that changes nothing keeps the resource version")
        // A write without a field manager is recorded under the User-Agent up to its first "/".
        val patched = client.writer().patch(settings, Patch.Merge("""{"data":{"d":"4"}}"""))
        assertEquals(setOf("d"), dataOwners(patched)["kube-kmp"])
        // The same configuration as YAML text is the same apply.
        val yaml = "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: settings\ndata:\n  a: changed\n  c: \"3\"\n"
        val fromYaml = client.writer().patch(settings, Patch.Apply(yaml, MANAGER))
        assertEquals(patched.resourceVersion, fromYaml.resourceVersion)
    }

    @Test
    fun twoFieldManagersConflictAndForceTakesOwnership() = runBlocking<Unit> {
        val client = admin()
        client.writer().serverSideApply(settings, configMap("""{"a":"1","b":"2","c":"3"}"""), ApplyOptions("alice"))
        // bob updates b with a patch: an update takes the field without a conflict.
        client.writer().patch(settings, Patch.Merge("""{"data":{"b":"bob"}}"""), PatchOptions(WriteOptions(fieldManager = "bob")))
        val before = client.get(settings)
        assertEquals(mapOf("alice" to setOf("a", "c"), "bob" to setOf("b")), dataOwners(before))

        val mine = configMap("""{"a":"mine","b":"mine","c":"3","d":"new"}""")
        for (dryRun in listOf(true, false)) {
            val error =
                assertFailsWith<KubeException.Api> {
                    client.writer().serverSideApply(settings, mine, ApplyOptions(MANAGER, dryRun = dryRun))
                }
            assertEquals(409, error.code)
            assertEquals("Conflict", error.status.reason)
            assertTrue(error.isFieldManagerConflict)
            assertTrue(error.isConflict)
            assertEquals(
                setOf(
                    FieldManagerConflict(".data.a", "alice", message = "conflict with \"alice\""),
                    FieldManagerConflict(".data.b", "bob", apiVersion = "v1", message = "conflict with \"bob\" using v1"),
                ),
                error.fieldManagerConflicts.toSet(),
                "c has the value alice gave it and d is new: neither conflicts",
            )
            assertTrue(error.causes.all { it.reason == StatusCauseReasons.FIELD_MANAGER_CONFLICT })
        }
        assertEquals(before.resourceVersion, client.get(settings).resourceVersion, "a refused apply changes nothing")

        val preview = client.writer().serverSideApply(settings, mine, ApplyOptions(MANAGER, force = true, dryRun = true))
        assertEquals(mapOf("a" to "mine", "b" to "mine", "c" to "3", "d" to "new"), preview.stringMap("data"))
        assertEquals(before.resourceVersion, client.get(settings).resourceVersion, "a forced dry run changes nothing")

        val forced = client.writer().serverSideApply(settings, mine, ApplyOptions(MANAGER, force = true))
        assertEquals(mapOf("a" to "mine", "b" to "mine", "c" to "3", "d" to "new"), forced.stringMap("data"))
        // alice keeps what she still agrees on, bob owns nothing any more and is gone.
        assertEquals(mapOf("alice" to setOf("c"), MANAGER to setOf("a", "b", "c", "d")), dataOwners(forced))

        val back =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(settings, configMap("""{"a":"1","c":"3"}"""), ApplyOptions("alice"))
            }
        assertEquals(listOf(".data.a" to MANAGER), back.fieldManagerConflicts.map { it.field to it.manager })

        // An empty map is a field of its own: the server stores nothing for it, so a second manager that applies the
        // same empty map differs from what is stored and conflicts with the first.
        val empty = configMaps.obj("empty", namespace)
        client.writer().serverSideApply(empty, configMap("{}", "empty", labels = "{}"), ApplyOptions("alice"))
        val emptyMap =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(empty, configMap("{}", "empty", labels = "{}"), ApplyOptions(MANAGER))
            }
        assertEquals(
            setOf(".data" to "alice", ".metadata.labels" to "alice"),
            emptyMap.fieldManagerConflicts.map {
                it.field to it.manager
            }.toSet(),
        )
    }

    @Test
    fun aDryRunOfAnInvalidObjectNamesItsFieldsAndCreatesNothing() = runBlocking<Unit> {
        val client = admin()
        val invalid = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(web, deployment(replicas = -1, container = "Bad_Name"), ApplyOptions(MANAGER, dryRun = true))
        }
        assertEquals(422, invalid.code)
        assertTrue(invalid.isInvalid)
        assertFalse(invalid.isConflict)
        assertEquals("web", invalid.details?.name)
        assertEquals("apps", invalid.details?.group)
        assertEquals("Deployment", invalid.details?.kind)
        assertEquals(listOf("spec.replicas", "spec.template.spec.containers[0].name"), invalid.causes.map { it.field })
        assertTrue(invalid.causes.all { it.reason == StatusCauseReasons.FIELD_VALUE_INVALID }, invalid.causes.toString())
        assertTrue(invalid.causes.first().message.orEmpty().contains("must be greater than or equal to 0"))
        // The same through create and update: validation does not depend on the verb.
        val created = assertFailsWith<KubeException.Api> {
            client.writer().create(
                deployments.inNamespace(namespace),
                deployment(replicas = -1),
                CreateOptions(WriteOptions(dryRun = true)),
            )
        }
        assertEquals(listOf("spec.replicas"), created.causes.map { it.field })

        // A field the kind does not have, or a value of the wrong type: server-side apply answers 500 without a reason.
        val bogus = obj(deployment(1).raw.toString().replace(""""replicas":1""", """"replicas":1,"bogus":true"""))
        for (validation in listOf(null, FieldValidation.STRICT, FieldValidation.IGNORE)) {
            val schema = assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, bogus, ApplyOptions(MANAGER, dryRun = true, fieldValidation = validation))
            }
            assertTrue(schema.isApplySchemaError, "${schema.code} ${schema.status.message}")
            assertTrue(schema.status.message.orEmpty().endsWith(".spec.bogus: field not declared in schema"), schema.status.message)
            assertTrue(schema.causes.isEmpty())
        }
        val mistyped = obj(deployment(1).raw.toString().replace(""""replicas":1""", """"replicas":"many""""))
        val type =
            assertFailsWith<KubeException.Api> { client.writer().serverSideApply(web, mistyped, ApplyOptions(MANAGER, dryRun = true)) }
        assertTrue(type.isApplySchemaError, "${type.code} ${type.status.message}")
        // Create and update report the unknown field as a 400, and only with strict validation.
        val strict = assertFailsWith<KubeException.Api> {
            client.writer().create(
                deployments.inNamespace(namespace),
                bogus,
                CreateOptions(WriteOptions(dryRun = true, fieldValidation = FieldValidation.STRICT)),
            )
        }
        assertTrue(strict.isBadRequest)
        assertFalse(strict.isApplySchemaError)
        assertTrue(strict.status.message.orEmpty().contains("unknown field \"spec.bogus\""), strict.status.message)
        client.writer().create(deployments.inNamespace(namespace), bogus, CreateOptions(WriteOptions(dryRun = true)))

        // What is wrong with the request instead of the object.
        val misnamed = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(deployments.obj("other", namespace), deployment(1), ApplyOptions(MANAGER, dryRun = true))
        }
        assertTrue(misnamed.isBadRequest)
        val untyped = obj("""{"metadata":{"name":"web"},"spec":{"replicas":1}}""")
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, untyped, ApplyOptions(MANAGER, dryRun = true))
            }.isBadRequest,
        )

        // The valid object passes its dry run, and nothing of all this exists.
        val valid = client.writer().serverSideApply(web, deployment(1), ApplyOptions(MANAGER, dryRun = true))
        assertEquals(1L, valid.long("spec", "replicas"))
        assertEquals("RollingUpdate", valid.string("spec", "strategy", "type"), "the dry run answer carries the server's defaults")
        assertNull(valid.resourceVersion)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(web) }.isNotFound)
    }

    @Test
    fun dryRunOnEveryVerbReturnsTheResultAndChangesNothing() = runBlocking<Unit> {
        val client = admin()
        val dry = WriteOptions(dryRun = true)
        val wouldCreate = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""), CreateOptions(dry))
        assertEquals(mapOf("a" to "1"), wouldCreate.stringMap("data"))
        assertNotNull(wouldCreate.uid)
        assertNull(wouldCreate.resourceVersion)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)

        val live = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1","b":"2"}""", labels = """{"tmp":"1"}"""))
        val updated = client.writer().update(
            settings,
            obj(live.raw.toString().replace(""""a":"1"""", """"a":"updated"""")),
            UpdateOptions(dry),
        )
        assertEquals("updated", updated.string("data", "a"))
        val merged = client.writer().patch(settings, Patch.Merge("""{"data":{"b":null,"c":"3"}}"""), PatchOptions(dry))
        assertEquals(mapOf("a" to "1", "c" to "3"), merged.stringMap("data"))
        val strategic = client.writer().patch(settings, Patch.StrategicMerge("""{"data":{"s":"1"}}"""), PatchOptions(dry))
        assertEquals("1", strategic.string("data", "s"))
        val json = client.writer().patch(
            settings,
            Patch.Json("""[{"op":"test","path":"/data/a","value":"1"},{"op":"remove","path":"/data/b"}]"""),
            PatchOptions(dry),
        )
        assertEquals(mapOf("a" to "1"), json.stringMap("data"))
        val applied = client.writer().serverSideApply(settings, configMap("""{"z":"26"}"""), ApplyOptions(MANAGER, dryRun = true))
        assertEquals(mapOf("a" to "1", "b" to "2", "z" to "26"), applied.stringMap("data"))
        assertEquals(live.resourceVersion, applied.resourceVersion, "a dry run answer keeps the version of the live object")

        val deleted = assertIs<DeleteResult.Deleted>(client.writer().delete(settings, DeleteOptions(dryRun = true)))
        assertTrue(deleted.status.isSuccess)
        assertEquals("settings", deleted.status.details?.name)
        assertEquals(live.uid, deleted.status.details?.uid)
        val wouldGo = client.writer().deleteCollection(
            configMaps.inNamespace(namespace),
            ListOptions(labelSelector = "tmp=1", limit = null),
            DeleteOptions(dryRun = true),
        )
        assertEquals(listOf("settings"), assertIs<DeleteCollectionResult.Objects>(wouldGo).items.map { it.name })

        val after = client.get(settings)
        assertEquals(live.resourceVersion, after.resourceVersion)
        assertEquals(mapOf("a" to "1", "b" to "2"), after.stringMap("data"))
        // The test of a JSON patch that fails, and an update that lost the race.
        val failedTest = assertFailsWith<KubeException.Api> {
            client.writer().patch(settings, Patch.Json("""[{"op":"test","path":"/data/a","value":"other"}]"""), PatchOptions(dry))
        }
        assertTrue(failedTest.isInvalid, "${failedTest.code} ${failedTest.status.reason}")
        client.writer().patch(settings, Patch.Merge("""{"data":{"moved":"on"}}"""))
        val stale = assertFailsWith<KubeException.Api> { client.writer().update(settings, live, UpdateOptions(dry)) }
        assertTrue(stale.isConflict)
        assertFalse(stale.isFieldManagerConflict)
        assertTrue(stale.causes.isEmpty())
        assertEquals("settings", stale.details?.name)
        val staleApply = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(settings, obj(live.raw.toString()), ApplyOptions(MANAGER, dryRun = true))
        }
        assertTrue(staleApply.isConflict && !staleApply.isFieldManagerConflict, "${staleApply.code} ${staleApply.status.message}")
    }

    @Test
    fun scaleAndStatusGoThroughTheirSubresources() = runBlocking<Unit> {
        val client = admin()
        val created = client.writer().serverSideApply(web, deployment(1), ApplyOptions("manifest"))
        val scaleRef = web.subresource("scale")
        val read = client.get(scaleRef)
        assertEquals("Scale", read.kind)
        assertEquals("autoscaling/v1", read.apiVersion)
        assertEquals(1L, read.long("spec", "replicas"))
        assertEquals(created.uid, read.uid)
        assertEquals("app=web", read.string("status", "selector"))

        val preview = client.writer().patch(scaleRef, Patch.Merge("""{"spec":{"replicas":3}}"""), PatchOptions(WriteOptions(dryRun = true)))
        assertEquals(3L, preview.long("spec", "replicas"))
        assertEquals(1L, client.get(web).long("spec", "replicas"))
        val patched = client.writer().patch(
            scaleRef,
            Patch.Merge("""{"spec":{"replicas":3}}"""),
            PatchOptions(WriteOptions(fieldManager = "scaler")),
        )
        assertEquals("Scale", patched.kind)
        assertEquals(3L, patched.long("spec", "replicas"))
        val scaled = client.get(web)
        assertEquals(3L, scaled.long("spec", "replicas"))
        val scaler = managedFields(scaled).single { it.string("manager") == "scaler" }
        assertEquals("scale", scaler.string("subresource"))
        assertEquals("Update", scaler.string("operation"))
        assertEquals(setOf("f:replicas"), scaler.obj("fieldsV1")?.obj("f:spec")?.keys)
        assertEquals(listOf("scaler"), owners(scaled, "spec", "replicas"))
        assertEquals(listOf("manifest"), owners(scaled, "spec", "template", "spec", "containers"))

        // The manifest's owner applies its replicas again and meets the scaler.
        val conflict = assertFailsWith<KubeException.Api> { client.writer().serverSideApply(web, deployment(1), ApplyOptions("manifest")) }
        assertEquals(
            listOf(
                FieldManagerConflict(
                    ".spec.replicas",
                    "scaler",
                    "scale",
                    "apps/v1",
                    null,
                    "conflict with \"scaler\" with subresource \"scale\" using apps/v1",
                ),
            ),
            conflict.fieldManagerConflicts,
        )
        // An apply through the scale subresource takes a Scale, conflicts the same way, and can force.
        val throughScale =
            assertFailsWith<KubeException.Api> { client.writer().serverSideApply(scaleRef, scale(2), ApplyOptions("autoscaler")) }
        assertEquals(listOf("scaler" to "scale"), throughScale.fieldManagerConflicts.map { it.manager to it.subresource })
        val applied = client.writer().serverSideApply(scaleRef, scale(2), ApplyOptions("autoscaler", force = true))
        assertEquals(2L, applied.long("spec", "replicas"))
        val autoscaler = managedFields(client.get(web)).single { it.string("manager") == "autoscaler" }
        assertEquals("Apply" to "scale", autoscaler.string("operation") to autoscaler.string("subresource"))
        // The Scale as a whole, with its resource version as the compare-and-swap. The version is the Deployment's,
        // which its controller bumps with every status it writes: an update of a Scale must expect to lose and retry.
        lateinit var current: KubeObject
        val put = eventually {
            current = client.get(scaleRef)
            try {
                client.writer().update(scaleRef, obj(current.raw.toString().replace(""""replicas":2""", """"replicas":1""")))
            } catch (e: KubeException.Api) {
                if (!e.isConflict) throw e
                null
            }
        }
        assertEquals(1L, put.long("spec", "replicas"))
        assertTrue(assertFailsWith<KubeException.Api> { client.writer().update(scaleRef, current) }.isConflict)
        val negative = assertFailsWith<KubeException.Api> { client.writer().patch(scaleRef, Patch.Merge("""{"spec":{"replicas":-1}}""")) }
        assertTrue(negative.isInvalid)
        assertEquals(listOf("spec.replicas"), negative.causes.map { it.field })
        assertTrue(
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(
                    deployments.obj("nope", namespace).subresource("scale"),
                    scale(1, "nope"),
                    ApplyOptions(MANAGER),
                )
            }.isNotFound,
        )

        // Status: a configuration of the kind itself, of which only status is taken.
        val status = obj(
            """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web"},"spec":{"replicas":7},
            "status":{"conditions":[{"type":"KubeKmp","status":"True","reason":"Probe","message":"applied through status"}]}}""",
        )
        val withStatus = client.writer().serverSideApply(web.subresource("status"), status, ApplyOptions("status-writer", force = true))
        assertEquals("Deployment", withStatus.kind)
        assertEquals(1L, withStatus.long("spec", "replicas"))
        assertEquals("applied through status", withStatus.condition("KubeKmp")?.message)
        val writer = managedFields(withStatus).single { it.string("manager") == "status-writer" }
        assertEquals("Apply" to "status", writer.string("operation") to writer.string("subresource"))
    }

    @Test
    fun deleteOptionsAreHonoured() = runBlocking<Unit> {
        val client = admin()
        val created = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""))
        for (name in listOf("tmp-1", "tmp-2")) {
            client.writer().create(configMaps.inNamespace(namespace), configMap("{}", name, labels = """{"tmp":"1"}"""))
        }
        val recreated = assertFailsWith<KubeException.Api> {
            client.writer().delete(settings, DeleteOptions(preconditions = Preconditions(uid = "00000000-0000-0000-0000-000000000000")))
        }
        assertTrue(recreated.isConflict)
        assertFalse(recreated.isFieldManagerConflict)
        assertTrue(recreated.causes.isEmpty())
        assertTrue(recreated.status.message.orEmpty().contains("the UID in the precondition"), recreated.status.message)
        val changed =
            assertFailsWith<KubeException.Api> {
                client.writer().delete(settings, DeleteOptions(preconditions = Preconditions(resourceVersion = "1")))
            }
        assertTrue(changed.isConflict)
        val exact = DeleteOptions(preconditions = Preconditions(created.uid, created.resourceVersion), gracePeriodSeconds = 0)
        assertEquals(created.uid, assertIs<DeleteResult.Deleted>(client.writer().delete(settings, exact)).status.details?.uid)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(settings) }.isNotFound)
        // A page size never reaches the server: every match goes, although the options ask for pages of one.
        val paged = ListOptions(labelSelector = "tmp=1", limit = 1)
        val gone = assertIs<DeleteCollectionResult.Objects>(client.writer().deleteCollection(configMaps.inNamespace(namespace), paged))
        assertEquals(listOf("tmp-1", "tmp-2"), gone.items.map { it.name })
        assertTrue(client.list(configMaps.inNamespace(namespace), ListOptions(labelSelector = "tmp=1")).items.isEmpty())
        // Nothing matches: the server still answers with a list.
        assertEquals(
            emptyList(),
            assertIs<DeleteCollectionResult.Objects>(client.writer().deleteCollection(configMaps.inNamespace(namespace), paged)).items,
        )

        // A grace period: the pod comes back, terminating, with the period the delete asked for.
        val pod = obj(
            """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"graceful"},
            "spec":{"terminationGracePeriodSeconds":60,"containers":[{"name":"c","image":"$IMAGE"}]}}""",
        )
        client.writer().create(pods.inNamespace(namespace), pod)
        val podRef = pods.obj("graceful", namespace)
        eventually { client.get(podRef).takeIf { it.string("spec", "nodeName") != null } }
        val preview = assertIs<DeleteResult.Object>(client.writer().delete(podRef, DeleteOptions(gracePeriodSeconds = 20, dryRun = true)))
        assertEquals(20L, preview.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertNull(client.get(podRef).deletionTimestamp, "the dry run did not start the deletion")
        val terminating = assertIs<DeleteResult.Object>(client.writer().delete(podRef, DeleteOptions(gracePeriodSeconds = 20)))
        assertTrue(terminating.stillExists)
        assertEquals(20L, terminating.obj.long("metadata", "deletionGracePeriodSeconds"))
        assertTrue(client.get(podRef).isTerminating)
        // Without a grace period the answer is the pod again, and this time it is gone.
        val killed = assertIs<DeleteResult.Object>(client.writer().delete(podRef, DeleteOptions(gracePeriodSeconds = 0)))
        assertFalse(killed.stillExists)
        assertTrue(assertFailsWith<KubeException.Api> { client.get(podRef) }.isNotFound)

        // Propagation: foreground keeps the owner until its dependents are gone, orphan leaves them behind.
        client.writer().serverSideApply(web, deployment(1), ApplyOptions(MANAGER))
        eventually { client.list(replicaSets.inNamespace(namespace), ListOptions(labelSelector = "app=web")).items.firstOrNull() }
        val foreground =
            assertIs<DeleteResult.Object>(
                client.writer().delete(web, DeleteOptions(propagationPolicy = PropagationPolicy.FOREGROUND, dryRun = true)),
            )
        assertEquals(listOf("foregroundDeletion"), foreground.obj.finalizers)
        assertTrue(client.get(web).finalizers.isEmpty())
        client.writer().delete(web, DeleteOptions(propagationPolicy = PropagationPolicy.ORPHAN))
        eventually { runCatching { client.get(web) }.exceptionOrNull() }
        val orphan = eventually {
            client.list(replicaSets.inNamespace(namespace), ListOptions(labelSelector = "app=web")).items.firstOrNull {
                it.ownerReferences.isEmpty()
            }
        }
        assertTrue(orphan.name.orEmpty().startsWith("web-"))
        // An unknown policy cannot be built here; the server's answer to a bad option is a 422 that names it.
        client.writer().delete(
            replicaSets.of(orphan),
            DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND, preconditions = Preconditions(uid = orphan.uid)),
        )
    }

    /**
     * Why a delete should always name its propagation policy, as kubectl does: without one a `batch/v1` Job leaves
     * its pods behind. Observed on Kubernetes 1.37; the server says so in a `Warning` header.
     */
    @Test
    fun aJobDeletedWithoutAPolicyLeavesItsPodsBehind() = runBlocking<Unit> {
        val client = admin()
        for ((name, policy) in listOf("kept" to null, "cleared" to PropagationPolicy.BACKGROUND)) {
            client.writer().create(
                jobs.inNamespace(namespace),
                obj(
                    """{"apiVersion":"batch/v1","kind":"Job","metadata":{"name":"$name"},
                    "spec":{"template":{"spec":{"restartPolicy":"Never","terminationGracePeriodSeconds":0,
                    "containers":[{"name":"c","image":"$IMAGE"}]}}}}""",
                ),
            )
            val ofJob = ListOptions(labelSelector = "job-name=$name")
            val pod = eventually { client.list(pods.inNamespace(namespace), ofJob).items.firstOrNull() }
            assertEquals("Job", pod.controller?.kind)
            val answer = client.writer().delete(jobs.obj(name, namespace), DeleteOptions(propagationPolicy = policy))
            eventually { runCatching { client.get(jobs.obj(name, namespace)) }.exceptionOrNull() }
            if (policy == null) {
                // The answer is the Job with the finalizer of the orphan policy, and the pod loses its owner and stays.
                assertEquals(listOf("orphan"), assertIs<DeleteResult.Object>(answer).obj.finalizers)
                val left = eventually { client.get(pods.of(pod)).takeIf { it.ownerReferences.isEmpty() } }
                assertNull(left.deletionTimestamp)
                assertEquals(pod.uid, left.uid)
            } else {
                // With a policy the garbage collector deletes the pod.
                eventually {
                    runCatching { client.get(pods.of(pod)) }.fold({ it.takeIf { live -> live.deletionTimestamp != null } }, { it })
                }
            }
        }
    }

    @Test
    fun theStandardActionsMapOntoTheVerbs() = runBlocking<Unit> {
        val client = admin()
        val created = client.writer().serverSideApply(web, deployment(1), ApplyOptions("manifest"))
        val firstRevision = eventually { replicaSet(client, revision = "1") }

        // Rollout restart: a strategic merge patch of an annotation in the pod template.
        val restart = """{"spec":{"template":{"metadata":{"annotations":{"kubectl.kubernetes.io/restartedAt":"2026-12-07T10:00:00Z"}}}}}"""
        val restarted = client.writer().patch(web, Patch.StrategicMerge(restart), PatchOptions(WriteOptions(fieldManager = MANAGER)))
        assertEquals(
            "2026-12-07T10:00:00Z",
            restarted.string("spec", "template", "metadata", "annotations", "kubectl.kubernetes.io/restartedAt"),
        )
        assertEquals((created.generation ?: 0) + 1, restarted.generation)
        eventually { replicaSet(client, revision = "2") }

        // Pause and resume: a merge patch of spec.paused.
        assertEquals(true, client.writer().patch(web, Patch.Merge("""{"spec":{"paused":true}}""")).boolean("spec", "paused"))
        assertNull(client.writer().patch(web, Patch.Merge("""{"spec":{"paused":null}}""")).boolean("spec", "paused"))

        // Undo: the pod template of the previous revision's ReplicaSet, without its hash label, replaces the current one.
        val template = firstRevision.objectAt("spec", "template")!!
        val labels = JsonObject(template.obj("metadata")!!.obj("labels")!! - "pod-template-hash")
        val previous = JsonObject(template + ("metadata" to JsonObject(template.obj("metadata")!! + ("labels" to labels))))
        val undone = client.writer().patch(web, Patch.Json("""[{"op":"replace","path":"/spec/template","value":$previous}]"""))
        assertNull(undone.string("spec", "template", "metadata", "annotations", "kubectl.kubernetes.io/restartedAt"))
        assertEquals(mapOf("app" to "web"), undone.stringMap("spec", "template", "metadata", "labels"))
        eventually { client.get(web).takeIf { it.annotations["deployment.kubernetes.io/revision"] == "3" } }

        // Scale: the scale subresource (covered in depth by scaleAndStatusGoThroughTheirSubresources).
        assertEquals(
            2L,
            client.writer().patch(web.subresource("scale"), Patch.Merge("""{"spec":{"replicas":2}}""")).long("spec", "replicas"),
        )

        // Cordon and uncordon: a patch of spec.unschedulable on the node. Dry run only: the node is shared.
        val node = client.list(nodes.clusterWide(), ListOptions(limit = 1)).items.first()
        val cordon = PatchOptions(WriteOptions(dryRun = true, fieldManager = MANAGER))
        val cordoned = client.writer().patch(nodes.of(node), Patch.StrategicMerge("""{"spec":{"unschedulable":true}}"""), cordon)
        assertEquals(true, cordoned.boolean("spec", "unschedulable"))
        assertNull(
            client.writer().patch(
                nodes.of(node),
                Patch.StrategicMerge("""{"spec":{"unschedulable":null}}"""),
                cordon,
            ).boolean("spec", "unschedulable"),
        )
        assertEquals(node.boolean("spec", "unschedulable"), client.get(nodes.of(node)).boolean("spec", "unschedulable"))

        // Trigger a CronJob: a Job made of its job template, owned by it, as `kubectl create job --from` does.
        val cronJob = client.writer().create(
            cronJobs.inNamespace(namespace),
            obj(
                """{"apiVersion":"batch/v1","kind":"CronJob","metadata":{"name":"nightly"},
                "spec":{"schedule":"0 3 * * *","suspend":true,"jobTemplate":{"metadata":{"labels":{"from":"nightly"}},
                "spec":{"template":{"spec":{"restartPolicy":"Never","containers":[{"name":"c","image":"$IMAGE"}]}}}}}}""",
            ),
        )
        val jobTemplate = cronJob.objectAt("spec", "jobTemplate")!!
        val templateLabels = jobTemplate.obj("metadata")?.get("labels")
        val job = obj(
            """{"apiVersion":"batch/v1","kind":"Job","metadata":{"name":"nightly-manual-1","labels":$templateLabels,
            "annotations":{"cronjob.kubernetes.io/instantiate":"manual"},
            "ownerReferences":[{"apiVersion":"batch/v1","kind":"CronJob","name":"nightly","uid":"${cronJob.uid}","controller":true}]},
            "spec":${jobTemplate["spec"]}}""",
        )
        val triggered = client.writer().create(jobs.inNamespace(namespace), job)
        assertEquals("CronJob", triggered.controller?.kind)
        assertEquals(cronJob.uid, triggered.controller?.uid)
        assertEquals(mapOf("from" to "nightly"), triggered.stringMap("metadata", "labels").filterKeys { it == "from" })

        // Delete with a preview: what would go, then the delete in the background.
        assertIs<DeleteResult.Deleted>(
            client.writer().delete(web, DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND, dryRun = true)),
        )
        assertIs<DeleteResult.Deleted>(client.writer().delete(web, DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND)))
    }

    /**
     * Saving an edit with update, as "Saving an edit" in the integration guide describes it: the resource version and
     * the uid it was read with are preconditions, on the dry run as for real, and a dry run stores nothing. A dry-run
     * apply with a stale resource version is refused the same way.
     */
    @Test
    fun anEditSavedWithUpdateHonoursItsPreconditions() = runBlocking<Unit> {
        val client = admin()
        val base = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""))

        fun edited(value: String, from: KubeObject = base, uid: String? = from.uid): KubeObject {
            val meta = ""","resourceVersion":"${from.resourceVersion}"""" + uid?.let { ""","uid":"$it"""" }.orEmpty()
            return obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings"$meta},"data":{"a":"$value"}}""")
        }
        val dryRun = UpdateOptions(WriteOptions(dryRun = true, fieldManager = "pock8s"))
        val preview = client.writer().update(settings, edited("2"), dryRun)
        assertEquals("2", preview.string("data", "a"))
        assertEquals(listOf("pock8s"), owners(preview, "data", "a"), "the preview names the owner the save would record")
        assertEquals(base.resourceVersion, client.get(settings).resourceVersion, "a dry-run update stores nothing")

        val saved = client.writer().update(settings, edited("2"), UpdateOptions(WriteOptions(fieldManager = "pock8s")))
        assertEquals("2", saved.string("data", "a"))
        for (options in listOf(dryRun, UpdateOptions(WriteOptions(fieldManager = "pock8s")))) {
            val stale = assertFailsWith<KubeException.Api> { client.writer().update(settings, edited("3"), options) }
            assertTrue(stale.isStaleConflict, "dryRun=${options.write.dryRun}")
            val otherUid = assertFailsWith<KubeException.Api> {
                client.writer().update(settings, edited("3", from = saved, uid = "00000000-0000-0000-0000-000000000000"), options)
            }
            assertEquals(409, otherUid.code)
            assertTrue("Precondition failed: UID in precondition" in otherUid.status.message.orEmpty())
        }
        // A dry-run apply with the stale version of the base is refused too, and without it goes through.
        val staleApply =
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","resourceVersion":"${base.resourceVersion}"},""" +
                """"data":{"a":"4"}}"""
        val refused = assertFailsWith<KubeException.Api> {
            client.writer().patch(settings, Patch.Apply(staleApply, "pock8s", force = true), PatchOptions(WriteOptions(dryRun = true)))
        }
        assertTrue(refused.isStaleConflict)
        val fresh = """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings"},"data":{"a":"4"}}"""
        val applied = client.writer().patch(settings, Patch.Apply(fresh, "pock8s", force = true), PatchOptions(WriteOptions(dryRun = true)))
        assertEquals("4", applied.string("data", "a"))
        assertEquals(saved.resourceVersion, client.get(settings).resourceVersion)
    }

    /** `fieldValidation`: Strict refuses an unknown field, Warn answers with a warning that `collectWarnings` hands over. */
    @Test
    fun unknownFieldsAreRefusedWithStrictAndWarnedAboutWithWarn() = runBlocking<Unit> {
        val client = admin()
        val base = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""))
        val withUnknown = obj(
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","resourceVersion":"${base.resourceVersion}"},""" +
                """"data":{"a":"2"},"kubekmpUnknown":true}""",
        )
        val strict = assertFailsWith<KubeException.Api> {
            client.writer().update(
                settings,
                withUnknown,
                UpdateOptions(WriteOptions(dryRun = true, fieldValidation = FieldValidation.STRICT)),
            )
        }
        assertTrue(strict.isBadRequest)
        val warned = collectWarnings {
            client.writer().update(
                settings,
                withUnknown,
                UpdateOptions(WriteOptions(dryRun = true, fieldValidation = FieldValidation.WARN)),
            )
        }
        assertEquals("2", warned.value.string("data", "a"))
        assertTrue(warned.warnings.any { it.code == 299 && "kubekmpUnknown" in it.text }, "warnings: ${warned.warnings.size}")
        assertFalse(warned.truncated)
    }

    /** The managedFields reader against what a real server writes: create, an update of one item, scale, and apply conflicts. */
    @Test
    fun theManagedFieldsReaderNamesTheOwnersTheServerWrote() = runBlocking<Unit> {
        val client = admin()
        client.writer().create(deployments.inNamespace(namespace), deployment(1), CreateOptions(WriteOptions(fieldManager = "creator")))
        client.writer().patch(
            web,
            Patch.StrategicMerge("""{"spec":{"template":{"spec":{"containers":[{"name":"c","args":["--x"]}]}}}}"""),
            PatchOptions(WriteOptions(fieldManager = "editor")),
        )
        client.writer().patch(
            web.subresource("scale"),
            Patch.Merge("""{"spec":{"replicas":2}}"""),
            PatchOptions(WriteOptions(fieldManager = "scaler")),
        )
        val live = client.get(web)
        val entries = ManagedFields.of(live)
        assertTrue(entries.none { it.fieldsUnreadable })
        assertEquals("scale", entries.single { it.manager == "scaler" }.subresource)
        val container = path("spec", "template", "spec", "containers", 0)
        fun held(at: List<PathStep>): Map<String, Owner.Coverage> =
            ManagedFields.owners(entries, at, live).associate { (it.entry.manager ?: "?") to it.coverage }
        assertEquals(mapOf("creator" to Owner.Coverage.FIELD), held(container + PathStep.Field("image")))
        assertEquals(mapOf("editor" to Owner.Coverage.FIELD), held(container + PathStep.Field("args")))
        assertEquals(mapOf("editor" to Owner.Coverage.ENCLOSING), held(container + path("args", 0)))
        assertEquals(mapOf("scaler" to Owner.Coverage.FIELD), held(path("spec", "replicas")))
        assertEquals(listOf("name"), ManagedFields.listKeys(entries, path("spec", "template", "spec", "containers"), live))
        assertNull(ManagedFields.listKeys(entries, container + PathStep.Field("args"), live))

        // A conflict names its field in the notation FieldSet.format writes.
        val conflict = assertFailsWith<KubeException.Api> {
            client.writer().serverSideApply(
                web,
                obj(
                    """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web"},"spec":{"template":{"spec":""" +
                        """{"containers":[{"name":"c","image":"$IMAGE","args":["--y"]}]}}}}""",
                ),
                ApplyOptions("applier"),
            )
        }
        val editorMembers = entries.single { it.manager == "editor" }.fields!!.members().map { FieldSet.format(it) }
        val argsConflict = conflict.fieldManagerConflicts.single { it.manager == "editor" }
        assertTrue(argsConflict.field in editorMembers, "${argsConflict.field} in $editorMembers")
    }

    /**
     * A ValidatingAdmissionPolicy with the `Warn` action answers dry runs, updates and applies with a `Warning`, and a
     * write that a `Deny` policy refuses carries the warnings of the other policies on its error.
     */
    @Test
    fun aValidatingAdmissionPolicyWarnsOnDryRunsAndApplies() = runBlocking<Unit> {
        val client = admin()
        val warnName = "kubekmp-it-warn-$namespace"
        val denyName = "kubekmp-it-deny-$namespace"
        try {
            client.writer().create(policies.clusterWide(), policy(warnName, "warnme"))
            client.writer().create(policies.clusterWide(), policy(denyName, "denyme"))
            client.writer().create(policyBindings.clusterWide(), binding(warnName, "Warn"))
            client.writer().create(policyBindings.clusterWide(), binding(denyName, "Deny"))
            val warning = "kubekmp-it: warnme is set"
            val dryRun = WriteOptions(dryRun = true)
            fun warnedOf(collected: WarningsCollected<*>) = collected.warnings.filter { warning in it.text }

            // A policy takes effect once the API server has loaded it: the first dry run that warns.
            val created = eventually {
                val result = collectWarnings {
                    client.writer().create(configMaps.inNamespace(namespace), configMap("""{"warnme":"1"}"""), CreateOptions(dryRun))
                }
                result.takeIf { warnedOf(it).isNotEmpty() }
            }
            assertEquals(299, warnedOf(created).first().code)
            assertTrue(warnedOf(created).single().text.contains(warnName), "the warning names its policy")

            val live = client.writer().create(configMaps.inNamespace(namespace), configMap("""{"a":"1"}"""))
            val edited = obj(
                """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","resourceVersion":"${live.resourceVersion}"},""" +
                    """"data":{"a":"1","warnme":"1"}}""",
            )
            val updated = collectWarnings { client.writer().update(settings, edited, UpdateOptions(dryRun)) }
            assertEquals(1, warnedOf(updated).size)
            val applied = collectWarnings {
                client.writer().serverSideApply(settings, configMap("""{"warnme":"1"}"""), ApplyOptions("pock8s", dryRun = true))
            }
            assertEquals(1, warnedOf(applied).size)
            assertEquals(live.resourceVersion, client.get(settings).resourceVersion, "dry runs store nothing")

            // Deny refuses; the warning of the Warn policy is on the error and in the collector.
            val refused = collectWarnings {
                eventually {
                    try {
                        client.writer().create(
                            configMaps.inNamespace(namespace),
                            configMap("""{"warnme":"1","denyme":"1"}""", name = "denied"),
                            CreateOptions(dryRun),
                        )
                        null
                    } catch (e: KubeException.Api) {
                        e
                    }
                }
            }
            val error = refused.value
            assertEquals(422, error.code)
            assertTrue(denyName in error.status.message.orEmpty())
            assertTrue(error.warnings.any { warning in it.text }, "warnings on the error: ${error.warnings.size}")
            assertTrue(warnedOf(refused).isNotEmpty())
        } finally {
            withContext(NonCancellable) {
                for (name in listOf(warnName, denyName)) runCatching { client.writer().delete(policyBindings.obj(name)) }
                for (name in listOf(warnName, denyName)) runCatching { client.writer().delete(policies.obj(name)) }
            }
        }
    }

    private fun policy(name: String, key: String): KubeObject = obj(
        """{"apiVersion":"admissionregistration.k8s.io/v1","kind":"ValidatingAdmissionPolicy","metadata":{"name":"$name"},
        "spec":{"failurePolicy":"Fail","matchConstraints":{"resourceRules":[{"apiGroups":[""],"apiVersions":["v1"],
        "operations":["CREATE","UPDATE"],"resources":["configmaps"]}]},
        "validations":[{"expression":"!has(object.data) || !('$key' in object.data)","message":"kubekmp-it: $key is set"}]}}""",
    )

    private fun binding(policy: String, action: String): KubeObject = obj(
        """{"apiVersion":"admissionregistration.k8s.io/v1","kind":"ValidatingAdmissionPolicyBinding","metadata":{"name":"$policy"},
        "spec":{"policyName":"$policy","validationActions":["$action"],
        "matchResources":{"namespaceSelector":{"matchLabels":{"kubernetes.io/metadata.name":"$namespace"}}}}}""",
    )

    /**
     * The managedFields reader against objects kubectl made, in the shapes seen on k3s v1.37.3: `kubectl create` records
     * `resources: {}` and `selector: {}`, `kubectl set resources` then owns `resources.limits.cpu`.
     */
    @Test
    fun objectsMadeWithKubectlReadAsTheServerWroteThem() = runBlocking<Unit> {
        assumeTrue("kubectl is not on the PATH", kubectlBinary() != null)
        kubectl("create", "deployment", "web", "--image=$IMAGE", "-n", namespace)
        kubectl("set", "resources", "deployment/web", "--limits=cpu=500m", "-n", namespace)
        kubectl("scale", "deployment/web", "--replicas=2", "-n", namespace)
        kubectl("create", "configmap", "settings", "--from-literal=a=1", "--from-literal=b=2", "-n", namespace)
        val client = admin()

        val live = client.get(web)
        val entries = ManagedFields.of(live)
        assertTrue(entries.none { it.fieldsUnreadable })
        val container = path("spec", "template", "spec", "containers", 0)
        fun held(at: List<PathStep>): Map<String, Owner.Coverage> =
            ManagedFields.owners(entries, at, live).associate { (it.entry.manager ?: "?") to it.coverage }
        assertEquals(mapOf("kubectl-create" to Owner.Coverage.FIELD), held(container + PathStep.Field("image")))
        assertEquals(mapOf("kubectl-set" to Owner.Coverage.FIELD), held(container + path("resources", "limits", "cpu")))
        assertEquals(emptyMap<String, Owner.Coverage>(), held(container + path("resources", "requests", "cpu")))
        assertEquals(mapOf("kubectl-create" to Owner.Coverage.ENCLOSING), held(path("spec", "selector", "matchLabels", "app")))
        val replicas = ManagedFields.owners(entries, path("spec", "replicas"), live).single()
        assertEquals(Owner.Coverage.FIELD, replicas.coverage)
        assertEquals("scale", replicas.entry.subresource)
        assertEquals(listOf("name"), ManagedFields.listKeys(entries, path("spec", "template", "spec", "containers"), live))

        // An editor's update of one key: the key moves to pock8s, the creator keeps the other.
        val read = client.get(settings)
        val edited = obj(
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","resourceVersion":"${read.resourceVersion}",""" +
                """"uid":"${read.uid}"},"data":{"a":"changed","b":"2"}}""",
        )
        val saved = client.writer().update(settings, edited, UpdateOptions(WriteOptions(fieldManager = "pock8s")))
        assertEquals(listOf("pock8s"), owners(saved, "data", "a"))
        assertEquals(listOf("kubectl-create"), owners(saved, "data", "b"))
    }

    private fun kubectlBinary(): File? =
        System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "kubectl") }.firstOrNull { it.canExecute() }

    /** Runs `kubectl` against the test's kubeconfig only: no `KUBECONFIG`, a temporary `HOME` and cache, no kuberc. */
    private fun kubectl(vararg args: String) {
        val home = Files.createTempDirectory("kk-kubectl").toFile()
        try {
            val command =
                listOf(kubectlBinary()!!.path, "--kubeconfig", kubeconfig.canonicalPath, "--cache-dir", File(home, "cache").path) + args
            val process = ProcessBuilder(command).redirectErrorStream(true).apply {
                environment().remove("KUBECONFIG")
                environment()["KUBERC"] = "off"
                environment()["HOME"] = home.path
            }.start()
            val output = process.inputStream.readBytes().decodeToString()
            check(process.waitFor(60, TimeUnit.SECONDS)) { "kubectl ${args.first()} did not finish" }
            check(process.exitValue() == 0) { "kubectl ${args.take(2)} failed: ${output.take(400)}" }
        } finally {
            home.deleteRecursively()
        }
    }

    private suspend fun replicaSet(client: KubeClient, revision: String): KubeObject? =
        client.list(replicaSets.inNamespace(namespace), ListOptions(labelSelector = "app=web")).items
            .firstOrNull { it.annotations["deployment.kubernetes.io/revision"] == revision }

    private fun configMap(data: String, name: String = "settings", labels: String? = null): KubeObject {
        val labelled = labels?.let { ""","labels":$it""" }.orEmpty()
        return obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"$name"$labelled},"data":$data}""")
    }

    private fun deployment(replicas: Int, container: String = "c"): KubeObject = obj(
        """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","labels":{"app":"web"}},
        "spec":{"replicas":$replicas,"selector":{"matchLabels":{"app":"web"}},
        "template":{"metadata":{"labels":{"app":"web"}},"spec":{"containers":[{"name":"$container","image":"$IMAGE"}]}}}}""",
    )

    private fun scale(replicas: Int, name: String = "web"): KubeObject =
        obj("""{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":"$name"},"spec":{"replicas":$replicas}}""")

    private fun managedFields(obj: KubeObject): List<JsonObject> =
        obj.arrayAt("metadata", "managedFields").orEmpty().mapNotNull { it.asObjectOrNull() }

    /** Who owns which key of `data`, read from `metadata.managedFields` the way an app shows "who owns this field". */
    private fun dataOwners(obj: KubeObject): Map<String, Set<String>> = managedFields(obj)
        .filter { it.obj("fieldsV1")?.obj("f:data") != null }
        .associate { entry ->
            entry.string("manager").orEmpty() to
                entry.obj("fieldsV1")!!.obj("f:data")!!.keys.map { it.removePrefix("f:") }.toSet()
        }

    /** The managers that own [field] of [obj] or parts of it, read with [ManagedFields] ("Who owns this field"). */
    private fun owners(obj: KubeObject, vararg field: String): List<String> =
        ManagedFields.owners(obj, field.map { PathStep.Field(it) }).mapNotNull { it.entry.manager }

    private fun path(vararg steps: Any): List<PathStep> = steps.map { if (it is Int) PathStep.Index(it) else PathStep.Field(it as String) }

    private fun obj(json: String): KubeObject = KubeObject.parse(json)

    private suspend fun <T : Any> eventually(block: suspend () -> T?): T = withTimeout(90.seconds) {
        var value = block()
        while (value == null) {
            delay(500)
            value = block()
        }
        value
    }
}
