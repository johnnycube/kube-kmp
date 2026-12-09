package io.github.johnnycube.kubekmp.testing

/** [KubeWriterContract] for [FakeKubeClient]'s writer. */
class FakeWriterContractTest : KubeWriterContract() {
    override fun subject(throttled: Int): Subject = object : Subject {
        val fake = FakeKubeClient().apply { if (throttled > 0) WRITES.keys.forEach { throttleNext(it, throttled) } }
        override val client = fake
        override val server = FakeKubeClient.DEFAULT_SERVER

        private fun sent() = fake.calls.filter { it.verb in WRITES || it.verb in UPGRADES }

        override fun reached() = sent().map { "${WRITES[it.verb] ?: "GET"} ${it.path}" }

        override fun bodies() = sent().map { it.body.orEmpty() }

        override fun close() = fake.close()
    }

    private companion object {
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
