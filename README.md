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

## Getting started

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.johnnycube:kube-kmp-client:1.0.0")
    implementation("io.github.johnnycube:kube-kmp-writes:1.0.0") // only in the module that writes
}
```

| Artifact | What it is for |
| --- | --- |
| `kube-kmp-client` | Discovery, reads, watches, the informer and logs, and what its writer does. It brings core, transport and stream |
| `kube-kmp-writes` | The write API: name it in the module that writes, runs commands or forwards ports, and in no other |
| `kube-kmp-config` | Parses kubeconfig files and says per context what they ask for |
| `kube-kmp-auth-ktor` | The OIDC login, refresh and revocation over HTTP. It brings `kube-kmp-auth`, the session and token logic |
| `kube-kmp-testing` | `FakeKubeClient`, for your tests: `testImplementation` |
| `kube-kmp-core`, `kube-kmp-transport`, `kube-kmp-stream` | The object model and the errors, the connection and the engines, exec and port-forward sessions. The client brings them |
| `kube-kmp-yaml`, `kube-kmp-crypto` | YAML with limits into the JSON tree; SHA-256, random bytes and CA pins. Name one only if you call it yourself |

From 1.0.0 on the artifacts go to Maven Central, some time after the tag, and Gradle reads them with `mavenCentral()` in its
repositories. A Maven build names the JVM artifacts, `kube-kmp-client-jvm` and so on, see rule 9 of "What 1.x will keep". Each
file there is signed with the GnuPG key `86E2D3362C4E133B43CD617B22F84D113BE538BB`; `SECURITY.md` says how to check it.

As long as a version is not on Maven Central, the lines above need an included build: a checkout of the tag beside your
project, and one line in its `settings.gradle.kts`. Your own Gradle, on your JDK, then compiles the library too. That was
tried only with Gradle 9.9.4 and JDK 27 on Linux x86-64, in a project with Kotlin 2.5.0; other versions and systems may
work or not.

```kotlin
// settings.gradle.kts
includeBuild("../kube-kmp")
```

With the published artifacts, a project needs Kotlin 2.3.0 or newer and Java 17, an Android app a `minSdk` of 30 and what
"Android" below says. Every call is a suspend function, so the examples stand in a coroutine. Make the engines once per process
and a client per cluster, and close both:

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
            val page = client.list(pods.inNamespace("shop"), ListOptions(limit = 100)) // one page; listAll reads every page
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

Targets: JVM (also used by Android), iOS (`iosArm64`, `iosSimulatorArm64`): compiled in the build, not published in 1.0
([decision 0005](docs/decisions/0005-jvm-artifacts-only.md)).

## Status

Version 1.0.0 (tag `v1.0.0`), the first with a promise for its API, see "What 1.x will keep"; `api/` in each module records it.
The notes are in [docs/releases/v1.0.0.md](docs/releases/v1.0.0.md), with a table of what a caller of 0.5.0 changes; those of the
releases from 0.3.0 on are beside them. Tested against Kubernetes 1.34 to 1.37, see
[docs/COMPATIBILITY.md](docs/COMPATIBILITY.md): the recorded run of 1.0.0 was made by hand on a development machine, on k3s.

1.0.0 goes to Maven Central from this tag, some time after it. Until it is there, use it as an included build, as "Getting
started" shows: check out the tag next to your project,

```
git clone --branch v1.0.0 https://github.com/johnnycube/kube-kmp
```

and add the line to your `settings.gradle.kts`. Gradle then puts the checkout in the place of the artifacts, and the dependency
lines stay the same later.

What exists: the core object model and validated paths, the transport and its credential and TLS contracts,
`KtorKubeClient` with discovery, informers, pod log streaming, a GET through the proxy of a Service, exec over WebSocket
(terminal, resize, exit code), port-forward over WebSocket with a loopback listener, and all write paths (create, update, the
patch types, server-side apply, delete with its options, each with dry run), the exec and attach channel codec, OIDC session
logic and the OIDC HTTP client and login flow, kubeconfig parsing and mapping, safe YAML, platform crypto, and a fake client for
consumers' tests.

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
  informer while a proxy resets its connections), `LiveServiceProxyTest` and `LiveWriteContractTest`, the write contract of
  the fake client run against a real API server, need a real cluster (a throwaway k3d or kind cluster, via
  `KUBEKMP_IT_KUBECONFIG`) and
  `LiveDexLoginTest` a Dex container (`kube-kmp-auth-ktor/dex`). They are skipped unless their variables are set, so
  the build skips them. The workflow `compatibility.yml` runs all of them but the Dex login against a kind cluster of each of
  the four newest Kubernetes minors, weekly and on changes to `main`, and `release.yml` runs it on a tag before the upload.
- Java 17 is what the library is compiled for. The tests run on JDK 27. On a Java 17 runtime CI runs one small program against
  the artifacts, on every commit: it parses a kubeconfig and YAML, starts a TLS handshake through OkHttp and uses the fake client.

Not there yet: attach, a local port-forward listener on iOS, cloud provider logins, typed models.

What may come next is in [docs/ROADMAP.md](docs/ROADMAP.md). Which Kubernetes versions each release was tested against,
and where to see the latest run of the test matrix, is in [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

## What 1.x will keep

The rules the API follows since 1.0.0. For compiled code, the ABI dumps of every x.y.0 release stay in
`compatibility/api-baseline/`, and the build fails when today's API lacks something of them (`checkApiBaseline`). The build
also fails when something of a release needs an opt-in
(`KubeWriteApi`, `InsecureTlsApi`, `InternalKubeKmpApi`) that it did not need then, as far as a reading of the sources line
by line finds the marks; the header of `compatibility/api_baseline.py` lists the forms it misses, and a mark in one of them is
held by review. For source code, the files `PublicApi*.kt` of `consumer-check` use every public declaration with named
arguments, and `PositionalCallsTest` calls by position, with values that differ, what has neighbouring parameters of one type.
These files are only added to, and review holds them to that: nothing compares them with the last release. As long as a line
of them stays as it is, a renamed parameter, a lost default or a new opt-in fails the build, and so do two swapped parameters
where that test checks the values; for a few calls it only compiles them.

1. No public class is a data class. A new property comes last in the constructor and has a default; the old constructor
   stays for compiled code, hidden and with the defaults it had. Do not rely on the text of `toString`. The default of a
   setting (`KubeClientConfig`, `TransportConfig`, the limits) may change, with a note.
2. `KubeClient`, `KubeWriter`, `ExecSession`, `PortForwardConnection`, `LocalPortForward` and `DiscoveryCache` are
   implemented by this library only, and may get members in a minor release. Call them; do not implement them, `by` included.
   The compiler asks for an opt-in (`KubeClientImplementation`, `KubeHandleImplementation`), and who gives it accepts that a
   minor release may break that class. Java, `java.lang.reflect.Proxy` and the mocking libraries are not stopped, and no
   promise holds for them. For tests there is `FakeKubeClient`. A wrapper around a `KubeClient` covers the reads:
   `writer(check)` refuses it, and the writer comes from the wrapped client.
3. An enum may get a constant in a minor release, and a sealed type other than `KubeException` another kind, because
   Kubernetes adds reasons and kinds. Write an `else`. In a `SendCheck` that `else` answers false.
4. The five direct kinds of `KubeException` (`Api`, `Unauthenticated`, `Transport`, `Decode`, `NotSent`) are fixed. A new
   failure comes inside one of them, such as a new kind of `TransportFailure`. A `when` over the five needs no `else`.
   Exceptions are not declared with `@Throws`, and will not be in 1.x: the Java compiler does not let
   a `catch` name one of them, so Java code catches `Exception` and looks at the type.
5. A function never gets a further parameter, not even one with a default. It gets an overload.
6. Declarations marked `@InternalKubeKmpApi` are outside the promise: the plumbing the modules share, which needs an opt-in
   and may change in any release. So are experimental declarations; there are none. A declaration that a release promised
   never becomes either.
7. The promise covers the JVM artifacts, which Android uses. The iOS targets are compiled in the build and are not
   published in 1.0 ([decision 0005](docs/decisions/0005-jvm-artifacts-only.md)).
8. The JVM artifacts need Java 17 and, on Android, API level 30 (Android 11), which `checkAndroidApi` holds them to. The build
   compiles against the class library of Java 17. Either level rises only in a minor release, with a note, never in a patch.
   The Kubernetes versions are the four newest minors, by the [support policy](docs/COMPATIBILITY.md#support-policy): a
   Kubernetes version is dropped only in a minor release too. The JARs belong on the class path. They are no JPMS modules: the
   package `io.github.johnnycube.kubekmp.client` is in two of them, `kube-kmp-core` and `kube-kmp-client`, which a module path
   refuses.
9. Use all kube-kmp artifacts at one version. An interface in one of them is implemented in another, so a mix may lack a
   method that a caller compiled against. Gradle sees to it: each artifact has constraints on the others, so the highest
   version asked for is the version of all. The constraints are on the names without `-jvm`, so a Gradle build names the
   artifacts that way. Maven does not read the constraints of a dependency: a Maven build names every kube-kmp artifact it
   uses, as `-jvm`, with one version property.
10. What a write sends stays the same for the same call within 1.x: the body of `create` and `update` is the JSON of the
    object as it was given, and an option that is not set adds nothing to the request. The order of query parameters is not
    promised.
11. Types of three other libraries are in the signatures: `HttpClientEngine` of Ktor 3, `JsonElement` and its kinds of
    kotlinx.serialization 1, and `Flow` and `CoroutineScope` of kotlinx.coroutines 1. 1.x stays on these major versions; a new
    major of one of them needs a new major of kube-kmp. Their minor versions may rise in a minor release. OkHttp and
    snakeyaml-engine-kmp are in no signature, and any release may raise them or replace them.

kube-kmp is tested with the versions of Ktor, OkHttp and kotlinx.coroutines that its artifacts ask for, and leans on how those
behave in a few places, such as how Ktor hands a WebSocket to OkHttp. A build that forces other versions should run its own tests of
exec, port-forward and the OIDC login.

A consumer compiles with Kotlin 2.3.0 or newer. A Gradle build resolves the standard library 2.4.10, which kotlinx.serialization
and snakeyaml-engine-kmp ask for. A Maven build takes the version nearest to it, 2.3.21 from the kube-kmp POMs: put
`kotlin-stdlib` 2.4.10 into its `dependencyManagement`. No Maven build was run with kube-kmp yet.

## Android

Android uses the JVM artifacts. They need API level 30 (Android 11); `checkAndroidApi` holds the code of every module to what
that level has, though not that of its dependencies. On Android the client uses the OkHttp engine of
`KubeEngines.platformDefault()`.

kube-kmp has no R8 rules of its own, and its jars carry none. An app for Android built on kube-kmp, pock8s, not public at the
time of 1.0.0, shrinks with R8 and needs no rule for the library or its dependencies; no test in this repository builds a shrunk
app. An app that shrinks should still try every feature it uses with the shrunk build.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) says how to build and test the library, how to send a change and which rules it follows.
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) shows on one page how it is put together.

kube-kmp was developed with the help of AI: Anthropic's Claude Fable and Claude Opus.

## Security

Report vulnerabilities privately, see [SECURITY.md](SECURITY.md).

## License

Copyright 2026 Johannes Küber. Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).

kube-kmp is provided as is, without warranty. It is developed with the best intentions and with security in mind, but no
guarantees are given.

## Trademarks

Kubernetes® is a registered trademark of The Linux Foundation in the United States and/or other countries. It is used here
only to say what the library works with.
