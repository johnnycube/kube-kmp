package io.github.johnnycube.kubekmp.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The WebSocket factory of the OkHttp engines: the send queue it shows, and a message OkHttp would refuse. */
class OkHttpWebSocketsTest {
    /** An OkHttp WebSocket whose queue the test sets. */
    private class QueueSocket : WebSocket {
        var queued = 0L
        var cancelled = false
        val sent = ArrayList<ByteString>()

        override fun request(): Request = Request.Builder().url("https://localhost/").build()

        override fun queueSize(): Long = queued

        override fun send(text: String): Boolean = error("not used")

        override fun send(bytes: ByteString): Boolean {
            sent += bytes
            queued += bytes.size
            return true
        }

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() {
            cancelled = true
        }
    }

    /** Ktor's session: a listener that is a coroutine scope with the call's job. */
    private class Session(job: Job) :
        WebSocketListener(),
        CoroutineScope {
        override val coroutineContext: CoroutineContext = job
        var received = 0

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received++
        }
    }

    private class Factory(val socket: QueueSocket) : WebSocket.Factory {
        lateinit var listener: WebSocketListener

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return socket
        }
    }

    @Test
    fun theQueueOfACallIsVisibleUntilItCloses() {
        val factory = Factory(QueueSocket())
        val call = Job()
        val webSocket = OkHttpWebSockets(factory).newWebSocket(factory.socket.request(), Session(call))
        assertTrue(webSocket.send(ByteArray(100).toByteString()))
        assertEquals(100L, WebSocketQueues.queuedBytes(call))
        factory.listener.onClosed(factory.socket, 1000, "")
        assertNull(WebSocketQueues.queuedBytes(call))
    }

    @Test
    fun theQueueIsForgottenWhenTheCallEnds() {
        val factory = Factory(QueueSocket())
        val call = Job()
        OkHttpWebSockets(factory).newWebSocket(factory.socket.request(), Session(call))
        assertEquals(0L, WebSocketQueues.queuedBytes(call))
        call.cancel()
        assertNull(WebSocketQueues.queuedBytes(call))
    }

    @Test
    fun anAbortCancelsTheWebSocketOfTheCall() {
        val factory = Factory(QueueSocket())
        val call = Job()
        OkHttpWebSockets(factory).newWebSocket(factory.socket.request(), Session(call))
        assertTrue(WebSocketQueues.abort(call))
        assertTrue(factory.socket.cancelled)
        assertFalse(WebSocketQueues.abort(Job()), "another call")
    }

    @Test
    fun whatArrivesAfterTheCallEndedIsDropped() {
        val factory = Factory(QueueSocket())
        val call = Job()
        val session = Session(call)
        OkHttpWebSockets(factory).newWebSocket(factory.socket.request(), session)
        factory.listener.onMessage(factory.socket, ByteArray(1).toByteString())
        call.cancel()
        factory.listener.onMessage(factory.socket, ByteArray(1).toByteString())
        assertEquals(1, session.received)
    }

    @Test
    fun aMessageOkHttpWouldRefuseFailsTheWebSocket() {
        val factory = Factory(QueueSocket())
        val webSocket = OkHttpWebSockets(factory).newWebSocket(factory.socket.request(), object : WebSocketListener() {})
        factory.socket.queued = OkHttpWebSockets.OKHTTP_MAX_QUEUE_BYTES - 10
        assertTrue(webSocket.send(ByteArray(10).toByteString()))
        assertFalse(webSocket.send(ByteArray(1).toByteString()))
        assertTrue(factory.socket.cancelled, "failed, not closed normally")
        assertEquals(1, factory.socket.sent.size)
    }
}
