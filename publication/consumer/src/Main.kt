import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.KubeClients
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.platformDefault
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.testing.FakeKubeClient
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.RetryPolicy
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.yaml.KubeYaml
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Takes the main artifacts into use once, for what only a run shows: a class that a POM or Gradle's metadata does not bring
 * along. The list goes as far as the first bytes of a TLS handshake, so it has loaded Ktor, OkHttp and kotlinx.serialization.
 */
@OptIn(KubeWriteApi::class)
fun main() = runBlocking {
    val kubeconfig = Kubeconfig.fromYaml(KUBECONFIG)
    check(kubeconfig.contexts.single().name == "c")
    check(KubeYaml.decodeAll("a: 1\n---\nb: 2\n").size == 2)

    val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        var first = -1
        // A client that lacks a class never connects: nothing here may wait for it for ever.
        val listener = thread(isDaemon = true) { server.accept().use { first = it.getInputStream().read() } }
        val connection = ClusterConnection(
            ServerEndpoint.parse("https://${server.inetAddress.hostAddress}:${server.localPort}"),
            TlsConfig(TlsTrust.CustomCa(CA)),
            StaticTokenCredentialSource(Secret("not-a-token")),
        )
        val config = KubeClientConfig(transport = TransportConfig(retry = RetryPolicy(maxAttempts = 1)))
        val engines = KubeEngines.platformDefault()
        val failure = try {
            runCatching {
                KubeClients.create(connection, engines, config).use { it.list(pods.inNamespace("shop"), ListOptions(limit = 1)) }
            }.exceptionOrNull()
        } finally {
            engines.close()
        }
        if (failure !is KubeException.Transport) throw IllegalStateException("not the failure of a server that hangs up", failure)
        listener.join(TEN_SECONDS)
        check(first == TLS_HANDSHAKE) { "the client sent $first, no handshake" }
    }

    val fake = FakeKubeClient()
    val refused = runCatching { fake.writer(SendCheck { false }).delete(pods.obj("web-1", "shop")) }.exceptionOrNull()
    check(refused is KubeException.NotSent) { "the check did not refuse the delete: $refused" }
    println("kube-kmp works as a dependency, on Java ${System.getProperty("java.version")}")
}

private const val TLS_HANDSHAKE = 0x16
private const val TEN_SECONDS = 10_000L

private val KUBECONFIG = """
    apiVersion: v1
    kind: Config
    current-context: c
    clusters:
    - name: c
      cluster:
        server: https://192.0.2.1:6443
    users:
    - name: u
      user: {}
    contexts:
    - name: c
      context:
        cluster: c
        user: u
""".trimIndent()

/** A certificate made for this file. Nobody has its key. */
private val CA = """
    -----BEGIN CERTIFICATE-----
    MIIBlzCCATygAwIBAgIUBrebb/dssAoVouizOpuYaJg1FcEwCgYIKoZIzj0EAwIw
    MDEuMCwGA1UECgwla3ViZS1rbXAgdGVzdCwgaXRzIGtleSB3YXMgbmV2ZXIga2Vw
    dDAgFw0yNjEyMjIxOTUxNDlaGA8yMTI2MTEyODE5NTE0OVowMDEuMCwGA1UECgwl
    a3ViZS1rbXAgdGVzdCwgaXRzIGtleSB3YXMgbmV2ZXIga2VwdDBZMBMGByqGSM49
    AgEGCCqGSM49AwEHA0IABHSebVgfEpLat+1ka2agrOxVpUEZm6JG7iN9qwPTkvSw
    sr3gncqEJh7SWgUjWWDOAvIEGgXIP+2UzF5FZKLEG+yjMjAwMB0GA1UdDgQWBBTw
    GK3PRbJTunIbVFQ65G5TgcZsZDAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMC
    A0kAMEYCIQCm2EMzmxXYPBzc7tCAI8r8RLlcHJyJmn/yHQ6Lk0bJqQIhAJCz+4gf
    dvGEU8SQODuw5pHzkLLHAPImGWztoxUEPyle
    -----END CERTIFICATE-----
""".trimIndent()
