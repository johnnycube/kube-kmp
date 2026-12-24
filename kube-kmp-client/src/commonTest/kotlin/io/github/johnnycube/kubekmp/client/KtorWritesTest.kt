package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.MockApi.Companion.BASE
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.StatusCauseReasons
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
private val nodes = ResourceRef(GroupVersionResource("", "v1", "nodes"), namespaced = false)

private const val DEPLOYMENT =
    """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":3}}"""
private const val SCALE =
    """{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":"web","namespace":"shop"},"spec":{"replicas":3}}"""

/** Server-side apply, dry run, delete options and write errors of [KtorKubeClient] on the wire, against a scripted MockEngine. */
class KtorWritesTest {
    private val web = deployments.obj("web", "shop")

    @Test
    fun applySendsJsonAsApplyPatchWithFieldManagerForceAndDryRun() = runTest {
        val api = MockApi(this).json(DEPLOYMENT, 201).json(DEPLOYMENT).json(DEPLOYMENT)
        val client = api.client(MockApi.fastConfig(defaultFieldManager = "default-manager"))
        val configuration = KubeObject.parse(DEPLOYMENT)
        val applied = client.writer().serverSideApply(web, configuration, ApplyOptions("pock8s"))
        assertEquals("web", applied.name)
        client.writer().serverSideApply(
            web,
            configuration,
            ApplyOptions("pock8s", force = true, dryRun = true, fieldValidation = FieldValidation.STRICT),
        )
        client.writer().patch(web, Patch.Apply("kind: Deployment\n", "pock8s"), PatchOptions(WriteOptions(dryRun = true)))
        val (plain, forcedDryRun, yaml) = api.seen
        assertEquals("PATCH", plain.method)
        assertEquals("$BASE/apis/apps/v1/namespaces/shop/deployments/web", plain.path)
        assertEquals("fieldManager=pock8s", plain.query)
        assertTrue(plain.contentType.orEmpty().startsWith("application/apply-patch+yaml"), plain.contentType)
        // JSON is YAML: the body is the configuration's own tree, byte for byte.
        assertEquals(configuration.raw.toString(), plain.body)
        assertEquals("dryRun=All&fieldManager=pock8s&fieldValidation=Strict&force=true", forcedDryRun.query)
        assertEquals("dryRun=All&fieldManager=pock8s", yaml.query)
        assertEquals("kind: Deployment\n", yaml.body)
    }

    @Test
    fun applyReachesTheStatusAndScaleSubresources() = runTest {
        val api = MockApi(this).json(SCALE).json(DEPLOYMENT)
        val client = api.client()
        val scale = client.writer().serverSideApply(web.subresource("scale"), KubeObject.parse(SCALE), ApplyOptions("hpa", force = true))
        assertEquals("Scale", scale.kind)
        assertEquals(3L, scale.long("spec", "replicas"))
        client.writer().serverSideApply(web.subresource("status"), KubeObject.parse(DEPLOYMENT), ApplyOptions("status-writer"))
        assertEquals(
            "$BASE/apis/apps/v1/namespaces/shop/deployments/web/scale?fieldManager=hpa&force=true",
            api.seen[0].toString().substringAfter(' '),
        )
        assertEquals("$BASE/apis/apps/v1/namespaces/shop/deployments/web/status", api.seen[1].path)
        assertEquals(SCALE, api.seen[0].body)
    }

    @Test
    fun anApplyConfigurationNeverCarriesManagedFields() {
        val live = KubeObject.parse(
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"c","resourceVersion":"7",""" +
                """"managedFields":[{"manager":"kubectl","operation":"Update","fieldsV1":{"f:data":{"f:a":{}}}}]},"data":{"a":"1"}}""",
        )
        val patch = Patch.Apply.of(live, "pock8s", force = true)
        assertEquals(
            """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"c","resourceVersion":"7"},"data":{"a":"1"}}""",
            patch.body,
        )
        assertEquals("pock8s", patch.fieldManager)
        assertTrue(patch.force)
        val bare = KubeObject.parse("""{"kind":"ConfigMap"}""")
        assertEquals(bare.raw.toString(), Patch.Apply.of(bare, "pock8s").body)
    }

    @Test
    fun anAnswerPastTheJsonLimitsFailsSoThatNoPartOfAnObjectIsEverWrittenBack() = runTest {
        val api = MockApi(this).json(DEPLOYMENT).json("""{"kind":"DeploymentList","items":[$DEPLOYMENT]}""")
        val small = KubeClientConfig(TransportConfig(limits = TransportLimits(json = JsonLimits(maxElements = 5))))
        val client = api.client(small)
        assertFailsWith<KubeException.Decode> { client.get(web) }
        assertFailsWith<KubeException.Decode> { client.list(deployments.inNamespace("shop")) }
        assertEquals(2, api.seen.size)
    }

    /** Why KubeWriter calls a `Decode` "unknown": the login page of a proxy in front of the cluster is one too. */
    @Test
    fun aLoginPageAnsweredWithSuccessIsADecodeFailureAndTheWriteIsNotSentAgain() = runTest {
        val api = MockApi(this).json("<html>Log in</html>", 200, "Content-Type" to "text/html")
        val error = assertFailsWith<KubeException.Decode> { api.client().writer().patch(web, Patch.Merge("{}")) }
        assertFalse(error.overLimit)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun aPatchDoesNotPrintItsBody() {
        // Patches of Secrets end up in logs and crash reports through toString.
        val secret = """{"data":{"password":"aHVudGVyMg=="}}"""
        val patches = listOf(
            Patch.Json("""[{"op":"add","path":"/data/password","value":"aHVudGVyMg=="}]"""),
            Patch.Merge(secret),
            Patch.StrategicMerge(secret),
            Patch.Apply(secret, "pock8s", force = true),
        )
        for (patch in patches) {
            assertFalse("aHVudGVyMg" in patch.toString(), patch.toString())
            assertFalse("password" in patch.toString(), patch.toString())
        }
        assertEquals("Patch.Merge(body=${secret.length} chars)", Patch.Merge(secret).toString())
        assertEquals("Patch.Apply(body=${secret.length} chars, fieldManager=pock8s, force=true)", patches.last().toString())
        // Equality still compares the body.
        assertEquals(Patch.Merge(secret), Patch.Merge(secret))
        assertFalse(Patch.Merge(secret) == Patch.Merge("{}"))
    }

    @Test
    fun fieldManagersAreCheckedBeforeAnyRequest() {
        // What a 1.37 server refused when asked: nothing, more than 128 bytes of UTF-8, and characters that are neither
        // letters, marks, numbers, punctuation, symbols nor the plain space. Spaces alone the server takes; not this client.
        val refused = listOf(
            "",
            " ",
            "m".repeat(129),
            "\u00e9".repeat(65),
            "line\nbreak",
            "a\tb",
            "a\u00a0b",
            "a\u0085b",
            "a\u00adb",
            "a\u200bb",
            "a\u2028b",
            "lone\ud83d",
        )
        for (name in refused) {
            assertFailsWith<IllegalArgumentException>(name) { ApplyOptions(name) }
            assertFailsWith<IllegalArgumentException>(name) { Patch.Apply("{}", name) }
            assertFailsWith<IllegalArgumentException>(name) { WriteOptions(fieldManager = name) }
        }
        val accepted = listOf("m".repeat(128), "\u00e9".repeat(64), "my agent", "e\u0301", "\ud83d\ude80", "kubectl-client-side-apply")
        for (name in accepted) {
            assertEquals(name, ApplyOptions(name).fieldManager)
            assertEquals(name, Patch.Apply("{}", name).fieldManager)
            assertEquals(name, WriteOptions(fieldManager = name).fieldManager)
        }
    }

    @Test
    fun anApplyConflictArrivesAsFieldsAndOwnersAndIsNotRetried() = runTest {
        val body = """
            {"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",
             "message":"Apply failed with 2 conflicts: conflicts with \"kubectl\" using apps/v1:\n- .spec.replicas\nconflicts with \"hpa\" with subresource \"scale\":\n- .spec.replicas",
             "reason":"Conflict",
             "details":{"causes":[
               {"reason":"FieldManagerConflict","message":"conflict with \"kubectl\" using apps/v1","field":".spec.replicas"},
               {"reason":"FieldManagerConflict","message":"conflict with \"hpa\" with subresource \"scale\"","field":".spec.replicas"}]},
             "code":409}
        """.trimIndent()
        val api = MockApi(this).json(body, 409).json(DEPLOYMENT)
        val client = api.client()
        val error =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, KubeObject.parse(DEPLOYMENT), ApplyOptions("pock8s"))
            }
        assertTrue(error.isFieldManagerConflict)
        assertTrue(error.isConflict)
        assertEquals(
            listOf(
                FieldManagerConflict(
                    ".spec.replicas",
                    "kubectl",
                    apiVersion = "apps/v1",
                    message = "conflict with \"kubectl\" using apps/v1",
                ),
                FieldManagerConflict(
                    ".spec.replicas",
                    "hpa",
                    subresource = "scale",
                    message = "conflict with \"hpa\" with subresource \"scale\"",
                ),
            ),
            error.fieldManagerConflicts,
        )
        assertEquals(1, api.seen.size)
        // The way out the conflict view offers: the same configuration with force.
        client.writer().serverSideApply(web, KubeObject.parse(DEPLOYMENT), ApplyOptions("pock8s", force = true))
        assertEquals("fieldManager=pock8s&force=true", api.seen[1].query)
    }

    @Test
    fun anInvalidObjectArrivesWithItsFieldCauses() = runTest {
        val body = """
            {"kind":"Status","status":"Failure","reason":"Invalid","code":422,
             "message":"Deployment.apps \"web\" is invalid: spec.replicas: Invalid value: -1: must be greater than or equal to 0",
             "details":{"name":"web","group":"apps","kind":"Deployment","causes":[
               {"reason":"FieldValueInvalid","message":"Invalid value: -1: must be greater than or equal to 0","field":"spec.replicas"}]}}
        """.trimIndent()
        val api = MockApi(this).json(body, 422)
        val error = assertFailsWith<KubeException.Api> {
            api.client().writer().serverSideApply(web, KubeObject.parse(DEPLOYMENT), ApplyOptions("pock8s", dryRun = true))
        }
        assertTrue(error.isInvalid)
        assertFalse(error.isApplySchemaError)
        val cause = error.causes.single()
        assertEquals(StatusCauseReasons.FIELD_VALUE_INVALID, cause.reason)
        assertEquals("spec.replicas", cause.field)
        assertEquals("All", api.seen.single().url.parameters["dryRun"])
    }

    @Test
    fun aConfigurationThatDoesNotFitTheSchemaIsToldApartFromAServerFailure() = runTest {
        val message = "failed to create typed patch object (shop/web; apps/v1, Kind=Deployment): .spec.bogus: field not declared in schema"
        val api = MockApi(this)
            .json("""{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"$message","code":500}""", 500)
            .json("""{"kind":"Status","status":"Failure","message":"etcdserver: request timed out","code":500}""", 500)
        val client = api.client()
        val schema =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, KubeObject.parse(DEPLOYMENT), ApplyOptions("pock8s"))
            }
        assertTrue(schema.isApplySchemaError)
        assertEquals(500, schema.code)
        assertNull(schema.status.reason)
        assertEquals(message, schema.status.message)
        val other =
            assertFailsWith<KubeException.Api> {
                client.writer().serverSideApply(web, KubeObject.parse(DEPLOYMENT), ApplyOptions("pock8s"))
            }
        assertFalse(other.isApplySchemaError)
        // A PATCH is never repeated after the server answered: one request per call.
        assertEquals(2, api.seen.size)
    }

    @Test
    fun aStaleResourceVersionIsAConflictWithoutFieldManagers() = runTest {
        val body = """
            {"kind":"Status","status":"Failure","reason":"Conflict","code":409,
             "message":"Operation cannot be fulfilled on deployments.apps \"web\": the object has been modified; please apply your changes to the latest version and try again",
             "details":{"name":"web","group":"apps","kind":"deployments"}}
        """.trimIndent()
        val api = MockApi(this).json(body, 409)
        val error = assertFailsWith<KubeException.Api> { api.client().writer().update(web, KubeObject.parse(DEPLOYMENT)) }
        assertTrue(error.isConflict)
        assertFalse(error.isFieldManagerConflict)
        assertTrue(error.causes.isEmpty())
        assertEquals("PUT", api.seen.single().method)
    }

    @Test
    fun dryRunGoesOutOnEveryWriteVerb() = runTest {
        val api = MockApi(this)
            .json(pod("a"), 201)
            .json(pod("a"))
            .json(pod("a"))
            .json(pod("a"))
            .json("""{"kind":"Status","apiVersion":"v1","status":"Success","details":{"name":"a","kind":"pods","uid":"uid-a"}}""")
            .json(podList("9", null, "a", "b"))
        val client = api.client()
        val dry = WriteOptions(dryRun = true, fieldValidation = FieldValidation.STRICT)
        val target = pods.obj("a", "shop")
        client.writer().create(pods.inNamespace("shop"), KubeObject.parse(pod("a")), CreateOptions(dry))
        client.writer().update(target, KubeObject.parse(pod("a")), UpdateOptions(dry))
        client.writer().patch(target, Patch.StrategicMerge("""{"metadata":{"labels":{"x":"y"}}}"""), PatchOptions(dry))
        client.writer().patch(target, Patch.Json("""[{"op":"remove","path":"/metadata/labels/x"}]"""), PatchOptions(dry))
        val deleted = client.writer().delete(target, DeleteOptions(dryRun = true))
        val wouldGo = client.writer().deleteCollection(
            pods.inNamespace("shop"),
            ListOptions(labelSelector = "tmp=1", limit = null),
            DeleteOptions(dryRun = true),
        )
        for (write in api.seen.take(4)) {
            assertEquals("dryRun=All&fieldValidation=Strict", write.query, write.toString())
        }
        assertEquals(listOf("POST", "PUT", "PATCH", "PATCH", "DELETE", "DELETE"), api.seen.map { it.method })
        assertTrue(api.seen[2].contentType.orEmpty().startsWith("application/strategic-merge-patch+json"))
        assertTrue(api.seen[3].contentType.orEmpty().startsWith("application/json-patch+json"))
        // A delete carries its options in the body. Dry run goes into the query as well, so that an engine or a
        // proxy that drops the body of a DELETE cannot turn a preview into a delete.
        assertEquals("""{"kind":"DeleteOptions","apiVersion":"v1","propagationPolicy":"Background","dryRun":["All"]}""", api.seen[4].body)
        assertEquals("dryRun=All", api.seen[4].query)
        assertEquals("uid-a", assertIs<DeleteResult.Deleted>(deleted).status.details?.uid)
        assertEquals("""{"kind":"DeleteOptions","apiVersion":"v1","propagationPolicy":"Background","dryRun":["All"]}""", api.seen[5].body)
        assertEquals("labelSelector=tmp%3D1&dryRun=All", api.seen[5].query)
        assertEquals(listOf("a", "b"), assertIs<DeleteCollectionResult.Objects>(wouldGo).items.map { it.name })
    }

    @Test
    fun aDeleteCollectionNeverAsksForAPage() = runTest {
        // With limit or continue the server deletes one page and answers with a continue token: a bulk delete that
        // silently stops after 500 objects.
        val api = MockApi(this).json(podList("9", null)).json(podList("9", null)).json(podList("9", null))
        val client = api.client()
        client.writer().deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "tmp=1"))
        client.writer().deleteCollection(
            pods.inNamespace("shop"),
            ListOptions(fieldSelector = "status.phase=Failed", limit = 5, continueToken = "next"),
        )
        client.writer().deleteCollection(
            pods.inNamespace("shop"),
            ListOptions(resourceVersion = "7", timeoutSeconds = 30),
            everything = true,
        )
        assertEquals(
            listOf("labelSelector=tmp%3D1", "fieldSelector=status.phase%3DFailed", "resourceVersion=7&timeoutSeconds=30"),
            api.seen.map { it.query },
        )
        assertEquals(emptyList(), api.seen.map { it.query }.filter { "limit" in it || "continue" in it })
    }

    @Test
    fun aRealDeleteNamesNoDryRun() = runTest {
        val api = MockApi(this).json("""{"kind":"Status","status":"Success"}""").json(podList("9", null))
        val client = api.client()
        client.writer().delete(pods.obj("a", "shop"))
        client.writer().deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "tmp=1"))
        assertEquals(listOf("", "labelSelector=tmp%3D1"), api.seen.map { it.query })
        assertEquals(listOf(false, false), api.seen.map { "dryRun" in it.body.orEmpty() })
    }

    @Test
    fun theLoginPageOfAProxyIsToldFromAConfirmedDelete() = runTest {
        // What the KDoc of KubeWriter, Deleted and Unlisted says: no failure, and nothing that confirms the delete.
        val page = "<!DOCTYPE html><html><body>Log in</body></html>"
        val status = """{"kind":"Status","status":"Success","details":{"name":"a","kind":"pods","uid":"uid-a"}}"""
        val api = MockApi(this).json(page).json(page).json(page).json(status).json(status)
        val writer = api.client().writer()
        val selected = ListOptions(labelSelector = "tmp=1")
        assertNull(assertIs<DeleteResult.Deleted>(writer.delete(pods.obj("a", "shop"))).status.details)
        assertNull(assertIs<DeleteCollectionResult.Unlisted>(writer.deleteCollection(pods.inNamespace("shop"), selected)).status)
        // The other writes return an object, so for them the page is a failure.
        assertFailsWith<KubeException.Decode> { writer.patch(pods.obj("a", "shop"), Patch.Merge("{}")) }
        assertEquals("uid-a", assertIs<DeleteResult.Deleted>(writer.delete(pods.obj("a", "shop"))).status.details?.uid)
        assertNotNull(assertIs<DeleteCollectionResult.Unlisted>(writer.deleteCollection(pods.inNamespace("shop"), selected)).status)
    }

    @Test
    fun deleteOptionsGoOutAsTheBody() = runTest {
        val api = MockApi(this)
            .json(
                """{"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"web","deletionTimestamp":"2026-12-07T08:52:05Z","finalizers":["foregroundDeletion"]}}""",
            )
            .json("""{"kind":"Status","status":"Success"}""")
        val client = api.client()
        val options = DeleteOptions(
            gracePeriodSeconds = 30,
            propagationPolicy = PropagationPolicy.FOREGROUND,
            preconditions = Preconditions(uid = "u-1", resourceVersion = "7"),
        )
        val pending = assertIs<DeleteResult.Object>(client.writer().delete(web, options))
        assertEquals(listOf("foregroundDeletion"), pending.obj.finalizers)
        assertTrue(pending.stillExists)
        val gone = client.writer().deleteCollection(
            configMaps.inNamespace("shop"),
            ListOptions(),
            DeleteOptions(gracePeriodSeconds = 0, propagationPolicy = PropagationPolicy.ORPHAN),
            everything = true,
        )
        assertEquals("Success", assertIs<DeleteCollectionResult.Unlisted>(gone).status?.status)
        val (one, many) = api.seen
        assertEquals("DELETE", one.method)
        assertEquals("$BASE/apis/apps/v1/namespaces/shop/deployments/web", one.path)
        assertTrue(one.contentType.orEmpty().startsWith("application/json"), one.contentType)
        assertEquals(
            """{"kind":"DeleteOptions","apiVersion":"v1","gracePeriodSeconds":30,"propagationPolicy":"Foreground",""" +
                """"preconditions":{"uid":"u-1","resourceVersion":"7"}}""",
            one.body,
        )
        assertEquals("""{"kind":"DeleteOptions","apiVersion":"v1","gracePeriodSeconds":0,"propagationPolicy":"Orphan"}""", many.body)
        assertEquals("$BASE/api/v1/namespaces/shop/configmaps", many.path)
    }

    @Test
    fun aDeleteTakesTheDependentsWithItUnlessTheServersDefaultIsAskedFor() = runTest {
        val api = MockApi(this)
        repeat(2) { api.json("""{"kind":"Status","status":"Success"}""") }
        val writer = api.client().writer()
        writer.delete(web)
        writer.delete(web, DeleteOptions(propagationPolicy = null))
        assertEquals(
            listOf(
                """{"kind":"DeleteOptions","apiVersion":"v1","propagationPolicy":"Background"}""",
                """{"kind":"DeleteOptions","apiVersion":"v1"}""",
            ),
            api.seen.map { it.body },
        )
    }

    @Test
    fun theStandardActionsAreThePlainVerbs() = runTest {
        // What each action of an admin app sends; the answers do not matter here.
        val api = MockApi(this)
        repeat(6) { api.json(DEPLOYMENT) }
        val client = api.client(MockApi.fastConfig(defaultFieldManager = "pock8s"))
        client.writer().patch(web.subresource("scale"), Patch.Merge("""{"spec":{"replicas":5}}"""))
        client.writer().patch(
            web,
            Patch.StrategicMerge(
                """{"spec":{"template":{"metadata":{"annotations":{"kubectl.kubernetes.io/restartedAt":"2026-12-07T10:00:00Z"}}}}}""",
            ),
        )
        client.writer().patch(web, Patch.Merge("""{"spec":{"paused":true}}"""))
        client.writer().patch(web, Patch.Json("""[{"op":"replace","path":"/spec/template","value":{}}]"""))
        client.writer().patch(nodes.obj("node-1"), Patch.StrategicMerge("""{"spec":{"unschedulable":true}}"""))
        client.writer().create(
            ResourceRef(GroupVersionResource("batch", "v1", "jobs"), namespaced = true).inNamespace("shop"),
            KubeObject.parse(DEPLOYMENT),
        )
        assertEquals(
            listOf(
                "PATCH $BASE/apis/apps/v1/namespaces/shop/deployments/web/scale?fieldManager=pock8s",
                "PATCH $BASE/apis/apps/v1/namespaces/shop/deployments/web?fieldManager=pock8s",
                "PATCH $BASE/apis/apps/v1/namespaces/shop/deployments/web?fieldManager=pock8s",
                "PATCH $BASE/apis/apps/v1/namespaces/shop/deployments/web?fieldManager=pock8s",
                "PATCH $BASE/api/v1/nodes/node-1?fieldManager=pock8s",
                "POST $BASE/apis/batch/v1/namespaces/shop/jobs?fieldManager=pock8s",
            ),
            api.seen.map { it.toString() },
        )
    }
}
