<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# kube-kmp, unreleased

The public classes are no data classes any more, so that 1.x can add properties without a break
([decision 0004](../decisions/0004-api-that-can-grow.md)). The libraries are compiled for Kotlin 2.3 and Java 17.

## Migration

| 0.5.0 | Now |
| --- | --- |
| `copy(...)` of an options, model or result class (`ListOptions`, `WatchOptions`, `LogOptions`, `InformerOptions`, `KubeClientConfig`, `TransportConfig`, `YamlLimits`, `KubeStatus`, `StatusDetails`, `StatusCause`, `TokenSet` and the others that were data classes) | Gone: call the constructor with the properties you keep, by name. `equals`, `hashCode` and `toString` are as before |
| Destructuring of those classes (`val (group, version) = gv`) | Gone: read the properties |
| Classes written by Kotlin 2.5 | Written for Kotlin 2.3. A consumer compiles with Kotlin 2.3.0 or newer and resolves the standard library 2.4.10, which kotlinx.serialization 1.13.0 and snakeyaml-engine-kmp 5.0.0 ask for |
| `ExecOptions` with `tty = true, stderr = true`: the message said how to `copy` | The same failure; the message says to pass `stderr = false` or leave it out |
| `ExecConfig.hashCode` left out `env` and `apiVersion`, and `toString` left out `apiVersion` | Both take them in |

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
- `mise.toml` names the JDK and the tools of a developer and of CI. `.pre-commit-config.yaml` has the checks of a commit.

## Documentation

- The README says what the writes do, who is responsible for them, that the library is provided as is, without guarantees, and
  that it is unofficial. `SECURITY.md` says the part about the guarantees too.
- The README shows how to use the library; `docs/ARCHITECTURE.md` shows on one page how it is put together, and
  `CONTRIBUTING.md`, formerly the repository guide, how to build it and send a change.
