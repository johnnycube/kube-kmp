<!--
  The notes of the next release, 0.3.1, as changes land on main. Not tagged: the release needs the owner's go. At the
  release this file becomes v0.3.1.md and a new unreleased.md starts.
-->

# kube-kmp 0.3.1 (unreleased)

A follow-up of 0.3.0: the trust a write reports is the trust its engine really uses.

## Migrating from 0.3.0

| 0.3.0 | 0.3.1 |
| --- | --- |
| A `when (write.trust.kind)` without `else` | Add a branch for `TrustKind.UNKNOWN`, which must refuse the write. Code that compares the kind or the whole `ConnectionTrust` with a confirmed value (`write.trust == confirmed`, `write.trust.kind == TrustKind.CUSTOM_CA && ...`) needs no change: `UNKNOWN` matches no confirmed trust |
| A test that writes through `KtorKubeClient(connection, MockEngine { ... })` and expects the trust of `connection` | The trust is now `ConnectionTrust(TrustKind.UNKNOWN)`: a `MockEngine` is not an engine of kube-kmp. Test a check against the trust with a fake (`FakeKubeClient.trust`) or a factory engine |

## Changes

- **`OutgoingWrite.trust` comes from the engine.** In 0.3.0 the client worked the trust out from `connection.tls`,
  while the public constructor `KtorKubeClient(connection, engine)` accepts an engine built for other TLS settings;
  a check then saw a trust the connection did not use. Now each engine factory (`OkHttpEngineFactory`,
  `PlainHttpEngineFactory`, `DarwinEngineFactory`) records what its engine verifies when it builds it, and the client
  reads that from the engine: the trust it was built with and, for a custom CA, the SHA-256 of the DER of each
  certificate its trust manager holds as an anchor, in the bundle's order (on the JVM as the JDK read the bundle).
  This is how talos-kmp has done it since 0.3.0, hashing the anchors it trusts. Clients of `KubeClients.create` get
  their engine from the factories for `connection.tls`, so what they report does not change. `tlsServerName` likewise
  comes from the engine's server name.
- **`TrustKind.UNKNOWN`**, added after the other kinds so their ordinals stay: the client's engine was not built by
  one of kube-kmp's factories (a consumer's own engine, a `MockEngine`), so kube-kmp does not know its TLS setup; or
  an `https` server goes through the plain http engine, which accepts no certificate. A check that binds writes to a
  confirmed trust must treat it as matching nothing. Source compatibility: a `when` over `TrustKind` without `else`
  stops compiling until it has the branch; code compiled against 0.3.0 with such a `when` throws
  `NoWhenBranchMatchedException` when it meets `UNKNOWN`, which only a client on a foreign engine reports. talos-kmp's
  `TrustKind.UNKNOWN` has the same name and meaning.
- **The notes of 0.3.0 are corrected**: they said talos-kmp has "the same type with the same names". The type and its
  property names are the same, but the kinds only partly overlap: `CUSTOM_CA` and (now) `UNKNOWN` are in both;
  `SYSTEM_ROOTS`, `INSECURE_SKIP_VERIFY`, `PLAIN_HTTP` and `pinnedCaSpkiSha256` are kube-kmp's only.
- kube-kmp-client no longer depends on kube-kmp-crypto: the hashing moved to the engine factories in
  kube-kmp-transport, whose engine source sets already used it.
