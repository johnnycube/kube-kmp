# Roadmap to 1.0

What kube-kmp needs for 1.0, what is decided, and what is left open. The versions are a sequence, not dates.

## What 1.0 needs

| Item | State today | Open |
| --- | --- | --- |
| Exec and port-forward over WebSocket | Exec: `KubeWriter.exec` (`KubeClient.exec` in 0.2.0, behind `client.writer(check)` since 0.3.0) with a scoped `ExecSession` (output, input and its end, resize, exit code), `v5.channel.k8s.io` with a fallback to `v4.channel.k8s.io`, typed failures (`ExecFailureReason`), `FakeKubeClient` exec processes. Released in 0.2.0; `LiveExecTest` passed by hand against k3s 1.34 to 1.37 for it. Port-forward, released in 0.3.0: `KubeWriter.portForward` on `v4.channel.k8s.io`, one WebSocket per connection, typed failures (`PortForwardFailureReason`), the loopback listener `forwardLocalPort` on the JVM and Android (loopback only, connection limit, the end of local input bounded by a grace), `FakeKubeClient` port-forward connections; `LivePortForwardTest` passed by hand against k3s 1.37 and 1.34 (`docs/COMPATIBILITY.md`, notes 7 and 8) | Attach. A loopback listener on iOS (the `LoopbackListener` port). Port-forward to a service (resolving it to a pod and its target port is the caller's for now). SPDY over WebSocket, if a server ever stops passing `v4.channel.k8s.io` to the kubelet. `LiveExecTest` and `LivePortForwardTest` on GitHub against every minor |
| Server-side apply and dry run | `serverSideApply` and `Patch.Apply` with field manager and `force`, dry run on every write, field manager conflicts and validation errors as data, released in 0.1.4. 0.4.0 added the server's warnings (`collectWarnings`) and the `managedFields` reader. `FakeKubeClient` models field managers; its write contract also runs against a real cluster, by hand | The API questions under "Open". `LiveApplyTest` and `LiveWriteContractTest` are part of the test matrix; what is open there is in the row "Conformance" |
| Informer loop with 410 recovery | Done. `InformerConsistencyTest`, the acceptance test, runs 500 seeded scenarios against a simulated API server: writes between list pages, connections lost before an answer, in a stream and in the middle of a watch line, 410, 429, 500, 403 and 404 in and before watches, 504 from a lagging server, expired continue tokens, compactions, WatchList served or refused, bookmarks or none, quiet watches that outlast the idle timeout, duplicated and reordered replays, and storms in which every watch fails. Every snapshot shows the collection as it was at its resource version, and in the end the store equals the server's and still takes new writes. It found four faults, now fixed: a relist loop on repeated 410, a backoff that a working list reset, a relist on 429, and a resumed watch shown as reconnecting until its first event. Review found four more, also fixed: a 410 after other failures waited the backoff, a quiet collection without bookmarks counted reconnects up for ever, a resumed watch was shown synced on a 2xx that an `ERROR` 410 followed, and a watch whose headers never arrived waited for ever. `LiveInformerTest` resets the informer's connections through a proxy while another client writes, and compares the store with a fresh list; it passed by hand on 9 December 2026 against k3s 1.34 and 1.37 (`docs/COMPATIBILITY.md`, note 8). No run against 1.35, 1.36 or kind is recorded | Events are applied in arrival order; the store does not compare resource versions (comparable since Kubernetes 1.35, KEP-5504) |
| YAML | `kube-kmp-yaml` decodes and emits; `Kubeconfig.fromYaml` | Nothing known |
| Conformance | `LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest` and `LiveWriteContractTest` in CI against a kind cluster of each of the four newest Kubernetes minors (`compatibility.yml`: weekly, on pushes to `main` that change the library, by hand), with pinned kind and node images from `compatibility/versions.json`; each run records its result per minor as an artifact and in its job summary. Runs by hand against all four node images passed on 7 December 2026. On GitHub the workflow passed against all four minors on 7 December 2026 for commit 091c555, the library code of 0.1.4 (run 47893698662); that commit has no `LiveExecTest`, `LivePortForwardTest` or `LiveInformerTest`. `docs/COMPATIBILITY.md` records no run on GitHub after it. By hand on k3s, not kind: the code of 0.2.0 against all four minors, and commit dd05eb7 with all six test classes against 1.34 and 1.37 (notes 6 and 8 there). No result is committed, so no cell of the matrix says "tested" | A green run on GitHub for every minor with the suite of today; results committed at a release and the matrix generated from them (`docs/COMPATIBILITY.md`, "Plan", part 2); a release workflow that calls the matrix as its gate |
| A write, an exec and a port-forward are sent once | Released in 0.5.0 (`docs/releases/v0.5.0.md`). None is sent again after any answer, a 401 or a 429 included; only an attempt whose connect failed is tried again, with the failure in `OutgoingWrite.earlierFailures`. On the OkHttp engines every request body is one-shot (`SentOnce`) and each write and upgrade has a cookie jar of its own (`SendsOnce`), so OkHttp sends none again by itself. Tested with MockEngine in `WriteSentOnceTest`; against local servers in `NoResendTest`, `SendGatesTest`, `KtorExecTest`, `KtorPortForwardTest`, `OidcNoResendTest` | "OkHttp's own resending" under "Open". The Darwin engine is compiled, not run, and NSURLSession's own resending is not controlled |
| Typed log failures | Done. `logs` types every error answer before the first line (`LogUnavailableReason`), and the kubelet's "unable to retrieve container logs for …" at the end of a 200, for example the previous log of a crash-looping container during its back-off, as `LOG_NOT_RETRIEVABLE`: `logs` always requests timestamps, strips them for callers who did not ask, and reads an answer that is nothing but `unable to retrieve container logs for <runtime>://<hex id>` (no line before it, no timestamp, no line break; runtime `[a-z][a-z0-9.+-]{0,31}`, ID `[0-9a-f]{1,128}`) as that failure; after lines the text is a line. `LiveConformanceTest` reads the previous log of a crash-looping pod (the whole log or the failure) and of a pod that crashes once | Other kubelet failures after the answer started (a missing log file, a runtime error during follow) arrive as a last line without timestamp and are not typed |
| Frozen API | Explicit API mode, `api/` dumps and `checkKotlinAbi` in every module; the API may change in any 0.x release. The last open API questions are decided ([decision 0008](decisions/0008-api-before-the-freeze.md)): only kube-kmp implements `KubeClient` (`KubeClientImplementation`) and the writer, exec and port-forward handles (`KubeHandleImplementation`), so 1.x can add members; the Service proxy read keeps its 4 MiB default, set per call; `MAX_TIMEOUT_SECONDS` for Java; `maxBodyBytes` on `ListOptions` and `RawGet`. The baseline of 1.0.0 is taken (`compatibility/api-baseline/1.0.0/`), and `checkApiBaseline` holds the dumps to it; the README, "What 1.x will keep", has the rules | The freeze: from 1.0 a breaking change needs a new major version |
| Publication to Maven Central | Not published; consumers use a composite (included) build. The publication is built and rehearsed in CI on every commit, signed with a throwaway key and uploaded nowhere ([decision 0009](decisions/0009-maven-central-by-plugin.md)): coordinates `io.github.johnnycube:kube-kmp-<module>` (Maven: `kube-kmp-<module>-jvm`), JVM only, all modules at one version through constraints, full POMs, sources, a documentation jar, `LICENSE` and `NOTICE` in every jar, a CycloneDX SBOM beside each JVM artifact; `checkPublication` checks it and `publication/consumer` builds and runs against it. `release.yml` uploads a signed release tag after its gates and drafts the GitHub release; it has not run yet | Published with 1.0, not earlier. The GitHub settings the workflow needs: the ruleset for tags `v*`, the environment `release` and its secrets |

Decided on 7 December 2026: the library is published to Maven Central with its 1.0, not earlier. A version there can never be
changed, and the API still may. Until then consumers use a composite (included) build.

## Who uses it

pock8s, an app for Android, is the first consumer and is built with a tag of kube-kmp. The two have version numbers of their
own since 0.2.0:

| pock8s | kube-kmp | New in the library for it |
| --- | --- | --- |
| 0.1.5 | 0.2.0 | The app link redirect of the OIDC login (`AppLinkRedirects`), beside the loopback receiver |
| 0.2.0 | 0.3.1 | The writes behind `client.writer(check)`, exec and port-forward over WebSocket |
| 0.3.0 | 0.4.0 | The warnings of the server and the `managedFields` reader, for its YAML editor |
| 0.4.0 | 0.5.0 | A write, an exec and a port-forward are sent once |

kube-kmp is at 1.0 before pock8s is.

## Kubernetes versions

`docs/COMPATIBILITY.md` has the matrix of library versions and Kubernetes minors, the server features that decide
it, the support policy and the plan.

Decided on 7 December 2026: kube-kmp tests the four newest Kubernetes minors. Older versions are best
effort down to the floor the feature list gives: "expected", never promised. A Kubernetes version is dropped only in
a minor release of the library, and the supported range is part of the 1.0 promise.

Built: the version test matrix, `.github/workflows/compatibility.yml`, runs the live suite against one kind cluster
per supported Kubernetes minor, weekly, on pushes to `main` that change the library, and by hand.
`compatibility/versions.json` names the minors and the pins; `docs/COMPATIBILITY.md` says how to read a result.

Proposed: the matrix in `docs/COMPATIBILITY.md` is generated from the results committed at a release, rows of
released versions are frozen, and every release's notes state the tested range.

## The gate for 1.0

- Every item of "What 1.0 needs" has its acceptance test green in CI.
- The live suite passes on each of the four newest Kubernetes minors.
- A security review, a review of the API (how it is to use for a developer) and an architecture review have been made, with
  their reports in `docs/reviews/`. The reviews of December 2026 there do not stand in for them.
- Every finding of the reviews is fixed, or accepted with a reason.
- The API is frozen.

## Open

- **The test matrix:** built; open are the committed results and the generated table (`docs/COMPATIBILITY.md`,
  "Plan", part 2) and whether the gate before a tag becomes a release workflow.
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
- **API questions from the review of server-side apply:** decided on 21 December 2026. No public data class
  ([decision 0004](decisions/0004-api-that-can-grow.md)); the field manager keeps its four places, each with one job,
  `ApplyOptions` stays flat, and times read from the cluster stay text
  ([decision 0006](decisions/0006-field-manager-and-times.md)). Whether the app saves an edit by apply or by update is
  the app's choice. 1.0 publishes the JVM artifacts only ([decision 0005](decisions/0005-jvm-artifacts-only.md)).
- **API questions of the review before the freeze:** decided on 22 December 2026
  ([decision 0008](decisions/0008-api-before-the-freeze.md)). `KubeClient` is implemented by kube-kmp only, behind the
  opt-in `KubeClientImplementation`, and so are the handles `KubeWriter`, `ExecSession`, `PortForwardConnection` and
  `LocalPortForward`, behind `KubeHandleImplementation`; `ServiceProxyGet` keeps 4 MiB as its default body limit, a
  parameter of each call; `MAX_TIMEOUT_SECONDS` gives Java the longest proxy timeout; `ListOptions` and `RawGet` take a
  body limit of their own.
  Open from it: a `timeout` that Java can pass to `ServiceProxyGet.of`, which is an addition and can come in any 1.x.
