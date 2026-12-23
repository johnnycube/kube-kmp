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
| Code compiled against 0.5.0 that calls the `ListOptions` constructor or `RawGet.of` | Compile again: both have a new last parameter, `maxBodyBytes`; the source stays as it is |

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
  and `publication/consumer`, a build of its own, compiles and runs against it. CI makes it on every commit, signed with a key
  made for the run, and uploads nothing. An ordinary build is unchanged; the iOS targets are now added by the root build.
  `-Pkubekmp.publication` and `-Pkubekmp.next` take no value or `true`; `=false` leaves them out, and any other value fails.
- `NOTICE` names the repository, and in the jars the tag of the version.
- `.gitleaks.toml` replaces `.gitleaksignore`: what gitleaks finds in the history and is no secret is now allowed by file
  and content, not by commit, so it holds when the history is rewritten. Each entry is the whole text that gitleaks matches,
  so a key next to it is still found; `config/gitleaks-planted.sh` plants one in each of these files to check that. The
  goldens of the kubeconfig import show the label of a PEM block, such as `PEM EC PRIVATE KEY`, and no longer its first line.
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
  `SECURITY.md` and the roadmap say nothing that is true only before it, such as "Nothing is on Maven Central yet". CI runs
  it on a commit that prepares a release, and `release.yml` on the tag.
- `compatibility.yml` tests only the commit a run starts from; it no longer takes a `ref`. CodeQL can be started by hand.
- `mise.toml` names the JDK and the tools of a developer and of CI. `.pre-commit-config.yaml` has the checks of a commit.

## Documentation

- The README says what the writes do, who is responsible for them, that the library is provided as is, without guarantees, and
  that it is unofficial. `SECURITY.md` says the part about the guarantees too.
- The README shows how to use the library; `docs/ARCHITECTURE.md` shows on one page how it is put together, and
  `CONTRIBUTING.md`, formerly the repository guide, how to build it and send a change.
