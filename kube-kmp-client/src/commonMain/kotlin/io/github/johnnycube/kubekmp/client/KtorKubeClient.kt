package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeFenceRefusedException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.KubeWarning
import io.github.johnnycube.kubekmp.core.KubeWarnings
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.TableWatchDecoder
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvents
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.ExecSession
import io.github.johnnycube.kubekmp.stream.ExecSessions
import io.github.johnnycube.kubekmp.stream.FrameSocket
import io.github.johnnycube.kubekmp.stream.PortForwardConnection
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.PortForwardSessions
import io.github.johnnycube.kubekmp.transport.AttemptOutcome
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialExecutor
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.EngineErrors
import io.github.johnnycube.kubekmp.transport.EngineTrust
import io.github.johnnycube.kubekmp.transport.HttpMethod
import io.github.johnnycube.kubekmp.transport.RetryDecision
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.WebSocketQueues
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.github.johnnycube.kubekmp.writes.WriteKind
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.ClientEngineClosedException
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.contentLength
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The [KubeClient] over Ktor, for one cluster. Build it with [KubeClients.create], which picks the right engine
 * for the connection from a process-wide pool. The constructor takes an engine directly for tests and for
 * consumers with their own engine; that engine must have been created for `connection.tls`. The trust a write reports
 * (`OutgoingWrite.trust`, and its `tlsServerName`) is read from the engine, as kube-kmp's factory recorded it, not
 * from [connection]: an engine of another TLS setup reports its own, and an engine none of kube-kmp's factories built
 * reports `TrustKind.UNKNOWN`, which a check that binds writes to a confirmed trust refuses.
 *
 * Every call follows the same flow (see `docs/integration/transport-and-client.md`, "Guidance"):
 * 1. The request comes from `KubeRequests`; its URL is `endpoint.url(pathAndQuery)`, appended to the base path,
 *    never resolved. A request to any other origin is refused before it is sent.
 * 2. Credentials come from the [ClusterConnection]'s source through [CredentialExecutor]: the token is written
 *    into `Authorization` only inside the attempt, never over `http`. For a read a 401 leads to one `onUnauthorized`
 *    call and at most one retry. A write or an upgrade is never sent again after an answer: its 401 ends the call
 *    (`CredentialExecutor.executeOnce`, which asks the source for renewed credentials only when the 401 is the API
 *    server's refusal of them, never for an admission webhook's).
 * 3. Around that, `RetryPolicy` retries the transient failures of reads (connect failures and 429 for every method,
 *    other transient failures for GET only, `Retry-After` honoured). A write is tried again only after an attempt
 *    whose engine failure proves nothing left (`EngineErrors.neverSent`: the connect failed), never after an answer
 *    (a 429, a 5xx) or a failure that may have come after the request left. The engines never send a request a
 *    second time on their own, so a write whose connection broke after it was sent fails with `ConnectionLost` and
 *    is not sent again. Watches and logs are retried only when the connection broke before any answer arrived (a
 *    pooled connection the server had closed), never after their answer started.
 * 4. Redirects are refused (`TransportFailure.RedirectRefused`); an error answer becomes
 *    `KubeException.Api.fromResponse` with the code from the status line; the engine failures kube-kmp knows become
 *    `KubeException.Transport` without the engine exception as cause. One it does not know, a fault of the engine and
 *    not of the network, reaches the caller as it is.
 * 5. Bodies are read with the body limit, counted after decompression, and decoded with the JSON limits.
 * 6. The `Warning` headers of every answer, of every attempt, success or error, go to the innermost `collectWarnings`
 *    in the caller's coroutine context, and an error answer's also to its `KubeException.Api.warnings`. Not those of
 *    a read through a Service proxy ([serviceProxyGet]): there the workload writes them, not the API server.
 *
 * Watches ([watch], [watchTable]) run without a request timeout. Their headers must arrive within `Timeouts.read`,
 * else the flow fails with `Timeout(READ)`. Lines are framed with the watch line limit and decoded one by one into
 * a plain cold flow, so a slow collector suspends reading from the network. When no byte arrives for
 * `Timeouts.watchIdle` the flow fails with `Timeout(WATCH_IDLE)`.
 *
 * The writes are this client's writer (`writer(check)`), an inner object over the same [exchange] flow, which adds one
 * step to it: right before each attempt is handed to the engine, after its credentials and after every wait, the
 * writer asks the caller's `SendCheck` about exactly what is about to leave, and a refusal ends the call with
 * `KubeException.NotSent`. Reads never ask it. The body a check sees is the byte array that is sent. On an engine that
 * queues requests and asks a gate where they leave the queue (`SendGates`: the OkHttp engines of kube-kmp), the check
 * is asked once more there, for the same attempt.
 *
 * Exec upgrades one GET to a WebSocket through the same engine, credential executor and checks as every other call
 * (origin, redirects, the writer's check before the upgrade, which is sent once, a 401 included), and runs the session of
 * `ExecSessions` over it. A refused upgrade becomes the same `KubeException.Api` as a REST answer with that status;
 * 403 with an empty body is the server refusing every offered subprotocol and becomes `TransportFailure.Protocol`.
 *
 * Port-forward opens one WebSocket per connection the same way and runs the connection of `PortForwardSessions`
 * over it.
 *
 * Logs ([logs]) stream the same way, framed by `LogLineFramer` with the log line limit. Without follow, silence
 * longer than `Timeouts.read` fails with `Timeout(READ)`; a followed log has no timeout after the connection is
 * made.
 *
 * [close] cancels calls in flight and releases the Ktor client; the engine belongs to the pool and stays open for
 * other clusters with the same TLS settings. A call after the close fails with `KubeClientClosedException` with
 * `maybeSent` false; a call the close cut short fails with it too, `maybeSent` true once the call had handed a request
 * to the engine. So does a call on an engine that was closed under the client. A request the fence of the OkHttp
 * engines refuses fails with `KubeFenceRefusedException`.
 *
 * Nothing is logged. Install an [HttpEventListener] for a redacted request log.
 */
@OptIn(KubeClientImplementation::class)
public class KtorKubeClient(
    private val connection: ClusterConnection,
    engine: HttpClientEngine,
    private val config: KubeClientConfig = KubeClientConfig(),
    private val random: Random = Random.Default,
    private val listener: HttpEventListener? = null,
) : KubeClient {
    private val endpoint = connection.endpoint
    private val transport = config.transport
    private val limits = transport.limits
    private val executor = CredentialExecutor(endpoint, connection.credentials)
    private val lifecycle = SupervisorJob()

    /** Completes when the client is closed. An informer that waits between two calls ends with it. */
    internal val closing: Job get() = lifecycle

    /** True on the OkHttp engines of kube-kmp, which ask a write's check again where it leaves their queue. */
    private val asksWhereItLeaves = SendGates.covers(engine)

    /** What the engine verifies servers with, as kube-kmp's factory recorded it; null for an engine built elsewhere. */
    private val engineTrust = EngineTrust.of(engine)

    /**
     * `OutgoingWrite.tlsServerName`: the override the engine verifies with (the connection's for an engine built
     * elsewhere), lowercased; none over http or when no certificate is verified.
     */
    private val tlsServerName: String? = run {
        val tls = engineTrust?.let { it.trust to it.serverName } ?: (connection.tls.trust to connection.tls.serverName)
        val (trust, name) = tls
        name?.lowercase()?.takeIf { endpoint.isHttps && trust != null && trust !is TlsTrust.InsecureAcknowledged }
    }

    /** `OutgoingWrite.trust`: what the engine verifies the server with, the same for every attempt of this client. */
    private val trust: ConnectionTrust = describeTrust(endpoint, engineTrust)

    @Volatile
    private var closed = false

    private val http = HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout)
        install(WebSockets) {
            // The engine refuses a larger frame by its header (one byte more: the channel byte). Ktor sets this when the
            // client takes the session; for the frames before, the engine of PlainHttpEngineFactory has the limit itself.
            // A CIO engine built elsewhere has none until then. OkHttp's engine throws when a limit is set; there
            // KtorFrameSocket checks the message once it has arrived.
            if (WebSocketQueues.takesFrameLimit(engine)) {
                // Below Int.MAX_VALUE, which is Ktor's "no limit".
                maxFrameSize = minOf(limits.maxWebSocketFrameBytes + 1L, Int.MAX_VALUE - 1L)
            }
            // A bounded outgoing channel: sending waits while an engine that waits for the network is behind
            // (KtorFrameSocket). The incoming channel stays unbounded; OkHttp's engine refuses any other.
            channels {
                outgoing = bounded(KtorFrameSocket.OUTGOING_FRAMES)
            }
        }
        // On an engine that fences, every request of this client is marked: it leaves only as a read, or through the
        // writer with a gate (SendGates). Installed on the client, so no request of it goes without.
        if (asksWhereItLeaves) {
            val mark = SendGates.apiMark(endpoint.basePath)
            val proxyMark = SendGates.serviceProxyMark(endpoint.basePath)
            install(
                createClientPlugin("KubeKmpApiMark") {
                    onRequest { request, _ ->
                        val proxied = request.attributes.contains(SERVICE_PROXY_READ)
                        request.headers[SendGates.MARK_HEADER] = if (proxied) proxyMark else mark
                    }
                },
            )
        }
    }

    /**
     * The discovery cache of this client, for callers that need `refresh`, `resolve` with refresh-on-miss, or
     * `invalidate`. [discovery] answers from it. Documents are revalidated with their ETag.
     */
    public val discoveryCache: DiscoveryCache = DefaultDiscoveryCache(
        fetcher = { path, accept, etag -> fetchDiscovery(path, accept, etag) },
        refreshOnMissInterval = config.discoveryRefreshOnMissInterval,
    )

    // Discovery fetches its documents through exchange, each a call with a trace of its own. A close between two of
    // them cuts this one short after earlier documents were fetched, so it counts as one that may have sent.
    override suspend fun discovery(): DiscoveryIndex = guarded(CallTrace(handed = true)) { discoveryCache.index() }

    override suspend fun serverVersion(): ServerVersion =
        exchange(KubeRequests.serverVersion()) { KubeResponses.serverVersion(bodyText(it)) }

    override suspend fun get(target: ObjectRef, options: GetOptions): KubeObject =
        exchange(KubeRequests.get(target, options)) { KubeResponses.obj(bodyText(it), limits.json) }

    override suspend fun list(target: CollectionRef, options: ListOptions): KubeList {
        val spec = KubeRequests.list(target, options)
        return exchange(spec) { KubeResponses.list(bodyText(it, spec), limits.json) }
    }

    override suspend fun listTable(target: CollectionRef, options: ListOptions, table: TableOptions): KubeTable {
        val spec = KubeRequests.listTable(target, options, table)
        return exchange(spec) { KubeResponses.table(bodyText(it, spec), limits.json) }
    }

    override fun watch(target: CollectionRef, options: WatchOptions): Flow<WatchEvent<KubeObject>> = flow {
        val spec = KubeRequests.watch(target, options)
        exchange(spec) { response ->
            currentCoroutineContext()[WatchOpenListener]?.onOpen?.invoke()
            streamLines(response) { line ->
                WatchEvents.eventOrThrow(WatchEvents.parseLine(line, limits.json))?.let { emitDownstream(it) }
            }
        }
    }

    override fun watchTable(target: CollectionRef, options: WatchOptions, table: TableOptions): Flow<TableWatchEvent> = flow {
        val spec = KubeRequests.watchTable(target, options, table)
        exchange(spec) { response ->
            // One decoder per connection: it carries the columns of the first event forward.
            val decoder = TableWatchDecoder(slim = table.includeObject == IncludeObject.OBJECT, limits = limits.json)
            currentCoroutineContext()[WatchOpenListener]?.onOpen?.invoke()
            streamLines(response) { line ->
                for (event in decoder.decode(line)) emitDownstream(event)
            }
        }
    }

    override fun logs(pod: ObjectRef, options: LogOptions): Flow<LogLine> {
        // Built now, so a wrong reference fails at the call, before anyone collects.
        val spec = KubeRequests.logs(pod, options)
        return flow {
            exchange(spec) { response ->
                val framer = LogLineFramer(limits.maxLogLineBytes, options.timestamps)
                val idle = if (spec.stream == StreamKind.LOG_FOLLOW) null else transport.timeouts.read
                readStream(response, idle, TimeoutPhase.READ, "The log stream was silent too long") { buffer, count ->
                    for (line in framer.push(buffer, 0, count)) emitDownstream(line)
                }
                framer.finish()?.let { emitDownstream(it) }
            }
        }
    }

    override suspend fun review(resource: ReviewResource, body: KubeObject): KubeObject =
        exchange(KubeRequests.review(resource, body)) { KubeResponses.obj(bodyText(it), limits.json) }

    override suspend fun getRaw(request: RawGet): RawResponse {
        val spec = KubeRequests.raw(request)
        return exchange(spec) { RawResponse(it.status.value, it.headers[HttpHeaders.ContentType], bodyBytes(it, spec)) }
    }

    override suspend fun serviceProxyGet(request: ServiceProxyGet): RawResponse {
        val spec = KubeRequests.serviceProxy(request)
        return exchange(spec) { RawResponse(it.status.value, it.headers[HttpHeaders.ContentType], bodyBytes(it, spec)) }
    }

    override fun close() {
        closed = true
        lifecycle.cancel()
        http.close()
    }

    override fun toString(): String = "KtorKubeClient($endpoint)"

    /** The writer of `writer(check)`: this client, asking [check] before every attempt. */
    @OptIn(KubeWriteApi::class)
    internal fun newWriter(check: SendCheck): KubeWriter = Writer(check)

    /**
     * The writes, over this client's own [exchange] and [webSocket]: the same server, TLS settings, engine, credential
     * executor, retry policy, timeouts and limits as every read. Each request is built before any I/O, as before, and
     * each attempt asks [check] (see [askCheck]). Private: no public class of the client has a writes supertype.
     * Marked, not opted in: code of this client that builds one needs an opt-in, and only [newWriter] has it.
     */
    @KubeWriteApi
    @OptIn(KubeHandleImplementation::class)
    private inner class Writer(private val check: SendCheck) : KubeWriter {
        override suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions): KubeObject {
            val spec = KubeRequests.create(target, obj, options, config.defaultFieldManager)
            return exchange(spec, write = WriteIntent.of(WriteKind.CREATE, target, check)) { KubeResponses.obj(bodyText(it), limits.json) }
        }

        override suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions): KubeObject {
            val spec = KubeRequests.update(target, obj, options, config.defaultFieldManager)
            return exchange(spec, write = WriteIntent.of(WriteKind.UPDATE, target, check)) { KubeResponses.obj(bodyText(it), limits.json) }
        }

        override suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions): KubeObject {
            val spec = KubeRequests.patch(target, patch, options, config.defaultFieldManager)
            return exchange(spec, write = WriteIntent.of(WriteKind.PATCH, target, check)) { KubeResponses.obj(bodyText(it), limits.json) }
        }

        override suspend fun delete(target: ObjectRef, options: DeleteOptions): DeleteResult {
            val spec = KubeRequests.delete(target, options)
            return exchange(spec, write = WriteIntent.of(WriteKind.DELETE, target, check)) {
                KubeResponses.delete(it.status.value, bodyText(it), limits.json)
            }
        }

        override suspend fun deleteCollection(
            target: CollectionRef,
            list: ListOptions,
            options: DeleteOptions,
            everything: Boolean,
        ): DeleteCollectionResult {
            val spec = KubeRequests.deleteCollection(target, list, options, everything)
            return exchange(spec, write = WriteIntent.of(WriteKind.DELETE_COLLECTION, target, check)) {
                KubeResponses.deletedCollection(it.status.value, bodyText(it), limits.json)
            }
        }

        override suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R {
            // Built now, so a wrong reference fails before any I/O.
            val spec = KubeRequests.exec(pod, options)
            val write = WriteIntent.of(WriteKind.EXEC, pod.subresource(EXEC), check)
            return webSocket(
                spec,
                options.protocols.map {
                    it.header
                },
                write,
            ) { socket -> ExecSessions.run(socket, options, limits, block) }
        }

        override suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R {
            // Built now, so a wrong reference fails before any I/O.
            val spec = KubeRequests.portForward(pod, options)
            val write = WriteIntent.of(WriteKind.PORT_FORWARD, pod.subresource(PORT_FORWARD), check)
            return webSocket(spec, listOf(PortForwardSessions.SUBPROTOCOL), write) { socket ->
                PortForwardSessions.run(socket, options, limits, block)
            }
        }

        override fun toString(): String = "KubeWriter($endpoint)"
    }

    /** What a write is, besides its request and its attempt: the call, its target and the caller's check. */
    private class WriteIntent(
        val kind: WriteKind,
        val check: SendCheck,
        val group: String,
        val version: String,
        val resource: String,
        val subresource: String?,
        val namespace: String?,
        val name: String?,
    ) {
        companion object {
            fun of(kind: WriteKind, target: ObjectRef, check: SendCheck): WriteIntent {
                val gvr = target.resource.resource
                return WriteIntent(kind, check, gvr.group, gvr.version, gvr.resource, target.subresource, target.namespace, target.name)
            }

            fun of(kind: WriteKind, target: CollectionRef, check: SendCheck): WriteIntent {
                val gvr = target.resource.resource
                return WriteIntent(kind, check, gvr.group, gvr.version, gvr.resource, null, target.namespace, null)
            }
        }
    }

    /**
     * Asks the check of [write] about attempt [attempt] of [spec], right before it is handed to the engine: after the
     * credentials of the attempt were resolved and after every wait of the client. A refusal, or a check that throws,
     * is [KubeException.NotSent] with the failures of the attempts before as its suppressed exceptions; a cancellation
     * stays a cancellation. Returns what the check saw.
     */
    private fun askCheck(
        write: WriteIntent,
        spec: RequestSpec,
        body: ByteArray?,
        attempt: Int,
        earlier: List<KubeException>,
    ): OutgoingWrite {
        val outgoing = OutgoingWrite(
            kind = write.kind,
            method = spec.method.name,
            server = endpoint.toString(),
            tlsServerName = tlsServerName,
            trust = trust,
            group = write.group,
            version = write.version,
            resource = write.resource,
            subresource = write.subresource,
            namespace = write.namespace,
            name = write.name,
            query = spec.query,
            contentType = spec.contentType.takeIf { body != null },
            body = body,
            attempt = attempt,
            earlierFailures = earlier,
        )
        val allowed = try {
            write.check.allows(outgoing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw notSent(NotSentReason.CHECK_FAILED, attempt, e, earlier)
        }
        if (!allowed) throw notSent(NotSentReason.REFUSED, attempt, null, earlier)
        return outgoing
    }

    /**
     * The gate of a write's attempt on an engine that asks where a request leaves its queue ([SendGates]), or null on
     * any other engine: [outgoing] was allowed by the check right before the engine got it, and the engine asks the
     * check once more, about the same [outgoing], when it lets the request out of its queue.
     */
    private fun lastWord(write: WriteIntent, outgoing: OutgoingWrite, earlier: List<KubeException>): LastWord? =
        if (asksWhereItLeaves) LastWord(write.check, outgoing, earlier.toList()) else null

    /**
     * The check asked once more on the engine's thread, where the request leaves the engine's queue. Its answer for the
     * caller is [failure]: the [KubeException.NotSent] of a refusal or of a check that threw an exception, or a
     * cancellation or an error the check threw, each rethrown unchanged on the caller's coroutine. The engine itself
     * only learns "no".
     */
    private inner class LastWord(
        private val check: SendCheck,
        private val outgoing: OutgoingWrite,
        private val earlier: List<KubeException>,
    ) {
        @Volatile
        var failure: Throwable? = null
            private set

        fun ask(): Boolean {
            val allowed = try {
                check.allows(outgoing)
            } catch (e: CancellationException) {
                failure = e
                return false
            } catch (e: Exception) {
                failure = notSent(NotSentReason.CHECK_FAILED, outgoing.attempt, e, earlier)
                return false
            } catch (e: Throwable) {
                failure = e
                return false
            }
            if (!allowed) failure = notSent(NotSentReason.REFUSED, outgoing.attempt, null, earlier)
            return allowed
        }
    }

    /** Runs [block] with the gate header of [gate] open, if any, and closes the gate after the attempt. */
    private inline fun <R> gated(gate: LastWord?, block: (List<Pair<String, String>>) -> R): R {
        if (gate == null) return block(emptyList())
        val registration = SendGates.open(gate::ask)
        try {
            return block(listOf(SendGates.HEADER to registration.id))
        } finally {
            registration.close()
        }
    }

    /** The headers of a request as sent, for the listener: without the gate's and the mark, which never leave the engine. */
    private fun sent(entries: Set<Map.Entry<String, List<String>>>): List<Pair<String, String>> =
        entries.filterNot {
            it.key.equals(SendGates.HEADER, ignoreCase = true) || it.key.equals(SendGates.MARK_HEADER, ignoreCase = true)
        }.flatMap { (name, values) ->
            values.map {
                name to
                    it
            }
        }

    private fun notSent(reason: NotSentReason, attempt: Int, cause: Throwable?, earlier: List<KubeException>): KubeException.NotSent =
        KubeException.NotSent(reason, attempt, cause).apply { earlier.forEach(::addSuppressed) }

    private suspend fun fetchDiscovery(path: String, accept: String, etag: String?): DiscoveryFetch {
        val spec = RequestSpec(HttpMethod.GET, path, accept = accept)
        val headers = etag?.let { listOf(HttpHeaders.IfNoneMatch to it) }.orEmpty()
        return exchange(spec, headers, allowNotModified = etag != null) { response ->
            if (response.status.value == NOT_MODIFIED) {
                DiscoveryFetch.NotModified
            } else {
                val document = KubeJson.parseObject(bodyText(response), limits.json, what = "discovery")
                DiscoveryFetch.Fetched(document, response.headers[HttpHeaders.ETag])
            }
        }
    }

    /**
     * One call: lifecycle guard, retry loop, credential executor, one HTTP attempt. [handle] runs for a 2xx
     * answer (or 304 when [allowNotModified]) while the response is open, so streaming bodies are read inside it.
     */
    private suspend fun <R> exchange(
        spec: RequestSpec,
        headers: List<Pair<String, String>> = emptyList(),
        allowNotModified: Boolean = false,
        write: WriteIntent? = null,
        handle: suspend (HttpResponse) -> R,
    ): R = guarded { trace ->
        var attempt = 1
        var result: Result<R>? = null
        val progress = AttemptProgress(sentOnce = write != null)
        val body = spec.body?.encodeToByteArray()
        // Every HTTP attempt counts, a read's retry after a 401 included: for a write that is the attempt the check is
        // told, and the failures before it are its earlier failures.
        var sent = 0
        val earlier = ArrayList<KubeException>()
        val singleAttempt = currentCoroutineContext()[SingleAttemptKey] != null
        while (result == null) {
            progress.reset()
            try {
                result = Result.success(
                    if (write == null) {
                        executor.execute { credentials ->
                            progress.reset()
                            sent++
                            attempt(spec, body, credentials, headers, allowNotModified, progress, null, trace, handle)
                        }
                    } else {
                        // A write is never sent again after an answer: a 401 ends it here (executeOnce), any other
                        // error answer below.
                        executor.executeOnce { credentials ->
                            progress.reset()
                            sent++
                            val gate = lastWord(write, askCheck(write, spec, body, sent, earlier), earlier)
                            attempt(spec, body, credentials, headers, allowNotModified, progress, gate, trace, handle)
                        }
                    },
                )
            } catch (e: KubeException) {
                val decision = when {
                    // Again only when the engine's failure proves the attempt never left: the connect failed.
                    write != null ->
                        if (progress.neverSent) transport.retry.decide(attempt, spec.method, e, random) else RetryDecision.GiveUp
                    // Through a Service proxy, again only when the engine proves the attempt never left, as for a
                    // write: an answer, also an error, is the workload's or about it, and after a timeout or a lost
                    // connection the workload may have worked on it.
                    spec.serviceProxy ->
                        if (progress.neverSent) transport.retry.decide(attempt, spec.method, e, random) else RetryDecision.GiveUp
                    // The caller waits and asks again itself (the informer): only the retry below, for a connection that
                    // the server had closed, is left to do here.
                    !spec.streaming && !singleAttempt -> transport.retry.decide(attempt, spec.method, e, random)
                    // A stream is retried only when its connection broke before any answer, as on a pooled connection
                    // the server had closed: nothing reached the collector yet. Once the answer started, never. A watch
                    // whose headers did not arrive in time (`Timeout(READ)` from untilHeaders) is not retried either:
                    // on a dead pooled connection the engine would likely reuse it and wait again; the caller (the
                    // informer) watches or lists again instead.
                    !progress.arrived && e is KubeException.Transport && e.failure == TransportFailure.ConnectionLost ->
                        transport.retry.decide(attempt, spec.method, e, random)
                    else -> RetryDecision.GiveUp
                }
                when (decision) {
                    is RetryDecision.Retry -> {
                        earlier += e
                        delay(decision.delay)
                        attempt++
                    }
                    RetryDecision.GiveUp -> result = Result.failure(e)
                }
            }
        }
        result.getOrThrow()
    }

    private suspend fun <R> attempt(
        spec: RequestSpec,
        body: ByteArray?,
        credentials: Credentials,
        headers: List<Pair<String, String>>,
        allowNotModified: Boolean,
        progress: AttemptProgress,
        gate: LastWord?,
        trace: CallTrace,
        handle: suspend (HttpResponse) -> R,
    ): AttemptOutcome<R> = gated(gate) { gateHeader ->
        val url = endpoint.url(spec.pathAndQuery)
        check(url.startsWith(endpoint.toString() + "/")) { "A request left the endpoint" }
        val started = TimeSource.Monotonic.markNow()
        var sentHeaders: List<Pair<String, String>> = emptyList()
        val statement = buildingRequest {
            http.prepareRequest {
                build(spec, body, url, credentials, headers + gateHeader)
                sentHeaders = sent(this.headers.entries())
            }
        }
        val handedBefore = trace.handed
        trace.handed = true
        try {
            untilHeaders(spec, progress) {
                statement.execute { response ->
                    progress.headersArrived()
                    report(spec, response.status.value, null, started, sentHeaders, response)
                    val warnings = if (spec.serviceProxy) emptyList() else warnings(response)
                    val status = response.status.value
                    when {
                        status == UNAUTHORIZED -> {
                            val error = KubeException.Api.fromResponse(status, errorBody(response, spec), null, warnings)
                            // Through a Service proxy a 401 is final: the workload's says nothing of the credentials,
                            // which the API server took off, and it can copy the API server's own refusal. The next
                            // call that is no proxy read renews them if they were the cause.
                            if (spec.serviceProxy) throw error
                            AttemptOutcome.Unauthorized(error)
                        }
                        status == NOT_MODIFIED && allowNotModified -> AttemptOutcome.Done(handle(response))
                        status in REDIRECTS -> throw KubeException.Transport(TransportFailure.RedirectRefused, "The server sent a redirect")
                        status !in SUCCESS -> {
                            throw KubeException.Api.fromResponse(
                                status,
                                errorBody(response, spec),
                                response.headers[HttpHeaders.RetryAfter],
                                warnings,
                            )
                        }
                        else -> AttemptOutcome.Done(handle(response))
                    }
                }
            }
        } catch (e: DownstreamFailure) {
            throw e.original
        } catch (e: CancellationException) {
            throw notOurs(e)
        } catch (e: KubeException) {
            throw e
        } catch (_: ClientEngineClosedException) {
            trace.handed = handedBefore // Ktor looks before it hands the request on: nothing of this attempt left.
            throw KubeClientClosedException(maybeSent = handedBefore)
        } catch (e: Throwable) {
            // Refused where it left the engine's queue: nothing was sent, and there is no failure to report.
            gate?.failure?.let { throw it }
            progress.neverSent = EngineErrors.neverSent(e)
            val mapped = engineFailure(e).let { if (progress.sentOnce) maybeSent(it, progress.neverSent) else it }
            if (mapped is KubeException.Transport && sentHeaders.isNotEmpty()) {
                report(spec, null, mapped.failure, started, sentHeaders, null)
            }
            throw mapped
        }
    }

    /**
     * One WebSocket for [spec], offering [subprotocols], open while [session] runs: lifecycle guard, credential
     * executor, one upgrade attempt, never sent again: a 401 of the upgrade ends the call ([CredentialExecutor.executeOnce]),
     * so a command never starts twice. Exec and port-forward run their sessions here, over the same [FrameSocket].
     */
    private suspend fun <R> webSocket(
        spec: RequestSpec,
        subprotocols: List<String>,
        write: WriteIntent,
        session: suspend (FrameSocket) -> R,
    ): R = guarded { trace ->
        executor.executeOnce { credentials ->
            val gate = lastWord(write, askCheck(write, spec, null, 1, emptyList()), emptyList())
            webSocketAttempt(spec, credentials, subprotocols, gate, trace, session)
        }
    }

    private suspend fun <R> webSocketAttempt(
        spec: RequestSpec,
        credentials: Credentials,
        subprotocols: List<String>,
        gate: LastWord?,
        trace: CallTrace,
        session: suspend (FrameSocket) -> R,
    ): AttemptOutcome<R> = gated(gate) { gateHeader ->
        val url = endpoint.url(spec.pathAndQuery)
        check(url.startsWith(endpoint.toString() + "/")) { "A request left the endpoint" }
        val webSocketUrl = if (url.startsWith("https://")) {
            "wss://" + url.removePrefix("https://")
        } else {
            "ws://" +
                url.removePrefix("http://")
        }
        val started = TimeSource.Monotonic.markNow()
        var sentHeaders: List<Pair<String, String>> = emptyList()
        val statement = buildingRequest {
            http.prepareRequest {
                build(
                    spec,
                    null,
                    webSocketUrl,
                    credentials,
                    listOf(HttpHeaders.SecWebSocketProtocol to subprotocols.joinToString(", ")) + gateHeader,
                )
                sentHeaders = sent(this.headers.entries())
            }
        }
        trace.handed = true
        try {
            statement.execute { response ->
                val status = response.status.value
                report(spec, status, null, started, sentHeaders, response)
                val warnings = warnings(response)
                if (status != SWITCHING_PROTOCOLS) return@execute refusedUpgrade(status, refusalBody(response), subprotocols, warnings)
                val socket =
                    KtorFrameSocket(
                        response.body<DefaultClientWebSocketSession>(),
                        response.headers[HttpHeaders.SecWebSocketProtocol],
                        limits,
                    )
                val result = try {
                    session(socket)
                } catch (e: KubeException) {
                    throw e
                } catch (e: Throwable) {
                    throw DownstreamFailure(e)
                }
                AttemptOutcome.Done(result)
            }
        } catch (e: DownstreamFailure) {
            throw e.original
        } catch (e: CancellationException) {
            throw notOurs(e)
        } catch (e: KubeException) {
            throw e
        } catch (_: ClientEngineClosedException) {
            trace.handed = false
            throw KubeClientClosedException(maybeSent = false)
        } catch (e: Throwable) {
            gate?.failure?.let { throw it }
            val refusal = EngineErrors.upgradeRefusal(e)
            if (refusal != null) {
                report(spec, refusal.status, null, started, sentHeaders, null)
                return@gated refusedUpgrade(refusal.status, refusal.body, subprotocols)
            }
            val mapped = maybeSent(engineFailure(e), EngineErrors.neverSent(e))
            if (mapped is KubeException.Transport && sentHeaders.isNotEmpty()) {
                report(spec, null, mapped.failure, started, sentHeaders, null)
            }
            throw mapped
        }
    }

    /**
     * [error] when the call was cancelled, by its caller or by [close]; otherwise the engine gave the request up on its
     * own, which Ktor reports as a cancellation as well: a lost connection. A cancellation that nobody asked for would
     * end the caller's coroutine without a word.
     */
    private suspend fun notOurs(error: CancellationException): Throwable =
        if (!currentCoroutineContext().isActive) error else KubeException.Transport(TransportFailure.ConnectionLost)

    /**
     * The body of a refused upgrade that the engine handed over as a response (CIO), or null: Ktor's WebSockets
     * plugin fails every read of the body of an upgrade that was not answered with 101, so only the status is known.
     */
    private suspend fun refusalBody(response: HttpResponse): String? = try {
        errorBody(response)
    } catch (e: CancellationException) {
        throw e
    } catch (ignored: Exception) {
        null // The refusal itself is the failure and is thrown by the caller; its text is only an addition.
    }

    /**
     * The outcome of an upgrade answered with [status] instead of 101: a 401 for the credential executor, otherwise
     * the failure. [body] is null when the engine dropped it, empty when the server sent none.
     */
    private fun refusedUpgrade(
        status: Int,
        body: String?,
        subprotocols: List<String>,
        warnings: List<KubeWarning> = emptyList(),
    ): AttemptOutcome<Nothing> = when {
        status == UNAUTHORIZED -> AttemptOutcome.Unauthorized(KubeException.Api.fromResponse(status, body, null, warnings))
        status in REDIRECTS -> throw KubeException.Transport(TransportFailure.RedirectRefused, "The server sent a redirect")
        // golang.org/x/net/websocket, which the API server and the kubelet use, answers a handshake whose
        // subprotocols it does not support with a bare 403. Its own 403s always carry a Status.
        status == FORBIDDEN && body != null && body.isBlank() -> throw KubeException.Transport(
            TransportFailure.Protocol("The server accepted none of the offered subprotocols"),
            "WebSocket upgrade refused for ${subprotocols.joinToString(", ")}",
        )
        // Through the v4 path the kubelet's own refusal arrives as plain text, which is no Status and would be
        // dropped. These name only a container, or a pod and its namespace, DNS names, so they are kept as the message:
        // `container not found ("c")` for exec, `pod not found ("p_ns")` for a port-forward to a pod that ended.
        body != null && (KUBELET_CONTAINER_NOT_FOUND.matches(body.trim()) || KUBELET_POD_NOT_FOUND.matches(body.trim())) ->
            throw KubeException.Api(KubeStatus(code = status, status = "Failure", message = body.trim()), null, warnings)
        else -> throw KubeException.Api.fromResponse(status, body, null, warnings)
    }

    /**
     * The `Warning` headers of an answer, handed to the innermost `collectWarnings` of the call: this runs on the
     * caller's coroutine, inside `execute`, so its context is the call's. Returned for the error the answer may become.
     */
    private suspend fun warnings(response: HttpResponse): List<KubeWarning> {
        val parsed = KubeWarnings.parse(response.headers.getAll(KubeWarnings.HEADER).orEmpty())
        KubeWarnings.deliver(currentCoroutineContext(), parsed)
        return parsed.warnings
    }

    private fun HttpRequestBuilder.build(
        spec: RequestSpec,
        body: ByteArray?,
        url: String,
        credentials: Credentials,
        extra: List<Pair<String, String>>,
    ) {
        method = io.ktor.http.HttpMethod.parse(spec.method.name)
        url(url)
        // An upgrade carries no Accept: the API server answers `Accept: application/json` with 406 there (seen on 1.37),
        // and sends its errors as JSON without it.
        if (spec.stream != StreamKind.WEBSOCKET) header(HttpHeaders.Accept, spec.accept)
        header(HttpHeaders.UserAgent, transport.userAgent)
        if (!transport.gzip) header(HttpHeaders.AcceptEncoding, "identity")
        if (credentials is Credentials.Bearer) header(HttpHeaders.Authorization, "Bearer ${credentials.token.reveal()}")
        for ((name, value) in extra) header(name, value)
        // The exact bytes a write's check saw (OutgoingWrite.body), sent as they are.
        if (body != null) setBody(ByteArrayContent(body, ContentType.parse(spec.contentType ?: KubeMediaTypes.JSON)))
        if (spec.serviceProxy) attributes.put(SERVICE_PROXY_READ, Unit)
        val timeouts = transport.timeouts
        timeout {
            connectTimeoutMillis = timeouts.connect.inWholeMilliseconds
            when (spec.stream) {
                StreamKind.NONE -> {
                    socketTimeoutMillis = (spec.timeout ?: timeouts.read).inWholeMilliseconds
                    requestTimeoutMillis = (spec.timeout ?: timeouts.request).inWholeMilliseconds
                }
                // A log without follow may take long as a whole, but it must not stall.
                StreamKind.LOG -> {
                    socketTimeoutMillis = timeouts.read.inWholeMilliseconds
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
                // The watch idle timer replaces both; a watch lives as long as the server keeps it open, a followed
                // log as long as the container runs.
                // Until the upgrade; after it the engines have no socket timeout, the WebSocket pings take over.
                StreamKind.WEBSOCKET -> {
                    socketTimeoutMillis = timeouts.read.inWholeMilliseconds
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
                StreamKind.WATCH, StreamKind.LOG_FOLLOW -> {
                    socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            }
        }
    }

    /**
     * Runs [block], which calls [AttemptProgress.headersArrived] of [progress] once the response headers arrived. For
     * a watch the wait for them is limited to `Timeouts.read` and fails with `Timeout(READ)`, which is not retried
     * (see [exchange]): a watch has no socket timeout, because its body
     * may be quiet for minutes, so without this limit a watch sent over a dead connection (an HTTP/2 connection
     * whose peer vanished) would wait for ever, and the watch idle timer starts only with the body. The read
     * timeout, not `watchIdle`, because the server answers a watch at once, as any other request; and `READ`, not
     * `WATCH_IDLE`, because the watch never started. Other requests run as they are: the engine's socket timeout
     * covers their headers, and a followed log keeps only the connect timeout: the kubelet sends the headers with the
     * first line, which a quiet container may never write. The HTTP/2 ping of the engine finds a dead connection there.
     */
    private suspend fun <R> untilHeaders(spec: RequestSpec, progress: AttemptProgress, block: suspend () -> R): R {
        if (spec.stream != StreamKind.WATCH) return block()
        return coroutineScope {
            val deadline = launch {
                delay(transport.timeouts.read)
                throw KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.READ), "The server did not answer the watch in time")
            }
            progress.headerDeadline = deadline
            try {
                block()
            } finally {
                deadline.cancel()
            }
        }
    }

    /** Reads a watch body line by line, failing with `Timeout(WATCH_IDLE)` after `watchIdle` without bytes. */
    private suspend fun streamLines(response: HttpResponse, onLine: suspend (String) -> Unit) {
        val framer = WatchLineFramer(limits.maxWatchLineBytes)
        readStream(response, transport.timeouts.watchIdle, TimeoutPhase.WATCH_IDLE, "The watch was silent too long") { buffer, count ->
            for (line in framer.push(buffer, 0, count)) onLine(line)
        }
        framer.finish()?.let { onLine(it) }
    }

    /**
     * Reads a streaming body chunk by chunk until the server ends it. [onChunk] gets the buffer and the number of bytes
     * read; it runs outside the idle timer, so a slow collector is never mistaken for a silent server. [idle] bounds
     * the wait for the next bytes and fails with `Timeout([phase])`; null waits as long as the stream stays open.
     */
    private suspend fun readStream(
        response: HttpResponse,
        idle: Duration?,
        phase: TimeoutPhase,
        silentMessage: String,
        onChunk: suspend (ByteArray, Int) -> Unit,
    ) {
        val channel: ByteReadChannel = response.bodyAsChannel()
        val buffer = ByteArray(STREAM_CHUNK)
        while (true) {
            val read = if (idle == null) {
                channel.readAvailable(buffer)
            } else {
                withTimeoutOrNull(idle) { channel.readAvailable(buffer) }
                    ?: throw KubeException.Transport(TransportFailure.Timeout(phase), silentMessage)
            }
            if (read < 0) break
            onChunk(buffer, read)
        }
        channel.closedCause?.let { throw it }
    }

    /** Emits to the collector; its exceptions, cancellations included, pass through the engine error mapping untouched. */
    private suspend fun <T> FlowCollector<T>.emitDownstream(value: T) {
        try {
            emit(value)
        } catch (e: Throwable) {
            throw DownstreamFailure(e)
        }
    }

    private suspend fun bodyBytes(response: HttpResponse, spec: RequestSpec? = null): ByteArray =
        BoundedBody.read(response.bodyAsChannel(), bodyLimit(spec), response.contentLength())

    /** The body limit of [spec]: its own, at most the client's. */
    private fun bodyLimit(spec: RequestSpec?): Long = minOf(spec?.maxBodyBytes ?: limits.maxBodyBytes, limits.maxBodyBytes)

    private suspend fun bodyText(response: HttpResponse, spec: RequestSpec? = null): String = bodyBytes(response, spec).decodeToString()

    /**
     * The error body for the `Status` it may hold; dropped, never fatal, when it is larger than the body limit or does not
     * arrive within the read timeout. A stream has no timeout of its own: its error would wait for ever on a server that
     * sends the headers and stalls.
     */
    private suspend fun errorBody(response: HttpResponse, spec: RequestSpec? = null): String? =
        withTimeoutOrNull(spec?.timeout ?: transport.timeouts.read) {
            BoundedBody.readOrNull(response.bodyAsChannel(), bodyLimit(spec), response.contentLength())
        }?.decodeToString()

    /**
     * For a write or an upgrade, whose caller reads `Unreachable` and a `Timeout` of the connect as "nothing was sent":
     * [mapped] keeps such a failure only when the engine proved it ([neverSent]). Otherwise (a connection reset whose
     * cause was a refused connect, an iOS "not connected to the internet" for a request under way) something of the
     * request may have left, so it is `ConnectionLost`, the shape of an outcome that is not known.
     */
    private fun maybeSent(mapped: Throwable, neverSent: Boolean): Throwable {
        if (neverSent || mapped !is KubeException.Transport) return mapped
        val failure = mapped.failure
        if (failure != TransportFailure.Unreachable && failure != TransportFailure.Timeout(TimeoutPhase.CONNECT)) return mapped
        return KubeException.Transport(
            TransportFailure.ConnectionLost,
            "ConnectionLost (the engine reported $failure, but not before the request left)",
        )
    }

    private fun engineFailure(error: Throwable): Throwable = when {
        // The fence refused a request of this client: a fault of kube-kmp, not of the network (SendGates).
        EngineErrors.refusedByFence(error) -> KubeFenceRefusedException()
        error is HttpRequestTimeoutException -> KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.REQUEST))
        error is ConnectTimeoutException -> KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.CONNECT))
        error is SocketTimeoutException -> KubeException.Transport(TransportFailure.Timeout(TimeoutPhase.READ))
        else -> EngineErrors.classify(error) ?: error
    }

    private fun report(
        spec: RequestSpec,
        status: Int?,
        failure: TransportFailure?,
        started: TimeSource.Monotonic.ValueTimeMark,
        sent: List<Pair<String, String>>,
        response: HttpResponse?,
    ) {
        val target = listener ?: return
        val received = response?.headers?.entries()?.flatMap { (name, values) -> values.map { name to it } }.orEmpty()
        target.onEvent(
            HttpEvent(
                method = spec.method,
                path = spec.path,
                status = status,
                failure = failure?.toString(),
                elapsed = started.elapsedNow(),
                requestHeaders = HttpEvent.redacted(sent),
                responseHeaders = if (spec.serviceProxy) HttpEvent.redactedOfWorkload(received) else HttpEvent.redacted(received),
            ),
        )
    }

    /**
     * Runs [block] so that [close] cancels it. A call after [close] fails with [KubeClientClosedException], nothing
     * sent; a call cut short by [close] fails with it too, `maybeSent` when a request of the call had been handed to
     * the engine ([CallTrace]). Cancellation of the caller propagates unchanged.
     */
    private suspend fun <R> guarded(trace: CallTrace = CallTrace(), block: suspend CoroutineScope.(CallTrace) -> R): R {
        if (closed) throw KubeClientClosedException(maybeSent = false)
        try {
            return coroutineScope {
                val scopeJob: Job = coroutineContext.job
                val registration = lifecycle.invokeOnCompletion { scopeJob.cancel("The client was closed") }
                try {
                    block(trace)
                } finally {
                    registration.dispose()
                }
            }
        } catch (e: CancellationException) {
            if (closed && currentCoroutineContext().isActive) throw KubeClientClosedException(maybeSent = trace.handed)
            throw e
        } catch (e: KubeException.Transport) {
            // The close may break the connection before its cancellation gets here.
            if (closed && e.failure == TransportFailure.ConnectionLost) throw KubeClientClosedException(maybeSent = trace.handed)
            throw e
        }
    }

    /**
     * Whether a call handed a request to the engine: set right before an attempt goes to it, read when [close] cut the
     * call short. Until then nothing of the call can have been sent. Not a coroutine context element: a watch or a log
     * emits from inside its call, and a flow refuses an emission from a context with an element its collector lacks.
     */
    private class CallTrace(handed: Boolean = false) {
        @Volatile
        var handed = handed
    }

    /**
     * How far the current attempt got. [headersArrived], called at the first line of the answer, marks it as arrived,
     * which the retry loop reads (a stream is retried only before it did), and stops the header deadline of a watch
     * ([untilHeaders]).
     */
    private class AttemptProgress(
        /** A write: an engine failure that does not prove nothing left is reported as one that may have ([maybeSent]). */
        val sentOnce: Boolean,
    ) {
        var arrived = false
            private set
        var headerDeadline: Job? = null

        /** Set when the attempt failed in the engine with a failure that proves nothing of it left (`EngineErrors.neverSent`). */
        var neverSent = false

        fun headersArrived() {
            arrived = true
            headerDeadline?.cancel()
        }

        fun reset() {
            arrived = false
            headerDeadline = null
            neverSent = false
        }
    }

    /** Wraps an exception of the flow collector or a session's block so it is not mistaken for an engine failure. */
    private class DownstreamFailure(val original: Throwable) : RuntimeException()

    private companion object {
        const val EXEC = "exec"
        const val PORT_FORWARD = "portforward"
        const val SWITCHING_PROTOCOLS = 101
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        val KUBELET_CONTAINER_NOT_FOUND = Regex("""container not found \("[a-z0-9]([-a-z0-9]*[a-z0-9])?"\)""")
        val KUBELET_POD_NOT_FOUND = Regex("""pod not found \("[a-z0-9]([-a-z0-9.]*[a-z0-9])?_[a-z0-9]([-a-z0-9]*[a-z0-9])?"\)""")
        const val NOT_MODIFIED = 304
        const val STREAM_CHUNK = 16 * 1024
        val REDIRECTS = 300..399

        /** On a request through a Service proxy: the mark plugin puts the proxy's mark on it. */
        val SERVICE_PROXY_READ = AttributeKey<Unit>("KubeKmpServiceProxyRead")
        val SUCCESS = 200..299
    }
}

/**
 * Runs [block], which builds a request and sends nothing. What the HTTP library throws for a header it does not take can
 * name the header's value, and one of them is the token: a failure here is a [KubeException] with a fixed message and
 * nothing of the original, no cause and no suppressed exception.
 */
internal suspend fun <T> buildingRequest(block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: KubeException) {
    throw e
} catch (_: Exception) {
    val failure = TransportFailure.Protocol("The request could not be built")
    throw KubeException.Transport(failure, "The request could not be built; nothing was sent")
}

/**
 * In the context of a call that its caller repeats itself, after a wait of its own: `RetryPolicy` stays out of it, so that
 * two backoffs do not multiply. A connection the server had closed is still tried again.
 */
internal object SingleAttempt : AbstractCoroutineContextElement(SingleAttemptKey)

internal object SingleAttemptKey : CoroutineContext.Key<SingleAttempt>

/**
 * The trust of a client's writes to [endpoint] through an engine with [engine] as `OutgoingWrite.trust` describes it:
 * unknown for an engine none of kube-kmp's factories built (null); plain http for an `http` endpoint, which no engine
 * speaks TLS to; unknown for an `https` endpoint through the engine of plain http clusters, which accepts no
 * certificate; otherwise the kind of the engine's trust, with the SHA-256 of the DER of each anchor the engine took
 * from a custom CA bundle, in the bundle's order, and the SPKI pins of a pinned trust.
 */
internal fun describeTrust(endpoint: ServerEndpoint, engine: EngineTrust?): ConnectionTrust {
    val trust = engine?.trust
    return when {
        engine == null -> ConnectionTrust(TrustKind.UNKNOWN)
        !endpoint.isHttps -> ConnectionTrust(TrustKind.PLAIN_HTTP)
        trust == null -> ConnectionTrust(TrustKind.UNKNOWN)
        else -> {
            val pins = (trust as? TlsTrust.Pinned)?.caSpkiSha256?.map { it.hex }?.toSet().orEmpty()
            when ((trust as? TlsTrust.Pinned)?.base ?: trust) {
                TlsTrust.SystemRoots -> ConnectionTrust(TrustKind.SYSTEM_ROOTS, pinnedCaSpkiSha256 = pins)
                is TlsTrust.CustomCa -> ConnectionTrust(TrustKind.CUSTOM_CA, engine.caCertificatesSha256, pins)
                is TlsTrust.InsecureAcknowledged -> ConnectionTrust(TrustKind.INSECURE_SKIP_VERIFY)
                is TlsTrust.Pinned -> throw IllegalArgumentException("A pin is added to SystemRoots or CustomCa only")
            }
        }
    }
}
