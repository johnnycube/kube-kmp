package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecFailureReason
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.stream.execFailureReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.io.File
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

// Pinned by digest, the digest of compatibility/samples.yaml. The compatibility workflow pulls it into the node before
// the tests (compatibility/images.sh), so no test waits for a registry.
private const val BUSYBOX = "docker.io/library/busybox:1.37@sha256:a7dbc319b1438115a207e11930dc4bb3e643dcb3ec0bdd694bb36cd8fad289ec"

// The first minor whose API server authorizes a WebSocket exec as `create` on pods/exec too, not only as `get`.
private const val CREATE_NEEDED_FROM_MINOR = 35

/**
 * The exec session against a real, throwaway cluster: exit codes, input and its end, a terminal and its resize, the
 * fallback to `v4.channel.k8s.io`, bearer tokens and RBAC, and the typed failures. Runs only when
 * `KUBEKMP_IT_KUBECONFIG` names a kubeconfig file, with the same safety as [LiveConformanceTest]: the current context
 * of that file only, a server on a loopback address only.
 *
 * Everything it creates lives in a namespace named `kubekmp-it-exec-<random>`, deleted afterwards: a pod that sleeps,
 * a pod that has ended, a pod with two containers, service accounts with and without `create` on `pods/exec`.
 *
 * Run: `KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveExecTest*'`
 */
class LiveExecTest {
    private lateinit var cluster: LiveCluster
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val namespace = "kubekmp-it-exec-" + (100_000..999_999).random()
    private val shellPod = pods.obj("shell", namespace)
    private val endedPod = pods.obj("ended", namespace)
    private val pairPod = pods.obj("pair", namespace)
    private val protocols = listOf(listOf(ChannelProtocol.V5, ChannelProtocol.V4), listOf(ChannelProtocol.V4))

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
            admin.writer().create(
                pods.inNamespace(namespace),
                pod("shell", """[{"name":"main","image":"$BUSYBOX","command":["sleep","3600"]}]"""),
            )
            admin.writer().create(
                pods.inNamespace(namespace),
                pod("ended", """[{"name":"main","image":"$BUSYBOX","command":["true"]}]""", restartPolicy = "Never"),
            )
            admin.writer().create(
                pods.inNamespace(namespace),
                pod(
                    "pair",
                    """[{"name":"one","image":"$BUSYBOX","command":["sleep","3600"]},
                    {"name":"two","image":"$BUSYBOX","command":["sleep","3600"]}]""",
                ),
            )
            eventually { admin.get(shellPod).takeIf { it.string("status", "phase") == "Running" } }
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
    fun theExitCodeAndTheOutputOfACommand() = runBlocking<Unit> {
        val client = admin()
        for (offered in protocols) {
            val failed = client.writer().execAndCollect(shellPod, ExecOptions(listOf("sh", "-c", "exit 3"), protocols = offered))
            assertEquals(3, failed.exit.code, "$offered")
            assertEquals("NonZeroExitCode", failed.exit.status.reason)
            val both = client.writer().execAndCollect(
                shellPod,
                ExecOptions(listOf("sh", "-c", "echo out; echo err >&2"), protocols = offered),
            )
            assertEquals(0, both.exit.code)
            assertEquals("out\n", both.stdout.decodeToString())
            assertEquals("err\n", both.stderr.decodeToString())
        }
        // Every supported minor (1.34 and newer) answers v5 when it is offered.
        assertEquals(
            ChannelProtocol.V5,
            client.writer().exec(shellPod, ExecOptions(listOf("true"))) {
                it.protocol.also { _ -> it.awaitExit() }
            },
        )
    }

    @Test
    fun inputIsEchoedAndItsEndReachesTheCommandUnderV5() = runBlocking<Unit> {
        val client = admin()
        val result = client.writer().execAndCollect(
            shellPod,
            ExecOptions(listOf("cat"), stdin = true),
            input = "hello\nworld\n".encodeToByteArray(),
        )
        assertEquals(0, result.exit.code)
        assertEquals("hello\nworld\n", result.stdout.decodeToString())

        // v4 has no end of input: the command must not wait for it.
        val v4 = client.writer().exec(
            shellPod,
            ExecOptions(listOf("head", "-n", "1"), stdin = true, protocols = listOf(ChannelProtocol.V4)),
        ) { session ->
            val output = Transcript(this, session)
            session.write("echoed\n".encodeToByteArray())
            output.await("echoed\n")
            assertEquals(false, session.closeStdin())
            session.awaitExit()
        }
        assertEquals(0, v4.code)
    }

    @Test
    fun aTerminalFollowsItsSize() = runBlocking<Unit> {
        val client = admin()
        for (offered in protocols) {
            val options = ExecOptions(listOf("sh"), stdin = true, tty = true, terminalSize = TerminalSize(100, 30), protocols = offered)
            val exit = client.writer().exec(shellPod, options) { session ->
                val output = Transcript(this, session)
                output.await("# ")
                output.await("30 100", typing = "stty size\n")
                session.resize(TerminalSize(120, 40))
                output.await("40 120", typing = "stty size\n")
                session.write("exit 7\n".encodeToByteArray())
                session.awaitExit()
            }
            assertEquals(7, exit.code, "$offered")
        }
    }

    @Test
    fun leavingTheBlockEndsTheSession() = runBlocking<Unit> {
        val client = admin()
        client.writer().exec(shellPod, ExecOptions(listOf("sh"), stdin = true, tty = true)) { session ->
            session.write("echo ready\n".encodeToByteArray())
            Transcript(this, session).await("ready")
        }
        assertEquals(0, client.writer().execAndCollect(shellPod, ExecOptions(listOf("true"))).exit.code)
    }

    @Test
    fun failuresAreTyped() = runBlocking<Unit> {
        val client = admin()
        for (offered in protocols) {
            fun options(
                command: String = "true",
                container: String? = null,
            ) = ExecOptions(listOf(command), container = container, protocols = offered)
            assertEquals(ExecFailureReason.POD_NOT_FOUND, failure(client, pods.obj("missing", namespace), options()).execFailureReason)
            assertEquals(ExecFailureReason.UNKNOWN_CONTAINER, failure(client, shellPod, options(container = "nope")).execFailureReason)
            assertEquals(ExecFailureReason.CONTAINER_NAME_REQUIRED, failure(client, pairPod, options()).execFailureReason)
            val ended = failure(client, endedPod, options())
            assertEquals(ExecFailureReason.CONTAINER_NOT_RUNNING, ended.execFailureReason, "$offered: $ended")
            val missing = failure(client, shellPod, options(command = "no-such-command"))
            assertEquals(ExecFailureReason.COMMAND_NOT_FOUND, missing.execFailureReason, "$offered: $missing")
        }
    }

    @Test
    fun bearerTokensAndRbac() = runBlocking<Unit> {
        val admin = admin()
        admin.writer().create(
            roles.inNamespace(namespace),
            obj(
                """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"Role","metadata":{"name":"exec"},
                "rules":[{"apiGroups":[""],"resources":["pods"],"verbs":["get"]},
                {"apiGroups":[""],"resources":["pods/exec"],"verbs":["get","create"]}]}""",
            ),
        )
        for ((name, verbs) in listOf("get-only" to """["get"]""", "create-only" to """["create"]""")) {
            admin.writer().create(
                roles.inNamespace(namespace),
                obj(
                    """{"apiVersion":"rbac.authorization.k8s.io/v1","kind":"Role","metadata":{"name":"$name"},
                    "rules":[{"apiGroups":[""],"resources":["pods"],"verbs":["get"]},
                    {"apiGroups":[""],"resources":["pods/exec"],"verbs":$verbs}]}""",
                ),
            )
        }
        val operator = token(admin, "operator", "Role", "exec")
        val viewer = token(admin, "viewer", "ClusterRole", "view")
        val getOnly = client(StaticTokenCredentialSource(Secret(token(admin, "get-only", "Role", "get-only"))))
        val createOnly = client(StaticTokenCredentialSource(Secret(token(admin, "create-only", "Role", "create-only"))))

        val allowed = client(StaticTokenCredentialSource(Secret(operator)))
        eventually { runCatching { allowed.writer().execAndCollect(shellPod, ExecOptions(listOf("true"))) }.getOrNull() }
        assertEquals(5, allowed.writer().execAndCollect(shellPod, ExecOptions(listOf("sh", "-c", "exit 5"))).exit.code)

        val denied = client(StaticTokenCredentialSource(Secret(viewer)))
        eventually { runCatching { denied.get(shellPod) }.getOrNull() }
        val forbidden = failure(denied, shellPod, ExecOptions(listOf("true")))
        assertEquals(ExecFailureReason.FORBIDDEN, forbidden.execFailureReason, forbidden.toString())
        assertTrue("pods/exec" in (forbidden as KubeException.Api).status.message.orEmpty())

        // A WebSocket exec needs `get` on pods/exec, and from 1.35 (AuthorizePodWebsocketUpgradeCreatePermission) also
        // `create`: measured with curl on 1.34 and 1.37.
        val minor = admin.serverVersion().minor.trimEnd('+').toInt()
        eventually { runCatching { getOnly.get(shellPod) }.getOrNull() }
        eventually { runCatching { createOnly.get(shellPod) }.getOrNull() }
        if (minor < CREATE_NEEDED_FROM_MINOR) {
            assertEquals(
                0,
                getOnly.writer().execAndCollect(shellPod, ExecOptions(listOf("true"))).exit.code,
                "1.$minor: get alone suffices",
            )
        } else {
            assertEquals(ExecFailureReason.FORBIDDEN, failure(getOnly, shellPod, ExecOptions(listOf("true"))).execFailureReason, "1.$minor")
        }
        assertEquals(ExecFailureReason.FORBIDDEN, failure(createOnly, shellPod, ExecOptions(listOf("true"))).execFailureReason, "1.$minor")

        val wrong = client(StaticTokenCredentialSource(Secret("not-a-valid-token")))
        val rejected =
            assertFailsWith<KubeException.Unauthenticated> { wrong.writer().exec(shellPod, ExecOptions(listOf("true"))) { it.awaitExit() } }
        assertEquals(UnauthenticatedReason.REJECTED, rejected.reason)
    }

    /** The failure of an exec, before the session or from [ExecSession.awaitExit]: where it comes depends on the protocol. */
    private suspend fun failure(client: KubeClient, pod: ObjectRef, options: ExecOptions): KubeException = try {
        val exit = client.writer().exec(pod, options) { it.awaitExit() }
        fail("expected a failure, got exit ${exit.code}")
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

    /**
     * Collects the output of a session in the background; [await] waits for a text in it, and a failure shows the
     * output. The server applies a terminal size asynchronously, the initial one too: in about one v5 session of
     * eight a `stty size` typed at once still printed `0 0`, and the size arrived a moment later (the shell redrew
     * its prompt then); no input was lost. So the terminal test waits for the prompt and then types its command
     * again every second until the size it expects shows. A size that never arrives still fails.
     */
    private class Transcript(scope: CoroutineScope, private val session: ExecSession) {
        private val text = StringBuffer()

        init {
            scope.launch { session.output.collect { text.append(it.data.decodeToString()) } }
        }

        suspend fun await(expected: String, typing: String? = null) {
            withTimeoutOrNull(20.seconds) {
                var waited = 0
                while (expected !in text) {
                    if (typing != null && waited % RETYPE_TICKS == 0) session.write(typing.encodeToByteArray())
                    delay(50)
                    waited++
                }
            } ?: fail("No \"$expected\" in the output within 20 seconds: \"$text\"")
        }

        private companion object {
            /** Ticks of 50 ms between two retypes: one second. */
            const val RETYPE_TICKS = 20
        }
    }

    private fun pod(name: String, containers: String, restartPolicy: String = "Always"): KubeObject = obj(
        """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name"},"spec":{"terminationGracePeriodSeconds":0,
        "restartPolicy":"$restartPolicy","containers":$containers}}""",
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
