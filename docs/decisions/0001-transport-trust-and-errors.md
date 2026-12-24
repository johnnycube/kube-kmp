# 0001: Transport, trust and errors of the first version

Date: 5 December 2026. Status: accepted. Later records changed parts of it, such as the API that can grow
([0004](0004-api-that-can-grow.md)), and 0.3.0 added a fifth kind of `KubeException`, `NotSent`.

## Question

The first version had the pure parts: the object model, the watch parser, the kubeconfig, the OIDC session. Before a client could
send anything, it had to be settled where the connection and its credentials live, what an imported kubeconfig may decide,
what a hostile server can do to an app, and how a failure is told.

## Modules

- New `kube-kmp-transport`: HTTP engine creation per cluster, TLS trust, `CredentialSource`, size and time
  limits, transport errors. `kube-kmp-client` holds the Ktor `KubeClient`. `kube-kmp-stream` depends on
  transport so logs, exec and port-forward share auth and TLS.

## Security

- Path segments are validated, not only encoded: empty, `.`, `..`, `/`, `%` and control characters are
  rejected; namespaces are DNS-1123 labels; an empty namespace is an error.
- Secrets (tokens, keys, passwords, client secrets, PKCE verifier) use a type whose `toString` is redacted.
- `TlsTrust` is sealed: `SystemRoots`, `CustomCa`, `Pinned` (CA SPKI SHA-256), `InsecureAcknowledged`
  (never built from a kubeconfig). A kubeconfig CA replaces system roots for that cluster only.
- Client certificate keys are opaque `ClientIdentity` handles implemented by the consumer per platform.
- OIDC: one session manager per identity per process (registry); refresh plus save are not cancellable and
  have a timeout; expiry from the ID token `exp`; a needs-re-authentication state stops refresh storms;
  `PendingAuthorization` validates state (constant time), `iss`, single use and a TTL; ID token claims are
  validated; subject must not change on refresh; authorization URLs reject reserved extra parameters and
  non-https endpoints; tokens younger than 30 s are not refreshed on a 401.
- An identity is bound to an allow-list of servers. The library exposes the binding; the consumer asks the
  user before adding a server.
- Kubeconfig: file references are reported, never read; `proxy-url` is reported as unsupported; skip-verify
  together with CA data is rejected; server and issuer URLs must be https without userinfo, query or
  fragment, except an explicit consumer opt-in for http servers without credentials; duplicate names are
  rejected; exec flags follow pflag semantics; cloud plugin users are reported unsupported until cloud login.
- Hostile servers: limits on body size, watch line length, WebSocket frame size and JSON depth; deep
  equality is not used for change detection.

## API

- Sealed `KubeException`: `Api(status)`, `Unauthenticated`, `Transport(kind)`, `Decode`. Never wraps
  `CancellationException`.
- Table watch with `includeObject=Object`, slimmed on receipt. An in-stream watch `ERROR` fails the flow.
- JSON plumbing is internal or behind `@InternalKubeKmpApi`. Per-verb option objects. ABI churn accepted before 1.0.
