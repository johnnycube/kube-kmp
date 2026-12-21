package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A port for the loopback redirect listener. */
public sealed interface LoopbackPort {
    /** The port number to bind; 0 for [Ephemeral]. */
    public val number: Int

    /** A fixed port. The provider registration must list `http://localhost:<port>`. */
    public class Fixed(override val number: Int) : LoopbackPort {
        init {
            require(number in 1..65_535) { "A port is between 1 and 65535" }
        }

        override fun equals(other: Any?): Boolean = other is Fixed && other.number == number

        override fun hashCode(): Int = number.hashCode()

        override fun toString(): String = "Fixed(number=$number)"
    }

    /**
     * A port the operating system picks. Needs a provider that accepts any loopback port for the registered
     * redirect, as RFC 8252 section 7.3 requires (Dex does for public clients); many registrations do not.
     */
    public data object Ephemeral : LoopbackPort {
        override val number: Int get() = 0
    }

    public companion object {
        /** kubelogin's first port. */
        public val KUBELOGIN_PRIMARY: LoopbackPort = Fixed(8000)

        /** kubelogin's second port, used when 8000 is taken. */
        public val KUBELOGIN_SECONDARY: LoopbackPort = Fixed(18000)

        /**
         * kubelogin's default `--listen-address` order, 8000 then 18000. Client registrations made for kubelogin
         * list `http://localhost:8000` and `http://localhost:18000`, so they work unchanged.
         */
        public val KUBELOGIN: List<LoopbackPort> = listOf(KUBELOGIN_PRIMARY, KUBELOGIN_SECONDARY)
    }
}

/**
 * The loopback redirect of RFC 8252 section 7.3 on the JVM and Android: a minimal HTTP listener that receives the
 * one browser redirect of a login.
 *
 * Exists because a login listener is an open port on the device, so it does only what the protocol needs:
 * - It binds `127.0.0.1` only, never all interfaces, so nothing on the network can reach it. The redirect URI
 *   names `localhost`, as kubelogin does: `http://localhost:<port>` without path, so registrations made for
 *   kubelogin work unchanged.
 * - It binds before the browser opens and fails closed with [RedirectPortUnavailableException] when no port
 *   is free (security review, requirement 23).
 * - It accepts exactly one `GET /` whose `Host` header names a loopback host and this port (a DNS rebinding page
 *   cannot pass), hands it to the validator (`PendingAuthorization.validateCallback`, which checks the state
 *   before the code is used), answers with a static page that reflects nothing of the request, and closes.
 *   Other requests (another path or method, a foreign `Host`, malformed HTTP) get a static error and do not
 *   count; after the callback nothing more is accepted.
 * - [awaitCallback] fails with [IllegalStateException] when [close] ends the wait, as `AppLinkRedirects` does. It is
 *   the failure goes to the caller of [awaitCallback] only, never to a thread's uncaught handler.
 * - Request heads are limited to [MAX_HEAD_BYTES] and must arrive within [READ_TIMEOUT] in total; the whole wait ends
 *   after the receiver's timeout (5 minutes by default) with [RedirectTimeoutException]. Cancellation and the timeout close the
 *   listener and the connection being served at once, on the cancelling thread. Sockets are closed in `finally` (requirement 24).
 *
 * Construct it with [bind] or through [factory].
 */
public class LoopbackRedirectReceiver private constructor(
    private val server: ServerSocket,
    private val timeout: Duration,
) : RedirectReceiver {
    private val closed = AtomicBoolean(false)
    private val used = AtomicBoolean(false)
    private val accepted = AtomicReference<Socket?>(null)

    /** The bound port. */
    public val port: Int get() = server.localPort

    override val redirectUri: String = "http://localhost:${server.localPort}"

    @OptIn(InternalCoroutinesApi::class)
    override suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult {
        check(used.compareAndSet(false, true)) { "awaitCallback may be called once" }
        try {
            return withTimeoutOrNull(timeout) {
                coroutineScope {
                    // Blocking accept() and reads do not react to interrupts; closing the sockets does. The handler runs
                    // synchronously on the thread that cancels (or times out), as soon as the scope is cancelling, so
                    // it needs no dispatcher and cannot be skipped by a coroutine that never started.
                    val closer = currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) { close() }
                    try {
                        runInterruptible(Dispatchers.IO) { serve(validate) }
                    } catch (e: ListenerClosedException) {
                        // Closed because of the timeout or cancellation: report that, not the socket error.
                        currentCoroutineContext().ensureActive()
                        // Closed by its owner while waiting: the same failure as AppLinkRedirects, not a socket error.
                        throw IllegalStateException("The redirect receiver was closed", e)
                    } catch (e: IOException) {
                        currentCoroutineContext().ensureActive()
                        throw e
                    } finally {
                        closer.dispose()
                    }
                }
            } ?: throw RedirectTimeoutException(timeout)
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                server.close()
            } catch (_: IOException) {
                // Closing a listener that is already gone has nothing left to release.
            }
            // The connection being served, if any: ends a read that waits for a slow or silent client at once.
            try {
                accepted.get()?.close()
            } catch (_: IOException) {
                // Already gone.
            }
        }
    }

    /** [close] ended the wait; internal, never reaches the caller of [awaitCallback]. */
    private class ListenerClosedException(cause: Throwable?) : IOException("The redirect listener was closed", cause)

    override fun toString(): String = "LoopbackRedirectReceiver($redirectUri)"

    /** Accepts connections until the callback arrived. Runs on an IO thread. */
    private fun serve(validate: (String) -> CallbackResult): CallbackResult {
        while (true) {
            val socket = try {
                server.accept()
            } catch (e: SocketException) {
                // The socket was closed by cancellation, timeout or the owner; awaitCallback reports which.
                if (closed.get()) throw ListenerClosedException(e)
                throw e
            }
            accepted.set(socket)
            socket.use { connection ->
                // close() may have run between accept() and the set above and not seen this socket.
                if (closed.get()) throw ListenerClosedException(null)
                handle(connection, validate)?.let { return it }
            }
        }
    }

    /** Answers one connection. Returns the callback result when this was the callback, null otherwise. */
    private fun handle(connection: Socket, validate: (String) -> CallbackResult): CallbackResult? {
        val head = try {
            readHead(connection)
        } catch (_: IOException) {
            null
        }
        val request = head?.let(::parse)
        if (request == null) {
            respond(connection, 400, "Bad Request", FAILURE_PAGE)
            return null
        }
        val hosts = request.headers.filter { it.first == "host" }.map { it.second }
        when {
            hosts.size != 1 || hosts.single().lowercase() !in allowedHosts() -> {
                respond(connection, 400, "Bad Request", FAILURE_PAGE)
                return null
            }
            request.method != "GET" -> {
                respond(connection, 405, "Method Not Allowed", FAILURE_PAGE)
                return null
            }
            request.path != CALLBACK_PATH -> {
                respond(connection, 404, "Not Found", FAILURE_PAGE)
                return null
            }
        }
        val callbackUri = redirectUri + (request.query?.let { "?$it" } ?: "")
        val result = validate(callbackUri)
        if (result is CallbackResult.Success) {
            respond(connection, 200, "OK", SUCCESS_PAGE)
        } else {
            respond(connection, 400, "Bad Request", FAILURE_PAGE)
        }
        // Not this login's callback: a tab of an earlier login reloading its page, or another program on the device. It
        // does not hold the login's state, so it can never complete the login, and it must not end it either, however
        // malformed: anyone who can reach the port could cancel the user's login.
        if (!result.provesState) return null
        return result
    }

    private fun allowedHosts(): Set<String> = setOf("localhost:$port", "127.0.0.1:$port")

    private class Request(val method: String, val path: String, val query: String?, val headers: List<Pair<String, String>>)

    /** Origin-form request target only (`/path?query`); no absolute URIs, no fragments, no control characters. */
    private fun parse(head: String): Request? {
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val target = parts[1]
        if (!target.startsWith("/") || '#' in target || target.any { it.code <= 0x20 || it.code >= 0x7F }) return null
        val headers = ArrayList<Pair<String, String>>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            headers += line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }
        val query = target.substringAfter('?', missingDelimiterValue = "").takeIf { '?' in target }
        return Request(parts[0], target.substringBefore('?'), query, headers)
    }

    /** Reads the request line and headers, up to the empty line. Null when too long or not ASCII. */
    private fun readHead(connection: Socket): String? {
        val input = connection.getInputStream()
        // One deadline for the whole head: a client that drips bytes does not hold the listener longer than that.
        val deadline = System.nanoTime() + READ_TIMEOUT.inWholeNanoseconds
        val bytes = ArrayList<Byte>(512)
        while (bytes.size < MAX_HEAD_BYTES) {
            val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
            if (remainingMillis <= 0) return null
            connection.soTimeout = remainingMillis.toInt()
            val next = input.read()
            if (next < 0) return null
            if (next >= 0x80) return null
            bytes += next.toByte()
            val size = bytes.size
            if (size >= 4 && bytes[size - 4] == CR && bytes[size - 3] == LF && bytes[size - 2] == CR && bytes[size - 1] == LF) {
                return bytes.toByteArray().decodeToString(0, size - 4)
            }
        }
        return null
    }

    private fun respond(connection: Socket, status: Int, reason: String, page: String) {
        val body = page.encodeToByteArray()
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            // The page URL holds the code: no referrer, no external content, no framing, no sniffing.
            append("Referrer-Policy: no-referrer\r\n")
            append("Content-Security-Policy: default-src 'none'; frame-ancestors 'none'\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            connection.getOutputStream().apply {
                write(head.encodeToByteArray())
                write(body)
                flush()
            }
        } catch (_: IOException) {
            // The browser went away; the result does not depend on the page reaching it.
        }
    }

    public companion object {
        /** Longest request head accepted. */
        public const val MAX_HEAD_BYTES: Int = 8 * 1024

        /** How long one connection may take in total to send its request head. */
        public val READ_TIMEOUT: Duration = 10.seconds

        /** Default wait for the callback. */
        public val DEFAULT_TIMEOUT: Duration = 5.minutes

        private const val CALLBACK_PATH = "/"
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

        private const val SUCCESS_PAGE =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Login received</title></head>" +
                "<body><p>Login received. Close this window and return to the app to finish the login.</p></body></html>"
        private const val FAILURE_PAGE =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Login failed</title></head>" +
                "<body><p>This login could not be completed. Return to the app.</p></body></html>"

        /**
         * Binds the first free port of [ports] on 127.0.0.1. Throws [RedirectPortUnavailableException] when none
         * can be bound. [timeout] bounds [awaitCallback].
         */
        public fun bind(ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN, timeout: Duration = DEFAULT_TIMEOUT): LoopbackRedirectReceiver {
            require(ports.isNotEmpty()) { "At least one port is needed" }
            require(timeout.isPositive()) { "The timeout must be positive" }
            for (port in ports) {
                val server = ServerSocket()
                try {
                    // The platform default for SO_REUSEADDR is kept: on Linux and Android it lets a new login rebind
                    // while connections of the previous one sit in TIME_WAIT, and still refuses a port another socket
                    // listens on, so a taken port fails closed.
                    server.bind(InetSocketAddress(LOOPBACK, port.number), BACKLOG)
                    return LoopbackRedirectReceiver(server, timeout)
                } catch (_: BindException) {
                    server.close()
                } catch (e: IOException) {
                    server.close()
                    throw e
                }
            }
            throw RedirectPortUnavailableException(ports.map { it.number })
        }

        /** A [RedirectReceiverFactory] that calls [bind] for each login. */
        public fun factory(
            ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN,
            timeout: Duration = DEFAULT_TIMEOUT,
        ): RedirectReceiverFactory = RedirectReceiverFactory { bind(ports, timeout) }

        private const val BACKLOG = 8
    }
}
