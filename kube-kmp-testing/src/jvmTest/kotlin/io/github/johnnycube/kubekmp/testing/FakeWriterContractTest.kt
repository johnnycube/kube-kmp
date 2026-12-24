package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.TrustKind

/** [KubeWriterContract] for [FakeKubeClient]'s writer. */
class FakeWriterContractTest : KubeWriterContract() {
    override fun subject(throttled: Int, unreachable: Boolean, fieldManager: String?): Subject = object : Subject {
        // A trust the fake is told to report, as a test that binds its check to a CA sets it.
        override val trust = CUSTOM_CA
        val fake = FakeKubeClient(defaultFieldManager = fieldManager).apply {
            if (throttled > 0) WRITES.keys.forEach { throttleNext(it, throttled) }
            // One failed connect: the fake tries again as the client does, and the next connect succeeds.
            if (unreachable) WRITES.keys.forEach { unreachableNext(it) }
            trust = CUSTOM_CA
        }
        override val client = fake
        override val server = FakeKubeClient.DEFAULT_SERVER

        private fun sent() = fake.calls.filter { it.verb in WRITES || it.verb in UPGRADES }

        override fun reached() = sent().map { "${WRITES[it.verb] ?: "GET"} ${it.path}" }

        override fun bodies() = sent().map { it.body.orEmpty() }

        override fun reachable() = Unit

        override fun close() = fake.close()
    }

    private companion object {
        val CUSTOM_CA = ConnectionTrust(TrustKind.CUSTOM_CA, listOf("5e".repeat(32)))
        val WRITES = mapOf(
            Verb.CREATE to "POST",
            Verb.UPDATE to "PUT",
            Verb.PATCH to "PATCH",
            Verb.DELETE to "DELETE",
            Verb.DELETE_COLLECTION to "DELETE",
        )
        val UPGRADES = setOf(Verb.EXEC, Verb.PORT_FORWARD)
    }
}
