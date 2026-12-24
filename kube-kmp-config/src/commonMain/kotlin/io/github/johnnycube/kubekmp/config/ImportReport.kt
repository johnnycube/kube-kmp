package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.WebUrl
import kotlin.io.encoding.Base64

/**
 * Everything the import review screen must show for one kubeconfig, decided once by the library.
 *
 * Exists so the consumer does not re-derive security decisions: which server URL is acceptable, which TLS mode
 * applies, which items are unsupported or insecure and need the user's opt-in or input. The consumer renders it
 * and records the user's choices; it never reads files or runs plugins the report mentions.
 */
public class ImportReport(
    /** One entry per context, in file order. */
    public val contexts: List<ContextReport>,
    /**
     * The plan for each user name, planned once. Contexts that share a user share the same plan instance, so a
     * [PrivateKeyMaterial] is imported and wiped once.
     */
    public val credentials: Map<String, CredentialPlan>,
    public val currentContext: String?,
    /** Entries the parser skipped, see [Kubeconfig.skippedEntries]. */
    public val skippedEntries: List<String>,
) {
    override fun equals(other: Any?): Boolean = other is ImportReport &&
        other.contexts == contexts &&
        other.credentials == credentials &&
        other.currentContext == currentContext &&
        other.skippedEntries == skippedEntries

    override fun hashCode(): Int {
        var result = contexts.hashCode()
        result = 31 * result + credentials.hashCode()
        result = 31 * result + currentContext.hashCode()
        result = 31 * result + skippedEntries.hashCode()
        return result
    }

    override fun toString(): String = "ImportReport(contexts=$contexts, credentials=$credentials, currentContext=$currentContext, " +
        "skippedEntries=$skippedEntries)"

    public companion object {
        /** Builds the report. Pure: reads no files, opens no connections. */
        public fun of(config: Kubeconfig): ImportReport {
            val credentials = config.users.associate { it.name to CredentialPlanner.plan(it) }
            val contexts = config.contexts.map { context -> contextReport(config, context, credentials) }
            return ImportReport(contexts, credentials, config.currentContext, config.skippedEntries)
        }

        private val base64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
        private val dns1123Label = Regex("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?")

        private fun contextReport(config: Kubeconfig, context: ContextEntry, credentials: Map<String, CredentialPlan>): ContextReport {
            val findings = mutableListOf<ImportFinding>()
            val cluster = config.cluster(context.cluster)
            if (cluster == null) findings += ImportFinding(FindingCode.CLUSTER_NOT_FOUND, "context.cluster")
            val userName = context.user.takeIf { it.isNotEmpty() }
            val credential = when {
                userName == null -> CredentialPlan.Anonymous
                else -> credentials[userName] ?: run {
                    findings += ImportFinding(FindingCode.USER_NOT_FOUND, "context.user")
                    CredentialPlan.Anonymous
                }
            }
            val namespace = context.namespace?.takeIf { it.isNotEmpty() }?.let { namespace ->
                namespace.takeIf { dns1123Label.matches(it) }
                    .also { if (it == null) findings += ImportFinding(FindingCode.NAMESPACE_INVALID, "context.namespace") }
            }
            val server = cluster?.let { checkServer(it, findings) }
            val tls = cluster?.let { checkTls(it, server, findings) } ?: TlsMode.INVALID
            val user = userName?.let(config::user)
            user?.let { checkUser(it, findings) }
            if (server != null && !server.origin.isHttps && credential !is CredentialPlan.Anonymous) {
                findings += ImportFinding(FindingCode.CREDENTIALS_WITHHELD_OVER_HTTP, "cluster.server")
            }
            findings += credentialFindings(credential)
            return ContextReport(
                contextName = context.name,
                clusterName = context.cluster,
                userName = userName,
                namespace = namespace,
                isCurrent = context.name == config.currentContext,
                server = server,
                tls = tls,
                tlsServerName = cluster?.let(::validTlsServerName),
                auth = AuthKind.of(credential),
                credential = credential,
                issuerHost = issuerHost(credential),
                findings = findings,
            )
        }

        private fun checkServer(cluster: ClusterEntry, findings: MutableList<ImportFinding>): ServerReport? {
            val url = try {
                WebUrl.parse(cluster.server)
            } catch (_: InvalidUrlException) {
                findings += ImportFinding(FindingCode.SERVER_URL_INVALID, "cluster.server")
                return null
            }
            val problem = when {
                url.hasUserInfo -> FindingCode.SERVER_URL_HAS_USER_INFO
                url.query != null -> FindingCode.SERVER_URL_HAS_QUERY
                url.fragment != null -> FindingCode.SERVER_URL_HAS_FRAGMENT
                else -> null
            }
            if (problem != null) {
                findings += ImportFinding(problem, "cluster.server")
                return null
            }
            val basePath = url.path.trimEnd('/')
            if (!TransportRules.isHost(url.host) || !TransportRules.isBasePath(basePath)) {
                findings += ImportFinding(FindingCode.SERVER_URL_INVALID, "cluster.server")
                return null
            }
            if (!url.isHttps) findings += ImportFinding(FindingCode.PLAINTEXT_HTTP, "cluster.server")
            return ServerReport(url = url.toString(), origin = url.origin, basePath = basePath)
        }

        private fun checkTls(cluster: ClusterEntry, server: ServerReport?, findings: MutableList<ImportFinding>): TlsMode {
            if (cluster.hasProxyUrl) findings += ImportFinding(FindingCode.PROXY_URL_UNSUPPORTED, "cluster.proxy-url")
            if (cluster.tlsServerName != null && validTlsServerName(cluster) == null) {
                findings += ImportFinding(FindingCode.TLS_SERVER_NAME_INVALID, "cluster.tls-server-name")
                return TlsMode.INVALID
            }
            val caData = cluster.certificateAuthorityData?.takeIf { it.isNotEmpty() }
            val caFile = cluster.certificateAuthorityFile?.takeIf { it.isNotEmpty() }
            if (cluster.insecureSkipTlsVerify && (caData != null || caFile != null)) {
                // kubectl refuses this combination too. Which one the user meant is unknowable.
                findings += ImportFinding(FindingCode.SKIP_VERIFY_WITH_CA, "cluster.insecure-skip-tls-verify")
                return TlsMode.INVALID
            }
            if (server == null) return TlsMode.INVALID
            if (!server.origin.isHttps) return TlsMode.PLAINTEXT_HTTP
            if (cluster.insecureSkipTlsVerify) {
                findings += ImportFinding(FindingCode.INSECURE_SKIP_TLS_VERIFY, "cluster.insecure-skip-tls-verify")
                return TlsMode.INSECURE_SKIP_VERIFY
            }
            if (caData != null) {
                if (!isCaBundle(caData)) {
                    findings += ImportFinding(FindingCode.CA_DATA_INVALID, "cluster.certificate-authority-data")
                    return TlsMode.INVALID
                }
                return TlsMode.CUSTOM_CA
            }
            if (caFile != null) {
                findings += ImportFinding(FindingCode.FILE_NOT_READ, "cluster.certificate-authority")
                return TlsMode.CUSTOM_CA_FILE
            }
            return TlsMode.SYSTEM_ROOTS
        }

        /** A DNS name, nothing else: a port, path or query would mean the value is not what it seems. */
        private fun validTlsServerName(cluster: ClusterEntry): String? =
            cluster.tlsServerName?.takeIf { TransportRules.isDnsName(it.lowercase()) }

        private fun checkUser(user: UserEntry, findings: MutableList<ImportFinding>) {
            if (user.impersonates) findings += ImportFinding(FindingCode.IMPERSONATION_UNSUPPORTED, "user.as")
        }

        private fun credentialFindings(plan: CredentialPlan): List<ImportFinding> = when (plan) {
            is CredentialPlan.NeedsFiles -> plan.references.map { ImportFinding(FindingCode.FILE_NOT_READ, "user.${it.field.key}") }
            is CredentialPlan.UnsupportedUntilCloudLogin -> buildList {
                add(ImportFinding(FindingCode.CLOUD_LOGIN_REQUIRED, "user"))
                plan.cloud.droppedParameters.forEach { add(ImportFinding(FindingCode.CLOUD_PARAMETER_DROPPED, "user.$it")) }
            }
            is CredentialPlan.UnsupportedExec -> listOf(ImportFinding(FindingCode.EXEC_PLUGIN_UNSUPPORTED, "user.exec"))
            is CredentialPlan.UnsupportedAuthProvider -> listOf(ImportFinding(FindingCode.AUTH_PROVIDER_UNSUPPORTED, "user.auth-provider"))
            CredentialPlan.BasicAuthUnsupported -> listOf(ImportFinding(FindingCode.BASIC_AUTH_UNSUPPORTED, "user.username"))
            is CredentialPlan.Rejected -> listOf(ImportFinding(FindingCode.CREDENTIAL_INVALID, "user"))
            is CredentialPlan.ImportedOidcSession -> listOf(ImportFinding(FindingCode.IMPORTED_SESSION_UNVERIFIED, "user.auth-provider"))
            is CredentialPlan.StaticToken, is CredentialPlan.ClientCertificate, is CredentialPlan.Oidc, CredentialPlan.Anonymous ->
                emptyList()
        }

        private fun issuerHost(plan: CredentialPlan): String? = when (plan) {
            is CredentialPlan.Oidc -> WebUrl.parseOrNull(plan.issuerUrl)?.host
            is CredentialPlan.ImportedOidcSession -> WebUrl.parseOrNull(plan.oidc.issuerUrl)?.host
            else -> null
        }

        /** As `TlsTrust.CustomCa` takes it: with a certificate, and without a private key, which has no business there. */
        private fun isCaBundle(data: String): Boolean {
            val bytes = try {
                base64.decode(data.filterNot { it == '\n' || it == '\r' || it == ' ' })
            } catch (_: IllegalArgumentException) {
                return false
            }
            val text = bytes.decodeToString()
            return "-----BEGIN CERTIFICATE-----" in text && "PRIVATE KEY" !in text
        }
    }
}

/**
 * What `ServerEndpoint` and `TlsConfig` of kube-kmp-transport accept, so that a context the report calls ready can be
 * connected. This module does not depend on the transport, so the rules are here a second time; `ReadyContextTest` holds
 * them to the transport's.
 */
private object TransportRules {
    private const val MAX_NAME = 253
    private const val MAX_LABEL = 63
    private const val MAX_OCTET = 255
    private val label = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
    private val ipv4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
    private val ipv6 = Regex("[0-9a-f:.]+")
    private val segment = Regex("[A-Za-z0-9._~-]+")

    /** [host] as `WebUrl` gives it: lowercase, an IPv6 address in brackets. */
    fun isHost(host: String): Boolean = when {
        host.startsWith("[") -> host.removeSurrounding("[", "]").let { address ->
            ipv6.matches(address) && address.count { it == ':' } >= 2
        }
        ipv4.matches(host) -> host.split('.').all { it.toInt() <= MAX_OCTET }
        else -> isDnsName(host)
    }

    // The lengths first, so that no long text gets to the expression.
    fun isDnsName(name: String): Boolean =
        name.length <= MAX_NAME && name.split('.').all { it.length <= MAX_LABEL && label.matches(it) }

    /** [path] without the slashes at its end: empty, or plain names. */
    fun isBasePath(path: String): Boolean =
        path.isEmpty() || path.substring(1).split('/').all { it != "." && it != ".." && segment.matches(it) }
}

/** What the review screen shows for one context. */
public class ContextReport(
    public val contextName: String,
    public val clusterName: String,
    /** Null for a context without user. */
    public val userName: String?,
    /** The default namespace, or null when absent or not a valid DNS-1123 label. */
    public val namespace: String?,
    /** True for the file's `current-context`. */
    public val isCurrent: Boolean,
    /** The validated server, or null when the cluster is missing or its URL is rejected. */
    public val server: ServerReport?,
    public val tls: TlsMode,
    /** `tls-server-name` for verification and SNI, when valid. Never a reason to skip hostname checks. */
    public val tlsServerName: String?,
    public val auth: AuthKind,
    /** The same instance as in [ImportReport.credentials] for [userName]. */
    public val credential: CredentialPlan,
    /** The OIDC issuer's host, for the review screen and the identity consent screen. */
    public val issuerHost: String?,
    public val findings: List<ImportFinding>,
) {
    /** The most severe finding decides. */
    public val status: ImportStatus
        get() = when (findings.maxOfOrNull { it.code.severity }) {
            Severity.BLOCKING -> ImportStatus.BLOCKED
            Severity.NEEDS_INPUT -> ImportStatus.NEEDS_INPUT
            Severity.NEEDS_OPT_IN -> ImportStatus.NEEDS_OPT_IN
            Severity.INFO, Severity.WARNING, null -> ImportStatus.READY
        }

    override fun equals(other: Any?): Boolean = other is ContextReport &&
        other.contextName == contextName &&
        other.clusterName == clusterName &&
        other.userName == userName &&
        other.namespace == namespace &&
        other.isCurrent == isCurrent &&
        other.server == server &&
        other.tls == tls &&
        other.tlsServerName == tlsServerName &&
        other.auth == auth &&
        other.credential == credential &&
        other.issuerHost == issuerHost &&
        other.findings == findings

    override fun hashCode(): Int {
        var result = contextName.hashCode()
        result = 31 * result + clusterName.hashCode()
        result = 31 * result + userName.hashCode()
        result = 31 * result + namespace.hashCode()
        result = 31 * result + isCurrent.hashCode()
        result = 31 * result + server.hashCode()
        result = 31 * result + tls.hashCode()
        result = 31 * result + tlsServerName.hashCode()
        result = 31 * result + auth.hashCode()
        result = 31 * result + credential.hashCode()
        result = 31 * result + issuerHost.hashCode()
        result = 31 * result + findings.hashCode()
        return result
    }

    override fun toString(): String = "ContextReport(contextName=$contextName, clusterName=$clusterName, userName=$userName, " +
        "namespace=$namespace, isCurrent=$isCurrent, server=$server, tls=$tls, tlsServerName=$tlsServerName, auth=$auth, " +
        "credential=$credential, issuerHost=$issuerHost, findings=$findings)"
}

/**
 * The validated API server. [url] is canonical (lowercase scheme and host, default port left out, no user info).
 * Requests append their paths to [basePath]; nothing is ever resolved against it. Add the CA fingerprint to
 * [origin] once the transport has pinned it.
 */
public class ServerReport(public val url: String, public val origin: ServerOrigin, public val basePath: String) {
    override fun equals(other: Any?): Boolean = other is ServerReport &&
        other.url == url &&
        other.origin == origin &&
        other.basePath == basePath

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + origin.hashCode()
        result = 31 * result + basePath.hashCode()
        return result
    }

    override fun toString(): String = "ServerReport(url=$url, origin=$origin, basePath=$basePath)"
}

/** How the connection to the server is secured. */
public enum class TlsMode {
    /** Verified against `certificate-authority-data`, which replaces the system roots for this cluster only. */
    CUSTOM_CA,

    /** Verified against the platform's system roots. */
    SYSTEM_ROOTS,

    /** The CA is only given as a file path. The user must provide the CA before the first connection. */
    CUSTOM_CA_FILE,

    /** `insecure-skip-tls-verify`. Only after an explicit per-cluster opt-in, never on production. */
    INSECURE_SKIP_VERIFY,

    /** `http://`. Only after an explicit opt-in; credentials are never sent. */
    PLAINTEXT_HTTP,

    /** Unusable: missing cluster, rejected URL, invalid CA data, or skip-verify together with a CA. */
    INVALID,
}

/** The kind of credential, for the review screen. Derived from the [CredentialPlan]. */
public enum class AuthKind {
    CLIENT_CERTIFICATE,
    STATIC_TOKEN,
    OIDC,
    IMPORTED_OIDC_SESSION,
    CLOUD_LOGIN,
    NEEDS_FILES,
    UNSUPPORTED_EXEC,
    UNSUPPORTED_AUTH_PROVIDER,
    BASIC_AUTH,
    INVALID,
    ANONYMOUS,
    ;

    public companion object {
        /** The kind of [plan]. */
        public fun of(plan: CredentialPlan): AuthKind = when (plan) {
            is CredentialPlan.ClientCertificate -> CLIENT_CERTIFICATE
            is CredentialPlan.StaticToken -> STATIC_TOKEN
            is CredentialPlan.Oidc -> OIDC
            is CredentialPlan.ImportedOidcSession -> IMPORTED_OIDC_SESSION
            is CredentialPlan.UnsupportedUntilCloudLogin -> CLOUD_LOGIN
            is CredentialPlan.NeedsFiles -> NEEDS_FILES
            is CredentialPlan.UnsupportedExec -> UNSUPPORTED_EXEC
            is CredentialPlan.UnsupportedAuthProvider -> UNSUPPORTED_AUTH_PROVIDER
            CredentialPlan.BasicAuthUnsupported -> BASIC_AUTH
            is CredentialPlan.Rejected -> INVALID
            CredentialPlan.Anonymous -> ANONYMOUS
        }
    }
}

/** One item for the review screen. [field] names the kubeconfig field, such as `cluster.proxy-url`; never a value. */
public class ImportFinding(public val code: FindingCode, public val field: String) {
    override fun equals(other: Any?): Boolean = other is ImportFinding && other.code == code && other.field == field

    override fun hashCode(): Int {
        var result = code.hashCode()
        result = 31 * result + field.hashCode()
        return result
    }

    override fun toString(): String = "ImportFinding(code=$code, field=$field)"
}

/** How a finding affects the import, from least to most severe. */
public enum class Severity {
    /** Worth showing, changes nothing. */
    INFO,

    /** Imported, but something from the file is ignored. */
    WARNING,

    /** Imported only if the user explicitly accepts the risk for this cluster. */
    NEEDS_OPT_IN,

    /** The user must supply something (a file, a replacement credential) before the cluster works. */
    NEEDS_INPUT,

    /** Cannot be imported as is. */
    BLOCKING,
}

/** The overall state of one context. */
public enum class ImportStatus {
    READY,
    NEEDS_OPT_IN,
    NEEDS_INPUT,
    BLOCKED,
}

/** Everything the import can report. Each code has a fixed [severity]; the consumer maps codes to text. */
public enum class FindingCode(public val severity: Severity) {
    CLUSTER_NOT_FOUND(Severity.BLOCKING),
    USER_NOT_FOUND(Severity.BLOCKING),

    /** The server URL does not parse, or uses a scheme other than http or https. */
    SERVER_URL_INVALID(Severity.BLOCKING),

    /** `https://user:password@host`. Rejected, the password is never kept. */
    SERVER_URL_HAS_USER_INFO(Severity.BLOCKING),
    SERVER_URL_HAS_QUERY(Severity.BLOCKING),
    SERVER_URL_HAS_FRAGMENT(Severity.BLOCKING),

    /** `insecure-skip-tls-verify` together with a CA. Contradictory, so rejected. */
    SKIP_VERIFY_WITH_CA(Severity.BLOCKING),
    CA_DATA_INVALID(Severity.BLOCKING),
    TLS_SERVER_NAME_INVALID(Severity.BLOCKING),

    /** `http://`: insecure, needs an explicit opt-in. */
    PLAINTEXT_HTTP(Severity.NEEDS_OPT_IN),

    /** `insecure-skip-tls-verify: true`: needs an explicit opt-in. */
    INSECURE_SKIP_TLS_VERIFY(Severity.NEEDS_OPT_IN),

    /** A field names a file. The library never reads it; the user may provide the file. */
    FILE_NOT_READ(Severity.NEEDS_INPUT),
    CLOUD_LOGIN_REQUIRED(Severity.NEEDS_INPUT),
    EXEC_PLUGIN_UNSUPPORTED(Severity.NEEDS_INPUT),
    AUTH_PROVIDER_UNSUPPORTED(Severity.NEEDS_INPUT),
    BASIC_AUTH_UNSUPPORTED(Severity.NEEDS_INPUT),
    CREDENTIAL_INVALID(Severity.NEEDS_INPUT),

    /** `proxy-url` is not supported and ignored: the engine connects directly, or through the proxy of the system. */
    PROXY_URL_UNSUPPORTED(Severity.WARNING),

    /** The user's credential is not sent over `http://`; requests go out anonymously. */
    CREDENTIALS_WITHHELD_OVER_HTTP(Severity.WARNING),

    /** `as`, `as-groups` and friends are ignored: requests run as the user itself. */
    IMPERSONATION_UNSUPPORTED(Severity.WARNING),

    /** Tokens taken from the file form a separate session, unverified until the user logs in. */
    IMPORTED_SESSION_UNVERIFIED(Severity.WARNING),
    NAMESPACE_INVALID(Severity.WARNING),

    /** A cloud plugin parameter failed validation and was dropped. */
    CLOUD_PARAMETER_DROPPED(Severity.INFO),
}
