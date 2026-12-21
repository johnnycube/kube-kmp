package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.WebUrl
import io.github.johnnycube.kubekmp.yaml.KubeYaml
import io.github.johnnycube.kubekmp.yaml.YamlDecodeException
import io.github.johnnycube.kubekmp.yaml.YamlLimits
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * One `clusters[]` entry. Nothing here is validated yet; [ImportReport] does that, so a bad entry is reported
 * rather than lost.
 *
 * File references ([certificateAuthorityFile]) are kept as text and never opened: an imported file must not make
 * the app read paths on the device.
 */
public class ClusterEntry(
    public val name: String,
    /** The `server` value as written. May carry user info; [toString] never prints it. */
    public val server: String,
    /** Base64 encoded PEM bundle, as stored in the file. */
    public val certificateAuthorityData: String? = null,
    /** `certificate-authority`: a path on the machine the file came from. Reported, never read. */
    public val certificateAuthorityFile: String? = null,
    public val insecureSkipTlsVerify: Boolean = false,
    public val tlsServerName: String? = null,
    /** True when the entry sets `proxy-url`. The value is dropped: it may carry proxy credentials. */
    public val hasProxyUrl: Boolean = false,
) {
    override fun toString(): String =
        "ClusterEntry(name=$name, server=${WebUrl.parseOrNull(server) ?: "<invalid>"}, caData=${certificateAuthorityData != null}, " +
            "caFile=${certificateAuthorityFile != null}, insecureSkipTlsVerify=$insecureSkipTlsVerify, tlsServerName=$tlsServerName, " +
            "proxy=$hasProxyUrl)"

    override fun equals(other: Any?): Boolean = other is ClusterEntry &&
        other.name == name &&
        other.server == server &&
        other.certificateAuthorityData == certificateAuthorityData &&
        other.certificateAuthorityFile == certificateAuthorityFile &&
        other.insecureSkipTlsVerify == insecureSkipTlsVerify &&
        other.tlsServerName == tlsServerName &&
        other.hasProxyUrl == hasProxyUrl

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + server.hashCode()
        result = 31 * result + certificateAuthorityData.hashCode()
        result = 31 * result + certificateAuthorityFile.hashCode()
        result = 31 * result + insecureSkipTlsVerify.hashCode()
        result = 31 * result + tlsServerName.hashCode()
        result = 31 * result + hasProxyUrl.hashCode()
        return result
    }
}

/**
 * An `exec` credential plugin. [args] and [env] may contain secrets (`--client-secret=...`, `AWS_SECRET_ACCESS_KEY`),
 * so [toString] prints the command and the env names only, and env values are [Secret]s.
 */
public class ExecConfig(
    public val command: String,
    public val args: List<String> = emptyList(),
    public val env: Map<String, Secret> = emptyMap(),
    public val apiVersion: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        other is ExecConfig && command == other.command && args == other.args && env == other.env && apiVersion == other.apiVersion

    override fun hashCode(): Int = ((command.hashCode() * 31 + args.hashCode()) * 31 + env.hashCode()) * 31 + apiVersion.hashCode()

    override fun toString(): String {
        val shownCommand = DisplayText.sanitize(command)
        return "ExecConfig(command=$shownCommand, ${args.size} args, env=${env.keys}, apiVersion=${apiVersion?.let(DisplayText::sanitize)})"
    }
}

/**
 * The legacy `auth-provider` stanza. kubectl dropped it, but old files still carry it, often with live tokens in
 * [config]. [toString] prints the keys only.
 */
public class AuthProviderConfig(public val name: String, public val config: Map<String, String> = emptyMap()) {
    override fun equals(other: Any?): Boolean = other is AuthProviderConfig && name == other.name && config == other.config

    override fun hashCode(): Int = name.hashCode() * 31 + config.hashCode()

    override fun toString(): String = "AuthProviderConfig(name=${DisplayText.sanitize(name)}, keys=${config.keys})"
}

/** One `users[]` entry. Secrets are [Secret]s; file references are kept as text and never read. */
public class UserEntry(
    public val name: String,
    public val token: Secret? = null,
    /** `tokenFile`. Reported, never read. */
    public val tokenFile: String? = null,
    /** Base64 encoded PEM certificate. Public data. */
    public val clientCertificateData: String? = null,
    /** `client-certificate`. Reported, never read. */
    public val clientCertificateFile: String? = null,
    /** Base64 encoded PEM private key. */
    public val clientKeyData: Secret? = null,
    /** `client-key`. Reported, never read. */
    public val clientKeyFile: String? = null,
    public val username: String? = null,
    public val password: Secret? = null,
    public val exec: ExecConfig? = null,
    public val authProvider: AuthProviderConfig? = null,
    /** True when the entry sets `as`, `as-uid`, `as-groups` or `as-user-extra`. Impersonation is not supported. */
    public val impersonates: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is UserEntry &&
        other.name == name &&
        other.token == token &&
        other.tokenFile == tokenFile &&
        other.clientCertificateData == clientCertificateData &&
        other.clientCertificateFile == clientCertificateFile &&
        other.clientKeyData == clientKeyData &&
        other.clientKeyFile == clientKeyFile &&
        other.username == username &&
        other.password == password &&
        other.exec == exec &&
        other.authProvider == authProvider &&
        other.impersonates == impersonates

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + token.hashCode()
        result = 31 * result + tokenFile.hashCode()
        result = 31 * result + clientCertificateData.hashCode()
        result = 31 * result + clientCertificateFile.hashCode()
        result = 31 * result + clientKeyData.hashCode()
        result = 31 * result + clientKeyFile.hashCode()
        result = 31 * result + username.hashCode()
        result = 31 * result + password.hashCode()
        result = 31 * result + exec.hashCode()
        result = 31 * result + authProvider.hashCode()
        result = 31 * result + impersonates.hashCode()
        return result
    }

    override fun toString(): String = "UserEntry(name=$name, token=$token, tokenFile=$tokenFile, " +
        "clientCertificateData=$clientCertificateData, clientCertificateFile=$clientCertificateFile, clientKeyData=$clientKeyData, " +
        "clientKeyFile=$clientKeyFile, username=$username, password=$password, exec=$exec, authProvider=$authProvider, " +
        "impersonates=$impersonates)"
}

public class ContextEntry(
    public val name: String,
    public val cluster: String,
    /** The user name, or empty for a context without user. */
    public val user: String,
    public val namespace: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is ContextEntry &&
        other.name == name &&
        other.cluster == cluster &&
        other.user == user &&
        other.namespace == namespace

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + cluster.hashCode()
        result = 31 * result + user.hashCode()
        result = 31 * result + namespace.hashCode()
        return result
    }

    override fun toString(): String = "ContextEntry(name=$name, cluster=$cluster, user=$user, namespace=$namespace)"
}

/**
 * A kubeconfig file. One file with several contexts becomes several clusters in the app; [ImportReport.of] says
 * what each of them needs.
 */
public class Kubeconfig(
    public val clusters: List<ClusterEntry>,
    public val users: List<UserEntry>,
    public val contexts: List<ContextEntry>,
    public val currentContext: String? = null,
    /** Entries without a name, server or cluster reference, as locations such as `clusters[2]`. */
    public val skippedEntries: List<String> = emptyList(),
) {
    public fun cluster(name: String): ClusterEntry? = clusters.firstOrNull { it.name == name }

    public fun user(name: String): UserEntry? = users.firstOrNull { it.name == name }

    override fun equals(other: Any?): Boolean = other is Kubeconfig &&
        other.clusters == clusters &&
        other.users == users &&
        other.contexts == contexts &&
        other.currentContext == currentContext &&
        other.skippedEntries == skippedEntries

    override fun hashCode(): Int {
        var result = clusters.hashCode()
        result = 31 * result + users.hashCode()
        result = 31 * result + contexts.hashCode()
        result = 31 * result + currentContext.hashCode()
        result = 31 * result + skippedEntries.hashCode()
        return result
    }

    override fun toString(): String = "Kubeconfig(clusters=$clusters, users=$users, contexts=$contexts, currentContext=$currentContext, " +
        "skippedEntries=$skippedEntries)"

    public companion object {
        /**
         * Reads a kubeconfig in JSON form (`kubectl config view --raw -o json`). Throws [KubeconfigException] with
         * the byte offset only, never with an excerpt of the input, which may contain a token.
         */
        public fun parseJson(text: String): Kubeconfig {
            val root = try {
                Json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                val offset = OFFSET.find(e.message.orEmpty())?.groupValues?.get(1)
                throw KubeconfigException(KubeconfigProblem.MALFORMED, offset?.let { "offset $it" })
            }
            return fromJson(root as? JsonObject ?: throw KubeconfigException(KubeconfigProblem.NOT_AN_OBJECT, null))
        }

        /**
         * Reads a kubeconfig file as kubectl writes it: YAML, which includes JSON. One document only; a paste of
         * several files joined by `---` is rejected with [KubeconfigProblem.MULTIPLE_DOCUMENTS], use [fromYamlAll]
         * for it.
         *
         * The YAML is decoded with `KubeYaml` and [YamlLimits.Kubeconfig] (1 MiB, depth 64), with kubectl's scalar
         * semantics (`insecure-skip-tls-verify: yes` is true) but stricter: a duplicate key such as a second
         * `server:` is rejected, because the import is a security boundary and kubectl would silently take the last
         * one. Then [fromJson] applies. Throws [KubeconfigException] whose location is a line and column such as
         * `line 7, column 5`, never with input text.
         */
        public fun fromYaml(text: String): Kubeconfig {
            val documents = decodeYaml(text).filter { it != JsonNull }
            if (documents.size > 1) {
                throw KubeconfigException(KubeconfigProblem.MULTIPLE_DOCUMENTS, null, "found ${documents.size} documents")
            }
            return fromJson(documents.singleOrNull() as? JsonObject ?: throw KubeconfigException(KubeconfigProblem.NOT_AN_OBJECT, null))
        }

        /**
         * Reads every kubeconfig of a `---` separated paste, as users produce with `cat a.yaml b.yaml`. Empty
         * documents are skipped. Each file is read and validated on its own; whether and how to combine them is the
         * import flow's decision, not this parser's. Locations of [KubeconfigException]s from a later document are
         * prefixed with its number, such as `document 2, users[3]`.
         */
        public fun fromYamlAll(text: String): List<Kubeconfig> {
            val documents = decodeYaml(text).filter { it != JsonNull }
            return documents.mapIndexed { index, document ->
                val location = "document ${index + 1}"
                try {
                    fromJson(document as? JsonObject ?: throw KubeconfigException(KubeconfigProblem.NOT_AN_OBJECT, location))
                } catch (e: KubeconfigException) {
                    if (e.location?.startsWith(location) == true) throw e
                    throw KubeconfigException(e.problem, listOfNotNull(location, e.location).joinToString(", "), e.detail)
                }
            }
        }

        private fun decodeYaml(text: String): List<JsonElement> = try {
            KubeYaml.decodeAll(text, YamlLimits.Kubeconfig)
        } catch (e: YamlDecodeException) {
            val problem = when (e.kind) {
                YamlDecodeException.Kind.Limit -> KubeconfigProblem.TOO_LARGE
                YamlDecodeException.Kind.DuplicateKey -> KubeconfigProblem.DUPLICATE_KEY
                YamlDecodeException.Kind.Unsupported -> KubeconfigProblem.UNSUPPORTED_YAML
                YamlDecodeException.Kind.Syntax, YamlDecodeException.Kind.InvalidValue -> KubeconfigProblem.MALFORMED
            }
            throw KubeconfigException(problem, if (e.line > 0) "line ${e.line}, column ${e.column}" else null, e.reason)
        }

        /**
         * Reads a kubeconfig from its JSON tree, as [fromYaml] and [parseJson] produce it.
         *
         * Entries that lack a name, a server or a cluster reference are skipped and listed in [skippedEntries].
         * Mistyped fields read as absent. Two clusters, users or contexts with the same name are rejected with a
         * [KubeconfigException]: which one wins differs between tools, so the user must fix the file.
         */
        public fun fromJson(root: JsonObject): Kubeconfig {
            val skipped = mutableListOf<String>()
            val clusters = root.entries("clusters", skipped) { entry ->
                val cluster = entry.obj("cluster") ?: return@entries null
                ClusterEntry(
                    name = entry.text("name") ?: return@entries null,
                    server = cluster.text("server") ?: return@entries null,
                    certificateAuthorityData = cluster.text("certificate-authority-data"),
                    certificateAuthorityFile = cluster.text("certificate-authority"),
                    insecureSkipTlsVerify = cluster.bool("insecure-skip-tls-verify") ?: false,
                    tlsServerName = cluster.text("tls-server-name"),
                    hasProxyUrl = cluster.text("proxy-url") != null,
                )
            }
            val users = root.entries("users", skipped) { entry ->
                val user = entry.obj("user") ?: JsonObject(emptyMap())
                UserEntry(
                    name = entry.text("name") ?: return@entries null,
                    token = user.text("token")?.let(::Secret),
                    tokenFile = user.text("tokenFile"),
                    clientCertificateData = user.text("client-certificate-data"),
                    clientCertificateFile = user.text("client-certificate"),
                    clientKeyData = user.text("client-key-data")?.let(::Secret),
                    clientKeyFile = user.text("client-key"),
                    username = user.text("username"),
                    password = user.text("password")?.let(::Secret),
                    exec = user.obj("exec")?.let(::readExec),
                    authProvider = user.obj("auth-provider")?.let { provider ->
                        provider.text("name")?.let { AuthProviderConfig(it, provider.textMap("config")) }
                    },
                    impersonates = listOf("as", "as-uid", "as-groups", "as-user-extra").any { user[it] != null },
                )
            }
            val contexts = root.entries("contexts", skipped) { entry ->
                val context = entry.obj("context") ?: return@entries null
                ContextEntry(
                    name = entry.text("name") ?: return@entries null,
                    cluster = context.text("cluster") ?: return@entries null,
                    user = context.text("user") ?: "",
                    namespace = context.text("namespace"),
                )
            }
            rejectDuplicates("clusters", clusters.map { it.second.name to it.first })
            rejectDuplicates("users", users.map { it.second.name to it.first })
            rejectDuplicates("contexts", contexts.map { it.second.name to it.first })
            return Kubeconfig(
                clusters = clusters.map { it.second },
                users = users.map { it.second },
                contexts = contexts.map { it.second },
                currentContext = root.text("current-context")?.takeIf { it.isNotEmpty() },
                skippedEntries = skipped,
            )
        }

        private val OFFSET = Regex("at offset (\\d+)")

        private fun <T> JsonObject.entries(key: String, skipped: MutableList<String>, read: (JsonObject) -> T?): List<Pair<Int, T>> =
            (this[key] as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
                val value = (element as? JsonObject)?.let(read)
                if (value == null) skipped += "$key[$index]"
                value?.let { index to it }
            }

        private fun rejectDuplicates(section: String, names: List<Pair<String, Int>>) {
            val seen = HashSet<String>()
            for ((name, index) in names) {
                if (!seen.add(name)) throw KubeconfigException(KubeconfigProblem.DUPLICATE_NAME, "$section[$index]")
            }
        }

        private fun readExec(exec: JsonObject): ExecConfig? {
            val command = exec.text("command") ?: return null
            val env = LinkedHashMap<String, Secret>()
            (exec["env"] as? JsonArray).orEmpty().forEach { element ->
                val pair = element as? JsonObject ?: return@forEach
                val name = pair.text("name") ?: return@forEach
                env[name] = Secret(pair.text("value").orEmpty())
            }
            val args = (exec["args"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            return ExecConfig(command, args, env, exec.text("apiVersion"))
        }

        private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun JsonObject.textMap(key: String): Map<String, String> =
            obj(key)?.entries?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }?.toMap()
                .orEmpty()

        private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
    }
}

/** Why a kubeconfig could not be read at all. */
public enum class KubeconfigProblem {
    /** Not valid JSON or YAML, or a YAML value that contradicts its tag. */
    MALFORMED,

    /** The top level is not an object. */
    NOT_AN_OBJECT,

    /** Two clusters, users or contexts share a name. */
    DUPLICATE_NAME,

    /** A YAML mapping has the same key twice, such as two `server` fields in one cluster. */
    DUPLICATE_KEY,

    /** The YAML exceeds a limit of `YamlLimits.Kubeconfig`: size, nesting, nodes, aliases or documents. */
    TOO_LARGE,

    /** Well-formed YAML that is not accepted: a custom tag such as `!!python/object`, or a non-scalar key. */
    UNSUPPORTED_YAML,

    /** [Kubeconfig.fromYaml] got several documents. [Kubeconfig.fromYamlAll] reads them. */
    MULTIPLE_DOCUMENTS,
}

/**
 * A kubeconfig could not be read. Carries the [problem], a [location] such as `users[3]`, `offset 120` or
 * `line 7, column 5`, and for YAML errors a [detail] such as "mapping values are not allowed here"; never content:
 * kubeconfigs hold tokens and keys, and exception messages end up in logs and crash reports. Never has a cause.
 */
public class KubeconfigException(
    public val problem: KubeconfigProblem,
    public val location: String?,
    /** A fixed description of the problem, such as the YAML decoder's reason. Never contains input text. */
    public val detail: String? = null,
) : IllegalArgumentException(
    "Kubeconfig rejected: ${problem.name}${location?.let { " at $it" }.orEmpty()}${detail?.let { ": $it" }.orEmpty()}",
)
