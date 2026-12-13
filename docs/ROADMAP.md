# Roadmap to 1.0

What kube-kmp needs for 1.0, and which pock8s version consumes what. The versions are a sequence, not dates. The
app's roadmap and tasks are kept with the app.

## What 1.0 needs

| Item | State today | Open |
| --- | --- | --- |
| Exec and port-forward over WebSocket | Exec (M5-2): `KubeWriter.exec` (`KubeClient.exec` in 0.2.0, behind `client.writer(check)` since 0.3.0) with a scoped `ExecSession` (output, input and its end, resize, exit code), `v5.channel.k8s.io` with a fallback to `v4.channel.k8s.io`, typed failures (`ExecFailureReason`), `FakeKubeClient` exec processes. Released in 0.2.0; `LiveExecTest` passed by hand against k3s 1.34 to 1.37 for it. Port-forward (M5-4, spike M0-7), released in 0.3.0: `KubeWriter.portForward` on `v4.channel.k8s.io`, one WebSocket per connection, typed failures (`PortForwardFailureReason`), the loopback listener `forwardLocalPort` on the JVM and Android (loopback only, connection limit, the end of local input bounded by a grace), `FakeKubeClient` port-forward connections; `LivePortForwardTest` passed by hand against k3s 1.37 and 1.34 (`docs/COMPATIBILITY.md`, notes 7 and 8) | Attach. A loopback listener on iOS (the `LoopbackListener` port). Port-forward to a service (resolving it to a pod and its target port is the caller's for now). SPDY over WebSocket, if a server ever stops passing `v4.channel.k8s.io` to the kubelet. `LiveExecTest` and `LivePortForwardTest` on GitHub against every minor |
| Server-side apply and dry run | `serverSideApply` and `Patch.Apply` with field manager and `force`, dry run on every write, field manager conflicts and validation errors as data (M1-6), released in 0.1.4. 0.4.0 added the server's warnings (`collectWarnings`) and the `managedFields` reader. `FakeKubeClient` models field managers; its write contract also runs against a real cluster, by hand | The API questions under "Open". `LiveApplyTest` and `LiveWriteContractTest` are part of the test matrix; what is open there is in the row "Conformance" |
| Informer loop with 410 recovery | Done. `InformerConsistencyTest`, the acceptance test of M1-5, runs 500 seeded scenarios against a simulated API server: writes between list pages, connections lost before an answer, in a stream and in the middle of a watch line, 410, 429, 500, 403 and 404 in and before watches, 504 from a lagging server, expired continue tokens, compactions, WatchList served or refused, bookmarks or none, quiet watches that outlast the idle timeout, duplicated and reordered replays, and storms in which every watch fails. Every snapshot shows the collection as it was at its resource version, and in the end the store equals the server's and still takes new writes. It found four faults, now fixed: a relist loop on repeated 410, a backoff that a working list reset, a relist on 429, and a resumed watch shown as reconnecting until its first event. Review found four more, also fixed: a 410 after other failures waited the backoff, a quiet collection without bookmarks counted reconnects up for ever, a resumed watch was shown synced on a 2xx that an `ERROR` 410 followed, and a watch whose headers never arrived waited for ever. `LiveInformerTest` resets the informer's connections through a proxy while another client writes, and compares the store with a fresh list; it passed by hand on 9 December 2026 against k3s 1.34 and 1.37 (`docs/COMPATIBILITY.md`, note 8). No run against 1.35, 1.36 or kind is recorded | Events are applied in arrival order; the store does not compare resource versions (comparable since Kubernetes 1.35, KEP-5504) |
| YAML | `kube-kmp-yaml` decodes and emits; `Kubeconfig.fromYaml` | Nothing known |
| Conformance | `LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest` and `LiveWriteContractTest` in CI against a kind cluster of each of the four newest Kubernetes minors (`compatibility.yml`: weekly, on pushes to `main` that change the library, by hand), with pinned kind and node images from `compatibility/versions.json`; each run records its result per minor as an artifact and in its job summary. Runs by hand against all four node images passed on 7 December 2026. On GitHub the workflow passed against all four minors on 7 December 2026 for commit 091c555, the library code of 0.1.4 (run 47893698662); that commit has no `LiveExecTest`, `LivePortForwardTest` or `LiveInformerTest`. `docs/COMPATIBILITY.md` records no run on GitHub after it. By hand on k3s, not kind: the code of 0.2.0 against all four minors, and commit dd05eb7 with all six test classes against 1.34 and 1.37 (notes 6 and 8 there). No result is committed, so no cell of the matrix says "tested" | A green run on GitHub for every minor with the suite of today; results committed at a release and the matrix generated from them (`docs/COMPATIBILITY.md`, "Plan", part 2); a release workflow that calls the matrix as its gate |
| A write, an exec and a port-forward are sent once | Released in 0.5.0 (`docs/releases/v0.5.0.md`). None is sent again after any answer, a 401 or a 429 included; only an attempt whose connect failed is tried again, with the failure in `OutgoingWrite.earlierFailures`. On the OkHttp engines every request body is one-shot (`SentOnce`) and each write and upgrade has a cookie jar of its own (`SendsOnce`), so OkHttp sends none again by itself. Tested with MockEngine in `WriteSentOnceTest`; against local servers in `NoResendTest`, `SendGatesTest`, `KtorExecTest`, `KtorPortForwardTest`, `OidcNoResendTest` | "OkHttp's own resending" under "Open". The Darwin engine is compiled, not run, and NSURLSession's own resending is not controlled |
| Typed log failures | Done. `logs` types every error answer before the first line (`LogUnavailableReason`), and the kubelet's "unable to retrieve container logs for …" at the end of a 200, for example the previous log of a crash-looping container during its back-off, as `LOG_NOT_RETRIEVABLE`: `logs` always requests timestamps, strips them for callers who did not ask, and reads an answer that is nothing but `unable to retrieve container logs for <runtime>://<hex id>` (no line before it, no timestamp, no line break; runtime `[a-z][a-z0-9.+-]{0,31}`, ID `[0-9a-f]{1,128}`) as that failure; after lines the text is a line. `LiveConformanceTest` reads the previous log of a crash-looping pod (the whole log or the failure) and of a pod that crashes once | Other kubelet failures after the answer started (a missing log file, a runtime error during follow) arrive as a last line without timestamp and are not typed |
| Frozen API | Explicit API mode, `api/` dumps and `checkKotlinAbi` in every module; the API may change in any 0.x release | The freeze: from 1.0 a breaking change needs a new major version |
| Publication to Maven Central | Not published; consumers use a composite (included) build | Published with 1.0, not earlier |

Decided by the owner on 7 December 2026:

- The library is published to Maven Central with its 1.0, not earlier. Until then consumers use a composite
  (included) build.
- ~~The repository becomes public with 0.2.0, together with pock8s, after a history audit.~~ Superseded on
  8 and 9 December 2026: the repositories stay private for
  now. They go public once the major functionality is stable; that change needs the owner's explicit approval at the
  time. Since kube-kmp has its own
  versions, its 0.2.0 was released privately on 8 December 2026, built into pock8s 0.1.5. Every release so far is
  private: v0.1.0 to v0.5.0, the last one on 12 December 2026.

## Which pock8s version consumes what

| pock8s | Needs from kube-kmp |
| --- | --- |
| 0.2 Finish the browser | Access reviews as dynamic objects, which work today; the three-role comparison of M1-7 is open. The app link redirect of the OIDC login (M2-4): released in 0.2.0, `AppLinkRedirects` beside the loopback receiver; the caller chooses the redirect per login. Decided on 7 December 2026: the loopback redirect stays the default, and the app link is opt-in per cluster at `https://app.example.org/oidc/callback` |
| 0.3 Write safely | Server-side apply and dry run (M1-6): released in 0.1.4; the warnings and the `managedFields` reader in 0.4.0. YAML decoding for the editor, which exists. The writes behind `client.writer(check)`: released in 0.3.0. Shipped: pock8s 0.2.0 (the write window, risk tiers and standard actions) is built with kube-kmp 0.3.1, pock8s 0.3.0 (the YAML editor) with kube-kmp 0.4.0 |
| 0.4 Apply a manifest | Server-side apply and dry run (M1-6), as above. Shipped: pock8s 0.4.0 of 13 December 2026 is built with kube-kmp 0.5.0, which sends a write once. The row's former theme, "Into the pod", shipped early in pock8s 0.2.0 with kube-kmp 0.3.1: the exec session (M5-2), released in 0.2.0 as `KubeClient.exec` and since 0.3.0 `KubeWriter.exec`, and port-forward (M5-4) over WebSocket, released in 0.3.0, `KubeWriter.portForward` and `forwardLocalPort` |
| 0.5 CRDs with comfort | Nothing new known |
| 0.6 More clusters, more signal | Nothing new known. To be checked with M7-4: a request through the API server's service proxy |
| 0.7 Keep your setup | Nothing |
| 1.0 Release | kube-kmp 1.0 |

## Kubernetes versions

`docs/COMPATIBILITY.md` has the matrix of library versions and Kubernetes minors, the server features that decide
it, the support policy and the plan.

Decided by the owner on 7 December 2026: kube-kmp tests the four newest Kubernetes minors. Older versions are best
effort down to the floor the feature list gives: "expected", never promised. A Kubernetes version is dropped only in
a minor release of the library, and the supported range is part of the 1.0 promise.

Built: the version test matrix, `.github/workflows/compatibility.yml`, runs the live suite against one kind cluster
per supported Kubernetes minor, weekly, on pushes to `main` that change the library, and by hand.
`compatibility/versions.json` names the minors and the pins; `docs/COMPATIBILITY.md` says how to read a result.

Proposed: the matrix in `docs/COMPATIBILITY.md` is generated from the results committed at a release, rows of
released versions are frozen, and every release's notes state the tested range.

## The gate for 1.0

### The owner's rule

It holds for pock8s, poctos, kube-kmp and talos-kmp.

- Every implementation step gets an independent review.
- Before `v1.0.0` the library gets a security review, a review of the API (its ergonomics and the developer
  experience; the apps get a UX/UI review in its place) and an architecture review.
- The results are shown to the owner. There is no `v1.0.0` before all three are in and the owner has decided.

The reports go to `docs/reviews/`, beside the reviews of the first scaffold, which do not stand in for them.

### Exit criteria (proposed with the roadmap)

- Every item of "What 1.0 needs" has its acceptance test green in CI.
- The live suite passes on each of the four newest Kubernetes minors.
- Every finding of the reviews is decided by the owner: fixed, or accepted with a reason.
- The API is frozen, and kube-kmp is at 1.0 before pock8s is.

## Open

- **Versions.** kube-kmp has its own version numbers, decided by the owner: pock8s names the kube-kmp tag it is built
  with in `.github/kube-kmp-ref`, as poctos does with talos-kmp. Up to 0.1.4 the two had the same tags; pock8s 0.1.5
  is built with kube-kmp 0.2.0, pock8s 0.2.0 with 0.3.1, pock8s 0.3.0 with 0.4.0 and pock8s 0.4.0 with 0.5.0. No
  version goes public for now: the repositories stay private until the major functionality is stable, and going
  public needs the owner's explicit approval then (decided on 9 December 2026).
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
  - Open: reporting the behaviour to OkHttp. A report is a public post, so it needs the owner's explicit yes each
    time; not given, and no report has been made. Whether OkHttp's maintainers see the behaviour as a bug or as
    intended is not known.
  - Open: the Darwin engine (NSURLSession) and CIO have no such guard and rely on the check before the engine.
    Whether NSURLSession sends a request again on a device is untested; the Darwin engine has not run.
  - Open: verify the guard again at every OkHttp version bump: read the four classes above and run the tests above.
- **API questions from the review of server-side apply,** for the owner and the API review before 1.0. Not
  decided:
  - Data classes in the public API (`ApplyOptions`, `DeleteOptions`, `FieldManagerConflict`, `Patch.*`,
    `DeleteResult.*` and others): their constructors and `copy` are part of the ABI, so a new property is a
    breaking change once the API is frozen.
  - The field manager lives in four places: `WriteOptions.fieldManager`, `ApplyOptions.fieldManager`,
    `Patch.Apply.fieldManager` and `KubeClientConfig.defaultFieldManager`. With it: `ApplyOptions` is flat, where
    the options of the other writes nest a `WriteOptions`.
  - `FieldManagerConflict.time` is a `String`; an `Instant` would be the type the rest of the library uses for
    times.
  - The edit pipeline of the app: apply the edited object, or `update` with its resource version. The library
    offers both and describes what each does to the fields of others
    (`docs/integration/transport-and-client.md`, "Saving an edit"); which one pock8s uses is the app's decision.
