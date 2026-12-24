package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.MockApi.Companion.TOKEN
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A header that Ktor does not take, through the whole client: its exception names the value, here the token. The checks of
 * kube-kmp keep such a value out, so the test puts one behind them, into the `User-Agent` of a finished configuration.
 */
class UnbuildableRequestTest {
    private val pod = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true).obj("a", "shop")

    @Test
    fun aRestCallKeepsTheTokenToItself() = runTest {
        assertNothingLeaks { client -> client.get(pod) }
    }

    @Test
    fun anUpgradeKeepsTheTokenToItself() = runTest {
        assertNothingLeaks { client -> client.writer().exec(pod, ExecOptions(listOf("ls"))) { error("no session") } }
    }

    private suspend fun TestScope.assertNothingLeaks(call: suspend (KtorKubeClient) -> Unit) {
        val api = MockApi(this)
        val config = MockApi.fastConfig()
        TransportConfig::class.java.getDeclaredField("userAgent").apply { isAccessible = true }.set(config.transport, "bad\n$TOKEN")
        val error = assertFailsWith<KubeException.Transport> { call(api.client(config)) }
        assertIs<TransportFailure.Protocol>(error.failure)
        assertNull(error.cause)
        assertEquals(emptyList(), error.suppressedExceptions)
        assertTrue(TOKEN !in error.stackTraceToString() + error)
        assertEquals(emptyList(), api.seen)
    }
}
