package io.github.johnnycube.kubekmp.stream

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The server's own wording, as observed on Kubernetes 1.37 (k3s with containerd and runc) unless noted. */
class ExecFailureReasonTest {
    private fun api(code: Int, message: String?) = KubeException.Api(KubeStatus(code = code, status = "Failure", message = message))

    @Test
    fun answersBeforeTheUpgrade() {
        val forbidden = api(
            403,
            "pods \"web\" is forbidden: User \"system:serviceaccount:shop:reader\" " +
                "cannot create resource \"pods/exec\" in API group \"\" in the namespace \"shop\"",
        )
        assertEquals(ExecFailureReason.FORBIDDEN, forbidden.execFailureReason)
        assertEquals(ExecFailureReason.POD_NOT_FOUND, api(404, "pods \"web\" not found").execFailureReason)
        assertEquals(
            ExecFailureReason.CONTAINER_NAME_REQUIRED,
            api(400, "a container name must be specified for pod held, choose one of: [main side]").execFailureReason,
        )
        assertEquals(ExecFailureReason.UNKNOWN_CONTAINER, api(400, "container nope is not valid for pod web").execFailureReason)
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, api(400, "pod batch does not have a host assigned").execFailureReason)
    }

    @Test
    fun answersOnTheErrorChannel() {
        val notRunning = api(500, "Internal error occurred: unable to upgrade connection: container not found (\"app\")")
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, notRunning.execFailureReason)
        // v4 straight from the kubelet, before the upgrade (the client makes the plain text a Status).
        assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, api(500, "container not found (\"app\")").execFailureReason)
        val runc = api(
            500,
            "Internal error occurred: error executing command in container: failed to exec in container: failed to start exec \"1f\": " +
                "OCI runtime exec failed: exec failed: unable to start container process: exec: \"bash\": executable file not found in \$PATH: unknown",
        )
        assertEquals(ExecFailureReason.COMMAND_NOT_FOUND, runc.execFailureReason)
        val absolute = api(
            500,
            "OCI runtime exec failed: exec failed: unable to start container process: exec: \"/bin/bash\": stat /bin/bash: no such file or directory: unknown",
        )
        assertEquals(ExecFailureReason.COMMAND_NOT_FOUND, absolute.execFailureReason)
    }

    @Test
    fun transportFailures() {
        val protocol = KubeException.Transport(TransportFailure.Protocol("none of the offered subprotocols"))
        assertEquals(ExecFailureReason.PROTOCOL_NOT_SUPPORTED, protocol.execFailureReason)
        assertEquals(ExecFailureReason.CONNECTION_LOST, KubeException.Transport(TransportFailure.ConnectionLost).execFailureReason)
        assertNull(KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.CONNECT)).execFailureReason)
        assertNull(KubeException.Transport(TransportFailure.Tls()).execFailureReason)
    }

    @Test
    fun otherFailuresAreNotClassified() {
        assertNull(api(500, "etcdserver: request timed out").execFailureReason)
        assertNull(api(400, null).execFailureReason)
        assertNull(api(400, "container \"app\" in pod \"web\" is waiting to start: ContainerCreating x").execFailureReason)
        assertNull(KubeException.Decode("not JSON").execFailureReason)
    }
}
