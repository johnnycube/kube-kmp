package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.array
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.boolean
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.core.stringList
import io.github.johnnycube.kubekmp.core.stringMap
import kotlinx.serialization.json.JsonObject

public data class ClusterEntry(
    val name: String,
    val server: String,
    /** Base64 encoded PEM bundle, as stored in the file. */
    val certificateAuthorityData: String? = null,
    val insecureSkipTlsVerify: Boolean = false,
    val tlsServerName: String? = null,
    val proxyUrl: String? = null,
)

public data class ExecConfig(
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val apiVersion: String? = null,
)

/** The legacy `auth-provider` stanza. kubectl dropped it, but old files still carry it. */
public data class AuthProviderConfig(val name: String, val config: Map<String, String> = emptyMap())

public data class UserEntry(
    val name: String,
    val token: String? = null,
    val clientCertificateData: String? = null,
    val clientKeyData: String? = null,
    val username: String? = null,
    val password: String? = null,
    val exec: ExecConfig? = null,
    val authProvider: AuthProviderConfig? = null,
)

public data class ContextEntry(
    val name: String,
    val cluster: String,
    val user: String,
    val namespace: String? = null,
)

/** A kubeconfig file. One file with several contexts becomes several clusters in the app. */
public data class Kubeconfig(
    val clusters: List<ClusterEntry>,
    val users: List<UserEntry>,
    val contexts: List<ContextEntry>,
    val currentContext: String? = null,
) {
    public fun cluster(name: String): ClusterEntry? = clusters.firstOrNull { it.name == name }

    public fun user(name: String): UserEntry? = users.firstOrNull { it.name == name }

    public companion object {
        /**
         * Reads a kubeconfig from its JSON tree. A YAML file is first converted to the same
         * tree by the YAML parser, which keeps this code independent of the YAML library.
         * Entries that lack a name or a server are skipped, never fatal.
         */
        public fun fromJson(root: JsonObject): Kubeconfig {
            val clusters = root.array("clusters")?.mapNotNull { element ->
                val entry = element.asObjectOrNull() ?: return@mapNotNull null
                val cluster = entry.obj("cluster") ?: return@mapNotNull null
                ClusterEntry(
                    name = entry.string("name") ?: return@mapNotNull null,
                    server = cluster.string("server") ?: return@mapNotNull null,
                    certificateAuthorityData = cluster.string("certificate-authority-data"),
                    insecureSkipTlsVerify = cluster.boolean("insecure-skip-tls-verify") ?: false,
                    tlsServerName = cluster.string("tls-server-name"),
                    proxyUrl = cluster.string("proxy-url"),
                )
            } ?: emptyList()

            val users = root.array("users")?.mapNotNull { element ->
                val entry = element.asObjectOrNull() ?: return@mapNotNull null
                val user = entry.obj("user") ?: JsonObject(emptyMap())
                UserEntry(
                    name = entry.string("name") ?: return@mapNotNull null,
                    token = user.string("token"),
                    clientCertificateData = user.string("client-certificate-data"),
                    clientKeyData = user.string("client-key-data"),
                    username = user.string("username"),
                    password = user.string("password"),
                    exec = user.obj("exec")?.let(::readExec),
                    authProvider = user.obj("auth-provider")?.let { provider ->
                        provider.string("name")?.let { AuthProviderConfig(it, provider.stringMap("config")) }
                    },
                )
            } ?: emptyList()

            val contexts = root.array("contexts")?.mapNotNull { element ->
                val entry = element.asObjectOrNull() ?: return@mapNotNull null
                val context = entry.obj("context") ?: return@mapNotNull null
                ContextEntry(
                    name = entry.string("name") ?: return@mapNotNull null,
                    cluster = context.string("cluster") ?: return@mapNotNull null,
                    user = context.string("user") ?: "",
                    namespace = context.string("namespace"),
                )
            } ?: emptyList()

            return Kubeconfig(clusters, users, contexts, root.string("current-context")?.takeIf { it.isNotEmpty() })
        }

        private fun readExec(exec: JsonObject): ExecConfig? {
            val command = exec.string("command") ?: return null
            val env = LinkedHashMap<String, String>()
            exec.array("env")?.forEach { element ->
                val pair = element.asObjectOrNull() ?: return@forEach
                val name = pair.string("name") ?: return@forEach
                env[name] = pair.string("value").orEmpty()
            }
            return ExecConfig(command, exec.stringList("args"), env, exec.string("apiVersion"))
        }
    }
}
