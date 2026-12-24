@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.client.DiscoveryIndex
import io.github.johnnycube.kubekmp.client.GetOptions
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LogLine
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.RawResponse
import io.github.johnnycube.kubekmp.client.ReviewResource
import io.github.johnnycube.kubekmp.client.ServerVersion
import io.github.johnnycube.kubekmp.client.ServiceProxyGet
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.testing.FakeCall
import io.github.johnnycube.kubekmp.testing.FakeExecErrors
import io.github.johnnycube.kubekmp.testing.FakeExecProcess
import io.github.johnnycube.kubekmp.testing.FakeKubeClient
import io.github.johnnycube.kubekmp.testing.FakeLogErrors
import io.github.johnnycube.kubekmp.testing.FakeLogStream
import io.github.johnnycube.kubekmp.testing.FakePortForward
import io.github.johnnycube.kubekmp.testing.FakePortForwardErrors
import io.github.johnnycube.kubekmp.testing.FakeWatch
import io.github.johnnycube.kubekmp.testing.FakeWriteErrors
import io.github.johnnycube.kubekmp.testing.Verb
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.SendCheck

// Every public declaration of kube-kmp-testing, as PublicApiCore.kt says.

private const val FAKE_FIELD_MANAGER: String = FakeKubeClient.DEFAULT_FIELD_MANAGER
private const val FAKE_SERVER: String = FakeKubeClient.DEFAULT_SERVER

private class TestingApi {
    suspend fun fake(
        index: DiscoveryIndex,
        version: ServerVersion,
        pods: GroupVersionResource,
        collection: CollectionRef,
        pod: ObjectRef,
        obj: KubeObject,
        table: KubeTable,
        trust: ConnectionTrust,
        failure: Throwable,
    ) {
        val fake = FakeKubeClient(discoveryIndex = index, version = version, defaultFieldManager = "app")
        val byDefault = FakeKubeClient()
        fake.discoveryIndex = index
        fake.version = version
        fake.server = FAKE_SERVER
        fake.trust = trust
        fake.execProtocol = ChannelProtocol.V5
        val parts: List<Any> = listOf(
            fake.discoveryIndex, fake.version, fake.server, fake.trust, fake.execProtocol, fake.calls, fake.openedWatches,
            fake.openedLogStreams, fake.openedExecs, fake.openedPortForwards, fake.resourceVersion, FAKE_FIELD_MANAGER,
        )
        fake.put(pods, obj)
        fake.setDeleteAnswersWithObject(resource = pods, withObject = true)
        fake.setValidator(resource = pods, validator = { emptyList() })
        val objects: List<KubeObject> = fake.objects(resource = pods)
        fake.setTable(target = collection, table = table)
        fake.setReview(resource = ReviewResource.SELF_SUBJECT_REVIEWS, answer = { it })
        fake.setRaw(path = "/version", response = RawResponse(status = 200, contentType = null, body = ByteArray(0)))
        fake.setServiceProxy(
            request = ServiceProxyGet.of(namespace = "monitoring", service = "prometheus"),
            response = RawResponse(status = 200, contentType = null, body = ByteArray(0)),
        )
        fake.setLogs(pod = pod, lines = listOf(LogLine(text = "hello")), container = "app", previous = false)
        fake.setLogs(pod = pod, lines = emptyList())
        fake.failLogs(pod = pod, error = failure, container = "app", previous = true)
        fake.failLogs(pod = pod, error = failure)
        fake.failExec(pod = pod, error = failure, container = "app")
        fake.failExec(pod = pod, error = failure)
        fake.failPortForward(pod = pod, error = failure, port = 80)
        fake.failPortForward(pod = pod, error = failure)
        fake.throttleNext(verb = Verb.GET, attempts = 2)
        fake.throttleNext(verb = Verb.GET)
        fake.unreachableNext(verb = Verb.LIST, attempts = 2)
        fake.unreachableNext(verb = Verb.LIST)
        fake.warnings(on = Verb.CREATE, texts = listOf("deprecated"))
        fake.failNext(verb = Verb.DELETE, error = failure)
        val exec: FakeExecProcess = fake.awaitExec(predicate = { it.pod == pod })
        val anyExec: FakeExecProcess = fake.awaitExec()
        val forward: FakePortForward = fake.awaitPortForward(predicate = { it.port == 80 })
        val anyForward: FakePortForward = fake.awaitPortForward()
        val watch: FakeWatch<WatchEvent<KubeObject>> = fake.awaitWatch(predicate = { it.target == collection })
        val anyWatch: FakeWatch<WatchEvent<KubeObject>> = fake.awaitWatch()
        val tableWatch: FakeWatch<TableWatchEvent> = fake.awaitTableWatch(predicate = { it.table })
        val anyTableWatch: FakeWatch<TableWatchEvent> = fake.awaitTableWatch()
        val logs: FakeLogStream = fake.awaitLogStream(predicate = { it.pod == pod })
        val anyLogs: FakeLogStream = fake.awaitLogStream()
        val discovered: DiscoveryIndex = fake.discovery()
        val served: ServerVersion = fake.serverVersion()
        val got: KubeObject = fake.get(target = pod, options = GetOptions())
        val listed: KubeList = fake.list(target = collection, options = ListOptions())
        val listedTable: KubeTable = fake.listTable(target = collection, options = ListOptions(), table = TableOptions())
        val watched = fake.watch(target = collection, options = WatchOptions())
        val watchedTable = fake.watchTable(target = collection, options = WatchOptions(), table = TableOptions())
        val logLines = fake.logs(pod = pod, options = LogOptions())
        val reviewed: KubeObject = fake.review(resource = ReviewResource.SELF_SUBJECT_REVIEWS, body = obj)
        val raw: RawResponse = fake.getRaw(request = RawGet.of(segments = listOf("version")))
        val proxied: RawResponse = fake.serviceProxyGet(request = ServiceProxyGet.of(namespace = "monitoring", service = "prometheus"))
        fake.close()
    }

    @OptIn(KubeWriteApi::class)
    fun writer(fake: FakeKubeClient) {
        val writer: KubeWriter = fake.writer(check = SendCheck.Always)
    }

    fun calls(call: FakeCall) {
        val built =
            FakeCall(verb = Verb.PATCH, path = "/api/v1/pods", options = null, body = "{}", contentType = "application/merge-patch+json")
        val short = FakeCall(verb = Verb.GET, path = "/api/v1/pods")
        val parts: List<Any?> = listOf(call.verb, call.path, call.options, call.body, call.contentType)
        val verbs: List<Verb> = listOf(
            Verb.CREATE, Verb.DELETE, Verb.DELETE_COLLECTION, Verb.DISCOVERY, Verb.EXEC, Verb.GET, Verb.GET_RAW, Verb.LIST,
            Verb.LIST_TABLE, Verb.LOGS, Verb.PATCH, Verb.PORT_FORWARD, Verb.REVIEW, Verb.SERVER_VERSION, Verb.SERVICE_PROXY_GET,
            Verb.UPDATE, Verb.WATCH, Verb.WATCH_TABLE,
        )
    }

    suspend fun streams(
        watch: FakeWatch<WatchEvent<KubeObject>>,
        logs: FakeLogStream,
        exec: FakeExecProcess,
        forward: FakePortForward,
        obj: KubeObject,
        status: KubeStatus,
        failure: Throwable,
        api: KubeException.Api,
    ) {
        val watchParts: List<Any> = listOf(watch.target, watch.options, watch.table, watch.isActive)
        watch.send(event = WatchEvent.Added(obj = obj))
        watch.sendError(status = status)
        watch.fail(error = failure)
        watch.close()
        val logParts: List<Any> = listOf(logs.pod, logs.options, logs.isActive)
        logs.send(line = LogLine(text = "hello"))
        logs.send(text = "hello")
        logs.fail(error = failure)
        logs.close()
        val execParts: List<Any> = listOf(exec.pod, exec.options, exec.protocol, exec.isStdinClosed, exec.isOpen)
        exec.writeStdout(data = ByteArray(1))
        exec.writeStdout(text = "out")
        exec.writeStderr(data = ByteArray(1))
        exec.writeStderr(text = "err")
        val stdin: ByteArray? = exec.readStdin()
        val stdinText: String = exec.readStdinText()
        val size: TerminalSize? = exec.awaitResize()
        exec.exit(code = 0)
        exec.fail(error = api)
        exec.disconnect()
        val forwardParts: List<Any> = listOf(forward.pod, forward.options, forward.isOpen, forward.port)
        val read: ByteArray? = forward.read()
        val until: String = forward.readUntil(text = "\n")
        forward.write(data = ByteArray(1))
        forward.write(text = "GET /")
        forward.refuse()
        forward.fail(message = "boom")
        forward.disconnect()
        forward.close()
    }

    fun errors(obj: KubeObject) {
        val exec: List<KubeException> = listOf(
            FakeExecErrors.forbidden(pod = "web", namespace = "shop", user = "alice"),
            FakeExecErrors.forbidden(pod = "web", namespace = "shop"),
            FakeExecErrors.podNotFound(pod = "web"),
            FakeExecErrors.containerNameRequired(pod = "web", containers = listOf("a", "b")),
            FakeExecErrors.unknownContainer(pod = "web", container = "c"),
            FakeExecErrors.containerNotRunning(container = "a"),
            FakeExecErrors.commandNotFound(program = "bash"),
            FakeExecErrors.protocolNotSupported(),
            FakeExecErrors.connectionLost(),
        )
        val logs: List<KubeException> = listOf(
            FakeLogErrors.containerNotStarted(pod = "web", container = "a", reason = "PodInitializing"),
            FakeLogErrors.containerNotStarted(pod = "web", container = "a"),
            FakeLogErrors.noPreviousContainer(pod = "web", container = "a"),
            FakeLogErrors.containerNameRequired(pod = "web", containers = listOf("a", "b")),
            FakeLogErrors.unknownContainer(pod = "web", container = "c"),
            FakeLogErrors.logNotRetrievable(containerId = "containerd://0"),
            FakeLogErrors.logNotRetrievable(),
            FakeLogErrors.podNotFound(pod = "web"),
        )
        val writes: List<KubeException> = listOf(
            FakeWriteErrors.fieldManagerConflict(conflicts = listOf(FieldManagerConflict(field = ".spec.replicas", manager = "kubectl"))),
            FakeWriteErrors.invalid(kind = "Deployment", name = "web", causes = listOf(StatusCause(field = "spec")), group = "apps"),
            FakeWriteErrors.invalid(kind = "Pod", name = "web", causes = emptyList()),
            FakeWriteErrors.modified(resource = "deployments", name = "web", group = "apps"),
            FakeWriteErrors.modified(resource = "pods", name = "web"),
            FakeWriteErrors.applySchemaError(configuration = obj, detail = ".spec.foo: field not declared in schema"),
        )
        val forwards: List<KubeException> = listOf(
            FakePortForwardErrors.forbidden(pod = "web", namespace = "shop", user = "alice"),
            FakePortForwardErrors.forbidden(pod = "web", namespace = "shop"),
            FakePortForwardErrors.podNotFound(pod = "web"),
            FakePortForwardErrors.podNotScheduled(pod = "web"),
            FakePortForwardErrors.podEnded(pod = "web", namespace = "shop"),
            FakePortForwardErrors.portNotListening(pod = "web", port = 80),
            FakePortForwardErrors.protocolNotSupported(),
            FakePortForwardErrors.connectionLost(),
        )
    }
}

// A companion that holds only constants is never named by a call: this names it.
private val testingCompanions: List<Any> = listOf(FakeKubeClient.Companion)
