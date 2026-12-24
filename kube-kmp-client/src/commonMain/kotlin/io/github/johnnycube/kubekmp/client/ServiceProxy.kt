package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.PathComponent
import io.github.johnnycube.kubekmp.core.ResourcePaths
import kotlin.jvm.JvmName
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A GET through the API server's proxy of a Service, for [KubeClient.serviceProxyGet]:
 * `GET /api/v1/namespaces/{namespace}/services/{[scheme:]service[:port]}/proxy{servicePath}`. The API server
 * forwards it to one ready endpoint of the Service; the answer is the workload's, not the API server's.
 *
 * Read only, and only this: the method is always GET, there is no body, and nothing here can name another proxy
 * target (a pod, a node) or another resource. [RawGet] and [KubeClient.get] still refuse every `proxy` segment.
 * Built only by [of], which validates everything before any request:
 * - [namespace] is a DNS-1123 label, the Service name a DNS-1035 label (what the API server accepts for a Service), the
 *   port a number from 1 to 65535 or a port name (IANA service name), the scheme `http` or `https`.
 * - The path the workload sees starts with `/`. Its segments are taken as text and encoded by the library: none may be
 *   empty (no `//`), `.` or `..`, or contain `%`, `\` or a control character. A `?` or `#` is part of a segment and
 *   encoded, never a query or a fragment: the query goes in `query`, as pairs that the library encodes. An absolute
 *   URL is refused (`https://h/x` has an empty segment).
 *
 * A request object without `equals` and `hashCode`, like [RawGet]: two of them are equal only as the same instance;
 * compare [path], [query] and the other properties when it matters.
 *
 * The caller needs `get` on `services/proxy` in the namespace. That permission reaches every path of every Service of
 * the namespace that the API server can reach, with the API server's network position: grant it with care.
 */
public class ServiceProxyGet private constructor(
    /** Namespace of the Service. */
    public val namespace: String,
    /** Name of the Service. */
    public val service: String,
    /**
     * Port of the Service, its name or its number as text. Null asks for the Service's unnamed port: that works for a
     * Service with one port without name, and answers [ServiceProxyFailure.NO_ENDPOINTS] for one whose ports have names.
     */
    public val port: String?,
    /** `http` or `https` towards the workload; null for the API server's default, `http`. */
    public val scheme: String?,
    /** The path the workload sees, encoded, starting with `/`. */
    public val servicePath: String,
    /** Query parameters, encoded by the client. */
    public val query: List<Pair<String, String>>,
    /** `Accept` header. */
    public val accept: String,
    /**
     * Largest body read, of an answer or of an error, set per call in [of]: [DEFAULT_MAX_BODY_BYTES] unless the caller
     * names another, at most [KubeLimits.MAX_BODY_BYTES] and the client's `TransportLimits.maxBodyBytes`.
     */
    public val maxBodyBytes: Long,
    /**
     * Longest time for the whole request and for silence on it, at most [MAX_TIMEOUT] ([MAX_TIMEOUT_SECONDS]); null for
     * the client's request and read timeouts.
     */
    public val timeout: Duration?,
) {
    /** The API server path of the request, encoded, without query. */
    public val path: String = proxyRoot(namespace, service, port, scheme).let { root ->
        if (servicePath == "/") "$root/" else root + servicePath
    }

    override fun toString(): String = "ServiceProxyGet($path)"

    public companion object {
        /**
         * Default of [maxBodyBytes]: 4 MiB. A Prometheus `query_range` answer takes about 30 bytes of JSON per point, so
         * this holds about 140,000 points: ten series at Prometheus's own limit of 11,000 points each, or ninety
         * series over a day at a 1-minute step. The answer is the workload's and untrusted, so the default stays far
         * below the client's 32 MiB. A caller that asks for more passes its own [maxBodyBytes] to [of], per call.
         */
        public const val DEFAULT_MAX_BODY_BYTES: Long = 4L * 1024 * 1024

        /** Largest [timeout] in seconds: 300, 5 minutes. The same as [MAX_TIMEOUT], as a constant that Java reads. */
        public const val MAX_TIMEOUT_SECONDS: Long = 300

        /**
         * Largest [timeout]: 5 minutes ([MAX_TIMEOUT_SECONDS]). The API server sets no time limit on a proxied request,
         * so a call that waits longer than this is better cut by the caller and asked again.
         */
        public val MAX_TIMEOUT: Duration = MAX_TIMEOUT_SECONDS.seconds

        /**
         * A GET of [path] (for example `/api/v1/query`) on [service] in [namespace], through [port] (a name such as
         * `web`, or a number such as `9090`; null for the API server's choice) and [scheme]. Throws
         * [InvalidPathException] for a name, port, scheme or path the class documentation does not allow, and
         * [IllegalArgumentException] for an empty query name, a [maxBodyBytes] that is not positive or above
         * [KubeLimits.MAX_BODY_BYTES], or a [timeout] that is not positive or above [MAX_TIMEOUT] (infinite included).
         */
        @JvmStatic
        @JvmName("of")
        public fun of(
            namespace: String,
            service: String,
            path: String = "/",
            query: List<Pair<String, String>> = emptyList(),
            port: String? = null,
            scheme: String? = null,
            accept: String = "*/*",
            maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
            timeout: Duration? = null,
        ): ServiceProxyGet {
            ResourcePaths.requireNamespace(namespace)
            requireServiceName(service)
            port?.let(::requirePort)
            if (scheme != null && scheme != "http" && scheme != "https") {
                throw InvalidPathException(PathComponent.SEGMENT, "the scheme must be http or https", scheme)
            }
            require(query.all { it.first.isNotEmpty() }) { "A query parameter needs a name" }
            require(maxBodyBytes in 1..KubeLimits.MAX_BODY_BYTES) { "maxBodyBytes must be from 1 to ${KubeLimits.MAX_BODY_BYTES}" }
            require(timeout == null || (timeout.isPositive() && timeout <= MAX_TIMEOUT)) {
                "timeout must be positive and at most $MAX_TIMEOUT"
            }
            return ServiceProxyGet(namespace, service, port, scheme, encodePath(path), query, checkAccept(accept), maxBodyBytes, timeout)
        }

        private const val SERVICE_NAME_MAX = 63
        private const val PORT_NAME_MAX = 15
        private const val PORT_MAX = 65535
        private val DNS_1035_LABEL = Regex("[a-z]([-a-z0-9]*[a-z0-9])?")
        private val PORT_NAME = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
        private val PORT_NUMBER = Regex("[1-9][0-9]{0,4}")

        private fun requireServiceName(name: String) {
            if (name.length > SERVICE_NAME_MAX || !DNS_1035_LABEL.matches(name)) {
                throw InvalidPathException(PathComponent.NAME, "a Service name must be a DNS-1035 label", name)
            }
        }

        private fun requirePort(port: String) {
            val number = PORT_NUMBER.matches(port) && port.toInt() <= PORT_MAX
            val name = port.length <= PORT_NAME_MAX && PORT_NAME.matches(port) && "--" !in port && port.any { it in 'a'..'z' }
            if (!number && !name) throw InvalidPathException(PathComponent.SEGMENT, "a port must be a number or a port name", port)
        }

        /** The path as the workload sees it, validated and encoded; `/` alone stays `/`, a trailing `/` stays. */
        private fun encodePath(path: String): String {
            if (!path.startsWith('/')) throw InvalidPathException(PathComponent.SEGMENT, "the path must start with /", path)
            if (path == "/") return path
            val trailing = path.endsWith('/')
            val segments = path.substring(1, if (trailing) path.length - 1 else path.length).split('/')
            for (segment in segments) {
                ResourcePaths.requireSegment(segment, PathComponent.SEGMENT)
                if ('\\' in segment) throw InvalidPathException(PathComponent.SEGMENT, "must not contain '\\'", segment)
            }
            return ResourcePaths.raw(segments) + if (trailing) "/" else ""
        }

        private fun proxyRoot(namespace: String, service: String, port: String?, scheme: String?): String {
            // The API server splits at `:`: one part is the name, two are name and port, three scheme, name and port.
            // So a scheme without port is `scheme:name:`, never `scheme:name`, which would name Service `scheme`.
            val target = when {
                scheme == null -> listOfNotNull(service, port).joinToString(":")
                else -> "$scheme:$service:${port.orEmpty()}"
            }
            return ResourcePaths.raw(listOf("api", "v1", "namespaces", namespace, "services", target, PROXY))
        }

        private fun checkAccept(accept: String): String {
            if (accept.isEmpty() || accept.any { it.code < 0x20 || it.code > 0x7E }) {
                throw InvalidPathException(PathComponent.SEGMENT, "Accept must be printable ASCII", accept)
            }
            return accept
        }

        private const val PROXY = "proxy"
    }
}

/**
 * Why the API server could not hand a [KubeClient.serviceProxyGet] to the workload, read with [serviceProxyFailure].
 * Everything else, a 403 for a caller without `get` on `services/proxy` aside, is the workload's own answer or a
 * failure of the connection to the API server.
 *
 * New reasons may be added; keep an `else` branch.
 */
public enum class ServiceProxyFailure {
    /**
     * The Service does not exist (404, `services "<name>" not found`). Kubernetes 1.34 to 1.37 answer so when the
     * request names a port number. Without one 1.34 to 1.36 do too, but 1.37 looks up endpoints only, and a missing Service
     * is [NO_ENDPOINTS] (seen on k3s). An older server may answer 404 `endpoints "<name>" not found`, read as this too.
     */
    SERVICE_NOT_FOUND,

    /**
     * The Service has no port of that number (503, `no service port <n> found for service ...`). A port name the
     * Service lacks is [NO_ENDPOINTS]: the API server looks names up among the endpoints.
     */
    PORT_NOT_FOUND,

    /**
     * No ready endpoint to forward to (503, `no endpoints available for service ...`): none is ready, or none has the
     * port name, or, on Kubernetes 1.37, the Service is missing and the request named no port number. Without a port the
     * API server looks for an unnamed port, so a Service whose ports all have names answers so too.
     */
    NO_ENDPOINTS,

    /**
     * The API server could not reach the endpoint it chose, or lost it during the answer (`error trying to reach
     * service: ...`): the workload is down, refuses the connection or the scheme, or a network policy keeps the API
     * server out.
     */
    UNREACHABLE,
}

/**
 * The [ServiceProxyFailure] of a failed [KubeClient.serviceProxyGet], or null when the answer is none of them. Read
 * from the code and the API server's message. The workload's own answer passes through the proxy unchanged, so a
 * workload can send a body that reads as one of these: show it as the likely cause, not as a proof.
 */
public val KubeException.Api.serviceProxyFailure: ServiceProxyFailure?
    get() {
        val message = status.message.orEmpty()
        return when {
            code == NOT_FOUND && MISSING_SERVICE.matches(message) -> ServiceProxyFailure.SERVICE_NOT_FOUND
            message.startsWith("no service port ") && " found for service " in message -> ServiceProxyFailure.PORT_NOT_FOUND
            message.startsWith("no endpoints available for service ") -> ServiceProxyFailure.NO_ENDPOINTS
            "error trying to reach service: " in message -> ServiceProxyFailure.UNREACHABLE
            else -> null
        }
    }

private const val NOT_FOUND = 404

/** The API server's 404 for a Service, or for its endpoints, which it may look up without the Service unless a port number is given. */
private val MISSING_SERVICE = Regex("""(services|endpoints) "[a-z]([-a-z0-9]*[a-z0-9])?" not found""")
