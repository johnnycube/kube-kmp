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
 * engines, parts of a response (security review, requirement 17).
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
        val related = related(error)
        related.firstOrNull { it is KubeException }?.let { return it as KubeException }
        val failure = platformFailure(related) ?: return null
        return KubeException.Transport(failure, "$failure (${error::class.simpleName})")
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
