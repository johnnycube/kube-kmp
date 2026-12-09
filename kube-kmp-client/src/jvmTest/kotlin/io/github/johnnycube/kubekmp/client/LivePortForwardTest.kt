package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val secrets = ResourceRef(GroupVersionResource("", "v1", "secrets"), namespaced = true)
private val serviceAccounts = ResourceRef(GroupVersionResource("", "v1", "serviceaccounts"), namespaced = true)
private val roles = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "roles"), namespaced = true)
private val roleBindings = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "rolebindings"), namespaced = true)

// Pinned by digest, the digest of compatibility/samples.yaml; busybox has an HTTP server (httpd). The compatibility
// workflow pulls it into the node before the tests (compatibility/images.sh), so no test waits for a registry.
private const val BUSYBOX = "docker.io/library/busybox:1.37@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec"

// The first minor whose API server authorizes a WebSocket port-forward as `create` on pods/portforward too.
private const val CREATE_NEEDED_FROM_MINOR = 35

private const val HTTP_PORT = 8080
private const val BIG_BYTES = 1024 * 1024

/**
 * Port-forward against a real, throwaway cluster: an HTTP GET through a local port, several connections at once, a
 * large answer, a port nobody listens on, pods that do not run, bearer tokens and RBAC. Runs only when
 * `KUBEKMP_IT_KUBECONFIG` names a kubeconfig file, with the same safety as [LiveConformanceTest]: the current context
 * of that file only, a server on a loopback address only.
 *
 * Everything it creates lives in a namespace named `kubekmp-it-pf-<random>`, deleted afterwards: a pod that serves
 * HTTP on port 8080, a pod held before scheduling, a pod that has ended, service accounts with `get`, `create` or
 * both on `pods/portforward`.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LivePortForwardTest*'`
 */
class LivePortForwardTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-pf-" + (100_000..999_999).random()
    private val webPod = pods.obj("web", namespace)
    private val gatedPod = pods.obj("gated", namespace)
    private val endedPod = pods.obj("ended", namespace)

    @BeforeTest
    fun setUp() {
        val path = System.getenv(LiveCluster.KUBECONFIG_VARIABLE)
        assumeTrue("${LiveCluster.KUBECONFIG_VARIABLE} is not set", !path.isNullOrBlank())
        cluster = LiveCluster.load(File(path!!))
        runBlocking {
            val admin = admin()
            admin.writer().create(
                namespaces.clusterWide(),
                obj("""{"apiVersion":"v1","kind":"Namespace","metadata":{"name":"$namespace"}}"""),
            )
            val serve = "mkdir -p /www && echo hello > /www/index.html && head -c $BIG_BYTES /dev/zero > /www/big && " +
                "exec httpd -f -p $HTTP_PORT -h /www"
            admin.writer().create(
                pods.inNamespace(namespace),
                pod(
                    "web",
                    """[{"name":"main","image":"$BUSYBOX","command":["sh","-c","$serve"],
                    "readinessProbe":{"tcpSocket":{"port":$HTTP_PORT},"periodSeconds":1}}]""",
                ),
            )
            admin.writer().create(
                pods.inNamespace(namespace),
                pod("ended", """[{"name":"main","image":"$BUSYBOX","command":["true"]}]""", restartPolicy = "Never"),
            )
            admin.writer().create(
                pods.inNamespace(namespace),
                pod("gated", """[{"name":"main","image":"$BUSYBOX","command":["sleep","3600"]}]""", gated = true),
            )
            eventually { admin.get(webPod).takeIf { pod -> pod.isReady() } }
            eventually { admin.get(endedPod).takeIf { it.string("status", "phase") == "Succeeded" } }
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
    fun anHttpGetThroughALocalPort() = runBlocking<Unit> {
        admin().writer().forwardLocalPort(webPod, LocalPortForwardOptions(podPort = HTTP_PORT)) { forward ->
            val response = get(forward.localPort, "/")
            assertTrue(response.startsWith("HTTP/1.1 200 OK"), response)
            assertTrue(response.endsWith("\r\n\r\nhello\n"), response)
        }
    }

    @Test
    fun severalConnectionsAtOnceAndALargeAnswer() = runBlocking<Unit> {
        admin().writer().forwardLocalPort(webPod, LocalPortForwardOptions(podPort = HTTP_PORT)) { forward ->
            val answers = (1..6).map { async(Dispatchers.IO) { get(forward.localPort, "/") } }.awaitAll()
            answers.forEach { assertTrue(it.endsWith("hello\n"), it) }
            val big = get(forward.localPort, "/big")
            assertEquals(BIG_BYTES, big.substringAfter("\r\n\r\n").length)
            val state = withTimeout(30.seconds) { forward.state.first { it.activeConnections == 0 } }
            assertEquals(7, state.acceptedConnections)
            assertEquals(0, state.failedConnections, "${state.lastFailure}")
        }
    }

    @Test
    fun oneConnectionWithoutAListener() = runBlocking<Unit> {
        val response = admin().writer().portForward(webPod, PortForwardOptions(HTTP_PORT)) { connection ->
            connection.write("GET / HTTP/1.0\r\n\r\n".encodeToByteArray())
            buildString { while (true) append((connection.read() ?: break).decodeToString()) }
        }
        assertTrue(response.endsWith("hello\n"), response)
    }

    @Test
    fun aPortNobodyListensOn() = runBlocking<Unit> {
        val client = admin()
        val error = client.writer().portForward(webPod, PortForwardOptions(81)) { connection ->
            assertFailsWith<KubeException.Api> { connection.read() }
        }
        assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, error.portForwardFailureReason, error.toString())

        // Through a local port the failure is counted, the client's connection closes, and the forward goes on.
        client.writer().forwardLocalPort(webPod, LocalPortForwardOptions(podPort = 81)) { forward ->
            withContext(Dispatchers.IO) {
                Socket(InetAddress.getByName("127.0.0.1"), forward.localPort).use { socket ->
                    socket.soTimeout = 20_000
                    assertEquals(-1, socket.getInputStream().read())
                }
            }
            val state = withTimeout(20.seconds) { forward.state.first { it.failedConnections == 1L } }
            assertEquals(PortForwardFailureReason.PORT_NOT_LISTENING, state.lastFailure?.portForwardFailureReason)
        }
    }

    @Test
    fun podsThatAreMissingOrDoNotRun() = runBlocking<Unit> {
        val client = admin()
        assertEquals(PortForwardFailureReason.POD_NOT_FOUND, failure(client, pods.obj("missing", namespace)).portForwardFailureReason)
        val gated = failure(client, gatedPod)
        assertEquals(PortForwardFailureReason.POD_NOT_RUNNING, gated.portForwardFailureReason, gated.toString())
        val ended = failure(client, endedPod)
        assertEquals(PortForwardFailureReason.POD_NOT_RUNNING, ended.portForwardFailureReason, ended.toString())
    }

    @Test
    fun bearerTokensAndRbac() = runBlocking<Unit> {
        val admin = admin()
        for ((name, verbs) in listOf("both" to """["get","create"]""", "get-only" to """["get"]""", "create-only" to """["create"]""")) {
            admin.writer().create(
                roles.inNamespace(namespace),
                obj(
                    """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"Role","metadata":{"name":"$name"},
                    "rules":[{"apiGroups":[""],"resources":["pods"],"verbs":["get"]},
                    {"apiGroups":[""],"resources":["pods/portforward"],"verbs":$verbs}]}""",
                ),
            )
        }
        val both = client(StaticTokenCredentialSource(Secret(token(admin, "both", "Role", "both"))))
        val getOnly = client(StaticTokenCredentialSource(Secret(token(admin, "get-only", "Role", "get-only"))))
        val createOnly = client(StaticTokenCredentialSource(Secret(token(admin, "create-only", "Role", "create-only"))))
        val viewer = client(StaticTokenCredentialSource(Secret(token(admin, "viewer", "ClusterRole", "view"))))
        for (client in listOf(both, getOnly, createOnly, viewer)) eventually { runCatching { client.get(webPod) }.getOrNull() }

        eventually { runCatching { both.writer().portForward(webPod, PortForwardOptions(HTTP_PORT)) { "open" } }.getOrNull() }
        val response = both.writer().forwardLocalPort(webPod, LocalPortForwardOptions(podPort = HTTP_PORT)) { get(it.localPort, "/") }
        assertTrue(response.endsWith("hello\n"), response)

        val denied = failure(viewer, webPod)
        assertEquals(PortForwardFailureReason.FORBIDDEN, denied.portForwardFailureReason, denied.toString())

        // A WebSocket port-forward needs `get` on pods/portforward, and from 1.35 (AuthorizePodWebsocketUpgradeCreatePermission)
        // also `create`: measured with a WebSocket client on 1.37 only. Before 1.35 `get` alone is expected to work, as it
        // does for exec, but that is not measured: there either answer passes, and the output says which one came.
        val minor = admin.serverVersion().minor.trimEnd('+').toInt()
        if (minor < CREATE_NEEDED_FROM_MINOR) {
            val getAlone = runCatching { getOnly.writer().portForward(webPod, PortForwardOptions(HTTP_PORT)) { "open" } }
            val refused = (getAlone.exceptionOrNull() as? KubeException)?.portForwardFailureReason
            assertTrue(getAlone.getOrNull() == "open" || refused == PortForwardFailureReason.FORBIDDEN, "1.$minor: $getAlone")
            println("LivePortForwardTest 1.$minor: get alone on pods/portforward ${if (refused == null) "works" else "is forbidden"}")
        } else {
            assertEquals(PortForwardFailureReason.FORBIDDEN, failure(getOnly, webPod).portForwardFailureReason, "1.$minor")
        }
        assertEquals(PortForwardFailureReason.FORBIDDEN, failure(createOnly, webPod).portForwardFailureReason, "1.$minor")

        // A forbidden forward ends at its first connection.
        val ended = assertFailsWith<KubeException.Api> {
            viewer.writer().forwardLocalPort(webPod, LocalPortForwardOptions(podPort = HTTP_PORT)) { forward ->
                withContext(Dispatchers.IO) {
                    Socket(InetAddress.getByName("127.0.0.1"), forward.localPort).use { socket ->
                        socket.soTimeout = 10_000
                        socket.getInputStream().read()
                    }
                }
                delay(30.seconds)
            }
        }
        assertEquals(PortForwardFailureReason.FORBIDDEN, ended.portForwardFailureReason)

        val wrong = client(StaticTokenCredentialSource(Secret("not-a-valid-token")))
        val rejected =
            assertFailsWith<KubeException.Unauthenticated> { wrong.writer().portForward(webPod, PortForwardOptions(HTTP_PORT)) { } }
        assertEquals(UnauthenticatedReason.REJECTED, rejected.reason)
    }

    /** An HTTP/1.0 GET of [path] through the local port, read to the end: busybox httpd closes after the answer. */
    private suspend fun get(port: Int, path: String): String = withContext(Dispatchers.IO) {
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 30_000
            socket.getOutputStream().write("GET $path HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
            String(socket.getInputStream().readAllBytes(), Charsets.ISO_8859_1)
        }
    }

    private suspend fun failure(client: KubeClient, pod: ObjectRef): KubeException = try {
        client.writer().portForward(pod, PortForwardOptions(HTTP_PORT)) { connection -> connection.read() }
        fail("expected a failure")
    } catch (e: KubeException) {
        e
    }

    /** A service account bound to [roleKind] [role], and its token. */
    private suspend fun token(admin: KubeClient, name: String, roleKind: String, role: String): String {
        admin.writer().create(
            serviceAccounts.inNamespace(namespace),
            obj("""{"apiVersion":"v1","kind":"ServiceAccount","metadata":{"name":"$name"}}"""),
        )
        admin.writer().create(
            roleBindings.inNamespace(namespace),
            obj(
                """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"RoleBinding","metadata":{"name":"$name"},
                "roleRef":{"apiGroup":"rbac.authorization.k8s.io","kind":"$roleKind","name":"$role"},
                "subjects":[{"kind":"ServiceAccount","name":"$name","namespace":"$namespace"}]}""",
            ),
        )
        admin.writer().create(
            secrets.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Secret","type":"kubernetes.io/service-account-token",
                "metadata":{"name":"$name-token","annotations":{"kubernetes.io/service-account.name":"$name"}}}""",
            ),
        )
        return eventually {
            admin.get(secrets.obj("$name-token", namespace)).string("data", "token")?.let { String(Base64.getDecoder().decode(it)) }
        }
    }

    private fun KubeObject.isReady(): Boolean = condition("Ready")?.status == "True"

    private fun pod(name: String, containers: String, restartPolicy: String = "Always", gated: Boolean = false): KubeObject = obj(
        """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name"},"spec":{"terminationGracePeriodSeconds":0,
        "restartPolicy":"$restartPolicy","containers":$containers
        ${if (gated) ""","schedulingGates":[{"name":"kubekmp.example/hold"}]""" else ""}}}""",
    )

    private fun obj(json: String): KubeObject = KubeObject.parse(json)

    private suspend fun <T : Any> eventually(block: suspend () -> T?): T = withTimeout(90.seconds) {
        var value = block()
        while (value == null) {
            delay(500)
            value = block()
        }
        value
    }
}
