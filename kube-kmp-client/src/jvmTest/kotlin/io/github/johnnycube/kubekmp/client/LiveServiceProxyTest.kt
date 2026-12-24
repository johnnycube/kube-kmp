package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private val services = ResourceRef(GroupVersionResource("", "v1", "services"), namespaced = true)
private val namespaces = ResourceRef(GroupVersionResource("", "v1", "namespaces"), namespaced = false)
private val secrets = ResourceRef(GroupVersionResource("", "v1", "secrets"), namespaced = true)
private val serviceAccounts = ResourceRef(GroupVersionResource("", "v1", "serviceaccounts"), namespaced = true)
private val roles = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "roles"), namespaced = true)
private val roleBindings = ResourceRef(GroupVersionResource("rbac.authorization.k8s.io", "v1", "rolebindings"), namespaced = true)

// The image of LivePortForwardTest, pinned by the same digest; its httpd serves files and CGI scripts.
private const val BUSYBOX = "docker.io/library/busybox:1.37@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec"
private const val HTTP_PORT = 8080
private const val BIG_BYTES = 1024 * 1024

/**
 * `KubeClient.serviceProxyGet` against a real, throwaway cluster: a busybox httpd behind a Service, read through the API
 * server's proxy by port name and number, with a query and an encoded path; a large answer above the request's limit; the
 * workload's 404 and redirect; a missing Service, a missing port, a Service without endpoints and one whose endpoint does
 * not listen; and RBAC: `get` on `services/proxy` is needed, the `view` role has none. Runs only when
 * `KUBEKMP_IT_KUBECONFIG` names a kubeconfig file, with the same safety as [LiveConformanceTest].
 *
 * Everything it creates lives in a namespace named `kubekmp-it-sp-<random>`, deleted afterwards.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/throwaway.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveServiceProxyTest*'`
 */
class LiveServiceProxyTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-sp-" + (100_000..999_999).random()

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
            // index.html, a 1 MiB file, a directory (httpd redirects /sub to /sub/) and a CGI script that echoes
            // the path after it and the query.
            val serve = "mkdir -p /www/sub /www/cgi-bin && echo hello > /www/index.html && echo below > /www/sub/index.html && " +
                "head -c $BIG_BYTES /dev/zero > /www/big && echo '#!/bin/sh' > /www/cgi-bin/echo && " +
                // In JSON: echo "$PATH_INFO?$QUERY_STRING".
                "echo 'echo Content-Type: text/plain; echo; echo \\\"\$PATH_INFO?\$QUERY_STRING\\\"' >> /www/cgi-bin/echo && " +
                "chmod +x /www/cgi-bin/echo && exec httpd -f -p $HTTP_PORT -h /www"
            admin.writer().create(
                pods.inNamespace(namespace),
                obj(
                    """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"web","labels":{"app":"web"}},
                    "spec":{"terminationGracePeriodSeconds":0,"containers":[{"name":"main","image":"$BUSYBOX",
                    "command":["sh","-c","$serve"],"readinessProbe":{"tcpSocket":{"port":$HTTP_PORT},"periodSeconds":1}}]}}""",
                ),
            )
            service(admin, "web", "app", "web", """[{"name":"http","port":80,"targetPort":$HTTP_PORT}]""")
            service(admin, "empty", "app", "nobody", """[{"name":"http","port":80,"targetPort":$HTTP_PORT}]""")
            service(admin, "deaf", "app", "web", """[{"name":"http","port":80,"targetPort":9}]""")
            service(admin, "plain", "app", "web", """[{"port":80,"targetPort":$HTTP_PORT}]""")
            eventually { admin.get(pods.obj("web", namespace)).takeIf { it.condition("Ready")?.status == "True" } }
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

    private fun web(
        path: String = "/",
        query: List<Pair<String, String>> = emptyList(),
        port: String? = "http",
        maxBodyBytes: Long = ServiceProxyGet.DEFAULT_MAX_BODY_BYTES,
    ) = ServiceProxyGet.of(namespace, "web", path, query, port = port, maxBodyBytes = maxBodyBytes)

    @Test
    fun theWorkloadAnswersThroughTheProxy() = runBlocking<Unit> {
        val admin = admin()
        // The endpoints follow the pod's readiness a moment later.
        val root = eventually { runCatching { admin.serviceProxyGet(web()) }.getOrNull() }
        assertEquals(200, root.status)
        assertEquals("hello\n", root.text())
        assertEquals("hello\n", admin.serviceProxyGet(web(port = "80")).text())
        // Without a port the API server looks for an unnamed one: a Service whose only port has no name.
        assertEquals("hello\n", admin.serviceProxyGet(ServiceProxyGet.of(namespace, "plain")).text())
        // With a scheme: `http:web:http`, and without port `http:plain:`, which the API server reads as scheme, name
        // and an empty port (two parts, `http:plain`, would be Service `http` with port `plain`).
        assertEquals("hello\n", admin.serviceProxyGet(ServiceProxyGet.of(namespace, "web", port = "http", scheme = "http")).text())
        assertEquals("hello\n", admin.serviceProxyGet(ServiceProxyGet.of(namespace, "plain", scheme = "http")).text())
        assertEquals("below\n", admin.serviceProxyGet(web("/sub/")).text())

        // The path after the script and the query arrive as sent: encoded by the library, decoded by the workload.
        val echoed = admin.serviceProxyGet(web("/cgi-bin/echo/a b", listOf("query" to "up{job=\"x\"} & 1", "time" to "2"))).text()
        println("LiveServiceProxyTest: CGI saw ${echoed.trim()}")
        assertTrue(echoed.startsWith("/a"), echoed)
        assertTrue("query=up%7Bjob%3D%22x%22%7D%20%26%201&time=2" in echoed, echoed)

        val big = admin.serviceProxyGet(web("/big", maxBodyBytes = 2L * BIG_BYTES))
        assertEquals(BIG_BYTES, big.body.size)
        val tooLarge = assertFailsWith<KubeException.Transport> { admin.serviceProxyGet(web("/big", maxBodyBytes = 1_000)) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.BODY, 1_000), tooLarge.failure)
    }

    @Test
    fun theWorkloadsOwnAnswersAndTheApiServersFailures() = runBlocking<Unit> {
        val admin = admin()
        eventually { runCatching { admin.serviceProxyGet(web()) }.getOrNull() }

        val missingPath = assertFailsWith<KubeException.Api> { admin.serviceProxyGet(web("/nothing-here")) }
        assertEquals(404, missingPath.code)
        assertNull(missingPath.serviceProxyFailure, missingPath.toString())

        val redirect = assertFailsWith<KubeException.Transport> { admin.serviceProxyGet(web("/sub")) }
        assertEquals(TransportFailure.RedirectRefused, redirect.failure)

        val missing = ServiceProxyGet.of(namespace, "missing")
        val failures = listOf(
            ServiceProxyFailure.SERVICE_NOT_FOUND to ServiceProxyGet.of(namespace, "missing", port = "80"),
            // Without a port number it depends on the API server: 1.37 looks up endpoints only and finds none, 1.34 to 1.36
            // answer that the Service is not found.
            ServiceProxyFailure.NO_ENDPOINTS to missing,
            ServiceProxyFailure.PORT_NOT_FOUND to web(port = "81"),
            // Without a port, a Service whose ports all have names has no endpoint for it.
            ServiceProxyFailure.NO_ENDPOINTS to web(port = null),
            // A port name the Service lacks is looked up among its endpoints, as one no endpoint has.
            ServiceProxyFailure.NO_ENDPOINTS to web(port = "metrics"),
            ServiceProxyFailure.NO_ENDPOINTS to ServiceProxyGet.of(namespace, "empty"),
            ServiceProxyFailure.UNREACHABLE to ServiceProxyGet.of(namespace, "deaf", port = "http"),
        )
        // Every answer is read before the test fails: another version of the API server may differ in more than one.
        val wrong = failures.mapNotNull { (expected, request) ->
            val error = eventually {
                val e = assertFailsWith<KubeException.Api> { admin.serviceProxyGet(request) }
                // The deaf Service has endpoints only once the pod is ready for it, as for web.
                e.takeUnless { expected == ServiceProxyFailure.UNREACHABLE && e.serviceProxyFailure == ServiceProxyFailure.NO_ENDPOINTS }
            }
            println("LiveServiceProxyTest: $request -> ${error.code} ${error.status.reason}: ${error.status.message}")
            val found = error.serviceProxyFailure
            val right = found == expected || (request === missing && found == ServiceProxyFailure.SERVICE_NOT_FOUND)
            if (right) null else "$request: expected $expected, found $found: $error"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun itNeedsGetOnServicesProxy() = runBlocking<Unit> {
        val admin = admin()
        eventually { runCatching { admin.serviceProxyGet(web()) }.getOrNull() }
        admin.writer().create(
            roles.inNamespace(namespace),
            obj(
                """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"Role","metadata":{"name":"proxy"},
                "rules":[{"apiGroups":[""],"resources":["services/proxy"],"verbs":["get"]}]}""",
            ),
        )
        val proxy = client(StaticTokenCredentialSource(Secret(token(admin, "proxy", "Role", "proxy"))))
        val viewer = client(StaticTokenCredentialSource(Secret(token(admin, "viewer", "ClusterRole", "view"))))
        val answer = eventually { runCatching { proxy.serviceProxyGet(web()) }.getOrNull() }
        assertEquals("hello\n", answer.text())
        eventually { runCatching { viewer.get(services.obj("web", namespace)) }.getOrNull() }
        val denied = assertFailsWith<KubeException.Api> { viewer.serviceProxyGet(web()) }
        assertTrue(denied.isForbidden, denied.toString())
        assertNull(denied.serviceProxyFailure)
    }

    private suspend fun service(admin: KubeClient, name: String, key: String, value: String, ports: String) {
        admin.writer().create(
            services.inNamespace(namespace),
            obj(
                """{"apiVersion":"v1","kind":"Service","metadata":{"name":"$name"},
                "spec":{"selector":{"$key":"$value"},"ports":$ports}}""",
            ),
        )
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
