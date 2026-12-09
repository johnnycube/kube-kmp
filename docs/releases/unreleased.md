<!--
  The notes of the next release, 0.3.1, as changes land on main. Not tagged: the release needs the owner's go. At the
  release this file becomes v0.3.1.md and a new unreleased.md starts.
-->

# kube-kmp 0.3.1 (unreleased)

A follow-up of 0.3.0: the trust a write reports is the trust its engine really uses. It includes a security fix
for apps that bind writes to a confirmed CA on the JVM.

## Security

- **A JVM engine could trust a certificate the write's trust did not list.** In 0.3.0 the client hashed the CA
  bundle's `CERTIFICATE` blocks with `Spki.certificatesFromPem`, while the OkHttp engine built its trust manager from
  every certificate the JDK reads, which also takes blocks labelled `X509 CERTIFICATE` or `TRUSTED CERTIFICATE` and
  `PKCS7` blocks. For a bundle with such a block, an app that hashed the confirmed PEM with `Spki` too (as pock8s
  does) saw a matching `OutgoingWrite.trust` and admitted the write, while the engine also accepted servers signed by
  the extra certificate. 0.3.1 reports the anchors the engine's trust manager really holds, so such a write now shows
  more digests than were confirmed and a whole-list check refuses it.

## Migrating from 0.3.0

| 0.3.0 | 0.3.1 |
| --- | --- |
| A `when (write.trust.kind)` without `else` | Add a branch for `TrustKind.UNKNOWN`, which must refuse the write. Code that compares the kind or the whole `ConnectionTrust` with a confirmed value (`write.trust == confirmed`, `write.trust.kind == TrustKind.CUSTOM_CA && ...`) needs no change: `UNKNOWN` matches no confirmed trust |
| A test that writes through `KtorKubeClient(connection, MockEngine { ... })` and expects the trust of `connection` | The trust is now `ConnectionTrust(TrustKind.UNKNOWN)`: a `MockEngine` is not an engine of kube-kmp. Test a check against the trust with a fake (`FakeKubeClient.trust`) or a factory engine |
| An `EnginePool` over a consumer's `EngineFactory` that wraps or decorates the engine of a kube-kmp factory (a delegating engine, or an engine built anew from its parts) | Its clients' writes report `TrustKind.UNKNOWN`, so a check bound to a confirmed trust refuses them. Return the factory's engine object itself (passing it through, as a factory that only records what it built does, keeps the trust) |
| A JVM CA bundle with blocks the JDK reads but `Spki` does not (`X509 CERTIFICATE`, `TRUSTED CERTIFICATE`, `PKCS7`) | `caCertificatesSha256` lists their certificates too, since the engine trusts them; a check that hashes the confirmed PEM with `Spki` refuses such writes. Confirm and store a bundle of `CERTIFICATE` blocks only |

## Changes

- **`OutgoingWrite.trust` comes from the engine.** In 0.3.0 the client worked the trust out from `connection.tls`,
  while the public constructor `KtorKubeClient(connection, engine)` accepts an engine built for other TLS settings;
  a check then saw a trust the connection did not use. Now each engine factory (`OkHttpEngineFactory`,
  `PlainHttpEngineFactory`, `DarwinEngineFactory`) records what its engine verifies when it builds it, and the client
  reads that from the engine: the trust it was built with and, for a custom CA, the SHA-256 of the DER of each
  certificate its trust manager holds as an anchor, in the bundle's order (on the JVM as the JDK read the bundle).
  This is how talos-kmp has done it since 0.3.0, hashing the anchors it trusts. `tlsServerName` likewise comes from
  the engine's server name. A client of `KubeClients.create` over `KubeEngines.platformDefault()`, or over pools whose
  factories return the factories' engines themselves, reports what 0.3.0 reported, with two exceptions: a JVM bundle
  with blocks only the JDK reads lists more certificates (see Security), and a pool whose factory wraps or decorates
  the engine reports `UNKNOWN`.
- **The record is a snapshot.** A Ktor engine's configuration is public and mutable, and Ktor builds the OkHttp
  clients from it lazily. Code that changes an engine of kube-kmp's factories after it was built
  (`OkHttpConfig.preconfigured`, `webSocketFactory`, `config { }`) changes what it verifies and drops the fence of
  `SendGates`, while the recorded trust still names what the factory built. kube-kmp cannot detect it (Ktor keeps
  `config { }` in an internal field); never reconfigure such an engine. The guide, the KDoc of `EngineTrust`,
  `OkHttpEngineFactory` and `SendGates` say so.
- **`TrustKind.UNKNOWN`**, added after the other kinds so their ordinals stay: the client's engine was not built by
  one of kube-kmp's factories (a consumer's own engine, a `MockEngine`), so kube-kmp does not know its TLS setup; or
  an `https` server goes through the plain http engine, which accepts no certificate. A check that binds writes to a
  confirmed trust must treat it as matching nothing. Source compatibility: a `when` over `TrustKind` without `else`
  stops compiling until it has the branch; code compiled against 0.3.0 with such a `when` throws
  `NoWhenBranchMatchedException` when it meets `UNKNOWN`, which a client reports on a foreign engine (one a consumer
  built, wrapped or decorated) and for an `https` server through the plain http engine. talos-kmp's
  `TrustKind.UNKNOWN` has the same name and meaning.
- **The notes of 0.3.0 are corrected**: they said talos-kmp has "the same type with the same names". The type and its
  property names are the same, but the kinds only partly overlap: `CUSTOM_CA` and (now) `UNKNOWN` are in both;
  `SYSTEM_ROOTS`, `INSECURE_SKIP_VERIFY`, `PLAIN_HTTP` and `pinnedCaSpkiSha256` are kube-kmp's only.
- kube-kmp-client no longer depends on kube-kmp-crypto: the hashing moved to the engine factories in
  kube-kmp-transport, whose engine source sets already used it.
