package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.WebUrl
import kotlin.io.encoding.Base64

/**
 * How the credentials of one kubeconfig user can be obtained without running a process.
 *
 * Exec credential plugins cannot run on a phone. The well-known ones are therefore mapped to native credential
 * sources of this library. Unknown plugins are reported, so the app can ask the user for a replacement credential.
 * Every secret is a [Secret] or [PrivateKeyMaterial], so printing a plan never prints a credential.
 */
public sealed interface CredentialPlan {
    /** A bearer token from the file. */
    public class StaticToken(public val token: Secret) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is StaticToken && other.token == token

        override fun hashCode(): Int = token.hashCode()

        override fun toString(): String = "StaticToken(token=$token)"
    }

    /**
     * A client certificate with its private key. [certificatePem] is public. Import [privateKey] into the platform
     * keystore as non-exportable, then call [PrivateKeyMaterial.wipe].
     */
    public class ClientCertificate(public val certificatePem: String, public val privateKey: PrivateKeyMaterial) : CredentialPlan {
        override fun toString(): String = "ClientCertificate(privateKey=$privateKey)"
    }

    /**
     * Log in with OIDC. [issuerUrl] is https without user info, query or fragment, exactly as written in the file,
     * because the provider's `issuer` must match it byte for byte.
     */
    public class Oidc(
        public val issuerUrl: String,
        public val clientId: String,
        public val clientSecret: Secret? = null,
        public val extraScopes: List<String> = emptyList(),
    ) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is Oidc &&
            other.issuerUrl == issuerUrl &&
            other.clientId == clientId &&
            other.clientSecret == clientSecret &&
            other.extraScopes == extraScopes

        override fun hashCode(): Int {
            var result = issuerUrl.hashCode()
            result = 31 * result + clientId.hashCode()
            result = 31 * result + clientSecret.hashCode()
            result = 31 * result + extraScopes.hashCode()
            return result
        }

        override fun toString(): String = "Oidc(issuerUrl=$issuerUrl, clientId=$clientId, clientSecret=$clientSecret, " +
            "extraScopes=$extraScopes)"
    }

    /**
     * A legacy `auth-provider: oidc` entry that carries tokens. The tokens are unverified: the file may come from
     * anyone. Store them under a fresh imported identity (`OidcIdentity.imported`), never under the identity a
     * login creates, and bind that identity only to the servers of this import. A real login replaces it.
     */
    public class ImportedOidcSession(
        public val oidc: Oidc,
        public val idToken: Secret?,
        public val refreshToken: Secret?,
    ) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is ImportedOidcSession &&
            other.oidc == oidc &&
            other.idToken == idToken &&
            other.refreshToken == refreshToken

        override fun hashCode(): Int {
            var result = oidc.hashCode()
            result = 31 * result + idToken.hashCode()
            result = 31 * result + refreshToken.hashCode()
            return result
        }

        override fun toString(): String = "ImportedOidcSession(oidc=$oidc, idToken=$idToken, refreshToken=$refreshToken)"
    }

    /**
     * A cloud credential plugin (EKS, GKE, AKS) or the legacy `gcp` and `azure` auth providers. Cloud logins come
     * later; until then the cluster is imported without credentials and never receives a token. The file chooses
     * both the token audience and the server, so a plan that sent a cloud token here could hand it to anyone.
     */
    public class UnsupportedUntilCloudLogin(public val cloud: CloudLogin) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is UnsupportedUntilCloudLogin && other.cloud == cloud

        override fun hashCode(): Int = cloud.hashCode()

        override fun toString(): String = "UnsupportedUntilCloudLogin(cloud=$cloud)"
    }

    /** The credential lives in files on the machine the kubeconfig came from. The user must provide them. */
    public class NeedsFiles(public val references: List<FileReference>) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is NeedsFiles && other.references == references

        override fun hashCode(): Int = references.hashCode()

        override fun toString(): String = "NeedsFiles(references=$references)"
    }

    /** Basic auth was removed from Kubernetes. The entry cannot work against a current cluster. */
    public data object BasicAuthUnsupported : CredentialPlan

    /**
     * An exec plugin this library cannot replace. Fields are for display only: control and bidi characters are
     * replaced, values of secret-looking flags and anything shaped like a token are `***`, and of the environment
     * only the names are kept.
     */
    public class UnsupportedExec(
        public val command: String,
        public val args: List<String>,
        public val envNames: List<String> = emptyList(),
    ) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is UnsupportedExec &&
            other.command == command &&
            other.args == args &&
            other.envNames == envNames

        override fun hashCode(): Int {
            var result = command.hashCode()
            result = 31 * result + args.hashCode()
            result = 31 * result + envNames.hashCode()
            return result
        }

        override fun toString(): String = "UnsupportedExec(command=$command, args=$args, envNames=$envNames)"
    }

    /** A legacy auth provider other than `oidc`, `gcp` and `azure`. [name] is sanitized for display. */
    public class UnsupportedAuthProvider(public val name: String) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is UnsupportedAuthProvider && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "UnsupportedAuthProvider(name=$name)"
    }

    /** The entry is recognised but its data is invalid or incomplete. */
    public class Rejected(public val reason: RejectionReason) : CredentialPlan {
        override fun equals(other: Any?): Boolean = other is Rejected && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Rejected(reason=$reason)"
    }

    /** The user entry carries nothing. The cluster may allow anonymous access. */
    public data object Anonymous : CredentialPlan
}

/** Why a credential was rejected. */
public enum class RejectionReason {
    /** The OIDC issuer is not https, or carries user info, a query or a fragment. */
    INVALID_ISSUER_URL,

    /** `client-certificate-data` is not base64 of a PEM certificate. */
    INVALID_CERTIFICATE_DATA,

    /** `client-key-data` is not base64 of a PEM private key. */
    INVALID_KEY_DATA,

    /** Only one of client certificate and client key is given. */
    INCOMPLETE_CLIENT_CERTIFICATE,
}

/**
 * A PEM private key decoded from `client-key-data`.
 *
 * A [ByteArray] rather than a String so the consumer can overwrite it: import [pemBytes] into the platform
 * keystore, then call [wipe]. The array is not copied, so the wipe reaches the only decoded copy. The base64 text
 * in the parsed kubeconfig tree is an immutable String and cannot be wiped; drop the tree after import.
 */
public class PrivateKeyMaterial internal constructor(private val bytes: ByteArray) {
    /** True after [wipe]. */
    public var isWiped: Boolean = false
        private set

    /** The PEM bytes. The same array on every call. Throws after [wipe]. */
    public fun pemBytes(): ByteArray {
        check(!isWiped) { "The private key was wiped" }
        return bytes
    }

    /** Overwrites the key with zeros. */
    public fun wipe() {
        bytes.fill(0)
        isWiped = true
    }

    override fun toString(): String = "PrivateKeyMaterial(***)"
}

/** A file the kubeconfig points to. [path] is sanitized for display; the library never opens it. */
public class FileReference(public val field: FileField, public val path: String) {
    override fun equals(other: Any?): Boolean = other is FileReference && other.field == field && other.path == path

    override fun hashCode(): Int {
        var result = field.hashCode()
        result = 31 * result + path.hashCode()
        return result
    }

    override fun toString(): String = "FileReference(field=$field, path=$path)"
}

/** Kubeconfig fields that name a file. */
public enum class FileField(public val key: String) {
    CERTIFICATE_AUTHORITY("certificate-authority"),
    CLIENT_CERTIFICATE("client-certificate"),
    CLIENT_KEY("client-key"),
    TOKEN_FILE("tokenFile"),
}

/**
 * What a cloud plugin entry asked for, validated so the cloud login work starts from trusted values. A value that
 * fails validation is dropped and its flag name listed in [droppedParameters]; it is never interpolated anywhere.
 */
public sealed interface CloudLogin {
    /** Flag or config names whose values failed validation. */
    public val droppedParameters: List<String>

    /** `aws eks get-token` or `aws-iam-authenticator token`. */
    public class Eks(
        public val clusterName: String?,
        /** An AWS region such as `eu-central-1`. */
        public val region: String? = null,
        /** An IAM role ARN. */
        public val roleArn: String? = null,
        public val profile: String? = null,
        override val droppedParameters: List<String> = emptyList(),
    ) : CloudLogin {
        override fun equals(other: Any?): Boolean = other is Eks &&
            other.clusterName == clusterName &&
            other.region == region &&
            other.roleArn == roleArn &&
            other.profile == profile &&
            other.droppedParameters == droppedParameters

        override fun hashCode(): Int {
            var result = clusterName.hashCode()
            result = 31 * result + region.hashCode()
            result = 31 * result + roleArn.hashCode()
            result = 31 * result + profile.hashCode()
            result = 31 * result + droppedParameters.hashCode()
            return result
        }

        override fun toString(): String = "Eks(clusterName=$clusterName, region=$region, roleArn=$roleArn, profile=$profile, " +
            "droppedParameters=$droppedParameters)"
    }

    /** `gke-gcloud-auth-plugin` or the `gcp` auth provider. Tokens in the `gcp` config are ignored. */
    public class Gke(override val droppedParameters: List<String> = emptyList()) : CloudLogin {
        override fun equals(other: Any?): Boolean = other is Gke && other.droppedParameters == droppedParameters

        override fun hashCode(): Int = droppedParameters.hashCode()

        override fun toString(): String = "Gke(droppedParameters=$droppedParameters)"
    }

    /** Azure `kubelogin` or the `azure` auth provider. Tokens in the `azure` config are ignored. */
    public class Aks(
        /** The AKS server application id, a GUID. */
        public val serverId: String?,
        /** A GUID. */
        public val clientId: String? = null,
        /** A GUID or a DNS name such as `contoso.onmicrosoft.com`. */
        public val tenantId: String? = null,
        public val environment: AzureEnvironment? = null,
        override val droppedParameters: List<String> = emptyList(),
    ) : CloudLogin {
        override fun equals(other: Any?): Boolean = other is Aks &&
            other.serverId == serverId &&
            other.clientId == clientId &&
            other.tenantId == tenantId &&
            other.environment == environment &&
            other.droppedParameters == droppedParameters

        override fun hashCode(): Int {
            var result = serverId.hashCode()
            result = 31 * result + clientId.hashCode()
            result = 31 * result + tenantId.hashCode()
            result = 31 * result + environment.hashCode()
            result = 31 * result + droppedParameters.hashCode()
            return result
        }

        override fun toString(): String = "Aks(serverId=$serverId, clientId=$clientId, tenantId=$tenantId, environment=$environment, " +
            "droppedParameters=$droppedParameters)"
    }
}

/** The Azure clouds kubelogin knows by name. Azure Stack needs a config file and is not supported. */
public enum class AzureEnvironment(public val kubeloginName: String) {
    PUBLIC("AzurePublicCloud"),
    CHINA("AzureChinaCloud"),
    US_GOVERNMENT("AzureUSGovernmentCloud"),
    ;

    public companion object {
        /** Parses a kubelogin environment name, ignoring case. Null for anything else. */
        public fun parse(name: String): AzureEnvironment? = entries.firstOrNull { it.kubeloginName.equals(name, ignoreCase = true) }
    }
}

/** Maps a kubeconfig user to a [CredentialPlan]. Pure: reads no files, runs no processes. */
public object CredentialPlanner {
    private val base64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    private val kubeloginValueFlags = setOf(
        "oidc-issuer-url", "oidc-client-id", "oidc-client-secret", "oidc-extra-scope", "server-id", "client-id", "tenant-id",
        "environment", "login", "client-secret", "certificate-authority", "certificate-authority-data", "token-cache-dir",
        "grant-type", "listen-address", "oidc-redirect-url", "username", "password", "oidc-auth-request-extra-params",
        "oidc-pkce-method", "oidc-use-access-token", "authentication-timeout-sec", "browser-command", "pop-claims",
    )
    private val awsValueFlags = setOf(
        "region", "cluster-name", "cluster-id", "role-arn", "role", "profile", "output", "endpoint-url", "session-name",
        "forward-session-name", "external-id", "cli-read-timeout", "cli-connect-timeout", "cli-binary-format", "query", "color",
        "ca-bundle",
    )

    /** The plan for [user]. Precedence: exec, auth provider, token, token file, client certificate, basic auth. */
    public fun plan(user: UserEntry): CredentialPlan {
        val certificatePresent = user.clientCertificateData != null || user.clientCertificateFile != null
        val keyPresent = user.clientKeyData != null || user.clientKeyFile != null
        return when {
            user.exec != null -> planExec(user.exec)
            user.authProvider != null -> planAuthProvider(user.authProvider)
            user.token != null && !user.token.isEmpty -> CredentialPlan.StaticToken(user.token)
            user.tokenFile != null ->
                CredentialPlan.NeedsFiles(listOf(FileReference(FileField.TOKEN_FILE, DisplayText.sanitize(user.tokenFile))))
            certificatePresent || keyPresent -> planCertificate(user, certificatePresent, keyPresent)
            !user.username.isNullOrEmpty() -> CredentialPlan.BasicAuthUnsupported
            else -> CredentialPlan.Anonymous
        }
    }

    private fun planCertificate(user: UserEntry, certificatePresent: Boolean, keyPresent: Boolean): CredentialPlan {
        if (!certificatePresent || !keyPresent) return CredentialPlan.Rejected(RejectionReason.INCOMPLETE_CLIENT_CERTIFICATE)
        val certificateData = user.clientCertificateData
        val keyData = user.clientKeyData
        if (certificateData != null && keyData != null) {
            val certificate = decodePem(certificateData, "CERTIFICATE")?.decodeToString()
                ?: return CredentialPlan.Rejected(RejectionReason.INVALID_CERTIFICATE_DATA)
            val key = decodePem(keyData.reveal(), "PRIVATE KEY") ?: return CredentialPlan.Rejected(RejectionReason.INVALID_KEY_DATA)
            return CredentialPlan.ClientCertificate(certificate, PrivateKeyMaterial(key))
        }
        val files = buildList {
            user.clientCertificateFile?.takeIf { certificateData == null }
                ?.let { add(FileReference(FileField.CLIENT_CERTIFICATE, DisplayText.sanitize(it))) }
            user.clientKeyFile?.takeIf { keyData == null }?.let { add(FileReference(FileField.CLIENT_KEY, DisplayText.sanitize(it))) }
        }
        return CredentialPlan.NeedsFiles(files)
    }

    /** Base64 to bytes, accepted only when the result is PEM with a [label] block. */
    private fun decodePem(data: String, label: String): ByteArray? {
        val bytes = try {
            base64.decode(data.filterNot { it == '\n' || it == '\r' || it == ' ' })
        } catch (_: IllegalArgumentException) {
            return null
        }
        val text = bytes.decodeToString()
        val ok = Regex("-----BEGIN [A-Z ]*$label-----").containsMatchIn(text)
        if (!ok) bytes.fill(0)
        return bytes.takeIf { ok }
    }

    private fun planExec(exec: ExecConfig): CredentialPlan {
        val command = exec.command.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe")
        val kubelogin = PflagArgs(exec.args, kubeloginValueFlags)
        val unsupported = CredentialPlan.UnsupportedExec(
            command = DisplayText.sanitize(exec.command),
            args = DisplayText.redactArgs(exec.args),
            envNames = exec.env.keys.map(DisplayText::sanitize),
        )
        return when {
            // int128/kubelogin, run as `kubectl oidc-login get-token` or under its own binary name.
            kubelogin.has("oidc-issuer-url") -> {
                val issuer = kubelogin.value("oidc-issuer-url")
                val clientId = kubelogin.value("oidc-client-id")
                if (issuer == null || clientId == null) {
                    unsupported
                } else {
                    oidc(
                        issuer = issuer,
                        clientId = clientId,
                        clientSecret = kubelogin.value("oidc-client-secret"),
                        scopes = kubelogin.values("oidc-extra-scope").flatMap { it.split(',') },
                    )
                }
            }
            command == "aws" -> {
                val aws = PflagArgs(exec.args, awsValueFlags)
                val positionals = aws.positionals
                val eksGetToken = positionals.indexOf("eks").let { it >= 0 && positionals.getOrNull(it + 1) == "get-token" }
                if (!eksGetToken) {
                    unsupported
                } else {
                    eks(
                        cluster = aws.value("cluster-name") ?: aws.value("cluster-id"),
                        region = aws.value("region") ?: envRegion(exec),
                        roleArn = aws.value("role-arn"),
                        profile = aws.value("profile") ?: exec.env["AWS_PROFILE"]?.reveal(),
                    )
                }
            }
            command == "aws-iam-authenticator" -> {
                val authenticator = PflagArgs(exec.args, awsValueFlags, shorthands = mapOf('i' to "cluster-id", 'r' to "role"))
                if (authenticator.positionals.firstOrNull() != "token") {
                    unsupported
                } else {
                    eks(
                        cluster = authenticator.value("cluster-id"),
                        region = authenticator.value("region") ?: envRegion(exec),
                        roleArn = authenticator.value("role"),
                        profile = exec.env["AWS_PROFILE"]?.reveal(),
                    )
                }
            }
            command == "gke-gcloud-auth-plugin" -> CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Gke())
            // Azure/kubelogin shares its binary name with int128/kubelogin. The flags tell them apart.
            command == "kubelogin" && kubelogin.has("server-id") -> aks(
                serverId = kubelogin.value("server-id"),
                clientId = kubelogin.value("client-id"),
                tenantId = kubelogin.value("tenant-id"),
                environment = kubelogin.value("environment"),
                names = AksNames("server-id", "client-id", "tenant-id", "environment"),
            )
            else -> unsupported
        }
    }

    private fun envRegion(exec: ExecConfig): String? = (exec.env["AWS_REGION"] ?: exec.env["AWS_DEFAULT_REGION"])?.reveal()

    private fun planAuthProvider(provider: AuthProviderConfig): CredentialPlan {
        val config = provider.config
        return when (provider.name) {
            "oidc" -> {
                val issuer = config["idp-issuer-url"]
                val clientId = config["client-id"]
                if (issuer == null || clientId == null) return CredentialPlan.UnsupportedAuthProvider(provider.name)
                val oidc = oidc(issuer, clientId, config["client-secret"], config["extra-scopes"]?.split(',').orEmpty())
                val idToken = config["id-token"]?.takeIf { it.isNotEmpty() }?.let(::Secret)
                val refreshToken = config["refresh-token"]?.takeIf { it.isNotEmpty() }?.let(::Secret)
                if (oidc is CredentialPlan.Oidc && (idToken != null || refreshToken != null)) {
                    CredentialPlan.ImportedOidcSession(oidc, idToken, refreshToken)
                } else {
                    oidc
                }
            }
            "gcp" -> CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Gke())
            "azure" -> aks(
                serverId = config["apiserver-id"],
                clientId = config["client-id"],
                tenantId = config["tenant-id"],
                environment = config["environment"],
                names = AksNames("apiserver-id", "client-id", "tenant-id", "environment"),
            )
            else -> CredentialPlan.UnsupportedAuthProvider(DisplayText.sanitize(provider.name))
        }
    }

    private fun oidc(issuer: String, clientId: String, clientSecret: String?, scopes: List<String>): CredentialPlan {
        val url = WebUrl.parseOrNull(issuer)
        if (url == null || !url.isHttps || url.hasUserInfo || url.query != null || url.fragment != null) {
            return CredentialPlan.Rejected(RejectionReason.INVALID_ISSUER_URL)
        }
        return CredentialPlan.Oidc(
            issuerUrl = issuer,
            clientId = clientId,
            clientSecret = clientSecret?.takeIf { it.isNotEmpty() }?.let(::Secret),
            extraScopes = scopes.map { it.trim() }.filter(CloudParameters::isScopeToken).distinct(),
        )
    }

    private fun eks(cluster: String?, region: String?, roleArn: String?, profile: String?): CredentialPlan {
        val dropped = mutableListOf<String>()
        fun checked(name: String, value: String?, valid: (String) -> Boolean): String? =
            value?.takeIf(valid).also { if (value != null && it == null) dropped += name }
        val login = CloudLogin.Eks(
            clusterName = checked("cluster-name", cluster, CloudParameters::isEksClusterName),
            region = checked("region", region, CloudParameters::isAwsRegion),
            roleArn = checked("role-arn", roleArn, CloudParameters::isIamRoleArn),
            profile = checked("profile", profile, CloudParameters::isAwsProfile),
            droppedParameters = dropped,
        )
        return CredentialPlan.UnsupportedUntilCloudLogin(login)
    }

    private class AksNames(val serverId: String, val clientId: String, val tenantId: String, val environment: String)

    private fun aks(serverId: String?, clientId: String?, tenantId: String?, environment: String?, names: AksNames): CredentialPlan {
        val dropped = mutableListOf<String>()
        fun checked(name: String, value: String?, valid: (String) -> Boolean): String? =
            value?.takeIf(valid).also { if (value != null && it == null) dropped += name }
        val parsedEnvironment = environment?.let(AzureEnvironment::parse)
        if (environment != null && parsedEnvironment == null) dropped += names.environment
        val login = CloudLogin.Aks(
            serverId = checked(names.serverId, serverId, CloudParameters::isGuid),
            clientId = checked(names.clientId, clientId, CloudParameters::isGuid),
            tenantId = checked(names.tenantId, tenantId) { CloudParameters.isGuid(it) || CloudParameters.isDnsName(it) },
            environment = parsedEnvironment,
            droppedParameters = dropped,
        )
        return CredentialPlan.UnsupportedUntilCloudLogin(login)
    }
}

/** Validation of values that later become parts of cloud hostnames, URLs or signed requests. */
internal object CloudParameters {
    private val awsRegion = Regex("[a-z]{2}(-[a-z]+){1,3}-[0-9]{1,2}")
    private val iamRoleArn = Regex("arn:aws(-cn|-us-gov|-iso|-iso-b|-iso-e|-iso-f)?:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}")
    private val eksClusterName = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,99}")
    private val awsProfile = Regex("[A-Za-z0-9._@+-]{1,128}")
    private val guid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val dnsLabel = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

    fun isAwsRegion(value: String): Boolean = value.length <= 32 && awsRegion.matches(value)

    fun isIamRoleArn(value: String): Boolean = iamRoleArn.matches(value)

    fun isEksClusterName(value: String): Boolean = eksClusterName.matches(value)

    fun isAwsProfile(value: String): Boolean = awsProfile.matches(value)

    fun isGuid(value: String): Boolean = guid.matches(value)

    fun isDnsName(value: String): Boolean {
        val lower = value.lowercase()
        val labels = lower.split('.')
        return lower.length <= 253 && labels.size >= 2 && labels.all(dnsLabel::matches) && labels.last().any { it.isLetter() }
    }

    // RFC 6749 section 3.3: scope-token = 1*( %x21 / %x23-5B / %x5D-7E )
    fun isScopeToken(scope: String): Boolean =
        scope.isNotEmpty() && scope.all { it.code == 0x21 || it.code in 0x23..0x5B || it.code in 0x5D..0x7E }
}
