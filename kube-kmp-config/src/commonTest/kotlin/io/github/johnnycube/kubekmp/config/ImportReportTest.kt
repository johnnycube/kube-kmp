package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.core.ServerOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ImportReportTest {
    private fun report(clusters: String, users: String = "[]", contexts: String? = null): ImportReport {
        val defaultContexts = """[{"name": "ctx", "context": {"cluster": "c", "user": "u"}}]"""
        return ImportReport.of(kubeconfig("""{"clusters": $clusters, "users": $users, "contexts": ${contexts ?: defaultContexts}}"""))
    }

    private fun cluster(fields: String) = """[{"name": "c", "cluster": {$fields}}]"""

    private val tokenUser = """[{"name": "u", "user": {"token": "t"}}]"""

    private fun ImportReport.only() = contexts.single()

    private fun ContextReport.codes() = findings.map { it.code }

    @Test
    fun aCleanContextIsReady() {
        val context = report(
            cluster(
                """"server": "HTTPS://K8S.example.com:443/base/", "certificate-authority-data": "$CERT_DATA",""" +
                    """ "tls-server-name": "api.internal"""",
            ),
            users = """[{"name": "u", "user": {"exec": {"command": "kubelogin",
                "args": ["get-token", "--oidc-issuer-url=https://login.example.com/realms/k8s", "--oidc-client-id=kubectl"]}}}]""",
            contexts = """[{"name": "ctx", "context": {"cluster": "c", "user": "u", "namespace": "apps"}}]""",
        ).only()

        assertEquals(ImportStatus.READY, context.status)
        assertEquals(emptyList(), context.findings)
        assertEquals("https://k8s.example.com/base/", context.server?.url)
        assertEquals("/base", context.server?.basePath)
        assertEquals(ServerOrigin.of("https", "k8s.example.com", 443), context.server?.origin)
        assertEquals(TlsMode.CUSTOM_CA, context.tls)
        assertEquals("api.internal", context.tlsServerName)
        assertEquals(AuthKind.OIDC, context.auth)
        assertEquals("login.example.com", context.issuerHost)
        assertEquals("apps", context.namespace)
    }

    @Test
    fun skipVerifyTogetherWithACaIsRejected() {
        val fields = """"server": "https://h", "insecure-skip-tls-verify": true, "certificate-authority-data": "$CERT_DATA""""
        val context = report(cluster(fields), tokenUser).only()
        assertEquals(TlsMode.INVALID, context.tls)
        assertEquals(ImportStatus.BLOCKED, context.status)
        assertTrue(FindingCode.SKIP_VERIFY_WITH_CA in context.codes())
    }

    @Test
    fun insecureModesNeedAnOptIn() {
        val skip = report(cluster(""""server": "https://h", "insecure-skip-tls-verify": true"""), tokenUser).only()
        assertEquals(TlsMode.INSECURE_SKIP_VERIFY, skip.tls)
        assertEquals(ImportStatus.NEEDS_OPT_IN, skip.status)

        val http = report(cluster(""""server": "http://10.0.0.1:8080""""), tokenUser).only()
        assertEquals(TlsMode.PLAINTEXT_HTTP, http.tls)
        assertEquals(ImportStatus.NEEDS_OPT_IN, http.status)
        assertEquals(listOf(FindingCode.PLAINTEXT_HTTP, FindingCode.CREDENTIALS_WITHHELD_OVER_HTTP), http.codes())
    }

    @Test
    fun unsafeServerUrlsAreBlocked() {
        val cases = mapOf(
            "https://admin:pw@h" to FindingCode.SERVER_URL_HAS_USER_INFO,
            "https://h/?x=1" to FindingCode.SERVER_URL_HAS_QUERY,
            "https://h/#x" to FindingCode.SERVER_URL_HAS_FRAGMENT,
            "file:///etc/passwd" to FindingCode.SERVER_URL_INVALID,
            "https://h/a/../b" to FindingCode.SERVER_URL_INVALID,
        )
        for ((server, code) in cases) {
            val context = report(cluster(""""server": "$server""""), tokenUser).only()
            assertEquals(listOf(code), context.codes(), server)
            assertNull(context.server)
            assertEquals(ImportStatus.BLOCKED, context.status)
        }
    }

    @Test
    fun fileReferencesProxiesAndImpersonationAreReported() {
        val context = report(
            cluster(""""server": "https://h", "certificate-authority": "/ca.pem", "proxy-url": "socks5://p:1080""""),
            users = """[{"name": "u", "user": {"client-certificate": "/c.pem", "client-key": "/k.pem", "as": "admin"}}]""",
        ).only()
        assertEquals(TlsMode.CUSTOM_CA_FILE, context.tls)
        assertEquals(AuthKind.NEEDS_FILES, context.auth)
        assertEquals(
            listOf(
                ImportFinding(FindingCode.PROXY_URL_UNSUPPORTED, "cluster.proxy-url"),
                ImportFinding(FindingCode.FILE_NOT_READ, "cluster.certificate-authority"),
                ImportFinding(FindingCode.IMPERSONATION_UNSUPPORTED, "user.as"),
                ImportFinding(FindingCode.FILE_NOT_READ, "user.client-certificate"),
                ImportFinding(FindingCode.FILE_NOT_READ, "user.client-key"),
            ),
            context.findings,
        )
        assertEquals(ImportStatus.NEEDS_INPUT, context.status)
    }

    @Test
    fun cloudAndImportedSessionsAreFlagged() {
        val users = """[
            {"name": "u", "user": {"exec": {"command": "aws",
              "args": ["eks", "get-token", "--cluster-name", "x", "--region", "bad region"]}}},
            {"name": "legacy", "user": {"auth-provider": {"name": "oidc",
              "config": {"idp-issuer-url": "https://idp.example", "client-id": "c", "refresh-token": "rt"}}}}
        ]"""
        val contexts = """[
            {"name": "eks", "context": {"cluster": "c", "user": "u"}},
            {"name": "old", "context": {"cluster": "c", "user": "legacy"}}
        ]"""
        val report = report(cluster(""""server": "https://h""""), users, contexts)
        val eks = report.contexts[0]
        assertEquals(AuthKind.CLOUD_LOGIN, eks.auth)
        assertEquals(listOf(FindingCode.CLOUD_LOGIN_REQUIRED, FindingCode.CLOUD_PARAMETER_DROPPED), eks.codes())
        assertEquals(ImportStatus.NEEDS_INPUT, eks.status)
        val old = report.contexts[1]
        assertEquals(AuthKind.IMPORTED_OIDC_SESSION, old.auth)
        assertEquals("idp.example", old.issuerHost)
        assertEquals(ImportStatus.READY, old.status)
        assertEquals(listOf(FindingCode.IMPORTED_SESSION_UNVERIFIED), old.codes())
    }

    @Test
    fun missingReferencesAndBadValuesAreReported() {
        val report = report(
            cluster(""""server": "https://h", "tls-server-name": "h:443", "certificate-authority-data": "bm90IGEgY2VydA==""""),
            contexts = """[{"name": "a", "context": {"cluster": "gone", "user": "nobody", "namespace": "Bad_NS"}},
                           {"name": "b", "context": {"cluster": "c"}}]""",
        )
        val a = report.contexts[0]
        assertEquals(listOf(FindingCode.CLUSTER_NOT_FOUND, FindingCode.USER_NOT_FOUND, FindingCode.NAMESPACE_INVALID), a.codes())
        assertNull(a.namespace)
        val b = report.contexts[1]
        assertEquals(listOf(FindingCode.TLS_SERVER_NAME_INVALID), b.codes())
        assertNull(b.tlsServerName)
        assertEquals(AuthKind.ANONYMOUS, b.auth)
        assertNull(b.userName)

        val badCa = report(cluster(""""server": "https://h", "certificate-authority-data": "bm90IGEgY2VydA==""""), tokenUser).only()
        assertEquals(listOf(FindingCode.CA_DATA_INVALID), badCa.codes())
    }

    @Test
    fun contextsSharingAUserShareOnePlan() {
        val report = report(
            cluster(""""server": "https://h""""),
            users = """[{"name": "u", "user": {"client-certificate-data": "$CERT_DATA", "client-key-data": "$KEY_DATA"}}]""",
            contexts = """[{"name": "a", "context": {"cluster": "c", "user": "u"}},
                           {"name": "b", "context": {"cluster": "c", "user": "u"}}]""",
        )
        assertSame(report.contexts[0].credential, report.contexts[1].credential)
        assertSame(report.credentials["u"], report.contexts[0].credential)
    }
}
