# Contributing to kube-kmp

kube-kmp is a pure Kotlin Multiplatform client for Kubernetes: dynamic first, discovery driven, built on Ktor, under the Apache
License 2.0. This file says how to build and test it, how to send a change, and which rules the code follows. The
[README](README.md) says what the library does, [docs/ROADMAP.md](docs/ROADMAP.md) what is planned and what is not. Nothing in this
repository may depend on an app that uses the library.

Never put a kubeconfig, a token, a key or a log with your own addresses into an issue, a pull request or a test. Report a
vulnerability privately, see [SECURITY.md](SECURITY.md).

## Sending a change

1. For anything larger than a small fix, open an issue first. A change to the writes, to trust or to the sign-in needs one, and
   a decision before the code.
2. Fork the repository and make a branch from `main`. One subject per pull request.
3. Write the test first. A bug fix starts with a test that fails without it.
4. Run `./gradlew build detektCheck`. It must pass; CI runs the same.
5. A change of the public API comes with its dumps (`./gradlew updateKotlinAbi`). A change that a user of the library notices
   gets a line in `docs/releases/unreleased.md` (after a release the first such change makes that file again), and the README and
   the KDoc say the same as the code.
6. Keep commits small and coherent, with a plain message in the imperative and the reason in its body when the change does not
   show it.
7. Open the pull request against `main` and say what you ran, and what you did not.

What you send is under the Apache License 2.0 like the rest, as section 5 of the [license](LICENSE) says. The
[code of conduct](CODE_OF_CONDUCT.md) holds for everybody here.

## Building and testing

You need Linux on x86-64, JDK 27 and `python3`, and Java 17 for the rehearsal of the publication. `mise.toml` names both JDKs
and the tools CI uses: with [mise](https://mise.jdx.dev), `mise trust && mise install` gets them, and
`mise exec -- prek install` lets the checks of `.pre-commit-config.yaml` (whitespace, secrets, ktlint, the workflows, fleetlint) run on each
commit, in a few seconds. The Gradle wrapper fetches the rest, the Kotlin/Native compiler for the iOS targets included.

```
./gradlew build                      # JVM tests, iOS klib compilation, checkKotlinAbi, ktlintCheck and the checks below
./gradlew :kube-kmp-core:jvmTest     # the tests of one module
./gradlew iosSimulatorArm64Test      # macOS only, run by hand
./gradlew updateKotlinAbi            # after a deliberate public API change; commit <module>/api/, and for the client
                                     # api/public-api.txt (ClientWritesApiTest writes what it expects to build/public-api/)
./gradlew ktlintFormat               # fixes what ktlint can fix; the rules live in .editorconfig
./gradlew detektCheck                # looks for faults, with the rules of config/detekt.yml; not part of build
./gradlew koverHtmlReport            # which lines the tests run, per module in build/reports/kover/; koverVerify holds the bounds
./gradlew checkAndroidApi            # the JVM code calls only what Android API level 30 has
./gradlew writeSbom checkLicenses checkUnusedDependencies     # what the modules bring to their users, see "Dependencies"
```

No test of `build` needs the internet, a cluster or a key of yours. No kubeconfig, token or key of a real cluster is ever
committed, not even one for a test. A test that needs a key makes one when it runs.

Addresses in tests and examples come from the documentation ranges (`192.0.2.0/24`, `example.org`), never from a real network.

### Live tests

Some tests run against a real API server or a real Dex. `build` and CI skip them, because the variable that turns each on is
not set.

```
# The live suite against the current context of a throwaway cluster on this machine (kind or k3d)
KUBEKMP_IT_KUBECONFIG=/path/to/kubeconfig ./gradlew --no-build-cache \
  :kube-kmp-client:jvmTest --rerun --tests '*.Live*' :kube-kmp-testing:jvmTest --rerun --tests '*.LiveWriteContractTest'

# An OIDC login against a Dex container, see kube-kmp-auth-ktor/dex/README.md
kube-kmp-auth-ktor/dex/start-dex.sh
source kube-kmp-auth-ktor/dex/.run/env
./gradlew :kube-kmp-auth-ktor:jvmTest --tests '*LiveDexLoginTest*'
kube-kmp-auth-ktor/dex/stop-dex.sh
```

`LiveCluster` refuses the default kubeconfig (`~/.kube/config`) and every server that is not on a loopback address, so a live
test can only reach a cluster on this machine. The tests write: they make namespaces, pods and objects of their own, and
delete them. Use a cluster you can throw away, never one that matters. Never loosen the guard to make a test pass.
`docs/COMPATIBILITY.md`, "Reading a result", has the commands for one kind cluster, the images and the sample workloads the
suite expects, and what to change in a kubeconfig that k3d writes.

### Compatibility runs

`.github/workflows/compatibility.yml` runs the live suite against a kind cluster of each supported Kubernetes minor: weekly, on
pushes to `main` that change the library, its build or the test setup, and by hand. Not on pull requests. A run tests the commit
it starts from (`github.sha`): to test a branch or a tag, start it there.

- `compatibility/versions.json` is the single source of the minors, of kind with its SHA-256 and of the node images by digest.
  `checkCompatibilityDoc` fails when `docs/COMPATIBILITY.md` shows something else. kind and its node images move together: take
  the images a kind release names in its notes, by digest.
- `compatibility/samples.yaml` has the sample workloads, `compatibility/images.sh` pulls every image the suite needs into the
  node before the tests, and refuses one that is not pinned by digest.
- Each run records one result file per minor as an artifact and in its job summary (`compatibility/results.py`); nothing is
  committed by the workflow. The matrix in `docs/COMPATIBILITY.md` changes only by hand, with the run that supports it, until
  it is generated from committed results ("Not built yet", there).

### Dependencies

Every dependency is checked against the sums in `gradle/verification-metadata.xml`. After a change of a version in
`gradle/libs.versions.toml`, of a plugin or of Kotlin, write the sums again on Linux with empty caches, and review the
diff before you commit it. A warm Gradle home skips some files that a fresh CI runner downloads and verifies, and a task that
is up to date reads none: hence `clean`.

```
tmp=$(mktemp -d)
GRADLE_USER_HOME=$tmp/gradle KONAN_DATA_DIR=$tmp/konan ./gradlew --no-daemon \
  --write-verification-metadata sha256 help clean build detektCheck compileTestKotlinIosSimulatorArm64 compileTestKotlinIosArm64
rm -rf "$tmp"
```

The command adds entries and keeps the old ones. To drop entries that are no longer used, empty `<components>` first (keep
`<configuration>`), then run it. When a build fails the verification, Gradle writes what it found to
`build/reports/dependency-verification/`. Never add an entry without knowing why the file changed.

Linux cannot resolve the macOS Kotlin/Native distribution, so its entry is added by hand. For a new Kotlin
version `V`, download `kotlin-native-prebuilt-V-macos-aarch64.tar.gz` from
`https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-native-prebuilt/V/`, check it against the `.sha1` and
the `.asc` signature next to it, and add its `sha256sum` as an `<artifact>` of the `kotlin-native-prebuilt`
component.

The publication needs sums of its own: those of the plugin that makes it and of what that brings, and of the POMs that
`publication/consumer` reads and no other build does. Rehearse it as "The publication" shows, with
`--write-verification-metadata sha256` on each of the three commands, with an empty Gradle home if you can. Of the third run
take over what it adds to the copy in `build/publication/consumer/gradle/`, except the trust in our own group. Take nothing
over that no build needs: while it writes sums, Gradle also fetches what Kotlin's plugin has for publishing tasks we do not
use, such as Bouncy Castle 1.84. Run the rehearsal once more without writing sums: what then fails the verification is
needed, the rest goes.

No signing key is trusted, only sums. Not covered are `-sources.jar` and `-javadoc.jar` files, which an IDE downloads and no
classpath has, and what the Kotlin/Native compiler downloads by itself on macOS (LLVM and the sysroot). The Gradle wrapper has
sums of its own: `distributionSha256Sum` for the distribution, and CI checks `gradle-wrapper.jar`.

Renovate proposes updates (`renovate.json`): a version that is a week old, a security fix at once, and nothing is merged by
itself. It may not write the sums; then its pull request fails until you have written them as above.

`gradle/shipped-dependencies.gradle.kts` reads what the published modules bring to their users. A library under a licence that
is not in its list fails the build, and so does one that the code does not use, or a jar that is added as a file. `writeSbom`
lists them in `<module>/build/sbom/`, in the versions Gradle resolves: with Maven a user may get the older `kotlin-stdlib` that a
POM names. The workflow "Vulnerabilities" looks them up, and what the build itself uses, on pull requests and each
week. The same by hand:

```
./gradlew writeSbom
mise exec -- osv-scanner scan source --offline-vulnerabilities --download-offline-databases --no-resolve \
  --lockfile kube-kmp-client/build/sbom/kube-kmp-client.cdx.json
```

A finding in what the library brings is fixed or decided before the next release. One in the build's own tools may be accepted for a
time in `gradle/osv-scanner.toml`, with a reason and a date.

### Workflows

Actions are pinned by commit, with the version in a comment, the same pins in every workflow. To update one by hand, look up the
commit of the new release tag (`gh api repos/OWNER/REPO/git/ref/tags/TAG`; when that answers with a `tag` object and not a
`commit`, look that one up too: `gh api repos/OWNER/REPO/git/tags/SHA`). A job gets `contents: read`
and no secret; only CodeQL may write its results, and `release.yml` has the secrets of its environment and drafts a release,
see "Releasing". `actionlint` and `zizmor` check them, in the hook and in CI.

### Android

Android consumes the JVM artifacts. `checkAndroidApi` checks the classes of every module against the signature of Android API
level 30 (`gummy-bears-api-30`), and does not look into dependencies. A call that only the JDK has, such as
`ServerSocketChannel.open(ProtocolFamily)` (Android 34), fails it: use what Android 30 has.

### The publication

kube-kmp goes to Maven Central from 1.0.0 on, from the release workflow, see "Releasing". What it uploads can be made and
checked on any commit, without an upload. The Gradle plugin `com.vanniktech.maven.publish` makes
the publications ([decision 0009](docs/decisions/0009-maven-central-by-plugin.md)). Its setup is in `build.gradle.kts` and
`publication/publication.gradle.kts`, and only a build with `-Pkubekmp.publication` has it; an ordinary build has no task
that publishes and does not even resolve the plugin, so an app that includes kube-kmp needs no sums for it. The property, and
`kubekmp.next` below, takes no value or `true`; `false` is the same as leaving it out, and any other value fails the build.

Every module is published under the group `io.github.johnnycube`, all at one version, as two artifacts: `kube-kmp-client`,
Gradle metadata that leads to the JVM artifact and the name a Gradle build uses, and `kube-kmp-client-jvm`, the JVM artifact,
the name a Maven build uses. Each has its sources, a documentation jar that points to the README of the tag, a POM with the
licence, the developer and the repository, and a signature; the JVM artifact has its CycloneDX SBOM beside it. Every jar
has `LICENSE` and `NOTICE` in `META-INF`, with the tag of the version in `NOTICE`. With the property the modules have no iOS
target ([decision 0005](docs/decisions/0005-jvm-artifacts-only.md)).

Every artifact has the others as constraints in its Gradle metadata: a build that asks for one of them at a higher version gets
all of them at that version, so a writer from one release never meets a client from another. There is no BOM: Gradle needs
none with the constraints, and for Maven, which ignores the constraints of a dependency, one version property does the same as
importing one.

The rehearsal makes the publication into `build/publication/` and uploads nothing. CI runs it on every commit, signed with a key
it makes for the run. The same by hand:

```
export GNUPGHOME=$(mktemp -d)
gpg --batch --passphrase '' --quick-generate-key 'kube-kmp rehearsal <rehearsal@example.org>' rsa3072 sign 1d
export ORG_GRADLE_PROJECT_signingInMemoryKey="$(gpg --armor --export-secret-keys rehearsal@example.org)"
./gradlew -Pkubekmp.publication checkPublication rehearsalConsumer
./gradlew -Pkubekmp.publication -Pkubekmp.next publishAllPublicationsToRehearsalRepository
./gradlew -p build/publication/consumer "-Porg.gradle.java.installations.paths=$(mise where java@temurin-17)" check
```

`checkPublication` checks the list of the artifacts, their checksums, that each has a signature, the POMs (what Central
requires, the licence, `kube-kmp-writes` only in the runtime scope), the constraints in the Gradle metadata, the SBOM beside
each JVM artifact, the licence and notice in the jars, and that nothing names iOS. Before that, `checkPublicationFindsFaults`
plants faults in a copy and fails unless the check finds each. Whether the signatures are good, CI checks with `gpg --verify`.
The second command makes the same files as the next minor version. Then `publication/consumer`, a build of its own, takes the
artifacts by their coordinates, with Gradle's metadata and with the POMs alone, compiles `OlderKotlinUse.kt` of
`consumer-check` and its own `Main.kt`, runs `Main.kt` on Java 17, the oldest the README promises (a list that reaches the TLS
handshake of a local socket, a kubeconfig, YAML and the fake client with a refused write), and asks for each artifact at that
higher version, which has to raise all of them. A single missing constraint does not fail that last check, because the others
still raise the module by another way; `checkPublication`, which wants every constraint in each library variant, finds it.

## Modules

[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows how they fit together, and [docs/decisions/](docs/decisions/) says why.

| Module | Content | State |
| --- | --- | --- |
| `kube-kmp-core` | `KubeObject` with dynamic accessors, group version types, validated paths and scope (`ResourceRef`, `CollectionRef`, `ObjectRef`), `KubeStatus` with causes and `FieldManagerConflict`, sealed `KubeException` (with `NotSent`), the two failures outside it (`KubeFenceRefusedException`, `KubeClientClosedException` with `maybeSent`), JSON limits, watch and Table watch decoding, `Secret`; the server's `Warning` headers (`collectWarnings`, `KubeWarning`, `KubeException.Api.warnings`; parser `KubeWarnings`, `@InternalKubeKmpApi`); the `managedFields` reader (`ManagedFields`, `FieldSet`, `PathStep`, `Owner`); the option and result types of the writes (`Patch`, `ListOptions`, `WriteOptions`, `CreateOptions`, `UpdateOptions`, `PatchOptions`, `DeleteOptions`, `DeleteResult`, `DeleteCollectionResult` and what they name), in the package `io.github.johnnycube.kubekmp.client` | Tested; both parsers of untrusted headers and sets with random input (`WarningsTest`, `ManagedFieldsTest`) |
| `kube-kmp-transport` | `CredentialSource` and the 401 contract (`CredentialExecutor`), `TlsTrust`, `ClientIdentity`, `ServerEndpoint`, timeouts, retry policy, limits, `EngineFactory` and `EnginePool`, header redaction; engine factories (OkHttp and CIO for opted-in http on JVM/Android, Darwin on iOS), each recording what its engine verifies (`EngineTrust`), `JvmClientIdentity`, `EngineErrors` | Contracts tested, OkHttp engine TLS-tested against a local TLS server. Darwin engine compiled, not run |
| `kube-kmp-client` | `KubeClient` interface (reads, and `review` with the three self-subject reviews), `writer(check)` and `KubeWriterProvider` (the writes of a client, asking the caller's `SendCheck` before each attempt and upgrade; `KtorKubeClient`'s writer is a private inner class over its own pipeline; on the OkHttp engines `SendGates` asks the check again where a write leaves the queue, and fails closed: only a marked read of the client, a write with a writer's gate, or a request of the OIDC client leaves), per-verb options, request builders and response decoders, server-side apply and dry run (`KubeWriter.serverSideApply`, `ApplyOptions`, `Patch.Apply.of`), pod log streaming (`logs`, `LogOptions`, `LogLine`, `LogUnavailableReason`), exec over WebSocket (`KubeWriter.exec`, `execAndCollect`, `KtorFrameSocket`), port-forward over WebSocket (`KubeWriter.portForward`; `forwardLocalPort` on loopback, JVM and Android, over the `LoopbackListener` port), discovery index and cache, `Informer` state machine and runner, `KeyedStore`, `KtorKubeClient`, `KubeClients`, `KubeEngines` | Tested with MockEngine, a local TLS server and the shared contract; the writer and the fake's against one contract of the check (`KubeWriterContract`); every public entry classified in `api/public-api.txt` (`ClientWritesApiTest`), every READ entry called against an allow-list (`ReadEntriesTest`), the bytes of an update and an apply on the wire against what the check was shown (`EditWireTest`), the run-time fence (`SendFenceTest`), what a consumer can compile (`consumer-check`); the informer's acceptance test against a simulated API server (`InformerConsistencyTest`); live tests (`LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest`) gated by `KUBEKMP_IT_KUBECONFIG`, run per minor by `compatibility.yml` |
| `kube-kmp-stream` | Channel codec for exec and attach with negotiated protocol; the exec session (`ExecOptions`, `ExecSession`, `ExecExit`, `ExecFailureReason`) over the `FrameSocket` port (`ExecSessions`); the port-forward connection (`PortForwardOptions`, `PortForwardConnection`, `PortForwardFailureReason`, `PortForwardSessions`) | Codec and sessions tested against a scripted socket; the sessions also through the Ktor client against a local WebSocket server and a real cluster. Attach open |
| `kube-kmp-writes` | The write API and nothing else: `KubeWriter` (create, update, patch, delete, delete collection, exec, port-forward), `SendCheck` (asked right before each attempt of a write leaves; a refusal is `KubeException.NotSent`), `OutgoingWrite` with `WriteKind` and its TLS trust `ConnectionTrust` with `TrustKind`, the opt-in marker `KubeWriteApi`. No implementation: kube-kmp-client implements the writer over its own pipeline and hands it out with `client.writer(check)`, one session for reads and writes | `WritesArtifactTest` holds it to these types, to no transport, credential or client type, and to no writer factory, over its ABI dumps. |
| `kube-kmp-auth` | OIDC session manager, PKCE, authorization URL, callback and ID token validation, server allow-list. Pure, no I/O | Tested. Cloud logins open |
| `kube-kmp-auth-ktor` | OIDC over HTTP: `KtorOidcClient` (discovery, code exchange, refresh, RFC 7009 revocation), `OidcCredentialSource`, `OidcLoginFlow`, `RedirectReceiver`, `AppLinkRedirects` (https app link, callback handed in by the app); `LoopbackRedirectReceiver` (kubelogin ports 8000/18000) on JVM/Android | Tested with MockEngine and real loopback sockets; live Dex test gated by `KUBEKMP_IT_DEX_ISSUER` (`kube-kmp-auth-ktor/dex`) |
| `kube-kmp-config` | Kubeconfig model and YAML parsing (`Kubeconfig.fromYaml`), exec plugin mapping, import report | Tested, golden files per distribution |
| `kube-kmp-yaml` | `KubeYaml`: safe YAML decoding to the JSON tree with limits and kubectl semantics, kubectl-style emitter | Tested |
| `kube-kmp-crypto` | `Sha256`, `SecureRandomBytes`, `PlatformCrypto` (JCA, CommonCrypto), `Spki` pins | Tested on JVM, iOS compiled |
| `kube-kmp-testing` | `FakeKubeClient`: scriptable in-memory client and `KubeWriterProvider` (its writer asks the check once per attempt, before the attempt is recorded; `throttleNext` answers attempts with 429: a write fails with it once, as the client's writer, a review is tried again; `unreachableNext` scripts failed connects, tried again with the failures in `OutgoingWrite.earlierFailures`) with controllable watches, log streams, exec processes (`FakeExecProcess`) and port-forward connections (`FakePortForward`), field managers, update preconditions (resource version and uid), dry run, `Warning` headers per verb (`warnings`) and the scale and status subresources; `FakeLogErrors`, `FakeWriteErrors`, `FakeExecErrors`, `FakePortForwardErrors` | Tested; the contracts run against the fake and the Ktor client (`FakeApiServer`), and the write contract against a real cluster too (`LiveWriteContractTest`, gated by `KUBEKMP_IT_KUBECONFIG`). Its class KDoc lists where the fake differs from a server |

Module dependencies: core <- transport <- client <- testing (core uses kotlinx-coroutines-core with `implementation`,
for `collectWarnings`) (transport's engine source sets also use crypto, for CA
pins and the SHA-256 of the anchors `EngineTrust` records);
client and testing depend on writes with `implementation`; their main code opts in to `KubeWriteApi` only where the
writer is built, their tests in the build files;
stream depends on core and transport; client depends on stream (api), for exec;
writes depends on core and stream (api) and holds no code that sends;
yaml stands alone; config depends on core and yaml; auth depends on core and crypto;
auth-ktor depends on auth, transport and Ktor core (not on client: it takes `KubeEngines.tls`).

## Design

- Dynamic first. No feature may require a compiled model of a kind. Typed models are an optional layer for later.
- Nothing is hard-coded about which kinds exist. Kinds, short names, verbs and scope come from discovery.
- Parsing never throws on a missing or mistyped field of a Kubernetes object. Clusters serve arbitrary CRDs.
- Protocol logic is pure and separate from I/O, so it is tested without a server. See `ChannelCodec` and `ResourcePaths`.
- Paths are built only from validated references (`ResourceRef`, `CollectionRef`, `ObjectRef`, `RawGet`). There is no "null
  namespace means all namespaces".
- Change detection compares uid and resource version, never object trees. `KubeObject` equality is identity.
- No platform crypto or secure storage in common code. They are ports: `Sha256`, `SecureRandomBytes` (in `kube-kmp-crypto`,
  with `PlatformCrypto` as the platform implementation), `TokenStore`.
- YAML only through `KubeYaml` in `kube-kmp-yaml`. Never call snakeyaml-engine-kmp directly, and never let its exceptions or
  input text reach a message.
- The OIDC guarantees in the KDoc of `OidcSessionManager` are the reason this library exists. Any change there needs a test that
  proves the guarantee still holds.
- iOS is compiled and not published in 1.0 ([decision 0005](docs/decisions/0005-jvm-artifacts-only.md)). The root build adds
  the iOS targets to every module, and leaves them out with `-Pkubekmp.publication`, which only a publication sets. A
  dependency of an iOS source set goes into `matching { it.name == "iosMain" }`, as in `kube-kmp-transport`.
- Supported clusters: the last four Kubernetes minor versions. The conformance suite against kind (`compatibility.yml`)
  decides, not the documentation.

## The public API

The rules a user can rely on are in the README, ["What 1.x will keep"](README.md#what-1x-will-keep). For a change they mean:

- Explicit API mode is on. Every public declaration is deliberate and documented.
- Run `./gradlew updateKotlinAbi` and commit the dumps in `<module>/api/`. For the client update `api/public-api.txt` too: it
  classifies every public entry, and `ClientWritesApiTest` ties it to the dumps and writes what it expects to
  `build/public-api/`.
- The public API is frozen for 1.x. `checkApiBaseline`, part of `check`, holds the dumps to `compatibility/api-baseline/`, the
  dumps of each x.y.0 release: a change that compiled code would notice fails it, even after `updateKotlinAbi`. No baseline is
  written again: a break needs a new major version. The header of `compatibility/api_baseline.py` says which change is a break
  under each rule. After a release the first growth sets the next minor version in `build.gradle.kts`.
- The files `PublicApi*.kt` of `consumer-check` use every public declaration with named arguments, and `PositionalCallsTest`
  calls by position what has neighbouring parameters of one type. Add new declarations there; `PublicApiTest` finds one that
  either misses, leaving out what `internal.txt` and `experimental.txt` list. A line of them is never changed or
  removed; nothing but the review sees one that is, so look at the diff of these files in every change. The opt-in to the
  writes stands on a class or a function there, never on the file.
- A declaration of a release never needs an opt-in it did not need then. The check reads `@KubeWriteApi` and `@InsecureTlsApi`
  in the sources and compares them with `compatibility/api-baseline/<version>/opt-ins.txt`. Write such a mark as `@KubeWriteApi`
  at the start of an annotation, not in the bracket form `@[...]`, which the check does not read.
- Shared plumbing (JSON helpers, query builders, media types, request and response codecs) is marked `@InternalKubeKmpApi`.
  The root build opts the library modules in; consumers must not. In `kube-kmp-client` and `kube-kmp-writes`, whose dumps keep
  it, a new one goes into `compatibility/api-baseline/internal.txt` in the same change. Only something new: `checkApiBaseline`
  refuses the mark, and a listing in `internal.txt` or `experimental.txt`, on a declaration that a release promised. Mark the
  classes nested in it too: the JVM dump keeps an unmarked one, and a baseline would promise it.
- No public data class ([decision 0004](docs/decisions/0004-api-that-can-grow.md)): a model or an options class is a plain
  class with `equals`, `hashCode` and `toString`. A new property goes last in the constructor, with a default, and into all
  three; the old constructor stays, hidden. `checkNoDataClasses` refuses a public `copy` or `componentN` in the dumps, and
  `PublicModelsTest`, run in every module, changes each constructor parameter of such a class on its own and wants to see it in
  all three, or a reason in the test why not.
- `KubeClient` is implemented by kube-kmp only (`KtorKubeClient`, `FakeKubeClient`), behind the opt-in
  `KubeClientImplementation` ([decision 0008](docs/decisions/0008-api-before-the-freeze.md)). A new member goes into both in
  the same change, with a test of the fake. For a consumer that opted in and delegates with `by` it is no break of the source,
  but it is one of the binary: a wrapper compiled against an older release lacks the member, and calling it there fails with
  `AbstractMethodError`. So the library's own code (informers, extensions, the writer) keeps calling only the members it called
  before; a new member is called only by new API that a caller asks for. The handles `KubeWriter`, `ExecSession`,
  `PortForwardConnection` and `LocalPortForward`, and `DiscoveryCache`, follow the same rule, behind
  `KubeHandleImplementation`; for the writer that marker comes on top of `KubeWriteApi`, which every writing consumer has.
- The published modules are compiled for Kotlin 2.3 (language, API and standard library) by the build's newer compiler, and
  their JVM main code against the class library of Java 17 (`-Xjdk-release`), both in the root `build.gradle.kts`.
  `compileWithOlderKotlin` in `consumer-check` compiles `OlderKotlinUse.kt` with Kotlin 2.3.0, the oldest a consumer can
  compile with. At run time a Gradle consumer resolves the standard library 2.4.10 all the same: kotlinx.serialization 1.13.0 and
  snakeyaml-engine-kmp 5.0.0 ask for it, and Kotlin 2.2 (that of the Android Gradle plugin 9.5) cannot read its classes.
  Raise a level only in a minor release, with a note; Renovate does not raise the two consumer versions in
  `gradle/libs.versions.toml`.
- Every change that breaks a caller gets a row in the migration table of `docs/releases/unreleased.md`.
- No public `const val` for a value that may change: callers compile it in.

## Writes and trust

A write changes a cluster, and trust decides which cluster answers. A change to either needs an issue and a decision before
the code, a test for every rule it touches, and a description in the pull request of what can now be sent, to whom, and what
happens when it fails. Expect a slower review than for anything else.

- Writes are methods of `KubeWriter` in `kube-kmp-writes`, reached only through `client.writer(check)`. `KubeClient` is
  read-only: nothing else in the client's public API writes, InternalKubeKmpApi included (`api/public-api.txt`,
  `ClientWritesApiTest`, `ReadEntriesTest`). A read is a GET without `Upgrade` that reaches no exec, attach, port-forward or
  proxy, or a POST of one of the three self-subject reviews; `RawGet` and `get` refuse the rest. The one exception is
  `serviceProxyGet`, a GET through a Service's proxy with a mark of its own
  ([decision 0007](docs/decisions/0007-service-proxy-read.md)).
- In the client's main code only the writer's declarations carry or opt in to `KubeWriteApi` (the writer classes are marked,
  only `newWriter` opts in); no `Suppress`, no `runBlocking`, no GlobalScope, thread or new scope, `launch` and `async` only in
  the files that use them today, and a new line that can send a write or an upgrade, or reach the engine, is a reviewed change
  to `ClientWritesApiTest`.
- `kube-kmp-writes` stays an `implementation` dependency of client and testing, without code that sends. That fences JVM and
  Android compilations only: Kotlin/Native and shared metadata compilations see the writes artifact transitively through the
  client's `commonMain` `implementation` dependency, so there the opt-in is the fence; say so wherever the fence is described.
  Consumers look for writes in their bytecode by the name `writer`: any future public entry that returns a writer is classified
  GATED in `api/public-api.txt` and is named `writer`.
- A write, an exec and a port-forward are sent once: never again after any answer (a 401 or a 429 included: an admission
  webhook may answer with either after acting), and never after a failure that may have come after the request left. Only an
  attempt whose connect failed (`EngineErrors.neverSent`) is tried again, with that failure in `OutgoingWrite.earlierFailures`;
  for a write `Unreachable` and `Timeout(CONNECT)` mean nothing left; one of them that `neverSent` does not prove is reported
  as `ConnectionLost`. A write's 401 renews the credentials only when it is the API server's own refusal
  (`KubeException.Api.isCredentialRejection`), for the next request (`CredentialExecutor.executeOnce`). Reads keep renewing
  and retrying. On the OkHttp engines OkHttp itself never sends one again either: every request body is one-shot (`SentOnce`),
  and each write and upgrade gets a cookie jar of its own (`SendsOnce`), which OkHttp asks right before it writes each request,
  follow-ups included, and which fails a second one before any byte of it is written. Darwin and CIO rely on the check before
  the engine.
- The `SendCheck` is asked right before every attempt of a write and before every upgrade, after the client's own waits, with
  what is about to leave; a refusal, or a check that throws an `Exception`, is `KubeException.NotSent` with nothing sent and
  never retried; an `Error` or a cancellation from it propagates. On the OkHttp engines it is asked again where the request
  leaves the engine's queue (`SendGates`, a single-use random gate per attempt), and the same interceptor fails closed: a
  request leaves only as a read with the client's mark, with a gate, or with the OIDC client's mark (GET or POST, no bearer
  token, no client certificate); unmarked requests are refused. The marks are random per process and handed out only by
  `SendGates`; the client's main code never names the OIDC mark. A refusal is `KubeFenceRefusedException` (an
  `IllegalStateException`), a fault of kube-kmp with nothing sent, never a transport failure and never retried; only the OIDC
  client keeps reporting it as `OidcHttpProblem.TRANSPORT`. A closed client is `KubeClientClosedException`, `maybeSent` true
  only once the call had handed a request to the engine. Neither is a `KubeException`.
- `OutgoingWrite.trust` (and `tlsServerName`) come from the client's engine, never from the caller nor from the `connection`
  the client was given with the engine: each factory records what its engine verifies (`EngineTrust`, for a custom CA the
  SHA-256 of the DER of each anchor its trust manager holds, in order, as talos-kmp hashes the anchors it trusts), and the
  client reads it with `EngineTrust.of(engine)`. An engine no factory built reports `TrustKind.UNKNOWN`, which a check must
  treat as matching nothing. The type and its property names (`ConnectionTrust`, `TrustKind`, `kind`, `caCertificatesSha256`)
  are shared with talos-kmp; change them in both. The kinds only partly overlap: `CUSTOM_CA` and `UNKNOWN` are in both,
  `SYSTEM_ROOTS`, `INSECURE_SKIP_VERIFY`, `PLAIN_HTTP` and the pins are kube-kmp's only. A new kind goes last (compiled `when`s
  depend on the ordinals).

## Network and TLS

- The engines of `OkHttpEngineFactory` serve only kube-kmp's clients. Darwin, CIO and foreign engines rely on the check before
  the engine and on the source rules alone. The KDoc of `OkHttpEngineFactory` lists, point by point, how its engines meet the
  requirements of `EngineFactory`; a change to an engine keeps that list true.
- Verification is the platform's trust manager, over the CA of the kubeconfig, a pin or the system roots. Only
  `TlsTrust.InsecureAcknowledged` skips it, and plain HTTP needs an engine of its own (`PlainHttpEngineFactory`); both need the
  opt-in `InsecureTlsApi`, so every place that builds one is easy to find in review. Never add another way to trust everything
  or to skip the host name.
- Nothing global is touched: no `SSLContext.setDefault`, no default of `HttpsURLConnection`. Each engine has its own TLS context,
  connection pool and dispatcher.
- Redirects are not followed, by the client or by the engines.
- What a server sends is bounded (`KubeLimits`, overridable per client): bodies, watch lines, log lines, WebSocket frames, the
  backlog of a stream, the depth of JSON and YAML. A hostile or broken API server must not exhaust the memory or the stack of
  the app. A new way to read from the server gets a limit and a test that the limit holds.
- Reads retry by the client's `RetryPolicy`; writes are sent once, see "Writes and trust".
- The engines set no proxy: OkHttp's default `ProxySelector` applies, so the proxy of the system, and the CIO engine for plain
  http uses none. `SystemProxyTest` holds it for requests and WebSockets. talos-kmp does the same.

## Secrets

- A credential is a `Secret`: a bearer token, a refresh token, a password, a client secret, a PKCE verifier. Its `toString` is
  `Secret(***)`, and reading it is a call to `reveal()`, only where the value leaves the process.
- No key material, token or kubeconfig content in `toString`, exception messages or logs. The parse errors of a kubeconfig
  never quote the input and never have a cause; those of YAML carry neither the input text nor an exception of
  snakeyaml-engine-kmp. Bodies are never logged, and every logged header goes through `SensitiveHeaders.redact`.
- No platform crypto or secure storage in common code, see "Design".

## Releasing

The maintainer makes every release by hand. A release is a signed tag, its notes and a GitHub release with them; from 1.0.0
on the JVM artifacts also go to Maven Central. The tag starts the workflow `release.yml`, which uploads them and drafts the
GitHub release, and the maintainer publishes both.

### The tag

1. Set the version in `build.gradle.kts`, and rename `docs/releases/unreleased.md` to `docs/releases/v<version>.md`. If a
   draft of `v<version>.md` is there already, do not rename: take what `unreleased.md` has into the draft, as
   its comment says, and delete `unreleased.md`.
2. Run `compatibility.yml` on the last commit that changes the library. Take the result file of each minor, `<minor>.json`, from
   the artifacts of that run and commit it unchanged as `docs/compatibility/<version>/<minor>.json`. `python3
   compatibility/results.py summary --results docs/compatibility/<version> --commit <that commit> <minor> ...` has to pass. Then the
   row of the version in `docs/COMPATIBILITY.md` says "tested", with a note that names the commit and the run. (The run of
   1.0.0 was made by hand, on k3s, before the workflow could run in this repository: `docs/COMPATIBILITY.md`, note 6.) The release
   commit, which holds all this, changes only the version, the baseline and the documents. Finish the notes, and
   what `SECURITY.md`, the roadmap and the README say of the version: in the README that is "Status", "Getting started" and
   the coordinates a reader copies (`git grep -n 'io.github.johnnycube:kube-kmp-' README.md docs/integration`). Then
   `python3 compatibility/release_docs.py` has to pass. It refuses notes that are missing or still say "before the tag", "to be filled
   in" or DRAFT, a leftover `unreleased.md`, a "Status" without the version, a matrix in `docs/COMPATIBILITY.md` without a row
   for it, and from 1.0.0 on other coordinates, a README that names another signing key than `SECURITY.md`, and the phrases
   that are true only before the release, such as one that nothing is on Maven Central; `stale` in the script lists them. It
   reads phrases: read the files once more yourself. CI runs it on every commit that prepares a release, and `release.yml` on
   the tag.
3. Run `LiveDexLoginTest` by hand on the commit, see "Live tests": no workflow runs it.
4. For an x.y.0 after 1.0.0 take the baseline, as the last change: `python3 compatibility/api_baseline.py take 1.1.0`.
   1.0.0's is taken already, see "The public API". Run `./gradlew build detektCheck` and commit. Push, and wait until CI and the
   workflow "Compatibility" are green on that commit. CI rehearses the publication: what does not pass there can no longer
   be changed under the tag. "Compatibility" starts by itself only when the push changes the library, its build or the test
   setup; otherwise start it by hand.
5. Make the signed tag, look at its signature, and push it. The push starts the upload, see below.

   ```
   git tag -s v1.0.0 -m "kube-kmp 1.0.0"
   git tag -v v1.0.0
   git push origin v1.0.0
   ```

A tag never moves. A mistake is corrected by the next version.

### A patch when `main` has grown

A patch has the API of its x.y.0, line for line, and `api_baseline.py check --release` refuses a tag that has more. Once `main`
has something new for 1.1, a 1.0.1 does not come from its tip:

1. Make a branch from the tag: `git switch -c release-1.0.1 v1.0.0`. Fix there, with the version, the notes and the matrix row
   of 1.0.1, and nothing else.
2. Merge the branch into `main` with a true merge, no squash and no rebase: `release.yml` takes a tag only on a commit that is
   reachable from `main`.
3. Start CI and "Compatibility" by hand on the branch, and tag its tip, not the merge commit.

No release was made this way so far.

What the tag says of Maven Central must be true before the upload and after it, as the upload changes nothing in the tag.

### The upload to Maven Central

The Gradle plugin `com.vanniktech.maven.publish` makes the publications and uploads them to the
[Central Portal](https://central.sonatype.com), as "The publication" says. Central's rules are
[here](https://central.sonatype.org/publish/requirements/).

`.github/workflows/release.yml` runs when a tag `v*` is pushed. It first runs `compatibility.yml` on the tagged commit: the live
suite has to pass on every supported minor. The job that uploads comes after it, runs in the GitHub environment `release` and
waits until the maintainer approves it. Then it

1. checks the tag: a release tag, the one the run started from, signed with a key of `.github/allowed_signers`, on a commit
   of `main`, with the version of the build, its notes in `docs/releases/`, and docs that `release_docs.py` passes. The
   baseline of each earlier release has to be what its tag has, and `api_baseline.py check --release` has to pass;
2. runs `./gradlew build detektCheck`, as CI does;
3. rehearses the publication, as "The publication" shows, with a key made for the run;
4. compares the fingerprint of the release key with the one in `SECURITY.md`, and stops when it is another key;
5. uploads the publication with `./gradlew -Pkubekmp.publication publishToMavenCentral`. This step and the one before it are
   the only ones that see the release key, and only this one sees the token. Nothing is public at that point: the deployment waits,
   validated, in the portal.

A last job, after the upload has passed, drafts the GitHub release of the tag with its notes. It writes releases and sees
no secret. A draft is seen by the maintainer alone.

The gates are the ruleset "release tags", which lets only the maintainer create, move or delete a tag `v*`, and the approval
of the environment. `.github/allowed_signers` comes from the tag itself, so its check finds a mistake, not an attacker.

**Once, before the first upload:**

1. Sign in to the portal with the GitHub account that owns the namespace `io.github.johnnycube`; without it nothing can be
   uploaded.
2. Make a GnuPG key for the releases: RSA, and the primary key itself signs, because Central ignores a subkey
   (`gpg --quick-generate-key "NAME <ADDRESS>" rsa4096 sign 2y`). Name and address are public from then on.
3. Keep a backup of the secret key, its passphrase and the revocation certificate away from the machine, and try to restore
   it. A lost key can be replaced by a new one; one that somebody else has must be revoked.
4. Send the public key to a key server Central reads: `gpg --keyserver keyserver.ubuntu.com --send-keys FINGERPRINT`.
   Before the key expires, extend it and send it again, and replace the secret `SIGNING_KEY` below.
5. Make a user token in the portal: View Account, Generate User Token. Its user name and password are not those you sign in
   with. Generate a new one when it expires or may be known.
6. In the repository on GitHub, Settings, Rules, a ruleset "release tags" for tags `v*`: only the admin may create, update or
   delete them. Settings, Environments: the environment `release`, with yourself as required reviewer and the tag rule `v*`
   as its only deployment ref. Add four environment secrets, and none to the repository:

   | Secret | Value |
   | --- | --- |
   | `MAVEN_CENTRAL_USERNAME` | the user name of the token |
   | `MAVEN_CENTRAL_PASSWORD` | the password of the token |
   | `SIGNING_KEY` | the secret key, as `gpg --armor --export-secret-keys FINGERPRINT` writes it, all of it |
   | `SIGNING_KEY_PASSWORD` | its passphrase |

**At each upload:**

1. Push the tag. In the run of "Release" wait until the live suite has passed on every minor, then approve the job that uploads
   (Review deployments) and wait until it is green.
2. Open Deployments in the portal. When the deployment is validated, look at the list of the artifacts once more. Download one
   JAR and its `.asc` from the deployment and verify them as `SECURITY.md` says: the key has to be the one named there. Then
   publish the deployment, or drop it.
3. When Central serves the version, build a project outside this repository against it: Gradle builds name
   `io.github.johnnycube:kube-kmp-client`, Maven builds `kube-kmp-client-jvm`. Then publish the draft of the GitHub release,
   and say on `main`, in the README and the roadmap, which version is there.

When the upload job fails before the upload, nothing is in the portal and there is no draft. If the cause was not in the
tag, such as a network failure, run it again: in Actions, "Release", Run workflow, with "Use workflow from" the tag `v1.0.0`
and the same tag as input. The environment takes no branch, and the job refuses an input that is not the tag it runs from.
If the cause is in the tag, the next version corrects it. A deployment that was uploaded twice: drop one. A run again finds
the draft of the first and leaves it.

**What cannot be undone:** a version on Central can never be changed, replaced or deleted. Until "Publish" is pressed an upload
can be dropped.

## Style

- ktlint checks the layout of the code, with the rules in `.editorconfig`: lines of at most 140 characters, trailing commas
  allowed. detekt looks for faults with the rules of `config/detekt.yml`.
- Tests first. Fakes, not mocks. Common code is tested in `commonTest`.
- Never swallow `CancellationException`. `KubeException` refuses one as cause.
- Comments and documents are plain, short English. They say why, and name the test that holds a rule. They name no issue or
  task of another project: give the reason instead.
- A document says what is true today. What was not tried is called not tried.
