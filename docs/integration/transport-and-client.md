# Integrating kube-kmp-transport, kube-kmp-client and kube-kmp-testing

This page covers the contracts and pure logic that came out of the architecture and security reviews of
5 December 2026: core types, the transport contracts, the client interface, discovery, the informer, the stream
codec and the test double.

Background reading:
- `docs/reviews/2026-12-05-architecture-review.md`
- `docs/reviews/2026-12-05-security-review.md`
- `docs/decisions/0001-review-decisions.md`
- `docs/decisions/0002-yaml-and-crypto.md`

The KDoc of each type is authoritative. This page explains how the pieces fit together and what the Ktor
implementation has to do.

Status:
- `KtorKubeClient`, `KubeClients` and the engine factories exist; see "Building a client". The OkHttp engine is
  tested against a local TLS server, the Darwin engine compiles for iOS but has not run yet.
- `KubeClient` reads only. The writes, exec and port-forward included, are on the client's writer, `writer(check)`,
  see "The writer and its send check" below.
- Exec runs over WebSocket (`KubeWriter.exec`, see "Exec" below), and so does port-forward (`KubeWriter.portForward`
  and the local listener `forwardLocalPort`, see "Port-forward" below). Attach belongs to a later phase.

## Module layout

| Module | Depends on | Contents |
| --- | --- | --- |
| `kube-kmp-core` | serialization | `KubeObject`, `ResourcePaths` and its scope types, `KubeException` (with `NotSent`), the write options and results (package `io.github.johnnycube.kubekmp.client`), `KubeStatus`, watch and Table parsing, `KubeLimits` / `JsonLimits`, `ServerOrigin` / `WebUrl` (from the auth/config branch), `@InternalKubeKmpApi` |
| `kube-kmp-transport` | core, coroutines; engines: Ktor, OkHttp, CIO, Darwin, crypto | `CredentialSource` and the 401 contract, `ServerEndpoint`, `TlsTrust` / `ClientIdentity` / `TlsConfig`, `CaPinning`, timeouts, retry, limits, `EngineFactory` / `EnginePool`, header redaction, `EngineErrors`. `commonMain` has no crypto and no Ktor; the engine factories in `jvmMain` / `iosMain` do |
| `kube-kmp-client` | core, transport (api), stream (api), Ktor core; writes (implementation) | `KubeClient` (reads and `review`), `writer(check)` and `KubeWriterProvider`, `KtorKubeClient` and its writer, `KubeClients`, `KubeEngines`, per-verb options, request building and response decoding, discovery and its cache, informer; the `KubeWriter` extensions `serverSideApply`, `execAndCollect`, `forwardLocalPort` |
| `kube-kmp-stream` | core, transport (api) | Channel protocol negotiation and codec for exec and attach; the exec session and the port-forward connection over the `FrameSocket` port |
| `kube-kmp-testing` | client; writes (implementation) | `FakeKubeClient` for consumers' tests, a `KubeWriterProvider` whose writer asks the check |
| `kube-kmp-writes` | core, stream (api) | The write API: `KubeWriter`, `SendCheck`, `OutgoingWrite`, `WriteKind`, the `KubeWriteApi` marker. No implementation; the client implements the writer and hands it out with `writer(check)` |

Plumbing marked `@InternalKubeKmpApi` includes the JSON helpers, `KubeRequests` / `KubeResponses`,
`WatchLineFramer`, `KubeJson` and `KubeMediaTypes`.
- The root build opts core, transport, client, stream and testing into it.
- `kube-kmp-config` has its own private JSON helpers now and is no longer in that set.
- Consumers outside this build must opt in explicitly.

## Resulting public API (signatures)

### Client

```kotlin
@SubclassOptInRequired(KubeClientImplementation::class) // implemented by kube-kmp only, see below
interface KubeClient : AutoCloseable {
    suspend fun discovery(): DiscoveryIndex
    suspend fun serverVersion(): ServerVersion
    suspend fun get(target: ObjectRef, options: GetOptions = GetOptions()): KubeObject
    suspend fun list(target: CollectionRef, options: ListOptions = ListOptions()): KubeList
    suspend fun listTable(target: CollectionRef, options: ListOptions = ListOptions(), table: TableOptions = TableOptions()): KubeTable
    fun watch(target: CollectionRef, options: WatchOptions = WatchOptions()): Flow<WatchEvent<KubeObject>>
    fun watchTable(
        target: CollectionRef,
        options: WatchOptions = WatchOptions(),
        table: TableOptions = TableOptions(IncludeObject.OBJECT),
    ): Flow<TableWatchEvent>
    fun logs(pod: ObjectRef, options: LogOptions = LogOptions()): Flow<LogLine> // one container of a core v1 pod
    suspend fun review(resource: ReviewResource, body: KubeObject): KubeObject // the one POST: a self-subject review
    suspend fun getRaw(request: RawGet): RawResponse // never a path with exec, attach, portforward or proxy; RawGet.of(..., maxBodyBytes)
    suspend fun serviceProxyGet(request: ServiceProxyGet): RawResponse // GET through a Service's proxy, see below
    override fun close()
}
enum class ReviewResource { SELF_SUBJECT_ACCESS_REVIEWS, SELF_SUBJECT_RULES_REVIEWS, SELF_SUBJECT_REVIEWS }
suspend fun KubeClient.listAll(target: CollectionRef, options: ListOptions = ListOptions(), maxRestarts: Int = 2): KubeList

// The writes: kube-kmp-writes on the compile classpath and an opt-in to KubeWriteApi.
@KubeWriteApi fun KubeClient.writer(check: SendCheck = SendCheck.Always): KubeWriter
@InternalKubeKmpApi interface KubeWriterProvider { @KubeWriteApi fun writer(check: SendCheck): KubeWriter }
@KubeWriteApi interface KubeWriter { // kube-kmp-writes
    suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions = CreateOptions()): KubeObject
    suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions = UpdateOptions()): KubeObject
    suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions = PatchOptions()): KubeObject
    suspend fun delete(target: ObjectRef, options: DeleteOptions = DeleteOptions()): DeleteResult // Deleted | Object
    suspend fun deleteCollection(
        target: CollectionRef,
        list: ListOptions = ListOptions(limit = null), // selectors only: limit and continue are never sent
        options: DeleteOptions = DeleteOptions(),
    ): DeleteCollectionResult // Objects(items, resourceVersion) | Unlisted(status)
    suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R
    suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R
}
@KubeWriteApi suspend fun KubeWriter.serverSideApply(target: ObjectRef, configuration: KubeObject, options: ApplyOptions): KubeObject
```

`KubeClient` gets new members in minor releases, so only kube-kmp implements it: `KtorKubeClient`, and `FakeKubeClient`
for tests. Implementing it needs `@OptIn(KubeClientImplementation::class)`, an error without; calling it needs nothing.
A wrapper that changes one answer delegates the rest and keeps compiling when a member comes:

```kotlin
@OptIn(KubeClientImplementation::class)
class CountingLists(private val client: KubeClient) : KubeClient by client {
    var lists = 0
    override suspend fun list(target: CollectionRef, options: ListOptions): KubeList = client.list(target, options).also { lists++ }
}
```

Such a wrapper keeps compiling, but one compiled against an older release lacks a new member until it is compiled again.
The writer of `writer(check)` and the handles given to a block, `ExecSession`, `PortForwardConnection` and
`LocalPortForward`, get members in minor releases too: implementing one needs `@OptIn(KubeHandleImplementation::class)`,
for a writer on top of the opt-in to `KubeWriteApi`. `FakeKubeClient` hands out real ones.

Per-verb options:
- `ListOptions`:
  - the default `limit` is 500;
  - `resourceVersionMatch`;
  - `nextPage(continueToken)`, which keeps `maxBodyBytes`;
  - `maxBodyBytes`: a body limit of one page of `list` or `listTable`, below the client's; null for the client's.
    A larger page fails with `ResponseTooLarge`; a smaller `limit` reads the collection anyway. A delete of a
    collection does not use it.
- `RawGet.of(..., maxBodyBytes)`: the same for a raw GET.
- `WatchOptions`:
  - the `sendInitialEvents` rules are validated;
  - bookmarks are on by default;
  - `initialEvents()`.
- `GetOptions`.
- `CreateOptions`, `UpdateOptions` and `PatchOptions` each carry `WriteOptions(dryRun, fieldManager, fieldValidation)`.
- `ApplyOptions(fieldManager, force, dryRun, fieldValidation)` for `serverSideApply`; the field manager is required.
- `DeleteOptions(gracePeriodSeconds, propagationPolicy, preconditions, dryRun)`, sent as the request body; a dry
  run is named in the query as well.
- Writes, dry run and their errors are described in "Writes: server-side apply, dry run, conflicts" below.
- `TableOptions(includeObject)`.
- `LogOptions(container, follow, previous, tailLines, sinceSeconds, sinceTime, timestamps, limitBytes)`, validated
  like the server does: `tailLines >= 0`, `sinceSeconds > 0`, `limitBytes > 0`, `sinceSeconds` and `sinceTime`
  exclusive, the container a DNS-1123 label. `sinceTime` is a `kotlin.time.Instant`, sent in UTC with whole seconds.

Logs:

```kotlin
class LogLine(val text: String, val timestamp: Instant? = null, val truncated: Boolean = false) // toString hides text
enum class LogUnavailableReason {
    CONTAINER_NOT_STARTED, NO_PREVIOUS_CONTAINER, CONTAINER_NAME_REQUIRED, UNKNOWN_CONTAINER, LOG_NOT_RETRIEVABLE,
}
val KubeException.Api.logUnavailableReason: LogUnavailableReason? // for a 400 of a log call, else null
```

- One flow reads one container. All containers of a pod, or all pods of a workload, are several flows merged by the
  app, which tags each line with its source.
- Lines are split at `\n`, one `\r` before it is dropped, empty lines are kept, a last line without `\n` is emitted.
  UTF-8 is decoded per line, so characters split across chunks survive; invalid bytes become U+FFFD.
- Lines longer than `TransportLimits.maxLogLineBytes` (64 KiB, `KubeLimits.MAX_LOG_LINE_BYTES`) are emitted as soon as
  the limit is passed, cut at a character boundary, with `truncated = true`; the rest of the line is dropped.
- The server is always asked for timestamps (`timestamps=true` in every query), because a line without one is how
  the kubelet's error is told apart. With `timestamps = true` the kubelet's RFC 3339 prefix becomes `timestamp` and
  the text starts after the separating space; the line limit counts the whole line, as before. With `timestamps =
  false` the prefix is dropped and the limit counts the text only: the lines are the ones the server sends without
  timestamps. A line whose prefix does not parse keeps its whole text and has no timestamp; the kubelet leaves the
  prefix off a line that continues a partial record (CRI `P`) whose start was older than `since`. Without
  `timestamps` two answers differ from what the server sent without them: a last line that is only `\r` is no
  line, and such a continuation loses a beginning that reads like a timestamp and a space.
- Cost of the timestamps: about 31 bytes per line on the wire, uncompressed (the API server does not compress log
  streams), and one timestamp parse per line. `limitBytes` counts them: without `timestamps` fewer bytes of text
  arrive than the limit says, and a last line cut inside its prefix is dropped. `tailLines`, `sinceSeconds` and
  `sinceTime` do not change: the kubelet applies them to the log records, not to what it writes.
- The flow completes when the server ends the stream: at the end of the log, or with follow when the container stops
  or restarts. It never reconnects. A pod without node yet gets 204 and an empty log at once, also with follow.
- Errors arrive before any line: 400 with `logUnavailableReason` (the server sends reason `BadRequest` and no
  details, so the message decides), 403, 404. A broken connection is `Transport` after the lines before it.
- The kubelet's error inside a 200: when the container runtime cannot report on the container after the kubelet
  has started its answer, the kubelet sends `unable to retrieve container logs for <runtime>://<id>` as the whole
  answer, without timestamp and without line break. That answer fails the flow, before any line, with
  `KubeException.Api`, code 400 (what the kubelet meant to send), message the kubelet's text,
  `logUnavailableReason == LOG_NOT_RETRIEVABLE`. Only that exact answer counts: a runtime name (a lowercase letter
  and up to 31 of `a-z0-9.+-`), `://` and 1 to 128 lowercase hex digits, nothing before, nothing after. The same
  text after lines, with a timestamp, with a line break or with any other ID is the container's and stays a line.
  "previous" of a crash-looping container answers so after each crash for about as long as the back-off, at most
  about 85 seconds: show "previous log not available yet" and offer a retry. An `HttpEventListener` sees the 200.
- With `TransportLimits.maxLogLineBytes` below about 110 bytes the kubelet's error is longer than the limit and
  arrives cut, as an ordinary truncated line.
- `LogUnavailableReason` may get new entries in any 0.x release: a `when` over it keeps an `else` branch.
- Other kubelet failures after the answer started are not typed. They end the answer the same way, as a last line
  without timestamp (`timestamp` is null with `timestamps = true`): for example `failed to try resolving symlinks in
  path "..."` or `failed to open log file "..."` when the log file is gone, `container status is nil`, or a runtime
  error while a followed container is checked. Their wording carries paths and runtime errors and is not stable
  enough to match.
- Text is untrusted and unchanged, ANSI escapes included: the app escapes it for display. No exception carries log
  content.

### Core

```kotlin
// Paths: every segment validated and encoded, scope fixed when the reference is built
class ResourceRef(resource: GroupVersionResource, namespaced: Boolean) {
    fun inNamespace(namespace: String): CollectionRef
    fun allNamespaces(): CollectionRef
    fun clusterWide(): CollectionRef
    fun obj(name: String, namespace: String? = null): ObjectRef
    fun of(obj: KubeObject): ObjectRef
}
class ObjectRef(...) { fun subresource(subresource: String): ObjectRef }
sealed interface Scope { Cluster; AllNamespaces; Namespace(name) }
class InvalidPathException(component: PathComponent, reason: String)

// Errors
sealed class KubeException {
    Api(status: KubeStatus, retryAfterHeaderSeconds, warnings: List<KubeWarning> = none) // val warnings
    Unauthenticated(reason: UnauthenticatedReason, detail)
    Transport(failure: TransportFailure)
    Decode(message)
}
enum class UnauthenticatedReason { LOGIN_REQUIRED, CREDENTIALS_UNAVAILABLE, REJECTED }
sealed interface TransportFailure {
    Tls; CaChanged(pinned, presentedSpkiSha256); Timeout(phase); Unreachable; ConnectionLost
    ResponseTooLarge(limit, bytes); RedirectRefused; InsecureTransportRefused; Protocol
}
class Sha256Fingerprint // a pin value: parse(hex or base64), hex, base64. No hashing.

// Watch and Table
sealed interface WatchEvent<out T> { Added; Modified; Deleted; Bookmark(resourceVersion, initialEventsEnd) }
sealed interface WatchFrame { Event; Error(status); Skipped }
class TableWatchEvent(columns: List<TableColumn>, event: WatchEvent<TableRow>, serverRendered: Boolean = true)
class TableWatchDecoder(slim: Boolean = true, limits: JsonLimits = JsonLimits(), initialColumns: List<TableColumn> = emptyList()) {
    fun decode(line: String): List<TableWatchEvent>
}
object KubeLimits { MAX_BODY_BYTES = 32 MiB; MAX_WATCH_LINE_BYTES = 8 MiB; MAX_WEBSOCKET_FRAME_BYTES = 4 MiB
    MAX_JSON_DEPTH = 256; MAX_JSON_ELEMENTS = 2_000_000; DEFAULT_PAGE_LIMIT = 500
    MAX_WARNINGS = 64; MAX_WARNING_TEXT_CHARS = 1024 }

// Warnings of the server's answers (see "Warnings")
class KubeWarning(code: Int, agent: String, text: String)
class WarningsCollected<R>(value: R, warnings: List<KubeWarning>, truncated: Boolean)
suspend fun <R> collectWarnings(block: suspend () -> R): WarningsCollected<R>

// Field owners from metadata.managedFields (see "Who owns this field")
object ManagedFields { APPLY; UPDATE; FIELDS_V1; MAX_DEPTH = 64; MAX_NODES = 100_000; MAX_ELEMENT_CHARS = 8 Ki
    fun of(obj: KubeObject): List<ManagedFieldsEntry>
    fun owners(obj: KubeObject, path: List<PathStep>): List<Owner>
    fun owners(entries: List<ManagedFieldsEntry>, path: List<PathStep>, obj: KubeObject): List<Owner>
    fun listKeys(entries: List<ManagedFieldsEntry>, path: List<PathStep>, obj: KubeObject): List<String>? }
class ManagedFieldsEntry(manager, operation, apiVersion, time, subresource, fieldsType, fields: FieldSet?, fieldsUnreadable)
class FieldSet { isMember; children: Map<Element, FieldSet>; size; members(); coverage(path, obj); listKeys(path, obj)
    sealed class Element { Field(name); Key(fields: JsonObject); Value(value); Index(index) }
    companion { EMPTY; fun format(path: List<Element>): String } }
sealed class PathStep { Field(name); Index(index) }
class Owner(entry: ManagedFieldsEntry, coverage: Coverage) { enum class Coverage { FIELD, ENCLOSING, PART } }
```

`MAX_JSON_DEPTH` is 256 to match the YAML adapter's `maxDepth`. A tree from YAML and a tree from the API server
obey the same limit.

### Transport

```kotlin
interface CredentialSource {
    suspend fun credentials(): Credentials
    suspend fun onUnauthorized(rejected: Credentials): Credentials
}
sealed interface Credentials { Bearer(token: Secret); None; LoginRequired(reason: String); Unavailable(reason: String, cause: Throwable?) }
class StaticTokenCredentialSource(token: Secret) : CredentialSource
object NoCredentialSource : CredentialSource
class CredentialExecutor(endpoint: ServerEndpoint, source: CredentialSource) {
    suspend fun <R> execute(attempt: suspend (Credentials) -> AttemptOutcome<R>): R
}
sealed interface AttemptOutcome<out R> { Done(value); Unauthorized(error: KubeException.Api) }

class ServerEndpoint {
    val scheme: String
    val host: String
    val port: Int
    val basePath: String
    val isHttps: Boolean
    val isIpAddress: Boolean
    val originUrl: String
    val origin: ServerOrigin
    fun url(pathAndQuery: String): String
    companion object {
        fun parse(url: String, allowInsecureHttp: Boolean = false): ServerEndpoint // delegates the syntax to WebUrl.parse
        fun fromWebUrl(url: WebUrl, allowInsecureHttp: Boolean = false): ServerEndpoint // rejects userinfo, query, fragment
        fun of(scheme: String, host: String, port: Int, basePath: String = "", allowInsecureHttp: Boolean = false): ServerEndpoint
        fun of(origin: ServerOrigin, basePath: String = "", allowInsecureHttp: Boolean = false): ServerEndpoint
    }
}
class InvalidServerUrlException(reason: String, urlProblem: UrlProblem? = null, cause: Throwable? = null)

sealed interface TlsTrust {
    SystemRoots; CustomCa(pem); Pinned(caSpkiSha256: Set<Sha256Fingerprint>, base: TlsTrust)
    @InsecureTlsApi InsecureAcknowledged
}
interface ClientIdentity { val id: String }
class TlsConfig(trust: TlsTrust = SystemRoots, serverName: String? = null, clientIdentity: ClientIdentity? = null)
object CaPinning { fun check(trust: TlsTrust.Pinned, presentedCaSpkiSha256: List<Sha256Fingerprint>): KubeException.Transport? }

class Timeouts(connect = 10s, read = 30s, request = 60s, watchIdle = 3min)
class Backoff(initial = 1s, max = 30s, multiplier = 2.0, jitter = 0.2)
class RetryPolicy(...) { fun decide(attempt: Int, method: HttpMethod, failure: KubeException, random: Random): RetryDecision }
class TransportLimits(...)
class TransportConfig(timeouts, retry, limits, userAgent, gzip = true)
object SensitiveHeaders { fun redact(name: String, value: String): String }

class ClusterConnection(endpoint: ServerEndpoint, tls: TlsConfig, credentials: CredentialSource)
fun interface EngineFactory<out E : AutoCloseable> { fun create(spec: EngineSpec): E }
class EnginePool<E : AutoCloseable>(factory: EngineFactory<E>) {
    suspend fun engineFor(spec: EngineSpec): E
    suspend fun evict(spec: EngineSpec)
    suspend fun close()
}
```

### Discovery

```kotlin
class DiscoveryIndex {
    fun resolve(input: String): ApiResourceInfo?
    fun resolveAll(input: String): List<ApiResourceInfo>
    fun versionsOf(group: String, resource: String): List<ApiResourceInfo>
    val staleGroupVersions
    val failedGroupVersions
    val rejectedEntries
}
object DiscoveryDocuments { fun parse(json: JsonObject): DiscoveryDocument } // aggregated v2/v2beta1, APIVersions, APIGroupList, APIResourceList
interface DiscoveryCache {
    suspend fun index(): DiscoveryIndex
    suspend fun refresh(): DiscoveryIndex
    suspend fun resolve(input: String): ApiResourceInfo? // a miss triggers at most one refresh per interval
    suspend fun invalidate()
}
class DefaultDiscoveryCache(fetcher: DiscoveryFetcher, refreshOnMissInterval: Duration = 30.seconds, timeSource: TimeSource = TimeSource.Monotonic)
```

`resolveAll` ranks matches in this order: short names, then plurals, then singulars, then kinds.
- The core group comes first.
- `name.version.group` selects any version, including versions that are not preferred.

### Informer

```kotlin
class InformerMachine<T>(identity: ItemIdentity<T>, options: InformerOptions, random: Random) {
    fun start(): Command // List | Watch | Wait | Stop
    fun onListPage(page: InformerPage<T>): Command
    fun onWatchEvent(event: InformerEvent<T>): Boolean
    fun onWatchOpened(): Boolean // the server accepted the watch and kept it open for WATCH_SETTLE
    fun onWatchLasted() // the watch stayed open for LASTING_WATCH: resets the backoff
    fun onWatchClosed(): Command
    fun onFailure(error: KubeException, phase: Phase): Command
    fun snapshot(): InformerSnapshot<T>
    val state
    val resourceVersion
}
class Informer<T>(source: InformerSource<T>, identity: ItemIdentity<T>, options: InformerOptions = InformerOptions(), random: Random = Random.Default) {
    val snapshots: Flow<InformerSnapshot<T>>
}
fun KubeClient.informer(target: CollectionRef, options: InformerOptions = InformerOptions(), random: Random = Random.Default): Informer<KubeObject>
fun KubeClient.tableInformer(target: CollectionRef, options: InformerOptions = InformerOptions(), random: Random = Random.Default): Informer<TableRow>
class InformerSnapshot<T>(items, state, resourceVersion, columns, hasSynced, isStale)
sealed interface InformerState { Loading; Synced; Reconnecting(attempt, cause); Forbidden; NotFound; Unauthenticated }
class WatchOpenListener(onOpen: suspend () -> Unit) : CoroutineContext.Element // given to a watch flow with flowOn
```

How the informer recovers. `InformerMachine`'s KDoc has the full rules; in short:

- It lists in pages, then watches from the list's resource version with bookmarks and a random server timeout of 5
  to 10 minutes. With `useWatchList` it starts with a WatchList instead and takes its version only from the
  initial-events-end bookmark; a server that refuses the WatchList with 400 or 422 gets list then watch for the
  informer's lifetime.
- A lost connection, a watch idle timeout or a cut watch line: it watches again from the last event's or bookmark's
  version after backoff, and keeps its data. The new watch counts as synced once the server accepted it and kept it
  open for a second, before the first event, through `WatchOpenListener` (called by `KtorKubeClient` and
  `FakeKubeClient`). The second matters: the watch cache answers a too old version with a 200 and then an `ERROR`
  event with 410. The informer gives the listener to the source's watch flow with `flowOn`, so its own collector
  does not see it, and heeds only the first call per watch.
- A watch that stays open for a minute resets the backoff, even without an event. If such a watch ends by the
  client's watch idle timeout (3 minutes without a byte) and the informer has never had a bookmark outside the
  initial events of a WatchList, the server sends none and the collection is just quiet: the informer watches again
  and stays synced, as after a normal end. The server timeout stays at 5 to 10 minutes, as in client-go, so such
  watches end by the idle timer. Once a bookmark arrived, the server sends one about once a minute, so a silent
  watch is a dead connection and its idle end a failure. On a server without bookmarks a dead connection looks
  like a quiet collection until the next watch: that one fails if its headers do not arrive within the read
  timeout.
- 410 in a watch: a relist, at once the first time since the last event or lasting watch, whatever failed before
  it, with backoff after that. 410 on a continue token restarts the list. 429 on a watch: the same watch again
  after the backoff or `Retry-After` (at most the backoff's maximum), no relist. Other API errors, such as 504 "Too
  large resource version" from a lagging server: a relist after backoff.
- The backoff (1 to 30 seconds, 20 % jitter) resets only when a watch delivers an event or bookmark or lasts a
  minute, so a server that accepts every list and refuses every watch is not asked in a loop. 403 and 404 retry
  after a minute, jittered.
- Events are applied in the order they arrive. Duplicates change nothing (same uid and resource version), and a
  replay in order ends in the right state. The store does not compare resource versions, so an older event of an
  object that arrives after a newer one would win; a server never sends that within one watch.
- A slow collector gets the latest snapshot, never a backlog, and the store holds one copy per object, so a flood
  of events costs no memory beyond the collection.

`InformerConsistencyTest` is the acceptance test: 500 seeded scenarios against a simulated API server on virtual
time, with writes between list pages, connections lost before an answer, in a stream and in the middle of a watch
line, 410, 429 (some with a long `Retry-After`), 500, 403 and 404 in and before watches, 504 from a lagging second
server, expired continue tokens, compactions, WatchList served or refused, bookmarks or none, watches that outlast
the idle timeout, duplicated and reordered replays, and two minutes in which every watch fails. Every snapshot
shows the collection exactly as it was at its resource version (with replays: only versions that existed), in the
end the store equals the server's, ten quiet minutes show reconnecting at most twice, and one more write then
arrives within the backoff's maximum. Not modelled: an `ERROR` later than a second after the 2xx, changes of one
object out of order, and lists from a lagging server.
`LiveInformerTest` does the same against a real cluster through a proxy that resets the informer's connections.

### Stream

```kotlin
enum class ChannelProtocol {
    V5, V4
    companion object {
        val OFFERED: List<ChannelProtocol>
        fun negotiated(selectedHeader: String?): ChannelProtocol
    }
}
class ChannelCodec(protocol: ChannelProtocol) // encodeClose fails on V4

class ExecOptions(
    val command: List<String>,          // one `command` query parameter per word; never printed
    val container: String? = null,      // null: the pod's only container
    val stdin: Boolean = false,
    val tty: Boolean = false,
    val stdout: Boolean = true,
    val stderr: Boolean = !tty,         // a terminal has no separate stderr
    val terminalSize: TerminalSize? = null, // sent first, needs tty
    val protocols: List<ChannelProtocol> = ChannelProtocol.OFFERED,
)
class TerminalSize(val columns: Int, val rows: Int) // 1..65535 each
sealed interface ExecOutput { val data: ByteArray; class Stdout; class Stderr }
class ExecExit(val code: Int, val status: KubeStatus) { val isSuccess: Boolean }
interface ExecSession {
    val protocol: ChannelProtocol
    val output: Flow<ExecOutput>        // stdout and stderr in arrival order; collected once
    suspend fun write(data: ByteArray)
    suspend fun closeStdin(): Boolean   // false on V4, which has no end of input
    suspend fun resize(size: TerminalSize)
    suspend fun awaitExit(): ExecExit
}
enum class ExecFailureReason {
    FORBIDDEN, POD_NOT_FOUND, CONTAINER_NAME_REQUIRED, UNKNOWN_CONTAINER, CONTAINER_NOT_RUNNING,
    COMMAND_NOT_FOUND, PROTOCOL_NOT_SUPPORTED, CONNECTION_LOST,
}
val KubeException.execFailureReason: ExecFailureReason?

// kube-kmp-writes, a member of KubeWriter
suspend fun <R> exec(pod: ObjectRef, options: ExecOptions, block: suspend (ExecSession) -> R): R
// kube-kmp-client
class ExecResult(val exit: ExecExit, val stdout: ByteArray, val stderr: ByteArray, val truncated: Boolean)
@KubeWriteApi suspend fun KubeWriter.execAndCollect(pod: ObjectRef, options: ExecOptions, input: ByteArray? = null, maxOutputBytes: Int = 1 MiB): ExecResult

// port-forward, kube-kmp-stream
class PortForwardOptions(val port: Int, val maxBufferedBytes: Int = 4 MiB) // one port per connection
interface PortForwardConnection {
    val port: Int
    suspend fun read(): ByteArray?          // null once the pod's side closed; throws the failure
    suspend fun write(data: ByteArray)      // frames of 32 KiB at most
}
enum class PortForwardFailureReason {
    FORBIDDEN, POD_NOT_FOUND, POD_NOT_RUNNING, PORT_NOT_LISTENING, PROTOCOL_NOT_SUPPORTED, CONNECTION_LOST,
}
val KubeException.portForwardFailureReason: PortForwardFailureReason?

// a member of KubeWriter, and the local listener of kube-kmp-client (commonMain types, jvmMain entry point)
suspend fun <R> portForward(pod: ObjectRef, options: PortForwardOptions, block: suspend (PortForwardConnection) -> R): R
enum class LoopbackAddress(val literal: String) { IPV4, IPV6 }   // 127.0.0.1, ::1; nothing else
class LocalPortForwardOptions(
    val podPort: Int, val localPort: Int = 0, val address: LoopbackAddress = IPV4,
    val maxConnections: Int = 16, val inputEndGrace: Duration = 10.seconds, val maxBufferedBytes: Int = 4 MiB,
)
interface LocalPortForward { val pod; val podPort; val address; val localPort; val state: StateFlow<LocalPortForwardState> }
class LocalPortForwardState(val activeConnections: Int, val acceptedConnections: Long, val failedConnections: Long, val lastFailure: KubeException?)
@KubeWriteApi suspend fun <R> KubeWriter.forwardLocalPort(pod: ObjectRef, options: LocalPortForwardOptions, block: suspend (LocalPortForward) -> R): R // JVM, Android; asks the check per connection
class LocalBindException(val address: LoopbackAddress, val port: Int, detail: String)

// transport additions
Timeouts.webSocketPing: Duration = 30.seconds   // zero turns pings off
TransportLimits.maxStreamBacklogBytes: Int = KubeLimits.MAX_STREAM_BACKLOG_BYTES // 16 MiB
```

#### Exec

- The session is scoped: it exists while `block` runs. Leaving the block, a failure in it, or cancelling the caller
  closes the WebSocket. Nothing kills the command: under a terminal the shell gets a hangup, without one a command
  that does not read its input may go on running.
- `output` is one flow of stdout and stderr in the order they arrive, so a consumer never blocks one stream by not
  reading the other. The session reads the socket on its own and keeps unread output up to
  `TransportLimits.maxStreamBacklogBytes`; more fails the session with `ResponseTooLarge(STREAM_BACKLOG)`. So
  `awaitExit` never waits for the consumer, and a command that writes a lot must be read while it runs.
- Frames larger than `TransportLimits.maxWebSocketFrameBytes` fail the session (`ResponseTooLarge`). Input is sent
  in frames of 32 KiB at most.
- Backpressure towards the network: `write` waits while the engine holds more than 1 MiB of this WebSocket unsent,
  so input that the server or the command does not read makes `write` wait instead of filling memory. OkHttp queues
  every message at once, so the client reads OkHttp's send queue (the engines of `OkHttpEngineFactory` only) and
  polls it while it is over the bound; CIO waits for the network itself behind Ktor's outgoing channel of 8
  messages (Darwin is expected to, not verified). A message OkHttp would refuse (its queue holds 16 MiB at most)
  fails the connection with `ConnectionLost`; it never ends like a clean close. `execAndCollect` takes at most
  1 MiB of input. Writers on several coroutines may interleave their frames.
- The initial `terminalSize` is sent first, but the server applies it asynchronously: a command that asks at once
  may see 0x0 and get the size a moment later as a resize (about one v5 session of eight on k3s 1.37).
- `execAndCollect` with input fails at once with `PROTOCOL_NOT_SUPPORTED` when the server speaks v4 only, which
  cannot end the input.
- The exit code comes from the status on the error channel: `Success` is 0, `NonZeroExitCode` carries the code in
  its `ExitCode` cause. A status without a code is a failure of the session (`KubeException.Api`, for example a
  command that cannot start). A connection that ends without a status, or a peer that stops answering the pings of
  `Timeouts.webSocketPing`, is `Transport(ConnectionLost)`.
- Typed failures (`execFailureReason`), seen on k3s 1.37:

  | Reason | Server answer | Where it arrives |
  | --- | --- | --- |
  | `FORBIDDEN` | 403 Status: no `get` on `pods/exec`, or from 1.35 no `create` either (both are needed there; measured on 1.34 and 1.37) | `exec` throws |
  | `POD_NOT_FOUND` | 404 | `exec` throws |
  | `CONTAINER_NAME_REQUIRED`, `UNKNOWN_CONTAINER` | 400 | `exec` throws |
  | `CONTAINER_NOT_RUNNING` | the kubelet's 500 `container not found ("c")` in plain text, under v5 and v4; 400 `does not have a host assigned` | `exec` throws |
  | `COMMAND_NOT_FOUND` | 500 InternalError `executable file not found in $PATH` on the error channel | `awaitExit` throws |
  | `PROTOCOL_NOT_SUPPORTED` | 403 with an empty body (no offered subprotocol), or a 101 without one | `exec` throws |
  | `CONNECTION_LOST` | the connection ends without a status | `awaitExit`, `write`, `resize` throw |

- The upgrade request carries no `Accept` header: the API server answers an upgrade with `Accept: application/json`
  with 406.
- On OkHttp a refused upgrade is read by an interceptor (`UpgradeRefusalInterceptor`) before OkHttp drops it, so the
  Status of a 403 or 404 survives; on CIO (plain http) Ktor hands out no body of a refused upgrade, so only the code
  is known and a bare 403 is not told from a denial there.
- Input and resizes after the exit are dropped; after a failure they throw it.

#### How port-forward reuses this

`KtorKubeClient` opens every WebSocket through one private path (`webSocket(spec, subprotocols, session)`): the
token through `CredentialExecutor.executeOnce` (an upgrade is sent once: after a 401 the source may renew the token
for the next request, but the exec never starts twice), the TLS engine of the connection, the origin and redirect
checks, the mapping of a refused upgrade to `KubeException`, and the pings. It hands the session a `FrameSocket`
(`@InternalKubeKmpApi` in `kube-kmp-stream`): binary frames in and out, a normal close as null, failures as
`KubeException`. Only a close with code 1000 is the end of the stream; any other code (1001 going away, 1011, 1006
without close message) is `ConnectionLost` with the code in the message. Exec is `ExecSessions.run` over that socket, port-forward `PortForwardSessions.run`, both pure and
tested against a scripted socket.

#### Port-forward

The protocol. `KubeRequests.portForward` is `GET /api/v1/namespaces/{ns}/pods/{name}/portforward?ports={port}`,
upgraded to a WebSocket that offers `v4.channel.k8s.io` alone. The API server passes it to the kubelet, which speaks
the port-forward variant of that channel protocol (measured on k3s 1.37.3; 1.34 to 1.36 are not measured (?), the
live test is meant to run there through `compatibility.yml`):

- The `i`-th port of the request has the data channel `2i` and the error channel `2i + 1`. Every frame starts with
  its channel byte, as for exec.
- The kubelet first sends one frame on each channel with the port number, two bytes little endian
  (`00 90 1f`, `01 90 1f` for 8080). `PortForwardSessions` checks it and fails with `TransportFailure.Protocol` on
  anything else.
- Then the data channel carries the connection's bytes both ways. The client may write at once.
- A failure of the kubelet (nothing listens on the port, the sandbox is gone) arrives as plain text on the error
  channel, after which the kubelet closes the WebSocket. `read` throws it as `KubeException.Api` (500, the text as
  message).
- When the application in the pod closes its side, the kubelet closes the WebSocket normally (about a second later
  on k3s). That is the end of the stream: `read` returns null.
- There is no half-close: the protocol cannot say "this side sent everything". The pod sees the end of input only
  when the WebSocket closes.

One WebSocket is one connection. The protocol has no way to open a second connection to the same port on one
WebSocket: each port has its one data channel. So every local connection opens its own WebSocket, with its own TLS
handshake and token, never retried. kubectl multiplexes connections as streams of one SPDY connection, which the
newer servers also tunnel through a WebSocket (`SPDY/3.1+portforward.k8s.io`); see `docs/COMPATIBILITY.md` for why
this client does not speak SPDY.

The connection (`KubeWriter.portForward`) lives while its block runs, like exec. A reader takes the frames on its
own and keeps unread data up to `PortForwardOptions.maxBufferedBytes` (4 MiB, never more than
`TransportLimits.maxStreamBacklogBytes`); past it the connection fails with `ResponseTooLarge(STREAM_BACKLOG)`. That
is the only backpressure from the pod there is: OkHttp reads a WebSocket as fast as the network delivers and Ktor's
OkHttp engine cannot pause it. Towards the pod `write` waits while more than 1 MiB is unsent, as for exec.

Memory, worst case: each connection holds up to `maxBufferedBytes` from the pod and about 1.3 MiB towards it (1 MiB
in the engine, 8 frames of 32 KiB in Ktor's channel). A local forward at its defaults (16 connections of 4 MiB)
holds up to about 85 MiB, 64 MiB of it from the pod; at the maximum (64 connections, `maxBufferedBytes` up to the
16 MiB of `maxStreamBacklogBytes`) about 1.1 GiB. There is no total cap across connections; an app that forwards
more than one port should lower `maxBufferedBytes`.

Typed failures (`portForwardFailureReason`), seen on k3s 1.37:

| Reason | Server answer | Where it arrives |
| --- | --- | --- |
| `FORBIDDEN` | 403: no `get` on `pods/portforward` (`cannot get resource "pods/portforward"`), or from 1.35 no `create` (`pods "p" is forbidden: ` without more; measured on 1.37, `get` alone before 1.35 is expected, not measured (?)) | `portForward` throws |
| `POD_NOT_FOUND` | 404 | `portForward` throws |
| `POD_NOT_RUNNING` | 400 `pod p does not have a host assigned`; the kubelet's 500 `pod not found ("p_ns")` in plain text for a pod that ended | `portForward` throws |
| `PORT_NOT_LISTENING` | `error forwarding port 81 to pod ...: connect: connection refused` on the error channel | `read` throws, at once |
| `PROTOCOL_NOT_SUPPORTED` | 403 with an empty body (`v5.channel.k8s.io` alone is answered that way), or a 101 with another subprotocol | `portForward` throws |
| `CONNECTION_LOST` | the WebSocket breaks or stops answering pings | `read` and `write` throw |

The kubelet's plain text `pod not found ("p_ns")` is kept as the message on OkHttp, as `container not found` is for
exec; on CIO (plain http) Ktor hands out no body of a refused upgrade, so there it is a bare 500.

The local listener (`forwardLocalPort`, JVM and Android) binds `127.0.0.1` or `::1` (`LoopbackAddress`; the address
is built from its bytes and checked after the bind) on the chosen port or one the system picks, and forwards every
accepted connection over its own `portForward`:

- At most `maxConnections` (16) at once; further clients wait in the system's listen backlog.
- The pod closing its side closes the local connection. The local client ending its input cannot be passed on;
  the connection stays open for the pod's answer and closes once the pod has sent nothing for `inputEndGrace`
  (10 seconds; checked once per grace). A local client that closed its connection looks the same, so a server that
  keeps idle connections open holds a slot for that long, not for ever.
- A failure of one connection closes that local connection without data and is counted in `state`
  (`failedConnections`, `lastFailure`). A failure every further connection would repeat ends the forward:
  `forwardLocalPort` cancels its block and throws it. That is `FORBIDDEN`, `POD_NOT_FOUND`, `POD_NOT_RUNNING`,
  `PROTOCOL_NOT_SUPPORTED`, `Unauthenticated`, and the TLS and redirect failures.
- Leaving the block, a failure in it or cancelling the caller closes the listener, every local connection and every
  WebSocket.
- The local sockets are blocking NIO channels, interrupted on cancellation. Each connection blocks up to two
  threads (a read from the local client, a write to it while the client is behind), the listener one more: up to
  `2 * maxConnections + 1` threads, from a view of `Dispatchers.IO` of the forward's own
  (`limitedParallelism`). Such views do not count against the 64 threads of `Dispatchers.IO`, so a forward neither
  waits for the app's other blocking work nor starves it. The WebSockets block no thread.
- `LocalBindException` when the address or port cannot be bound (in use, or no `::1` on the device).

Security: any process on the device can connect to a loopback port, on Android every other app too, and reach the
pod with the user's credentials while the forward runs. The app has to keep forwards visible (the foreground
service with its notification of M5-4) and stoppable.

iOS: the forwarding is common code (the `@InternalKubeKmpApi` `KubeWriter.forwardLocalPort(listener, ...)` over the
ports `LoopbackListener` and `LocalSocket`); only the JVM implements the listener. An iOS listener on POSIX sockets,
or on ktor-network (a new dependency), is the missing piece. `KubeWriter.portForward` itself is common and runs on
iOS as exec does.

The fake: the port-forward of `FakeKubeClient`'s writer opens a `FakePortForward` per connection, the pod's application played by
the test (`awaitPortForward`, `read`, `write`, `close`, `refuse`, `disconnect`), with the library's real connection
over it; `failPortForward` and `FakePortForwardErrors` script the refusals. `forwardLocalPort` runs against the fake
too, with real loopback sockets.

## Building a client

`KtorKubeClient` (client `commonMain`) implements `KubeClient` over Ktor. The engines live in transport: OkHttp
on the JVM and Android, CIO for opted-in plain `http` on the JVM and Android, Darwin on iOS.

### API

```kotlin
// kube-kmp-client
class KubeEngines(tls: EnginePool<HttpClientEngine>, plainHttp: EnginePool<HttpClientEngine>? = null) {
    suspend fun close()
    companion object
}
expect fun KubeEngines.Companion.platformDefault(): KubeEngines // JVM: OkHttp + CIO; iOS: Darwin, no plain http

object KubeClients {
    suspend fun create(
        connection: ClusterConnection,          // endpoint, TLS settings and the CredentialSource
        engines: KubeEngines,
        config: KubeClientConfig = KubeClientConfig(),
        listener: HttpEventListener? = null,    // null: no request log at all
        random: Random = Random.Default,        // retry jitter
    ): KtorKubeClient
}

class KtorKubeClient(connection, engine: HttpClientEngine, config = KubeClientConfig(), random = Random.Default,
    listener: HttpEventListener? = null) : KubeClient {
    val discoveryCache: DiscoveryCache        // refresh(), resolve() with refresh-on-miss, invalidate()
}

fun interface HttpEventListener { fun onEvent(event: HttpEvent) }
class HttpEvent(method, path /* no query */, status, failure, elapsed, requestHeaders, responseHeaders /* redacted */)

// kube-kmp-transport, jvmMain (JVM and Android)
interface JvmClientIdentity : ClientIdentity { fun keyManager(): X509KeyManager }
class OkHttpEngineFactory : EngineFactory<HttpClientEngine>
class PlainHttpEngineFactory : EngineFactory<HttpClientEngine>    // CIO, http only

// kube-kmp-transport, iosMain
interface DarwinClientIdentity : ClientIdentity { val identity: SecIdentityRef; val intermediates: List<SecCertificateRef> }
class DarwinEngineFactory : EngineFactory<HttpClientEngine>

// @InternalKubeKmpApi, transport commonMain
object EngineErrors { fun classify(error: Throwable): KubeException? }
```

`ClusterConnection` already carries the `CredentialSource`, so `create` takes no separate credentials argument.

### Wiring

Create one `KubeEngines` per process, in the app's dependency graph, and one client per cluster. Close clients
with their cluster; close the engines at process end.

```kotlin
val engines = KubeEngines.platformDefault()     // once per process

suspend fun clientFor(cluster: StoredCluster): KubeClient {
    val endpoint = ServerEndpoint.of(cluster.origin, cluster.basePath)           // or ServerEndpoint.parse(url)
    val trust = TlsTrust.Pinned(cluster.caPins, base = TlsTrust.CustomCa(cluster.caPem))
    val connection = ClusterConnection(endpoint, TlsConfig(trust, serverName = cluster.tlsServerName), source)
    return KubeClients.create(connection, engines, KubeClientConfig(defaultFieldManager = "pock8s"))
}
```

(a) Token (service account, bootstrap token): `StaticTokenCredentialSource(Secret(token))`. A 401 is final: the
source returns the rejected credentials, so the client throws `Unauthenticated(REJECTED)` without a retry
(`credentialsRenewed` false).

(b) Client certificate: `NoCredentialSource` plus `TlsConfig(clientIdentity = identity)`. On Android and the JVM
the identity implements `JvmClientIdentity`; over the Android Keystore that is a key manager whose
`getPrivateKey` returns the keystore's non-exportable key and whose `getCertificateChain` returns the chain:

```kotlin
class KeystoreIdentity(private val alias: String) : JvmClientIdentity {
    override val id: String get() = "keystore:$alias"                 // part of the engine key, not secret
    override fun keyManager(): X509KeyManager {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val factory = KeyManagerFactory.getInstance("PKIX").apply { init(store, null) }
        // AliasKeyManager: the app's small X509KeyManager wrapper that offers `alias` only.
        return AliasKeyManager(factory.keyManagers.filterIsInstance<X509KeyManager>().single(), alias)
    }
}
```

The engine factory rejects any identity that does not implement the platform interface with
`IllegalArgumentException`. Engines are created per identity id, so a certificate is only presented to its own
cluster.

(c) OIDC: the consumer's `CredentialSource` over its `OidcSessionManager`, written as described in "Mapping the
OIDC session onto CredentialSource". The client calls `credentials()` before every request and
`onUnauthorized(rejected)` at most once per request after a 401. A read is then sent once more with the renewed
credentials. A write, an exec or a port-forward is not: it fails with `Unauthenticated(REJECTED)`, its
`credentialsRenewed` says whether the source handed out other credentials, and the next request carries them; ask the
user again before sending the write anew. For a write, `onUnauthorized` is called only when the 401 is the API
server's own refusal of the credentials (`KubeException.Api.isCredentialRejection`), never for an admission webhook's
401, which says nothing about the token. Check the `ServerBinding` when the cluster is opened; the mapping per request
is only the safety net.

```kotlin
// OidcCredentialSource (kube-kmp-auth-ktor): the adapter described in that section.
val connection = ClusterConnection(endpoint, TlsConfig(trust), OidcCredentialSource(manager, pinnedOrigin, allowListStore))
val client = KubeClients.create(connection, engines)
```

(d) Opted-in plain http: only for an endpoint built with `ServerEndpoint.parse(url, allowInsecureHttp = true)`,
the default `TlsConfig()` and `NoCredentialSource`. `KubeClients.create` routes it to `KubeEngines.plainHttp` (CIO
on the JVM and Android) and throws `IllegalArgumentException` for any other credential source or when no plain
pool exists. On Android this works under the strict network security config (cleartext forbidden), because CIO
does not consult it while OkHttp keeps refusing cleartext for everything else (pock8s decision 0003). iOS has no
plain http engine: App Transport Security decides.

```kotlin
val endpoint = ServerEndpoint.parse("http://192.0.2.20:8001", allowInsecureHttp = true)  // kubectl proxy
val client = KubeClients.create(ClusterConnection(endpoint, TlsConfig(), NoCredentialSource), engines)
```

### What the client guarantees on top of the `KubeClient` contract

- Every call: `KubeRequests` builds the request, the URL is `endpoint.url(pathAndQuery)`, `CredentialExecutor` adds
  the token inside the attempt only, and for a read `RetryPolicy` retries around it. A watch or a log is retried only
  when its connection broke before any answer arrived, never after its answer started. Retry delays run on the
  caller's coroutine clock.
- A write is sent once: the client never sends it again after the server answered it, whatever the answer, and never
  after a failure that may have come after the request left. Admission (and every webhook in it) runs before a write
  is applied, and a webhook may deny with any code, a 401 or a 429 included; a proxy or an aggregated API server may
  have acted before it answered. So a write's 401 is `Unauthenticated(REJECTED)` with the server's `Api` failure as
  cause (see (c) above), and its 429, 5xx or `Timeout(READ)` is the call's failure; the engines never send a request a
  second time on their own (see "TLS per engine"). Only an attempt whose connect failed is tried again, as
  `RetryPolicy` says, because nothing of it left: `Transport(Unreachable)` from an unknown host, a refused connection
  or no route, and `Timeout(CONNECT)` from Ktor's connect timeout (`EngineErrors.neverSent`; on iOS only "cannot find
  host", "cannot connect to host" and "DNS lookup failed"). The check of that next attempt sees why
  (`OutgoingWrite.earlierFailures`). So for a write, an exec and a port-forward `Unreachable` and `Timeout(CONNECT)`
  mean nothing of it left; an engine failure that a read is told is `Unreachable` (the JVM classifies by the whole
  cause chain, so a reset connection whose cause was a refused connect is one; iOS's "not connected to the internet")
  is `ConnectionLost` for a write when it does not prove that. Dry runs are writes here too: they run admission. When the connection breaks
  after a write was sent, the call fails with `Transport(ConnectionLost)` and the write is not sent again: the server
  may have applied it. Read the object before repeating the write; a create with `generateName` in particular would
  make a second object. An app that relied on the retry of a write's 429 or 401 (before 0.5.0) must ask the user
  again.
- Reads on a pooled connection that the server closed (a keep-alive connection that timed out on the server, a NAT
  that forgot it) fail with `ConnectionLost` on the first attempt and are sent again by `RetryPolicy`, as GET.
  Reads keep renewing after a 401 and waiting for `Retry-After` after a 429. Since 0.5.0 the self-subject review
  POSTs, the only reads with a body, have one-shot bodies like writes, so OkHttp no longer follows a `503` with
  `Retry-After: 0` for them: the review fails with that 503.
- Errors: 3xx is `Transport(RedirectRefused)` and nothing is followed; any other non-2xx is
  `KubeException.Api.fromResponse` with the code of the status line and `Retry-After`; an error body larger than
  the body limit is dropped, not fatal. Engine exceptions become `Transport` failures without the engine
  exception as cause (`EngineErrors`): TLS and certificate failures are `Tls`, a pin mismatch is `CaChanged` with
  the presented pins, refused or unresolvable hosts are `Unreachable`, broken streams `ConnectionLost`, Android's
  cleartext refusal `InsecureTransportRefused`.
- Bodies are read up to `maxBodyBytes`, counted after the engine's transparent gzip decompression: the client's
  `TransportLimits.maxBodyBytes`, or the smaller limit of the call (`ListOptions`, `RawGet`, `ServiceProxyGet`).
- Watches: no request or socket timeout; the headers must arrive within `Timeouts.read` (`Timeout(READ)`, so a
  watch sent over a dead connection does not wait for ever), then the idle timer (`Timeouts.watchIdle`); lines through
  `WatchLineFramer`; a plain cold flow, so a busy collector stops reading. Cancelling the collector cancels the
  HTTP call and closes the stream.
- Logs: retried only before their answer, as watches; no request timeout; without follow the read timeout bounds
  silence between bytes, with follow only the connect timeout applies. Lines through `LogLineFramer`; cancellation
  closes the stream as for watches.
- `close()` cancels calls in flight; the pooled engine stays open. A call after it fails with
  `KubeClientClosedException` with `maybeSent` false: nothing was sent. A call it cut short fails with the same type,
  `maybeSent` true once the call had handed a request to the engine (the request may have reached the server: for a
  write the outcome is unknown) and false while it was still waiting before that (its credentials, a `Retry-After`).
  See "Failures outside KubeException" below.
- Logging: none. An `HttpEventListener` gets method, path without query, status or failure, time and headers after
  `SensitiveHeaders.redact`; never bodies. Keep it out of release builds or log at INFO at most.

### TLS per engine

| Setting | OkHttp (JVM, Android): tested | Darwin (iOS): compiled, not run |
| --- | --- | --- |
| `SystemRoots` | Platform trust manager (Android: network security config, system CAs only) | `SecTrustEvaluateWithError` with system anchors |
| `CustomCa` | Key store from the PEM bundle, trust manager for this engine only | Bundle as the only anchors of the trust object |
| `Pinned` | Normal verification, then the CA pins of the verified chain (rebuilt from the leaf by signature, so an appended CA does not count) via `Spki.pinSha256Hex`, inside every handshake: REST, WebSocket upgrades, reconnects | Same check on the evaluated chain in the challenge handler |
| `serverName` | SNI and hostname verification against it (OkHttp's verifier) | Verification against it; NSURLSession cannot set SNI |
| IP hosts | IP SANs (OkHttp's verifier) | System SSL policy |
| `InsecureAcknowledged` | Trust-all manager and verifier, the only such path | Server trust accepted without evaluation |
| Client certificate | `JvmClientIdentity.keyManager()` | `DarwinClientIdentity.identity` in the client certificate challenge |
| Redirects | `followRedirects` and `followSslRedirects` off | Ktor's session delegate refuses them |
| Resending | `retryOnConnectionFailure` off, for requests and WebSockets, and every request body one-shot (the gate's interceptor marks it so): OkHttp follows a `503` with `Retry-After: 0` and a `421` on a coalesced HTTP/2 connection by sending the request again whatever `retryOnConnectionFailure` says, unless the body is one-shot. Ktor's OkHttp engine turns `retryOnConnectionFailure` on over a preconfigured client, so the factory turns it off in the engine's `config` too. The GET of a WebSocket upgrade has no body, and no network interceptor or event listener runs for it, so OkHttp would send it again after a `503` with `Retry-After: 0`, without the check, and the exec would start from the second upgrade; the gate's interceptor gives each write and upgrade a cookie jar of its own (`SendsOnce`), which OkHttp asks right before it writes each request, its own follow-ups included: a second asking fails the request before any byte of it is written, an upgrade as the `503` it got (`SendGatesTest`, `KtorExecTest`, `KtorPortForwardTest`). It is a second layer for REST writes too | Not controlled and not verified: whether NSURLSession sends a write again on a reused connection that broke is open |

Each OkHttp engine has its own connection pool and a dispatcher allowing 256 concurrent calls per host, because
every watch holds a call. `EnginePool.evict(spec)` after the user confirmed a new CA drops the old engine and its
TLS sessions. Its WebSocket client keeps no idle connection: the API server closes a connection after some refused
upgrades (500 "container not found") without `Connection: close`, and the next upgrade on it would fail.

The CIO engine of opted-in plain http clusters (`PlainHttpEngineFactory`) has no pipelining, so it opens a
connection per request and never sends one again after it was written; only the connect is repeated
(`connectAttempts`), before anything was sent. `NoResendTest` checks both engines.

### Tests

- `kube-kmp-client` `commonTest`: `KtorKubeClientTest`, `KtorStreamingTest` and `KtorLogsTest` on a scripted MockEngine
  running on the test scheduler (verbs, paging, continue expiry, 401, Retry-After, redirects, limits, redaction, watch
  framing, ERROR, idle timeout, cancellation, close, Table and fallback, discovery ETags, log options, framing,
  timeouts and errors); `LogsTest` for the pure log parts.
- `kube-kmp-client` `jvmTest`: `NoResendTest`, create, update, patch and delete over HTTP/1.1 and HTTP/2 (OkHttp)
  and over plain http (CIO), where the server reads the write and then closes the connection or resets the stream:
  the server sees each write once and the call fails with `ConnectionLost`; a GET and a watch on a pooled connection
  that the server closed or reset are sent again by `RetryPolicy`, a watch whose answer started is not; a write
  answered with a `503` and `Retry-After: 0` is sent once (OkHttp would follow it); a write to a port nobody listens on
  is tried again with the refusals in `OutgoingWrite.earlierFailures`. `WriteSentOnceTest`: which engine failures let
  a write be tried again (a failed connect) and which end it.
- `kube-kmp-client` `commonTest`: `KtorWriteCheckTest`, every write (dry runs included) answered with a webhook's or
  the API server's 401, a 429, a 500, a 503 or a 504 is sent once and its check asked once; the API server's 401
  renews an OIDC-like source for the next request, a webhook's leaves it alone, a static token and a client
  certificate fail as before. `CredentialExecutorTest` (transport) holds `executeOnce` to the same.
- `kube-kmp-client` `jvmTest`: `OkHttpTlsTest` against MockWebServer with `HeldCertificate`; `KtorExecTest`, exec
  through the OkHttp and CIO engines against MockWebServer's WebSocket server (handshake, frames, refused upgrades,
  an upgrade sent once after the API server's or a webhook's 401 and a webhook's 429, a lost connection, a silent peer
  and the ping).
- `kube-kmp-stream` `commonTest`: `ExecSessionTest` and `ExecFailureReasonTest`, the session against a scripted
  `FrameSocket`.
- `kube-kmp-client` `commonTest`: `KtorWritesTest` for apply, dry run, delete options and write errors on the wire;
  `KtorWarningsTest` for the `Warning` headers of reads, writes, dry runs, watches, errors and retried attempts.
- `kube-kmp-client` `jvmTest`: `WarningsWireTest`, the same headers through the OkHttp engine (HTTP/1.1 and HTTP/2)
  and the CIO engine against MockWebServer; `EditWireTest`, the bytes, query and media type of an update and an apply
  (dry run and real, `Strict`, with and without `force`) as they arrive, against what the check was shown, on the same
  engines.
- `kube-kmp-core` `commonTest`: `WarningsTest` (the `Warning` parser, with random input, and the collector) and
  `ManagedFieldsTest` (the `managedFields` reader: sets in the server's shapes, malformed and oversized sets, random
  trees).
- `kube-kmp-testing` `commonTest`: `KubeClientContract` and `WriteContract`, run against `FakeKubeClient` and against
  `KtorKubeClient` over `FakeApiServer`, a MockEngine API server backed by a `FakeKubeClient`.
  `FakeWarningsTest` and `FakeEditTest` hold the fake's warnings, update preconditions (resource version, uid), dry
  runs and exact bytes.
- Live: `LiveWriteContractTest` (`kube-kmp-testing` `jvmTest`) runs the scenarios of `WriteContract` a third time,
  against the real API server, gated like the live tests below. Each scenario works in a `kk-apply-*` namespace of
  its own and deletes it. This run is what holds the fake to the server: a scenario that passes on the fake and
  fails there is a bug in the fake.
- Live: `LiveConformanceTest` (`kube-kmp-client` `jvmTest`) runs when `KUBEKMP_IT_KUBECONFIG` names a kubeconfig
  of a local throwaway cluster, and is skipped otherwise:

  ```
  KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig.yaml ./gradlew :kube-kmp-client:jvmTest --tests '*LiveConformanceTest*'
  ```

  It uses the file's current context, refuses the default kubeconfig and any server not on loopback, and cleans
  up its `kubekmp-it-*` namespace and the CRDs of `widgets` and `ancients` in the group `kubekmp-it-*.kubekmp.test`,
  which is the run's own. The log tests read the sample workloads of `compatibility/samples.yaml` (`shop/web` and
  `payments/batch-worker`) and are skipped when they are missing; `compatibility/samples.sh <kind node container>`
  applies them to a kind cluster and waits until they are usable. The previous log comes from the test's own pods
  in its namespace, deleted at the end: `crasher`, which crashes once and then runs, and `looper`, which keeps
  crashing, whose previous log must be the whole log or `LOG_NOT_RETRIEVABLE`. The compatibility
  workflow runs the live tests against every supported minor, see `docs/COMPATIBILITY.md`.
- Live: `LiveApplyTest`, gated the same way, covers apply with two field managers, force, dry run on every verb,
  invalid objects, the scale and status subresources, delete options, a Job deleted without a propagation policy,
  and the standard actions as listed under "Standard actions". It works in a `kk-apply-*` namespace and deletes it;
  its only request outside is a dry-run patch of a node.
- Live: `LiveExecTest`, gated the same way, runs commands in a `kubekmp-it-exec-*` namespace it deletes: the exit
  code of `sh -c 'exit 3'`, input echoed by `cat` and its end, `stty size` before and after a resize under a
  terminal, the same with `v4.channel.k8s.io` only, the typed failures, service accounts with `get` and `create`,
  `get` only and `create` only on `pods/exec` (what each may do depends on the minor), and a rejected token.

## Core URL types and ServerEndpoint

There is exactly one URL parser, `WebUrl` in core. `ServerEndpoint` is not a URL type. It is the API server as
the transport uses it, built from core's types:

| Source | Factory |
| --- | --- |
| A string from the user | `ServerEndpoint.parse(text)`. Syntax errors carry `urlProblem` and the `InvalidUrlException` as cause |
| A `WebUrl` already parsed, e.g. from the import | `ServerEndpoint.fromWebUrl(url)`. Rejects user info, query and fragment |
| `ImportReport`'s `ServerReport` | `ServerEndpoint.of(server.origin, server.basePath)` |

All three apply the transport rules on top of `WebUrl`'s syntax:
- `https` only, unless the caller opts in per cluster with `allowInsecureHttp`;
- an ASCII DNS name (no `_`) or an IP address;
- a base path of plain segments.

`endpoint.origin` is the `ServerOrigin` used for `ServerAllowList.check`, after the engine has pinned the CA. Use
`origin.withCaSpkiSha256(fingerprint.hex)`; `Sha256Fingerprint.hex` has the same format as
`ServerOrigin.caSpkiSha256`.

## Mapping the OIDC session onto CredentialSource

`kube-kmp-auth` keeps its own result types (`SessionResult`, `LoginReason`, `ServerBinding`). The OIDC
`CredentialSource` adapter, `OidcCredentialSource` in `kube-kmp-auth-ktor`, is a thin mapping per cluster. It holds
the cluster's `OidcSessionManager`, the cluster's pinned `ServerOrigin` and a `ServerAllowListStore` from which it
loads the identity's `ServerAllowList` before every token (and saves an `updatedList`).

| Auth result | `credentials()` / `onUnauthorized()` returns | What the client throws |
| --- | --- | --- |
| `SessionResult.Valid(token)` | `Credentials.Bearer(token)` | Nothing (request sent) |
| `SessionResult.LoginRequired(reason)` | `Credentials.LoginRequired(<user text for reason>)` | `Unauthenticated(LOGIN_REQUIRED, detail)` |
| `SessionResult.Unavailable(cause)` | `Credentials.Unavailable(<user text>, cause)` | `Unauthenticated(CREDENTIALS_UNAVAILABLE)` |
| `SessionResult.RejectedByServer` (from `onUnauthorized`) | `rejected` unchanged, so there is no retry | `Unauthenticated(REJECTED)` with the 401 as cause |
| `ServerBinding.Allowed(updated)` | Persist `updated`, then continue with the session result | |
| `ServerBinding.ConsentRequired` | `Credentials.LoginRequired("consent required …")` | `Unauthenticated(LOGIN_REQUIRED)` |
| `ServerBinding.Refused` | `Credentials.Unavailable(<reason text>)` | `Unauthenticated(CREDENTIALS_UNAVAILABLE)` |

Rules for the adapter:
- `onUnauthorized(rejected)`:
  - If `rejected` is not a `Bearer`, return `rejected`.
  - Otherwise call `manager.onUnauthorized(rejected.token)` and map the result as in the table.
- The manager already rate-limits reactive refreshes (`MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS`), as the
  `CredentialSource` contract requires.
- Neither method may throw, except `CancellationException`. A `cause` must not be a `CancellationException` and
  must not carry tokens; `SessionResult.Unavailable.cause` already carries none.
- Check the binding when the cluster is opened, after the first TLS handshake has pinned the CA, and show the
  consent screen there. The per-request mapping of `ConsentRequired` and `Refused` is only a safety net, so a
  token never goes out without a binding.
- `CredentialExecutor` already refuses any `Bearer` to an `http` endpoint, which matches `RefusalReason.NOT_HTTPS`.
- For a write, an exec or a port-forward the client calls `onUnauthorized` only after the API server's own refusal of
  the credentials (`isCredentialRejection`: code 401, reason and message `Unauthorized`), never after an admission
  webhook's 401, so a webhook cannot make the session drop a valid token. The renewed token goes out with the next
  request; the write itself is not sent again.

Known gap: `Credentials.LoginRequired.reason` and `KubeException.Unauthenticated.detail` are user text, not a
typed reason.
- The app owns the `OidcSessionManager` and can ask it directly, for example to decide on a silent
  re-authorization for `MISSING_ID_TOKEN` or `NEEDS_REAUTHENTICATION`.
- If a typed reason must cross the client boundary, add an optional `code: String?` to both types. Do not parse
  the text.

## Guidance for whoever writes the Ktor implementation

This guidance was written before the implementation and is kept as its specification; "Building a client"
describes what was built.

1. **Where it lives.**
   - `KtorKubeClient` goes in `kube-kmp-client`.
   - Engine factories implement `EngineFactory<HttpClientEngine>`: OkHttp in transport `jvmMain`, Darwin in
     transport `iosMain`.
   - Add Ktor to transport and client at that point. The catalog pins 3.6.2; check that it resolves on the build
     host first (only 3.6.0 and 3.6.1 were in the local cache during this phase).
   - Add `kube-kmp-crypto` as a dependency of the engine source sets, not of transport `commonMain`.
2. **Request flow per call.**
   - Build the request with `KubeRequests.*(…, config.defaultFieldManager)`.
   - The URL is `endpoint.url(spec.pathAndQuery)`. Never resolve a path against the endpoint.
   - Wrap the HTTP call of a read in `CredentialExecutor.execute`, of a write or an upgrade in
     `CredentialExecutor.executeOnce` (amended in 0.5.0: never sent again after an answer):
     - a 401 returns `AttemptOutcome.Unauthorized(KubeException.Api.fromResponse(401, body))`;
     - write `Authorization: Bearer ${token.reveal()}` only inside the attempt.
   - Wrap that in a retry loop driven by `RetryPolicy.decide`:
     - transient failures are retried for GET and HEAD only;
     - a write is retried only after a failure `EngineErrors.neverSent` proves came before anything left (amended in
       0.5.0: no retry of a write's 429);
     - when `spec.streaming` is set, only a `ConnectionLost` before any answer is retried (amended with the
       transport resend fix: OkHttp used to cover a stale pooled connection itself).
   - The engines must not resend a request on their own: OkHttp's `retryOnConnectionFailure` off, and request bodies
     one-shot so that OkHttp does not follow a `503` with `Retry-After: 0` (amended in 0.5.0).
3. **Errors.**
   - Any non-2xx answer → `KubeException.Api.fromResponse(status.value, bodyTextBoundedBy(maxBodyBytes), headers["Retry-After"])`.
   - Any 3xx → `Transport(RedirectRefused)`. Set `followRedirects = false`.
   - Map engine exceptions to `TransportFailure`:

     | Engine exception | `TransportFailure` |
     | --- | --- |
     | TLS handshake failure | `Tls` |
     | Connect timeout | `Timeout(CONNECT)` |
     | Socket timeout | `Timeout(READ)` |
     | `HttpRequestTimeoutException` | `Timeout(REQUEST)` |
     | `UnknownHost` / `ConnectException` | `Unreachable` |
     | EOF while reading | `ConnectionLost` |

   - Always rethrow `CancellationException` first.
   - Never pass an engine exception as cause if its message could contain a URL with a token, or a body.
4. **Bodies.**
   - Decode with `KubeResponses.*(body, config.transport.limits.json)`.
   - Stop reading at `maxBodyBytes` and throw `Transport(ResponseTooLarge(BODY, n))`.
   - With gzip on, count the decompressed size.
5. **Watches.**
   - No request timeout. Fail with `Timeout(READ)` when the headers do not arrive within `Timeouts.read`.
   - Push bytes into `WatchLineFramer(limits.maxWatchLineBytes)`.
   - For each line call `WatchEvents.eventOrThrow(WatchEvents.parseLine(line, limits.json))`. For `watchTable`, use
     one `TableWatchDecoder` per connection instead.
   - Emit with a plain `flow {}`, so backpressure suspends reading.
   - If nothing arrives for `Timeouts.watchIdle`, throw `Timeout(WATCH_IDLE)`.
   - At a normal end of stream, process `framer.finish()` and then complete.
6. **listTable.** Use `KubeResponses.table`; it already handles a server that answers with a plain list
   (`serverRendered = false`).
7. **Discovery.** Use `DefaultDiscoveryCache` with a `DiscoveryFetcher` that:
   - sends `Accept` plus `If-None-Match`;
   - maps 304 to `NotModified`;
   - uses the client's credentials and limits.
8. **TLS per engine.** Follow the numbered requirements in the `EngineFactory` KDoc.
   - `CustomCa`: a trust manager or keystore for that engine only, never a global one.
   - `Pinned`:
     - After normal chain verification, compute the pin of each non-leaf certificate in the verified chain with
       `Spki.pinSha256(der, sha256)` from `kube-kmp-crypto`.
     - Wrap each pin in `Sha256Fingerprint` and call `CaPinning.check`.
     - Do this on every handshake, including WebSocket upgrades.
     - Transport defines no crypto ports and no SPKI code of its own.
   - `serverName`: the SNI and hostname-verification override. Never disable verification.
   - IP hosts (`endpoint.isIpAddress`) are verified against IP SANs.
   - `InsecureAcknowledged` is the only trust-all path. It is never built from an import.
   - One `EnginePool` per process.
   - Reject any `ClientIdentity` that does not implement the platform interface you define, for example
     `JvmClientIdentity { fun keyManager(): X509KeyManager }` and a Darwin equivalent around a `SecIdentity`.
9. **Logging.**
   - INFO at most.
   - Every header goes through `SensitiveHeaders.redact`.
   - Never log bodies, and never log URLs with a query.
10. **Streams (stream module).**
    - Offer `ChannelProtocol.OFFERED`.
    - Abort through `ChannelProtocol.negotiated(selectedHeader)`; it throws `Transport(Protocol)` for a subprotocol
      that was not offered.
    - Use the same engine, TLS and `CredentialExecutor` as REST.
    - Check `limits.maxWebSocketFrameBytes` while frames are joined: OkHttp refuses Ktor's `maxFrameSize`.
11. **Tests.** Add MockEngine contract tests in `kube-kmp-testing` that run the same scenarios against
    `FakeKubeClient` and the Ktor client, so the fake stays faithful.

## The writer and its send check

`KubeClient` reads: every call is a GET, except `review`, a POST of a self-subject review that the server stores
nothing of. Everything that changes the cluster or runs code in it is on the client's writer:

```kotlin
// build.gradle.kts of the module that writes: implementation("…:kube-kmp-writes"), and
// languageSettings.optIn("io.github.johnnycube.kubekmp.writes.KubeWriteApi")
val writer = client.writer(check)                       // the same client: one session, no second login
writer.patch(target, Patch.Merge(body))                 // asks check right before each attempt
```

- The writer is a view of the client, not a client of its own: the same server, TLS settings, engine and connection
  pool, credential source with its refresh, retry policy, timeouts and limits. A write is sent once (see "What the
  client guarantees"): no retry after a 401 or a 429.
  `writer` takes nothing but the check. Closing the client ends its writers.
- kube-kmp-client depends on kube-kmp-writes with `implementation`: in a JVM or Android compilation a module that
  does not declare kube-kmp-writes itself cannot name `KubeWriter` and so cannot write. That fence is the JVM
  classpath's. Kotlin/Native compilations (iOS) and the shared metadata compilations of a multiplatform module
  (`commonMain`, `iosMain`) see the writes artifact transitively, through the client's `commonMain` `implementation`
  dependency, and there only the opt-in stands between a module and a write. A consumer that wants the classpath
  fence keeps its read-only modules JVM/Android-only, as pock8s does. The marker `KubeWriteApi` makes every use an explicit opt-in:
  `writer`, the provider's `writer`, `KubeWriter` and the writer's extensions (`serverSideApply`, `execAndCollect`,
  `forwardLocalPort`) carry it. The client itself opts in only on the two declarations of `KtorKubeClient` that
  build its writer, so a new file of the client that writes does not compile without an opt-in of its own, and
  `ClientWritesApiTest` refuses that opt-in.
- The check (`SendCheck.allows(OutgoingWrite)`) is asked once per attempt: after its credentials were resolved and
  after every wait of the client (the backoff after a failed connect, a slow credential source), right before
  the request is handed to the engine, and before every WebSocket upgrade of an exec or port-forward, so before each
  connection of `forwardLocalPort`. `OutgoingWrite` is exactly what is about to leave: kind, method, server, the
  configured TLS server name, group, version, resource, subresource, namespace, name, the query as sent, the content
  type and the body's bytes, which are the bytes sent, the attempt, the failures of the attempts before
  (`earlierFailures`, each a failed connect: the only reason a write is tried again), and the TLS trust (`trust`, a
  `ConnectionTrust`, below).
- `OutgoingWrite.trust` describes the TLS trust the attempt goes out with, from the TLS setup the client's engine was
  built with, never from the caller: each engine factory of kube-kmp records what its engine verifies, and the client
  reads it from the engine, not from the `connection` it was given with it, so a `KtorKubeClient(connection, engine)`
  whose engine was built for other TLS settings reports the engine's (`tlsServerName` too). `TrustKind.SYSTEM_ROOTS`,
  `CUSTOM_CA` with `caCertificatesSha256`, `INSECURE_SKIP_VERIFY` or `PLAIN_HTTP` (an `http` endpoint), and
  `pinnedCaSpkiSha256` with the CA pins of a pinned trust (the kind is then the pin's base). `UNKNOWN` (from 0.3.1) when
  kube-kmp does not know: an engine none of its factories built (a consumer's own, a `MockEngine` in a test, or one
  a consumer's `EngineFactory` wraps or decorates instead of returning the factory's engine itself), or an `https`
  server through the plain http engine, which accepts no certificate. A check that binds writes to a
  confirmed trust must treat `UNKNOWN` as matching nothing; comparing the whole value, as below, does. A `when` over
  `TrustKind` without `else` needs a branch for it. `caCertificatesSha256` is the SHA-256 of the DER of each
  certificate the engine took as an anchor from the CA bundle (on the JVM as the JDK reads the bundle, on iOS each
  `CERTIFICATE` block), in the bundle's order. The JDK also takes blocks that `Spki.certificatesFromPem` skips
  (`X509 CERTIFICATE` or `TRUSTED CERTIFICATE` labels, a `PKCS7` block): their certificates are anchors of the JVM
  engine and are listed, so an app that hashes the confirmed PEM with `Spki` gets a shorter list and refuses, as it
  must. Each digest is lowercase hex without colons: per certificate what
  `openssl x509 -noout -fingerprint -sha256` prints, and what poctos stores for a Talos
  CA. The PEM text is not hashed, so comments and line breaks do not change it. Every certificate of a bundle is a
  trust anchor, so a check that binds a write to the CA the user confirmed compares the whole list:

  ```kotlin
  val check = SendCheck { write ->
      write.server == confirmed.server &&
          write.trust == ConnectionTrust(TrustKind.CUSTOM_CA, confirmed.caSha256)   // equal by value, in order
  }
  ```

  talos-kmp has the same type with the same property names (`kind`, `caCertificatesSha256`); the kinds only partly
  overlap: `CUSTOM_CA` and `UNKNOWN` are in both, `SYSTEM_ROOTS`, `INSECURE_SKIP_VERIFY`, `PLAIN_HTTP` and the pins
  are kube-kmp's only. `FakeKubeClient.trust` sets what the fake reports (the system roots unless a test sets it).
- The OkHttp engines run up to 256 calls per host and queue the rest. On them the check is asked once more for the
  same attempt, on the engine's thread, when the engine lets the request out of its queue (`SendGates`, an
  interceptor that runs before the connect), so a write never leaves after its check turned false while it waited
  behind other calls. Darwin, the CIO engine of plain http clusters and other engines have no such hook. What is left
  after the last asking: the DNS lookup (bounded only by the call's timeout), a connect per resolved address, a new
  connection when the HTTP/2 stream limit is reached, and the TLS handshake.
- The client's public API is held to this in its build. `api/public-api.txt` classifies every entry of the client's ABI
  dumps, InternalKubeKmpApi included: GATED (the writer's entries), INERT (decided from the dump: not suspend, no
  Flow, no client or channel type) or READ; `ClientWritesApiTest` fails when the file and the dumps differ, and
  holds the main sources to rules a dump cannot show (where `KubeWriteApi` is opted in, no suppressed opt-in error,
  no `runBlocking`, no new thread, scope or coroutine start outside the files that have one today, a reviewed list of
  every line that can send a write or an upgrade or reach the engine). `ReadEntriesTest` calls every
  READ entry, keyed by name and parameters, against a local server and allows only GETs without `Upgrade` that reach
  no exec, attach, port-forward or proxy, and the three review POSTs; the two `serviceProxyGet` entries also a GET
  through a Service's proxy.
- The same interceptor is a fence at run time, and it fails closed. A request leaves an OkHttp engine of
  `OkHttpEngineFactory` only
  - with a gate of the writer that says yes;
  - with the mark of `KtorKubeClient`, which its own HttpClient puts on every request, as a read: a GET without
    `Upgrade` or a method override that reaches no `exec`, `attach`, `portforward` or `proxy` (an encoded slash counts
    as a slash), or a POST without query to exactly one of the three self-subject review paths;
  - with the mark of `serviceProxyGet`, as a GET without `Upgrade` or a method override whose decoded path is
    `api/v1/namespaces/<ns>/services/<service>/proxy` after the base path, with no `.` or `..` segment after it;
  - with the mark of the OIDC client, as a GET or POST without `Upgrade` and without a bearer token, on an engine
    without a client certificate.

  Anything else fails before it leaves, unmarked requests included: another HttpClient on the client's engine, a
  pipeline step that drops the mark, or OkHttp called directly cannot write. The marks and the gate ids are random
  values of the process, not forged by writing a header. What the fence does not stop is code that marks a request
  or opens a gate itself through `SendGates` (`@InternalKubeKmpApi`); in the client those are reviewed lines of
  `ClientWritesApiTest`, and its main code never names the OIDC mark. A request the fence refuses is a fault of
  kube-kmp: the call fails with `KubeFenceRefusedException`, nothing was sent, and it is not retried. A refused
  request of the OIDC client stays `OidcHttpProblem.TRANSPORT`, the one failure the session logic handles (see
  `KtorOidcClient`). These engines serve
  only kube-kmp's own clients; a consumer that sends its own requests through them is refused. Darwin, the CIO engine
  of plain http clusters and engines built elsewhere have no fence: there the check before the engine, the client's
  source rules (`ClientWritesApiTest`) and its tests are all there is.
- The fence and the trust a write reports hold for an engine as the factory returned it. A Ktor engine's
  configuration is public and mutable (`engine.config`), and Ktor builds the engine's OkHttp clients from it lazily,
  at the first request of each timeout setting. Code that changes it afterwards (`OkHttpConfig.preconfigured`,
  `webSocketFactory`, `config { }` with another socket factory, trust manager or hostname verifier) gets clients
  without the interceptor, so nothing is fenced, and verifying something else, while the engine's recorded trust
  (`EngineTrust`) and so `OutgoingWrite.trust` still name what the factory built. kube-kmp does not detect this:
  Ktor keeps `config { }` in an internal field, so no check could see every change. Never reconfigure an engine of
  kube-kmp's factories; build another one.
- False, or a check that throws an `Exception`, ends the call with `KubeException.NotSent` (`REFUSED`, `CHECK_FAILED`, the attempt):
  nothing of that attempt was sent, it is not tried again, and the failures of the attempts before (each a failed
  connect, so nothing reached the server) are its suppressed exceptions. A cancellation thrown by the check
  stays a cancellation, and an `Error` propagates unchanged; nothing is sent in either case. Reads never ask it. Without a check, `SendCheck.Always` allows every attempt.
- A client of its own (a fake, a decorator) writes only as a `KubeWriterProvider` (`@InternalKubeKmpApi`); for any
  other `writer` throws `IllegalArgumentException`. `FakeKubeClient` is one: its writer asks the check once per
  attempt, before anything is recorded or changed; a throttled write (`throttleNext`) fails with its 429 once, and
  `unreachableNext` scripts failed connects, tried again with the failures in `OutgoingWrite.earlierFailures`, as the
  client does (`KubeWriterContract`).
- Consumers find the writer by name: pock8s's bytecode tests look for `writer`. A future public entry that returns a
  writer must be classified GATED in `api/public-api.txt` and be named `writer`, so those tests keep seeing every way
  to one.

### Failures outside KubeException

Three failures of a call are not answers of the cluster and so not `KubeException`s. Each has a type of its own, in
kube-kmp-core, and each is an `IllegalStateException`, so a catch of that, as before 0.3.0, still compiles and
catches them:

| Type | When | Sent? | What to do |
| --- | --- | --- | --- |
| `KubeFenceRefusedException` | The run-time fence of the OkHttp engines refused a request of the client | Nothing | A bug of kube-kmp: report it, do not retry |
| `KubeClientClosedException`, `maybeSent == false` | The client was closed before the call handed a request to the engine | Nothing | The owner closed it; use a new client |
| `KubeClientClosedException`, `maybeSent == true` | The client was closed while the call was in flight | Maybe | Unknown outcome: read the object before repeating a write |

```kotlin
try {
    client.writer(check).delete(target)
} catch (e: KubeException.NotSent) {            // the check said no: nothing was sent
} catch (e: KubeFenceRefusedException) {         // a bug of kube-kmp: nothing was sent
} catch (e: KubeClientClosedException) {
    if (e.maybeSent) showUnknownOutcome() else showNotSent()
}
```

A cancellation of the caller stays a `CancellationException` (on the JVM also an `IllegalStateException`: catch the
two types above, not their supertype, when cancellation must pass).

## Writes: server-side apply, dry run, conflicts

### Calls

```kotlin
sealed interface Patch { Json(body); Merge(body); StrategicMerge(body); Apply(body, fieldManager, force = false) } // toString hides body
fun Patch.Apply.Companion.of(configuration: KubeObject, fieldManager: String, force: Boolean = false): Patch.Apply
class ApplyOptions(fieldManager: String, force: Boolean = false, dryRun: Boolean = false, fieldValidation: FieldValidation? = null)
@KubeWriteApi suspend fun KubeWriter.serverSideApply(target: ObjectRef, configuration: KubeObject, options: ApplyOptions): KubeObject
sealed interface DeleteResult { Deleted(status); Object(obj) { val stillExists: Boolean } }
sealed interface DeleteCollectionResult { Objects(items, resourceVersion); Unlisted(status) }

// Errors as data, on KubeException.Api
val causes: List<StatusCause>                              // StatusCause(reason, message, field)
val fieldManagerConflicts: List<FieldManagerConflict>      // FieldManagerConflict(field, manager, subresource, apiVersion, time, message)
val isFieldManagerConflict: Boolean                        // a 409 of server-side apply: retrying cannot help
val isStaleConflict: Boolean                               // any other 409 Conflict: read again, then retry
val isApplySchemaError: Boolean                            // never retryable
object StatusCauseReasons { FIELD_MANAGER_CONFLICT; FIELD_VALUE_INVALID; FIELD_VALUE_REQUIRED; ... }
```

- **Server-side apply** is `PATCH` with `application/apply-patch+yaml`, `fieldManager` and, to take fields over,
  `force=true`. `serverSideApply` is the shorthand for `patch(target, Patch.Apply.of(...), PatchOptions(...))`. The
  server creates the object when it does not exist and returns the object after the apply.
- **The body is JSON.** JSON is valid YAML, so the media type is the YAML one that every server reads. The library
  sends the caller's JSON tree as it is, because the tree that was validated and compared is then the tree the
  server reads; the server's YAML parser has its own rules for unquoted scalars. A caller with YAML text decodes it
  with `KubeYaml` first. `Patch.Apply(body, ...)` still takes any text, YAML included.
- **The configuration** needs the `apiVersion` and `kind` of the target and its name. `Patch.Apply.of` leaves out
  `metadata.managedFields`, which the server refuses in a configuration. A `metadata.resourceVersion` in it turns
  the apply into a compare-and-swap. An object read from the cluster can be edited and applied as a whole: a field
  that keeps its value never conflicts, it becomes shared with its owner. "Saving an edit" below says what that
  costs.
- **A truncated object is never written.** `create`, `update`, `serverSideApply` and `Patch.Apply.of` throw
  `IllegalArgumentException` for a `KubeObject` with `truncated = true`: the JSON limits cut parts of it when it
  was read, and writing it back would delete them. Read it again with limits that fit.
- **Permissions.** An apply needs the `patch` verb, and `create` as well when the object does not exist yet. An
  app that hides actions by RBAC checks both.
- **Field manager names.** The library refuses, before the request, a name that is blank, longer than 128 bytes of
  UTF-8, or that holds a character which is not printable. That follows what a Kubernetes 1.37 server answered when
  asked; the one difference is a name of spaces only, which that server accepts and the library does not.
- **Subresources** are addressed with `ObjectRef.subresource`. `status` takes a configuration of the kind itself,
  of which only `status` is used. `scale` takes an `autoscaling/v1` `Scale` and returns one. The object must exist.
- **Dry run** is `dryRun=All` in the query of every write (`WriteOptions.dryRun`, `ApplyOptions.dryRun`,
  `DeleteOptions.dryRun`). Delete and delete collection also carry `dryRun: ["All"]` in their body, and there the
  body is what counts: a 1.37 server reads the options of a delete from the body when there is one and from the
  query only when there is none, so a body that names no dry run deletes for real, whatever the query says. The
  query is there for a server or proxy that drops the body of a DELETE. The server runs defaulting, validation and admission and answers as for the real call, errors included; the result is
  the object to compare with the live one. Nothing is stored. Observed on Kubernetes 1.37: the answer for an object
  that would be created has a uid and no resource version, and for an existing object it keeps the live version.
- **Delete** answers in one of two shapes, and neither says by itself whether the object is gone:
  - `DeleteResult.Deleted` with the server's `Status` (its details carry the uid): the object is gone.
  - `DeleteResult.Object` with the object as the server sent it. It may be gone already, or still there.
    `stillExists` reads the answer, and says "gone" only when the answer leaves no doubt: there is no deletion
    timestamp, or there is one with a grace period of 0 and no finalizers, neither in the metadata nor in the
    `spec`. Everything else counts as still there, also an answer that does not say. It is the best reading of one
    answer, good for what to show right after the delete; the authority is the watch, or a `get` that ends in a
    404. `obj.isTerminating` is not the same: it only says that a deletion was asked for, and is true for a pod
    that is gone.
  - Observed on Kubernetes 1.37:
    - ConfigMaps and Secrets answer with a `Status`.
    - Services and ServiceAccounts answer with the object as it was, without a deletion timestamp, and are gone.
    - A Pod answers with the object, its deletion timestamp and its grace period, and is gone at once only when
      the period is 0. It is 0 for a pod that no node took, whatever the delete asked for.
    - An object with finalizers, or deleted with the foreground or orphan policy, answers with the object, a grace
      period of 0 and those finalizers.
    - A Namespace answers with the object, a deletion timestamp, no grace period and no finalizers in its
      metadata; it has `spec.finalizers: ["kubernetes"]` and `status.phase: Terminating`. It stays until its
      contents are gone, which took 4 to 6 seconds for an almost empty one. Meanwhile a create in it fails with a
      403 whose cause is `NamespaceTerminating`; what is in it can still be changed and deleted.
    - A dry run answers in the same shapes.
- **Always pass a propagation policy**, as kubectl does (`Background`). Without one each resource applies its own
  default, and that default is not always background: a `batch/v1` Job deleted without a policy leaves its pods
  behind, orphaned (observed on Kubernetes 1.37; the server says so in a `Warning` header, see "Warnings" below).
- **Delete collection** deletes every object the selectors of its `ListOptions` match. `limit` and `continue` are
  never sent: a server that got a page size would delete one page and stop. It answers
  `DeleteCollectionResult.Objects` with what it deleted, or would delete, which is an empty list when nothing
  matched; a 1.37 server always answers so for its built-in resources. `Unlisted` is an answer without a list, as an
  aggregated API may give, or one the client cannot read: the request succeeded, and what was deleted, or would be,
  is not known. A `ResponseTooLarge` on this
  call arrives after the delete has happened.

### Errors

| Answer | Read it with | Meaning |
| --- | --- | --- |
| 409 `Conflict` with `FieldManagerConflict` causes | `isFieldManagerConflict`, `fieldManagerConflicts` | An apply changes fields other managers own. One entry per field and owner. Apply again with `force`, or leave the fields out |
| 409 `Conflict` without causes | `isStaleConflict` | The object changed: stale `metadata.resourceVersion` on update or apply, or a delete precondition failed. Read again, then retry |
| 409 `AlreadyExists` | `isAlreadyExists` | Create of an existing name |
| 422 `Invalid` | `isInvalid`, `causes` | Validation refused the object, or an option of the request. One cause per field. Also an unknown or duplicate field in a JSON, merge or strategic merge patch with `FieldValidation.STRICT`: one cause whose field is `patch` |
| 500 without reason, message `failed to create typed patch object ...` | `isApplySchemaError` | An apply configuration with a field the kind does not have, or a value of the wrong type. `fieldValidation` does not change it |
| 400 `BadRequest` | `isBadRequest` | Unknown field on create or update with `FieldValidation.STRICT`; an apply configuration without `apiVersion` or `kind`, of another version or kind than its target (`invalid object type: ...`), with another name than the target, or with `managedFields` |

- The server does not send the owner of a conflicting field as data. It writes `conflict with "<manager>"`, then
  ` with subresource "<name>"` and ` using <apiVersion>` where they apply, into the cause message.
  `FieldManagerConflict` holds what was read from it; `manager` is null when a server words it differently, and
  `message` keeps the text. `apiVersion` is present only for an owner that wrote with update or patch.
- Field paths come in two notations. Conflicts use `.spec.replicas` and
  `.spec.template.spec.containers[name="web"].image`; validation uses `spec.replicas` and
  `spec.template.spec.containers[0].name`.
- `isConflict` is true for both kinds of 409 `Conflict`. A retry-on-conflict loop must ask `isStaleConflict`, and
  be bounded: a field manager conflict comes back unchanged on every attempt. A conflict answer too large to read
  as a `Status` arrives without causes and counts as stale, one more reason for the bound.
- `isRetryable` is false for an apply schema error although its code is 500: it is recognised by the wording of
  the message, as observed on Kubernetes 1.37. The client itself never repeats a write the server answered, except
  after a 429.
- The message of a `FieldValidation.STRICT` failure of a JSON or merge patch quotes the whole patched object
  (observed on Kubernetes 1.37). Do not show or log it for a Secret. Without `STRICT` an unknown field is dropped
  and the write succeeds with a `Warning` header that names it (see "Warnings").
- An immutable field mostly arrives as `FieldValueInvalid` with the message `field is immutable`, not as
  `FieldValueForbidden`.
- `FieldManagerConflict.field` is null when the server names none, like `StatusCause.field`.
- An empty map in a configuration (`labels: {}`) is a field of its own. Observed on Kubernetes 1.37: the server
  stores nothing for it, so a second manager that applies the same empty map conflicts with the first. Leave empty
  maps out.
- An update of a `Scale` carries the resource version of the workload, which its controller bumps with every status
  it writes. Scale with a merge patch of the subresource, or expect the 409 and retry.

### Warnings

```kotlin
class KubeWarning(code: Int, agent: String, text: String)                 // toString names the length, never the text
class WarningsCollected<R>(value: R, warnings: List<KubeWarning>, truncated: Boolean)
suspend fun <R> collectWarnings(block: suspend () -> R): WarningsCollected<R>
val KubeException.Api.warnings: List<KubeWarning>                         // the warnings of that error answer
fun FakeKubeClient.warnings(on: Verb, texts: List<String>)                 // the fake answers with them
```

The API server sends warnings in `Warning` headers, `299 - "text"`, with an answer that it otherwise gives as usual:
a deprecated API version, a field dropped by `fieldValidation=Warn` (the default), a duplicate environment variable,
an admission webhook's or a `ValidatingAdmissionPolicy`'s `Warn` action, a Job deleted without a propagation policy.
A dry run gets the same warnings as the real write, which is what an edit preview shows above its diff:

```kotlin
val preview = collectWarnings {
    writer.update(target, edited, UpdateOptions(WriteOptions(dryRun = true, fieldManager = "app", fieldValidation = FieldValidation.STRICT)))
}
show(preview.value, preview.warnings.map { it.text }, preview.truncated)
```

- `collectWarnings` puts a collector into the coroutine context of its block. Every answer a client call in that
  context gets hands its warnings to it: reads, writes, dry runs, a watch's or a log's answer headers, an error answer,
  and every attempt of a call, so a 429 that was tried again counts with its warnings. The signatures of `KubeClient`
  and `KubeWriter` do not change, nor do `OutgoingWrite` and `SendCheck`. `collectWarnings` sends nothing.
- The innermost collector gets them; an outer one does not see what a nested one took. Calls in another scope (an
  informer started elsewhere) report to none. When the block throws, its warnings are lost with it, except the failing
  answer's own, on `KubeException.Api.warnings`.
- The text is untrusted cluster content: show it escaped, never in a message or a log. Neither `KubeWarning`, nor
  `WarningsCollected`, nor the exception's message contains it.
- Bounded and fail-closed: a header value that is not a valid `warn-value` (a three digit code, an agent, a quoted
  string; several per value, separated by commas) is dropped with what follows it in that value. At most
  `KubeLimits.MAX_WARNINGS` (64) are kept, texts are cut at `KubeLimits.MAX_WARNING_TEXT_CHARS` (1,024), a header
  value over 64 Ki characters is dropped. `truncated` says when anything was left out.
- The same warning can appear twice: once per answer that carried it.

### Who owns this field

Reads keep `metadata.managedFields` as the server sends it: `get` returns it, live lists drop it
(`KubeObject.slimmed()`), so a view that shows owners reads the object with `get`. Each entry names a `manager`,
an `operation` (`Apply` or `Update`), an optional `subresource`, a `time`, and the fields in `fieldsV1`: a tree
whose keys are `f:<field>` for a field, `k:{"name":"web"}` for the item of a list with that key, `v:<value>` for an
item of a set, `i:<index>` for an item by position, and `.` for the item itself. `ManagedFields` in kube-kmp-core
reads it:

```kotlin
val entries = ManagedFields.of(deployment)                 // manager, operation, apiVersion, time, subresource, fields
val image = listOf(PathStep.Field("spec"), PathStep.Field("template"), PathStep.Field("spec"),
    PathStep.Field("containers"), PathStep.Index(1), PathStep.Field("image"))
ManagedFields.owners(entries, image, deployment)          // [Owner(kubectl-edit, FIELD)]
ManagedFields.listKeys(entries, image.take(4), deployment) // [name]
entries[0].fields?.members()?.map { FieldSet.format(it) } // .spec.template.spec.containers[name="web"].image, ...
```

- A path is built from the object as the app shows it: fields, and lists by position. `owners` maps a position to
  the item the sets name, by its key fields (`k:`), its value (`v:`) or its position (`i:`), read from the object
  passed in. Pass the object the entries came from, or the edited copy (a moved item is still found by its key).
- `Owner.coverage` says how: `FIELD`, the field itself (a value, or an item or a map created as a whole with `.`);
  `ENCLOSING`, a field above the path held as a member with nothing below it, which no other entry owns parts of;
  `PART`, fields below the path, for example the keys of `labels` when the path is `labels`.
- `ENCLOSING` is as much as the reader knows without the schema. The server writes an atomic value (a list such as
  `args`, a `LabelSelector`) and a map or a struct set empty (`resources: {}` and `securityContext: {}` in nearly
  every Deployment made with `kubectl create`, `data: {}` of an empty ConfigMap) the same way: `f:resources: {}`.
  `owners` leaves such an entry out as soon as another entry owns something below that field (`kubectl set resources`
  owning `resources.limits.cpu`), since an atomic value has no owners of its parts. When nobody else does, the entry
  stays `ENCLOSING`: it holds the enclosing value as a member, and whether that value is atomic is the schema's to say
  (`x-kubernetes-list-type`, `x-kubernetes-map-type` in the OpenAPI document). `FieldSet.coverage` answers for one set
  alone and does not weigh the others.
- `listKeys` names the key fields of a list as the sets show them (`[name]` for containers,
  `[containerPort, protocol]` for ports), for a diff that matches items by key. Null means unknown: treat the list as
  atomic and compare it whole. Without the schema the reader cannot know a keyed list nobody wrote an item of yet.
- `FieldSet.format` writes a path in the notation of server-side apply's conflicts
  (`.spec.template.spec.containers[name="web"].image`). It matches the server's text for fields and for keys and
  values that are strings, numbers or booleans in the server's spelling; a key holding an object or a list, or a
  number spelled differently, may differ, so compare such paths as elements.
- It never throws. A set of another `fieldsType`, a malformed one (an unknown prefix, JSON in `k:` or `v:` that does
  not parse, a member value that is no object), one deeper than `ManagedFields.MAX_DEPTH` (64), with an element
  longer than `MAX_ELEMENT_CHARS` (8 Ki characters), or past the object's `MAX_NODES` (100,000) is `fields = null`
  with `fieldsUnreadable`; such an entry is never an owner, so check the flag before telling the user nobody else owns
  a field. A set is read whole or not at all.
- An object the JSON limits cut (`KubeObject.truncated`) reads no set at all: every entry is unreadable, a
  `managedFields` that is no array is one unreadable entry, and a cut object without `managedFields` answers one
  unreadable entry too, because the cut may have taken the entries or the items their keys name.

A manager name is untrusted text, like every string from the cluster. A write without `fieldManager` is recorded
under the `User-Agent` up to its first `/` (observed on Kubernetes 1.37), `kube-kmp` by default;
`KubeClientConfig.defaultFieldManager` names the create, update and patch calls of a client that set none.

### Saving an edit

An editor reads an object, lets the user change it, and writes it back. There are two ways to write it, and the
library does not choose between them. `WriteContract.anEditOfSomeoneElsesObjectConflictsKeepsWhatItDroppedAndSharesWhatItSent`
and `aSharedFieldSurvivesItsFirstOwnerLettingGo` show both, on the fake and on a real cluster.

**Apply the edited object** (`serverSideApply`, with `dryRun` first for the preview). Three rules of server-side
apply decide what the save does:

1. A key the edit removed stays, unless this manager applied it before. An apply removes only its own manager's
   fields; leaving out a field of somebody else removes nothing, and the apply succeeds without a word. (Probed.)
2. A changed value of a field somebody else wrote is a conflict, whatever that owner wrote with. An object made
   with `kubectl create` belongs to `kubectl-create` field by field, so every edit of it conflicts: for objects the
   app did not create, `force` is the ordinary path, and the conflict list is the confirmation dialog. (Probed.)
3. The applier comes to own every field it sent, the unchanged ones as co-owner. After one save of the whole
   object the app co-owns all of it, and a GitOps owner that later drops a field from its manifest no longer
   removes it, because the app still holds it. (This follows from the upstream rules of server-side apply and the
   contract test shows it with two apply managers; it was not probed with a GitOps controller.)

A `metadata.resourceVersion` left in the configuration also refuses the apply when the object changed in between.

**Update the edited object** (`update`, with the `metadata.resourceVersion` it was read with). The object becomes
exactly what was sent, so a removed key is removed. There are no field manager conflicts: the resource version
alone protects the changes of others, and a stale one is `isStaleConflict` (read again, edit again). The manager
takes only the fields it changed, so the owners of the rest keep them, and a GitOps owner goes on removing what it
drops. In turn nothing warns the user that a field belongs to a controller that will put its value back.

Sending only the fields the user changed as the apply configuration avoids rule 3, and keeps rule 1: such an apply
cannot remove a field either.

**One way to split it**, the one pock8s's editor uses (its design M4-1), offered as an example and not built into
the library:

- Edit an existing object with `update`, sending the edited object with the `metadata.resourceVersion` and the
  `metadata.uid` it was read with. A stale version is `isStaleConflict`; a uid of another object (the object was
  deleted and made again under the same name) is a 409 Conflict as well, `Precondition failed: UID in precondition`.
  Both fail on the dry run already, so the preview cannot go stale unnoticed, and a dry run stores nothing. Show the
  owners of the changed fields from `ManagedFields` ("Who owns this field") next to the diff, because the update will
  not conflict with them.
- Apply a manifest with server-side apply (`Patch.Apply` or `serverSideApply`), with the `metadata.resourceVersion`
  of the dry run in the configuration when the object existed then: a change in between is a stale 409 instead of a
  silent merge. A field manager conflict lists the fields and their owners for the confirmation of `force`.
- One field manager name for every write of the app.
- `collectWarnings` around the dry run shows what `fieldValidation=Warn`, a deprecated version or an admission
  policy warns about before the user confirms ("Warnings").

What leaves is what was given: an update sends the edited tree as compact JSON (`KubeObject.raw`), `Patch.Apply`
sends its text byte for byte, and `Patch.Apply.of` sends the tree without `managedFields`; the `OutgoingWrite` the
check sees holds the same bytes and query (`EditWireTest`).

### Standard actions

The actions of an admin app are these calls. `LiveApplyTest.theStandardActionsMapOntoTheVerbs` holds them against
a real cluster, as far as this goes:

- For real, on a Deployment: scale, rollout restart, pause and resume, rollout undo, and delete after a dry run of
  the same delete. For real: trigger a CronJob.
- As a dry run only: cordon and uncordon, because a node is not the test's to change.
- Not run: rollout undo of a StatefulSet or DaemonSet from its ControllerRevisions, and the actions on custom
  resources. The other live tests cover delete collection, grace periods, preconditions and propagation policies.

| Action | Call |
| --- | --- |
| Scale | `patch(ref.subresource("scale"), Patch.Merge("""{"spec":{"replicas":3}}"""))`; `get` of the same reference reads the current `Scale` |
| Rollout restart | `patch(ref, Patch.StrategicMerge(...))` setting the pod template annotation `kubectl.kubernetes.io/restartedAt` to the current time. For custom resources `Patch.Merge` with the same body |
| Rollout undo | `list` the ReplicaSets of the Deployment, take `spec.template` of the one with the wanted `deployment.kubernetes.io/revision`, remove its `pod-template-hash` label, and `patch(ref, Patch.Json("""[{"op":"replace","path":"/spec/template","value":...}]"""))`. StatefulSets and DaemonSets keep their history in ControllerRevisions, whose `data` is the patch to send |
| Pause, resume | `patch(ref, Patch.Merge("""{"spec":{"paused":true}}"""))`, and `null` to resume |
| Cordon, uncordon | `patch(node, Patch.StrategicMerge("""{"spec":{"unschedulable":true}}"""))`, and `null` to uncordon |
| Delete | `delete(ref, DeleteOptions(propagationPolicy = PropagationPolicy.BACKGROUND, gracePeriodSeconds, preconditions))`. Always pass a policy: without one a Job leaves its pods behind. `Preconditions(uid)` keeps a recreated object safe. With `dryRun` for the preview; `deleteCollection` for a selection. The answer does not say that the object is gone: see "Delete" above |
| Trigger a CronJob | `get` the CronJob, then `create` a Job in its namespace from `spec.jobTemplate` (its labels, annotations and `spec`), with the annotation `cronjob.kubernetes.io/instantiate: manual` and an owner reference to the CronJob |
| Apply an edit | `serverSideApply` with `dryRun`, compare, then without; on a conflict show `fieldManagerConflicts` and offer `force`. Or `update` with the resource version. The two differ in what they do to the fields of others: see "Saving an edit" |

Each of them takes `dryRun = true` in its options for a preview. Suspend and resume of a CronJob, or of a Flux or
Argo CD object, are merge patches of the same shape as pause.

Reading a workload through the proxy of a Service ([decision 0007](../decisions/0007-service-proxy-read.md)):

```kotlin
class ServiceProxyGet private constructor(...) { // namespace, service, port, scheme, servicePath, query, accept, maxBodyBytes, timeout, path
    companion object {
        const val DEFAULT_MAX_BODY_BYTES: Long = 4L * 1024 * 1024
        const val MAX_TIMEOUT_SECONDS: Long = 300                  // for Java; MAX_TIMEOUT is the same as a Duration
        val MAX_TIMEOUT: Duration                                  // 5 minutes
        fun of(
            namespace: String,
            service: String,
            path: String = "/",                                // as the workload sees it, starting with /
            query: List<Pair<String, String>> = emptyList(),   // encoded by the library
            port: String? = null,                              // a port name or number of the Service
            scheme: String? = null,                            // "http" or "https"
            accept: String = "*/*",
            maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,       // per call; at most the client's body limit
            timeout: Duration? = null,                         // at most MAX_TIMEOUT (5 min); else the client's
        ): ServiceProxyGet
    }
}
enum class ServiceProxyFailure { SERVICE_NOT_FOUND, PORT_NOT_FOUND, NO_ENDPOINTS, UNREACHABLE }
val KubeException.Api.serviceProxyFailure: ServiceProxyFailure?

val answer = client.serviceProxyGet(
    ServiceProxyGet.of("monitoring", "prometheus", "/api/v1/query", listOf("query" to "up"), port = "web"),
)
```

- `GET /api/v1/namespaces/<ns>/services/[scheme:]<service>[:port]/proxy/<path>`, nothing else: no other verb, no pod or
  node proxy, no headers but `Accept`. The API server authenticates the call, takes the credentials off and forwards the
  GET to one ready endpoint of the Service.
- RBAC: `get` on `services/proxy` in the namespace. The `view` role has none. The permission reaches every path of
  every Service of the namespace, from where the API server sits in the network.
- The path is split at `/`; no segment may be empty, `.` or `..`, or contain `%`, `\` or a control character; each is
  encoded, so `?`, `#` and `;` stay in their segment. A trailing `/` is kept; `/` alone becomes `.../proxy/`.
- The answer is the workload's, untrusted: a 2xx `RawResponse`, or `KubeException.Api` with the workload's code. A body
  above `maxBodyBytes` fails with `ResponseTooLarge`. The default of 4 MiB holds about 140,000 points of a Prometheus
  `query_range` (about 30 bytes of JSON each): ten series at Prometheus's limit of 11,000 points, or ninety over a day
  at a 1-minute step. A larger query passes its own `maxBodyBytes`, up to the client's limit (32 MiB by default). A redirect is refused. Only an attempt the engine proves never
  left (a failed connect) is tried again. A 401 is final and never renews the credentials, even one that reads as the
  API server's refusal: the workload can send that too. The next ordinary call renews them.
- With a scheme and no port the target is `scheme:name:` (the API server reads `scheme:name` as Service `scheme`, port
  `name`).
- `serviceProxyFailure` reads the API server's failures: `SERVICE_NOT_FOUND` (404; only when a port number is given,
  since only then does the API server read the Service), `PORT_NOT_FOUND` (503, a port number the Service lacks),
  `NO_ENDPOINTS` (503: no ready endpoint, a port name no endpoint has, no port given for a Service whose ports have
  names, or a missing Service without port number), `UNREACHABLE` (the endpoint refused or did not answer). Measured
  on k3s 1.37. The workload can send the same text: show it as the likely cause, and read the Service to tell a missing
  one from one without endpoints.
- Name the port. Without one the API server asks for the Service's unnamed port, which only a Service with one
  unnamed port has.
- `RawGet` and `get` keep refusing `proxy`; on the OkHttp engines only a request of this call carries the mark that
  lets a Service proxy GET leave.

## Using FakeKubeClient in consumer tests

Add `testImplementation(project(":kube-kmp-testing"))`, or the published artifact. `FakeKubeClient` implements
`KubeClient`, so code under test takes a `KubeClient` and never knows the difference.

```kotlin
private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

@Test
fun showsPodsAndReactsToChanges() = runTest {
    val client = FakeKubeClient()
    client.put(pods.resource, KubeObject.parse(podJson("a")), KubeObject.parse(podJson("b"))) // seed

    val snapshots = mutableListOf<InformerSnapshot<KubeObject>>()
    val job = launch { client.informer(pods.inNamespace("shop")).snapshots.collect { snapshots += it } }

    val watch = client.awaitWatch() // the informer listed, then opened a watch
    runCurrent()
    assertEquals(listOf("a", "b"), snapshots.last().items.map { it.name })

    val created = client.writer().create(pods.inNamespace("shop"), KubeObject.parse(podJson("c")))
    watch.send(WatchEvent.Added(created)) // writes do not emit events by themselves
    runCurrent()

    watch.sendError(KubeStatus(code = 410, reason = "Expired")) // informer relists
    client.awaitWatch()
    assertEquals(2, client.calls.count { it.verb == Verb.LIST })
    job.cancel()
}

@Test
fun showsAnErrorWhenTheServerIsUnreachable() = runTest {
    val client = FakeKubeClient()
    client.failNext(Verb.LIST, KubeException.Transport(TransportFailure.Unreachable)) // consumed by the next list
    // ... drive the code under test and assert on its error state
}
```

`podJson(name)` stands for any helper that returns a Pod manifest as JSON text.

The KDoc of `FakeKubeClient` lists, in one place, every known difference between the fake and an API server. Read
it before trusting a green test for a behaviour that depends on the server.

What the fake models:
- Objects per resource, a global resource version counter, uids, `AlreadyExists`, and `Conflict` on a stale
  `resourceVersion`. A write that changes nothing keeps the resource version. `metadata.generation` counts the
  changes of `spec`.
- Dry run on every write: the answer of the real call, nothing stored, the version counter untouched.
- Field managers:
  - every write records its owner and writes `metadata.managedFields` in the server's form, without times;
  - a server-side apply creates a missing object, updates and removes the fields its manager applied before, shares
    fields it leaves at their value, and fails with the server's 409 and `FieldManagerConflict` causes when it
    changes a field of another manager, unless it forces;
  - create, update and the other patches take the fields they change, under `WriteOptions.fieldManager` or
    `FakeKubeClient.DEFAULT_FIELD_MANAGER`;
  - an object seeded with `put` keeps the owners its `managedFields` name, so a manifest copied from a cluster
    conflicts with its real managers;
  - there is no schema: ownership is per leaf field and a list is one leaf, where the server tracks the items of
    keyed lists. An empty map stays in the object, where the server would drop it;
  - an apply configuration of another version or kind than its target is the server's 400.
- Subresources: `scale` reads and writes a `Scale` over `spec.replicas` and `status.replicas` and refuses negative
  replicas; a write to `status` changes only `status`, and a write to the object itself never changes or owns
  `status`.
- Validation only where the test asks for it: `setValidator(resource) { obj -> causes }` fails create, update,
  patch and apply with the server's 422, dry run included. A create without a name is always invalid.
- `FakeWriteErrors` builds the server's write errors for `failNext`: `fieldManagerConflict`, `invalid`, `modified`,
  `applySchemaError`.
- Delete, in the shapes of a 1.37 server:
  - preconditions fail with a 409;
  - an object with finalizers answers `DeleteResult.Object` with a deletion timestamp and stays until a write
    removes its last finalizer;
  - a pod answers with the object and its grace period. A pod without `spec.nodeName`, which is what most tests
    seed, has a grace period of 0 and is gone with the delete, as on a server. A pod with a node stays,
    terminating, until it is deleted again with `gracePeriodSeconds = 0`: there is no kubelet;
  - a namespace the test stored answers with the terminating Namespace. It stays while the store holds objects in
    it and goes with the last of them; an empty one is gone at once. There is no namespace controller, so the test
    deletes the contents. Meanwhile creates in it fail with the server's 403;
  - services and service accounts answer with the object and are gone; `setDeleteAnswersWithObject(resource, true)`
    makes another resource answer so;
  - a foreground or orphan policy answers with the object and the policy's finalizer; nothing is done to
    dependents;
  - everything else answers `DeleteResult.Deleted`;
  - `deleteCollection` deletes every match and answers `DeleteCollectionResult.Objects`.
- `calls` and `Patch` do not print bodies: `FakeCall.toString` and `Patch.toString` name the length only.
- `list` honours scope, `limit`, `continue` and equality label selectors (`a=b,c!=d`). Other selector forms and
  field selectors are ignored.
- `listTable` returns a table set with `setTable`, or else a synthesized Name/Age table (`serverRendered = false`).
- Merge and strategic-merge patches are applied as JSON merge patches, so a strategic merge replaces lists. JSON
  patches follow RFC 6902. An apply configuration must be JSON.
- Scripted failures and recording:
  - `failNext(verb, error)` is consumed in order;
  - `warnings(verb, texts)` makes every answer of the verb carry the texts as `Warning` headers (code 299, agent
    `-`), through the client's own parser and limits: a `collectWarnings` gets them once per answer, a `throttleNext`
    429 included, and the fake's own errors carry them on `KubeException.Api.warnings`. A `failNext` failure is
    answered as scripted, without warnings;
  - `calls` records verb, path and options, and for writes the body and content type the real client sends;
  - `setRaw(path, response)` answers `getRaw`.
- Watches are cold flows the test drives:
  - `awaitWatch()` / `awaitTableWatch()` return the next one opened; a `WatchOpenListener` in the watch's context
    is called when it opens, unless `failNext` failed it; the informer heeds it after `InformerMachine.WATCH_SETTLE`;
  - `send`, `sendError(status)`, `fail(error)` and `close()` control it;
  - `options` shows the resource version it was opened with.
- Logs:
  - every `logs` call opens a `FakeLogStream`; `awaitLogStream { it.pod == ref }` returns it, `openedLogStreams` lists
    all, and `pod` and `options` show what the call asked for;
  - `send(line)` or `send(text)`, `close()` (the container stopped) and `fail(error)` (a broken connection) drive it;
  - `setLogs(pod, lines, container, previous)` scripts canned lines and `failLogs(pod, error, container, previous)`
    an error; a script for a container wins over one for any container (`container = null`), and a new script for
    the same key replaces the old one;
  - `FakeLogErrors` builds the server's errors with its own messages (`containerNotStarted`, `noPreviousContainer`,
    `containerNameRequired`, `unknownContainer`, `podNotFound`, and the kubelet's `logNotRetrievable`), so
    `logUnavailableReason` works on them; `failLogs` with `logNotRetrievable` is the answer the kubelet gives, and
    `fail(logNotRetrievable())` on a stream ends it after its lines;
  - `FakeCall.path` of a log call carries `timestamps=true`, as the client sends it;
  - canned lines honour `tailLines`, `sinceTime` and `timestamps`; without follow the stream ends after them, with
    follow, or without a script, it stays open until the test ends it.
- Exec:
  - every `exec` opens a `FakeExecProcess` and runs the library's real session over it; `awaitExec { ... }` returns
    the next one, `openedExecs` lists all, and `pod`, `options` and `protocol` show what the call asked for;
  - the test plays the command: `readStdin()` / `readStdinText()` (null or the end once the input is closed),
    `awaitResize()`, `writeStdout`, `writeStderr`, then `exit(code)`, `fail(error)` (a status on the error channel)
    or `disconnect()` (a lost connection);
  - `execProtocol` (default `V5`) is the server's protocol; a call that offers none the server speaks fails with
    `PROTOCOL_NOT_SUPPORTED`;
  - `failExec(pod, error, container)` refuses the upgrade, as `failNext(Verb.EXEC, error)` does once;
    `FakeExecErrors` builds the server's errors with its own wording, so `execFailureReason` works on them.
- Port-forward:
  - every `portForward` opens a `FakePortForward`, the application in the pod, and runs the library's real
    connection over it; `awaitPortForward { ... }` returns the next one, `openedPortForwards` lists all;
  - the test plays the application: `read()` / `readUntil(text)` (null once the connection is closed), `write`,
    then `close()` (the application closes its side), `refuse()` (nothing listens: the kubelet's text on the error
    channel, `PORT_NOT_LISTENING`), `fail(message)` or `disconnect()`;
  - `failPortForward(pod, error, port)` refuses the upgrade, as `failNext(Verb.PORT_FORWARD, error)` does once;
    `FakePortForwardErrors` builds the server's errors with its own wording, so `portForwardFailureReason` works on
    them;
  - `forwardLocalPort` runs against the fake as against a server, with real loopback sockets on the JVM.
- After `close()` every call throws `KubeClientClosedException` with `maybeSent` false, as the client does.

Use `runTest`, `runCurrent()` and `testScheduler.advanceTimeBy(...)` to drive informer backoff on virtual time.
Inject a seeded `Random`, and use `Backoff(jitter = 0.0)` when the test needs exact delays.

## Spec drift (pock8s spec, library section; not edited)

- Module names are `kube-kmp-*`, not `kube-*`.
- `kube-kmp-stream` depends on `kube-kmp-transport`.
- The informer and its store live in `kube-kmp-client` (`KeyedStore`, `InformerMachine`, `Informer`), not in core.
- Transport is the `EngineFactory` / `EnginePool` / `ClusterConnection` / `CredentialSource` contract, not a
  `Transport` port with `DirectTransport`.
- Credentials go through `CredentialSource` with exactly one `onUnauthorized` call and one retry per request.
- There is one URL parser (`WebUrl`) and one origin type (`ServerOrigin`) in core. `ServerEndpoint` is built
  from them.
- Live lists are Table watches with `includeObject=Object`, slimmed on receipt. When the server sends a plain
  list, a Name/Age table is synthesized.
- An in-stream `ERROR` fails the watch flow; the informer relists on 410.
- Pins are SHA-256 hashes of CA SPKIs. Several are allowed, for rotation. They are computed by
  `kube-kmp-crypto`'s `Spki`, never in transport.
- The JSON depth limit is 256, the same as the YAML adapter. The other limits are in `KubeLimits`.
- The discovery cache uses ETag plus refresh-on-miss, and records failed and stale groups.
- Logs are part of `kube-kmp-client` (`KubeClient.logs`), not of the stream module: they are plain HTTP streaming.
- Still missing, and should be noted in the spec:
  - access reviews (`SelfSubjectAccessReview` / `SelfSubjectRulesReview`);
  - OpenAPI by hash (only the `getRaw` escape hatch so far).
- New, and worth adding to the spec: `kube-kmp-testing`'s `FakeKubeClient`, and `@InternalKubeKmpApi`.
