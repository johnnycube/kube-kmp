package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

/**
 * The last word on a request, asked where the engine lets it leave: after the engine's own queue, right before the
 * engine connects and writes it. The client asks a write's check before it hands the request to the engine; an engine
 * may still queue the request after that (the OkHttp dispatcher runs a limited number of calls per host). On an
 * engine that [covers], the client also opens a gate for the attempt and sends its id in [HEADER]; the engine asks
 * the gate when the request leaves its queue, fails the request without sending anything when the gate says no, and
 * removes the header in either case, so it never reaches the server.
 *
 * A covered engine is also a fence at run time, and it fails closed. A request leaves it only
 * - with a gate that says yes (only the writer opens gates);
 * - with the mark of a Kubernetes client ([apiMark]), as a read: a GET without `Upgrade` or a method override that
 *   reaches no `exec`, `attach`, `portforward` or `proxy` (judged on the decoded path), or a POST without query whose
 *   encoded path is exactly the marked base path and one of the three self-subject review paths;
 * - with the mark of a Service proxy read ([serviceProxyMark]), as a GET without `Upgrade` or a method override whose
 *   decoded path is the marked base path, then `api/v1/namespaces/<ns>/services/<service>/proxy`, then segments of
 *   which none is `.` or `..`: the one read that reaches a workload, and only through a Service;
 * - with the mark of the OIDC client ([oidcMark]), as a GET or a form POST (`application/x-www-form-urlencoded`)
 *   without `Upgrade`, a bearer token in any `Authorization` value, a cookie or a method override, on an engine
 *   without a client certificate.
 * Anything else fails before it leaves, unmarked requests included, so a request built around the client's own
 * HttpClient (another HttpClient on its engine, a pipeline step that drops the mark, OkHttp called directly) cannot
 * write. Each mark carries a random value of this process that only [apiMark], [serviceProxyMark] and [oidcMark]
 * hand out, so a mark is not forged by writing its header. Code that may call this object can still mark a request or
 * open a gate: the fence holds against what code outside the reviewed lines of the client does, not against those
 * lines, and the client's source rules keep the OIDC mark out of the client.
 *
 * The OkHttp engines of [OkHttpEngineFactory] are covered (on the JVM and Android), as the factory returns them: code
 * that changes such an engine's Ktor configuration afterwards (`preconfigured`, `config { }`) can build its clients
 * without the interceptor, and then nothing is fenced. Darwin, the CIO engine of plain
 * http clusters and any engine built elsewhere are not: there the check before the engine is the last word on a write,
 * the client's source rules and its tests the only fence against a write outside the writer, and none of these
 * headers may be sent through them.
 */
@InternalKubeKmpApi
@OptIn(ExperimentalAtomicApi::class)
public object SendGates {
    /** The request header that carries the id of a gate. Never sent to a server. */
    public const val HEADER: String = "X-Kube-Kmp-Send-Gate"

    /** The request header that carries the mark of a client, [apiMark] or [oidcMark]. Never sent to a server. */
    public const val MARK_HEADER: String = "X-Kube-Kmp-Mark"

    private val apiToken = newGateToken()
    private val proxyToken = newGateToken()
    private val oidcToken = newGateToken()

    /** The mark of a Kubernetes client of a server whose paths start with [basePath] (empty, or starting with `/`). */
    public fun apiMark(basePath: String): String = "api $apiToken base=$basePath"

    /**
     * The mark of a GET through the Service proxy, of a Kubernetes client of a server whose paths start with [basePath]
     * (`KubeClient.serviceProxyGet`, and nothing else).
     */
    public fun serviceProxyMark(basePath: String): String = "proxy $proxyToken base=$basePath"

    /** The mark of the OIDC client. Never used by a Kubernetes client. */
    public fun oidcMark(): String = "oidc $oidcToken"

    /** The paths of the self-subject reviews, after the base path: the only POSTs a read sends. */
    private val REVIEW_PATHS = setOf(
        "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
        "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews",
        "/apis/authentication.k8s.io/v1/selfsubjectreviews",
    )

    /** A bearer token among the credentials of one `Authorization` value. */
    private val BEARER = Regex("""(^|[\s,])bearer(\s|$)""", RegexOption.IGNORE_CASE)

    private const val FORM = "application/x-www-form-urlencoded"

    /** Subresources that reach into a pod or a node, where even a GET can change things. */
    private val NOT_READ = setOf("exec", "attach", "portforward", "proxy")

    /** Headers that ask a server to take a request for another method. */
    private val METHOD_OVERRIDES = listOf("X-HTTP-Method-Override", "X-HTTP-Method", "X-Method-Override")

    /**
     * Whether a request without a gate may leave: [mark] is the value of [MARK_HEADER] or null, [pathSegments] the
     * decoded segments of its path, [encodedPath] its path as sent, [headers] every value of a header, [contentTypes]
     * the media types its body declares (in the body and in `Content-Type`), [withClientCertificate] whether the
     * engine presents a client certificate.
     */
    public fun allows(
        mark: String?,
        method: String,
        pathSegments: List<String>,
        encodedPath: String,
        query: String?,
        headers: (String) -> List<String>,
        contentTypes: List<String>,
        withClientCertificate: Boolean,
    ): Boolean {
        if (mark == null || headers("Upgrade").isNotEmpty()) return false
        val overridden = METHOD_OVERRIDES.any { headers(it).isNotEmpty() }
        // A server decodes the path before it routes it: an encoded slash is a slash to it.
        val segments = pathSegments.joinToString("/").split('/').filter { it.isNotEmpty() }
        val parts = mark.split(' ', limit = 3)
        return when {
            parts.size == 3 && parts[0] == "api" && parts[1] == apiToken && parts[2].startsWith("base=") -> {
                val base = parts[2].removePrefix("base=").split('/').filter { it.isNotEmpty() }
                when (method) {
                    "GET" -> !overridden && !reachesIntoAPodOrNode(segments, base)
                    // As sent, not decoded: no encoded slash, no encoded letter, no empty segment.
                    "POST" -> query == null && REVIEW_PATHS.any { encodedPath == parts[2].removePrefix("base=").trimEnd('/') + it }
                    else -> false
                }
            }
            parts.size == 3 && parts[0] == "proxy" && parts[1] == proxyToken && parts[2].startsWith("base=") -> {
                val base = parts[2].removePrefix("base=").split('/').filter { it.isNotEmpty() }
                method == "GET" && !overridden && readsThroughAServiceProxy(segments, base)
            }
            parts.size == 2 && parts[0] == "oidc" && parts[1] == oidcToken ->
                !withClientCertificate && !overridden && headers("Cookie").isEmpty() &&
                    headers("Authorization").none { BEARER.containsMatchIn(it) } &&
                    when (method) {
                        "GET" -> contentTypes.isEmpty()
                        "POST" -> contentTypes.isNotEmpty() &&
                            contentTypes.all { it.substringBefore(';').trim().equals(FORM, ignoreCase = true) }
                        else -> false
                    }
            else -> false
        }
    }

    /**
     * True for a path that names `exec`, `attach`, `portforward` or `proxy` where the API server routes to a
     * subresource or a proxy: after the group version, as the first segment (old proxy paths), as the third
     * (`namespaces/<ns>/proxy`, a subresource of a cluster object) or the fifth (a subresource of a namespaced object).
     * Paths outside the base path are judged as a whole, since the server behind them is not known.
     */
    private fun reachesIntoAPodOrNode(segments: List<String>, base: List<String>): Boolean {
        if (segments.size < base.size || segments.subList(0, base.size) != base) return segments.any { it in NOT_READ }
        val rest = segments.drop(base.size)
        val version = when (rest.firstOrNull()) {
            "api" -> 2
            "apis" -> 3
            else -> return rest.any { it in NOT_READ }
        }
        val inVersion = rest.drop(version)
        return listOf(0, 2, 4).any { inVersion.getOrNull(it) in NOT_READ }
    }

    /**
     * True for `api/v1/namespaces/<ns>/services/[scheme:]<service>[:port]/proxy` after the base path and anything after
     * it, with a DNS-1123 label as namespace, a DNS-1035 label as Service name, and no `.` or `..` segment anywhere: the
     * API server hands what follows `proxy` to an endpoint of the Service.
     */
    private fun readsThroughAServiceProxy(segments: List<String>, base: List<String>): Boolean {
        if (segments.size < base.size + SERVICE_PROXY_SEGMENTS || segments.subList(0, base.size) != base) return false
        if (segments.any { it == "." || it == ".." }) return false
        val rest = segments.drop(base.size)
        val prefix = rest[0] == "api" && rest[1] == "v1" && rest[2] == "namespaces" && rest[4] == "services" && rest[6] == "proxy"
        return prefix && isLabel(rest[3], DNS_1123_LABEL) && isLabel(serviceName(rest[5]) ?: return false, DNS_1035_LABEL)
    }

    /** The name in `[scheme:]name[:port]`, split as the API server does: two parts are name and port, three scheme too. */
    private fun serviceName(target: String): String? {
        val parts = target.split(':')
        return when (parts.size) {
            1, 2 -> parts[0]
            3 -> parts[1]
            else -> null
        }
    }

    private fun isLabel(value: String, label: Regex): Boolean = value.length <= LABEL_MAX && label.matches(value)

    /** The segments of `api/v1/namespaces/<ns>/services/<service>/proxy`. */
    private const val SERVICE_PROXY_SEGMENTS = 7
    private const val LABEL_MAX = 63
    private val DNS_1123_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
    private val DNS_1035_LABEL = Regex("[a-z]([-a-z0-9]*[a-z0-9])?")

    private val open = AtomicReference(emptyMap<String, () -> Boolean>())

    /** True when [engine] asks the gate named in [HEADER] when a request leaves its queue, and strips the header. */
    public fun covers(engine: Any): Boolean = engineAsksGates(engine)

    /**
     * Opens a gate for one request: [gate] is asked at most once, on the engine's thread, by the first request that
     * carries the returned id in [HEADER]. Asking it closes it, so a request sent again with the same id is refused.
     * The id is random. It must be quick. Close the registration when the attempt is over, whether the gate was asked
     * or not.
     */
    public fun open(gate: () -> Boolean): Registration {
        val id = newGateToken()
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

/** A random value for a gate or a mark: 128 bits from this platform's secure random source, as hex. */
internal expect fun newGateToken(): String

/** True when [error] or one of its causes is a request the fence of [SendGates] refused; nothing of it was sent. */
internal expect fun refusedByFence(error: Throwable): Boolean
