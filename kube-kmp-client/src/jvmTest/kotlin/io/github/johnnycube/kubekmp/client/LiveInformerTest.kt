package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.InformerSnapshot
import io.github.johnnycube.kubekmp.client.informer.InformerState
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.informer.tableInformer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)

/** The ConfigMap the API server's root CA publisher creates in every namespace. */
private const val ROOT_CA_CONFIG_MAP = "kube-root-ca.crt"

/**
 * The informer against a real API server while its connections are killed: the live half of the acceptance test
 * of the informer, whose simulated half is `InformerConsistencyTest`. Runs only when `KUBEKMP_IT_KUBECONFIG` names a
 * kubeconfig file, with the safety rules of [LiveCluster]: loopback servers only, never the default kubeconfig.
 *
 * The informer reaches the server through [KillingProxy], a TCP proxy in the test that resets every connection
 * through it at random moments: during a list page, a watch, between events or in the middle of one (the bytes
 * are TLS records, so the proxy cannot aim at an event, only at a moment). Meanwhile a second client, connected
 * directly, creates, changes and deletes ConfigMaps. After the writes stop the informer must show exactly what a
 * fresh list shows: the same names, uids and resource versions.
 *
 * Everything it creates lives in a namespace named `kubekmp-it-inf-<random>`, deleted afterwards.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveInformerTest*'`
 */
class LiveInformerTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-inf-" + (100_000..999_999).random()

    @BeforeTest
    fun setUp() {
        val path = System.getenv(LiveCluster.KUBECONFIG_VARIABLE)
        assumeTrue("${LiveCluster.KUBECONFIG_VARIABLE} is not set", !path.isNullOrBlank())
        cluster = LiveCluster.load(File(path!!))
        runBlocking {
            val ns = obj("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}""")
            admin().use { it.writer().create(namespaces.clusterWide(), ns) }
        }
    }

    @AfterTest
    fun tearDown() {
        if (!::cluster.isInitialized) return
        runBlocking {
            runCatching { admin().use { it.writer().delete(namespaces.obj(namespace)) } }
            engines.close()
        }
    }

    private suspend fun admin(): KubeClient = KubeClients.create(cluster.adminConnection(), engines)

    private suspend fun throughProxy(proxy: KillingProxy): KubeClient {
        val endpoint = ServerEndpoint.parse("https://${cluster.endpoint.host}:${proxy.port}")
        return KubeClients.create(ClusterConnection(endpoint, cluster.adminTls(), NoCredentialSource), engines)
    }

    @Test
    fun theStoreEqualsAFreshListAfterWritesWhileConnectionsAreKilled() = runBlocking<Unit> {
        consistentThroughKills(useWatchList = false, table = false, seed = 1)
    }

    @Test
    fun aWatchListInformerStaysConsistentToo() = runBlocking<Unit> {
        val supported = watchListSupported()
        println("LiveInformerTest: the server ${if (supported) "serves" else "refuses"} WatchList (sendInitialEvents)")
        consistentThroughKills(useWatchList = true, table = true, seed = 2)
    }

    @Test
    fun aResourceThatCanOnlyBeListedIsPolledUntilTheClientIsClosed() = runBlocking<Unit> {
        // The API server lists componentstatuses and answers a watch of them with 405.
        val statuses = ResourceRef(GroupVersionResource("", "v1", "componentstatuses"), namespaced = false).clusterWide()
        val client = admin()
        val options = InformerOptions(parkedRetry = 1.seconds)
        val snapshots = ArrayList<InformerState>()
        withTimeout(30.seconds) {
            client.informer(statuses, options).snapshots.collect { snapshot ->
                snapshots += snapshot.state
                // The flow completes when the client is closed, or this test times out.
                if (snapshots.count { it is InformerState.Polling } == 3) client.close()
            }
        }
        assertTrue(snapshots.filterIsInstance<InformerState.Polling>().first().error.isMethodNotAllowed, "$snapshots")
    }

    /** Whether the server answers a WatchList with its initial-events-end bookmark, rather than refusing it. */
    private suspend fun watchListSupported(): Boolean = try {
        withTimeout(30.seconds) {
            admin().use { client ->
                client.watch(configMaps.inNamespace(namespace), WatchOptions.initialEvents(null, null, timeoutSeconds = 20))
                    .first { it is WatchEvent.Bookmark && it.initialEventsEnd }
            }
        }
        true
    } catch (e: KubeException.Api) {
        if (!e.isBadRequest && !e.isInvalid) throw e
        false
    }

    private suspend fun consistentThroughKills(useWatchList: Boolean, table: Boolean, seed: Int) {
        val random = Random(seed)
        val names = (0 until 30).map { "cm-$it" }
        val live = HashSet<String>()
        admin().use { writing ->
            for (name in names.take(12)) {
                create(writing, name)
                live += name
            }
            KillingProxy(cluster.endpoint.host, cluster.endpoint.port).use { proxy ->
                throughProxy(proxy).use { client ->
                    val options = InformerOptions(
                        pageLimit = 3,
                        useWatchList = useWatchList,
                        backoff = Backoff(initial = 200.milliseconds, max = 2.seconds),
                    )
                    val target = configMaps.inNamespace(namespace)
                    val snapshots: Flow<Pair<Map<String, Pair<String?, String?>>, InformerState>> = if (table) {
                        client.tableInformer(target, options).snapshots.map { it.shown { row -> row.obj } }
                    } else {
                        client.informer(target, options).snapshots.map { it.shown { obj -> obj } }
                    }
                    coroutineScope {
                        var latest: Pair<Map<String, Pair<String?, String?>>, InformerState>? = null
                        val collector = launch { snapshots.collect { latest = it } }
                        try {
                            withTimeout(60.seconds) { while (latest?.second != InformerState.Synced) delay(50) }
                            // Thirty seconds of writes, with every connection of the informer reset now and then.
                            val started = TimeSource.Monotonic.markNow()
                            var nextKill = random.nextLong(300, 2_500).milliseconds
                            while (started.elapsedNow() < 30.seconds) {
                                val name = names.random(random)
                                when {
                                    name !in live -> create(writing, name).also { live += name }
                                    random.nextInt(3) == 0 -> writing.writer().delete(configMaps.obj(name, namespace)).also { live -= name }
                                    else -> update(writing, name, random.nextInt())
                                }
                                if (started.elapsedNow() >= nextKill) {
                                    proxy.killAll()
                                    nextKill = started.elapsedNow() + random.nextLong(300, 2_500).milliseconds
                                }
                                delay(random.nextLong(0, 120))
                            }
                            assertTrue(proxy.killed > 10, "only ${proxy.killed} connections were reset")
                            // The informer catches up: it shows exactly what a fresh list shows.
                            val fresh = writing.listAll(target).items
                                .associate { it.name.orEmpty() to (it.uid to it.resourceVersion) }
                            val caughtUp = withTimeout(60.seconds) {
                                while (true) {
                                    val shown = latest
                                    if (shown != null && shown.second == InformerState.Synced && shown.first == fresh) break
                                    delay(100)
                                }
                                latest
                            }
                            assertEquals(fresh, caughtUp?.first)
                            // The controller manager puts kube-root-ca.crt into every namespace; the informer
                            // shows it like any other, the writes never made it.
                            assertEquals(live, fresh.keys - ROOT_CA_CONFIG_MAP)
                            println("LiveInformerTest: ${proxy.killed} resets, ${fresh.size} objects, useWatchList=$useWatchList")
                        } finally {
                            collector.cancel()
                        }
                    }
                }
            }
        }
    }

    private suspend fun create(client: KubeClient, name: String) {
        client.writer().create(
            configMaps.inNamespace(namespace),
            obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"$name"},"data":{"v":"0"}}"""),
        )
    }

    private suspend fun update(client: KubeClient, name: String, value: Int) {
        client.writer().patch(configMaps.obj(name, namespace), Patch.Merge("""{"data":{"v":"$value"}}"""))
    }

    private fun <T> InformerSnapshot<T>.shown(obj: (T) -> KubeObject?): Pair<Map<String, Pair<String?, String?>>, InformerState> =
        items.mapNotNull(obj).associate { it.name.orEmpty() to (it.uid to it.resourceVersion) } to state

    private fun obj(json: String): KubeObject = KubeObject.parse(json)
}

/**
 * A TCP proxy to [targetHost]:[targetPort] that resets every open connection on [killAll], with an RST rather than a
 * clean close, as a dropped network path or a restarted load balancer would. It listens on the loopback address the
 * target host resolves to, IPv4 or IPv6, so the informer reaches it under the target's host name and keeps TLS
 * verification against the server certificate.
 */
private class KillingProxy(targetHost: String, private val targetPort: Int) : AutoCloseable {
    private val target = InetAddress.getByName(targetHost.removePrefix("[").removeSuffix("]"))
    private val server = ServerSocket(0, 50, target.also { require(it.isLoopbackAddress) { "not a loopback server: $it" } })
    private val open: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    @Volatile
    var killed = 0
        private set

    val port: Int get() = server.localPort

    init {
        Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                val upstream = runCatching { Socket().apply { connect(InetSocketAddress(target, targetPort), 5_000) } }
                    .getOrElse {
                        client.close()
                        continue
                    }
                open += client
                open += upstream
                pump(client, upstream)
                pump(upstream, client)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pump(from: Socket, to: Socket) {
        Thread {
            val buffer = ByteArray(16 * 1024)
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    output.flush()
                }
            } catch (_: Exception) {
                // Reset by killAll or by the other side.
            } finally {
                reset(from)
                reset(to)
            }
        }.apply { isDaemon = true }.start()
    }

    fun killAll() {
        val sockets = synchronized(open) { open.toList().also { open.clear() } }
        if (sockets.isNotEmpty()) killed += sockets.size / 2
        sockets.forEach(::reset)
    }

    private fun reset(socket: Socket) {
        runCatching {
            socket.setSoLinger(true, 0)
            socket.close()
        }
        open -= socket
    }

    override fun close() {
        server.close()
        killAll()
    }
}
