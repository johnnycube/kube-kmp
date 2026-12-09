package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClients
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.client.LiveCluster
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val serviceAccounts = ResourceRef(GroupVersionResource("", "v1", "serviceaccounts"), namespaced = true)
private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)

/**
 * The write contract against a real API server: the run that keeps [FakeKubeClient] honest. Gated like the live
 * tests of kube-kmp-client: it runs only when `KUBEKMP_IT_KUBECONFIG` names a kubeconfig file whose current context
 * is on a loopback address, and is skipped otherwise.
 *
 * Every scenario gets a namespace of its own named `kk-apply-<random>`, deleted afterwards. The one thing a
 * scenario creates outside it is a second namespace, `kk-apply-<random>-doomed`, to delete it.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/throwaway.yaml ./gradlew :kube-kmp-testing:jvmTest --tests '*LiveWriteContractTest*'`
 */
class LiveWriteContractTest : WriteContract() {
    override fun world(scenario: suspend World.() -> Unit): TestResult {
        val path = System.getenv(LiveCluster.KUBECONFIG_VARIABLE)
        assumeTrue("${LiveCluster.KUBECONFIG_VARIABLE} is not set", !path.isNullOrBlank())
        val cluster = LiveCluster.load(File(path!!))
        val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
        val namespace = "kk-apply-" + (100_000..999_999).random()
        runBlocking {
            try {
                withTimeout(4.minutes) {
                    val client = KubeClients.create(cluster.adminConnection(), engines)
                    client.writer().create(
                        namespaces.clusterWide(),
                        KubeObject.parse("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}"""),
                    )
                    try {
                        awaitDefaultServiceAccount(client, namespace)
                        World(client, namespace, backing = null).scenario()
                    } finally {
                        // Also after the timeout, which cancels this coroutine: without this the namespace would stay.
                        withContext(NonCancellable) { cleanUp(client, namespace) }
                    }
                }
            } finally {
                engines.close()
            }
        }
    }

    /**
     * Deletes the namespace of a scenario and any namespace the scenario made beside it (`<namespace>-...`). A
     * scenario that was cut short may have left a ConfigMap with a finalizer, which would hold its namespace for
     * ever: those finalizers go first.
     */
    private suspend fun cleanUp(client: KubeClient, namespace: String) {
        val mine = client.list(namespaces.clusterWide()).items.mapNotNull { it.name }
            .filter { it == namespace || it.startsWith("$namespace-") }
        for (name in mine) {
            for (held in client.list(configMaps.inNamespace(name)).items.filter { it.finalizers.isNotEmpty() }) {
                ignoringNotFound { client.writer().patch(configMaps.of(held), Patch.Merge("""{"metadata":{"finalizers":null}}""")) }
            }
            ignoringNotFound {
                client.writer().delete(namespaces.obj(name), DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND))
            }
        }
    }

    private suspend fun ignoringNotFound(call: suspend () -> Unit) {
        try {
            call()
        } catch (e: KubeException.Api) {
            if (!e.isNotFound) throw e
        }
    }

    /** A pod is refused until its namespace has the `default` service account, which a controller creates. */
    private suspend fun awaitDefaultServiceAccount(client: KubeClient, namespace: String) {
        while (true) {
            try {
                client.get(serviceAccounts.obj("default", namespace))
                return
            } catch (e: KubeException.Api) {
                if (!e.isNotFound) throw e
            }
            delay(200.milliseconds)
        }
    }
}
