package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedSelectorException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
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
         * list `http://localhost:8000` and `http://localhost:18000`, so they work unchanged. Read-only, also through a
         * cast: every login of the process that names no ports uses this list.
         */
        public val KUBELOGIN: List<LoopbackPort> = object : AbstractList<LoopbackPort>() {
            private val ports = listOf(KUBELOGIN_PRIMARY, KUBELOGIN_SECONDARY)

            override val size: Int get() = ports.size

            override fun get(index: Int): LoopbackPort = ports[index]
        }
    }
}

/**
 * The loopback redirect of RFC 8252 section 7.3 on the JVM and Android: a minimal HTTP listener that receives the
 * one browser redirect of a login.
 *
 * Exists because a login listener is an open port on the device, so it does only what the protocol needs:
 * - It binds the loopback addresses only, never all interfaces, so nothing on the network can reach it. The redirect
 *   URI names `localhost`, as kubelogin does: `http://localhost:<port>` without path, so registrations made for
 *   kubelogin work unchanged. `localhost` is `127.0.0.1` and `::1`, and a browser may try either first, so it binds both
 *   on the same port: a port that another program holds on one of them counts as taken, or that program could get the
 *   code. Where Java cannot bind `::1` (no IPv6, or `java.net.preferIPv4Stack`), it is `127.0.0.1` alone.
 * - It binds before the browser opens and fails closed with [RedirectPortUnavailableException] when no port
 *   is free: a login whose redirect another program may get does not start.
 * - It accepts exactly one `GET /` whose `Host` header names a loopback host and this port (a DNS rebinding page
 *   cannot pass), hands it to the validator (`PendingAuthorization.validateCallback`, which checks the state
 *   before the code is used), answers with a static page that reflects nothing of the request, and closes.
 *   Other requests (another path or method, a foreign `Host`, malformed HTTP) get a static error and do not
 *   count; after the callback nothing more is accepted.
 * - It serves up to 16 connections side by side, so one that sends nothing (a browser's connection ahead
 *   of use, another program) does not hold up the callback. When one more comes, the oldest is closed.
 * - [awaitCallback] fails with [IllegalStateException] when [close] ends the wait, as `AppLinkRedirects` does. The
 *   failure goes to the caller of [awaitCallback] only, never to a thread's uncaught handler.
 * - Request heads are limited to [MAX_HEAD_BYTES] and must arrive within [READ_TIMEOUT] in total; the whole wait ends
 *   after the receiver's timeout (5 minutes by default) with [RedirectTimeoutException]. Cancellation and the timeout
 *   close the listener and its connections at once, also while the caller's dispatcher is busy.
 *
 * Construct it with [bind] or through [factory].
 */
public class LoopbackRedirectReceiver private constructor(
    private val listeners: List<ServerSocketChannel>,
    private val selector: Selector,
    /** The bound port. */
    public val port: Int,
    private val timeout: Duration,
) : RedirectReceiver {
    private val closed = AtomicBoolean(false)
    private val used = AtomicBoolean(false)

    /** The connections that have not sent their request yet, oldest first. Only the thread in [serve] touches it. */
    private val connections = ArrayDeque<Connection>()

    override val redirectUri: String = "http://localhost:$port"

    override suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult {
        check(used.compareAndSet(false, true)) { "awaitCallback may be called once" }
        try {
            return withTimeoutOrNull(timeout) {
                try {
                    // A cancel and the timeout interrupt the thread, which wakes the selector; serve closes everything there.
                    runInterruptible(Dispatchers.IO) { serve(validate) }
                } catch (e: ListenerClosedException) {
                    // Closed because of the timeout or cancellation: report that, not the socket error.
                    currentCoroutineContext().ensureActive()
                    // Closed by its owner while waiting: the same failure as AppLinkRedirects, not a socket error.
                    throw IllegalStateException("The redirect receiver was closed", e)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw e
                }
            } ?: throw RedirectTimeoutException(timeout)
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.forEach { it.closeQuietly() }
        // Wakes the thread in serve and lets go of the ports: a channel in a selector stays open until that is done.
        selector.closeQuietly()
    }

    /** [close] ended the wait; internal, never reaches the caller of [awaitCallback]. */
    private class ListenerClosedException(cause: Throwable?) : IOException("The redirect listener was closed", cause)

    override fun toString(): String = "LoopbackRedirectReceiver($redirectUri)"

    /** Serves connections until the callback arrived. Blocks one IO thread, and closes everything when it ends. */
    private fun serve(validate: (String) -> CallbackResult): CallbackResult {
        try {
            while (true) {
                selector.select(untilNextDeadline())
                if (Thread.interrupted()) throw InterruptedException()
                if (closed.get()) throw ListenerClosedException(null)
                selector.selectedKeys().clear()
                // The waiting connections before the new ones: they are few, and a read of a silent one costs nothing.
                for (connection in connections.toList()) advance(connection, validate)?.let { return it }
                for (listener in listeners) accept(listener, validate)?.let { return it }
            }
        } catch (e: ClosedSelectorException) {
            throw ListenerClosedException(e)
        } catch (e: IOException) {
            // An interrupt closes the channel it meets in a call: that is the cancellation, not a failure of the socket.
            if (Thread.interrupted()) throw InterruptedException()
            if (closed.get()) throw ListenerClosedException(e)
            throw e
        } finally {
            connections.forEach { it.channel.closeQuietly() }
            connections.clear()
            close()
        }
    }

    /** Milliseconds until the first connection is given up; 0, which is no limit, without connections. */
    private fun untilNextDeadline(): Long {
        val oldest = connections.firstOrNull() ?: return 0
        return ((oldest.deadline - System.nanoTime()) / NANOS_PER_MILLI).coerceAtLeast(1)
    }

    /** Takes the connections that wait at [listener], a bounded number so that a flood of them does not keep [serve] here. */
    private fun accept(listener: ServerSocketChannel, validate: (String) -> CallbackResult): CallbackResult? {
        repeat(MAX_CONNECTIONS) {
            val channel = listener.accept() ?: return null
            val connection = Connection(channel, System.nanoTime() + READ_TIMEOUT.inWholeNanoseconds)
            // Before anything can end the wait: serve closes what is in the list.
            connections.addLast(connection)
            if (connections.size > MAX_CONNECTIONS) {
                val oldest = connections.first()
                // Its request may have arrived in the meantime.
                advance(oldest, validate)?.let { return it }
                if (connections.remove(oldest)) oldest.channel.closeQuietly()
            }
            channel.configureBlocking(false)
            channel.register(selector, SelectionKey.OP_READ)
            advance(connection, validate)?.let { return it }
        }
        return null
    }

    /** Reads what [connection] sent, and answers and closes it when that is a request, or never will be one. */
    private fun advance(connection: Connection, validate: (String) -> CallbackResult): CallbackResult? {
        if (!connection.read() && System.nanoTime() < connection.deadline) return null
        connections.remove(connection)
        return try {
            handle(connection, validate)
        } finally {
            connection.channel.closeQuietly()
        }
    }

    /** One browser connection and what it sent so far. */
    private class Connection(val channel: SocketChannel, val deadline: Long) {
        private val bytes = ByteBuffer.allocate(MAX_HEAD_BYTES)
        private var scanned = 0

        /** The request line and the headers, once they are complete; null before, and for good when they are no request. */
        var head: String? = null
            private set

        /** Takes what is there without waiting. True when nothing more is needed: the head is complete, or can never be. */
        fun read(): Boolean {
            while (true) {
                val count = try {
                    channel.read(bytes)
                } catch (_: IOException) {
                    return true
                }
                while (scanned < bytes.position()) {
                    if (bytes[scanned] < 0) return true // Not ASCII.
                    scanned++
                    if (endsHead()) {
                        head = bytes.array().decodeToString(0, scanned - HEAD_END.size)
                        return true
                    }
                }
                if (count < 0 || !bytes.hasRemaining()) return true
                if (count == 0) return false
            }
        }

        private fun endsHead(): Boolean =
            scanned >= HEAD_END.size && HEAD_END.indices.all { bytes[scanned - HEAD_END.size + it] == HEAD_END[it] }
    }

    /** Answers one connection. Returns the callback result when this was the callback, null otherwise. */
    private fun handle(connection: Connection, validate: (String) -> CallbackResult): CallbackResult? {
        val request = connection.head?.let(::parse)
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

    private fun allowedHosts(): Set<String> = setOf("localhost:$port", "127.0.0.1:$port", "[::1]:$port")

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

    private fun respond(connection: Connection, status: Int, reason: String, page: String) {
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
            // The page is far smaller than any send buffer, so it goes out in one write; a peer that does not even take that
            // does not get it, and does not hold up the others.
            val response = ByteBuffer.wrap(head.encodeToByteArray() + body)
            do {
                val count = connection.channel.write(response)
            } while (count > 0 && response.hasRemaining())
        } catch (_: IOException) {
            // The browser went away; the result does not depend on the page reaching it.
        }
    }

    public companion object {
        /** Longest request head accepted. */
        public const val MAX_HEAD_BYTES: Int = 8 * 1024

        /** How long one connection may take in total to send its request head. */
        public val READ_TIMEOUT: Duration = 10.seconds

        /** How many connections are served side by side; one more closes the oldest. */
        private const val MAX_CONNECTIONS: Int = 16

        /** Default wait for the callback. */
        public val DEFAULT_TIMEOUT: Duration = 5.minutes

        private const val CALLBACK_PATH = "/"
        private const val NANOS_PER_MILLI = 1_000_000L
        private val HEAD_END = "\r\n\r\n".encodeToByteArray()
        private val LOOPBACK_V4: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))
        private val LOOPBACK_V6: InetAddress = InetAddress.getByAddress("localhost", ByteArray(16).also { it[15] = 1 })

        private const val SUCCESS_PAGE =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Login received</title></head>" +
                "<body><p>Login received. Close this window and return to the app to finish the login.</p></body></html>"
        private const val FAILURE_PAGE =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Login failed</title></head>" +
                "<body><p>This login could not be completed. Return to the app.</p></body></html>"

        /**
         * Binds the first port of [ports] that is free on every loopback address. Throws
         * [RedirectPortUnavailableException] when there is none. [timeout] bounds [awaitCallback].
         */
        public fun bind(ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN, timeout: Duration = DEFAULT_TIMEOUT): LoopbackRedirectReceiver {
            require(ports.isNotEmpty()) { "At least one port is needed" }
            require(timeout.isPositive()) { "The timeout must be positive" }
            val addresses = if (canBind(LOOPBACK_V6)) listOf(LOOPBACK_V4, LOOPBACK_V6) else listOf(LOOPBACK_V4)
            for (port in ports) {
                // The system picks an ephemeral port that is free on the first address; the second may need another try.
                repeat(if (port is LoopbackPort.Ephemeral) EPHEMERAL_TRIES else 1) {
                    listen(addresses, port.number)?.let { return receiver(it, timeout) }
                }
            }
            throw RedirectPortUnavailableException(ports.map { it.number })
        }

        /** Listeners on one port of all [addresses], or null when the port is taken on one of them. */
        private fun listen(addresses: List<InetAddress>, wanted: Int): List<ServerSocketChannel>? {
            val listeners = ArrayList<ServerSocketChannel>()
            var bound = false
            try {
                var port = wanted
                for (address in addresses) {
                    val listener = ServerSocketChannel.open().also { listeners += it }
                    // The platform default for SO_REUSEADDR is kept: on Linux and Android it lets a new login rebind
                    // while connections of the previous one sit in TIME_WAIT, and still refuses a port another socket
                    // listens on, so a taken port fails closed.
                    listener.bind(InetSocketAddress(address, port), BACKLOG)
                    port = listener.socket().localPort
                }
                bound = true
                return listeners
            } catch (_: BindException) {
                return null
            } finally {
                if (!bound) listeners.forEach { it.closeQuietly() }
            }
        }

        private fun receiver(listeners: List<ServerSocketChannel>, timeout: Duration): LoopbackRedirectReceiver {
            var selector: Selector? = null
            var ready = false
            try {
                val opened = Selector.open().also { selector = it }
                for (listener in listeners) {
                    listener.configureBlocking(false)
                    listener.register(opened, SelectionKey.OP_ACCEPT)
                }
                ready = true
                return LoopbackRedirectReceiver(listeners, opened, listeners.first().socket().localPort, timeout)
            } finally {
                if (!ready) {
                    listeners.forEach { it.closeQuietly() }
                    selector?.closeQuietly()
                }
            }
        }

        /** Whether this machine and this JVM have [address]: any port of it can be bound. */
        private fun canBind(address: InetAddress): Boolean = try {
            ServerSocketChannel.open().use { it.bind(InetSocketAddress(address, 0)) }
            true
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            // UnsupportedAddressTypeException: a JVM that was told to use IPv4 only.
            false
        }

        private fun AutoCloseable.closeQuietly() {
            try {
                close()
            } catch (_: IOException) {
                // Closing what is already gone has nothing left to release.
            }
        }

        /** A [RedirectReceiverFactory] that calls [bind] for each login. */
        public fun factory(
            ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN,
            timeout: Duration = DEFAULT_TIMEOUT,
        ): RedirectReceiverFactory = RedirectReceiverFactory { bind(ports, timeout) }

        private const val BACKLOG = 50
        private const val EPHEMERAL_TRIES = 10
    }
}
