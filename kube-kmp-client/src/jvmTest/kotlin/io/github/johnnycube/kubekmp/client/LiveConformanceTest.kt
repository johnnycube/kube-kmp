package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val secrets = ResourceRef(GroupVersionResource("", "v1", "secrets"), namespaced = true)
private val serviceAccounts = ResourceRef(GroupVersionResource("", "v1", "serviceaccounts"), namespaced = true)
private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
private val roleBindings = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "rolebindings"), namespaced = true)
private val crds = ResourceRef(GroupVersionResource("apiextensions.k8s.io", "v1", "customresourcedefinitions"), namespaced = false)
private val widgets = ResourceRef(GroupVersionResource("kubekmp.test", "v1", "widgets"), namespaced = true)

/**
 * Conformance smoke test against a real, throwaway cluster. Runs only when `KUBEKMP_IT_KUBECONFIG` names a
 * kubeconfig file; skipped otherwise, so `./gradlew build` stays hermetic.
 *
 * Safety: the test uses the current context of that file only, and refuses to run unless the server is on a
 * loopback address (a local k3d or kind cluster). It never reads the default kubeconfig. Everything it creates
 * lives in a namespace named `kubekmp-it-<random>` plus one CRD `widgets.kubekmp.test`, both deleted afterwards.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveConformanceTest*'`
 */
class LiveConformanceTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-" + (100_000..999_999).random()

    @BeforeTest
    fun setUp() {
        val path = System.getenv("KUBEKMP_IT_KUBECONFIG")
        assumeTrue("KUBEKMP_IT_KUBECONFIG is not set", !path.isNullOrBlank())
        cluster = LiveCluster.load(File(path!!))
        runBlocking {
            admin().create(namespaces.clusterWide(), obj("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}"""))
        }
    }

    @AfterTest
    fun tearDown() {
        if (!::cluster.isInitialized) return
        runBlocking {
            runCatching { admin().delete(namespaces.obj(namespace)) }
            engines.close()
        }
    }

    private suspend fun admin(): KubeClient = client(NoCredentialSource, cluster.adminTls())

    private suspend fun client(credentials: CredentialSource, tls: TlsConfig = cluster.tls()): KubeClient =
        KubeClients.create(ClusterConnection(cluster.endpoint, tls, credentials), engines)

    @Test
    fun clientCertificateAuthDiscoveryAndVersion() = runBlocking<Unit> {
        val client = admin()
        val version = client.serverVersion()
        assertTrue(version.gitVersion.startsWith("v1."), version.gitVersion)
        val index = client.discovery()
        assertEquals("pods", index.resolve("po")?.resource?.resource)
        assertEquals("deployments", index.resolve("deploy")?.resource?.resource)
        assertEquals("apps", index.resolve("deployments.apps")?.resource?.group)
        assertTrue(index.failedGroupVersions.isEmpty(), "failed: ${index.failedGroupVersions}")
        // A cluster seconds old still waits for metrics-server, and its aggregated group is stale until the
        // APIService is available. The index must say so instead of failing, and must become complete.
        var last = index
        val complete = withTimeoutOrNull(120.seconds) {
            while (!last.isComplete) {
                delay(1_000)
                last = (client as KtorKubeClient).discoveryCache.refresh()
            }
            last
        }
        assertNotNull(complete, "stale: ${last.staleGroupVersions}, failed: ${last.failedGroupVersions}")
    }

    @Test
    fun listsPageAndTablesRender() = runBlocking<Unit> {
        val client = admin()
        val all = client.list(pods.allNamespaces(), ListOptions(limit = null)).items.map { it.namespace + "/" + it.name }.sorted()
        val paged = client.listAll(pods.allNamespaces(), ListOptions(limit = 2)).items.map { it.namespace + "/" + it.name }.sorted()
        assertTrue(all.isNotEmpty())
        assertEquals(all, paged)
        val firstPage = client.list(deployments.inNamespace("kube-system"), ListOptions(limit = 1))
        assertNotNull(firstPage.continueToken, "kube-system should have more than one deployment")
        assertTrue(client.listAll(deployments.allNamespaces(), ListOptions(limit = 1)).items.size >= 2)

        val table = client.listTable(pods.inNamespace("kube-system"))
        assertTrue(table.serverRendered)
        assertTrue(table.columns.map { it.name }.containsAll(listOf("Name", "Ready", "Status")), table.columns.toString())
        assertEquals(table.rows.size, client.list(pods.inNamespace("kube-system")).items.size)
    }

    @Test
    fun customResourcesAreDiscoveredAndPaged() = runBlocking<Unit> {
        val client = admin()
        val crd = obj(
            """{"apiVersion":"apiextensions.k8s.io/v1","kind":"CustomResourceDefinition","metadata":{"name":"widgets.kubekmp.test"},
            "spec":{"group":"kubekmp.test","scope":"Namespaced",
            "names":{"plural":"widgets","singular":"widget","kind":"Widget","shortNames":["wdg"]},
            "versions":[{"name":"v1","served":true,"storage":true,
            "schema":{"openAPIV3Schema":{"type":"object","x-kubernetes-preserve-unknown-fields":true}}}]}}""",
        )
        runCatching { client.create(crds.clusterWide(), crd) }
        try {
            val resolved = eventually { (client as KtorKubeClient).discoveryCache.resolve("wdg") }
            assertEquals(widgets.resource, resolved.resource)
            repeat(5) { index ->
                // The CRD may need a moment before its resource accepts writes.
                val created: KubeObject = eventually {
                    runCatching {
                        val widget = obj("""{"apiVersion":"kubekmp.test/v1","kind":"Widget","metadata":{"name":"w$index"}}""")
                        client.create(widgets.inNamespace(namespace), widget)
                    }.getOrNull() ?: runCatching { client.get(widgets.obj("w$index", namespace)) }.getOrNull()
                }
                assertEquals("w$index", created.name)
            }
            val all = client.listAll(widgets.inNamespace(namespace), ListOptions(limit = 2))
            assertEquals((0..4).map { "w$it" }, all.items.map { it.name })
            assertTrue(client.listTable(widgets.inNamespace(namespace)).rows.size == 5)
        } finally {
            runCatching { client.delete(crds.obj("widgets.kubekmp.test")) }
        }
    }

    @Test
    fun anInformerSeesAChangeWithinASecond() = runBlocking<Unit> {
        val client = admin()
        val informer = client.informer(configMaps.inNamespace(namespace), InformerOptions())
        withTimeout(30.seconds) {
            informer.snapshots.first { it.hasSynced }
        }
        val seen = async {
            withTimeout(10.seconds) { informer.snapshots.first { snapshot -> snapshot.items.any { it.name == "probe" } } }
        }
        delay(1_500)
        val started = TimeSource.Monotonic.markNow()
        val probe = obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"probe"},"data":{"a":"b"}}""")
        client.create(configMaps.inNamespace(namespace), probe)
        seen.await()
        val elapsed = started.elapsedNow()
        assertTrue(elapsed < 1.seconds, "the informer saw the change after $elapsed")
    }

    @Test
    fun aWatchFromAnAncientVersionIsGone() = runBlocking<Unit> {
        val client = admin()
        val error = assertFailsWith<KubeException.Api> {
            withTimeout(30.seconds) { client.watch(configMaps.allNamespaces(), WatchOptions(resourceVersion = "1")).toList() }
        }
        assertTrue(error.isGone, error.toString())
        // A watch from the current version works and sees a write.
        val list = client.list(configMaps.inNamespace(namespace))
        val event = async {
            withTimeout(10.seconds) {
                val options = WatchOptions(resourceVersion = list.resourceVersion)
                client.watch(configMaps.inNamespace(namespace), options).first { it !is WatchEvent.Bookmark }
            }
        }
        delay(500)
        client.create(configMaps.inNamespace(namespace), obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"after-gone"}}"""))
        assertIs<WatchEvent.Added<KubeObject>>(event.await())
    }

    @Test
    fun serviceAccountTokensAuthenticateAndRbacApplies() = runBlocking<Unit> {
        val admin = admin()
        val account = obj("""{"apiVersion":"v1","kind":"ServiceAccount","metadata":{"name":"reader"}}""")
        admin.create(serviceAccounts.inNamespace(namespace), account)
        admin.create(
            roleBindings.inNamespace(namespace),
            obj(
                """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"RoleBinding","metadata":{"name":"reader-view"},
                "roleRef":{"apiGroup":"rbac.authorization.k8s.io","kind":"ClusterRole","name":"view"},
                "subjects":[{"kind":"ServiceAccount","name":"reader","namespace":"$namespace"}]}""",
            ),
        )
        admin.create(
            secrets.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Secret","type":"kubernetes.io/service-account-token",
                "metadata":{"name":"reader-token","annotations":{"kubernetes.io/service-account.name":"reader"}}}""",
            ),
        )
        val token = eventually {
            admin.get(secrets.obj("reader-token", namespace)).string("data", "token")?.let { String(Base64.getDecoder().decode(it)) }
        }
        val reader = client(StaticTokenCredentialSource(Secret(token)))
        eventually { runCatching { reader.list(configMaps.inNamespace(namespace)) }.getOrNull() }
        assertTrue(assertFailsWith<KubeException.Api> { reader.list(configMaps.inNamespace("kube-system")) }.isForbidden)

        val wrong = client(StaticTokenCredentialSource(Secret("not-a-valid-token")))
        assertEquals(UnauthenticatedReason.REJECTED, assertFailsWith<KubeException.Unauthenticated> { wrong.serverVersion() }.reason)
    }

    @Test
    fun theClusterCaCanBePinned() = runBlocking<Unit> {
        val pinned = TlsConfig(TlsTrust.Pinned(setOf(cluster.caPin), base = cluster.trust), clientIdentity = cluster.identity)
        assertTrue(client(NoCredentialSource, pinned).serverVersion().gitVersion.isNotEmpty())
        val wrongPin = Sha256Fingerprint.parse("00".repeat(32))
        val mismatch = TlsConfig(TlsTrust.Pinned(setOf(wrongPin), base = cluster.trust), clientIdentity = cluster.identity)
        val failure = assertFailsWith<KubeException.Transport> { client(NoCredentialSource, mismatch).serverVersion() }.failure
        assertEquals(listOf(cluster.caPin), assertIs<TransportFailure.CaChanged>(failure).presentedSpkiSha256)
    }

    private fun obj(json: String): KubeObject = KubeObject.parse(json)

    private suspend fun <T : Any> eventually(block: suspend () -> T?): T = withTimeout(60.seconds) {
        var value = block()
        while (value == null) {
            delay(500)
            value = block()
        }
        value
    }
}

/** The current context of a kubeconfig, as test settings. */
private class LiveCluster(
    val endpoint: ServerEndpoint,
    val trust: TlsTrust,
    val serverName: String?,
    val identity: PemIdentity,
    val caPin: Sha256Fingerprint,
) {
    fun tls(): TlsConfig = TlsConfig(trust, serverName)

    fun adminTls(): TlsConfig = TlsConfig(trust, serverName, identity)

    companion object {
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
