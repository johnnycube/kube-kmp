# kube-kmp security review

Independent security review of the first version of the library, 5 December 2026. Read-only review of all five
modules, CI, wrapper and the spec sections on authentication and security. Decisions taken on each
finding are recorded in `docs/decisions/`.

## Findings

1. **Critical, owner decision: an untrusted kubeconfig chooses both the cloud-token audience and the server
   that receives the token.** `CredentialPlanner.kt:83-139`. AKS `--server-id`/`--client-id` (e.g. the Azure
   CLI client pre-consented to ARM or Graph), GKE `cloud-platform` tokens and EKS presigned STS tokens can all
   be sent to `server: https://attacker`. Options: (a) cloud credentials only for clusters found by cloud
   discovery, (b) audience allow-list plus blocking confirmation per (credential, server host), (c) both.
2. **Critical, owner decision: OIDC identity sharing hands an existing session to any server named in an
   imported kubeconfig.** `OidcIdentity.key` is issuer|clientId|scopes, all public. A crafted import
   reuses the victim's session and sends the ID token to the attacker; a legacy `auth-provider: oidc` entry
   with tokens can overwrite a real session. Options: (a) per-(identity, server) consent on first use,
   (b) sharing only within one import batch or manual login, (c) no sharing for imported configs.
3. **High: path segments are encoded, not validated.** `ResourcePaths.kt`. `.`/`..` pass unencoded and
   OkHttp normalises dot segments, so a delete of `..` becomes a delete-collection; `%2F` decoding proxies;
   `""` namespace means "all". Fix: reject empty, `.`, `..`, `/`, `%`, control chars; validate DNS-1123;
   typed exception; encode everything outside `[A-Za-z0-9-._~]`.
4. **High: cancelling the caller during a refresh loses a rotated refresh token.** Run refresh plus save in a
   manager-owned or non-cancellable scope with a timeout; test it.
5. **High: single flight is per manager instance, not per identity.** Add a process-wide
   `OidcSessionRegistry`; internal constructor; test with two clusters.
6. **High: secrets leak through data-class `toString`.** Includes `PkceChallenge.verifier`,
   `UnsupportedExec` args and `ExecConfig.env`. Fix: `Secret` type with redacted `toString`, redact flag and
   env values for display, strip control and bidi characters, tests.
7. **Medium-high: expiry from `expires_in`, not the ID token's `exp`.** Use `min(exp, now + expires_in)`,
   nullable `expires_in`, clamp to [30 s, 24 h], skew `min(60, lifetime/2)`.
8. **Medium: `MISSING_ID_TOKEN` refreshes on every call.** Persist a needs-re-auth marker.
9. **Medium: no validation surface for state, nonce, `iss` or the ID token.** Add `PendingAuthorization`
   with `validateCallback` (constant-time state, RFC 9207 `iss`, single use, TTL ≤ 10 min) and
   `IdTokenClaims.validate`; enforce subject equality on refresh; `randomToken` requires ≥ 16 bytes.
10. **Medium: authorization URL construction trusts its inputs.** Reject reserved `extraParameters`, require
    https without fragment, discovery `issuer` must equal the configured issuer, always include `openid`.
11. **Medium: one 401 from any cluster forces a refresh of a shared identity.** Do not refresh tokens younger
    than 30 s, rate-limit per identity, take status from the HTTP status line.
12. **Medium: deeply nested JSON crashes the app** through recursive `equals`/`hashCode`/renderers. Depth and
    element limits at parse time; compare by uid + resourceVersion.
13. **Medium: nothing bounds sizes from a hostile server.** Body, watch line, WebSocket frame, store size,
    default page limit.
14. **Medium, owner decision: TLS trust is raw primitives.** Add sealed `TlsTrust` (`SystemRoots`,
    `CustomCa`, `Pinned`, `InsecureAcknowledged` never from import). Reject skip-verify with CA data. Report
    `proxy-url` as unsupported. Pin target: (a) CA SPKI, (b) leaf SPKI, (c) CA plus warning on leaf change.
15. **Medium: server and issuer URLs are not validated.** Require https, reject userinfo, query, fragment;
    keep base path and append, never resolve.
16. **Medium: cloud parameters will be interpolated into hostnames.** Validate region, tenant, environment, ARN.
17. **Low-medium: parse exceptions carry raw input, including Secret data, into logs.**
18. **Low: exec-flag and kubeconfig parsing differ from pflag and client-go.** Last flag wins, stop at `--`,
    reject duplicate names.
19. **Low, owner decision: logout leaves offline refresh tokens valid.** (a) keep `offline_access`, revoke on
    logout (RFC 7009), (b) offline access opt-in, (c) as is.
20. **Low: the identity key is ambiguous.** Canonical length-prefixed encoding; normalise issuer.
21. **Low: the watch parser throws on unknown frames.**
22. **Low: short-name resolution differs from kubectl** (a CRD plural `po` beats the core short name).
23. **Low: the channel codec does not check the negotiated protocol.**
24. **Low: private key PEM held in immutable Strings.**
25. **Low: supply chain.** Wrapper jar of unknown provenance, no `distributionSha256Sum`, no dependency
    verification, CI without `permissions:`, actions pinned by tag.

## Requirements the Ktor transport must meet

TLS and trust
1. Verification always on. No trust-all path except `TlsTrust.InsecureAcknowledged`, user-created, never on
   production, never from import.
2. Kubeconfig CA data replaces system roots for that cluster only; never global.
3. No user-installed CAs in the network security config by default.
4. `tls-server-name` is used for verification and SNI, never by disabling hostname verification.
5. IP-address servers are verified against IP SANs.
6. The pin is checked on every connection, including WebSocket upgrades and reconnects; a change blocks
   until the user confirms.
7. One engine and connection pool per distinct (trust, client certificate) configuration.
8. A client certificate is presented only to its own cluster.
9. WebSockets use the same TLS configuration as REST.

Requests and credentials
10. Redirects off for API, discovery, OIDC discovery and token calls; never forward `Authorization` across
    origins; never downgrade to http.
11. Never attach credentials to `http://`.
12. Never resolve file paths from imported kubeconfigs.
13. Append `ResourcePaths` to the server base path; never resolve. All query parameters via `withQuery`.
14. Status from the HTTP status line. At most one `onUnauthorized` per request, rate-limited.

Limits
15. Connect, read and request timeouts (including the token endpoint); maximum body size; maximum watch line;
    WebSocket `maxFrameSize`; JSON depth and element limits before building `KubeObject`.

Logging and errors
16. No HTTP logging above INFO in release; always sanitise `Authorization`, `Cookie`, `Proxy-Authorization`,
    `X-Remote-*`; never log bodies.
17. Exceptions crossing the library boundary carry no bodies, headers or tokens.

Streaming
18. Abort a WebSocket session whose negotiated subprotocol was not offered.
19. Port-forward listeners bind to `127.0.0.1` only.
20. Treat the bearer subprotocol header as a secret in logs.

OIDC wiring
21. Refresh plus save in a manager-owned, non-cancellable scope; one manager per identity per process.
22. PKCE verifier, state and nonce in memory or vault only, never in a saved-state Bundle; single use with TTL.
23. The loopback redirect fails closed if the port cannot be bound and checks state before the code.
24. Close sockets in `finally`; never swallow `CancellationException`.
