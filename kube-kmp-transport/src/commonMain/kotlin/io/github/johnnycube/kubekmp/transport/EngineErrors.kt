package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlin.coroutines.cancellation.CancellationException

/**
 * Maps the exceptions of this platform's engines to [KubeException.Transport]. The engine factories live in
 * this module, so the knowledge of what their exceptions mean lives here too; the client asks [classify]
 * for everything it does not recognise itself.
 *
 * The result never carries the engine exception as cause: engine messages can contain URLs and, for some
 * engines, parts of a response, and what leaves the library must hold no body, header or token.
 */
@InternalKubeKmpApi
public object EngineErrors {
    private const val MAX_CAUSES = 16

    /**
     * The [KubeException] for [error], or null when it is not a transport failure (a bug, or a
     * [CancellationException], which is never classified). A [KubeException] anywhere in the cause chain wins:
     * engines carry decisions out of a TLS handshake that way, for example a CA pin mismatch.
     */
    public fun classify(error: Throwable): KubeException? {
        if (error is CancellationException) return null
        if (refusedByFence(error)) return null
        val related = related(error)
        related.firstOrNull { it is KubeException }?.let { return it as KubeException }
        val failure = platformFailure(related) ?: return null
        return KubeException.Transport(failure, "$failure (${error::class.simpleName})")
    }

    /**
     * True when the fence of a covered engine refused [error]'s request ([SendGates]): a request that neither reads
     * nor carries a writer's gate, or one without a mark. Nothing of it was sent. It is a fault of kube-kmp, never a
     * transport failure; callers report it as [IllegalStateException].
     */
    public fun refusedByFence(error: Throwable): Boolean =
        error !is CancellationException && io.github.johnnycube.kubekmp.transport.refusedByFence(error)

    /**
     * True when [error], a failure of an engine of this platform, proves that nothing of the request left the device:
     * the connection to the server could not be made, so the request was never written. Only then does the client send a
     * write again. On the JVM and Android: an unknown host, a refused connection, no route, or a timeout of the TCP
     * connect, as the outermost failure the engine reports, without a TLS failure in it (OkHttp and CIO connect before
     * they write, and OkHttp's `retryOnConnectionFailure` is off, so no failure of an earlier, sent attempt hides
     * under it). On iOS: `NSURLErrorCannotFindHost`, `NSURLErrorCannotConnectToHost` and `NSURLErrorDNSLookupFailed`,
     * which NSURLSession reports only for a connection it could not make; not `NSURLErrorNotConnectedToInternet`, which
     * it may report for a request under way when the network goes. False for everything else, a
     * [CancellationException] included: the request may have left.
     */
    public fun neverSent(error: Throwable): Boolean {
        if (error is CancellationException || refusedByFence(error)) return false
        return platformNeverSent(related(error))
    }

    /**
     * The HTTP answer of a WebSocket upgrade that [error] reports, or null when [error] is no refused upgrade.
     * Engines that hand the client the refused answer as a response (CIO) never get here; OkHttp fails the upgrade
     * instead and drops the answer, so the engines of `OkHttpEngineFactory` keep its start in the exception, and
     * for other OkHttp engines the status is taken from OkHttp's message, without body.
     */
    public fun upgradeRefusal(error: Throwable): UpgradeRefusal? {
        if (error is CancellationException) return null
        return platformUpgradeRefusal(related(error))
    }

    /**
     * [error], its causes and its suppressed exceptions, breadth first. Engines that try several addresses
     * (OkHttp: IPv6 then IPv4) throw the last failure and suppress the earlier ones, which may be the TLS
     * failure that matters.
     */
    private fun related(error: Throwable): List<Throwable> {
        val result = ArrayList<Throwable>()
        val queue = ArrayDeque<Throwable>().apply { add(error) }
        while (queue.isNotEmpty() && result.size < MAX_CAUSES) {
            val next = queue.removeFirst()
            if (result.any { it === next }) continue
            result += next
            next.cause?.let(queue::addLast)
            next.suppressedExceptions.forEach(queue::addLast)
        }
        return result
    }
}

/**
 * The platform part of [EngineErrors.classify]: engine exception types of this platform only. [related] is the
 * failure first, then its causes and suppressed exceptions.
 */
internal expect fun platformFailure(related: List<Throwable>): TransportFailure?

/** The platform part of [EngineErrors.neverSent]: [related] is the failure first, then its causes and suppressed ones. */
internal expect fun platformNeverSent(related: List<Throwable>): Boolean

/** The platform part of [EngineErrors.upgradeRefusal]. */
internal expect fun platformUpgradeRefusal(related: List<Throwable>): UpgradeRefusal?

/**
 * A WebSocket upgrade the server answered with [status] instead of `101 Switching Protocols`: an error of the API
 * server before the session started (403 without `create` on `pods/exec`, 404 for a missing pod), or 403 with an
 * empty body when the server accepts none of the offered subprotocols. [body] is the start of the answer, at most
 * [UPGRADE_REFUSAL_MAX_BODY_BYTES] (64 KiB), or null when the engine dropped it. It is the server's answer, untrusted, and never logged:
 * [toString] names its length only.
 */
@InternalKubeKmpApi
public class UpgradeRefusal(
    /** HTTP status of the answer. */
    public val status: Int,
    /** The start of the answer's body, or null. */
    public val body: String?,
) {
    override fun toString(): String = "UpgradeRefusal($status, ${body?.length ?: "no"} body chars)"
}

/** How much of a refused upgrade's body is kept: enough for a `Status`. */
internal const val UPGRADE_REFUSAL_MAX_BODY_BYTES: Long = 64L * 1024
