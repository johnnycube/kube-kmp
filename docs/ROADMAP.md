# Roadmap

What kube-kmp 1.0 has, what may come after it, and what is left open. Nothing here has a date. 1.0.0 is not tagged yet: what
stands between today and the tag is under "The reviews before 1.0" and "Before the tag".

## What 1.0 has

| Item | What there is | What there is not |
| --- | --- | --- |
| Reads of any kind | Discovery, `get`, `list`, `watch` and Tables of any resource by group, version and resource, custom resources included, with no model compiled for a kind; `RawGet` for other read paths; the three self-subject reviews | Typed models, as an optional layer after 1.0 |
| Informer with 410 recovery | `InformerConsistencyTest` runs 500 seeded scenarios against a simulated API server (writes between list pages, lost connections, cut watch lines, 410, 429, 500, 504, 403, 404, expired continue tokens, compactions, WatchList served or refused, bookmarks or none, quiet watches, replays, storms of failing watches) and checks every snapshot against the server's history. `LiveInformerTest` resets the informer's connections through a proxy while another client writes; it passed by hand on 9 December 2026 against k3s 1.34 and 1.37 (`docs/COMPATIBILITY.md`, note 8) | Events are applied in arrival order; the store does not compare resource versions (comparable since Kubernetes 1.35, KEP-5504) |
| Pod logs with typed failures | `logs` types every error answer before the first line (`LogUnavailableReason`), and the kubelet's "unable to retrieve container logs" at the end of a 200 as `LOG_NOT_RETRIEVABLE` | Other kubelet failures after the answer started (a missing log file, a runtime error during follow) arrive as a last line without timestamp and are not typed |
| Writes behind a check | `client.writer(check)` in the artifact `kube-kmp-writes`, behind the opt-in `KubeWriteApi`: create, update, the patch types, server-side apply with field managers and `force`, delete and delete collection, each with dry run; conflicts, validation errors and the server's warnings as data; the `managedFields` reader. The check is asked right before each attempt leaves. A write, an exec and a port-forward are sent once (0.5.0): never again after any answer, only an attempt whose connect failed is tried again | The Darwin engine is compiled, not run, and NSURLSession's own resending is not controlled. OkHttp's own resending, see "Open" |
| Exec and port-forward over WebSocket | `KubeWriter.exec` with a scoped `ExecSession` (output, input and its end, resize, exit code), `v5.channel.k8s.io` with a fallback to `v4`; `KubeWriter.portForward` on `v4.channel.k8s.io`, and `forwardLocalPort`, a loopback listener on the JVM and Android; typed failures; fake processes and connections in `FakeKubeClient`. `LiveExecTest` and `LivePortForwardTest` passed by hand on k3s (`docs/COMPATIBILITY.md`, notes 7 and 8) | Attach. A loopback listener on iOS. Port-forward to a Service (resolving it to a pod is the caller's). SPDY, should a server stop passing `v4.channel.k8s.io` to the kubelet |
| A GET through the proxy of a Service | `serviceProxyGet`, typed and GET only, bounded by `maxBodyBytes`, a 401 final ([decision 0007](decisions/0007-service-proxy-read.md)) | A `timeout` that Java can pass to `ServiceProxyGet.of` |
| Sign-in and configuration | Kubeconfig parsing and mapping (client certificates, tokens, exec plugins), OIDC with PKCE, the loopback receiver and app links, refresh and revocation; safe YAML with limits | Cloud provider logins |
| Tested against the four newest Kubernetes minors | The live suite (`LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest`, `LiveServiceProxyTest`, `LiveWriteContractTest`) in CI against a kind cluster of each minor (`compatibility.yml`: weekly, on pushes to `main` that change the library, by hand), pinned by `compatibility/versions.json`; each run records its result per minor as an artifact and in its job summary. On GitHub it last passed on all four minors on 7 December 2026, for the library code of 0.1.4; the later test classes were run by hand on k3s. No result is committed, so no cell of the matrix says "tested" | A green run on GitHub of today's suite for every minor, before the tag; results committed at a release and the matrix generated from them (`docs/COMPATIBILITY.md`, "Plan", part 2) |
| Frozen API | Explicit API mode, `api/` dumps and `checkKotlinAbi`; the baseline of 1.0.0 is taken (`compatibility/api-baseline/1.0.0/`), and `checkApiBaseline` holds the dumps to it. Only kube-kmp implements `KubeClient` and its handles, so 1.x can add members ([decision 0008](decisions/0008-api-before-the-freeze.md)); no public data class ([decision 0004](decisions/0004-api-that-can-grow.md)). The rules are in the README, "What 1.x will keep" | A breaking change: it needs a new major version |
| Maven Central | The JVM artifacts, from the tag, by `release.yml` after the maintainer's approval; the maintainer publishes in the portal ([decisions 0009](decisions/0009-maven-central-by-plugin.md) and [0010](decisions/0010-maven-central-after-the-tag-by-workflow.md)). CI rehearses the publication on every commit with a throwaway key | Nothing is uploaded yet. The iOS artifacts ([decision 0005](decisions/0005-jvm-artifacts-only.md)) |

pock8s, an app for Android, is the first consumer and is built against a tag of kube-kmp. The two have version numbers of their
own: pock8s 0.1.5 used kube-kmp 0.2.0, 0.2.0 used 0.3.1, 0.3.0 used 0.4.0 and 0.4.0 uses 0.5.0. kube-kmp is at 1.0 before
pock8s is.

## Before the tag

- The reviews below, with every finding fixed or accepted with a reason.
- A green run of `compatibility.yml` on GitHub for the commit that gets the tag, on each of the four minors, recorded in
  `docs/COMPATIBILITY.md` and in the notes of 1.0.0 (`docs/releases/v1.0.0.md`, a draft).
- The settings on GitHub that `release.yml` needs: the ruleset for tags `v*`, the environment `release` and its secrets
  (`CONTRIBUTING.md`, "The upload to Maven Central").

## After 1.0

- **Attach**, and a local port-forward listener on iOS (the `LoopbackListener` port).
- **iOS.** The targets stay in the build, so the common code keeps compiling for them; nothing of them is published in 1.0.
  Before they are, the common tests have to run on the simulator and the Darwin engine against a server.
- **Port-forward to a Service**, resolving it to a pod and its target port.
- **Cloud provider logins.**
- **Typed models**, as an optional layer over the dynamic objects.
- **An informer that compares resource versions**, once every supported minor has KEP-5504.
- **A Java-usable `timeout` for `ServiceProxyGet.of`**: an addition, so any 1.x.

## Kubernetes versions

`docs/COMPATIBILITY.md` has the matrix of library versions and Kubernetes minors, the server features that decide it, the support
policy and the plan.

Decided on 7 December 2026: kube-kmp tests the four newest Kubernetes minors. Older versions are best effort down to the floor
the feature list gives: "expected", never promised. A Kubernetes version is dropped only in a minor release of the library, and
the supported range is part of the 1.0 promise.

Built: the version test matrix, `.github/workflows/compatibility.yml`, runs the live suite against one kind cluster per supported
minor, weekly, on pushes to `main` that change the library, and by hand. `compatibility/versions.json` names the minors and the
pins; `docs/COMPATIBILITY.md` says how to read a result.

Proposed: the matrix in `docs/COMPATIBILITY.md` is generated from the results committed at a release, rows of released versions
are frozen, and every release's notes state the tested range.

## The reviews before 1.0

Before 1.0 the library gets a security review, a review of the API (how it is to use for a developer) and an architecture
review of today's code, with their reports in `docs/reviews/`. The reviews of 5 December 2026 there were of a first version
with five modules and do not stand in for them. The questions about the API that came up before the freeze are decided
([decisions 0004](decisions/0004-api-that-can-grow.md), [0006](decisions/0006-field-manager-and-times.md) and
[0008](decisions/0008-api-before-the-freeze.md)); the three reviews themselves have not been made yet.

## Open

- **OkHttp's own resending.** Read in the sources of OkHttp 5.5.1, the version of `gradle/libs.versions.toml`
  (`RetryAndFollowUpInterceptor`, `BridgeInterceptor`, `RealCall`, `RealWebSocket`):
  - The behaviour. OkHttp follows a 503 that carries `Retry-After: 0` by sending the request again by itself, once: a
    second 503 goes to the caller. That branch does not read `retryOnConnectionFailure`, so `false` does not stop it.
    The same follow-up logic sends a request again after a 421 on a coalesced HTTP/2 connection. No follow-up is sent
    for a request whose body is one-shot. A follow-up runs below the application interceptors. A WebSocket call has no
    network interceptors, and its event listener is `EventListener.NONE`.
  - What 0.5.0 does. Every request body is one-shot (`SentOnce`), so a write gets the answer. An upgrade has no
    body: each write and each upgrade gets a cookie jar of its own (`SendsOnce`), which fails a second asking before
    a byte of it is written. An event listener is not possible, because none runs for a WebSocket call.
  - What the guard rests on. `BridgeInterceptor` asks the call's cookie jar once for each request, follow-ups
    included, before the connection is made and the request is written. That order is internal to OkHttp, and a later
    version could change it. These tests expect one request at the server and turn red if it does:
    `SendGatesTest.anUpgradeAnswered503WithRetryAfter0IsNotSentAgainAndFailsAsThe503` and
    `aGatedRequestWithoutAOneShotBodyIsNotSentAgainEither`,
    `KtorExecTest.anUpgradeAnswered503WithRetryAfter0IsSentOnceAndNoSessionStarts`,
    `KtorPortForwardTest.anUpgradeAnswered503WithRetryAfter0IsSentOnceAndNoConnectionOpens`. For the one-shot
    bodies: the four `NoResendTest` tests named `...IsSentOnceAfterA503WithRetryAfter0` and
    `OidcNoResendTest.aRefreshIsSentOnceAfterA503WithRetryAfter0`. No test answers with a 421; that case is read in
    the source only.
  - Open: reporting the behaviour to OkHttp. No report has been made, and whether its maintainers see the behaviour as a bug
    or as intended is not known.
  - Open: the Darwin engine (NSURLSession) and CIO have no such guard and rely on the check before the engine.
    Whether NSURLSession sends a request again on a device is untested; the Darwin engine has not run.
  - Open: verify the guard again at every OkHttp version bump: read the four classes above and run the tests above.
- **Reporting OkHttp's resending upstream**: see above; not made.
