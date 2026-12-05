package io.github.johnnycube.kubekmp.config

/**
 * How the credentials of one kubeconfig user can be obtained without running a process.
 *
 * Exec credential plugins cannot run on a phone. The well-known ones are therefore mapped
 * to native credential sources of this library. Unknown plugins are reported, so the app
 * can ask the user for a replacement credential.
 */
public sealed interface CredentialPlan {
    public data class StaticToken(val token: String) : CredentialPlan

    public data class ClientCertificate(val certificateData: String, val keyData: String) : CredentialPlan

    public data class Oidc(
        val issuerUrl: String,
        val clientId: String,
        val clientSecret: String? = null,
        val extraScopes: List<String> = emptyList(),
        /** Present only in legacy `auth-provider` entries. Lets the app import a running session. */
        val refreshToken: String? = null,
        val idToken: String? = null,
    ) : CredentialPlan

    public data class Eks(
        val clusterName: String,
        val region: String? = null,
        val roleArn: String? = null,
        val profile: String? = null,
    ) : CredentialPlan

    public data object Gke : CredentialPlan

    public data class Aks(
        val serverId: String,
        val clientId: String? = null,
        val tenantId: String? = null,
        val environment: String? = null,
    ) : CredentialPlan

    /** Basic auth was removed from Kubernetes. The entry cannot work against a current cluster. */
    public data object BasicAuthUnsupported : CredentialPlan

    public data class UnsupportedExec(val command: String, val args: List<String>) : CredentialPlan

    public data class UnsupportedAuthProvider(val name: String) : CredentialPlan

    /** The user entry carries nothing. The cluster may allow anonymous access. */
    public data object Anonymous : CredentialPlan
}

public object CredentialPlanner {
    public fun plan(user: UserEntry): CredentialPlan {
        val certificate = user.clientCertificateData
        val key = user.clientKeyData
        return when {
            user.exec != null -> planExec(user.exec)
            user.authProvider != null -> planAuthProvider(user.authProvider)
            !user.token.isNullOrEmpty() -> CredentialPlan.StaticToken(user.token)
            !certificate.isNullOrEmpty() && !key.isNullOrEmpty() -> CredentialPlan.ClientCertificate(certificate, key)
            !user.username.isNullOrEmpty() -> CredentialPlan.BasicAuthUnsupported
            else -> CredentialPlan.Anonymous
        }
    }

    private fun planExec(exec: ExecConfig): CredentialPlan {
        val command = exec.command.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe")
        val flags = Flags(exec.args)
        val unsupported = CredentialPlan.UnsupportedExec(exec.command, exec.args)
        return when {
            // int128/kubelogin, run as `kubectl oidc-login get-token` or under its own binary name.
            flags.has("oidc-issuer-url") -> {
                val issuer = flags.value("oidc-issuer-url")
                val clientId = flags.value("oidc-client-id")
                if (issuer == null || clientId == null) unsupported
                else CredentialPlan.Oidc(
                    issuerUrl = issuer,
                    clientId = clientId,
                    clientSecret = flags.value("oidc-client-secret"),
                    extraScopes = flags.values("oidc-extra-scope").flatMap { it.split(',') }.filter { it.isNotBlank() },
                )
            }
            command == "aws" && "eks" in exec.args && "get-token" in exec.args -> {
                val cluster = flags.value("cluster-name") ?: flags.value("cluster-id")
                if (cluster == null) unsupported
                else CredentialPlan.Eks(
                    clusterName = cluster,
                    region = flags.value("region") ?: exec.env["AWS_REGION"] ?: exec.env["AWS_DEFAULT_REGION"],
                    roleArn = flags.value("role-arn") ?: flags.value("role"),
                    profile = flags.value("profile") ?: exec.env["AWS_PROFILE"],
                )
            }
            command == "aws-iam-authenticator" && "token" in exec.args -> {
                val cluster = flags.value("cluster-id") ?: flags.value("i")
                if (cluster == null) unsupported
                else CredentialPlan.Eks(
                    clusterName = cluster,
                    region = flags.value("region") ?: exec.env["AWS_REGION"] ?: exec.env["AWS_DEFAULT_REGION"],
                    roleArn = flags.value("role") ?: flags.value("r"),
                    profile = exec.env["AWS_PROFILE"],
                )
            }
            command == "gke-gcloud-auth-plugin" -> CredentialPlan.Gke
            // Azure/kubelogin shares its binary name with int128/kubelogin. The flags tell them apart.
            command == "kubelogin" && flags.has("server-id") -> {
                val serverId = flags.value("server-id")
                if (serverId == null) unsupported
                else CredentialPlan.Aks(
                    serverId = serverId,
                    clientId = flags.value("client-id"),
                    tenantId = flags.value("tenant-id"),
                    environment = flags.value("environment"),
                )
            }
            else -> unsupported
        }
    }

    private fun planAuthProvider(provider: AuthProviderConfig): CredentialPlan {
        val config = provider.config
        return when (provider.name) {
            "oidc" -> {
                val issuer = config["idp-issuer-url"]
                val clientId = config["client-id"]
                if (issuer == null || clientId == null) CredentialPlan.UnsupportedAuthProvider(provider.name)
                else CredentialPlan.Oidc(
                    issuerUrl = issuer,
                    clientId = clientId,
                    clientSecret = config["client-secret"],
                    extraScopes = config["extra-scopes"]?.split(',')?.filter { it.isNotBlank() } ?: emptyList(),
                    refreshToken = config["refresh-token"],
                    idToken = config["id-token"],
                )
            }
            "gcp" -> CredentialPlan.Gke
            "azure" -> {
                val serverId = config["apiserver-id"]
                if (serverId == null) CredentialPlan.UnsupportedAuthProvider(provider.name)
                else CredentialPlan.Aks(serverId, config["client-id"], config["tenant-id"], config["environment"])
            }
            else -> CredentialPlan.UnsupportedAuthProvider(provider.name)
        }
    }

    /** Reads `--flag=value`, `--flag value` and `-f value` forms from an argument list. */
    private class Flags(private val args: List<String>) {
        fun has(name: String): Boolean = values(name).isNotEmpty() || args.any { it.trimStart('-') == name && it.startsWith("-") }

        fun value(name: String): String? = values(name).firstOrNull()

        fun values(name: String): List<String> {
            val result = mutableListOf<String>()
            var index = 0
            while (index < args.size) {
                val arg = args[index]
                if (arg.startsWith("-")) {
                    val body = arg.trimStart('-')
                    val equals = body.indexOf('=')
                    if (equals >= 0) {
                        if (body.substring(0, equals) == name) result += body.substring(equals + 1)
                    } else if (body == name) {
                        val next = args.getOrNull(index + 1)
                        if (next != null && !next.startsWith("-")) {
                            result += next
                            index++
                        }
                    }
                }
                index++
            }
            return result
        }
    }
}
