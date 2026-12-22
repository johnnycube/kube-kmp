@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.client.ApiResourceInfo
import io.github.johnnycube.kubekmp.client.ApiSubresource
import io.github.johnnycube.kubekmp.client.ApplyOptions
import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DefaultDiscoveryCache
import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.DiscoveryCache
import io.github.johnnycube.kubekmp.client.DiscoveryDocument
import io.github.johnnycube.kubekmp.client.DiscoveryDocuments
import io.github.johnnycube.kubekmp.client.DiscoveryFetch
import io.github.johnnycube.kubekmp.client.DiscoveryFetcher
import io.github.johnnycube.kubekmp.client.DiscoveryIndex
import io.github.johnnycube.kubekmp.client.ExecResult
import io.github.johnnycube.kubekmp.client.FieldValidation
import io.github.johnnycube.kubekmp.client.GetOptions
import io.github.johnnycube.kubekmp.client.HttpEvent
import io.github.johnnycube.kubekmp.client.HttpEventListener
import io.github.johnnycube.kubekmp.client.IncludeObject
import io.github.johnnycube.kubekmp.client.KtorKubeClient
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.KubeClients
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.LegacyApiGroup
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LocalBindException
import io.github.johnnycube.kubekmp.client.LocalPortForward
import io.github.johnnycube.kubekmp.client.LocalPortForwardOptions
import io.github.johnnycube.kubekmp.client.LocalPortForwardState
import io.github.johnnycube.kubekmp.client.LogLine
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.LogUnavailableReason
import io.github.johnnycube.kubekmp.client.LoopbackAddress
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.ResourceVersionMatch
import io.github.johnnycube.kubekmp.client.ReviewResource
import io.github.johnnycube.kubekmp.client.ServerVersion
import io.github.johnnycube.kubekmp.client.ServiceProxyFailure
import io.github.johnnycube.kubekmp.client.ServiceProxyGet
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WatchOpenListener
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.execAndCollect
import io.github.johnnycube.kubekmp.client.forwardLocalPort
import io.github.johnnycube.kubekmp.client.informer.Informer
import io.github.johnnycube.kubekmp.client.informer.InformerEvent
import io.github.johnnycube.kubekmp.client.informer.InformerMachine
import io.github.johnnycube.kubekmp.client.informer.InformerOptions
import io.github.johnnycube.kubekmp.client.informer.InformerPage
import io.github.johnnycube.kubekmp.client.informer.InformerSnapshot
import io.github.johnnycube.kubekmp.client.informer.InformerSource
import io.github.johnnycube.kubekmp.client.informer.InformerState
import io.github.johnnycube.kubekmp.client.informer.ItemIdentity
import io.github.johnnycube.kubekmp.client.informer.KeyedStore
import io.github.johnnycube.kubekmp.client.informer.KubeObjectIdentity
import io.github.johnnycube.kubekmp.client.informer.ObjectSource
import io.github.johnnycube.kubekmp.client.informer.TableRowIdentity
import io.github.johnnycube.kubekmp.client.informer.TableSource
import io.github.johnnycube.kubekmp.client.informer.informer
import io.github.johnnycube.kubekmp.client.informer.tableInformer
import io.github.johnnycube.kubekmp.client.listAll
import io.github.johnnycube.kubekmp.client.logUnavailableReason
import io.github.johnnycube.kubekmp.client.platformDefault
import io.github.johnnycube.kubekmp.client.serverSideApply
import io.github.johnnycube.kubekmp.client.serviceProxyFailure
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.stream.ChannelCodec
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecExit
import io.github.johnnycube.kubekmp.stream.ExecFailureReason
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecOutput
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardFailureReason
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.StreamChannel
import io.github.johnnycube.kubekmp.stream.StreamFrame
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.stream.execFailureReason
import io.github.johnnycube.kubekmp.stream.portForwardFailureReason
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.github.johnnycube.kubekmp.writes.WriteKind
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Every public declaration of kube-kmp-stream, kube-kmp-client and kube-kmp-writes, as PublicApiCore.kt says. The opt-in
// to the writes stands on what writes and nowhere else: a marker that a read gets does not compile here.

private const val PROXY_LIMIT: Long = ServiceProxyGet.DEFAULT_MAX_BODY_BYTES
private const val PROXY_TIMEOUT: Long = ServiceProxyGet.MAX_TIMEOUT_SECONDS
private const val FORWARD_BUFFER: Int = PortForwardOptions.DEFAULT_MAX_BUFFERED_BYTES
private const val FORWARD_CONNECTIONS: Int = LocalPortForwardOptions.DEFAULT_MAX_CONNECTIONS
private const val FORWARD_MAX_CONNECTIONS: Int = LocalPortForwardOptions.MAX_CONNECTIONS

private class StreamApi {
    fun codec(status: KubeStatus) {
        val channels: List<StreamChannel> = listOf(
            StreamChannel.CLOSE,
            StreamChannel.ERROR,
            StreamChannel.RESIZE,
            StreamChannel.STDERR,
            StreamChannel.STDIN,
            StreamChannel.STDOUT,
        )
        val id: Int = StreamChannel.STDIN.id
        val protocols: List<ChannelProtocol> = listOf(ChannelProtocol.V4, ChannelProtocol.V5)
        val protocolParts: List<Any> = listOf(ChannelProtocol.V5.header, ChannelProtocol.V5.supportsClose)
        val offered: List<ChannelProtocol> = ChannelProtocol.OFFERED
        val negotiated: ChannelProtocol = ChannelProtocol.negotiated(selected = "v5.channel.k8s.io")
        val codec = ChannelCodec(protocol = ChannelProtocol.V5)
        val protocol: ChannelProtocol = codec.protocol
        val stdin: ByteArray = codec.encodeStdin(data = ByteArray(1))
        val resize: ByteArray = codec.encodeResize(columns = 80, rows = 24)
        val close: ByteArray = codec.encodeClose(channel = StreamChannel.STDIN)
        val closeByDefault: ByteArray = codec.encodeClose()
        val frame: StreamFrame = codec.decode(frame = ByteArray(1))
        val frames: List<StreamFrame> = listOf(
            StreamFrame.Stdout(data = ByteArray(0)),
            StreamFrame.Stderr(data = ByteArray(0)),
            StreamFrame.Exit(exitCode = 0, status = status),
            StreamFrame.Unknown(channel = 9),
            StreamFrame.Empty,
        )
        val exit = StreamFrame.Exit(exitCode = 1, status = status)
        val frameParts: List<Any?> = listOf(
            StreamFrame.Stdout(data = ByteArray(0)).data,
            StreamFrame.Stderr(data = ByteArray(0)).data,
            exit.exitCode,
            exit.status,
            StreamFrame.Unknown(channel = 9).channel,
        )
    }

    suspend fun exec(session: ExecSession, status: KubeStatus, failure: KubeException) {
        val options = ExecOptions(
            command = listOf("sh"),
            container = "app",
            stdin = true,
            tty = true,
            stdout = true,
            stderr = false,
            terminalSize = TerminalSize(columns = 80, rows = 24),
            protocols = ChannelProtocol.OFFERED,
        )
        val short = ExecOptions(command = listOf("ls"))
        val optionParts: List<Any?> = listOf(
            options.command,
            options.container,
            options.stdin,
            options.tty,
            options.stdout,
            options.stderr,
            options.terminalSize,
            options.protocols,
        )
        val size = TerminalSize(columns = 80, rows = 24)
        val sizeParts: List<Int> = listOf(size.columns, size.rows)
        val outputs: List<ExecOutput> = listOf(ExecOutput.Stdout(data = ByteArray(0)), ExecOutput.Stderr(data = ByteArray(0)))
        val anyData: ByteArray = outputs.first().data
        val outputParts: List<ByteArray> = listOf(ExecOutput.Stdout(data = ByteArray(0)).data, ExecOutput.Stderr(data = ByteArray(0)).data)
        val exit = ExecExit(code = 0, status = status)
        val exitParts: List<Any> = listOf(exit.code, exit.status, exit.isSuccess)
        val protocol: ChannelProtocol = session.protocol
        val output: Flow<ExecOutput> = session.output
        session.write(data = ByteArray(1))
        val closed: Boolean = session.closeStdin()
        session.resize(size = size)
        val awaited: ExecExit = session.awaitExit()
        val reasons: List<ExecFailureReason> = listOf(
            ExecFailureReason.COMMAND_NOT_FOUND,
            ExecFailureReason.CONNECTION_LOST,
            ExecFailureReason.CONTAINER_NAME_REQUIRED,
            ExecFailureReason.CONTAINER_NOT_RUNNING,
            ExecFailureReason.FORBIDDEN,
            ExecFailureReason.POD_NOT_FOUND,
            ExecFailureReason.PROTOCOL_NOT_SUPPORTED,
            ExecFailureReason.UNKNOWN_CONTAINER,
        )
        val reason: ExecFailureReason? = failure.execFailureReason
    }

    suspend fun portForward(connection: PortForwardConnection, failure: KubeException) {
        val options = PortForwardOptions(port = 8080, maxBufferedBytes = FORWARD_BUFFER)
        val short = PortForwardOptions(port = 8080)
        val parts: List<Int> = listOf(options.port, options.maxBufferedBytes)
        val port: Int = connection.port
        val read: ByteArray? = connection.read()
        connection.write(data = ByteArray(1))
        val reasons: List<PortForwardFailureReason> = listOf(
            PortForwardFailureReason.CONNECTION_LOST,
            PortForwardFailureReason.FORBIDDEN,
            PortForwardFailureReason.POD_NOT_FOUND,
            PortForwardFailureReason.POD_NOT_RUNNING,
            PortForwardFailureReason.PORT_NOT_LISTENING,
            PortForwardFailureReason.PROTOCOL_NOT_SUPPORTED,
        )
        val reason: PortForwardFailureReason? = failure.portForwardFailureReason
    }
}

private class WritesApi {
    fun trust() {
        val kinds: List<TrustKind> = listOf(
            TrustKind.CUSTOM_CA,
            TrustKind.INSECURE_SKIP_VERIFY,
            TrustKind.PLAIN_HTTP,
            TrustKind.SYSTEM_ROOTS,
            TrustKind.UNKNOWN,
        )
        val trust = ConnectionTrust(kind = TrustKind.CUSTOM_CA, caCertificatesSha256 = listOf("ab"), pinnedCaSpkiSha256 = setOf("cd"))
        val short = ConnectionTrust(kind = TrustKind.UNKNOWN)
        val parts: List<Any> = listOf(trust.kind, trust.caCertificatesSha256, trust.pinnedCaSpkiSha256)
    }

    @OptIn(KubeWriteApi::class)
    fun outgoing(trust: ConnectionTrust, failure: KubeException) {
        val kinds: List<WriteKind> = listOf(
            WriteKind.CREATE,
            WriteKind.DELETE,
            WriteKind.DELETE_COLLECTION,
            WriteKind.EXEC,
            WriteKind.PATCH,
            WriteKind.PORT_FORWARD,
            WriteKind.UPDATE,
        )
        val write = OutgoingWrite(
            kind = WriteKind.DELETE,
            method = "DELETE",
            server = "https://192.0.2.1:6443",
            tlsServerName = null,
            trust = trust,
            group = "",
            version = "v1",
            resource = "pods",
            subresource = null,
            namespace = "shop",
            name = "api-1",
            query = emptyList(),
            contentType = null,
            body = null,
            attempt = 1,
            earlierFailures = listOf(failure),
        )
        val firstAttempt = OutgoingWrite(
            kind = WriteKind.CREATE,
            method = "POST",
            server = "https://192.0.2.1:6443",
            tlsServerName = "kubernetes",
            trust = trust,
            group = "apps",
            version = "v1",
            resource = "deployments",
            subresource = null,
            namespace = "shop",
            name = null,
            query = listOf("dryRun" to "All"),
            contentType = "application/json",
            body = ByteArray(0),
            attempt = 1,
        )
        val parts: List<Any?> = listOf(
            write.kind, write.method, write.server, write.tlsServerName, write.trust, write.group, write.version, write.resource,
            write.subresource, write.namespace, write.name, write.query, write.contentType, write.body(), write.attempt,
            write.earlierFailures,
        )
        val check = SendCheck { outgoing -> outgoing.namespace == "shop" }
        val allowed: Boolean = check.allows(write = write)
        val always: SendCheck = SendCheck.Always
    }

    @OptIn(KubeWriteApi::class)
    suspend fun writer(writer: KubeWriter, collection: CollectionRef, item: ObjectRef, obj: KubeObject) {
        val created: KubeObject = writer.create(target = collection, obj = obj, options = CreateOptions())
        val createdByDefault: KubeObject = writer.create(target = collection, obj = obj)
        val updated: KubeObject = writer.update(target = item, obj = obj, options = UpdateOptions())
        val updatedByDefault: KubeObject = writer.update(target = item, obj = obj)
        val patched: KubeObject = writer.patch(target = item, patch = Patch.Merge(body = "{}"), options = PatchOptions())
        val patchedByDefault: KubeObject = writer.patch(target = item, patch = Patch.Merge(body = "{}"))
        val deleted: DeleteResult = writer.delete(target = item, options = DeleteOptions())
        val deletedByDefault: DeleteResult = writer.delete(target = item)
        val all: DeleteCollectionResult = writer.deleteCollection(target = collection, list = ListOptions(), options = DeleteOptions())
        val allByDefault: DeleteCollectionResult = writer.deleteCollection(target = collection)
        val code: Int = writer.exec(pod = item, options = ExecOptions(command = listOf("true"))) { session -> session.awaitExit().code }
        val port: Int = writer.portForward(pod = item, options = PortForwardOptions(port = 80)) { connection -> connection.port }
        val applied: KubeObject = writer.serverSideApply(target = item, configuration = obj, options = ApplyOptions(fieldManager = "app"))
        val result: ExecResult = writer.execAndCollect(
            pod = item,
            options = ExecOptions(command = listOf("true")),
            input = null,
            maxOutputBytes = 1024,
        )
        val resultByDefault: ExecResult = writer.execAndCollect(pod = item, options = ExecOptions(command = listOf("true")))
        val resultParts: List<Any> = listOf(result.exit, result.stdout, result.stderr, result.truncated)
        val own = ExecResult(exit = result.exit, stdout = ByteArray(0), stderr = ByteArray(0), truncated = false)
        val forwarded: Int = writer.forwardLocalPort(
            pod = item,
            options = LocalPortForwardOptions(podPort = 80),
        ) { forward -> forward.localPort }
    }

    @OptIn(KubeWriteApi::class)
    fun writers(client: KubeClient) {
        val checked: KubeWriter = client.writer(check = { write -> write.namespace == "shop" })
        val always: KubeWriter = client.writer()
    }
}

private class ClientApi {
    suspend fun create(connection: ClusterConnection, engine: HttpClientEngine, listener: HttpEventListener) {
        val engines: KubeEngines = KubeEngines.platformDefault()
        val own = KubeEngines(tls = EnginePool(factory = OkHttpEngineFactory()), plainHttp = EnginePool(factory = PlainHttpEngineFactory()))
        val tlsOnly = KubeEngines(tls = EnginePool(factory = OkHttpEngineFactory()))
        val pools: List<EnginePool<HttpClientEngine>?> = listOf(own.tls, own.plainHttp)
        val config = KubeClientConfig(transport = TransportConfig(), defaultFieldManager = "app")
        val configParts: List<Any?> = listOf(config.transport, config.defaultFieldManager, config.discoveryRefreshOnMissInterval)
        val client: KtorKubeClient = KubeClients.create(
            connection = connection,
            engines = engines,
            config = config,
            listener = listener,
            random = Random(1),
        )
        val byDefault: KtorKubeClient = KubeClients.create(connection = connection, engines = engines)
        val direct = KtorKubeClient(
            connection = connection,
            engine = engine,
            config = config,
            random = Random(1),
            listener = listener,
        )
        val directByDefault = KtorKubeClient(connection = connection, engine = engine)
        val cache: DiscoveryCache = direct.discoveryCache
        engines.close()
    }

    suspend fun ktor(client: KtorKubeClient, collection: CollectionRef, item: ObjectRef, body: KubeObject) {
        val index: DiscoveryIndex = client.discovery()
        val version: ServerVersion = client.serverVersion()
        val obj: KubeObject = client.get(target = item, options = GetOptions())
        val list: KubeList = client.list(target = collection, options = ListOptions())
        val table: KubeTable = client.listTable(target = collection, options = ListOptions(), table = TableOptions())
        val watch: Flow<WatchEvent<KubeObject>> = client.watch(target = collection, options = WatchOptions())
        val watchTable: Flow<TableWatchEvent> = client.watchTable(target = collection, options = WatchOptions(), table = TableOptions())
        val logs: Flow<LogLine> = client.logs(pod = item, options = LogOptions())
        val review: KubeObject = client.review(resource = ReviewResource.SELF_SUBJECT_REVIEWS, body = body)
        val raw: RawResponse = client.getRaw(request = RawGet.of(segments = listOf("version")))
        val proxied: RawResponse = client.serviceProxyGet(request = ServiceProxyGet.of(namespace = "monitoring", service = "prometheus"))
        client.close()
    }

    suspend fun reads(client: KubeClient, collection: CollectionRef, item: ObjectRef, body: KubeObject) {
        val index: DiscoveryIndex = client.discovery()
        val version: ServerVersion = client.serverVersion()
        val obj: KubeObject = client.get(target = item, options = GetOptions(resourceVersion = "0"))
        val objByDefault: KubeObject = client.get(target = item)
        val list: KubeList = client.list(target = collection, options = ListOptions(limit = 10))
        val listByDefault: KubeList = client.list(target = collection)
        val table: KubeTable = client.listTable(target = collection, options = ListOptions(), table = TableOptions(IncludeObject.NONE))
        val tableByDefault: KubeTable = client.listTable(target = collection)
        val watch: Flow<WatchEvent<KubeObject>> = client.watch(target = collection, options = WatchOptions())
        val watchByDefault: Flow<WatchEvent<KubeObject>> = client.watch(target = collection)
        val watchTable: Flow<TableWatchEvent> = client.watchTable(target = collection, options = WatchOptions(), table = TableOptions())
        val watchTableByDefault: Flow<TableWatchEvent> = client.watchTable(target = collection)
        val logs: Flow<LogLine> = client.logs(pod = item, options = LogOptions(follow = true))
        val logsByDefault: Flow<LogLine> = client.logs(pod = item)
        val review: KubeObject = client.review(resource = ReviewResource.SELF_SUBJECT_ACCESS_REVIEWS, body = body)
        val raw: RawResponse = client.getRaw(request = RawGet.of(ref = item))
        val proxied: RawResponse = client.serviceProxyGet(request = ServiceProxyGet.of(namespace = "monitoring", service = "prometheus"))
        val all: KubeList = client.listAll(target = collection, options = ListOptions(), maxRestarts = 1)
        val allByDefault: KubeList = client.listAll(target = collection)
        client.close()
    }

    fun results(obj: KubeObject, failure: KubeException.Api) {
        val list = KubeList(items = listOf(obj), resourceVersion = "1", continueToken = null, remainingItemCount = 0)
        val short = KubeList(items = listOf(obj), resourceVersion = "1", continueToken = null)
        val listParts: List<Any?> = listOf(list.items, list.resourceVersion, list.continueToken, list.remainingItemCount)
        val version = ServerVersion(major = "1", minor = "37", gitVersion = "v1.37.0", platform = "linux/amd64")
        val shortVersion = ServerVersion(major = "1", minor = "37", gitVersion = "v1.37.0")
        val versionParts: List<Any?> = listOf(version.major, version.minor, version.gitVersion, version.platform, version.minorNumber)
        val response = RawResponse(status = 200, contentType = "text/plain", body = ByteArray(0))
        val responseParts: List<Any?> = listOf(response.status, response.contentType, response.body, response.text())
        val reviews: List<ReviewResource> = listOf(
            ReviewResource.SELF_SUBJECT_ACCESS_REVIEWS,
            ReviewResource.SELF_SUBJECT_REVIEWS,
            ReviewResource.SELF_SUBJECT_RULES_REVIEWS,
        )
        val reviewParts: List<String> = listOf(
            ReviewResource.SELF_SUBJECT_REVIEWS.group,
            ReviewResource.SELF_SUBJECT_REVIEWS.version,
            ReviewResource.SELF_SUBJECT_REVIEWS.resource,
        )
        val proxyFailures: List<ServiceProxyFailure> = listOf(
            ServiceProxyFailure.NO_ENDPOINTS,
            ServiceProxyFailure.PORT_NOT_FOUND,
            ServiceProxyFailure.SERVICE_NOT_FOUND,
            ServiceProxyFailure.UNREACHABLE,
        )
        val proxyFailure: ServiceProxyFailure? = failure.serviceProxyFailure
        val logFailures: List<LogUnavailableReason> = listOf(
            LogUnavailableReason.CONTAINER_NAME_REQUIRED,
            LogUnavailableReason.CONTAINER_NOT_STARTED,
            LogUnavailableReason.LOG_NOT_RETRIEVABLE,
            LogUnavailableReason.NO_PREVIOUS_CONTAINER,
            LogUnavailableReason.UNKNOWN_CONTAINER,
        )
        val logFailure: LogUnavailableReason? = failure.logUnavailableReason
    }

    fun requests(item: ObjectRef) {
        val raw: RawGet = RawGet.of(
            segments = listOf("openapi", "v3"),
            query = emptyList(),
            accept = "application/json",
            maxBodyBytes = 1024,
        )
        val rawByDefault: RawGet = RawGet.of(segments = listOf("version"))
        val ref: RawGet = RawGet.of(ref = item, query = emptyList(), accept = "text/plain", maxBodyBytes = null)
        val refByDefault: RawGet = RawGet.of(ref = item)
        val rawParts: List<Any?> = listOf(raw.path, raw.query, raw.accept, raw.maxBodyBytes)
        val proxy: ServiceProxyGet = ServiceProxyGet.of(
            namespace = "monitoring",
            service = "prometheus",
            path = "/api/v1/query",
            query = listOf("query" to "up"),
            port = "web",
            scheme = "http",
            accept = "application/json",
            maxBodyBytes = PROXY_LIMIT,
            timeout = PROXY_TIMEOUT.seconds,
        )
        val proxyByDefault: ServiceProxyGet = ServiceProxyGet.of(namespace = "monitoring", service = "prometheus")
        val proxyParts: List<Any?> = listOf(
            proxy.namespace, proxy.service, proxy.port, proxy.scheme, proxy.servicePath, proxy.query, proxy.accept, proxy.maxBodyBytes,
            proxy.timeout, proxy.path,
        )
        val longest: Duration = ServiceProxyGet.MAX_TIMEOUT
    }

    fun options() {
        val get = GetOptions(resourceVersion = "0")
        val getShort = GetOptions()
        val resourceVersion: String? = get.resourceVersion
        val watch = WatchOptions(
            labelSelector = "app=web",
            fieldSelector = null,
            resourceVersion = "1",
            resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN,
            sendInitialEvents = true,
            allowWatchBookmarks = true,
            timeoutSeconds = 300,
        )
        val watchShort = WatchOptions(labelSelector = "app=web")
        val watchParts: List<Any?> = listOf(
            watch.labelSelector,
            watch.fieldSelector,
            watch.resourceVersion,
            watch.resourceVersionMatch,
            watch.sendInitialEvents,
            watch.allowWatchBookmarks,
            watch.timeoutSeconds,
        )
        val initial: WatchOptions = WatchOptions.initialEvents(labelSelector = "app=web", fieldSelector = null)
        val initialByDefault: WatchOptions = WatchOptions.initialEvents()
        val includes: List<IncludeObject> = listOf(IncludeObject.METADATA, IncludeObject.NONE, IncludeObject.OBJECT)
        val includeValue: String = IncludeObject.OBJECT.value
        val table = TableOptions(includeObject = IncludeObject.OBJECT)
        val tableShort = TableOptions()
        val include: IncludeObject = table.includeObject
        val apply = ApplyOptions(fieldManager = "app", force = true, dryRun = false, fieldValidation = FieldValidation.STRICT)
        val applyShort = ApplyOptions(fieldManager = "app")
        val applyParts: List<Any?> = listOf(apply.fieldManager, apply.force, apply.dryRun, apply.fieldValidation)
        val logs = LogOptions(
            container = "app",
            follow = true,
            previous = false,
            tailLines = 100,
            sinceSeconds = null,
            sinceTime = Instant.fromEpochSeconds(1),
            timestamps = true,
            limitBytes = 1024,
        )
        val logsShort = LogOptions(container = "app")
        val logParts: List<Any?> = listOf(
            logs.container,
            logs.follow,
            logs.previous,
            logs.tailLines,
            logs.sinceSeconds,
            logs.sinceTime,
            logs.timestamps,
            logs.limitBytes,
        )
        val line = LogLine(text = "hello", timestamp = Instant.fromEpochSeconds(1), truncated = false)
        val shortLine = LogLine(text = "hello")
        val lineParts: List<Any?> = listOf(line.text, line.timestamp, line.truncated)
    }

    fun forwards(forward: LocalPortForward, failure: KubeException) {
        val addresses: List<LoopbackAddress> = listOf(LoopbackAddress.IPV4, LoopbackAddress.IPV6)
        val literal: String = LoopbackAddress.IPV4.literal
        val options = LocalPortForwardOptions(
            podPort = 80,
            localPort = 8080,
            address = LoopbackAddress.IPV4,
            maxConnections = FORWARD_CONNECTIONS,
            inputEndGrace = LocalPortForwardOptions.DEFAULT_INPUT_END_GRACE,
            maxBufferedBytes = FORWARD_BUFFER,
        )
        val short = LocalPortForwardOptions(podPort = 80)
        val limit: Int = FORWARD_MAX_CONNECTIONS
        val optionParts: List<Any> = listOf(
            options.podPort,
            options.localPort,
            options.address,
            options.maxConnections,
            options.inputEndGrace,
            options.maxBufferedBytes,
        )
        val state = LocalPortForwardState(activeConnections = 1, acceptedConnections = 2, failedConnections = 0, lastFailure = failure)
        val shortState = LocalPortForwardState()
        val stateParts: List<Any?> = listOf(state.activeConnections, state.acceptedConnections, state.failedConnections, state.lastFailure)
        val forwardParts: List<Any> = listOf(forward.pod, forward.podPort, forward.address, forward.localPort)
        val states: StateFlow<LocalPortForwardState> = forward.state
        val bind = LocalBindException(address = LoopbackAddress.IPV4, port = 8080, detail = "in use")
        val bindParts: List<Any> = listOf(bind.address, bind.port)
    }

    fun events(event: HttpEvent) {
        val parts: List<Any?> = listOf(
            event.method,
            event.path,
            event.status,
            event.failure,
            event.elapsed,
            event.requestHeaders,
            event.responseHeaders,
        )
        val listener = HttpEventListener { received -> received.path }
        listener.onEvent(event = event)
        val onOpen = WatchOpenListener(onOpen = {})
        val callback: suspend () -> Unit = onOpen.onOpen
        val key: kotlin.coroutines.CoroutineContext.Key<WatchOpenListener> = WatchOpenListener.Key
    }

    suspend fun discovery(json: JsonObject, index: DiscoveryIndex, ref: ResourceRef, cache: DiscoveryCache, fetcher: DiscoveryFetcher) {
        val sub = ApiSubresource(name = "status", verbs = setOf("get"), kind = "Pod")
        val subShort = ApiSubresource(name = "log")
        val subParts: List<Any?> = listOf(sub.name, sub.verbs, sub.kind)
        val info = ApiResourceInfo(
            ref = ref,
            kind = "Pod",
            verbs = setOf("get", "list"),
            singularName = "pod",
            shortNames = listOf("po"),
            categories = listOf("all"),
            subresources = listOf(sub),
            preferred = true,
        )
        val infoShort = ApiResourceInfo(ref = ref, kind = "Pod", verbs = setOf("get"))
        val infoParts: List<Any> = listOf(
            info.ref, info.kind, info.verbs, info.singularName, info.shortNames, info.categories, info.subresources, info.preferred,
            info.resource, info.namespaced,
        )
        val supports: Boolean = info.supports(verb = "list")
        val status: ApiSubresource? = info.subresource(name = "status")
        val built = DiscoveryIndex(
            resources = listOf(info),
            staleGroupVersions = emptySet(),
            failedGroupVersions = emptyMap(),
            rejectedEntries = 0,
        )
        val builtShort = DiscoveryIndex(resources = listOf(info))
        val indexParts: List<Any> = listOf(
            index.resources,
            index.preferredResources,
            index.staleGroupVersions,
            index.failedGroupVersions,
            index.rejectedEntries,
            index.isComplete,
        )
        val resolved: ApiResourceInfo? = index.resolve(input = "po")
        val resolvedAll: List<ApiResourceInfo> = index.resolveAll(input = "po")
        val category: List<ApiResourceInfo> = index.category(name = "all")
        val found: ApiResourceInfo? = index.find(resource = ref.resource)
        val versions: List<ApiResourceInfo> = index.versionsOf(group = "apps", resource = "deployments")
        val aggregated: DiscoveryIndex = DiscoveryIndex.fromAggregated(json, json)
        val group = LegacyApiGroup(name = "apps", versions = listOf("v1"), preferredVersion = "v1")
        val groupParts: List<Any?> = listOf(group.name, group.versions, group.preferredVersion)
        val documents: List<DiscoveryDocument> = listOf(
            DiscoveryDocument.Aggregated(resources = listOf(info), stale = emptySet(), rejected = 0),
            DiscoveryDocument.LegacyVersions(versions = listOf("v1")),
            DiscoveryDocument.LegacyGroups(groups = listOf(group)),
            DiscoveryDocument.ResourceList(
                groupVersion = GroupVersion(group = "apps", version = "v1"),
                resources = listOf(info),
                rejected = 0,
            ),
        )
        val aggregatedDocument = DiscoveryDocument.Aggregated(resources = listOf(info), stale = emptySet(), rejected = 0)
        val resourceList = DiscoveryDocument.ResourceList(
            groupVersion = GroupVersion(group = "", version = "v1"),
            resources = emptyList(),
            rejected = 1,
        )
        val documentParts: List<Any> = listOf(
            aggregatedDocument.resources,
            aggregatedDocument.stale,
            aggregatedDocument.rejected,
            DiscoveryDocument.LegacyVersions(versions = emptyList()).versions,
            DiscoveryDocument.LegacyGroups(groups = emptyList()).groups,
            resourceList.groupVersion,
            resourceList.resources,
            resourceList.rejected,
        )
        val parsed: DiscoveryDocument = DiscoveryDocuments.parse(json = json)
        val fetches: List<DiscoveryFetch> = listOf(DiscoveryFetch.Fetched(document = json, etag = "e"), DiscoveryFetch.NotModified)
        val fetched = DiscoveryFetch.Fetched(document = json, etag = null)
        val fetchedParts: List<Any?> = listOf(fetched.document, fetched.etag)
        val fetch: DiscoveryFetch = fetcher.fetch(path = "/api", accept = "application/json", etag = null)
        val own = DiscoveryFetcher { path, accept, etag -> DiscoveryFetch.NotModified }
        val cacheIndex: DiscoveryIndex = cache.index()
        val refreshed: DiscoveryIndex = cache.refresh()
        val cacheResolved: ApiResourceInfo? = cache.resolve(input = "po")
        cache.invalidate()
        val default = DefaultDiscoveryCache(fetcher = fetcher, refreshOnMissInterval = 10.seconds)
        val defaultIndex: DiscoveryIndex = default.index()
        val defaultRefreshed: DiscoveryIndex = default.refresh()
        val defaultResolved: ApiResourceInfo? = default.resolve(input = "po")
        default.invalidate()
    }

    suspend fun informers(client: KubeClient, collection: CollectionRef, obj: KubeObject, row: TableRow, failure: KubeException) {
        val options = InformerOptions(labelSelector = "app=web", pageLimit = 100)
        val optionParts: List<Any?> = listOf(
            options.labelSelector,
            options.fieldSelector,
            options.pageLimit,
            options.useWatchList,
            options.backoff,
            options.parkedRetry,
            options.watchTimeoutSeconds,
        )
        val informer: Informer<KubeObject> = client.informer(target = collection, options = options, random = Random(1))
        val informerByDefault: Informer<KubeObject> = client.informer(target = collection)
        val tables: Informer<TableRow> = client.tableInformer(target = collection, options = options, random = Random(1))
        val tablesByDefault: Informer<TableRow> = client.tableInformer(target = collection)
        val snapshots: Flow<InformerSnapshot<KubeObject>> = informer.snapshots
        val objects = ObjectSource(client = client, target = collection)
        val rows = TableSource(client = client, target = collection)
        val own = Informer(source = objects, identity = KubeObjectIdentity, options = options, random = Random(1))
        val ownByDefault = Informer(source = objects, identity = KubeObjectIdentity)
        val page: InformerPage<KubeObject> = objects.list(options = ListOptions())
        val events: Flow<InformerEvent<KubeObject>> = objects.watch(options = WatchOptions())
        val rowPage: InformerPage<TableRow> = rows.list(options = ListOptions())
        val rowEvents: Flow<InformerEvent<TableRow>> = rows.watch(options = WatchOptions())
        val source: InformerSource<KubeObject> = objects
        val sourcePage: InformerPage<KubeObject> = source.list(options = ListOptions())
        val sourceEvents: Flow<InformerEvent<KubeObject>> = source.watch(options = WatchOptions())
        val states: List<InformerState> = listOf(
            InformerState.Loading,
            InformerState.Synced,
            InformerState.Reconnecting(attempt = 1, cause = failure),
        )
        val reconnecting = InformerState.Reconnecting(attempt = 2, cause = failure)
        val stateParts: List<Any> = listOf(reconnecting.attempt, reconnecting.cause)
        val api = KubeException.Api(status = KubeStatus(code = 403))
        val unauthenticated = KubeException.Unauthenticated(reason = UnauthenticatedReason.REJECTED)
        val errors: List<Any> = listOf(
            InformerState.Forbidden(error = api).error,
            InformerState.NotFound(error = api).error,
            InformerState.Unauthenticated(error = unauthenticated).error,
        )
        val snapshot = InformerSnapshot(
            items = listOf(obj),
            state = InformerState.Synced,
            resourceVersion = "1",
            columns = emptyList(),
            hasSynced = true,
        )
        val snapshotShort = InformerSnapshot(items = listOf(obj), state = InformerState.Loading, resourceVersion = null)
        val snapshotParts: List<Any?> = listOf(
            snapshot.items,
            snapshot.state,
            snapshot.resourceVersion,
            snapshot.columns,
            snapshot.hasSynced,
            snapshot.isStale,
        )
        val ownPage = InformerPage(items = listOf(obj), resourceVersion = "1", continueToken = null, columns = emptyList())
        val ownPageShort = InformerPage(items = listOf(obj), resourceVersion = "1", continueToken = null)
        val pageParts: List<Any?> = listOf(ownPage.items, ownPage.resourceVersion, ownPage.continueToken, ownPage.columns)
        val event = InformerEvent(event = WatchEvent.Added(obj = obj), columns = emptyList())
        val eventShort = InformerEvent(event = WatchEvent.Added(obj = obj))
        val eventParts: List<Any> = listOf(event.event, event.columns)
    }

    fun machine(obj: KubeObject, row: TableRow, failure: KubeException) {
        val machine = InformerMachine(identity = KubeObjectIdentity, options = InformerOptions(), random = Random(1))
        val machineByDefault = InformerMachine(identity = KubeObjectIdentity)
        val start: InformerMachine.Command = machine.start()
        val afterPage: InformerMachine.Command = machine.onListPage(
            page = InformerPage(items = listOf(obj), resourceVersion = "1", continueToken = null),
        )
        val changed: Boolean = machine.onWatchEvent(event = InformerEvent(event = WatchEvent.Added(obj = obj)))
        val opened: Boolean = machine.onWatchOpened()
        machine.onWatchLasted()
        val closed: InformerMachine.Command = machine.onWatchClosed()
        val failed: InformerMachine.Command = machine.onFailure(error = failure, phase = InformerMachine.Phase.WATCH)
        val phases: List<InformerMachine.Phase> = listOf(InformerMachine.Phase.LIST, InformerMachine.Phase.WATCH)
        val snapshot: InformerSnapshot<KubeObject> = machine.snapshot()
        val parts: List<Any?> = listOf(
            machine.state,
            machine.resourceVersion,
            machine.columns,
            machine.hasSynced,
            machine.version,
            machine.lastRemovedKeys,
        )
        val commands: List<InformerMachine.Command> = listOf(
            InformerMachine.Command.List(options = ListOptions()),
            InformerMachine.Command.Watch(options = WatchOptions()),
            InformerMachine.Command.Stop,
        )
        val listOptions: ListOptions = InformerMachine.Command.List(options = ListOptions()).options
        val watchOptions: WatchOptions = InformerMachine.Command.Watch(options = WatchOptions()).options
        val wait = failed as? InformerMachine.Command.Wait
        val waitParts: List<Any?> = listOf(wait?.delay, wait?.then)
        val timing: List<Duration> = listOf(InformerMachine.WATCH_SETTLE, InformerMachine.LASTING_WATCH)
    }

    fun stores(obj: KubeObject, row: TableRow, identity: ItemIdentity<KubeObject>) {
        val key: ObjectKey? = identity.key(item = obj)
        val uid: String? = identity.uid(item = obj)
        val version: String? = identity.resourceVersion(item = obj)
        val objectParts: List<Any?> = listOf(
            KubeObjectIdentity.key(item = obj),
            KubeObjectIdentity.uid(item = obj),
            KubeObjectIdentity.resourceVersion(item = obj),
        )
        val rowParts: List<Any?> = listOf(
            TableRowIdentity.key(item = row),
            TableRowIdentity.uid(item = row),
            TableRowIdentity.resourceVersion(item = row),
        )
        val store = KeyedStore(identity = KubeObjectIdentity)
        val removed: Set<ObjectKey> = store.replace(newItems = listOf(obj))
        val applied: Boolean = store.apply(event = WatchEvent.Added(obj = obj))
        val one: KubeObject? = store[ObjectKey(namespace = "shop", name = "web")]
        val parts: List<Any> = listOf(store.dropped, store.size, store.keys, store.snapshot())
    }
}

// A companion that holds only constants is never named by a call: this names it.
private val streamCompanions: List<Any> = listOf(PortForwardOptions.Companion)
