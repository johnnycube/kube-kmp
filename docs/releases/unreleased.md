<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# kube-kmp, unreleased

Nothing in the libraries has changed since 0.5.0; the build has.

## Build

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
