package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.Secret
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal val CERT_DATA = Base64.encode("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n".encodeToByteArray())
internal val KEY_PEM = "-----BEGIN EC PRIVATE KEY-----\nMHcC\n-----END EC PRIVATE KEY-----\n"
internal val KEY_DATA = Base64.encode(KEY_PEM.encodeToByteArray())

internal fun kubeconfig(json: String): Kubeconfig = Kubeconfig.fromJson(Json.parseToJsonElement(json) as JsonObject)

class KubeconfigTest {
    private val config = kubeconfig(
        """
        {
          "apiVersion": "v1",
          "kind": "Config",
          "current-context": "homelab",
          "clusters": [
            {"name": "homelab", "cluster": {"server": "https://10.0.0.10:6443", "certificate-authority-data": "$CERT_DATA"}},
            {"name": "prod-eu", "cluster": {
              "server": "https://k8s.example.com", "tls-server-name": "kubernetes", "insecure-skip-tls-verify": true,
              "proxy-url": "http://user:pw@proxy:3128", "certificate-authority": "/etc/ca.pem"
            }},
            {"name": "broken"}
          ],
          "users": [
            {"name": "admin", "user": {"client-certificate-data": "$CERT_DATA", "client-key-data": "$KEY_DATA"}},
            {"name": "sso", "user": {"exec": {
              "apiVersion": "client.authentication.k8s.io/v1beta1",
              "command": "kubectl",
              "args": ["oidc-login", "get-token", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=kubernetes",
                       "--oidc-extra-scope=groups", "--oidc-extra-scope", "email"],
              "env": [{"name": "X", "value": "1"}]
            }}},
            {"name": "files", "user": {"tokenFile": "/var/run/token", "client-key": "/k.pem", "as": "admin"}},
            {"name": "empty"}
          ],
          "contexts": [
            {"name": "homelab", "context": {"cluster": "homelab", "user": "admin", "namespace": "flux-system"}},
            {"name": "prod", "context": {"cluster": "prod-eu", "user": "sso"}}
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun readsClustersUsersAndContexts() {
        assertEquals(listOf("homelab", "prod-eu"), config.clusters.map { it.name })
        assertEquals(CERT_DATA, config.cluster("homelab")?.certificateAuthorityData)
        val prod = config.cluster("prod-eu")!!
        assertTrue(prod.insecureSkipTlsVerify)
        assertTrue(prod.hasProxyUrl)
        assertEquals("/etc/ca.pem", prod.certificateAuthorityFile)
        assertEquals("kubernetes", prod.tlsServerName)
        assertEquals(listOf("admin", "sso", "files", "empty"), config.users.map { it.name })
        assertEquals("/var/run/token", config.user("files")?.tokenFile)
        assertTrue(config.user("files")!!.impersonates)
        assertEquals("flux-system", config.contexts.first().namespace)
        assertEquals("homelab", config.currentContext)
        assertEquals(mapOf("X" to Secret("1")), config.user("sso")?.exec?.env)
        assertEquals(listOf("clusters[2]"), config.skippedEntries)
    }

    @Test
    fun duplicateNamesAreRejectedWithTheirLocation() {
        val error = assertFailsWith<KubeconfigException> {
            kubeconfig("""{"users": [{"name": "a", "user": {}}, {"name": "b"}, {"name": "a", "user": {"token": "s3cr3t"}}]}""")
        }
        assertEquals(KubeconfigProblem.DUPLICATE_NAME, error.problem)
        assertEquals("users[2]", error.location)
        assertFalse("s3cr3t" in error.message.orEmpty())
        assertFailsWith<KubeconfigException> {
            kubeconfig("""{"contexts": [{"name": "c", "context": {"cluster": "x"}}, {"name": "c", "context": {"cluster": "y"}}]}""")
        }
    }

    @Test
    fun parseErrorsCarryThePlaceButNoContent() {
        val error = assertFailsWith<KubeconfigException> {
            Kubeconfig.parseJson("""{"users": [{"name": "a", "user": {"token": "s3cr3t" """)
        }
        assertEquals(KubeconfigProblem.MALFORMED, error.problem)
        assertTrue(error.location.orEmpty().startsWith("line 1, column "), "${error.location}")
        assertFalse("s3cr3t" in error.message.orEmpty())
        assertFalse("s3cr3t" in error.stackTraceToString())
        assertEquals(KubeconfigProblem.NOT_AN_OBJECT, assertFailsWith<KubeconfigException> { Kubeconfig.parseJson("[]") }.problem)
        assertEquals(listOf("a"), Kubeconfig.parseJson("""{"users": [{"name": "a"}]}""").users.map { it.name })
    }

    /** JSON gets what YAML gets: the limits, and no second `server:` that a reader could take for the first. */
    @Test
    fun jsonIsReadWithTheRulesOfYaml() {
        fun problem(text: String) = assertFailsWith<KubeconfigException> { Kubeconfig.parseJson(text) }.problem
        assertEquals(
            KubeconfigProblem.DUPLICATE_KEY,
            problem("""{"clusters": [{"name": "c", "cluster": {"server": "https://a", "server": "https://b"}}]}"""),
        )
        assertEquals(KubeconfigProblem.TOO_LARGE, problem("""{"kind": "${"x".repeat(1024 * 1024)}"}"""))
        assertEquals(KubeconfigProblem.TOO_LARGE, problem("""{"a": ${"[".repeat(5_000)}${"]".repeat(5_000)}}"""))
    }

    @Test
    fun jsonAsProgramsWriteItIsRead() {
        val json = "{\n\t\"clusters\": [\n\t\t{\n\t\t\t\"name\": \"\\u0063\\/\\ud83d\\ude00 yes\",\n" +
            "\t\t\t\"cluster\": {\"server\":\"https://a\",\"insecure-skip-tls-verify\":true}\n\t\t}\n\t],\r\n\t\"users\": null\n}\n"
        val cluster = Kubeconfig.parseJson(json).clusters.single()
        assertEquals("c/\uD83D\uDE00 yes", cluster.name)
        assertEquals("https://a", cluster.server)
        assertTrue(cluster.insecureSkipTlsVerify)
    }

    /** The arguments are shown redacted; one of a megabyte must not stall the review screen. */
    @Test
    fun aLongArgumentIsRedactedInOnePass() {
        val long = "eyJ".repeat(100_000)
        val start = TimeSource.Monotonic.markNow()
        val shown = DisplayText.redactArgs(
            listOf(long, "x.$long.", "a eyJhbGciOiJ9.e30 b", "eyJshort.a", "eyJhbGciOiJ9.", "zeyJhbGciOiJ9._"),
        )
        // Quadratic, this took about a minute.
        assertTrue(start.elapsedNow() < 10.seconds, "${start.elapsedNow()}")
        assertEquals(DisplayText.sanitize(long), shown[0])
        assertEquals(DisplayText.sanitize("x.$long."), shown[1])
        assertEquals(listOf("***", "eyJshort.a", "eyJhbGciOiJ9.", "***"), shown.drop(2))
    }

    @Test
    fun nothingPrintsASecret() {
        val parsed = kubeconfig(
            """
            {"clusters": [{"name": "c", "cluster": {"server": "https://u:s3cr3t@h", "proxy-url": "http://u:s3cr3t@p"}}],
             "users": [{"name": "u", "user": {"token": "s3cr3t", "password": "s3cr3t", "client-key-data": "s3cr3t",
               "exec": {"command": "x", "args": ["--token=s3cr3t"], "env": [{"name": "T", "value": "s3cr3t"}]},
               "auth-provider": {"name": "oidc", "config": {"id-token": "s3cr3t"}}}}]}
            """.trimIndent(),
        )
        assertFalse("s3cr3t" in parsed.toString())
    }
}

class CredentialPlannerTest {
    private fun plan(user: UserEntry) = CredentialPlanner.plan(user)

    private fun exec(command: String, vararg args: String, env: Map<String, String> = emptyMap()) =
        plan(UserEntry("u", exec = ExecConfig(command, args.toList(), env.mapValues { Secret(it.value) })))

    @Test
    fun plansCertificateTokenBasicAndAnonymous() {
        val certificate = plan(UserEntry("u", clientCertificateData = CERT_DATA, clientKeyData = Secret(KEY_DATA)))
        assertIs<CredentialPlan.ClientCertificate>(certificate)
        assertTrue(certificate.certificatePem.startsWith("-----BEGIN CERTIFICATE-----"))
        assertEquals(KEY_PEM, certificate.privateKey.pemBytes().decodeToString())
        assertEquals(CredentialPlan.Anonymous, plan(UserEntry("u")))
        assertEquals(CredentialPlan.StaticToken(Secret("t")), plan(UserEntry("u", token = Secret("t"))))
        assertEquals(CredentialPlan.BasicAuthUnsupported, plan(UserEntry("u", username = "a", password = Secret("b"))))
    }

    @Test
    fun privateKeysCanBeWiped() {
        val certificate = plan(UserEntry("u", clientCertificateData = CERT_DATA, clientKeyData = Secret(KEY_DATA)))
        assertIs<CredentialPlan.ClientCertificate>(certificate)
        val bytes = certificate.privateKey.pemBytes()
        certificate.privateKey.wipe()
        assertTrue(bytes.all { it == 0.toByte() })
        assertFailsWith<IllegalStateException> { certificate.privateKey.pemBytes() }
        assertFalse("PRIVATE" in certificate.toString())
    }

    @Test
    fun invalidOrIncompleteCertificatesAreRejected() {
        assertEquals(
            CredentialPlan.Rejected(RejectionReason.INVALID_KEY_DATA),
            plan(UserEntry("u", clientCertificateData = CERT_DATA, clientKeyData = Secret(CERT_DATA))),
        )
        assertEquals(
            CredentialPlan.Rejected(RejectionReason.INVALID_CERTIFICATE_DATA),
            plan(UserEntry("u", clientCertificateData = "!!", clientKeyData = Secret(KEY_DATA))),
        )
        assertEquals(
            CredentialPlan.Rejected(RejectionReason.INCOMPLETE_CLIENT_CERTIFICATE),
            plan(UserEntry("u", clientCertificateData = CERT_DATA)),
        )
    }

    @Test
    fun fileReferencesAreReportedNeverRead() {
        assertEquals(
            CredentialPlan.NeedsFiles(listOf(FileReference(FileField.TOKEN_FILE, "/var/run/token"))),
            plan(UserEntry("u", tokenFile = "/var/run/token")),
        )
        assertEquals(
            CredentialPlan.NeedsFiles(listOf(FileReference(FileField.CLIENT_KEY, "/k�.pem"))),
            plan(UserEntry("u", clientCertificateData = CERT_DATA, clientKeyFile = "/k‮.pem")),
        )
    }

    @Test
    fun mapsOidcLoginPluginInBothFlagForms() {
        assertEquals(
            CredentialPlan.Oidc("https://idp.example", "kubernetes", extraScopes = listOf("groups", "email")),
            exec(
                "kubectl", "oidc-login", "get-token", "--oidc-issuer-url=https://idp.example", "--oidc-client-id", "kubernetes",
                "--oidc-extra-scope=groups", "--oidc-extra-scope", "email",
            ),
        )
    }

    @Test
    fun execFlagsFollowPflag() {
        // The last occurrence wins.
        assertEquals(
            CredentialPlan.Oidc("https://idp.example", "c"),
            exec("kubelogin", "--oidc-issuer-url=https://evil.example", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=c"),
        )
        // Nothing after `--` is a flag.
        assertIs<CredentialPlan.UnsupportedExec>(
            exec("kubelogin", "get-token", "--", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=c"),
        )
        // A single dash introduces a shorthand, never a long flag.
        assertIs<CredentialPlan.UnsupportedExec>(exec("kubelogin", "-oidc-issuer-url=https://idp.example", "-oidc-client-id=c"))
        // A value flag takes the next argument even when it starts with a dash.
        assertEquals(
            CredentialPlan.Oidc("https://idp.example", "-c"),
            exec("kubelogin", "--oidc-issuer-url", "https://idp.example", "--oidc-client-id", "-c"),
        )
    }

    @Test
    fun oidcIssuersMustBeHttps() {
        for (issuer in listOf("http://idp.example", "https://u:p@idp.example", "https://idp.example?x=1", "https://idp.example#f")) {
            assertEquals(
                CredentialPlan.Rejected(RejectionReason.INVALID_ISSUER_URL),
                exec("kubelogin", "--oidc-issuer-url=$issuer", "--oidc-client-id=c"),
                issuer,
            )
        }
    }

    @Test
    fun cloudPluginsAreUnsupportedUntilCloudLoginWithValidatedParameters() {
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(
                CloudLogin.Eks("prod", region = "eu-central-1", roleArn = "arn:aws:iam::123456789012:role/admin", profile = "work"),
            ),
            exec(
                "/usr/local/bin/aws", "--region", "eu-central-1", "eks", "get-token", "--cluster-name", "prod",
                "--role-arn", "arn:aws:iam::123456789012:role/admin", env = mapOf("AWS_PROFILE" to "work"),
            ),
        )
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Eks("prod", region = "us-east-1")),
            exec("aws-iam-authenticator", "token", "-i", "prod", env = mapOf("AWS_REGION" to "us-east-1")),
        )
        assertEquals(CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Gke()), exec("gke-gcloud-auth-plugin.exe"))
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(
                CloudLogin.Aks(
                    serverId = "6dae42f8-4368-4678-94ff-3960e28e3630",
                    clientId = "80faf920-1908-4b52-b5ef-a8e7bedfc67a",
                    tenantId = "contoso.onmicrosoft.com",
                    environment = AzureEnvironment.PUBLIC,
                ),
            ),
            exec(
                "kubelogin", "get-token", "--environment", "AzurePublicCloud", "--server-id", "6dae42f8-4368-4678-94ff-3960e28e3630",
                "--client-id", "80faf920-1908-4b52-b5ef-a8e7bedfc67a", "--tenant-id", "contoso.onmicrosoft.com", "--login", "devicecode",
            ),
        )
    }

    @Test
    fun invalidCloudParametersAreDropped() {
        val eks = exec("aws", "eks", "get-token", "--cluster-name", "prod", "--region", "evil.com/x", "--role-arn", "arn:aws:iam::1:role/x")
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Eks("prod", droppedParameters = listOf("region", "role-arn"))),
            eks,
        )
        val aks = exec(
            "kubelogin",
            "--server-id",
            "attacker.example/api",
            "--tenant-id",
            "evil.com/../x",
            "--environment",
            "AzureStackCloud",
        )
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(
                CloudLogin.Aks(null, droppedParameters = listOf("environment", "server-id", "tenant-id")),
            ),
            aks,
        )
    }

    @Test
    fun kubeloginBinaryWithOidcFlagsIsOidcNotAks() {
        assertEquals(
            CredentialPlan.Oidc("https://idp.example", "c"),
            exec("kubelogin", "get-token", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=c"),
        )
    }

    @Test
    fun reportsUnknownPluginsWithoutTheirSecrets() {
        val plan = exec(
            "/opt/tsh‮",
            "kube",
            "credentials",
            "--token=s3cr3t",
            "--client-secret",
            "s3cr3t",
            "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.sig",
            env = mapOf("AWS_SECRET_ACCESS_KEY" to "s3cr3t"),
        )
        assertEquals(
            CredentialPlan.UnsupportedExec(
                command = "/opt/tsh�",
                args = listOf("kube", "credentials", "--token=***", "--client-secret", "***", "***"),
                envNames = listOf("AWS_SECRET_ACCESS_KEY"),
            ),
            plan,
        )
        assertFalse("s3cr3t" in plan.toString())
        // A known plugin with missing mandatory flags is reported too, never guessed.
        assertIs<CredentialPlan.UnsupportedExec>(exec("kubelogin", "--oidc-issuer-url=https://idp.example"))
        assertIs<CredentialPlan.UnsupportedExec>(exec("aws", "sts", "get-caller-identity"))
    }

    @Test
    fun legacyOidcTokensBecomeASeparateImportedSession() {
        val oidc = AuthProviderConfig(
            "oidc",
            mapOf(
                "idp-issuer-url" to "https://idp.example",
                "client-id" to "c",
                "client-secret" to "cs-s3cr3t",
                "refresh-token" to "rt-s3cr3t",
                "id-token" to "id-s3cr3t",
            ),
        )
        val plan = plan(UserEntry("u", authProvider = oidc))
        assertEquals(
            CredentialPlan.ImportedOidcSession(
                CredentialPlan.Oidc("https://idp.example", "c", clientSecret = Secret("cs-s3cr3t")),
                idToken = Secret("id-s3cr3t"),
                refreshToken = Secret("rt-s3cr3t"),
            ),
            plan,
        )
        assertFalse("s3cr3t" in plan.toString())
        val withoutTokens = AuthProviderConfig("oidc", mapOf("idp-issuer-url" to "https://idp.example", "client-id" to "c"))
        assertEquals(CredentialPlan.Oidc("https://idp.example", "c"), plan(UserEntry("u", authProvider = withoutTokens)))
    }

    @Test
    fun legacyCloudProvidersIgnoreTheirTokens() {
        val gcp = AuthProviderConfig("gcp", mapOf("access-token" to "s3cr3t"))
        assertEquals(CredentialPlan.UnsupportedUntilCloudLogin(CloudLogin.Gke()), plan(UserEntry("u", authProvider = gcp)))
        val azure = AuthProviderConfig(
            "azure",
            mapOf("apiserver-id" to "6dae42f8-4368-4678-94ff-3960e28e3630", "access-token" to "s3cr3t", "environment" to "AzureChinaCloud"),
        )
        val plan = plan(UserEntry("u", authProvider = azure))
        assertEquals(
            CredentialPlan.UnsupportedUntilCloudLogin(
                CloudLogin.Aks("6dae42f8-4368-4678-94ff-3960e28e3630", environment = AzureEnvironment.CHINA),
            ),
            plan,
        )
        val openstack = plan(UserEntry("u", authProvider = AuthProviderConfig("openstack")))
        assertEquals(CredentialPlan.UnsupportedAuthProvider("openstack"), openstack)
    }
}
