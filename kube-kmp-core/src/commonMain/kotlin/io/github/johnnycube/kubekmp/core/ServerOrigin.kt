package io.github.johnnycube.kubekmp.core

/**
 * Where an API server or an identity provider lives: scheme, host and port in canonical form, plus the SHA-256 of
 * the CA's SubjectPublicKeyInfo once the transport has seen and pinned it.
 *
 * Exists because a credential must be bound to the server it was meant for. Comparing raw URL strings is not
 * enough: `https://K8S.example.com:443/` and `https://k8s.example.com` are the same server, and a server with a
 * different CA is not. Both the kubeconfig import and the OIDC identity binding use this one canonical form, so
 * an allow-list written by one is understood by the other.
 *
 * [caSpkiSha256] is lowercase hex without separators, or null while the CA is not known yet.
 */
public class ServerOrigin private constructor(
    /** `https` or `http`. */
    public val scheme: String,
    /** Lowercase host name or IP address. IPv6 addresses keep their brackets. */
    public val host: String,
    /** The effective port, also when the URL relied on the default. */
    public val port: Int,
    /** SHA-256 of the CA's SubjectPublicKeyInfo as 64 lowercase hex digits, or null while unknown. */
    public val caSpkiSha256: String?,
) {
    /** True for `https`. Credentials are never sent to an origin where this is false. */
    public val isHttps: Boolean get() = scheme == "https"

    /** `scheme://host[:port]` with the default port left out. For display and as a stable storage form. */
    public val endpoint: String
        get() = if (port == defaultPort(scheme)) "$scheme://$host" else "$scheme://$host:$port"

    /** True when [other] is the same scheme, host and port, whatever the CA fingerprints say. */
    public fun sameEndpoint(other: ServerOrigin): Boolean = scheme == other.scheme && host == other.host && port == other.port

    /** The same endpoint with another CA fingerprint, for example after trust on first use pinned the CA. */
    public fun withCaSpkiSha256(fingerprint: String?): ServerOrigin = of(scheme, host, port, fingerprint)

    override fun equals(other: Any?): Boolean =
        other is ServerOrigin && sameEndpoint(other) && caSpkiSha256 == other.caSpkiSha256

    override fun hashCode(): Int = (endpoint.hashCode() * 31) + (caSpkiSha256?.hashCode() ?: 0)

    override fun toString(): String = "ServerOrigin($endpoint, ca=${caSpkiSha256 ?: "unknown"})"

    public companion object {
        /**
         * Builds an origin from its parts and puts them in canonical form. [caSpkiSha256] may be upper or lower
         * case and may contain colons. Throws [InvalidUrlException] for a scheme other than http or https, an
         * invalid host or port, and [IllegalArgumentException] for a malformed fingerprint.
         */
        public fun of(scheme: String, host: String, port: Int, caSpkiSha256: String? = null): ServerOrigin {
            val canonicalScheme = scheme.lowercase()
            if (canonicalScheme != "https" && canonicalScheme != "http") throw InvalidUrlException(UrlProblem.UNSUPPORTED_SCHEME)
            if (port !in 1..65_535) throw InvalidUrlException(UrlProblem.INVALID_PORT)
            val canonicalHost = UrlSyntax.canonicalHost(host) ?: throw InvalidUrlException(UrlProblem.INVALID_HOST)
            return ServerOrigin(canonicalScheme, canonicalHost, port, caSpkiSha256?.let(::canonicalFingerprint))
        }

        /** The default port of `https` (443) and `http` (80). */
        public fun defaultPort(scheme: String): Int = if (scheme.lowercase() == "http") 80 else 443

        private fun canonicalFingerprint(value: String): String {
            val hex = value.replace(":", "").lowercase()
            require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                "A CA fingerprint is a SHA-256 digest: 64 hex digits"
            }
            return hex
        }
    }
}

/**
 * A strictly parsed absolute `http` or `https` URL.
 *
 * Exists because server and issuer URLs come from untrusted files and decide where credentials go. The parser
 * rejects everything a browser would silently repair (whitespace, backslashes, non-ASCII, dot segments, bad
 * percent escapes), so the URL the user reviewed is the URL the transport uses. It never resolves relative
 * references: callers append paths to [path] themselves.
 *
 * User info is detected but never kept: [hasUserInfo] tells the caller to reject the URL, and [toString] can
 * therefore never print a password. Exceptions name the problem, never the input.
 */
public class WebUrl private constructor(
    /** `https` or `http`, lowercase. */
    public val scheme: String,
    /** Lowercase host. IPv6 addresses keep their brackets. */
    public val host: String,
    /** The effective port. */
    public val port: Int,
    /** The path as written, empty or starting with `/`. Never contains dot segments. */
    public val path: String,
    /** The raw query without the leading `?`, or null when there is none. */
    public val query: String?,
    /** The raw fragment without the leading `#`, or null when there is none. */
    public val fragment: String?,
    /** True when the URL carried `user:password@`. The value itself is dropped while parsing. */
    public val hasUserInfo: Boolean,
) {
    /** The origin of this URL, without a CA fingerprint. */
    public val origin: ServerOrigin get() = ServerOrigin.of(scheme, host, port)

    /** True for `https`. */
    public val isHttps: Boolean get() = scheme == "https"

    /** Canonical form: lowercase scheme and host, default port left out, user info dropped. */
    override fun toString(): String = buildString {
        append(origin.endpoint)
        append(path)
        if (query != null) append('?').append(query)
        if (fragment != null) append('#').append(fragment)
    }

    override fun equals(other: Any?): Boolean = other is WebUrl && toString() == other.toString() && hasUserInfo == other.hasUserInfo

    override fun hashCode(): Int = toString().hashCode()

    public companion object {
        private const val MAX_LENGTH = 4096

        /** Parses [text] or throws [InvalidUrlException]. The exception never contains [text]. */
        public fun parse(text: String): WebUrl {
            if (text.isEmpty()) throw InvalidUrlException(UrlProblem.EMPTY)
            if (text.length > MAX_LENGTH) throw InvalidUrlException(UrlProblem.TOO_LONG)
            if (text.any { it.code < 0x21 || it.code > 0x7E || it == '\\' }) throw InvalidUrlException(UrlProblem.ILLEGAL_CHARACTER)
            val schemeEnd = text.indexOf("://")
            if (schemeEnd <= 0) throw InvalidUrlException(UrlProblem.MISSING_SCHEME)
            val scheme = text.substring(0, schemeEnd).lowercase()
            if (scheme != "https" && scheme != "http") throw InvalidUrlException(UrlProblem.UNSUPPORTED_SCHEME)

            val rest = text.substring(schemeEnd + 3)
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd)
            var remainder = rest.substring(authorityEnd)

            val at = authority.lastIndexOf('@')
            val hostPort = if (at >= 0) authority.substring(at + 1) else authority
            val (rawHost, rawPort) = splitHostPort(hostPort)
            val host = UrlSyntax.canonicalHost(rawHost) ?: throw InvalidUrlException(UrlProblem.INVALID_HOST)
            val port = when (rawPort) {
                null -> ServerOrigin.defaultPort(scheme)
                else -> rawPort.takeIf { p -> p.isNotEmpty() && p.length <= 5 && p.all { it in '0'..'9' } }
                    ?.toInt()?.takeIf { it in 1..65_535 }
                    ?: throw InvalidUrlException(UrlProblem.INVALID_PORT)
            }

            var fragment: String? = null
            val hash = remainder.indexOf('#')
            if (hash >= 0) {
                fragment = remainder.substring(hash + 1)
                remainder = remainder.substring(0, hash)
            }
            var query: String? = null
            val question = remainder.indexOf('?')
            if (question >= 0) {
                query = remainder.substring(question + 1)
                remainder = remainder.substring(0, question)
            }
            val path = remainder
            if (!UrlSyntax.validComponent(path, allowSlashQuestion = false)) throw InvalidUrlException(UrlProblem.ILLEGAL_CHARACTER)
            if (query != null && !UrlSyntax.validComponent(query, allowSlashQuestion = true)) {
                throw InvalidUrlException(UrlProblem.ILLEGAL_CHARACTER)
            }
            if (fragment != null && !UrlSyntax.validComponent(fragment, allowSlashQuestion = true)) {
                throw InvalidUrlException(UrlProblem.ILLEGAL_CHARACTER)
            }
            if (path.split('/').any { UrlSyntax.isDotSegment(it) }) throw InvalidUrlException(UrlProblem.DOT_SEGMENT)
            return WebUrl(scheme, host, port, path, query, fragment, hasUserInfo = at >= 0)
        }

        /** Like [parse], but returns null instead of throwing. */
        public fun parseOrNull(text: String): WebUrl? = try {
            parse(text)
        } catch (_: InvalidUrlException) {
            null
        }

        private fun splitHostPort(hostPort: String): Pair<String, String?> {
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) throw InvalidUrlException(UrlProblem.INVALID_HOST)
                val after = hostPort.substring(close + 1)
                return when {
                    after.isEmpty() -> hostPort to null
                    after.startsWith(":") -> hostPort.substring(0, close + 1) to after.substring(1)
                    else -> throw InvalidUrlException(UrlProblem.INVALID_HOST)
                }
            }
            val colon = hostPort.indexOf(':')
            return if (colon < 0) hostPort to null else hostPort.substring(0, colon) to hostPort.substring(colon + 1)
        }
    }
}

/**
 * Why a URL was rejected. The input itself is never part of an exception, because it may carry a password. New values may be
 * added; keep an `else` branch.
 */
public enum class UrlProblem {
    EMPTY,
    TOO_LONG,

    /** Whitespace, a control character, a backslash, a non-ASCII character or a bad percent escape. */
    ILLEGAL_CHARACTER,
    MISSING_SCHEME,

    /** Anything other than `http` or `https`. */
    UNSUPPORTED_SCHEME,
    INVALID_HOST,
    INVALID_PORT,

    /** A `.` or `..` path segment, also percent-encoded. Paths are appended, never resolved. */
    DOT_SEGMENT,
}

/** A URL failed validation. Carries the [problem] only, never the input. */
public class InvalidUrlException(public val problem: UrlProblem) : IllegalArgumentException("Invalid URL: ${problem.name}")

private object UrlSyntax {
    private const val SUB_DELIMS = "!$&'()*+,;="
    private const val UNRESERVED_EXTRA = "-._~"

    fun canonicalHost(raw: String): String? {
        val host = raw.lowercase()
        if (host.isEmpty() || host.length > 255) return null
        if (host.startsWith("[")) {
            if (!host.endsWith("]") || host.length < 4) return null
            val inner = host.substring(1, host.length - 1)
            val valid = inner.count { it == ':' } >= 2 && inner.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }
            return host.takeIf { valid }
        }
        val labels = host.split('.')
        val valid = labels.all { label ->
            label.isNotEmpty() && label.length <= 63 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } &&
                !label.startsWith('-') && !label.endsWith('-')
        }
        return host.takeIf { valid }
    }

    fun validComponent(value: String, allowSlashQuestion: Boolean): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '%' -> {
                    if (index + 2 >= value.length || !isHex(value[index + 1]) || !isHex(value[index + 2])) return false
                    index += 2
                }
                char.isLetterOrDigit() && char.code < 0x80 -> Unit
                char in UNRESERVED_EXTRA || char in SUB_DELIMS || char == ':' || char == '@' -> Unit
                char == '/' -> Unit
                char == '?' && allowSlashQuestion -> Unit
                else -> return false
            }
            index++
        }
        return true
    }

    fun isDotSegment(segment: String): Boolean {
        val decoded = segment.replace("%2e", ".", ignoreCase = true)
        return decoded == "." || decoded == ".."
    }

    private fun isHex(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F'
}
