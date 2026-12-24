# Security policy

kube-kmp handles cluster credentials, OIDC tokens and TLS trust decisions, so security reports are welcome
and taken seriously.

## Reporting a vulnerability

Please report vulnerabilities privately through GitHub's private vulnerability reporting:
open the repository's **Security** tab and choose **Report a vulnerability**
(<https://github.com/johnnycube/kube-kmp/security/advisories/new>).

Do not open a public issue, pull request or discussion for a vulnerability.

A useful report contains:

- the affected module and version or commit,
- what an attacker controls (for example a kubeconfig, an API server response, an OIDC provider or a redirect),
- the impact, and steps or a test that reproduce it.

I answer as soon as I can. Fixes are developed in a private fork of the advisory and
published together with the advisory once a fixed version is available. Reporters are credited unless they
prefer otherwise.

## Supported versions

Only the latest release receives security fixes, as a patch of it, also when `main` already has something new for the next
minor. There are no long-term support branches.

## Releases

Every release is made by hand: a git tag signed with the maintainer's SSH key, and its notes. There are no binaries on
GitHub. From 1.0.0 on the JVM artifacts go to Maven Central: the workflow `release.yml` builds them from the tag and uploads
them, and the maintainer publishes the upload in the Central Portal, some time after the tag. GitHub shows whether a tag's
signature is valid.

A tag reaches Maven Central only past two settings of the repository on GitHub, which have to be there before the
first upload: a ruleset lets nobody but the maintainer create, move or delete a tag `v*`, and the job of
`release.yml` that uploads runs in the environment `release`, which takes only tags `v*` and waits for the
maintainer's approval. The job also checks the tag's SSH signature against `.github/allowed_signers`, but that
file comes from the tag itself: the check finds a tag that is not what a release has to be, it is no gate of its
own. Before the upload the job compares the fingerprint of the key it signs with to the one below.

Every file of kube-kmp on Maven Central is signed with the GnuPG key `86E2D3362C4E133B43CD617B22F84D113BE538BB`, a key for
kube-kmp alone. To check a file with its `.asc` beside it:

```
gpg --keyserver keyserver.ubuntu.com --recv-keys 86E2D3362C4E133B43CD617B22F84D113BE538BB
gpg --verify kube-kmp-client-jvm-1.0.0.jar.asc kube-kmp-client-jvm-1.0.0.jar
```

Gradle can do the same for every dependency with its
[dependency verification](https://docs.gradle.org/current/userguide/dependency_verification.html).

## Scope

In scope: everything in this repository, including the trust, credential and token handling in
`kube-kmp-transport`, `kube-kmp-auth`, `kube-kmp-auth-ktor`, `kube-kmp-config` and `kube-kmp-crypto`, the YAML
and JSON limits, and the build's supply chain (Gradle wrapper, dependency verification, CI workflows).

Out of scope: vulnerabilities in Kubernetes, in OIDC providers or in third-party dependencies themselves. Report
those upstream, but do tell us if kube-kmp uses a dependency in a way that makes it exploitable.

## Warranty

kube-kmp is provided as is, without warranty. It is developed with the best intentions and with security in mind,
but no guarantees are given.
