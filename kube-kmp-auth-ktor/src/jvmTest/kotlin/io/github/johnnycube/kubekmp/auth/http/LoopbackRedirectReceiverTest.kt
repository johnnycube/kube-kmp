package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.PendingAuthorization
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The loopback receiver on real sockets: what it accepts, what it refuses, and that it always closes. */
class LoopbackRedirectReceiverTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private val ipv6 = InetAddress.getByName("::1")
    private val ipv6Loopback = try {
        ServerSocket(0, 1, ipv6).close()
        true
    } catch (_: java.io.IOException) {
        false
    }

    private fun receiver() = LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Ephemeral), timeout = 20.seconds)

    private fun pending(receiver: LoopbackRedirectReceiver) = PendingAuthorization.create(
        IDENTITY,
        receiver.redirectUri,
        PlatformCrypto.secureRandom,
        PlatformCrypto.sha256,
        System.currentTimeMillis() / 1000,
    )

    private fun PendingAuthorization.validator(): (String) -> CallbackResult =
        { uri -> validateCallback(uri, System.currentTimeMillis() / 1000) }

    /** Sends [request] as is and returns the whole response. */
    private suspend fun send(port: Int, request: String): String = withContext(Dispatchers.IO) {
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(request.encodeToByteArray())
            socket.getInputStream().readBytes().decodeToString()
        }
    }

    private suspend fun get(port: Int, target: String, host: String = "localhost:$port"): String =
        send(port, "GET $target HTTP/1.1\r\nHost: $host\r\nUser-Agent: test\r\n\r\n")

    private fun status(response: String): Int = response.substringAfter(' ').substringBefore(' ').toInt()

    /**
     * Whether [port] is closed: only a refused connection says so. One that the system took while the listener closes ends in a
     * plain SocketException ("Connection reset by peer"): the port answered a moment ago and no longer does. So a reset
     * is asked again, once, and the second answer counts.
     */
    private fun refused(port: Int): Boolean = try {
        refusedNow(port)
    } catch (_: SocketException) {
        refusedNow(port)
    }

    private fun refusedNow(port: Int): Boolean = try {
        Socket(loopback, port).close()
        false
    } catch (_: ConnectException) {
        true
    }

    private fun kotlinx.coroutines.CoroutineScope.await(
        receiver: LoopbackRedirectReceiver,
        validate: (String) -> CallbackResult,
    ): Deferred<CallbackResult> = async(Dispatchers.IO) { receiver.awaitCallback(validate) }

    @Test
    fun theRedirectUriIsKubeloginsForm() {
        assertEquals(listOf(8000, 18000), LoopbackPort.KUBELOGIN.map { it.number })
        receiver().use { receiver ->
            assertEquals("http://localhost:${receiver.port}", receiver.redirectUri)
            // PendingAuthorization accepts it as a loopback redirect.
            pending(receiver)
        }
    }

    @Test
    fun itListensOnLoopbackOnly() {
        val external = NetworkInterface.networkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address }
        receiver().use { receiver ->
            assertFalse(refused(receiver.port))
            if (external != null) {
                val reached = try {
                    Socket().use { it.connect(InetSocketAddress(external, receiver.port), 2_000) }
                    true
                } catch (_: java.io.IOException) {
                    false
                }
                assertFalse(reached, "The listener must not be reachable on $external")
            }
        }
    }

    @Test
    fun theCallbackIsValidatedAnsweredWithAStaticPageAndTheListenerCloses(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        val response = get(receiver.port, "/?code=secret-code&state=${pending.state.reveal()}")
        val success = assertIs<CallbackResult.Success>(result.await())
        assertEquals(Secret("secret-code"), success.code)
        assertEquals(200, status(response))
        // The login is not complete yet: an app that waits for the foreground exchanges the code only when it is back.
        assertTrue("return to the app to finish the login" in response)
        assertFalse("secret-code" in response || pending.state.reveal() in response)
        for (header in listOf("Cache-Control: no-store", "Referrer-Policy: no-referrer", "Content-Security-Policy: default-src 'none'")) {
            assertTrue(header in response, header)
        }
        assertTrue(refused(receiver.port), "A second request must find the port closed")
    }

    /**
     * A callback with another login's state (a browser tab of an earlier login reloading its callback page, or
     * another app on the device) is refused without using its code and does not end this login: the real callback
     * that follows still completes it. Before, the stale callback ended the login and the user had to start again.
     */
    @Test
    fun aForeignStateIsRefusedAndTheLoginStillCompletes(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        val forged = get(receiver.port, "/?code=stolen&state=%3Cscript%3Eforged")
        assertEquals(400, status(forged))
        assertFalse("script" in forged || "stolen" in forged)
        val stale = get(receiver.port, "/?code=old-code&state=state-of-an-earlier-login")
        assertEquals(400, status(stale))
        assertFalse(result.isCompleted, "A foreign callback must not end the login")

        val response = get(receiver.port, "/?code=secret-code&state=${pending.state.reveal()}")
        assertEquals(200, status(response))
        assertEquals(Secret("secret-code"), assertIs<CallbackResult.Success>(result.await()).code)
        assertTrue(refused(receiver.port))
    }

    @Test
    fun aMissingStateIsRefusedLikeAForeignOne(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        assertEquals(400, status(get(receiver.port, "/?code=no-state")))
        assertFalse(result.isCompleted)
        assertEquals(200, status(get(receiver.port, "/?code=c&state=${pending.state.reveal()}")))
        assertIs<CallbackResult.Success>(result.await())
    }

    /**
     * A malformed query, or one that names the right state twice, does not prove the state and must not end the login:
     * any program on the device can send it to the port.
     */
    @Test
    fun aMalformedCallbackWithoutTheOneRightStateDoesNotEndTheLogin(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val state = pending.state.reveal()
        val result = await(receiver, pending.validator())
        for (query in listOf("a=1&a=2", "x=%ZZ", "code=c&state=$state&state=$state", "code=c&state=%ZZ")) {
            assertEquals(400, status(get(receiver.port, "/?$query")), query)
            assertFalse(result.isCompleted, query)
        }
        assertEquals(200, status(get(receiver.port, "/?code=c&state=$state")))
        assertIs<CallbackResult.Success>(result.await())
    }

    @Test
    fun otherPathsMethodsAndMalformedRequestsAreRefusedAndDoNotCount(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val seen = ArrayList<String>()
        val result = await(receiver) { uri ->
            seen += uri
            pending.validateCallback(uri, System.currentTimeMillis() / 1000)
        }
        val port = receiver.port
        assertEquals(404, status(get(port, "/favicon.ico")))
        assertEquals(404, status(get(port, "/callback?code=x&state=${pending.state.reveal()}")))
        assertEquals(405, status(send(port, "POST / HTTP/1.1\r\nHost: localhost:$port\r\nContent-Length: 0\r\n\r\n")))
        assertEquals(400, status(send(port, "GET http://localhost:$port/?code=x HTTP/1.1\r\nHost: localhost:$port\r\n\r\n")))
        // An oversized head is cut off: the client sees the 400 or, having unread bytes, a reset.
        val oversized = try {
            status(send(port, "GET / HTTP/1.1\r\nX-Big: ${"a".repeat(LoopbackRedirectReceiver.MAX_HEAD_BYTES)}\r\n\r\n"))
        } catch (_: java.io.IOException) {
            400
        }
        assertEquals(400, oversized)
        assertTrue(seen.isEmpty())
        assertEquals(200, status(get(port, "/?code=c&state=${pending.state.reveal()}")))
        assertIs<CallbackResult.Success>(result.await())
        assertEquals(listOf("${receiver.redirectUri}?code=c&state=${pending.state.reveal()}"), seen)
    }

    @Test
    fun onlyALoopbackHostHeaderForThisPortIsAccepted(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        val port = receiver.port
        val target = "/?code=c&state=${pending.state.reveal()}"
        assertEquals(400, status(get(port, target, host = "evil.example:$port")))
        assertEquals(400, status(get(port, target, host = "localhost:1")))
        assertEquals(400, status(send(port, "GET $target HTTP/1.1\r\n\r\n")))
        assertEquals(400, status(send(port, "GET $target HTTP/1.1\r\nHost: localhost:$port\r\nHost: evil.example\r\n\r\n")))
        assertEquals(200, status(get(port, target, host = "127.0.0.1:$port")))
        assertIs<CallbackResult.Success>(result.await())
    }

    @Test
    fun aTakenPortFailsClosedUnlessAnotherCandidateIsFree() {
        ServerSocket(0, 1, loopback).use { taken ->
            val error = assertFailsWith<RedirectPortUnavailableException> {
                LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Fixed(taken.localPort)))
            }
            assertEquals(listOf(taken.localPort), error.ports)
            LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Fixed(taken.localPort), LoopbackPort.Ephemeral)).use { fallback ->
                assertTrue(fallback.port != taken.localPort)
            }
        }
        // A listener on all interfaces holds the loopback port too.
        ServerSocket(0, 1).use { wildcard ->
            assertFailsWith<RedirectPortUnavailableException> {
                LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Fixed(wildcard.localPort)))
            }
        }
    }

    @Test
    fun itGivesUpAfterTheTimeoutAndReleasesThePort(): Unit = runBlocking {
        val receiver = LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Ephemeral), timeout = 300.milliseconds)
        val error = assertFailsWith<RedirectTimeoutException> { receiver.awaitCallback { error("never called") } }
        assertEquals(300.milliseconds, error.timeout)
        assertTrue(refused(receiver.port))
    }

    @Test
    fun cancellationClosesTheListenerAtOnce(): Unit = runBlocking {
        val receiver = receiver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val result = scope.async { receiver.awaitCallback { error("never called") } }
            // A refused request proves serve() runs and loops on accept(), so only the cancel path can close it.
            assertEquals(404, status(get(receiver.port, "/other")))
            assertFalse(refused(receiver.port))
            result.cancel()
            // Real-time bound: a regression fails here instead of blocking the test JVM.
            assertNotNull(withTimeoutOrNull(5.seconds) { result.join() }, "awaitCallback did not finish after cancel")
            assertTrue(result.isCancelled)
            assertTrue(refused(receiver.port))
        } finally {
            receiver.close()
            scope.cancel()
        }
    }

    /**
     * Cancel while the closer child has not been dispatched yet (its dispatcher is busy), with the accept loop running
     * on an IO thread. Whether the closer's body ever runs must not matter: the socket must be closed.
     */
    @Test
    fun cancellationBeforeTheCloserWasDispatchedStillClosesTheListener(): Unit = runBlocking {
        val receiver = receiver()
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            executor.execute { release.await() }
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { receiver.awaitCallback { error("never called") } }
            // A refused request proves serve() runs and is looping on accept(); the closer is still queued behind the blocker.
            assertEquals(404, status(get(receiver.port, "/other")))
            job.cancel()
            release.countDown()
            val finished = withTimeoutOrNull(5.seconds) { job.join() } != null
            assertTrue(finished, "awaitCallback did not finish after cancel: the listener was not closed")
            assertTrue(refused(receiver.port))
        } finally {
            release.countDown()
            receiver.close()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    /** The close happens on the cancelling thread: it does not wait for the caller's (here: blocked) dispatcher. */
    @Test
    fun cancellationClosesTheListenerWhileTheCallersDispatcherIsBlocked(): Unit = runBlocking {
        val receiver = receiver()
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            executor.execute { release.await() }
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { receiver.awaitCallback { error("never called") } }
            assertEquals(404, status(get(receiver.port, "/other")))
            job.cancel()
            // The latch is still held: nothing queued on the dispatcher has run.
            val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
            while (!refused(receiver.port) && System.nanoTime() < deadline) delay(10)
            assertTrue(refused(receiver.port), "the listener stayed open while the dispatcher was blocked")
        } finally {
            release.countDown()
            receiver.close()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    /** Browsers open connections ahead of use and send nothing on them; any program on the device can do the same. */
    @Test
    fun aSilentConnectionDoesNotHoldUpTheCallback(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        Socket(loopback, receiver.port).use { silent ->
            silent.getOutputStream().write("GET / HT".encodeToByteArray())
            delay(200)
            val response = withTimeout(5.seconds) { get(receiver.port, "/?code=c&state=${pending.state.reveal()}") }
            assertEquals(200, status(response))
            assertIs<CallbackResult.Success>(withTimeout(5.seconds) { result.await() })
        }
    }

    @Test
    fun manySilentConnectionsDoNotHoldUpTheCallback(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        val silent = List(40) { Socket(loopback, receiver.port) }
        try {
            val response = withTimeout(8.seconds) { get(receiver.port, "/?code=c&state=${pending.state.reveal()}") }
            assertEquals(200, status(response))
            assertIs<CallbackResult.Success>(withTimeout(5.seconds) { result.await() })
        } finally {
            silent.forEach { it.close() }
        }
    }

    /** The connection that pushed out the oldest one must not stay open when the oldest turns out to be the callback. */
    @Test
    fun theConnectionAfterTheLastOneIsClosedWhenTheOldestIsTheCallback(): Unit = runBlocking {
        val receiver = receiver()
        val pending = pending(receiver)
        val validator = pending.validator()
        val sockets = CopyOnWriteArrayList<Socket>()
        fun open() = Socket(loopback, receiver.port).also { sockets += it }
        fun Socket.request(target: String) =
            getOutputStream().write("GET $target HTTP/1.1\r\nHost: localhost:${receiver.port}\r\n\r\n".encodeToByteArray())
        try {
            val oldest = open()
            val foreign = open()
            repeat(14) { open() }
            var filled = false
            // The receiver's thread is in the validator for the second connection, past the oldest: what happens here
            // is seen only when it takes new connections, and the second new one is one too many.
            val result = await(receiver) { uri ->
                if (!filled) {
                    filled = true
                    oldest.request("/?code=c&state=${pending.state.reveal()}")
                    repeat(2) { open() }
                }
                validator(uri)
            }
            delay(200)
            foreign.request("/?code=c&state=foreign")
            assertIs<CallbackResult.Success>(withTimeout(5.seconds) { result.await() })
            assertEquals(18, sockets.size)
            withContext(Dispatchers.IO) {
                for (socket in sockets.takeLast(2)) {
                    socket.soTimeout = 2_000
                    assertEquals(-1, socket.getInputStream().read())
                }
            }
        } finally {
            sockets.forEach { it.close() }
        }
    }

    /**
     * `localhost` is `::1` too, and a browser may try that first: a program that listens there would get the code.
     * So the receiver holds both addresses, or the port counts as taken.
     */
    @Test
    fun itAnswersOnTheIpv6LoopbackToo(): Unit = runBlocking {
        if (!ipv6Loopback) return@runBlocking
        val receiver = receiver()
        val pending = pending(receiver)
        val result = await(receiver, pending.validator())
        val port = receiver.port
        val response = withContext(Dispatchers.IO) {
            Socket(ipv6, port).use { socket ->
                val target = "/?code=c&state=${pending.state.reveal()}"
                socket.getOutputStream().write("GET $target HTTP/1.1\r\nHost: [::1]:$port\r\n\r\n".encodeToByteArray())
                socket.getInputStream().readBytes().decodeToString()
            }
        }
        assertEquals(200, status(response))
        assertIs<CallbackResult.Success>(result.await())
        assertFailsWith<ConnectException> { Socket(ipv6, port).close() }
    }

    @Test
    fun aPortTakenOnTheIpv6LoopbackIsTaken() {
        if (!ipv6Loopback) return
        ServerSocket(0, 1, ipv6).use { taken ->
            assertFailsWith<RedirectPortUnavailableException> {
                LoopbackRedirectReceiver.bind(listOf(LoopbackPort.Fixed(taken.localPort)))
            }
            // Nothing is left behind on the IPv4 address.
            assertTrue(refused(taken.localPort))
        }
    }

    @Test
    fun theLoginPortsCannotBeChangedThroughACast() {
        assertFails {
            @Suppress("UNCHECKED_CAST")
            (LoopbackPort.KUBELOGIN as MutableList<LoopbackPort>)[0] = LoopbackPort.Fixed(1)
        }
        assertEquals(listOf(8000, 18000), LoopbackPort.KUBELOGIN.map { it.number })
    }

    @Test
    fun aCancelEndsTheReadOfASilentClientAtOnce(): Unit = runBlocking {
        val receiver = receiver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = scope.launch { receiver.awaitCallback { error("never called") } }
            Socket(loopback, receiver.port).use { client ->
                client.getOutputStream().apply {
                    write("GET / HT".encodeToByteArray())
                    flush()
                }
                delay(300)
                job.cancel()
                val finished = withTimeoutOrNull(1.seconds) { job.join() } != null
                assertTrue(finished, "a connected silent client held the receiver after cancel")
                assertTrue(refused(receiver.port))
            }
        } finally {
            receiver.close()
            scope.cancel()
        }
    }

    @Test
    fun aClientThatDripsBytesIsCutOffAtTheReadTimeoutInTotal(): Unit = runBlocking {
        val receiver = receiver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var waiting: Job? = null
        try {
            waiting = scope.launch { receiver.awaitCallback { error("never called") } }
            val elapsedMillis = withTimeout(LoopbackRedirectReceiver.READ_TIMEOUT + 8.seconds) {
                withContext(Dispatchers.IO) {
                    Socket(loopback, receiver.port).use { client ->
                        val start = System.nanoTime()
                        val out = client.getOutputStream()
                        // One byte every 2 s never trips a per-read timeout of 10 s; the reader below sees the cut.
                        val dripper = Thread {
                            try {
                                for (byte in "GET / HTTP/1.1\r\nHost: x".encodeToByteArray()) {
                                    out.write(byte.toInt())
                                    out.flush()
                                    Thread.sleep(2000)
                                }
                            } catch (_: java.io.IOException) {
                                // Cut off by the receiver.
                            } catch (_: InterruptedException) {
                                // Test over.
                            }
                        }.apply { isDaemon = true }
                        dripper.start()
                        client.soTimeout = 15_000
                        while (client.getInputStream().read() >= 0) { /* drain the error page until the close */ }
                        val elapsed = (System.nanoTime() - start) / 1_000_000
                        dripper.interrupt()
                        elapsed
                    }
                }
            }
            val limit = LoopbackRedirectReceiver.READ_TIMEOUT.inWholeMilliseconds
            assertTrue(elapsedMillis in (limit - 500)..(limit + 3000), "cut off after $elapsedMillis ms, expected about $limit")
        } finally {
            // Cancel and wait before closing: closing first would end the wait with the "closed" failure in a coroutine
            // nobody observes, and that leaked into whichever test ran next (kotlinx-coroutines-test reports it there).
            waiting?.cancelAndJoin()
            receiver.close()
            scope.cancel()
        }
    }

    @Test
    fun closingTheReceiverWhileWaitingFailsTheWaitWithIllegalState(): Unit = runBlocking {
        val receiver = receiver()
        val wait = async(Dispatchers.IO) {
            runCatching { receiver.awaitCallback { error("never called") } }
        }
        // Whether close() lands before or after accept() blocks, the wait must end the same way.
        receiver.close()
        val failure = withTimeout(10.seconds) { wait.await() }.exceptionOrNull()
        assertIs<IllegalStateException>(failure)
    }

    /** A wait that has answered one refused request, so it is past its first accept() and back in the loop. */
    private suspend fun CoroutineScope.startedWait(receiver: LoopbackRedirectReceiver): Job {
        val waiting = launch { receiver.awaitCallback { error("never called") } }
        assertTrue(send(receiver.port, "BAD\r\n\r\n").startsWith("HTTP/1.1 400"))
        return waiting
    }

    @Test
    fun aCancelledWaitLeavesNothingUncaught(): Unit = runBlocking {
        val receiver = receiver()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val handler = CoroutineExceptionHandler { _, e -> uncaught += e }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        val waiting = scope.startedWait(receiver)
        // Cancel first, then close: the order that keeps the wait's end a cancellation.
        waiting.cancelAndJoin()
        receiver.close()
        scope.cancel()
        assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
    }

    @Test
    fun aCloseBeforeTheCancelReachesTheOwnerOfTheWaitAsIllegalStateOnly(): Unit = runBlocking {
        val receiver = receiver()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val handler = CoroutineExceptionHandler { _, e -> uncaught += e }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        val waiting = scope.startedWait(receiver)
        // The order that leaked (close, then cancel). The wait is still active when accept() fails, so the owner of
        // the wait gets the documented failure and never the internal IOException.
        receiver.close()
        waiting.join()
        scope.cancel()
        assertEquals(1, uncaught.size, "uncaught: $uncaught")
        assertIs<IllegalStateException>(uncaught.single())
    }
}
