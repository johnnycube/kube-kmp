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
- There is no HTTP engine yet. Everything listed here is contract or pure logic, tested with hand-written fakes and
  with `kotlinx-coroutines-test` virtual time.
- `KtorKubeClient`, the engine factories and the WebSocket session belong to the next phase.

## Module layout

| Module | Depends on | Contents |
| --- | --- | --- |
| `kube-kmp-core` | serialization | `KubeObject`, `ResourcePaths` and its scope types, `KubeException`, `KubeStatus`, watch and Table parsing, `KubeLimits` / `JsonLimits`, `ServerOrigin` / `WebUrl` (from the auth/config branch), `@InternalKubeKmpApi` |
| `kube-kmp-transport` | core, coroutines | `CredentialSource` and the 401 contract, `ServerEndpoint`, `TlsTrust` / `ClientIdentity` / `TlsConfig`, `CaPinning`, timeouts, retry, limits, `EngineFactory` / `EnginePool`, header redaction. No crypto, no Ktor |
| `kube-kmp-client` | core, transport (api) | `KubeClient`, per-verb options, request building and response decoding, discovery and its cache, informer |
| `kube-kmp-stream` | core, transport (api) | Channel protocol negotiation and codec for exec, attach and port-forward |
| `kube-kmp-testing` | client | `FakeKubeClient` for consumers' tests |

Plumbing marked `@InternalKubeKmpApi` includes the JSON helpers, `KubeRequests` / `KubeResponses`,
`WatchLineFramer`, `KubeJson` and `KubeMediaTypes`.
- The root build opts core, transport, client, stream and testing into it.
- `kube-kmp-config` has its own private JSON helpers now and is no longer in that set.
- Consumers outside this build must opt in explicitly.

## Resulting public API (signatures)

### Client

```kotlin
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
    suspend fun create(target: CollectionRef, obj: KubeObject, options: CreateOptions = CreateOptions()): KubeObject
    suspend fun update(target: ObjectRef, obj: KubeObject, options: UpdateOptions = UpdateOptions()): KubeObject
    suspend fun patch(target: ObjectRef, patch: Patch, options: PatchOptions = PatchOptions()): KubeObject
    suspend fun delete(target: ObjectRef, options: DeleteOptions = DeleteOptions()): DeleteResult // Deleted | Pending
    suspend fun deleteCollection(target: CollectionRef, list: ListOptions = ListOptions(limit = null), options: DeleteOptions = DeleteOptions())
    suspend fun getRaw(request: RawGet): RawResponse
    override fun close()
}
suspend fun KubeClient.listAll(target: CollectionRef, options: ListOptions = ListOptions(), maxRestarts: Int = 2): KubeList
```

Per-verb options:
- `ListOptions`:
  - the default `limit` is 500;
  - `resourceVersionMatch`;
  - `nextPage(continueToken)`.
- `WatchOptions`:
  - the `sendInitialEvents` rules are validated;
  - bookmarks are on by default;
  - `initialEvents()`.
- `GetOptions`.
- `CreateOptions`, `UpdateOptions` and `PatchOptions` each carry `WriteOptions(dryRun, fieldManager, fieldValidation)`.
- `DeleteOptions(preconditions, gracePeriodSeconds, propagationPolicy, dryRun)`, sent as the request body.
- `TableOptions(includeObject)`.

### Core

```kotlin
// Paths: every segment validated and encoded, scope fixed when the reference is built
data class ResourceRef(resource: GroupVersionResource, namespaced: Boolean) {
    fun inNamespace(namespace: String): CollectionRef
    fun allNamespaces(): CollectionRef
    fun clusterWide(): CollectionRef
    fun obj(name: String, namespace: String? = null): ObjectRef
    fun of(obj: KubeObject): ObjectRef
}
data class ObjectRef(...) { fun subresource(subresource: String): ObjectRef }
sealed interface Scope { Cluster; AllNamespaces; Namespace(name) }
class InvalidPathException(component: PathComponent, reason: String)

// Errors
sealed class KubeException {
    Api(status: KubeStatus, retryAfterHeaderSeconds)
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
data class TableWatchEvent(columns: List<TableColumn>, event: WatchEvent<TableRow>, serverRendered: Boolean = true)
class TableWatchDecoder(slim: Boolean = true, limits: JsonLimits = JsonLimits(), initialColumns: List<TableColumn> = emptyList()) {
    fun decode(line: String): List<TableWatchEvent>
}
object KubeLimits { MAX_BODY_BYTES = 32 MiB; MAX_WATCH_LINE_BYTES = 8 MiB; MAX_WEBSOCKET_FRAME_BYTES = 4 MiB
    MAX_JSON_DEPTH = 256; MAX_JSON_ELEMENTS = 2_000_000; DEFAULT_PAGE_LIMIT = 500 }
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
data class TlsConfig(trust: TlsTrust = SystemRoots, serverName: String? = null, clientIdentity: ClientIdentity? = null)
object CaPinning { fun check(trust: TlsTrust.Pinned, presentedCaSpkiSha256: List<Sha256Fingerprint>): KubeException.Transport? }

data class Timeouts(connect = 10s, read = 30s, request = 60s, watchIdle = 3min)
data class Backoff(initial = 1s, max = 30s, multiplier = 2.0, jitter = 0.2)
data class RetryPolicy(...) { fun decide(attempt: Int, method: HttpMethod, failure: KubeException, random: Random): RetryDecision }
data class TransportLimits(...)
data class TransportConfig(timeouts, retry, limits, userAgent, gzip = true)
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
data class InformerSnapshot<T>(items, state, resourceVersion, columns, hasSynced, isStale)
sealed interface InformerState { Loading; Synced; Reconnecting(attempt, cause); Forbidden; NotFound; Unauthenticated }
```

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
```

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
`CredentialSource` adapter (next phase) is a thin mapping per cluster. It holds the cluster's `OidcSessionManager`,
the `ServerAllowList` and the cluster's pinned `ServerOrigin`.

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

Known gap: `Credentials.LoginRequired.reason` and `KubeException.Unauthenticated.detail` are user text, not a
typed reason.
- The app owns the `OidcSessionManager` and can ask it directly, for example to decide on a silent
  re-authorization for `MISSING_ID_TOKEN` or `NEEDS_REAUTHENTICATION`.
- If a typed reason must cross the client boundary, add an optional `code: String?` to both types. Do not parse
  the text.

## Guidance for whoever writes the Ktor implementation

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
   - Wrap the HTTP call in `CredentialExecutor.execute`:
     - a 401 returns `AttemptOutcome.Unauthorized(KubeException.Api.fromResponse(401, body))`;
     - write `Authorization: Bearer ${token.reveal()}` only inside the attempt.
   - Wrap that in a retry loop driven by `RetryPolicy.decide`:
     - transient failures are retried for GET and HEAD only;
     - nothing is retried when `spec.streaming` is set.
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
   - No request timeout.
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
    - Set `maxFrameSize = limits.maxWebSocketFrameBytes`.
11. **Tests.** Add MockEngine contract tests in `kube-kmp-testing` that run the same scenarios against
    `FakeKubeClient` and the Ktor client, so the fake stays faithful.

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

    val created = client.create(pods.inNamespace("shop"), KubeObject.parse(podJson("c")))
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

What the fake models:
- Objects per resource, a global resource version counter, uids, `AlreadyExists`, and `Conflict` on a stale
  `resourceVersion`.
- Delete preconditions, and finalizers: `delete` returns `DeleteResult.Pending` with a deletion timestamp set.
- `list` honours scope, `limit`, `continue` and equality label selectors (`a=b,c!=d`). Other selector forms and
  field selectors are ignored.
- `listTable` returns a table set with `setTable`, or else a synthesized Name/Age table (`serverRendered = false`).
- Merge, strategic-merge and apply patches are applied as JSON merge patches. A JSON patch throws
  `UnsupportedOperationException`.
- Scripted failures and recording:
  - `failNext(verb, error)` is consumed in order;
  - `calls` records verb, path and options;
  - `setRaw(path, response)` answers `getRaw`.
- Watches are cold flows the test drives:
  - `awaitWatch()` / `awaitTableWatch()` return the next one opened;
  - `send`, `sendError(status)`, `fail(error)` and `close()` control it;
  - `options` shows the resource version it was opened with.
- After `close()` every call throws `IllegalStateException`.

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
- Still missing, and should be noted in the spec:
  - logs streaming;
  - access reviews (`SelfSubjectAccessReview` / `SelfSubjectRulesReview`);
  - OpenAPI by hash (only the `getRaw` escape hatch so far).
- New, and worth adding to the spec: `kube-kmp-testing`'s `FakeKubeClient`, and `@InternalKubeKmpApi`.
