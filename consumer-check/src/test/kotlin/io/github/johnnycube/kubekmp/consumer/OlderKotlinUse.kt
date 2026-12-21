package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.auth.http.OidcHttpConfig
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.client.ApplyOptions
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.KubeClients
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.platformDefault
import io.github.johnnycube.kubekmp.client.serverSideApply
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.testing.FakeKubeClient
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.yaml.KubeYaml
import kotlin.time.Duration.Companion.seconds

/**
 * Code a consumer writes, with a type or a call of every published module: `compileWithOlderKotlin` compiles this file with the
 * oldest Kotlin a consumer is tested with, which has to read the metadata of each of them. It is compiled by the tests too, so it
 * stays in step with the API. Never run.
 */
@Suppress("unused")
internal object OlderKotlinUse {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

    suspend fun read(url: String, caPem: String, token: Secret): List<String> {
        val connection = ClusterConnection(
            ServerEndpoint.parse(url),
            TlsConfig(TlsTrust.CustomCa(caPem)),
            StaticTokenCredentialSource(token),
        )
        val config = KubeClientConfig(transport = TransportConfig(timeouts = Timeouts(connect = 5.seconds)))
        val engines = KubeEngines.platformDefault()
        try {
            return KubeClients.create(connection, engines, config).use { client ->
                val page = client.list(pods.inNamespace("shop"), ListOptions(labelSelector = "app=web", limit = 100))
                client.watch(pods.inNamespace("shop"), WatchOptions(resourceVersion = page.resourceVersion)).collect { event ->
                    if (event is WatchEvent.Added) println(event.obj.name)
                }
                client.logs(pods.obj("web-1", "shop"), LogOptions(tailLines = 10)).collect { println(it.text) }
                page.items.mapNotNull { it.name }
            }
        } finally {
            engines.close()
        }
    }

    fun informed(client: KubeClient) = client.informer(pods.inNamespace("shop"), InformerOptions(labelSelector = "app=web"))

    @OptIn(KubeWriteApi::class)
    suspend fun write(client: KubeClient, pod: KubeObject) {
        val writer = client.writer(SendCheck { write -> write.namespace == "shop" })
        try {
            writer.serverSideApply(pods.obj("web-1", "shop"), pod, ApplyOptions(fieldManager = "consumer", dryRun = true))
        } catch (e: KubeException.Api) {
            val conflicts: List<FieldManagerConflict> = e.fieldManagerConflicts
            println(conflicts.map { it.manager })
        }
        writer.patch(pods.obj("web-1", "shop"), Patch.Merge("""{"metadata":{"labels":{"a":"b"}}}"""))
        writer.delete(pods.obj("web-1", "shop"), DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND))
        writer.exec(pods.obj("web-1", "shop"), ExecOptions(listOf("sh"), stdin = true, tty = true, terminalSize = TerminalSize(80, 24))) {
            it.awaitExit()
        }
    }

    fun parse(yaml: String): Int {
        val kubeconfig = Kubeconfig.fromYaml(yaml)
        val documents = KubeYaml.decodeAll(yaml)
        val tokens: TokenSet? = null
        val http = OidcHttpConfig(requestTimeout = 10.seconds)
        return kubeconfig.contexts.size + documents.size + (tokens?.hashCode() ?: 0) + http.hashCode() +
            PlatformCrypto.hashCode() + FakeKubeClient().hashCode()
    }
}
