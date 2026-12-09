package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.update

/**
 * The last word on a request, asked where the engine lets it leave: after the engine's own queue, right before the
 * engine connects and writes it. The client asks a write's check before it hands the request to the engine; an engine
 * may still queue the request after that (the OkHttp dispatcher runs a limited number of calls per host). On an
 * engine that [covers], the client also opens a gate for the attempt and sends its id in [HEADER]; the engine asks
 * the gate when the request leaves its queue, fails the request without sending anything when the gate says no, and
 * removes the header in either case, so it never reaches the server.
 *
 * A covered engine is also a fence at run time. The client marks every request it sends with [API_HEADER]; the
 * engine lets a marked request leave only when it is a read ([isRead]: a GET without `Upgrade`, or a POST of one of
 * the three self-subject reviews) or when it carries a gate that says yes, and only the writer opens gates. Anything
 * else fails before it leaves, whatever code built it, so a write that dodges the source rules of the client (an
 * alias of a request type, a method or path built at run time, a branch no test takes) still cannot leave without
 * the writer. Requests without the mark, such as the OIDC client's on the same engines, pass untouched.
 *
 * The OkHttp engines of [OkHttpEngineFactory] are covered (on the JVM and Android). Darwin, the CIO engine of plain
 * http clusters and any engine built elsewhere are not: there the check before the engine is the last word on a write,
 * the client's source rules and its tests the only fence against a write outside the writer, and neither header may
 * be sent through them.
 */
@InternalKubeKmpApi
@OptIn(ExperimentalAtomicApi::class)
public object SendGates {
    /** The request header that carries the id of a gate. Never sent to a server. */
    public const val HEADER: String = "X-Kube-Kmp-Send-Gate"

    /**
     * The request header that marks a request of a Kubernetes client for the fence, with [apiMark] of the server's base
     * path as its value. Never sent to a server.
     */
    public const val API_HEADER: String = "X-Kube-Kmp-Api"

    /** The value of [API_HEADER] for a server whose paths start with [basePath] (empty, or starting with `/`). */
    public fun apiMark(basePath: String): String = "base=$basePath"

    /** The paths of the self-subject reviews, after the base path: the only POSTs a read sends. */
    private val REVIEW_PATHS = setOf(
        "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
        "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews",
        "/apis/authentication.k8s.io/v1/selfsubjectreviews",
    )

    /**
     * Whether a request marked with [mark] (the value of [API_HEADER]) may leave without a gate: a GET without an
     * `Upgrade` header, or a POST without query to exactly one of the self-subject review paths of the marked server.
     */
    public fun isRead(mark: String, method: String, encodedPath: String, query: String?, upgrade: Boolean): Boolean {
        if (!mark.startsWith("base=")) return false
        val base = mark.removePrefix("base=")
        return when (method) {
            "GET" -> !upgrade
            "POST" -> !upgrade && query == null && encodedPath.startsWith(base) && encodedPath.removePrefix(base) in REVIEW_PATHS
            else -> false
        }
    }

    private val next = AtomicLong(1)
    private val open = AtomicReference(emptyMap<String, () -> Boolean>())

    /** True when [engine] asks the gate named in [HEADER] when a request leaves its queue, and strips the header. */
    public fun covers(engine: Any): Boolean = engineAsksGates(engine)

    /**
     * Opens a gate for one request: [gate] is asked at most once, on the engine's thread, by the first request that
     * carries the returned id in [HEADER]. Asking it closes it, so a request sent again with the same id is refused.
     * It must be quick. Close the registration when the attempt is over, whether the gate was asked or not.
     */
    public fun open(gate: () -> Boolean): Registration {
        val id = "g" + next.fetchAndIncrement()
        open.update { it + (id to gate) }
        return Registration(id)
    }

    /**
     * Asks the gate [id] and closes it: false for a gate that is not open (closed, asked before, or never opened), and
     * for a gate that throws, so a request with a stale, reused or forged id is never sent.
     */
    internal fun pass(id: String): Boolean {
        var gate: (() -> Boolean)? = null
        open.update { gates ->
            gate = gates[id]
            gates - id
        }
        val taken = gate ?: return false
        return try {
            taken()
        } catch (e: Throwable) {
            false
        }
    }

    /** An open gate; [close] it when its attempt is over. */
    @InternalKubeKmpApi
    public class Registration internal constructor(
        /** The value of [HEADER] for the request of this gate. */
        public val id: String,
    ) : AutoCloseable {
        override fun close() {
            open.update { it - id }
        }
    }
}

/** True when the engine created by this platform's factory asks [SendGates] where requests leave its queue. */
internal expect fun engineAsksGates(engine: Any): Boolean
