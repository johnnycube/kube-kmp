package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The answers of k3s 1.37 for port-forward over WebSocket, measured with a WebSocket client on 8 December 2026. */
class PortForwardFailureReasonTest {
    private fun api(code: Int, message: String) = KubeException.Api(KubeStatus(code = code, status = "Failure", message = message))

    @Test
    fun theServersAnswersAreTyped() {
        // 1.37 without `create`: the message of the second check names no verb.
        assertEquals(PortForwardFailureReason.FORBIDDEN, api(403, "pods \"web\" is forbidden: ").portForwardFailureReason)
        assertEquals(
            PortForwardFailureReason.FORBIDDEN,
            api(403, "pods \"web\" is forbidden: User \"u\" cannot get resource \"pods/portforward\"").portForwardFailureReason,
        )
        assertEquals(PortForwardFailureReason.POD_NOT_FOUND, api(404, "pods \"nope\" not found").portForwardFailureReason)
        assertEquals(PortForwardFailureReason.POD_NOT_RUNNING, api(400, "pod gated does not have a host assigned").portForwardFailureReason)
        assertEquals(PortForwardFailureReason.POD_NOT_RUNNING, api(500, "pod not found (\"ended_shop\")").portForwardFailureReason)
        assertEquals(
            PortForwardFailureReason.PORT_NOT_LISTENING,
            PortForwardFraming.failure(
                "error forwarding port 81 to pod abc, uid : failed to connect to localhost:81 inside namespace \"abc\", " +
                    "IPv4: dial tcp4 127.0.0.1:81: connect: connection refused ",
            ).portForwardFailureReason,
        )
        // CRI-O runs socat.
        assertEquals(
            PortForwardFailureReason.PORT_NOT_LISTENING,
            PortForwardFraming.failure(
                "error forwarding port 81 to pod abc, uid : exit status 1: " +
                    "socat[1] E connect(5, AF=2 127.0.0.1:81, 16): Connection refused",
            ).portForwardFailureReason,
        )
    }

    @Test
    fun transportFailures() {
        assertEquals(
            PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED,
            KubeException.Transport(TransportFailure.Protocol("none")).portForwardFailureReason,
        )
        assertEquals(
            PortForwardFailureReason.CONNECTION_LOST,
            KubeException.Transport(TransportFailure.ConnectionLost).portForwardFailureReason,
        )
        assertNull(KubeException.Transport(TransportFailure.Unreachable).portForwardFailureReason)
        assertNull(KubeException.Unauthenticated(UnauthenticatedReason.REJECTED).portForwardFailureReason)
    }

    @Test
    fun otherAnswersAreNotGuessed() {
        assertNull(api(500, "something broke").portForwardFailureReason)
        assertNull(api(400, "connection refused").portForwardFailureReason, "only on the error channel")
        assertNull(api(500, "container not found (\"main\")").portForwardFailureReason)
    }
}
