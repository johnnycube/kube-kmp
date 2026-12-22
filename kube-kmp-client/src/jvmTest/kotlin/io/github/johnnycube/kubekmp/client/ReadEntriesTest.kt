package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.client.informer.Informer
import io.github.johnnycube.kubekmp.client.informer.InformerSource
import io.github.johnnycube.kubekmp.client.informer.KubeObjectIdentity
import io.github.johnnycube.kubekmp.client.informer.ObjectSource
import io.github.johnnycube.kubekmp.client.informer.TableRowIdentity
import io.github.johnnycube.kubekmp.client.informer.TableSource
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.informer.tableInformer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val configMaps = ResourceRef(GroupVersionResource("", "v1", "configmaps"), namespaced = true)
private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
private const val C = "Lio/github/johnnycube/kubekmp/client/"
private const val CORE = "Lio/github/johnnycube/kubekmp/core/"
private const val CONT = "Lkotlin/coroutines/Continuation;"

/**
 * Every entry that api/public-api.txt lists as READ is called here against a local TLS server, with a client of its
 * own over kube-kmp's OkHttp engine, and may send only reads: a GET without `Upgrade` that reaches no exec, attach,
 * port-forward or proxy, or a POST to one of the three self-subject review paths; the entries of `serviceProxyGet`
 * also a GET through the proxy of a Service, and nothing else that names a proxy. Anything else fails, whatever
 * entry sends it and whatever method the API server adds later. ClientWritesApiTest ties public-api.txt to the dumps,
 * so a new public entry that may reach the network is called here, or this test fails.
 *
 * The calls are keyed by class, name and JVM parameters, so an overload of a read is an entry of its own; only the
 * `$default` variant and the DefaultImpls copy of an entry fold into it.
 */
class ReadEntriesTest {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()
    private val received = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer().apply {
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        // Every request is recorded and answered 404, as by a server without the resource: only what was sent counts.
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                return MockResponse.Builder().code(404).addHeader("Content-Type", "application/json")
                    .body("""{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"NotFound","code":404}""").build()
            }
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    private val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
    private val connection by lazy {
        ClusterConnection(
            ServerEndpoint.parse("https://localhost:${server.port}"),
            TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
            StaticTokenCredentialSource(Secret("token-1")),
        )
    }

    @AfterTest
    fun stop() {
        runBlocking { engines.close() }
        server.close()
    }

    private class Call(val sends: Boolean, val run: suspend (KtorKubeClient) -> Unit, val throughServiceProxy: Boolean = false)

    private fun reads(run: suspend (KtorKubeClient) -> Unit) = Call(sends = true, run)

    private fun quiet(run: suspend (KtorKubeClient) -> Unit) = Call(sends = false, run)

    /** A read that may also GET through the proxy of a Service. */
    private fun readsThroughServiceProxy(run: suspend (KtorKubeClient) -> Unit) = Call(sends = true, run, throughServiceProxy = true)

    private val prometheus = ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "up"), port = "9090")

    /** Collects [this] until the server got a request, or for a while: a flow that reads must read when collected. */
    private suspend fun Flow<*>.drain() {
        withTimeoutOrNull(5.seconds) { first { received.isNotEmpty() } }
    }

    private val web = configMaps.obj("web", "shop")
    private val shop = configMaps.inNamespace("shop")
    private val configMap = KubeObject.parse("""{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"web","namespace":"shop"}}""")
    private val review = KubeObject.parse("""{"apiVersion":"authorization.k8s.io/v1","kind":"SelfSubjectAccessReview","spec":{}}""")

    private fun spec() = EngineSpec(
        TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
        KubeClientConfig().transport.timeouts,
        KubeClientConfig().transport.limits,
    )

    /** A loopback listener with one accepted socket, for the entries of the loopback ports, which reach no server. */
    private suspend fun loopback(use: suspend (LoopbackListener, LocalSocket) -> Unit) {
        val listener = JvmLoopbackListener.bind(LoopbackAddress.IPV4, 0, 1, Dispatchers.IO)
        try {
            coroutineScope {
                val peer = async(Dispatchers.IO) { Socket("127.0.0.1", listener.localPort).apply { getOutputStream().write(1) } }
                val socket = listener.accept()
                try {
                    use(listener, socket)
                } finally {
                    socket.close()
                    peer.await().close()
                }
            }
        } finally {
            listener.close()
        }
    }

    /** One call per READ entry, keyed as [readKeys] keys the lines of public-api.txt. */
    private val calls: Map<String, Call> = mapOf(
        "KubeClient.close ()" to quiet { (it as KubeClient).close() },
        "KubeClient.discovery ($CONT)" to reads { (it as KubeClient).discovery() },
        "KubeClient.get (${CORE}ObjectRef;${C}GetOptions;$CONT)" to reads { (it as KubeClient).get(web) },
        "KubeClient.getRaw (${C}RawGet;$CONT)" to reads { (it as KubeClient).getRaw(RawGet.of(listOf("openapi", "v3"))) },
        "KubeClient.list (${CORE}CollectionRef;${C}ListOptions;$CONT)" to reads { (it as KubeClient).list(shop) },
        "KubeClient.listTable (${CORE}CollectionRef;${C}ListOptions;${C}TableOptions;$CONT)" to reads {
            (it as KubeClient).listTable(shop)
        },
        "KubeClient.logs (${CORE}ObjectRef;${C}LogOptions;)" to reads { (it as KubeClient).logs(pods.obj("web", "shop")).drain() },
        "KubeClient.review (${C}ReviewResource;${CORE}KubeObject;$CONT)" to reads { c ->
            for (resource in ReviewResource.entries) (c as KubeClient).review(resource, review)
        },
        "KubeClient.serverVersion ($CONT)" to reads { (it as KubeClient).serverVersion() },
        "KubeClient.serviceProxyGet (${C}ServiceProxyGet;$CONT)" to
            readsThroughServiceProxy { (it as KubeClient).serviceProxyGet(prometheus) },
        "KubeClient.watch (${CORE}CollectionRef;${C}WatchOptions;)" to reads { (it as KubeClient).watch(shop).drain() },
        "KubeClient.watchTable (${CORE}CollectionRef;${C}WatchOptions;${C}TableOptions;)" to
            reads { (it as KubeClient).watchTable(shop).drain() },
        "KtorKubeClient.<init> (Lio/github/johnnycube/kubekmp/transport/ClusterConnection;Lio/ktor/client/engine/HttpClientEngine;" +
            "${C}KubeClientConfig;Lkotlin/random/Random;${C}HttpEventListener;)" to quiet {
                KtorKubeClient(connection, engines.tls.engineFor(spec())).close()
            },
        "KtorKubeClient.close ()" to quiet { it.close() },
        "KtorKubeClient.discovery ($CONT)" to reads { it.discovery() },
        "KtorKubeClient.get (${CORE}ObjectRef;${C}GetOptions;$CONT)" to reads { it.get(web, GetOptions()) },
        "KtorKubeClient.getDiscoveryCache ()" to quiet { it.discoveryCache },
        "KtorKubeClient.getRaw (${C}RawGet;$CONT)" to reads { it.getRaw(RawGet.of(web)) },
        "KtorKubeClient.list (${CORE}CollectionRef;${C}ListOptions;$CONT)" to reads { it.list(shop, ListOptions()) },
        "KtorKubeClient.listTable (${CORE}CollectionRef;${C}ListOptions;${C}TableOptions;$CONT)" to
            reads { it.listTable(shop, ListOptions(), TableOptions()) },
        "KtorKubeClient.logs (${CORE}ObjectRef;${C}LogOptions;)" to
            reads { it.logs(pods.obj("web", "shop"), LogOptions(follow = true)).drain() },
        "KtorKubeClient.review (${C}ReviewResource;${CORE}KubeObject;$CONT)" to
            reads { it.review(ReviewResource.SELF_SUBJECT_REVIEWS, review) },
        "KtorKubeClient.serverVersion ($CONT)" to reads { it.serverVersion() },
        "KtorKubeClient.serviceProxyGet (${C}ServiceProxyGet;$CONT)" to readsThroughServiceProxy { it.serviceProxyGet(prometheus) },
        "KtorKubeClient.toString ()" to quiet { it.toString() },
        "KtorKubeClient.watch (${CORE}CollectionRef;${C}WatchOptions;)" to reads { it.watch(shop, WatchOptions()).drain() },
        "KtorKubeClient.watchTable (${CORE}CollectionRef;${C}WatchOptions;${C}TableOptions;)" to
            reads { it.watchTable(shop, WatchOptions(), TableOptions()).drain() },
        "KubeClientKt.listAll (${C}KubeClient;${CORE}CollectionRef;${C}ListOptions;I$CONT)" to reads { it.listAll(shop) },
        "KubeClients.create (Lio/github/johnnycube/kubekmp/transport/ClusterConnection;${C}KubeEngines;${C}KubeClientConfig;" +
            "${C}HttpEventListener;Lkotlin/random/Random;$CONT)" to quiet { KubeClients.create(connection, engines).close() },
        "KubeEngines.<init> (Lio/github/johnnycube/kubekmp/transport/EnginePool;Lio/github/johnnycube/kubekmp/transport/EnginePool;)" to
            quiet { KubeEngines(EnginePool(OkHttpEngineFactory())).close() },
        "KubeEngines.close ($CONT)" to quiet { KubeEngines(EnginePool(OkHttpEngineFactory())).close() },
        "KubeEngines.getPlainHttp ()" to quiet { engines.plainHttp },
        "KubeEngines.getTls ()" to quiet { engines.tls },
        "DefaultDiscoveryCache.<init> (${C}DiscoveryFetcher;JLkotlin/time/TimeSource;)" to quiet {
            DefaultDiscoveryCache(fetcher = { _, _, _ -> DiscoveryFetch.NotModified })
        },
        "DefaultDiscoveryCache.index ($CONT)" to reads { (it.discoveryCache as DefaultDiscoveryCache).index() },
        "DefaultDiscoveryCache.invalidate ($CONT)" to quiet { (it.discoveryCache as DefaultDiscoveryCache).invalidate() },
        "DefaultDiscoveryCache.refresh ($CONT)" to reads { (it.discoveryCache as DefaultDiscoveryCache).refresh() },
        "DefaultDiscoveryCache.resolve (Ljava/lang/String;$CONT)" to
            reads { (it.discoveryCache as DefaultDiscoveryCache).resolve("deploy") },
        "DiscoveryCache.index ($CONT)" to reads { it.discoveryCache.index() },
        "DiscoveryCache.invalidate ($CONT)" to quiet { it.discoveryCache.invalidate() },
        "DiscoveryCache.refresh ($CONT)" to reads { it.discoveryCache.refresh() },
        "DiscoveryCache.resolve (Ljava/lang/String;$CONT)" to reads { it.discoveryCache.resolve("deploy") },
        // The client's own fetcher is internal; its cache is how it fetches.
        "DiscoveryFetcher.fetch (Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;$CONT)" to reads { it.discoveryCache.refresh() },
        "LocalSocket.close ()" to quiet { loopback { _, socket -> socket.close() } },
        "LocalSocket.read ([B$CONT)" to quiet { loopback { _, socket -> socket.read(ByteArray(1)) } },
        "LocalSocket.write ([B$CONT)" to quiet { loopback { _, socket -> socket.write(byteArrayOf(1)) } },
        "LoopbackListener.accept ($CONT)" to quiet { loopback { _, _ -> } },
        "LoopbackListener.close ()" to quiet { loopback { listener, _ -> listener.close() } },
        "LoopbackListener.getAddress ()" to quiet { loopback { listener, _ -> listener.address } },
        "LoopbackListener.getLocalPort ()" to quiet { loopback { listener, _ -> listener.localPort } },
        "informer/Informer.<init> (${C}informer/InformerSource;${C}informer/ItemIdentity;" +
            "${C}informer/InformerOptions;Lkotlin/random/Random;)" to
            quiet {
                Informer(ObjectSource(it, shop), KubeObjectIdentity)
                Informer(TableSource(it, shop), TableRowIdentity)
            },
        "informer/Informer.getSnapshots ()" to reads { Informer(ObjectSource(it, shop), KubeObjectIdentity).snapshots.drain() },
        "informer/InformerKt.informer (${C}KubeClient;${CORE}CollectionRef;${C}informer/InformerOptions;Lkotlin/random/Random;)" to
            reads { it.informer(shop).snapshots.drain() },
        "informer/InformerKt.tableInformer (${C}KubeClient;${CORE}CollectionRef;${C}informer/InformerOptions;Lkotlin/random/Random;)" to
            reads { it.tableInformer(shop).snapshots.drain() },
        "informer/InformerSource.list (${C}ListOptions;$CONT)" to
            reads { (ObjectSource(it, shop) as InformerSource<*>).list(ListOptions()) },
        "informer/InformerSource.watch (${C}WatchOptions;)" to
            reads { (TableSource(it, shop) as InformerSource<*>).watch(WatchOptions()).drain() },
        "informer/ObjectSource.<init> (${C}KubeClient;${CORE}CollectionRef;)" to quiet { ObjectSource(it, shop) },
        "informer/ObjectSource.list (${C}ListOptions;$CONT)" to reads { ObjectSource(it, shop).list(ListOptions()) },
        "informer/ObjectSource.watch (${C}WatchOptions;)" to reads { ObjectSource(it, shop).watch(WatchOptions()).drain() },
        "informer/TableSource.<init> (${C}KubeClient;${CORE}CollectionRef;)" to quiet { TableSource(it, shop) },
        "informer/TableSource.list (${C}ListOptions;$CONT)" to reads { TableSource(it, shop).list(ListOptions()) },
        "informer/TableSource.watch (${C}WatchOptions;)" to reads { TableSource(it, shop).watch(WatchOptions()).drain() },
    )

    @Test
    fun everyReadEntryIsCalledHere() {
        assertEquals(readKeys(publicApi()), calls.keys, "the READ entries of api/public-api.txt and the calls of this test")
    }

    @Test
    fun everyReadEntrySendsOnlyReads() = runBlocking {
        for ((entry, call) in calls) {
            val sent = record(call)
            assertEquals(emptyList(), offending(sent, call.throughServiceProxy), "$entry sent what is not a read")
            if (call.sends) {
                assertTrue(sent.isNotEmpty(), "$entry reached the server")
            } else {
                assertEquals(
                    emptyList(),
                    sent.map {
                        it.describe()
                    },
                    entry,
                )
            }
        }
    }

    @Test
    fun theRulesSeeAWrite() = runBlocking<Unit> {
        // The review's C3 shape, a read-looking extension that writes: whatever its name, the request gives it away.
        val tidyUp = reads { it.writer().delete(web) }
        assertEquals(listOf("DELETE /api/v1/namespaces/shop/configmaps/web"), offending(record(tidyUp)))
        // Its blocking variant, and one in a Flow.
        val blocking = reads { c -> withContext(Dispatchers.IO) { runBlocking { c.writer().create(shop, configMap) } } }
        assertEquals(listOf("POST /api/v1/namespaces/shop/configmaps"), offending(record(blocking)))
        val flowing = reads { c -> flow { emit(c.writer().patch(web, Patch.Merge("{}"))) }.drain() }
        assertEquals(listOf("PATCH /api/v1/namespaces/shop/configmaps/web"), offending(record(flowing)))
        // The upgrades.
        val exec = reads { it.writer().exec(pods.obj("web", "shop"), ExecOptions(listOf("true"))) { } }
        assertTrue(offending(record(exec)).single().startsWith("GET /api/v1/namespaces/shop/pods/web/exec?"))
        val forward = reads { it.writer().portForward(pods.obj("web", "shop"), PortForwardOptions(8080)) { } }
        assertEquals(listOf("GET /api/v1/namespaces/shop/pods/web/portforward?ports=8080"), offending(record(forward)))

        // The review's overload of a read, `get(ref, fresh: Boolean)`: an entry of its own, so it needs a call here.
        val overload = "READ   KubeClient.get (${CORE}ObjectRef;ZLkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        val withOverload = readKeys(publicApi() + overload)
        assertEquals(setOf("KubeClient.get (${CORE}ObjectRef;Z$CONT)"), withOverload - calls.keys)
        // Its $default variant and DefaultImpls copy fold into it, and into nothing else.
        val variants = listOf(
            "READ   KubeClient.get\$default (${C}KubeClient;${CORE}ObjectRef;ZLkotlin/coroutines/Continuation;ILjava/lang/Object;)Ljava/lang/Object;",
            "READ   KubeClient\$DefaultImpls.get\$default (${C}KubeClient;${CORE}ObjectRef;ZLkotlin/coroutines/Continuation;ILjava/lang/Object;)Ljava/lang/Object;",
        )
        assertEquals(withOverload, readKeys(publicApi() + overload + variants))
    }

    /** The lines of api/public-api.txt. */
    private fun publicApi(): List<String> =
        File(System.getProperty("kubekmp.client.apiDir") ?: fail("kubekmp.client.apiDir is not set")).resolve("public-api.txt").readLines()

    /** What [call] sent to the server, each with a client of its own. */
    private suspend fun record(call: Call): List<RecordedRequest> {
        val client = KubeClients.create(connection, engines)
        received.clear()
        try {
            withTimeout(20.seconds) { call.run(client) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The 404s, or what a write makes of them: only what was sent counts here.
        } finally {
            client.close()
        }
        return received.toList()
    }

    private fun RecordedRequest.describe() = "$method $target"

    /** The requests that are not reads; with [throughServiceProxy] a GET through the proxy of a Service is one. */
    private fun offending(requests: List<RecordedRequest>, throughServiceProxy: Boolean = false) = requests.filterNot { request ->
        val path = request.target.substringBefore('?')
        val segments = path.split('/').filter { it.isNotEmpty() }
        val serviceProxy = throughServiceProxy && segments.size >= 7 && segments.take(3) == listOf("api", "v1", "namespaces") &&
            segments[4] == "services" && segments[6] == "proxy" && segments.drop(7).none { it in NOT_READ || it == ".." }
        val reachesInto = !serviceProxy && segments.any { it in NOT_READ }
        when (request.method) {
            "GET" -> request.headers["Upgrade"] == null && !reachesInto
            "POST" -> path in REVIEW_PATHS && request.target == path
            else -> false
        }
    }.map { it.describe() }

    private companion object {
        val NOT_READ = setOf("exec", "attach", "portforward", "proxy")
        val REVIEW_PATHS = setOf(
            "/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
            "/apis/authorization.k8s.io/v1/selfsubjectrulesreviews",
            "/apis/authentication.k8s.io/v1/selfsubjectreviews",
        )

        /**
         * The READ entries of [lines], as `Class.name (parameters)`: a `$default` entry and a DefaultImpls copy fold into
         * their entry (the owner, the default mask and the marker left out), a constructor with defaults into its
         * constructor. Every other difference of parameters is an entry of its own.
         */
        fun readKeys(lines: List<String>): Set<String> = lines.filter { it.startsWith("READ ") }.map { line ->
            val entry = line.removePrefix("READ").trim()
            var cls = entry.substringBefore(' ').substringBeforeLast('.')
            var name = entry.substringBefore(' ').substringAfterLast('.')
            var params = entry.substringAfter(' ').substringAfter('(').substringBeforeLast(')')
            val defaultImpls = cls.endsWith("\$DefaultImpls")
            cls = cls.removeSuffix("\$DefaultImpls")
            if (name.endsWith("\$default")) {
                name = name.removeSuffix("\$default")
                params = params.replace(Regex("I+Ljava/lang/Object;$"), "")
                val owner = "L${C.removePrefix("L")}$cls;"
                if ((defaultImpls || !cls.endsWith("Kt")) && params.startsWith(owner)) params = params.removePrefix(owner)
            }
            if (name == "<init>") params = params.replace(Regex("I*Lkotlin/jvm/internal/DefaultConstructorMarker;$"), "")
            "$cls.$name ($params)"
        }.toSet()
    }
}
