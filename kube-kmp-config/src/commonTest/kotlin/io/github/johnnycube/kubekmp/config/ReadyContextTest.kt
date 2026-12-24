package io.github.johnnycube.kubekmp.config

import io.github.johnnycube.kubekmp.transport.InvalidServerUrlException
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The report's rules are the transport's: a context the report does not block gives a [ServerEndpoint] and a [TlsConfig]
 * without a throw, and one it blocks for its server or its server name would not have. This module does not depend on the
 * transport, so it has the rules a second time; this test holds the two together.
 */
class ReadyContextTest {
    private fun context(entry: ClusterEntry): ContextReport =
        ImportReport.of(Kubeconfig(listOf(entry), emptyList(), listOf(ContextEntry("ctx", entry.name, "")))).contexts.single()

    private fun cluster(server: String = "https://api.example", ca: String? = null, tlsServerName: String? = null) =
        ClusterEntry("c", server, certificateAuthorityData = ca, tlsServerName = tlsServerName)

    @Test
    fun theReportTakesTheServersTheTransportTakes() {
        val label = "a".repeat(63)
        val servers = listOf(
            "https://api.example", "https://API.example:6443/", "https://10.0.0.1:6443", "https://[::1]:6443", "https://[fd00::1.2.3.4]",
            "https://h/k8s/clusters/c-1", "https://h/k8s/", "https://h/a_b/~c.d", "https://$label.example",
            "https://a_b.example", "https://-a.example", "https://a-.example", "https://${label}a.example",
            "https://" + "$label.".repeat(4) + "example", "https://256.1.1.1", "https://999.999.999.999", "https://1.2.3",
            "https://h//a", "https://h/a//b", "https://h/a%20b", "https://h/a:b", "https://h/a;b", "https://h/a+b", "https://h/a@b",
            "https://h/a//", "https://[1:2]", "https://[:::::]", "https://[1.2.3.4]", "https://a..b", "https://a.",
        )
        var taken = 0
        for (server in servers) {
            val context = context(cluster(server))
            val endpoint = try {
                ServerEndpoint.parse(server)
            } catch (_: InvalidServerUrlException) {
                null
            }
            if (endpoint == null) {
                assertEquals(listOf(FindingCode.SERVER_URL_INVALID), context.findings.map { it.code }, server)
            } else {
                taken++
                assertEquals(ImportStatus.READY, context.status, server)
                val report = assertNotNull(context.server, server)
                assertEquals(endpoint, ServerEndpoint.of(report.origin, report.basePath), server)
            }
        }
        assertTrue(taken in 9..servers.size - 9, "both kinds are here: $taken of ${servers.size}")
    }

    @Test
    fun theReportTakesTheServerNamesTheTransportTakes() {
        val label = "a".repeat(63)
        val names = listOf(
            "api.internal", "API.Internal", "kubernetes", "10.0.0.1", "$label.example",
            "a_b", "[::1]", "a.", ".a", "-a", "a-", "${label}a", "$label.".repeat(4) + "example", "a:443", "a/b", "ä.example", "a b", "",
        )
        for (name in names) {
            val context = context(cluster(tlsServerName = name))
            val accepted = runCatching { TlsConfig(serverName = name) }.isSuccess
            assertEquals(if (accepted) emptyList() else listOf(FindingCode.TLS_SERVER_NAME_INVALID), context.findings.map { it.code }, name)
            assertEquals(name.takeIf { accepted }, context.tlsServerName)
        }
    }

    @Test
    fun aBundleWithAPrivateKeyIsNoCa() {
        val certificate = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"
        for (bundle in listOf(certificate, certificate + certificate, certificate + KEY_PEM, KEY_PEM, "-----BEGIN PRIVATE KEY-----")) {
            val context = context(cluster(ca = Base64.encode(bundle.encodeToByteArray())))
            val accepted = runCatching { TlsTrust.CustomCa(bundle) }.isSuccess
            assertEquals(if (accepted) emptyList() else listOf(FindingCode.CA_DATA_INVALID), context.findings.map { it.code }, bundle)
            assertEquals(if (accepted) TlsMode.CUSTOM_CA else TlsMode.INVALID, context.tls)
        }
    }
}
