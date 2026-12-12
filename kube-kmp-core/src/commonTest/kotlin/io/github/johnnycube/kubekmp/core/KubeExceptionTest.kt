package io.github.johnnycube.kubekmp.core

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KubeExceptionTest {
    @Test
    fun notSentNamesTheReasonAndTheAttemptOnly() {
        val refused = KubeException.NotSent(NotSentReason.REFUSED, attempt = 2)
        assertEquals("Not sent (refused, attempt 2)", refused.message)
        assertNull(refused.cause)
        val failure = IllegalStateException("ticket gone")
        val failed = KubeException.NotSent(NotSentReason.CHECK_FAILED, attempt = 1, cause = failure)
        assertEquals("Not sent (check_failed, attempt 1)", failed.message)
        assertEquals(failure, failed.cause)
        assertFailsWith<IllegalArgumentException> { KubeException.NotSent(NotSentReason.REFUSED, attempt = 0) }
        assertFailsWith<IllegalArgumentException> {
            KubeException.NotSent(NotSentReason.CHECK_FAILED, attempt = 1, cause = CancellationException("cancelled"))
        }
    }

    @Test
    fun statusCodeComesFromTheStatusLineNotTheBody() {
        val body = """{"kind":"Status","apiVersion":"v1","status":"Failure","code":200,"reason":"Forbidden","message":"nope"}"""
        val error = KubeException.Api.fromResponse(403, body)
        assertEquals(403, error.code)
        assertTrue(error.isForbidden)
        assertEquals("nope", error.status.message)
    }

    @Test
    fun typedDetailsAndCauses() {
        val body = """
            {"kind":"Status","status":"Failure","code":422,"reason":"Invalid","message":"Deployment.apps \"api\" is invalid",
             "details":{"name":"api","group":"apps","kind":"deployments",
               "causes":[{"reason":"FieldValueInvalid","message":"must be >= 0","field":"spec.replicas"}]}}
        """.trimIndent()
        val error = KubeException.Api.fromResponse(422, body)
        assertTrue(error.isInvalid)
        assertEquals("api", error.details?.name)
        assertEquals(StatusCause("FieldValueInvalid", "must be >= 0", "spec.replicas"), error.details?.causes?.single())
    }

    @Test
    fun helpersClassifyCommonAnswers() {
        assertTrue(KubeException.Api.fromResponse(404, null).isNotFound)
        assertTrue(KubeException.Api.fromResponse(410, null).isGone)
        val conflict = KubeException.Api.fromResponse(409, """{"kind":"Status","reason":"Conflict"}""")
        assertTrue(conflict.isConflict)
        assertFalse(conflict.isAlreadyExists)
        val exists = KubeException.Api.fromResponse(409, """{"kind":"Status","reason":"AlreadyExists"}""")
        assertTrue(exists.isAlreadyExists)
        assertFalse(exists.isConflict)
        val timeoutBody = """{"kind":"Status","reason":"ServerTimeout","details":{"retryAfterSeconds":2}}"""
        val timeout = KubeException.Api.fromResponse(500, timeoutBody)
        assertTrue(timeout.isServerTimeout)
        assertTrue(timeout.isRetryable)
        assertEquals(2L, timeout.retryAfterSeconds)
        assertFalse(KubeException.Api.fromResponse(403, null).isRetryable)
        assertTrue(KubeException.Api.fromResponse(400, null).isBadRequest)
    }

    @Test
    fun retryAfterHeaderWinsOverDetails() {
        val body = """{"kind":"Status","reason":"TooManyRequests","details":{"retryAfterSeconds":1}}"""
        val error = KubeException.Api.fromResponse(429, body, retryAfterHeader = " 7 ")
        assertTrue(error.isTooManyRequests)
        assertEquals(7L, error.retryAfterSeconds)
        assertEquals(1L, KubeException.Api.fromResponse(429, body, retryAfterHeader = "Wed, 21 Oct 2026 07:28:00 GMT").retryAfterSeconds)
    }

    @Test
    fun nonStatusBodiesAreNeverCopiedIntoTheMessage() {
        val error = KubeException.Api.fromResponse(502, "<html>proxy secret-token-123</html>")
        assertEquals(502, error.code)
        assertFalse(error.message.orEmpty().contains("secret-token"))
        val json = KubeException.Api.fromResponse(500, """{"kind":"Secret","data":{"token":"c2VjcmV0"}}""")
        assertFalse(json.message.orEmpty().contains("c2VjcmV0"))
        assertNull(json.status.message)
    }

    @Test
    fun serverMessagesAreShortenedAndEscaped() {
        val long = "x".repeat(5000)
        val error = KubeException.Api.fromResponse(400, """{"kind":"Status","message":"$long\nFAKE LOG LINE"}""")
        assertFalse(error.message.orEmpty().contains('\n'))
        assertTrue(error.message.orEmpty().length < 1200)
    }

    @Test
    fun watchErrorsUseTheBodyCode() {
        val gone = KubeException.Api.fromWatchError(KubeStatus(code = 410, reason = "Expired"))
        assertTrue(gone.isGone)
        assertEquals(500, KubeException.Api.fromWatchError(KubeStatus(code = 0)).code)
        assertTrue(KubeException.Api.fromWatchError(KubeStatus(code = 0, reason = "Expired")).isGone)
    }

    @Test
    fun cancellationIsNeverWrapped() {
        assertFailsWith<IllegalArgumentException> {
            KubeException.Transport(TransportFailure.ConnectionLost, cause = CancellationException("stop"))
        }
        assertFailsWith<IllegalArgumentException> {
            KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, cause = CancellationException("stop"))
        }
    }

    @Test
    fun theApiServersRefusalOfTheCredentialsIsToldFromAWebhooks401() {
        val apiServer = KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","apiVersion":"v1","metadata":{},"status":"Failure","message":"Unauthorized","reason":"Unauthorized","code":401}""",
        )
        assertTrue(apiServer.isCredentialRejection)
        val webhook = KubeException.Api.fromResponse(
            401,
            """{"kind":"Status","status":"Failure","message":"admission webhook \"a.example.com\" denied the request: Unauthorized",""" +
                """"reason":"Unauthorized","code":401}""",
        )
        assertTrue(webhook.isUnauthorized)
        assertFalse(webhook.isCredentialRejection)
        // A 401 without a Status (a proxy in front of the server) gets the reason from its code, and no message.
        assertFalse(KubeException.Api.fromResponse(401, "<html>401</html>").isCredentialRejection)
        assertFalse(KubeException.Api(KubeStatus(code = 403, reason = "Unauthorized", message = "Unauthorized")).isCredentialRejection)
    }

    @Test
    fun anUnauthenticatedFailureSaysWhetherTheCredentialsWereRenewed() {
        val answer = KubeException.Api(KubeStatus(code = 401, reason = "Unauthorized", message = "Unauthorized"))
        assertFalse(KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, "Unauthorized", answer).credentialsRenewed)
        val renewed = KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, "Unauthorized", answer, credentialsRenewed = true)
        assertTrue(renewed.credentialsRenewed)
        assertEquals(answer, renewed.cause)
        assertEquals("Unauthenticated (rejected): Unauthorized", renewed.message)
        assertFailsWith<IllegalArgumentException> {
            KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, null, CancellationException("stop"), credentialsRenewed = true)
        }
    }

    @Test
    fun statusReadsExpiredContinueToken() {
        val status = KubeStatus.fromJson(
            KubeJson.parseObject("""{"kind":"Status","code":410,"reason":"Expired","metadata":{"continue":"abc"}}""").element,
        )
        assertEquals("abc", status.continueToken)
    }

    @Test
    fun fingerprintsParseHexAndBase64() {
        val hex = "AB:".repeat(31) + "AB"
        val fromHex = Sha256Fingerprint.parse(hex)
        assertEquals("ab".repeat(32), fromHex.hex)
        val base64 = "q6urq6urq6urq6urq6urq6urq6urq6urq6urq6urq6s="
        assertEquals(fromHex, Sha256Fingerprint.parse("sha256/$base64"))
        assertEquals(fromHex, Sha256Fingerprint.parse("sha256:${"ab".repeat(32)}"))
        assertNull(Sha256Fingerprint.parseOrNull("abc"))
        assertNull(Sha256Fingerprint.parseOrNull("q6ur"))
        assertFailsWith<IllegalArgumentException> { Sha256Fingerprint.parse("zz".repeat(32)) }
    }
}
