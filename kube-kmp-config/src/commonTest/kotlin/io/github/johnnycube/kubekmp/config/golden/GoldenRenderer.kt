package io.github.johnnycube.kubekmp.config.golden

import io.github.johnnycube.kubekmp.config.CloudLogin
import io.github.johnnycube.kubekmp.config.ContextReport
import io.github.johnnycube.kubekmp.config.CredentialPlan
import io.github.johnnycube.kubekmp.config.ImportReport
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.config.UserEntry
import io.github.johnnycube.kubekmp.core.Secret

/**
 * Renders the parsed model, each user's credential plan and the import report as stable, reviewable text: the
 * golden output. Secrets are rendered as `secret`, never revealed, and certificate data only as present.
 */
internal object GoldenRenderer {
    fun render(config: Kubeconfig, report: ImportReport): String = buildString {
        appendLine("current-context: ${config.currentContext ?: "-"}")
        if (config.skippedEntries.isNotEmpty()) appendLine("skipped: ${config.skippedEntries}")
        for (cluster in config.clusters) {
            appendLine("cluster ${cluster.name}")
            appendLine("  server: ${cluster.server}")
            cluster.certificateAuthorityData?.let { appendLine("  certificate-authority-data: present") }
            cluster.certificateAuthorityFile?.let { appendLine("  certificate-authority: $it") }
            if (cluster.insecureSkipTlsVerify) appendLine("  insecure-skip-tls-verify: true")
            cluster.tlsServerName?.let { appendLine("  tls-server-name: $it") }
            if (cluster.hasProxyUrl) appendLine("  proxy-url: present")
        }
        for (user in config.users) {
            appendLine("user ${user.name}")
            user(user)
            plan("  plan: ", "    ", report.credentials.getValue(user.name))
        }
        for (context in report.contexts) context(context)
    }

    private fun StringBuilder.user(user: UserEntry) {
        user.token?.let { appendLine("  token: ${secret(it)}") }
        user.tokenFile?.let { appendLine("  tokenFile: $it") }
        user.clientCertificateData?.let { appendLine("  client-certificate-data: present") }
        user.clientCertificateFile?.let { appendLine("  client-certificate: $it") }
        user.clientKeyData?.let { appendLine("  client-key-data: ${secret(it)}") }
        user.clientKeyFile?.let { appendLine("  client-key: $it") }
        user.username?.let { appendLine("  username: $it") }
        user.password?.let { appendLine("  password: ${secret(it)}") }
        user.exec?.let { exec ->
            appendLine("  exec: ${exec.command} (${exec.apiVersion ?: "no apiVersion"})")
            exec.args.forEach { appendLine("    arg: $it") }
            exec.env.forEach { (name, value) -> appendLine("    env: $name=${secret(value)}") }
        }
        user.authProvider?.let { provider ->
            appendLine("  auth-provider: ${provider.name}")
            provider.config.keys.sorted().forEach { appendLine("    config: $it") }
        }
        if (user.impersonates) appendLine("  impersonates: true")
    }

    private fun StringBuilder.plan(prefix: String, indent: String, plan: CredentialPlan) {
        when (plan) {
            is CredentialPlan.StaticToken -> appendLine("${prefix}StaticToken(${secret(plan.token)})")
            is CredentialPlan.ClientCertificate -> {
                appendLine("${prefix}ClientCertificate")
                appendLine("${indent}certificate: ${pemLabel(plan.certificatePem)}")
                appendLine("${indent}key: ${pemLabel(plan.privateKey.pemBytes().decodeToString())}")
            }
            is CredentialPlan.Oidc -> {
                appendLine("${prefix}Oidc")
                appendLine("${indent}issuer: ${plan.issuerUrl}")
                appendLine("${indent}client-id: ${plan.clientId}")
                plan.clientSecret?.let { appendLine("${indent}client-secret: ${secret(it)}") }
                appendLine("${indent}extra-scopes: ${plan.extraScopes}")
            }
            is CredentialPlan.ImportedOidcSession -> {
                appendLine("${prefix}ImportedOidcSession")
                plan.idToken?.let { appendLine("${indent}id-token: ${secret(it)}") }
                plan.refreshToken?.let { appendLine("${indent}refresh-token: ${secret(it)}") }
                plan("${indent}session: ", "$indent  ", plan.oidc)
            }
            is CredentialPlan.UnsupportedUntilCloudLogin -> {
                appendLine("${prefix}UnsupportedUntilCloudLogin")
                cloud(indent, plan.cloud)
            }
            is CredentialPlan.UnsupportedExec -> {
                appendLine("${prefix}UnsupportedExec(${plan.command})")
                plan.args.forEach { appendLine("${indent}arg: $it") }
                plan.envNames.forEach { appendLine("${indent}env: $it") }
            }
            else -> appendLine("$prefix$plan")
        }
    }

    private fun StringBuilder.cloud(indent: String, cloud: CloudLogin) {
        when (cloud) {
            is CloudLogin.Eks -> {
                appendLine("${indent}cloud: EKS")
                appendLine("${indent}cluster-name: ${cloud.clusterName}")
                appendLine("${indent}region: ${cloud.region}")
                appendLine("${indent}role-arn: ${cloud.roleArn}")
                appendLine("${indent}profile: ${cloud.profile}")
            }
            is CloudLogin.Gke -> appendLine("${indent}cloud: GKE")
            is CloudLogin.Aks -> {
                appendLine("${indent}cloud: AKS")
                appendLine("${indent}server-id: ${cloud.serverId}")
                appendLine("${indent}client-id: ${cloud.clientId}")
                appendLine("${indent}tenant-id: ${cloud.tenantId}")
                appendLine("${indent}environment: ${cloud.environment}")
            }
        }
        if (cloud.droppedParameters.isNotEmpty()) appendLine("${indent}dropped: ${cloud.droppedParameters}")
    }

    private fun StringBuilder.context(context: ContextReport) {
        appendLine("context ${context.contextName}${if (context.isCurrent) " (current)" else ""}")
        appendLine("  cluster: ${context.clusterName}")
        appendLine("  user: ${context.userName ?: "-"}")
        context.namespace?.let { appendLine("  namespace: $it") }
        val server = context.server
        if (server == null) {
            appendLine("  server: rejected")
        } else {
            appendLine("  server: ${server.url}, base path: \"${server.basePath}\"")
            appendLine("  origin: ${server.origin}")
        }
        appendLine("  tls: ${context.tls}${context.tlsServerName?.let { ", server name $it" }.orEmpty()}")
        appendLine("  auth: ${context.auth}${context.issuerHost?.let { ", issuer host $it" }.orEmpty()}")
        appendLine("  status: ${context.status}")
        context.findings.forEach { appendLine("  finding: ${it.code} (${it.code.severity}) at ${it.field}") }
    }

    private fun secret(value: Secret): String = if (value.isEmpty) "empty secret" else "secret"

    /**
     * `PEM` and the label of the first block, such as `PEM EC PRIVATE KEY`. Not its header line: a golden with a key's
     * header in it looks like a key to a search for secrets.
     */
    private fun pemLabel(pem: String): String =
        "PEM " + (PEM_HEADER.matchEntire(pem.lineSequence().first())?.groupValues?.get(1) ?: "without a header")

    private val PEM_HEADER = Regex("-----BEGIN ([A-Z0-9 ]+)-----")
}
