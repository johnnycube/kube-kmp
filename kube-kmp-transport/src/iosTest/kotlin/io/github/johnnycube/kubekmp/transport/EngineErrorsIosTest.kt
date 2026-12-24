package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TlsProblem
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import platform.Foundation.NSError
import platform.Foundation.NSURLErrorDomain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [EngineErrors] on iOS: which `NSURLError` codes prove nothing of a request left. Compiled on every build; run only on
 * a Mac (`iosSimulatorArm64Test`).
 */
class EngineErrorsIosTest {
    private fun darwin(code: Long) = DarwinHttpRequestException(NSError.errorWithDomain(NSURLErrorDomain, code, null))

    @Test
    fun onlyAConnectionThatCouldNotBeMadeProvesNothingLeft() {
        for (code in listOf(-1003L, -1004L, -1006L)) assertTrue(EngineErrors.neverSent(darwin(code)), "$code")
        // Not connected to the internet: reported for a request under way too when the network goes.
        for (code in listOf(-1009L, -1005L, -1001L, -1200L)) assertFalse(EngineErrors.neverSent(darwin(code)), "$code")
    }

    @Test
    fun notConnectedToTheInternetIsUnreachableForAReadOnly() {
        // A read is told Unreachable; the client tells a write ConnectionLost, since neverSent does not hold.
        assertEquals(TransportFailure.Unreachable, (EngineErrors.classify(darwin(-1009L)) as KubeException.Transport).failure)
        assertFalse(EngineErrors.neverSent(darwin(-1009L)))
    }

    @Test
    fun aRefusedCertificateSaysWhyWhereTheCodeDoes() {
        val reasons = mapOf(
            -1200L to TlsProblem.UNKNOWN,
            -1201L to TlsProblem.CERTIFICATE_EXPIRED,
            -1202L to TlsProblem.UNKNOWN,
            -1203L to TlsProblem.UNTRUSTED_ISSUER,
            -1204L to TlsProblem.CERTIFICATE_NOT_YET_VALID,
        )
        for ((code, reason) in reasons) {
            assertEquals(TransportFailure.Tls(reason), (EngineErrors.classify(darwin(code)) as KubeException.Transport).failure, "$code")
        }
    }
}
