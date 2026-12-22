# kube-kmp

A Kotlin Multiplatform Kubernetes client: pure Kotlin, dynamic first, discovery driven, built on Ktor.

Its write calls change and delete things in real clusters, and the caller is responsible for what they do. Try them
on a non-production cluster first, and use read-only credentials unless you need more. kube-kmp is provided as is,
without warranty. It is developed with the best intentions and with security in mind, but no guarantees are given.

kube-kmp is an unofficial library. It is not affiliated with or endorsed by the Kubernetes project.

```kotlin
val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
ResourcePaths.item(pods.obj("api-1", "shop").subresource("log"))   // /api/v1/namespaces/shop/pods/api-1/log

val pod = KubeObject.parse(json)
pod.condition("Ready")?.status                     // works for any kind, including CRDs
```

Targets: JVM (also used by Android), iOS (`iosArm64`, `iosSimulatorArm64`). Web follows.

## Usage

Nothing is published to a Maven repository yet. Use the sources as an included build, next to your project:

```kotlin
// settings.gradle.kts
includeBuild("../kube-kmp")

// build.gradle.kts
dependencies {
    implementation("io.github.johnnycube:kube-kmp-client")
    implementation("io.github.johnnycube:kube-kmp-writes") // only in the module that writes
}
```

Make the engines once per process and a client per cluster, and close both:

```kotlin
val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)

suspend fun printPods(url: String, caPem: String, token: Secret) {
    val connection = ClusterConnection(
        ServerEndpoint.parse(url),
        TlsConfig(TlsTrust.CustomCa(caPem)),
        StaticTokenCredentialSource(token),
    )
    val engines = KubeEngines.platformDefault()
    try {
        KubeClients.create(connection, engines).use { client ->
            val page = client.list(pods.inNamespace("shop"), ListOptions(limit = 100))
            page.items.forEach { println("${it.name}: ${it.string("status", "phase")}") }
        }
    } finally {
        engines.close()
    }
}
```

A write goes through a writer, whose check sees each request right before it leaves and may refuse it:

```kotlin
@OptIn(KubeWriteApi::class)
suspend fun deletePod(client: KubeClient, name: String) {
    val writer = client.writer { write -> write.namespace == "shop" }
    writer.delete(pods.obj(name, "shop"))
}
```

[docs/integration/transport-and-client.md](docs/integration/transport-and-client.md) goes on with watches, the informer, logs, exec and
port-forward, [docs/integration/auth-and-config.md](docs/integration/auth-and-config.md) with kubeconfig files and OIDC logins.

## Status

Version 0.5.0 (tagged `v0.5.0`, notes in `docs/releases/v0.5.0.md`), made for the pock8s app as its first consumer;
what comes after it is in `docs/releases/unreleased.md`. 0.5.0 is a security release: a write, an exec and a
port-forward are sent once; one that meets a 401 or a 429 fails instead of being resent, and only an attempt whose
connect failed is tried again, so an app that relied on the automatic retry must ask the user again (the notes have
a migration table, `FakeKubeClient` included). Reads still renew the credentials and retry. 0.3.0 takes the writes out
of `KubeClient`: a write goes through `client.writer(check)`, in the artifact kube-kmp-writes behind the opt-in
`KubeWriteApi`, and the check is asked right before each attempt leaves (`docs/releases/v0.3.0.md`, with a migration
table). 0.1.1 added pod log streaming; 0.1.3 keeps a login waiting when a callback with another login's state reaches the loopback receiver; 0.1.4 adds server-side apply with
field managers, dry run on every write, and conflicts and validation errors as data, lets the app run a step of its
own before the code of a login is exchanged (`beforeExchange`), and changes what a delete answers:
`deleteCollection` answers with a `DeleteCollectionResult`, and `delete` with the object instead of `Pending`. 0.2.0
makes `logs` always ask the server for timestamps and fail with `LOG_NOT_RETRIEVABLE` where the kubelet's "unable to
retrieve container logs" used to arrive as a line, for example the previous log of a crash-looping container;
`limitBytes` counts the timestamps. It adds the app link redirect of the OIDC login (`AppLinkRedirects`) beside the
loopback receiver, ends a login only on a callback that carries its state, and adds exec over WebSocket
(`KubeClient.exec`). 0.3.0 adds port-forward over WebSocket (`KubeWriter.portForward`, and `forwardLocalPort` for a
local port on loopback, JVM and Android), and stops the OkHttp engines from sending a write a second time when its
connection breaks. In 0.3.0 the informer backs off on
repeated failures even when its lists succeed (a server that answered every watch with 410 got relists in a loop),
watches again after a 429 instead of relisting, jitters the retry of a forbidden collection, shows a resumed watch as
synced a second after the server accepted it (`WatchOpenListener`), and treats a quiet watch on a server without
bookmarks that lasted as healthy; a watch whose headers do not arrive within the read timeout fails. An acceptance
test holds its store equal to the server's through forced disconnects. The API is not stable yet: it may change in
any 0.x release, and `api/` in each module records it. Any 0.x release may add entries to an enum such as
`LogUnavailableReason`, so a `when` over one keeps an `else` branch. Not published to a Maven repository; consume it
as an included build.

What exists: the core object model and validated paths, the transport and its credential and TLS contracts,
`KtorKubeClient` with discovery, informers, pod log streaming, exec over WebSocket (terminal, resize, exit code),
port-forward over WebSocket with a loopback listener, and all write paths (create, update, the patch types,
server-side apply, delete with its options, each with dry run), the exec and attach channel codec, OIDC session logic
and the OIDC HTTP client and login flow, kubeconfig parsing and mapping, safe YAML, platform crypto, and a fake
client for consumers' tests.

What is tested, and where:

- JVM: the unit and contract tests of every module, including the Ktor client against MockEngine, a local TLS
  server and the OkHttp engine with real TLS. CI runs them on Linux on every push and pull request.
- iOS: every module compiles for both iOS targets in CI on Linux. The common tests have not run on the iOS
  simulator yet, so the iOS crypto actuals are untested.
- Not run anywhere yet: the Darwin HTTP engine (compiled, never exercised against a server).
- The informer: `InformerConsistencyTest` runs 500 seeded scenarios of writes, lost connections, cut watch lines,
  410, 429, 500, 504, 403, 404, compactions, quiet watches and replays against a simulated API server, and checks
  every snapshot against the server's history.
- Live tests: `LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest` (the
  informer while a proxy resets its connections) and `LiveWriteContractTest`, the write contract of the fake client
  run against a real API server, need a real cluster (a throwaway k3d cluster, via `KUBEKMP_IT_KUBECONFIG`) and
  `LiveDexLoginTest` a Dex container (`kube-kmp-auth-ktor/dex`). They are skipped unless their variables are set, so
  the build skips them. The workflow `compatibility.yml` runs the first six against a kind cluster of each of the
  four newest Kubernetes minors, weekly and on changes to `main`.

Not there yet: attach, a local port-forward listener on iOS, cloud provider logins, typed models.

What 1.0 needs is in [docs/ROADMAP.md](docs/ROADMAP.md). Which Kubernetes versions each release was tested against,
and where to see the latest run of the test matrix, is in [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

## What 1.x will keep

The rules the API follows from 1.0.0 on. For compiled code, the ABI dumps of every x.y.0 release stay in
`compatibility/api-baseline/`, and the build fails when today's API lacks something of them (`checkApiBaseline`); until 1.0.0 is
tagged, the dumps are held to the baseline 1.0.0 will have. The build also fails when something of a release needs an opt-in
(`KubeWriteApi`, `InsecureTlsApi`, `InternalKubeKmpApi`) that it did not need then, as far as a reading of the sources line
by line finds the marks; the header of `compatibility/api_baseline.py` lists the forms it misses. Source compatibility, such
as the names and the order of parameters, and a mark in one of those forms are held by review.

1. No public class is a data class. A new property comes last in the constructor and has a default; the old constructor
   stays for compiled code, hidden and with the defaults it had. Do not rely on the text of `toString`. The default of a
   setting (`KubeClientConfig`, `TransportConfig`, the limits) may change, with a note.
2. `KubeClient`, `KubeWriter`, `ExecSession`, `PortForwardConnection` and `LocalPortForward` are implemented by this library
   only, and may get members in a minor release. Call them; do not implement them, `by` included. The compiler asks for an
   opt-in (`KubeClientImplementation`, `KubeHandleImplementation`), and who gives it accepts that a minor release may break
   that class. Java, `java.lang.reflect.Proxy` and the mocking libraries are not stopped, and no promise holds for them. For
   tests there is `FakeKubeClient`.
3. An enum may get a constant in a minor release, and a sealed type other than `KubeException` another kind, because
   Kubernetes adds reasons and kinds. Write an `else`.
4. The five direct kinds of `KubeException` (`Api`, `Unauthenticated`, `Transport`, `Decode`, `NotSent`) are fixed. A new
   failure comes inside one of them, such as a new kind of `TransportFailure`. A `when` over the five needs no `else`.
5. A function never gets a further parameter, not even one with a default. It gets an overload.
6. Declarations marked `@InternalKubeKmpApi` are outside the promise: the plumbing the modules share, which needs an opt-in
   and may change in any release. So are experimental declarations; there are none. A declaration that a release promised
   never becomes either.
7. The promise covers the JVM artifacts, which Android uses. The iOS targets are compiled in the build and are not
   published in 1.0 ([decision 0005](docs/decisions/0005-jvm-artifacts-only.md)).
8. The JVM artifacts need Java 17 and, on Android, API level 30 (Android 11), which `checkAndroidApi` holds them to. The
   build compiles against the class library of Java 17. Either level rises only in a minor release, with a note, never in a
   patch. The Kubernetes versions are the four newest minors, by the
   [support policy](docs/COMPATIBILITY.md#3-support-policy): a Kubernetes version is dropped only in a minor release too.
9. Use all kube-kmp artifacts at one version. An interface in one of them is implemented in another, so a mix may lack a
   method that a caller compiled against. Gradle sees to it: each artifact has constraints on the others, so the highest
   version asked for is the version of all. Maven does not read the constraints of a dependency: a Maven build names every
   kube-kmp artifact it uses, with one version property.

A consumer compiles with Kotlin 2.3.0 or newer, and resolves the standard library 2.4.10, which kotlinx.serialization and
snakeyaml-engine-kmp ask for.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) says how to build and test the library, how to send a change and which rules it follows.
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows on one page how it is put together.

## Security

Report vulnerabilities privately, see [SECURITY.md](SECURITY.md).

## License

Copyright 2026 Johannes Küber. Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).
