<!--
  Draft for the next release. Rename to v<version>.md when the release is cut.
-->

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
