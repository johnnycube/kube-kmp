package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.cio.CIO
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [SendGateInterceptor] and [SendGates]: a request with a gate leaves only when its gate says yes, without the header. */
class SendGatesTest {
    private val server = MockWebServer().apply { start() }
    private val client = OkHttpClient.Builder().addInterceptor(SendGateInterceptor()).retryOnConnectionFailure(false).build()

    @AfterTest
    fun tearDown() = server.close()

    private fun call(vararg ids: String) {
        val request = Request.Builder().url(server.url("/x")).apply { ids.forEach { addHeader(SendGates.HEADER, it) } }.build()
        client.newCall(request).execute().close()
    }

    @Test
    fun anOpenGateLetsTheRequestOutWithoutTheHeader() {
        server.enqueue(MockResponse())
        var asked = 0
        SendGates.open {
            asked++
            true
        }.use { call(it.id) }
        assertEquals(1, asked)
        assertNull(server.takeRequest().headers[SendGates.HEADER])
    }

    @Test
    fun aClosedOrUnknownOrThrowingGateSendsNothing() {
        val no = SendGates.open { false }
        val throwing = SendGates.open { error("broken") }
        val closed = SendGates.open { true }.also { it.close() }
        for (id in listOf(no.id, throwing.id, closed.id, "g-unknown")) {
            assertFailsWith<SendGateClosedException> { call(id) }
        }
        val two = SendGates.open { true }
        assertFailsWith<IOException> { call(two.id, two.id) }
        listOf(no, throwing, two).forEach { it.close() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aGateIsAskedOnceSoARequestSentAgainWithItsIdIsRefused() {
        server.enqueue(MockResponse())
        server.enqueue(MockResponse())
        var asked = 0
        SendGates.open {
            asked++
            true
        }.use { gate ->
            call(gate.id)
            assertFailsWith<SendGateClosedException> { call(gate.id) }
        }
        assertEquals(1 to 1, asked to server.requestCount)
    }

    @Test
    fun aRequestWithoutAGatePassesUntouched() {
        server.enqueue(MockResponse())
        call()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun onlyTheOkHttpEnginesOfTheFactoryAreCovered() {
        val spec = EngineSpec(TlsConfig(), Timeouts(), TransportLimits())
        OkHttpEngineFactory().create(spec).use { assertTrue(SendGates.covers(it)) }
        PlainHttpEngineFactory().create(spec).use { assertFalse(SendGates.covers(it)) }
        CIO.create().use { assertFalse(SendGates.covers(it)) }
        assertFalse(SendGates.covers("an engine"))
    }
}
