package io.github.johnnycube.kubekmp.config.golden

import io.github.johnnycube.kubekmp.config.AuthKind
import io.github.johnnycube.kubekmp.config.CloudLogin
import io.github.johnnycube.kubekmp.config.CredentialPlan
import io.github.johnnycube.kubekmp.config.FindingCode
import io.github.johnnycube.kubekmp.config.ImportReport
import io.github.johnnycube.kubekmp.config.ImportStatus
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.config.TlsMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** M1-8: realistic kubeconfigs of every supported distribution, from YAML to the import report. */
class KubeconfigGoldenTest {
    private fun report(golden: Golden): ImportReport = ImportReport.of(Kubeconfig.fromYaml(golden.kubeconfig))

    @Test
    fun everyGoldenRendersAsExpected() {
        for (golden in Goldens.ALL) {
            val config = Kubeconfig.fromYaml(golden.kubeconfig)
            assertEquals(golden.expected, GoldenRenderer.render(config, ImportReport.of(config)), golden.name)
        }
    }

    @Test
    fun distributionsWithClientCertificatesAreReady() {
        for (golden in listOf(Goldens.K3S, Goldens.K3D, Goldens.TALOS, Goldens.KUBEADM)) {
            val context = report(golden).contexts.single()
            assertEquals(ImportStatus.READY, context.status, golden.name)
            assertEquals(TlsMode.CUSTOM_CA, context.tls, golden.name)
            assertIs<CredentialPlan.ClientCertificate>(context.credential, golden.name)
            assertTrue(context.isCurrent, golden.name)
        }
        assertEquals("default", report(Goldens.TALOS).contexts.single().namespace)
    }

    @Test
    fun cloudLoginsAreUnsupportedUntilCloudLogin() {
        val expected = mapOf(
            Goldens.EKS to CloudLogin.Eks::class,
            Goldens.GKE to CloudLogin.Gke::class,
            Goldens.AKS to CloudLogin.Aks::class,
        )
        for ((golden, cloud) in expected) {
            val context = report(golden).contexts.single()
            val plan = assertIs<CredentialPlan.UnsupportedUntilCloudLogin>(context.credential, golden.name)
            assertTrue(cloud.isInstance(plan.cloud), golden.name)
            assertEquals(AuthKind.CLOUD_LOGIN, context.auth, golden.name)
            assertEquals(ImportStatus.NEEDS_INPUT, context.status, golden.name)
            assertEquals(listOf(FindingCode.CLOUD_LOGIN_REQUIRED), context.findings.map { it.code }, golden.name)
            assertEquals(emptyList(), plan.cloud.droppedParameters, golden.name)
        }
    }

    @Test
    fun kubeloginBecomesANativeOidcLogin() {
        val context = report(Goldens.KUBELOGIN).contexts.single()
        val plan = assertIs<CredentialPlan.Oidc>(context.credential)
        assertEquals("https://dex.example.org", plan.issuerUrl)
        assertEquals("kubernetes", plan.clientId)
        assertEquals("ZXhhbXBsZS1hcHAtc2VjcmV0", plan.clientSecret?.reveal())
        assertEquals(listOf("email", "groups"), plan.extraScopes)
        assertEquals(ImportStatus.READY, context.status)
    }

    @Test
    fun legacyOidcTokensBecomeAnUnverifiedImportedSession() {
        val context = report(Goldens.LEGACY_OIDC).contexts.single()
        val plan = assertIs<CredentialPlan.ImportedOidcSession>(context.credential)
        assertEquals("https://keycloak.example.com/realms/k8s", plan.oidc.issuerUrl)
        assertEquals(Pem.jwt("alice"), plan.idToken?.reveal())
        assertEquals(Pem.jwt("alice-refresh"), plan.refreshToken?.reveal())
        assertEquals(listOf(FindingCode.IMPORTED_SESSION_UNVERIFIED), context.findings.map { it.code })
    }

    @Test
    fun renderingNeverRevealsSecrets() {
        for (golden in Goldens.ALL) {
            for (secret in listOf(Pem.jwt("alice"), Pem.jwt("alice-refresh"), "1db158f6-177d-4d9c-8a8b-d36869918ec5", "platform-admin")) {
                if (golden != Goldens.EKS || secret != "platform-admin") {
                    assertTrue(secret !in golden.expected, "${golden.name} shows a secret")
                }
            }
            // Every fake key, certificate body and token signature is base64 of text starting with "fake".
            assertTrue("ZmFrZS" !in golden.expected, "${golden.name} shows key, certificate or token material")
        }
    }

    @Test
    fun aPasteOfSeveralFilesIsReadFileByFile() {
        val paste = Goldens.K3S.kubeconfig + "\n" + Goldens.K3D.kubeconfig + "\n---\n" + Goldens.EKS.kubeconfig + "\n---\n"
        val configs = Kubeconfig.fromYamlAll(paste)
        assertEquals(listOf("default", "k3d-dev", "arn:aws:eks:eu-central-1:123456789012:cluster/prod"), configs.map { it.currentContext })
        val separately = listOf(Goldens.K3S, Goldens.K3D, Goldens.EKS).map { Kubeconfig.fromYaml(it.kubeconfig) }
        assertEquals(separately.map { it.toString() }, configs.map { it.toString() })
    }
}
