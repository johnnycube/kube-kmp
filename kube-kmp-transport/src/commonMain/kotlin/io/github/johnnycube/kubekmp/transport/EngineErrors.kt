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
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSES) {
            if (current is KubeException) return current
            current = current.cause
            depth++
        }
        val failure = platformFailure(error) ?: return null
        return KubeException.Transport(failure, "$failure (${error::class.simpleName})")
    }
}

/** The platform part of [EngineErrors.classify]: engine exception types of this platform only. */
internal expect fun platformFailure(error: Throwable): TransportFailure?
