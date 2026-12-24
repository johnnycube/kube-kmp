package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.UrlProblem
import io.github.johnnycube.kubekmp.core.WebUrl

/**
 * Thrown when a server URL is not acceptable as an API server endpoint. The URL itself is not echoed, because
 * it may carry userinfo. When core's `WebUrl` parser rejected the text, [urlProblem] is its code and the
 * [InvalidUrlException] is the cause. A rule of the transport may get a code later.
 */
public class InvalidServerUrlException(
    /** Why the URL was rejected. */
    public val reason: String,
    /** The problem as a code, or null when there is none for it; [reason] says it in words in any case. */
    public val urlProblem: UrlProblem? = null,
    cause: Throwable? = null,
) : IllegalArgumentException("Invalid server URL: $reason", cause)

/**
 * The API server of one cluster, as the transport uses it: scheme, host, port and a base path that request
 * paths are appended to.
 *
 * This is not a general URL type. Parsing and canonical origins live in core: [parse] delegates the syntax to
 * `WebUrl.parse`, [fromWebUrl] takes an already parsed `WebUrl` (for example from the kubeconfig import), and
 * [of] takes parts such as a `ServerOrigin` plus base path. All three then apply the transport rules below.
 * The canonical form is `WebUrl`'s: lowercase scheme and host, IPv6 addresses in brackets, the effective port;
 * [origin] gives the matching `ServerOrigin` for allow-list checks.
 *
 * Rules (security review, findings 15 and transport requirements 10, 11 and 13), on top of `WebUrl`'s syntax:
 * - `https` only. `http` needs `allowInsecureHttp = true`, an explicit consumer opt-in per cluster, and such
 *   an endpoint never receives credentials.
 * - No userinfo, no query, no fragment. Host names are ASCII DNS names (IDN must be punycode, no `_`,
 *   no dot at the end) or IP addresses; port 1 to 65535.
 * - A base path such as `/k8s/clusters/c-1` (Rancher) is kept. Request paths are appended to it with
 *   [url], never resolved against it, so `..` or an absolute URL cannot escape it. Base path segments may
 *   only use `[A-Za-z0-9-._~]`, must not be empty and must not be dot segments.
 */
public class ServerEndpoint private constructor(
    /** `https` or, with opt-in, `http`. */
    public val scheme: String,
    /** Lowercase host name, IPv4 address, or IPv6 address in brackets. */
    public val host: String,
    /** Port, explicit or the scheme default. */
    public val port: Int,
    /** Base path without trailing slash, empty when the server sits at the root. */
    public val basePath: String,
) {
    /** True for `https`. Only https endpoints receive credentials. */
    public val isHttps: Boolean get() = scheme == "https"

    /** The canonical origin without a CA fingerprint, for `ServerAllowList` checks after the engine pinned the CA. */
    public val origin: ServerOrigin get() = ServerOrigin.of(scheme, host, port)

    /** True when [host] is an IP address. Engines verify it against IP SANs, never against DNS names. */
    public val isIpAddress: Boolean get() = host.startsWith("[") || IPV4.matches(host)

    /** `scheme://host[:port]` with the default port left out; the same text as `ServerOrigin.endpoint`. */
    public val originUrl: String
        get() {
            val defaultPort = if (isHttps) HTTPS_PORT else HTTP_PORT
            return if (port == defaultPort) "$scheme://$host" else "$scheme://$host:$port"
        }

    /**
     * The absolute URL for [pathAndQuery], which must be an absolute path as built by `ResourcePaths`
     * (optionally with a query from `withQuery`). The path is appended to [basePath], never resolved.
     */
    public fun url(pathAndQuery: String): String {
        require(pathAndQuery.startsWith("/") && !pathAndQuery.startsWith("//")) { "path must be absolute and start with a single '/'" }
        require(pathAndQuery.none { it.code < 0x21 || it.code == 0x7F }) { "path must not contain spaces or control characters" }
        return originUrl + basePath + pathAndQuery
    }

    override fun equals(other: Any?): Boolean =
        other is ServerEndpoint && other.scheme == scheme && other.host == host && other.port == port && other.basePath == basePath

    override fun hashCode(): Int = ((scheme.hashCode() * 31 + host.hashCode()) * 31 + port) * 31 + basePath.hashCode()

    /** The base URL. Never contains credentials, because userinfo is rejected. */
    override fun toString(): String = originUrl + basePath

    public companion object {
        private const val HTTPS_PORT = 443
        private const val HTTP_PORT = 80
        private const val MAX_PORT = 65535
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        private val HOST_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
        private val BASE_SEGMENT = Regex("[A-Za-z0-9._~-]+")
        private val IPV6 = Regex("[0-9a-f:.]+")

        /**
         * Builds an endpoint from parts, for example those of a parsed `WebUrl`. [basePath] is empty or starts
         * with `/`. Throws [InvalidServerUrlException] when a part breaks the rules in the class documentation.
         */
        public fun of(scheme: String, host: String, port: Int, basePath: String = "", allowInsecureHttp: Boolean = false): ServerEndpoint {
            val canonicalScheme = checkScheme(scheme, allowInsecureHttp)
            val canonicalHost = host.lowercase()
            if (canonicalHost.startsWith("[")) {
                val inner = canonicalHost.removePrefix("[").removeSuffix("]")
                if (!canonicalHost.endsWith("]") || !IPV6.matches(inner) || inner.count { it == ':' } < 2) {
                    throw InvalidServerUrlException("malformed IPv6 address")
                }
            } else {
                validateHost(canonicalHost)
            }
            if (port !in 1..MAX_PORT) throw InvalidServerUrlException("port must be 1 to 65535")
            if (basePath.isNotEmpty() && !basePath.startsWith("/")) throw InvalidServerUrlException("base path must start with '/'")
            return ServerEndpoint(canonicalScheme, canonicalHost, port, parseBasePath(basePath))
        }

        private fun checkScheme(scheme: String, allowInsecureHttp: Boolean): String = when (val lower = scheme.lowercase()) {
            "https" -> lower
            "http" -> if (allowInsecureHttp) lower else throw InvalidServerUrlException("http needs an explicit opt-in")
            else -> throw InvalidServerUrlException("scheme must be https")
        }

        /**
         * Builds an endpoint from a canonical [origin] (its CA fingerprint is ignored here; pinning is part of
         * [TlsConfig]) and a [basePath], for example `ImportReport`'s `server.origin` and `server.basePath`.
         */
        public fun of(origin: ServerOrigin, basePath: String = "", allowInsecureHttp: Boolean = false): ServerEndpoint =
            of(origin.scheme, origin.host, origin.port, basePath, allowInsecureHttp)

        /**
         * Builds an endpoint from a parsed [url]. Rejects user info, a query and a fragment, then applies the
         * rules in the class documentation. Throws [InvalidServerUrlException].
         */
        public fun fromWebUrl(url: WebUrl, allowInsecureHttp: Boolean = false): ServerEndpoint {
            if (url.hasUserInfo) throw InvalidServerUrlException("must not contain userinfo")
            if (url.query != null) throw InvalidServerUrlException("must not have a query")
            if (url.fragment != null) throw InvalidServerUrlException("must not have a fragment")
            return of(url.scheme, url.host, url.port, url.path, allowInsecureHttp)
        }

        /**
         * Parses [url] with `WebUrl.parse` and applies [fromWebUrl]. Throws [InvalidServerUrlException], with
         * [InvalidServerUrlException.urlProblem] set when the syntax was rejected. [allowInsecureHttp] is the
         * explicit per-cluster opt-in for `http`.
         */
        public fun parse(url: String, allowInsecureHttp: Boolean = false): ServerEndpoint {
            val parsed = try {
                WebUrl.parse(url)
            } catch (e: InvalidUrlException) {
                throw InvalidServerUrlException(e.problem.name.lowercase().replace('_', ' '), e.problem, e)
            }
            return fromWebUrl(parsed, allowInsecureHttp)
        }

        private fun validateHost(host: String) {
            if (host.isEmpty()) throw InvalidServerUrlException("no host")
            if (IPV4.matches(host)) {
                if (host.split('.').any { it.toInt() > 255 }) throw InvalidServerUrlException("malformed IPv4 address")
                return
            }
            // A dot at the end is refused, as `WebUrl` and `ServerOrigin` always did: `origin` would throw for such a host.
            val labels = host.split('.')
            if (host.length > 253 || labels.any { it.length > 63 || !HOST_LABEL.matches(it) }) {
                throw InvalidServerUrlException("host must be an ASCII DNS name or an IP address")
            }
        }

        private fun parseBasePath(path: String): String {
            val trimmed = path.trimEnd('/')
            if (trimmed.isEmpty()) return ""
            val segments = trimmed.substring(1).split('/')
            for (segment in segments) {
                if (segment.isEmpty() || segment == "." || segment == ".." || !BASE_SEGMENT.matches(segment)) {
                    throw InvalidServerUrlException("base path segments must be plain names")
                }
            }
            return "/" + segments.joinToString("/")
        }
    }
}
