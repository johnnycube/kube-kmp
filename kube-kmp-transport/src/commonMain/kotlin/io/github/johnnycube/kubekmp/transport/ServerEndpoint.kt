package io.github.johnnycube.kubekmp.transport

/** Thrown when a server URL is not acceptable. The URL itself is not echoed, because it may carry userinfo. */
public class InvalidServerUrlException(
    /** Why the URL was rejected. */
    public val reason: String,
) : IllegalArgumentException("Invalid server URL: $reason")

/**
 * The API server of one cluster, as the transport uses it: scheme, host, port and a base path that request
 * paths are appended to.
 *
 * This is not a general URL type. Parsing and canonical origins live in core (`WebUrl`, `ServerOrigin`);
 * an endpoint is built from their parts with [of], which applies the transport rules on top. [parse] exists
 * for callers that hold a plain string and applies the same rules; it is meant to delegate to `WebUrl` once
 * both live on one branch, with a `fromWebUrl` factory next to it. The canonical form is the same as
 * `WebUrl`'s: lowercase scheme and host, IPv6 addresses in brackets, the effective port.
 *
 * Rules (security review, findings 15 and transport requirements 10, 11 and 13):
 * - `https` only. `http` needs [parse] with `allowInsecureHttp = true`, an explicit consumer opt-in per
 *   cluster, and such an endpoint never receives credentials ([CredentialExecutor] refuses them).
 * - No userinfo, no query, no fragment, no whitespace or control characters, ASCII host names only
 *   (IDN must be punycode), port 1 to 65535.
 * - A base path such as `/k8s/clusters/c-1` (Rancher) is kept. Request paths are appended to it with
 *   [url], never resolved against it, so `..` or an absolute URL cannot escape it. Base path segments may
 *   only use `[A-Za-z0-9-._~]` and must not be dot segments.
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
         * Validates and parses [url]. Throws [InvalidServerUrlException] for anything that breaks the rules
         * in the class documentation. [allowInsecureHttp] is the explicit per-cluster opt-in for `http`.
         */
        public fun parse(url: String, allowInsecureHttp: Boolean = false): ServerEndpoint {
            if (url.any { it.code <= 0x20 || it.code == 0x7F }) throw InvalidServerUrlException("contains whitespace or control characters")
            val schemeEnd = url.indexOf("://")
            if (schemeEnd <= 0) throw InvalidServerUrlException("no scheme")
            val scheme = checkScheme(url.substring(0, schemeEnd), allowInsecureHttp)
            val rest = url.substring(schemeEnd + 3)
            if ('?' in rest) throw InvalidServerUrlException("must not have a query")
            if ('#' in rest) throw InvalidServerUrlException("must not have a fragment")
            if ('\\' in rest) throw InvalidServerUrlException("must not contain backslashes")
            val slash = rest.indexOf('/')
            val authority = if (slash < 0) rest else rest.substring(0, slash)
            val path = if (slash < 0) "" else rest.substring(slash)
            if ('@' in authority) throw InvalidServerUrlException("must not contain userinfo")
            val (host, port) = parseAuthority(authority, if (scheme == "https") HTTPS_PORT else HTTP_PORT)
            return of(scheme, host, port, path, allowInsecureHttp)
        }

        private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
            if (authority.isEmpty()) throw InvalidServerUrlException("no host")
            val host: String
            val portText: String?
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) throw InvalidServerUrlException("unclosed IPv6 address")
                host = authority.substring(0, close + 1)
                val after = authority.substring(close + 1)
                portText = when {
                    after.isEmpty() -> null
                    after.startsWith(":") -> after.substring(1)
                    else -> throw InvalidServerUrlException("malformed authority")
                }
            } else {
                val colon = authority.lastIndexOf(':')
                host = if (colon < 0) authority else authority.substring(0, colon)
                portText = if (colon < 0) null else authority.substring(colon + 1)
            }
            val port = when (portText) {
                null -> defaultPort
                else -> portText.takeIf { text -> text.isNotEmpty() && text.length <= 5 && text.all { it in '0'..'9' } }
                    ?.toInt()?.takeIf { it in 1..MAX_PORT }
                    ?: throw InvalidServerUrlException("port must be 1 to 65535")
            }
            return host to port
        }

        private fun validateHost(host: String) {
            if (host.isEmpty()) throw InvalidServerUrlException("no host")
            if (IPV4.matches(host)) {
                if (host.split('.').any { it.toInt() > 255 }) throw InvalidServerUrlException("malformed IPv4 address")
                return
            }
            val labels = host.removeSuffix(".").split('.')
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
