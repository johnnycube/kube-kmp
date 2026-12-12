package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val configMapsGvr = GroupVersionResource("", "v1", "configmaps")
private val configMaps = ResourceRef(configMapsGvr, namespaced = true)

/** [FakeKubeClient.unreachableNext]: failed connects, tried again as the client tries them, with the check told why. */
class FakeUnreachableTest {
    private val configMap = KubeObject.parse(
        """{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop"},"data":{"a":"1"}}""",
    )

    private class Recording : SendCheck {
        val seen = ArrayList<OutgoingWrite>()

        override fun allows(write: OutgoingWrite): Boolean {
            seen += write
            return true
        }
    }

    @Test
    fun aWriteIsTriedAgainAfterAFailedConnectAndTheCheckSeesTheFailures() = runTest {
        val fake = FakeKubeClient()
        fake.unreachableNext(Verb.CREATE, 2)
        val check = Recording()
        fake.writer(check).create(configMaps.inNamespace("shop"), configMap)
        assertEquals(listOf(1, 2, 3), check.seen.map { it.attempt })
        assertEquals(listOf(0, 1, 2), check.seen.map { it.earlierFailures.size })
        assertTrue(check.seen.last().earlierFailures.all { (it as KubeException.Transport).failure == TransportFailure.Unreachable })
        assertEquals(1, fake.calls.count { it.verb == Verb.CREATE }, "only the attempt that connected reached the fake")
        assertEquals(1, fake.objects(configMapsGvr).size)
    }

    @Test
    fun threeFailedConnectsAreTheCallsFailureAndChangeNothing() = runTest {
        val fake = FakeKubeClient()
        fake.unreachableNext(Verb.CREATE, 3)
        val error = assertFailsWith<KubeException.Transport> { fake.writer().create(configMaps.inNamespace("shop"), configMap) }
        assertEquals(TransportFailure.Unreachable, error.failure)
        assertEquals(emptyList(), fake.calls)
        assertEquals(emptyList(), fake.objects(configMapsGvr))
        // Used up: the next write connects.
        fake.writer().create(configMaps.inNamespace("shop"), configMap)
        assertEquals(1, fake.objects(configMapsGvr).size)
    }
}
