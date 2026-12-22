# kube-kmp architecture review

Independent architecture review of the first version of the library, with five modules, 5 December 2026.
Read-only review of every `commonMain` source of the five modules, the tests, build files, CI,
the contributor guide of the time, and the parts of the first consumer's specification and plan that concern the library.
Decisions taken on each finding are recorded in `docs/decisions/`.

Verdict: the pure parts are sound, but `KubeClient` is not yet a basis for the REST verbs. It has no way to plug
in credentials or TLS, no error model beyond API status, and no answer for live Table lists. Findings
1, 2, 5, 6 and 7 must be settled before work starts on the REST verbs, discovery or the informer.

## Findings

1. **Critical: no credential or auth-injection port, and no 401 hook.** `KubeClient.kt:63`, `OidcSession.kt:92`.
   The spec's `CredentialSource` does not exist. Fix: a `CredentialSource` port in a module both auth and
   client may use (`credentials()`, `onUnauthorized(rejected)`), sealed `Credentials`
   (`Bearer`, `None`, `LoginRequired`, `Unavailable`). Client contract: attach before every request, on 401
   call `onUnauthorized` once and retry once, never loop. Adapters: static token, OIDC, anonymous.
2. **Critical, owner decision: no per-cluster transport or TLS SPI; the model cannot represent non-exportable
   keys.** `CredentialPlanner.kt:13`. Needs `TlsConfig(caCertificates, serverName, pinnedCaSha256,
   insecureSkipVerify, clientIdentity)` with `ClientIdentity` as an opaque platform handle, an engine factory
   and a typed "CA changed" failure. Options: (a) `ClientIdentity` interface implemented by the app per
   platform, (b) library owns keystore import, (c) PEM-only for v0.1.0.
3. **High: the OIDC rotation guarantee breaks under cancellation.** `OidcSession.kt:134-150`. Refresh and save
   run in the caller's coroutine; cancelling after rotation but before save loses the new refresh token.
   `TokenEndpoint` has no exception contract; mutex held across I/O without a timeout. Fix: non-cancellable
   critical section with a timeout, map non-cancellation exceptions to `TransientFailure`, add a cancellation test.
4. **High: secrets leak through `toString` of public data classes.** `TokenSet`, `RefreshResult.Success`,
   `SessionResult.Valid`, `CredentialPlan`, `UserEntry`. Fix: redacting `Secret` value type and a test.
5. **High, owner decision: live Table lists are not representable.** No Table watch, no `includeObject`.
   Options: (a) `watchTable()` with Table Accept header and a `TableStore` (recommended), (b) re-fetch rows
   on object watch, (c) client-side printer columns.
6. **High: the error model is only `KubeApiException`.** Fix: sealed `KubeException` with `Api(status)`
   (plus 429, 409, 422, server timeout, retry-after, typed details), `Unauthenticated`, `Transport(kind)` with
   `Tls`, `CaChanged`, `Timeout`, `Unreachable`, and `Decode`. Never wrap `CancellationException`.
7. **High: the informer contract is undefined.** No sync state, backoff, relist on 410, continue-token
   expiry. `ResourceStore` takes the RV from every object (wrong for initial events), copies O(n) per event,
   `replace()` returns no diff, nameless objects collide. Fix: `Informer` + `InformerState` as a pure state
   machine, conflated snapshots, explicit RV tracking.
8. **High: discovery is incomplete.** Only the first version per group indexed; legacy `APIGroupList`
   silently gives an empty index; stale or failed groups invisible; no refresh/ETag; subresource verbs dropped.
9. **Medium-high: `listTable` throws on servers that answer with a plain list.** Synthesize a minimal table.
10. **Medium: the watch parser throws on unknown event types; bookmarks drop the initial-events-end
    annotation.** Owner decision on in-stream `ERROR`: emitted event (today) or flow failure (recommended).
11. **Medium, owner decision: public JSON helpers and HTTP plumbing in core.** Options: opt-in internal
    annotation, duplicate internally, or a deliberate dynamic-access API on `KubeObject` (recommended, plus
    opt-in for path and query plumbing).
12. **Medium, owner decision: binary compatibility of public data classes and interface methods.** Recommend
    per-verb options objects now, accept churn elsewhere until 1.0.
13. **Medium: namespace and scope are not modelled; invalid paths are easy to build.**
14. **Medium: missing surface:** update (PUT), deleteCollection, `serverVersion()`, raw request, `close()`,
    field manager and validation, delete preconditions; `delete` return type is wrong.
15. **Medium: no contract for timeouts, retries, cancellation, cold flows, backpressure.** Add `KubeClientConfig`.
16. **Medium: `ListOptions` mixes list and watch; lacks `resourceVersionMatch`, `sendInitialEvents`, paging helpers.**
17. **Medium: OIDC expiry is taken from `expires_in` but the bearer is the ID token.** Read `exp`.
18. **Medium: OIDC single flight only per manager instance; failure paths storm the token endpoint.**
19. **Medium, owner decision: module boundaries for the Ktor work.** Recommend a transport module owning
    engines and TLS, with the Ktor `KubeClient` in `kube-kmp-client`.
20. **Medium: kubeconfig file references are dropped silently.** Report them so import can ask for the files.
21. **Medium: iOS targets are never compiled in CI.** Add a macOS job.
22. **Low-medium: `KubeObject` accessors recompute on every access.** Use lazy values.
23. **Low: short-name ambiguity is hidden.** Add `resolveAll`.
24. **Low: API hygiene.** `GroupVersion.parseOrNull`, `EpochClock` duplicates `kotlin.time.Clock`,
    `remainingItemCount`, missing KDoc, no binary-compatibility validation.
25. **Low: spec drift.** Module names, informer store location, `CredentialSource`, ETag, logs, access reviews.

## Missing pieces for v0.1.0

Transport and TLS SPI; `CredentialSource` with token, certificate and OIDC adapters and 401 retry-once;
OIDC over HTTP (discovery, code exchange, refresh) with cancellation-safe refresh; Ktor `KubeClient`
(get, list with paging, `listTable` with fallback, watch, `serverVersion`, `close`, config); discovery cache;
Table watch with `TableStore` and an `Informer` with sync state; sealed `KubeException`; redacted secrets;
kubeconfig YAML parsing and file-reference reporting; `kube-kmp-testing` with a fake client and MockEngine
contract tests; a macOS CI job.
