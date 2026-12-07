package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.Base64

/**
 * The current context of a kubeconfig, as test settings for the live tests. Refuses the default kubeconfig and
 * any server that is not on a loopback address, so a live test can only ever reach a throwaway cluster on this
 * machine.
 *
 * This directory is compiled into the JVM tests of every module that has live tests.
 */
internal class LiveCluster(
    val endpoint: ServerEndpoint,
    val trust: TlsTrust,
    val serverName: String?,
    val identity: PemIdentity,
    val caPin: Sha256Fingerprint,
) {
    fun tls(): TlsConfig = TlsConfig(trust, serverName)

    fun adminTls(): TlsConfig = TlsConfig(trust, serverName, identity)

    /** A connection that authenticates with the client certificate of the kubeconfig. */
    fun adminConnection(): ClusterConnection = ClusterConnection(endpoint, adminTls(), NoCredentialSource)

    companion object {
        /** The environment variable that names the kubeconfig of the throwaway cluster. Unset, live tests are skipped. */
        const val KUBECONFIG_VARIABLE = "KUBEKMP_IT_KUBECONFIG"

        private val LOOPBACK = setOf("127.0.0.1", "0.0.0.0", "localhost", "[::1]")

        fun load(file: File): LiveCluster {
            val defaultConfig = File(System.getProperty("user.home"), ".kube/config").canonicalFile
            require(file.canonicalFile != defaultConfig) { "Refusing the default kubeconfig" }
            val config = Kubeconfig.fromYaml(file.readText())
            val context = requireNotNull(config.contexts.firstOrNull { it.name == config.currentContext }) { "no current context" }
            val entry = requireNotNull(config.cluster(context.cluster))
            val user = requireNotNull(config.user(context.user))
            val endpoint = ServerEndpoint.parse(entry.server)
            require(endpoint.host in LOOPBACK) { "Refusing a cluster that is not on a loopback address: ${endpoint.host}" }
            val caPem = String(Base64.getDecoder().decode(requireNotNull(entry.certificateAuthorityData) { "no CA data" }))
            val ca = CertificateFactory.getInstance("X.509").generateCertificate(caPem.byteInputStream())
            val pin = Sha256Fingerprint.fromBytes(MessageDigest.getInstance("SHA-256").digest(ca.publicKey.encoded))
            val certificate = String(Base64.getDecoder().decode(requireNotNull(user.clientCertificateData) { "no client certificate" }))
            val key = String(Base64.getDecoder().decode(requireNotNull(user.clientKeyData) { "no client key" }.reveal()))
            return LiveCluster(endpoint, TlsTrust.CustomCa(caPem), entry.tlsServerName, PemIdentity(context.user, certificate, key), pin)
        }
    }
}
