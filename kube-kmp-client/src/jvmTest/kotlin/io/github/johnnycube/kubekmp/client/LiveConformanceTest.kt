package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.long
import io.github.johnnycube.kubekmp.core.obj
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val secrets = ResourceRef(GroupVersionResource("", "v1", "secrets"), namespaced = true)
private val serviceAccounts = ResourceRef(GroupVersionResource("", "v1", "serviceaccounts"), namespaced = true)
private val roleBindings = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "rolebindings"), namespaced = true)
private val crds = ResourceRef(GroupVersionResource("apiextensions.k8s.io", "v1", "customresourcedefinitions"), namespaced = false)
private val RFC3339_START = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}""")

// Pinned by digest, the digest of compatibility/samples.yaml. The compatibility workflow pulls it into the node before
// the tests (compatibility/images.sh), so no test waits for a registry.
private const val BUSYBOX = "docker.io/library/busybox:1.37@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec"

/**
 * Conformance smoke test against a real, throwaway cluster. Runs only when `KUBEKMP_IT_KUBECONFIG` names a
 * kubeconfig file; skipped otherwise, so `./gradlew build` stays hermetic.
 *
 * Safety: the test uses the current context of that file only, and refuses to run unless the server is on a
 * loopback address (a local k3d or kind cluster). It never reads the default kubeconfig. Everything it creates
 * lives in a namespace named `kubekmp-it-<random>` plus the CRDs of `widgets` and `ancients` in the group
 * `kubekmp-it-<random>.kubekmp.test`, all deleted afterwards. The group is the run's own, so two runs never share a
 * definition.
 *
 * The log tests read the sample workloads of `compatibility/samples.yaml` (`shop/web`, `payments/batch-worker`;
 * `compatibility/samples.sh` applies them and waits until they are usable) and are skipped when they are missing.
 * The compatibility workflow fails a run with a skipped test. The previous log comes from pods the test creates in
 * its namespace: one that crashes once and then runs, and one that keeps crashing.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveConformanceTest*'`
 */
class LiveConformanceTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-" + (100_000..999_999).random()
    private val group = "$namespace.kubekmp.test"
    private val widgets = ResourceRef(GroupVersionResource(group, "v1", "widgets"), namespaced = true)
    private val ancients = ResourceRef(GroupVersionResource(group, "v1", "ancients"), namespaced = true)

    @BeforeTest
    fun setUp() {
        val path = System.getenv("KUBEKMP_IT_KUBECONFIG")
        assumeTrue("KUBEKMP_IT_KUBECONFIG is not set", !path.isNullOrBlank())
        cluster = LiveCluster.load(File(path!!))
        runBlocking {
            admin().writer().create(
                namespaces.clusterWide(),
                obj("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}"""),
            )
        }
    }

    @AfterTest
    fun tearDown() {
        if (!::cluster.isInitialized) return
        runBlocking {
            runCatching { admin().writer().delete(namespaces.obj(namespace)) }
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
        // Namespaces, not the deployments of kube-system: k3s runs several there, kind only CoreDNS. Every cluster has
        // default, kube-node-lease, kube-public and kube-system, and this test adds its own.
        val firstPage = client.list(namespaces.clusterWide(), ListOptions(limit = 1))
        assertNotNull(firstPage.continueToken, "a cluster has more than one namespace")
        assertTrue(client.listAll(namespaces.clusterWide(), ListOptions(limit = 1)).items.size >= 5)

        val table = client.listTable(pods.inNamespace("kube-system"))
        assertTrue(table.serverRendered)
        assertTrue(table.columns.map { it.name }.containsAll(listOf("Name", "Ready", "Status")), table.columns.toString())
        assertEquals(table.rows.size, client.list(pods.inNamespace("kube-system")).items.size)
    }

    @Test
    fun customResourcesAreDiscoveredAndPaged() = runBlocking<Unit> {
        val client = admin()
        val crd = obj(
            """{"apiVersion":"apiextensions.k8s.io/v1","kind":"CustomResourceDefinition","metadata":{"name":"widgets.$group"},
            "spec":{"group":"$group","scope":"Namespaced",
            "names":{"plural":"widgets","singular":"widget","kind":"Widget","shortNames":["wdg"]},
            "versions":[{"name":"v1","served":true,"storage":true,
            "schema":{"openAPIV3Schema":{"type":"object","x-kubernetes-preserve-unknown-fields":true}}}]}}""",
        )
        createDefinition(client, crd)
        try {
            val resolved = eventually { (client as KtorKubeClient).discoveryCache.resolve("wdg") }
            assertEquals(widgets.resource, resolved.resource)
            repeat(5) { index ->
                // The CRD may need a moment before its resource accepts writes.
                val created: KubeObject = eventually {
                    runCatching {
                        val widget = obj("""{"apiVersion":"$group/v1","kind":"Widget","metadata":{"name":"w$index"}}""")
                        client.writer().create(widgets.inNamespace(namespace), widget)
                    }.getOrNull() ?: runCatching { client.get(widgets.obj("w$index", namespace)) }.getOrNull()
                }
                assertEquals("w$index", created.name)
            }
            val all = client.listAll(widgets.inNamespace(namespace), ListOptions(limit = 2))
            assertEquals((0..4).map { "w$it" }, all.items.map { it.name })
            assertTrue(client.listTable(widgets.inNamespace(namespace)).rows.size == 5)
        } finally {
            runCatching { client.writer().delete(crds.obj("widgets.$group")) }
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
        client.writer().create(configMaps.inNamespace(namespace), probe)
        seen.await()
        val elapsed = started.elapsedNow()
        assertTrue(elapsed < 1.seconds, "the informer saw the change after $elapsed")
    }

    @Test
    fun aWatchFromAnAncientVersionIsGone() = runBlocking<Unit> {
        val client = admin()
        // The watch cache of a cluster minutes old still covers its whole history: a watch of ConfigMaps from version 1
        // then replays every object instead of answering 410 (kind 1.34 to 1.37, also after an etcd compaction). The
        // cache of a custom resource starts when its definition is established, so on every server a version older
        // than the definition is gone.
        val crd = obj(
            """{"apiVersion":"apiextensions.k8s.io/v1","kind":"CustomResourceDefinition","metadata":{"name":"ancients.$group"},
            "spec":{"group":"$group","scope":"Namespaced","names":{"plural":"ancients","singular":"ancient","kind":"Ancient"},
            "versions":[{"name":"v1","served":true,"storage":true,
            "schema":{"openAPIV3Schema":{"type":"object","x-kubernetes-preserve-unknown-fields":true}}}]}}""",
        )
        createDefinition(client, crd)
        val error = try {
            // Until the definition is established its resource is not found, and while its cache fills the server
            // answers 429.
            eventually {
                try {
                    withTimeout(30.seconds) { client.watch(ancients.allNamespaces(), WatchOptions(resourceVersion = "1")).toList() }
                    null
                } catch (e: KubeException.Api) {
                    e.takeUnless { it.isNotFound || it.isTooManyRequests }
                }
            }
        } finally {
            runCatching { client.writer().delete(crds.obj("ancients.$group")) }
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
        client.writer().create(
            configMaps.inNamespace(namespace),
            obj("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"after-gone"}}"""),
        )
        assertIs<WatchEvent.Added<KubeObject>>(event.await())
    }

    @Test
    fun serviceAccountTokensAuthenticateAndRbacApplies() = runBlocking<Unit> {
        val admin = admin()
        val account = obj("""{"apiVersion":"v1","kind":"ServiceAccount","metadata":{"name":"reader"}}""")
        admin.writer().create(serviceAccounts.inNamespace(namespace), account)
        admin.writer().create(
            roleBindings.inNamespace(namespace),
            obj(
                """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"RoleBinding","metadata":{"name":"reader-view"},
                "roleRef":{"apiGroup":"rbac.authorization.k8s.io","kind":"ClusterRole","name":"view"},
                "subjects":[{"kind":"ServiceAccount","name":"reader","namespace":"$namespace"}]}""",
            ),
        )
        admin.writer().create(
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
        val logs = assertFailsWith<KubeException.Api> { reader.logs(pods.obj("anything", "kube-system")).toList() }
        assertTrue(logs.isForbidden, logs.toString())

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

    @Test
    fun podLogsWithTailTimestampsSinceLimitAndAFollowThatIsCancelled() = runBlocking<Unit> {
        val client = admin()
        val web = samplePod(client, "shop", "app=web") { it.string("status", "phase") == "Running" }

        val tail = client.logs(web, LogOptions(container = "nginx", tailLines = 3, timestamps = true)).toList()
        assertTrue(tail.size in 1..3, "${tail.size} lines")
        val stamps = tail.map { assertNotNull(it.timestamp, "every line has a timestamp") }
        assertEquals(stamps.sorted(), stamps)
        assertTrue(tail.none { RFC3339_START.containsMatchIn(it.text) }, "the prefix is split off")
        val plain = client.logs(web, LogOptions(container = "nginx", tailLines = 2)).toList()
        assertTrue(plain.size in 1..2 && plain.all { it.timestamp == null })

        val recent = client.logs(web, LogOptions(container = "nginx", sinceSeconds = 30, timestamps = true)).toList()
        val now = Clock.System.now()
        assertTrue(recent.isNotEmpty(), "the readiness probe logs every 5 seconds")
        assertTrue(recent.all { now - it.timestamp!! < 2.minutes }, "since 30 seconds")
        val limited = client.logs(web, LogOptions(container = "nginx", limitBytes = 40)).toList()
        assertTrue(limited.isNotEmpty())
        assertTrue(limited.sumOf { it.text.encodeToByteArray().size + 1 } <= 41, "the server stops after 40 bytes")

        // Follow: the tail line at once, the next probe line within seconds; cancelling ends the call promptly.
        val received = Channel<LogLine>(Channel.UNLIMITED)
        val follow = launch {
            client.logs(web, LogOptions(container = "nginx", follow = true, tailLines = 1, timestamps = true)).collect { received.send(it) }
        }
        val first = withTimeout(15.seconds) { received.receive() }
        val second = withTimeout(30.seconds) { received.receive() }
        assertTrue(second.timestamp!! > first.timestamp!!)
        val cancelled = TimeSource.Monotonic.markNow()
        follow.cancelAndJoin()
        assertTrue(cancelled.elapsedNow() < 2.seconds, "cancelled after ${cancelled.elapsedNow()}")
    }

    @Test
    fun previousLogsOfARestartedContainer() = runBlocking<Unit> {
        val client = admin()
        // A pod of its own that crashes once and then runs: the marker in the emptyDir survives the restart of the
        // container, so the second start sees it and stays up. "previous" is then the crashed container for as long
        // as the pod lives. A pod that keeps crashing is no good here: right after each crash the kubelet reports the
        // container that just exited as the current one, and "previous" names the one before it, which is removed
        // already (LOG_NOT_RETRIEVABLE, see the next test), until the next start or the kubelet's next sync of the
        // pod, about 80 seconds later on kind 1.37.
        val crasher = pods.obj("crasher", namespace)
        val script = "if [ -e /state/crashed ]; then echo recovered; exec sleep 3600; fi; " +
            "touch /state/crashed; echo starting; sleep 3; echo 'database unreachable' >&2; exit 1"
        client.writer().create(
            pods.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"crasher"},"spec":{"terminationGracePeriodSeconds":0,
                "volumes":[{"name":"state","emptyDir":{}}],
                "containers":[{"name":"app","image":"$BUSYBOX","volumeMounts":[{"name":"state","mountPath":"/state"}],
                "command":["sh","-c","$script"]}]}}""",
            ),
        )
        try {
            // One crash, then the first back-off of 10 seconds and the restart: well within the minute.
            eventually {
                client.get(crasher).arrayAt("status", "containerStatuses")?.firstOrNull()?.asObjectOrNull()
                    ?.takeIf { (it.long("restartCount") ?: 0) > 0 && it.obj("state")?.obj("running") != null }
            }
            val previous = client.logs(crasher, LogOptions(container = "app", previous = true, timestamps = true)).toList()
            assertEquals(listOf("starting", "database unreachable"), previous.map { it.text })
            assertTrue(previous.all { it.timestamp != null })
            assertTrue(previous[1].timestamp!! - previous[0].timestamp!! >= 2.seconds, "the script sleeps 3 seconds")
            val current = eventually { client.logs(crasher, LogOptions(container = "app")).toList().takeIf { it.isNotEmpty() } }
            assertEquals(listOf("recovered"), current.map { it.text })
        } finally {
            runCatching { client.writer().delete(crasher) }
        }
    }

    @Test
    fun thePreviousLogOfACrashLoopingContainerIsTheWholeLogOrNotRetrievable() = runBlocking<Unit> {
        val client = admin()
        // A pod that crashes again and again. Right after each crash, for about as long as the back-off (at most about
        // 85 seconds), the kubelet answers "previous" with a 200 that holds only "unable to retrieve container logs for
        // ...": the client fails with LOG_NOT_RETRIEVABLE then. Every other answer is the whole log of the instance
        // before. Read until each was seen with and without timestamps. The container runs 4 seconds before it
        // crashes, so the log is readable for a few polls in each round.
        //
        // This asserts that the kubelet's quirk exists. Red on a new minor means "upstream changed" (no
        // LOG_NOT_RETRIEVABLE within the time, or another answer), not a bug in the library: read the kubelet's
        // GetContainerLogs of that minor before changing anything here.
        val looper = pods.obj("looper", namespace)
        client.writer().create(
            pods.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"looper"},"spec":{"terminationGracePeriodSeconds":0,
                "containers":[{"name":"app","image":"$BUSYBOX",
                "command":["sh","-c","echo starting; sleep 4; echo 'database unreachable' >&2; exit 1"]}]}}""",
            ),
        )
        try {
            eventually {
                client.get(looper).arrayAt("status", "containerStatuses")?.firstOrNull()?.asObjectOrNull()
                    ?.takeIf { (it.long("restartCount") ?: 0) > 0 }
            }
            // Per mode: [without timestamps, with timestamps].
            val logs = intArrayOf(0, 0)
            val notRetrievable = intArrayOf(0, 0)
            withTimeout(3.minutes) {
                var timestamps = false
                while (logs.any { it == 0 } || notRetrievable.any { it == 0 }) {
                    timestamps = !timestamps
                    try {
                        val lines = client.logs(looper, LogOptions(container = "app", previous = true, timestamps = timestamps)).toList()
                        assertEquals(listOf("starting", "database unreachable"), lines.map { it.text }, "timestamps=$timestamps")
                        assertTrue(lines.all { (it.timestamp != null) == timestamps }, "timestamps=$timestamps")
                        logs[if (timestamps) 1 else 0]++
                    } catch (e: KubeException.Api) {
                        assertEquals(LogUnavailableReason.LOG_NOT_RETRIEVABLE, e.logUnavailableReason, e.toString())
                        assertEquals(400, e.code)
                        notRetrievable[if (timestamps) 1 else 0]++
                    }
                    delay(1.seconds)
                }
            }
        } finally {
            runCatching { client.writer().delete(looper) }
        }
    }

    @Test
    fun logErrorsAreTypedAndAnUnscheduledPodHasAnEmptyLog() = runBlocking<Unit> {
        val client = admin()
        // A container that never restarted has no previous log. A pod of its own: the sample pods of a long-lived
        // cluster restart with their node and then have one.
        client.writer().create(
            pods.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"steady"},"spec":{"terminationGracePeriodSeconds":0,
                "containers":[{"name":"app","image":"$BUSYBOX","command":["sleep","3600"]}]}}""",
            ),
        )
        val steady = pods.obj("steady", namespace)
        eventually { client.get(steady).takeIf { it.string("status", "phase") == "Running" } }
        val noPrevious = assertFailsWith<KubeException.Api> { client.logs(steady, LogOptions(container = "app", previous = true)).toList() }
        assertEquals(LogUnavailableReason.NO_PREVIOUS_CONTAINER, noPrevious.logUnavailableReason, noPrevious.toString())

        // The API server answers 204 for a pod without node, also with follow: an empty log that ends at once.
        val batch = pods.obj("batch-worker", "payments")
        assertEquals(emptyList(), client.logs(batch).toList())
        assertEquals(emptyList(), withTimeout(15.seconds) { client.logs(batch, LogOptions(follow = true)).toList() })

        // Held by its init container, the containers of this pod wait to start.
        client.writer().create(
            pods.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"held"},"spec":{"terminationGracePeriodSeconds":0,
                "initContainers":[{"name":"gate","image":"$BUSYBOX","command":["sleep","3600"]}],
                "containers":[{"name":"main","image":"$BUSYBOX","command":["sleep","3600"]},
                {"name":"side","image":"$BUSYBOX","command":["sleep","3600"]}]}}""",
            ),
        )
        val held = pods.obj("held", namespace)
        val waiting = eventually {
            try {
                client.logs(held, LogOptions(container = "main")).toList()
                null
            } catch (e: KubeException.Api) {
                e.takeIf { "is waiting to start" in it.status.message.orEmpty() }
            }
        }
        assertEquals(LogUnavailableReason.CONTAINER_NOT_STARTED, waiting.logUnavailableReason)
        val unnamed = assertFailsWith<KubeException.Api> { client.logs(held).toList() }
        assertEquals(LogUnavailableReason.CONTAINER_NAME_REQUIRED, unnamed.logUnavailableReason, unnamed.toString())
        val unknown = assertFailsWith<KubeException.Api> { client.logs(held, LogOptions(container = "nope")).toList() }
        assertEquals(LogUnavailableReason.UNKNOWN_CONTAINER, unknown.logUnavailableReason, unknown.toString())
        assertTrue(assertFailsWith<KubeException.Api> { client.logs(pods.obj("not-there", namespace)).toList() }.isNotFound)
    }

    /** Creates [crd]. Only a definition that is already there, from an earlier try, is no failure. */
    private suspend fun createDefinition(client: KubeClient, crd: KubeObject) {
        try {
            client.writer().create(crds.clusterWide(), crd)
        } catch (e: KubeException.Api) {
            if (!e.isAlreadyExists) throw e
        }
    }

    /** A pod of the sample workloads matching [selector] and [predicate]; skips the test when the samples are missing. */
    private suspend fun samplePod(client: KubeClient, namespace: String, selector: String, predicate: (KubeObject) -> Boolean): ObjectRef {
        val items = client.list(pods.inNamespace(namespace), ListOptions(labelSelector = selector)).items
        assumeTrue("The sample workloads are missing: apply compatibility/samples.yaml", items.isNotEmpty())
        val pod =
            eventually { client.list(pods.inNamespace(namespace), ListOptions(labelSelector = selector)).items.firstOrNull(predicate) }
        return pods.of(pod)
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
