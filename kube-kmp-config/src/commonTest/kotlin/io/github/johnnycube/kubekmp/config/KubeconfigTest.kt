package io.github.johnnycube.kubekmp.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KubeconfigTest {
    private val config = Kubeconfig.fromJson(
        Json.parseToJsonElement(
            """
            {
              "apiVersion": "v1",
              "kind": "Config",
              "current-context": "homelab",
              "clusters": [
                {"name": "homelab", "cluster": {"server": "https://10.0.0.10:6443", "certificate-authority-data": "Q0E="}},
                {"name": "prod-eu", "cluster": {"server": "https://k8s.example.com", "tls-server-name": "kubernetes", "insecure-skip-tls-verify": true}},
                {"name": "broken"}
              ],
              "users": [
                {"name": "admin", "user": {"client-certificate-data": "Q0VSVA==", "client-key-data": "S0VZ"}},
                {"name": "sso", "user": {"exec": {
                  "apiVersion": "client.authentication.k8s.io/v1beta1",
                  "command": "kubectl",
                  "args": ["oidc-login", "get-token", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=kubernetes", "--oidc-extra-scope=groups", "--oidc-extra-scope", "email"],
                  "env": [{"name": "X", "value": "1"}]
                }}},
                {"name": "empty"}
              ],
              "contexts": [
                {"name": "homelab", "context": {"cluster": "homelab", "user": "admin", "namespace": "flux-system"}},
                {"name": "prod", "context": {"cluster": "prod-eu", "user": "sso"}}
              ]
            }
            """.trimIndent(),
        ) as JsonObject,
    )

    @Test
    fun readsClustersUsersAndContexts() {
        assertEquals(listOf("homelab", "prod-eu"), config.clusters.map { it.name })
        assertEquals("Q0E=", config.cluster("homelab")?.certificateAuthorityData)
        assertTrue(config.cluster("prod-eu")!!.insecureSkipTlsVerify)
        assertEquals("kubernetes", config.cluster("prod-eu")?.tlsServerName)
        assertEquals(listOf("admin", "sso", "empty"), config.users.map { it.name })
        assertEquals("flux-system", config.contexts.first().namespace)
        assertEquals("homelab", config.currentContext)
        assertEquals(mapOf("X" to "1"), config.user("sso")?.exec?.env)
    }

    @Test
    fun plansCertificateAndAnonymous() {
        assertEquals(CredentialPlan.ClientCertificate("Q0VSVA==", "S0VZ"), CredentialPlanner.plan(config.user("admin")!!))
        assertEquals(CredentialPlan.Anonymous, CredentialPlanner.plan(config.user("empty")!!))
        assertEquals(CredentialPlan.StaticToken("t"), CredentialPlanner.plan(UserEntry("u", token = "t")))
        assertEquals(CredentialPlan.BasicAuthUnsupported, CredentialPlanner.plan(UserEntry("u", username = "a", password = "b")))
    }

    @Test
    fun mapsOidcLoginPluginInBothFlagForms() {
        val plan = CredentialPlanner.plan(config.user("sso")!!)
        assertEquals(
            CredentialPlan.Oidc("https://idp.example", "kubernetes", extraScopes = listOf("groups", "email")),
            plan,
        )
    }

    @Test
    fun mapsAwsEksGetToken() {
        val exec = ExecConfig(
            command = "/usr/local/bin/aws",
            args = listOf("--region", "eu-central-1", "eks", "get-token", "--cluster-name", "prod", "--role-arn", "arn:aws:iam::1:role/admin"),
            env = mapOf("AWS_PROFILE" to "work"),
        )
        assertEquals(
            CredentialPlan.Eks("prod", region = "eu-central-1", roleArn = "arn:aws:iam::1:role/admin", profile = "work"),
            CredentialPlanner.plan(UserEntry("eks", exec = exec)),
        )
    }

    @Test
    fun mapsAwsIamAuthenticator() {
        val exec = ExecConfig("aws-iam-authenticator", listOf("token", "-i", "prod"), env = mapOf("AWS_REGION" to "us-east-1"))
        assertEquals(CredentialPlan.Eks("prod", region = "us-east-1"), CredentialPlanner.plan(UserEntry("eks", exec = exec)))
    }

    @Test
    fun mapsGkeAndAksPlugins() {
        assertEquals(CredentialPlan.Gke, CredentialPlanner.plan(UserEntry("g", exec = ExecConfig("gke-gcloud-auth-plugin.exe"))))
        val aks = ExecConfig(
            "kubelogin",
            listOf("get-token", "--environment", "AzurePublicCloud", "--server-id", "6dae42f8", "--client-id", "80faf920", "--tenant-id", "t-1", "--login", "devicecode"),
        )
        assertEquals(
            CredentialPlan.Aks("6dae42f8", clientId = "80faf920", tenantId = "t-1", environment = "AzurePublicCloud"),
            CredentialPlanner.plan(UserEntry("a", exec = aks)),
        )
    }

    @Test
    fun kubeloginBinaryWithOidcFlagsIsOidcNotAks() {
        val exec = ExecConfig("kubelogin", listOf("get-token", "--oidc-issuer-url=https://idp.example", "--oidc-client-id=c"))
        assertEquals(CredentialPlan.Oidc("https://idp.example", "c"), CredentialPlanner.plan(UserEntry("u", exec = exec)))
    }

    @Test
    fun reportsUnknownPlugins() {
        val exec = ExecConfig("tsh", listOf("kube", "credentials"))
        assertEquals(CredentialPlan.UnsupportedExec("tsh", listOf("kube", "credentials")), CredentialPlanner.plan(UserEntry("u", exec = exec)))
        // A known plugin with missing mandatory flags is reported too, never guessed.
        val incomplete = ExecConfig("aws", listOf("eks", "get-token"))
        assertTrue(CredentialPlanner.plan(UserEntry("u", exec = incomplete)) is CredentialPlan.UnsupportedExec)
    }

    @Test
    fun mapsLegacyAuthProviders() {
        val oidc = AuthProviderConfig(
            "oidc",
            mapOf("idp-issuer-url" to "https://idp.example", "client-id" to "c", "refresh-token" to "rt", "id-token" to "id"),
        )
        val plan = CredentialPlanner.plan(UserEntry("u", authProvider = oidc))
        assertEquals(CredentialPlan.Oidc("https://idp.example", "c", refreshToken = "rt", idToken = "id"), plan)
        assertEquals(CredentialPlan.Gke, CredentialPlanner.plan(UserEntry("u", authProvider = AuthProviderConfig("gcp"))))
        assertEquals(
            CredentialPlan.UnsupportedAuthProvider("openstack"),
            CredentialPlanner.plan(UserEntry("u", authProvider = AuthProviderConfig("openstack"))),
        )
        assertNull((plan as CredentialPlan.Oidc).clientSecret)
    }
}
