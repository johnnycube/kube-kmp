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

You will get an acknowledgement within seven days. Fixes are developed in a private fork of the advisory and
published together with the advisory once a fixed version is available. Reporters are credited unless they
prefer otherwise.

## Supported versions

Only the latest release receives security fixes. The library is at 0.x: there are no long-term support branches.

## Scope

In scope: everything in this repository, including the trust, credential and token handling in
`kube-kmp-transport`, `kube-kmp-auth`, `kube-kmp-auth-ktor`, `kube-kmp-config` and `kube-kmp-crypto`, the YAML
and JSON limits, and the build's supply chain (Gradle wrapper, dependency verification, CI workflows).

Out of scope: vulnerabilities in Kubernetes, in OIDC providers or in third-party dependencies themselves. Report
those upstream, but do tell us if kube-kmp uses a dependency in a way that makes it exploitable.

## Warranty

kube-kmp is provided as is, without warranty. It is developed with the best intentions and with security in mind,
but no guarantees are given.
