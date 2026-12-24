<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# kube-kmp, unreleased

The public classes are no data classes any more, so that 1.x can add properties without a break
([decision 0004](../decisions/0004-api-that-can-grow.md)). The libraries are compiled for Kotlin 2.3 and Java 17.

## New

- **`KubeClient.serviceProxyGet(ServiceProxyGet)`: a GET through the API server's proxy of a Service**, for example to read
  a Prometheus in the cluster ([decision 0007](../decisions/0007-service-proxy-read.md)). GET only, to a Service only; the
  namespace, Service, port (name or number) and scheme are validated, the path is validated and encoded segment by segment
  (no `..`, no empty segment, no `%`), the query is encoded by the library. The answer is a `RawResponse`, bounded by
  `maxBodyBytes` (4 MiB by default, at most the client's body limit), with its own `timeout` if set (at most 5 minutes).
  Only an attempt whose connect failed is tried again; an error answer, a timeout or a lost connection is final; a
  redirect is refused; a 401 is final and never renews the credentials. `KubeException.Api.serviceProxyFailure` tells the API server's failures apart: `SERVICE_NOT_FOUND`,
  `PORT_NOT_FOUND`, `NO_ENDPOINTS`, `UNREACHABLE`. Needs `get` on `services/proxy`. `RawGet` and `get` still refuse every
  `proxy` segment. `FakeKubeClient` answers it with `setServiceProxy`; `Verb.SERVICE_PROXY_GET` is new.
- **Breaking for a class that implements `KubeClient` itself**: it has to implement the new abstract member
  `serviceProxyGet`, and opt in, see below. **Breaking for an exhaustive `when` over `Verb`** of kube-kmp-testing: `SERVICE_PROXY_GET` is a new
  entry.
- The run-time fence of the OkHttp engines lets a request with the new Service proxy mark leave only as a GET through a
  Service's proxy (`SendGates.serviceProxyMark`, `@InternalKubeKmpApi`).
- **A body limit per call for lists and raw reads**: `ListOptions(maxBodyBytes = ...)` bounds one page of `list` and
  `listTable` (and `listAll`, page by page), `RawGet.of(..., maxBodyBytes = ...)` a raw GET. Null, the default, keeps the
  client's limit; the smaller of the two applies, and a larger body fails with `ResponseTooLarge` before it is read
  whole. A delete of a collection does not use it. `FakeKubeClient` holds it, measuring a page as the JSON it would send
  ([decision 0008](../decisions/0008-api-before-the-freeze.md)).
- `ServiceProxyGet.MAX_TIMEOUT_SECONDS` (300), a constant Java can read; `MAX_TIMEOUT` stays for Kotlin. Java saw only
  `getMAX_TIMEOUT-UwyO8pc()`, a mangled name. The 4 MiB default of `ServiceProxyGet.maxBodyBytes` stays, set per call;
  its KDoc says why.
- **`KubeClient` is implemented by kube-kmp only**: `@SubclassOptInRequired(KubeClientImplementation::class)`. A class
  outside the library that implements it, delegating wrappers included, does not compile without
  `@OptIn(KubeClientImplementation::class)`; calling a client needs no opt-in. New members can then come in 1.x releases
  without a major version. `FakeKubeClient` is the test double to use; a wrapper that changes some answers delegates
  with `by` and opts in. Such a wrapper compiled against an older release lacks a member added later until it is
  compiled again; the library's own code does not call a new member on a client it was given unless the caller asks for
  new API.
- **The handles `KubeWriter`, `ExecSession`, `PortForwardConnection` and `LocalPortForward` are implemented by kube-kmp
  only** too: `@SubclassOptInRequired(KubeHandleImplementation::class)`, a marker in kube-kmp-core. Using them needs no
  opt-in of its own (a writer still needs `KubeWriteApi`); `FakeKubeClient` hands out real ones for tests. The opt-in to
  `KubeWriteApi` does not cover implementing a writer.

- **A token that no header can carry is never sent**: one that is empty or has a character outside visible ASCII, a line
  break at its end for example, fails the call with `CREDENTIALS_UNAVAILABLE` and `CredentialProblem.MALFORMED_TOKEN`. OkHttp
  put such a token into the message of its exception.
- **Failures say what is wrong as a value**: `TransportFailure.Tls` has a `reason` (`TlsProblem`: the host name, the dates, the
  issuer), and `KubeException.Unauthenticated`, `Credentials.LoginRequired` and `Credentials.Unavailable` a `problem`
  (`CredentialProblem`).
- **An informer whose answer is past a limit waits in a state of its own**, `InformerState.OverLimit`: it keeps its data and lists
  again after `parkedRetry`, a minute, instead of asking for the same answer for ever. **Breaking for an exhaustive `when` over
  `InformerState`.** `KubeException.Decode.overLimit` tells such an answer from one that is no JSON.
- **A connection that breaks after the TLS handshake is `ConnectionLost`**, not `Tls`, so a read is tried again.
- **A watch or a followed log on a connection that died without a word ends**: `Timeouts.http2Ping`, 30 seconds unless set, zero
  for none, sends HTTP/2 pings and fails the connection whose answer does not come. The JVM engine only. It does not cover a
  new connection whose TLS handshake stalls: a followed log still waits there.
- Open streams no longer share the 64 threads of `Dispatchers.IO` with every other call, a WebSocket is never compressed,
  and a pin may name a serving certificate that the trust itself holds.
- `group`, `version` and `plural` on `ResourceRef`, `CollectionRef` and `ObjectRef`.

- **An exec or a port-forward that fell behind ends its connection at once.** Past `maxStreamBacklogBytes` (or
  `maxBufferedBytes`) the session failed, but the engine went on taking in what the server sent for as long as the block ran.
  Each unread frame now counts 64 bytes more than its data, so that tiny frames are bounded too.
- The engine of plain http clusters refuses a WebSocket frame over `maxWebSocketFrameBytes` by its header, before it takes
  memory for it, also when the frame comes together with the answer to the upgrade.
- **No Ktor exception with the request in it leaves the client.** A request that could not be built fails with
  `TransportFailure.Protocol` and a fixed message; one on a closed engine with `KubeClientClosedException`; a request that the
  engine cancelled by itself with `ConnectionLost`, not as a cancellation of the caller.
- An error answer whose body does not end is given up after the read timeout; the failure still has the code.
- **An informer tells more ends apart.** `InformerState.Polling`: the resource can be listed but not watched (405), and the
  informer lists it every `parkedRetry`. `KubeException.Api.isMethodNotAllowed` is new. **Breaking for an exhaustive `when` over
  `InformerState`.** Without credentials for the moment it reconnects instead of ending, but it ends for a
  `CredentialProblem` that a person has to solve, such as a malformed token or a CA that is not verified. Closing the client
  completes the snapshots, at once also between two tries. A page after the first one is tried again before the list
  starts over. A watch that a server ends within a second is opened again after the backoff, no longer in a loop.
- The discovery cache reads at most 1,000 group versions, drops the documents of APIs that are gone, and shares one failure
  among the callers that wait for one load.
- The headers of a workload's answer (`serviceProxyGet`) are no warnings of the API server, and the request log names only a few
  harmless ones.

- **Every stop of `OidcCredentialSource` names its `CredentialProblem`**: no session, session expired, ID token rejected, login
  to be confirmed again, server not confirmed, CA changed, provider unreachable. An app need not read the text.
- **A session does not stop working after a slow failure or a clock change.** The cooldown after a failed refresh counts from
  its end, so callers that waited for it share it; a clock set back neither stretches it nor makes an old token look fresh.
  Lifetimes at the ends of a `Long` no longer wrap to 24 hours.
- **Only a cancelled caller sees a `CancellationException` from a session.** A cancelled registry throws
  `IllegalStateException`, and a cancellation that the token endpoint or a store threw by itself is a failure like any other.
- **The loopback redirect listens on `::1` too**, on the same port, because `localhost` is both; a port that another program holds
  on one of them counts as taken. It serves connections side by side: one that sends nothing no longer holds up the callback
  for ten seconds.
- `KtorOidcClient` no longer answers from its cache for another spelling of the issuer than the document names.
- **The import report calls a context ready only when the transport takes it**: a host with `_`, an odd path, a server name that is
  no DNS name and a CA bundle with a private key are blocked with their finding, instead of a throw when the client is built.
- Reading and writing YAML, and the import report, take time in proportion to the text also for hostile text: a long
  `1:1:1:...` overflowed the stack of the encoder, and a long argument full of `eyJ` held the import for many minutes.
- The lists and sets that the whole process shares (`AuthorizationRequest.RESERVED_PARAMETERS`, `LoopbackPort.KUBELOGIN`,
  `ChannelProtocol.OFFERED`, `KubeTable.SYNTHESIZED_COLUMNS`) cannot be changed through a cast.
- `FakeKubeClient(defaultFieldManager = ...)` stands for a client with `KubeClientConfig.defaultFieldManager`. The fake is a
  Kubernetes 1.37 unless a test says otherwise; it said 1.31.
- The KDoc of `KubeWriter` has a table of what each failure says about the cluster: not sent, refused, unknown but likely
  applied, unknown.

## Migration

| 0.5.0 | Now |
| --- | --- |
| `copy(...)` of an options, model or result class (`ListOptions`, `WatchOptions`, `LogOptions`, `InformerOptions`, `KubeClientConfig`, `TransportConfig`, `YamlLimits`, `KubeStatus`, `StatusDetails`, `StatusCause`, `TokenSet` and the others that were data classes) | Gone: call the constructor with the properties you keep, by name. `equals`, `hashCode` and `toString` are as before |
| Destructuring of those classes (`val (group, version) = gv`) | Gone: read the properties |
| Classes written by Kotlin 2.5 | Written for Kotlin 2.3. A consumer compiles with Kotlin 2.3.0 or newer and resolves the standard library 2.4.10, which kotlinx.serialization 1.13.0 and snakeyaml-engine-kmp 5.0.0 ask for |
| `ExecOptions` with `tty = true, stderr = true`: the message said how to `copy` | The same failure; the message says to pass `stderr = false` or leave it out |
| `ExecConfig.hashCode` left out `env` and `apiVersion`, and `toString` left out `apiVersion` | Both take them in |
| A class that implements `KubeClient`, also with `by` (`object : KubeClient by fake { ... }`) | The same, with `@OptIn(KubeClientImplementation::class)` on it or on the function around it |
| A class that implements `KubeWriter`, `ExecSession`, `PortForwardConnection` or `LocalPortForward`, also with `by` (`class Hooked(w: KubeWriter) : KubeWriter by w`) | The same, with `@OptIn(KubeHandleImplementation::class)`; or take the handle `FakeKubeClient` gives |
| An object or a Table row past `JsonLimits` came with placeholders and `truncated = true` | The read fails with `KubeException.Decode` and `overLimit`, a list as a whole. Too many values: read it in smaller pages. Too deep: one such object blocks every list, watch and informer of its collection until it is changed or deleted. `KubeObject.truncated`, the parameters `truncated` and `JsonLimits.PLACEHOLDER_KEY` are gone, `KubeJson` returns the tree itself |
| `JsonLimits` allowed 2,000,000 values, a watch line 8 MiB | 1,000,000 values and 4 MiB; both can be set |
| `TransportFailure.Tls`, an object | A class: `is TransportFailure.Tls`, and `Tls()` to build one |
| `ObjectRef(resource, namespace, name, subresource)` | `resource.obj(name, namespace)` and `.subresource(...)`; a Namespace has only `status` and `finalize` |
| `DeleteOptions()` left the propagation policy to the server | `propagationPolicy` is `BACKGROUND`, as with kubectl; null leaves it to the server |
| `TransportConfig.DEFAULT_USER_AGENT` | Gone; `TransportConfig().userAgent` is `kube-kmp/` and the version of the build |
| `writer.deleteCollection(target)` and `ListOptions()` or a blank selector there: every object was deleted | `list` has no default. Name a selector, or say it: `deleteCollection(target, ListOptions(), everything = true)`. A blank selector is refused with `IllegalArgumentException` |
| `TokenSet(idToken, refreshToken, expiresAtEpochSeconds, obtainedAtEpochSeconds, ...)` | `TokenSet(idToken, refreshToken, obtainedAtEpochSeconds, expiresAtEpochSeconds, ...)`. **Code that passes them by position compiles and means something else: name them.** An expiry before the issue time is an `IllegalArgumentException`, so swapped times fail at once |
| `OidcLoginFlow.login(identity, receivers, openBrowser, extraParameters, beforeExchange)`, two functions | One: `login(identity, receivers, beforeExchange, extraParameters, openBrowser)`; `beforeExchange` and `extraParameters` have defaults. **The lambda after the parentheses is now `openBrowser`**. Named arguments stay as they are |
| `YamlSchema.Kubernetes`, `Core`; `YamlDecodeException.Kind.Syntax`, `Limit`, `DuplicateKey`, `Unsupported`, `InvalidValue` | `KUBERNETES`, `CORE`; `SYNTAX`, `LIMIT`, `DUPLICATE_KEY`, `UNSUPPORTED`, `INVALID_VALUE`, as the other enums |
| `YamlLimits.Descriptor` | `YamlLimits.Small`, the same limits |
| `KubeYaml.decode(text)` held the text to `YamlLimits.Kubeconfig` | To `YamlLimits.Manifests`, as `decodeAll` does. For a kubeconfig pass `YamlLimits.Kubeconfig`, or use `Kubeconfig.fromYaml`, which does |
| `Kubeconfig.parseJson` had no limit, took the last of two equal keys and named an `offset` | The same as `fromYaml`: 1 MiB, `DUPLICATE_KEY`, `line L, column C` |
| `FakeKubeClient().serverVersion()` was 1.31 | 1.37. A test that compares it names it: `FakeKubeClient(version = ServerVersion("1", "31", "v1.31.0"))` |
| `ApplyOptions(fieldManager, force, dryRun, fieldValidation)` | `ApplyOptions(fieldManager, dryRun, force, fieldValidation)`: the dry run first, as in the other options. **Code that passes them by position compiles and means something else: name them** |
| `watchTable(target)` asked for whole objects | For their metadata, as `listTable`. Pass `TableOptions(IncludeObject.OBJECT)` for whole ones |
| `update`, `patch` and `delete` on the subresource `exec`, `attach`, `portforward` or `proxy` | Refused with `IllegalArgumentException`, as `get` does |
| `delete` answered with 204 or without JSON failed with `KubeException.Decode` | `DeleteResult.Deleted`, with a status made from the HTTP code and without details. It may be the answer of a proxy: read the object to be sure. An answer past `JsonLimits` still fails |
| `execAndCollect` with input on a v4 server started the command, then failed | Only v5 is offered: the upgrade is refused and nothing starts. `protocols` without `V5` is an `IllegalArgumentException` |
| `DiscoveryIndex.resolveAll` ranked short names first | Plurals, singulars, short names, kinds, as kubectl |
| A class that implements `DiscoveryCache` | The same, with `@OptIn(KubeHandleImplementation::class)` |
| `forwardLocalPort` ended with an `IOException` when its listener failed | `LocalBindException` |
| `InformerMachine`, `KeyedStore`, `ChannelCodec`, `StreamFrame`, `DiscoveryDocuments`, `DiscoveryDocument`, `LegacyApiGroup` | `@InternalKubeKmpApi`: plumbing without a promise. `InformerMachine.WATCH_SETTLE` is `InformerOptions.WATCH_SETTLE` |
| `InformerState.Unauthenticated` for `CREDENTIALS_UNAVAILABLE` | `InformerState.Reconnecting`, with the error as `cause`; still `Unauthenticated` for the problems that a person has to solve |
| `KubeObject.long(...)` and `boolean(...)` from Java, which no Java code could call | `longAt` and `booleanAt` in Java, the same names as before in Kotlin |
| A host with a dot at the end in `ServerEndpoint.of(scheme, host, ...)` | Refused there, as `ServerEndpoint.parse` and the kubeconfig import refused it before; its `origin` failed. Leave the dot out |
| A `serverName` with a dot at the end | Refused when it is set: no TLS server name may end in one, and each handshake failed |
| OkHttp and Ktor's OkHttp engine on the compile class path of a user | At run time only; an app that uses them itself names them |
| `CredentialExecutor`, `AttemptOutcome`, `RetryDecision` and `RetryPolicy.decide`, `TableWatchDecoder`, `WatchFrame`, `WatchEvents` | `@InternalKubeKmpApi`: plumbing without a promise |
| Code compiled against 0.5.0 | Compile it again, also where the source stays as it is: signatures changed in many places. Examples are `ListOptions` and `RawGet.of` (a new last parameter, `maxBodyBytes`), the constructors of `KubeException.Unauthenticated`, `KubeException.Decode`, `Credentials.LoginRequired`, `Credentials.Unavailable` and `FakeKubeClient`, and `KubeWriter.deleteCollection`. The old call fails with `NoSuchMethodError` |

## Build

- Gradle 9.9.4, which fixes GHSA-586q-8676-p43g; the build was not open to it.
- The published modules are compiled with language and API version 2.3 and ask for the standard library 2.3.21; their
  dependencies raise it to 2.4.10 in a consumer's build. The JVM main code compiles against the class library of Java 17.
  `compileWithOlderKotlin` in `consumer-check` compiles a consumer with Kotlin 2.3.0. `checkNoDataClasses` fails on a public
  `copy` or `componentN` in the ABI dumps and on a data class in the main sources that is not private or internal.
  `PublicModelsTest`, in the JVM tests of every module, changes each constructor parameter of a class with an `equals` on
  its own and checks that `equals`, `hashCode` and `toString` see it; it also compares with copies, so an `equals` by
  identity fails, and checks that no `toString` shows a `Secret`.
- `ktlintCheck` and `ktlintFormat` run ktlint in a forked JVM with a heap of at most 1 GB. Without a limit that JVM
  could take a quarter of the machine's memory.
- `detektCheck` looks for faults. `build` also holds the line coverage of each module, and checks the licences of what the
  library brings and that the code uses it. `writeSbom` lists it for each module, as CycloneDX.
- The publication for Maven Central is built, and nothing is published yet ([decision
  0009](../decisions/0009-maven-central-by-plugin.md)). With `-Pkubekmp.publication` the Gradle plugin
  `com.vanniktech.maven.publish` makes each module as `io.github.johnnycube:kube-kmp-<module>` and, for Maven,
  `kube-kmp-<module>-jvm`: JVM only, all at one version through constraints, with sources, a documentation jar, a full POM,
  `LICENSE` and `NOTICE` in every jar and a CycloneDX SBOM beside each JVM artifact. `checkPublication` checks what it made,
  and `publication/consumer`, a build of its own, compiles against it and runs on Java 17. CI makes it on every commit, signed with a key
  made for the run, and uploads nothing. An ordinary build is unchanged; the iOS targets are now added by the root build.
  `-Pkubekmp.publication` and `-Pkubekmp.next` take no value or `true`; `=false` leaves them out, and any other value fails.
- `NOTICE` names the repository, and in the jars the tag of the version.
- `.gitleaks.toml` replaces `.gitleaksignore`: what gitleaks finds in the history and is no secret is now allowed by file and
  content, not by commit. Each entry fits the whole text that gitleaks matches, so a key next to it is still found;
  `config/gitleaks-planted.sh` plants one in each of these files to check that. The goldens of the kubeconfig import show the
  label of a PEM block, such as `PEM EC PRIVATE KEY`, and no longer its first line.
- A hook checks that each section of `CONTRIBUTING.md` that a file names is there.
- `.github/allowed_signers` names the key that signs the release tags, which `release.yml` checks.
- `checkApiBaseline`, part of `check`, holds the ABI dumps to `compatibility/api-baseline/`: the baseline of 1.0.0 is taken,
  without the plumbing marked `@InternalKubeKmpApi` (`internal.txt`), and a change that compiled code would notice fails the
  build even after `updateKotlinAbi`. The rules are in the README, "What 1.x will keep". `testCompatibilityScripts` runs the
  self-test of `compatibility/api_baseline.py`. Both need `python3`.
- `release.yml` uploads a signed release tag to Maven Central, after the approval of the environment `release` and checks of
  the tag, its version, its notes and the baselines, and drafts the GitHub release with the notes. The deployment waits in the
  Central Portal until the maintainer presses Publish. `CONTRIBUTING.md`, "Releasing", says how.
- `compatibility/release_docs.py` checks, ahead of the tag, that the notes of a release are no draft and that the README,
  `SECURITY.md`, `CONTRIBUTING.md`, the roadmap and `docs/COMPATIBILITY.md` say nothing that is true only before it, such as
  "Nothing is on Maven Central yet". CI runs it on a commit that prepares a release, and `release.yml` on the tag.
- `release.yml` runs the live suite of `compatibility.yml` on the tagged commit before the upload, and compares the fingerprint
  of the release key with `SECURITY.md`. `release_docs.py` also wants a row for the release in the matrix of
  `docs/COMPATIBILITY.md`.
- `api_baseline.py` refuses an interface or class of a baseline that turns sealed, and a baseline holds nothing that only iOS has.
- `checkPublication` refuses OkHttp in the compile scope of a POM: no signature names it.
- `LiveServiceProxyTest` is part of the live suite in `compatibility.yml`. It takes either answer to a missing Service without
  a port number: 404 on Kubernetes 1.34 to 1.36, no endpoints on 1.37.
- The rehearsal of the publication runs `publication/consumer` on Java 17, which `mise.toml` now names beside JDK 27.
- `compatibility.yml` tests only the commit a run starts from; it no longer takes a `ref`. CodeQL can be started by hand.
- `mise.toml` names the JDK and the tools of a developer and of CI. `.pre-commit-config.yaml` has the checks of a commit.

## Documentation

- The README says what the writes do, who is responsible for them, that the library is provided as is, without guarantees, and
  that it is unofficial. `SECURITY.md` says the part about the guarantees too.
- The README shows how to use the library; `docs/ARCHITECTURE.md` shows on one page how it is put together, and
  `CONTRIBUTING.md` how to build it and send a change.
