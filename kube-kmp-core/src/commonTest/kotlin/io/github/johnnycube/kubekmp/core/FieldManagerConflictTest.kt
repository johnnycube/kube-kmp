package io.github.johnnycube.kubekmp.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Conflicts as data. The bodies are answers of a Kubernetes 1.37 API server, shortened only in whitespace. */
class FieldManagerConflictTest {
    @Test
    fun anApplyConflictListsEachFieldWithItsOwner() {
        val body = """
            {"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",
             "message":"Apply failed with 2 conflicts: conflicts with \"alice\":\n- .spec.replicas\n- .spec.template.spec.containers[name=\"c\"].image",
             "reason":"Conflict",
             "details":{"causes":[
               {"reason":"FieldManagerConflict","message":"conflict with \"alice\"","field":".spec.replicas"},
               {"reason":"FieldManagerConflict","message":"conflict with \"alice\"","field":".spec.template.spec.containers[name=\"c\"].image"}]},
             "code":409}
        """.trimIndent()
        val error = KubeException.Api.fromResponse(409, body)
        assertTrue(error.isConflict)
        assertTrue(error.isFieldManagerConflict)
        assertFalse(error.isAlreadyExists)
        assertEquals(2, error.causes.size)
        val (replicas, image) = error.fieldManagerConflicts
        assertEquals(FieldManagerConflict(".spec.replicas", "alice", message = "conflict with \"alice\""), replicas)
        assertEquals(".spec.template.spec.containers[name=\"c\"].image", image.field)
        assertEquals("alice", image.manager)
        assertNull(image.apiVersion)
        assertNull(image.subresource)
    }

    @Test
    fun anOwnerThatUpdatedThroughASubresourceIsNamedWithBoth() {
        val body = """
            {"kind":"Status","status":"Failure","reason":"Conflict","code":409,
             "message":"Apply failed with 1 conflict: conflict with \"scaler\" with subresource \"scale\" using apps/v1: .spec.replicas",
             "details":{"causes":[{"reason":"FieldManagerConflict",
               "message":"conflict with \"scaler\" with subresource \"scale\" using apps/v1","field":".spec.replicas"}]}}
        """.trimIndent()
        val conflict = KubeException.Api.fromResponse(409, body).fieldManagerConflicts.single()
        assertEquals("scaler", conflict.manager)
        assertEquals("scale", conflict.subresource)
        assertEquals("apps/v1", conflict.apiVersion)
        assertNull(conflict.time)
    }

    @Test
    fun theTimeOfAnUpdateIsReadWhenTheServerNamesIt() {
        val cause =
            StatusCause("FieldManagerConflict", "conflict with \"kubectl-client-side-apply\" using v1 at 2026-12-07T08:00:00Z", ".data.a")
        val conflict = FieldManagerConflictCauses.read(cause)
        assertEquals("kubectl-client-side-apply", conflict?.manager)
        assertEquals("v1", conflict?.apiVersion)
        assertEquals("2026-12-07T08:00:00Z", conflict?.time)
    }

    @Test
    fun managerNamesAreUnquotedTheWayTheServerQuotedThem() {
        // The server accepts any printable name and writes it with Go's %q.
        val body = """
            {"kind":"Status","reason":"Conflict","code":409,"details":{"causes":[
              {"reason":"FieldManagerConflict","message":"conflict with \"second\"","field":".data.a"},
              {"reason":"FieldManagerConflict","message":"conflict with \"we\\\"ird \\\\mgr\"","field":".data.a"}]}}
        """.trimIndent()
        val conflicts = KubeException.Api.fromResponse(409, body).fieldManagerConflicts
        assertEquals(listOf("second", "we\"ird \\mgr"), conflicts.map { it.manager })
        assertEquals(listOf(".data.a", ".data.a"), conflicts.map { it.field })
        assertEquals("grüße \u00e9 \uD83D\uDE80", read("conflict with \"gr\\u00fc\\u00dfe \\xe9 \\U0001f680\"")?.manager)
    }

    @Test
    fun anUnknownWordingKeepsTheFieldAndTheMessage() {
        for (message in listOf(
            "owned by somebody else",
            "conflict with alice",
            "conflict with \"unterminated",
            "conflict with \"bad \\u12\"",
        )) {
            val conflict = read(message)
            assertEquals(".spec.replicas", conflict?.field)
            assertNull(conflict?.manager, message)
            assertEquals(message, conflict?.message)
        }
        assertEquals(FieldManagerConflict(), FieldManagerConflictCauses.read(StatusCause("FieldManagerConflict")))
        assertNull(FieldManagerConflictCauses.read(StatusCause("FieldManagerConflict"))?.field)
        assertNull(FieldManagerConflictCauses.read(StatusCause("FieldValueInvalid", "conflict with \"alice\"", "spec.replicas")))
    }

    @Test
    fun aConflictBecomesTheCauseTheServerSendsAndBack() {
        val plain = FieldManagerConflict(".data.a", "alice")
        assertEquals(StatusCause("FieldManagerConflict", "conflict with \"alice\"", ".data.a"), FieldManagerConflictCauses.write(plain))
        val update = FieldManagerConflict(".spec.replicas", "we\"ird \\mgr", subresource = "scale", apiVersion = "apps/v1")
        assertEquals(
            "conflict with \"we\\\"ird \\\\mgr\" with subresource \"scale\" using apps/v1",
            FieldManagerConflictCauses.write(update).message,
        )
        assertEquals(
            FieldManagerConflict(
                ".spec.replicas",
                "we\"ird \\mgr",
                subresource = "scale",
                apiVersion = "apps/v1",
                message = FieldManagerConflictCauses.write(update).message,
            ),
            FieldManagerConflictCauses.read(FieldManagerConflictCauses.write(update)),
        )
    }

    @Test
    fun aStaleResourceVersionIsAConflictWithoutFieldManagers() {
        val body = """
            {"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",
             "message":"Operation cannot be fulfilled on deployments.apps \"web\": the object has been modified; please apply your changes to the latest version and try again",
             "reason":"Conflict","details":{"name":"web","group":"apps","kind":"deployments"},"code":409}
        """.trimIndent()
        val error = KubeException.Api.fromResponse(409, body)
        assertTrue(error.isConflict)
        assertFalse(error.isFieldManagerConflict)
        assertTrue(error.fieldManagerConflicts.isEmpty())
        assertTrue(error.causes.isEmpty())
        assertEquals("web", error.details?.name)
        assertEquals("apps", error.details?.group)
    }

    @Test
    fun conflictCausesCountOnlyOnA409() {
        val body = """{"kind":"Status","reason":"Invalid","details":{"causes":[""" +
            """{"reason":"FieldManagerConflict","message":"conflict with \"a\"","field":".x"}]}}"""
        assertFalse(KubeException.Api.fromResponse(422, body).isFieldManagerConflict)
        val exists = KubeException.Api.fromResponse(409, """{"kind":"Status","reason":"AlreadyExists"}""")
        assertFalse(exists.isFieldManagerConflict)
        assertFalse(exists.isConflict)
    }

    @Test
    fun anInvalidObjectListsItsFields() {
        val body = """
            {"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure",
             "message":"Deployment.apps \"web\" is invalid: [spec.replicas: Invalid value: -1: must be greater than or equal to 0, spec.template.spec.containers[0].name: Invalid value: \"Bad_Name\": a lowercase RFC 1123 label]",
             "reason":"Invalid",
             "details":{"name":"web","group":"apps","kind":"Deployment","causes":[
               {"reason":"FieldValueInvalid","message":"Invalid value: -1: must be greater than or equal to 0","field":"spec.replicas"},
               {"reason":"FieldValueInvalid","message":"Invalid value: \"Bad_Name\": a lowercase RFC 1123 label","field":"spec.template.spec.containers[0].name"}]},
             "code":422}
        """.trimIndent()
        val error = KubeException.Api.fromResponse(422, body)
        assertTrue(error.isInvalid)
        assertFalse(error.isConflict)
        assertEquals(listOf("spec.replicas", "spec.template.spec.containers[0].name"), error.causes.map { it.field })
        assertTrue(error.causes.all { it.reason == StatusCauseReasons.FIELD_VALUE_INVALID })
        assertEquals("Deployment", error.details?.kind)
    }

    @Test
    fun refusedRequestOptionsAreInvalidToo() {
        val body = """
            {"kind":"Status","status":"Failure","reason":"Invalid","code":422,
             "message":"PatchOptions.meta.k8s.io \"\" is invalid: fieldManager: Required value: is required for apply patch",
             "details":{"group":"meta.k8s.io","kind":"PatchOptions","causes":[
               {"reason":"FieldValueRequired","message":"Required value: is required for apply patch","field":"fieldManager"}]}}
        """.trimIndent()
        val error = KubeException.Api.fromResponse(422, body)
        assertTrue(error.isInvalid)
        assertEquals("PatchOptions", error.details?.kind)
        assertEquals(
            StatusCause(StatusCauseReasons.FIELD_VALUE_REQUIRED, "Required value: is required for apply patch", "fieldManager"),
            error.causes.single(),
        )
    }

    @Test
    fun aConfigurationThatDoesNotFitTheSchemaIsNotRetryable() {
        val message = "failed to create typed patch object (shop/web; apps/v1, Kind=Deployment): .spec.bogus: field not declared in schema"
        val schema = KubeException.Api.fromResponse(500, """{"kind":"Status","status":"Failure","message":"$message","code":500}""")
        assertTrue(schema.isApplySchemaError)
        assertFalse(schema.isRetryable)
        val failure = KubeException.Api.fromResponse(
            500,
            """{"kind":"Status","status":"Failure","message":"etcdserver: request timed out"}""",
        )
        assertFalse(failure.isApplySchemaError)
        assertTrue(failure.isRetryable)
        // The wording decides, also should a server one day answer with the code such an error deserves.
        assertTrue(KubeException.Api.fromResponse(422, """{"kind":"Status","reason":"Invalid","message":"$message"}""").isApplySchemaError)
        assertFalse(KubeException.Api.fromResponse(404, """{"kind":"Status","message":"$message"}""").isApplySchemaError)
        assertFalse(KubeException.Api.fromResponse(500, null).isApplySchemaError)
        assertTrue(KubeException.Api.fromResponse(503, null).isRetryable)
    }

    @Test
    fun theTwoKindsOfConflictAreToldApart() {
        val stale = KubeException.Api.fromResponse(
            409,
            """{"kind":"Status","reason":"Conflict","message":"Operation cannot be fulfilled on configmaps \"c\": the object has been modified"}""",
        )
        assertTrue(stale.isConflict)
        assertTrue(stale.isStaleConflict)
        assertFalse(stale.isFieldManagerConflict)
        val precondition = KubeException.Api.fromResponse(
            409,
            """{"kind":"Status","reason":"Conflict","message":"Precondition failed: UID in precondition: u-1, UID in object meta: u-2"}""",
        )
        assertTrue(precondition.isStaleConflict)
        val owned = KubeException.Api.fromResponse(
            409,
            """{"kind":"Status","reason":"Conflict","details":{"causes":[""" +
                """{"reason":"FieldManagerConflict","message":"conflict with \"alice\"","field":".data.a"}]}}""",
        )
        assertTrue(owned.isConflict)
        assertTrue(owned.isFieldManagerConflict)
        assertFalse(owned.isStaleConflict)
        val exists = KubeException.Api.fromResponse(409, """{"kind":"Status","reason":"AlreadyExists"}""")
        assertFalse(exists.isStaleConflict)
        assertFalse(KubeException.Api.fromResponse(422, """{"kind":"Status","reason":"Invalid"}""").isStaleConflict)
    }

    private fun read(message: String): FieldManagerConflict? =
        FieldManagerConflictCauses.read(StatusCause(StatusCauseReasons.FIELD_MANAGER_CONFLICT, message, ".spec.replicas"))
}
