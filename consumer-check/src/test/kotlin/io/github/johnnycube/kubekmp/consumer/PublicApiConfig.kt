@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.config.AuthKind
import io.github.johnnycube.kubekmp.config.AuthProviderConfig
import io.github.johnnycube.kubekmp.config.AzureEnvironment
import io.github.johnnycube.kubekmp.config.CloudLogin
import io.github.johnnycube.kubekmp.config.ClusterEntry
import io.github.johnnycube.kubekmp.config.ContextEntry
import io.github.johnnycube.kubekmp.config.ContextReport
import io.github.johnnycube.kubekmp.config.CredentialPlan
import io.github.johnnycube.kubekmp.config.CredentialPlanner
import io.github.johnnycube.kubekmp.config.ExecConfig
import io.github.johnnycube.kubekmp.config.FileField
import io.github.johnnycube.kubekmp.config.FileReference
import io.github.johnnycube.kubekmp.config.FindingCode
import io.github.johnnycube.kubekmp.config.ImportFinding
import io.github.johnnycube.kubekmp.config.ImportReport
import io.github.johnnycube.kubekmp.config.ImportStatus
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.config.KubeconfigException
import io.github.johnnycube.kubekmp.config.KubeconfigProblem
import io.github.johnnycube.kubekmp.config.PrivateKeyMaterial
import io.github.johnnycube.kubekmp.config.RejectionReason
import io.github.johnnycube.kubekmp.config.ServerReport
import io.github.johnnycube.kubekmp.config.Severity
import io.github.johnnycube.kubekmp.config.TlsMode
import io.github.johnnycube.kubekmp.config.UserEntry
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import kotlinx.serialization.json.JsonObject

// Every public declaration of kube-kmp-config, as PublicApiCore.kt says.

private class ConfigApi {
    fun kubeconfig(text: String, json: JsonObject, token: Secret) {
        val parsed: Kubeconfig = Kubeconfig.fromYaml(text = text)
        val all: List<Kubeconfig> = Kubeconfig.fromYamlAll(text = text)
        val fromJsonText: Kubeconfig = Kubeconfig.parseJson(text = "{}")
        val fromJson: Kubeconfig = Kubeconfig.fromJson(root = json)
        val cluster = ClusterEntry(
            name = "lab",
            server = "https://192.0.2.1:6443",
            certificateAuthorityData = "LS0t",
            certificateAuthorityFile = null,
            insecureSkipTlsVerify = false,
            tlsServerName = "kubernetes",
            hasProxyUrl = false,
        )
        val clusterShort = ClusterEntry(name = "lab", server = "https://192.0.2.1:6443")
        val clusterParts: List<Any?> = listOf(
            cluster.name,
            cluster.server,
            cluster.certificateAuthorityData,
            cluster.certificateAuthorityFile,
            cluster.insecureSkipTlsVerify,
            cluster.tlsServerName,
            cluster.hasProxyUrl,
        )
        val exec = ExecConfig(command = "kubelogin", args = listOf("get-token"), env = mapOf("A" to token), apiVersion = "v1")
        val execShort = ExecConfig(command = "kubelogin")
        val execParts: List<Any?> = listOf(exec.command, exec.args, exec.env, exec.apiVersion)
        val provider = AuthProviderConfig(name = "oidc", config = mapOf("client-id" to "k"))
        val providerShort = AuthProviderConfig(name = "oidc")
        val providerParts: List<Any> = listOf(provider.name, provider.config)
        val user = UserEntry(
            name = "admin",
            token = token,
            tokenFile = null,
            clientCertificateData = null,
            clientCertificateFile = null,
            clientKeyData = null,
            clientKeyFile = null,
            username = null,
            password = null,
            exec = exec,
            authProvider = provider,
            impersonates = false,
        )
        val userShort = UserEntry(name = "admin")
        val userParts: List<Any?> = listOf(
            user.name, user.token, user.tokenFile, user.clientCertificateData, user.clientCertificateFile, user.clientKeyData,
            user.clientKeyFile, user.username, user.password, user.exec, user.authProvider, user.impersonates,
        )
        val context = ContextEntry(name = "lab", cluster = "lab", user = "admin", namespace = "shop")
        val contextShort = ContextEntry(name = "lab", cluster = "lab", user = "admin")
        val contextParts: List<String?> = listOf(context.name, context.cluster, context.user, context.namespace)
        val config = Kubeconfig(
            clusters = listOf(cluster),
            users = listOf(user),
            contexts = listOf(context),
            currentContext = "lab",
            skippedEntries = emptyList(),
        )
        val configShort = Kubeconfig(clusters = listOf(cluster), users = listOf(user), contexts = listOf(context))
        val configParts: List<Any?> = listOf(config.clusters, config.users, config.contexts, config.currentContext, config.skippedEntries)
        val foundCluster: ClusterEntry? = config.cluster(name = "lab")
        val foundUser: UserEntry? = config.user(name = "admin")
        val refused = KubeconfigException(problem = KubeconfigProblem.MALFORMED, location = "users[0]", detail = "bad")
        val refusedShort = KubeconfigException(problem = KubeconfigProblem.TOO_LARGE, location = null)
        val refusedParts: List<Any?> = listOf(refused.problem, refused.location, refused.detail)
        val problems: List<KubeconfigProblem> = listOf(
            KubeconfigProblem.DUPLICATE_KEY,
            KubeconfigProblem.DUPLICATE_NAME,
            KubeconfigProblem.MALFORMED,
            KubeconfigProblem.MULTIPLE_DOCUMENTS,
            KubeconfigProblem.NOT_AN_OBJECT,
            KubeconfigProblem.TOO_LARGE,
            KubeconfigProblem.UNSUPPORTED_YAML,
        )
    }

    fun plans(user: UserEntry, token: Secret, key: PrivateKeyMaterial) {
        val plan: CredentialPlan = CredentialPlanner.plan(user = user)
        val oidc = CredentialPlan.Oidc(
            issuerUrl = "https://example.org",
            clientId = "k",
            clientSecret = token,
            extraScopes = listOf("groups"),
        )
        val oidcShort = CredentialPlan.Oidc(issuerUrl = "https://example.org", clientId = "k")
        val plans: List<CredentialPlan> = listOf(
            CredentialPlan.StaticToken(token = token),
            CredentialPlan.ClientCertificate(certificatePem = "pem", privateKey = key),
            oidc,
            CredentialPlan.ImportedOidcSession(oidc = oidc, idToken = token, refreshToken = null),
            CredentialPlan.UnsupportedUntilCloudLogin(cloud = CloudLogin.Gke()),
            CredentialPlan.NeedsFiles(references = listOf(FileReference(field = FileField.TOKEN_FILE, path = "/t"))),
            CredentialPlan.BasicAuthUnsupported,
            CredentialPlan.UnsupportedExec(command = "aws", args = listOf("eks"), envNames = listOf("AWS_PROFILE")),
            CredentialPlan.UnsupportedExec(command = "aws", args = emptyList()),
            CredentialPlan.UnsupportedAuthProvider(name = "gcp"),
            CredentialPlan.Rejected(reason = RejectionReason.INVALID_KEY_DATA),
            CredentialPlan.Anonymous,
        )
        val staticToken: Secret = CredentialPlan.StaticToken(token = token).token
        val certificate = CredentialPlan.ClientCertificate(certificatePem = "pem", privateKey = key)
        val certificateParts: List<Any> = listOf(certificate.certificatePem, certificate.privateKey)
        val oidcParts: List<Any?> = listOf(oidc.issuerUrl, oidc.clientId, oidc.clientSecret, oidc.extraScopes)
        val session = CredentialPlan.ImportedOidcSession(oidc = oidc, idToken = null, refreshToken = token)
        val sessionParts: List<Any?> = listOf(session.oidc, session.idToken, session.refreshToken)
        val cloud: CloudLogin = CredentialPlan.UnsupportedUntilCloudLogin(cloud = CloudLogin.Gke()).cloud
        val references: List<FileReference> = CredentialPlan.NeedsFiles(references = emptyList()).references
        val unsupportedExec = CredentialPlan.UnsupportedExec(command = "aws", args = emptyList())
        val execParts: List<Any> = listOf(unsupportedExec.command, unsupportedExec.args, unsupportedExec.envNames)
        val providerName: String = CredentialPlan.UnsupportedAuthProvider(name = "gcp").name
        val rejected: RejectionReason = CredentialPlan.Rejected(reason = RejectionReason.INVALID_ISSUER_URL).reason
        val reasons: List<RejectionReason> = listOf(
            RejectionReason.INCOMPLETE_CLIENT_CERTIFICATE,
            RejectionReason.INVALID_CERTIFICATE_DATA,
            RejectionReason.INVALID_ISSUER_URL,
            RejectionReason.INVALID_KEY_DATA,
        )
        val pem: ByteArray = key.pemBytes()
        key.wipe()
        val wiped: Boolean = key.isWiped
        val reference = FileReference(field = FileField.CLIENT_KEY, path = "/k")
        val referenceParts: List<Any> = listOf(reference.field, reference.path)
        val fields: List<FileField> = listOf(
            FileField.CERTIFICATE_AUTHORITY,
            FileField.CLIENT_CERTIFICATE,
            FileField.CLIENT_KEY,
            FileField.TOKEN_FILE,
        )
        val fieldKey: String = FileField.CLIENT_KEY.key
    }

    fun clouds() {
        val eks = CloudLogin.Eks(
            clusterName = "c",
            region = "eu-central-1",
            roleArn = null,
            profile = null,
            droppedParameters = emptyList(),
        )
        val eksShort = CloudLogin.Eks(clusterName = "c")
        val eksParts: List<Any?> = listOf(eks.clusterName, eks.region, eks.roleArn, eks.profile, eks.droppedParameters)
        val gke = CloudLogin.Gke(droppedParameters = listOf("x"))
        val gkeShort = CloudLogin.Gke()
        val gkeDropped: List<String> = gke.droppedParameters
        val aks = CloudLogin.Aks(
            serverId = "s",
            clientId = "c",
            tenantId = "t",
            environment = AzureEnvironment.PUBLIC,
            droppedParameters = emptyList(),
        )
        val aksShort = CloudLogin.Aks(serverId = "s")
        val aksParts: List<Any?> = listOf(aks.serverId, aks.clientId, aks.tenantId, aks.environment, aks.droppedParameters)
        val cloud: CloudLogin = aks
        val dropped: List<String> = cloud.droppedParameters
        val environments: List<AzureEnvironment> = listOf(AzureEnvironment.CHINA, AzureEnvironment.PUBLIC, AzureEnvironment.US_GOVERNMENT)
        val name: String = AzureEnvironment.PUBLIC.kubeloginName
        val parsed: AzureEnvironment? = AzureEnvironment.parse(name = "AzurePublicCloud")
    }

    fun report(config: Kubeconfig, plan: CredentialPlan, origin: ServerOrigin) {
        val report: ImportReport = ImportReport.of(config = config)
        val built = ImportReport(contexts = emptyList(), credentials = emptyMap(), currentContext = null, skippedEntries = emptyList())
        val reportParts: List<Any?> = listOf(report.contexts, report.credentials, report.currentContext, report.skippedEntries)
        val server = ServerReport(url = "https://192.0.2.1:6443", origin = origin, basePath = "")
        val serverParts: List<Any> = listOf(server.url, server.origin, server.basePath)
        val finding = ImportFinding(code = FindingCode.PLAINTEXT_HTTP, field = "clusters[0].cluster.server")
        val findingParts: List<Any> = listOf(finding.code, finding.field)
        val context = ContextReport(
            contextName = "lab",
            clusterName = "lab",
            userName = "admin",
            namespace = null,
            isCurrent = true,
            server = server,
            tls = TlsMode.CUSTOM_CA,
            tlsServerName = null,
            auth = AuthKind.STATIC_TOKEN,
            credential = plan,
            issuerHost = null,
            findings = listOf(finding),
        )
        val contextParts: List<Any?> = listOf(
            context.contextName, context.clusterName, context.userName, context.namespace, context.isCurrent, context.server,
            context.tls, context.tlsServerName, context.auth, context.credential, context.issuerHost, context.findings, context.status,
        )
        val modes: List<TlsMode> = listOf(
            TlsMode.CUSTOM_CA,
            TlsMode.CUSTOM_CA_FILE,
            TlsMode.INSECURE_SKIP_VERIFY,
            TlsMode.INVALID,
            TlsMode.PLAINTEXT_HTTP,
            TlsMode.SYSTEM_ROOTS,
        )
        val kinds: List<AuthKind> = listOf(
            AuthKind.ANONYMOUS, AuthKind.BASIC_AUTH, AuthKind.CLIENT_CERTIFICATE, AuthKind.CLOUD_LOGIN, AuthKind.IMPORTED_OIDC_SESSION,
            AuthKind.INVALID, AuthKind.NEEDS_FILES, AuthKind.OIDC, AuthKind.STATIC_TOKEN, AuthKind.UNSUPPORTED_AUTH_PROVIDER,
            AuthKind.UNSUPPORTED_EXEC,
        )
        val kind: AuthKind = AuthKind.of(plan = plan)
        val severities: List<Severity> = listOf(
            Severity.BLOCKING,
            Severity.INFO,
            Severity.NEEDS_INPUT,
            Severity.NEEDS_OPT_IN,
            Severity.WARNING,
        )
        val statuses: List<ImportStatus> = listOf(
            ImportStatus.BLOCKED,
            ImportStatus.NEEDS_INPUT,
            ImportStatus.NEEDS_OPT_IN,
            ImportStatus.READY,
        )
        val codes: List<FindingCode> = listOf(
            FindingCode.AUTH_PROVIDER_UNSUPPORTED, FindingCode.BASIC_AUTH_UNSUPPORTED, FindingCode.CA_DATA_INVALID,
            FindingCode.CLOUD_LOGIN_REQUIRED, FindingCode.CLOUD_PARAMETER_DROPPED, FindingCode.CLUSTER_NOT_FOUND,
            FindingCode.CREDENTIALS_WITHHELD_OVER_HTTP, FindingCode.CREDENTIAL_INVALID, FindingCode.EXEC_PLUGIN_UNSUPPORTED,
            FindingCode.FILE_NOT_READ, FindingCode.IMPERSONATION_UNSUPPORTED, FindingCode.IMPORTED_SESSION_UNVERIFIED,
            FindingCode.INSECURE_SKIP_TLS_VERIFY, FindingCode.NAMESPACE_INVALID, FindingCode.PLAINTEXT_HTTP,
            FindingCode.PROXY_URL_UNSUPPORTED, FindingCode.SERVER_URL_HAS_FRAGMENT, FindingCode.SERVER_URL_HAS_QUERY,
            FindingCode.SERVER_URL_HAS_USER_INFO, FindingCode.SERVER_URL_INVALID, FindingCode.SKIP_VERIFY_WITH_CA,
            FindingCode.TLS_SERVER_NAME_INVALID, FindingCode.USER_NOT_FOUND,
        )
        val severity: Severity = FindingCode.PLAINTEXT_HTTP.severity
    }
}
