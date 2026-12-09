<!--
  Draft for the next release. Rename to v<version>.md when the release is cut.
-->

## Added

- **`kube-kmp-writes`, the write API.** A new artifact with `KubeWriter` (the seven writes that were members of
  `KubeClient`, with the same signatures), `SendCheck`, `OutgoingWrite`, `WriteKind` and the opt-in marker
  `KubeWriteApi`.
- **`client.writer(check)`**: the writes of a client, over the same session, the same credentials and their refresh
  and the same TLS settings as its reads; no second login and no second client. The check is asked right before each
  attempt of a write leaves, after the client's own waits and before every WebSocket upgrade, with exactly what is
  about to leave, and a refusal ends the call with nothing sent. `writer()` without a check allows every attempt, as
  0.2.0 did. A `KubeClient` of its own writes as a `KubeWriterProvider` (`@InternalKubeKmpApi`). On the OkHttp
  engines, which queue calls past 256 per host, the check is asked once more where the write leaves the queue, so a
  write never leaves after its check turned false while it waited. A check that throws an `Error` is not a refusal:
  the error propagates, and nothing is sent.
- **A run-time fence on the OkHttp engines**: a request of a `KtorKubeClient` leaves them only as a read (a GET
  without `Upgrade`, or a POST of a self-subject review) or through the writer, whatever code built it. Darwin, the
  CIO engine of plain http clusters and other engines have none.
- **`KubeClient.review(resource, body)`** with `ReviewResource`: the three self-subject reviews (access, rules, who
  am I) that a read-only client needs, the one POST of a read.
- **`KubeException.NotSent`** with `NotSentReason`: the caller's check stopped a write, and nothing was sent; the
  failures of the attempts before are its suppressed exceptions. A fifth case of the sealed class: an exhaustive
  `when` over `KubeException` needs a branch for it. `RetryPolicy` never retries it, and a local port forward ends
  with it.
- **`FakeKubeClient` writes through its writer**, which asks the check once per attempt before the attempt is
  recorded; `server` names the server its checks see, `setReview` scripts `review`, and `Verb.REVIEW` records it.
  `throttleNext(verb, attempts)` answers attempts with 429, which the fake tries again as the client does, asking the
  check again. The client's writer and the fake's are held to one contract of the check.

## Changed

- **Breaking: `RawGet` reads only.** A path with a segment `exec`, `attach`, `portforward` or `proxy`, given as segments
  or as an `ObjectRef`, is refused with `IllegalArgumentException`: those reach into a pod or a node, where a GET can
  change things. An object of one of these names is read with `get`. A consumer that read node or pod metrics through
  the `proxy` subresource needs another way.
- **Breaking: `KubeClient` reads only.** `create`, `update`, `patch`, `delete`, `deleteCollection`, `exec` and
  `portForward` moved to `KubeWriter`: `client.create(...)` becomes `client.writer().create(...)`, or
  `client.writer(check).create(...)` with a check. `serverSideApply`, `execAndCollect` and `forwardLocalPort` are
  extensions of `KubeWriter` now. kube-kmp-client depends on kube-kmp-writes with `implementation`, so a module that
  writes declares kube-kmp-writes itself and opts in to `KubeWriteApi`; a module that only reads needs neither.
- **The body of a request is sent as the exact bytes a write's check saw**, a byte array instead of Ktor's text
  content; the bytes and the `Content-Type` header are the same as before.

- **The option and result types of the writes are in `kube-kmp-core` now**, with their package and names:
  `Patch`, `DeleteResult`, `DeleteCollectionResult`, `ListOptions`, `WriteOptions`, `CreateOptions`, `UpdateOptions`,
  `PatchOptions`, `DeleteOptions`, `Preconditions`, `FieldValidation`, `PropagationPolicy`, `ResourceVersionMatch`.
  kube-kmp-client exports kube-kmp-core with `api`, so imports and JVM and klib signatures are unchanged. The package
  `io.github.johnnycube.kubekmp.client` is now split across the two artifacts, which matters only to a consumer on the
  Java module path.
- **A close by the owner while the loopback receiver waits now fails the wait with `IllegalStateException`.** As
  `AppLinkRedirects` does, `LoopbackRedirectReceiver.awaitCallback` ends with `IllegalStateException("The redirect
  receiver was closed")`, no longer with an internal `IOException`. The `RedirectReceiver` contract now says so.

## Fixed

- **A write is no longer sent twice when its connection breaks.** The OkHttp engines kept OkHttp's
  `retryOnConnectionFailure`, which Ktor's OkHttp engine also turns on over a preconfigured client. When a connection
  broke after the server had read a request, OkHttp sent the request again on a new connection, POST, PUT, PATCH and
  DELETE included, below the client's `RetryPolicy`, which refuses to retry them. An applied create then came back as
  409 `AlreadyExists` and an applied delete as 404 `NotFound`, a create with `generateName` made two objects, and a
  JSON patch that appends to a list was applied twice. The OIDC token request ran on the same engines, so a refresh
  could be sent twice too, and a provider that rotates refresh tokens answers the second with `invalid_grant`. Now the
  engines never send a request again on their own: such a write fails with `TransportFailure.ConnectionLost`, and the
  server may have applied it, so read before you repeat it. Reads are unaffected: a GET on a pooled connection that
  the server had closed fails once with `ConnectionLost` and `RetryPolicy` sends it again; a watch or a log is sent
  again the same way, but only when no answer had arrived. The CIO engine of plain http clusters never resent a
  request, and now has a test that says so. The Darwin engine on iOS is not covered: whether NSURLSession resends a
  write on a reused connection is not verified.
- **An exec or port-forward after a refused one no longer fails as a lost connection.** The API server answers an
  exec into a stopped container with a 500 ("container not found") and then closes the connection without
  `Connection: close`. OkHttp kept that connection for the next upgrade, which failed before its answer with
  `ConnectionLost`, and since OkHttp no longer sends anything again on its own, nothing repeated it. Found by
  `LiveExecTest` against k3s 1.37. The WebSocket client of the OkHttp engines now keeps no idle connection; an
  upgrade that succeeds takes its connection anyway.
- **A Table informer with `useWatchList` now syncs.** In Table form the API server puts the
  `k8s.io/initial-events-end` annotation of the bookmark that ends the initial events only on the row's object, and
  gives the Table a resource version of its own. `TableWatchDecoder` read the Table's metadata, never saw the end and
  the informer never showed synced. It now reads the row's object first. Found by `LiveInformerTest` against k3s 1.37.
  Informers without `useWatchList` (the default) were not affected.
- **A cancelled OIDC login no longer keeps its loopback port.** `LoopbackRedirectReceiver.awaitCallback` closed its
  listener from a coroutine that never ran when the caller was cancelled before it was first dispatched; the blocking
  `accept()` then waited forever and the port stayed bound. Cancellation and the timeout now close the listener, and
  the connection being served, on the cancelling thread, whatever the caller's dispatcher. A client that sends its
  request head a byte at a time is cut off after `READ_TIMEOUT` in total, not per read.
- **The informer no longer relists in a loop, nor shows stale data as current.** A server that answered every watch
  with 410 got relists at once, in a loop: the backoff now resets only when a watch delivers an event or bookmark, or
  stays open for a minute, not when a list works. A 429 on a watch now leads to the same watch again after the backoff
  or `Retry-After` (at most the backoff's maximum), not to a relist. The first 410 since the last event relists at
  once even after other failures. Informers refused together with 403 or 404 retry at jittered times, not in step.
  A resumed watch counts as synced a second after the server answered it (`WatchOpenListener`), not at once: the
  watch cache may answer a too old version with 200 and then an `ERROR` event with 410. A quiet collection on a
  server without bookmarks no longer counts reconnects up for ever; on a server that sends bookmarks, a silent watch
  is a dead connection and shows reconnecting.
- **A watch over a dead connection no longer waits for ever.** `watch` and `watchTable` fail with `Timeout(READ)` when
  the response headers do not arrive within `Timeouts.read`; the watch idle timer only covers the body. Such a watch
  is not sent again by the client; an informer watches or lists again after its backoff.
