# 0002: snakeyaml-engine-kmp for YAML, the platform for crypto

Date: 5 December 2026. Status: accepted, in `kube-kmp-yaml` and `kube-kmp-crypto`.

## Question

A kubeconfig is YAML, and so are the manifests an app shows and takes. The library has to read YAML that nobody vouches for, on the
JVM, Android and iOS, with the meaning kubectl gives it, and write YAML that can be pasted back into kubectl. It also needs
SHA-256 and random bytes in common code, for PKCE and for CA pins. Which libraries?

## YAML: the decision

- **Reading:** `it.krzeminski:snakeyaml-engine-kmp`, through its event API only (`Parse(settings).parse(text)`). Our own builder makes
  the `JsonElement` tree from the events, without recursion, and owns every limit, the meaning of a scalar and the text of
  the errors. The library's `Load` and `Compose` never see input, and its exceptions reach neither a caller nor a log.
- **Writing:** an emitter of our own.
- **Where:** `kube-kmp-yaml`, a module of its own, with snakeyaml-engine-kmp as an `implementation` dependency, so that no
  signature names it.

## Why not another library

Compared on 5 December 2026, in a prototype that is not in this repository:

| Library | Why not |
| --- | --- |
| `com.charleskorn.kaml:kaml` 0.104.0 | Archived. Its tree drops the quotes, so `port: "8080"` and `port: 8080` are the same. No stream of several documents. Recursive |
| `io.maryk:maryk-yaml` 0.14.0 | Misreads a stream of several documents, drops the zone of a timestamp, reads `1:20` as 80, has no limit on the size of the input. Writes `yes`, `on` and `<<` without quotes |
| `net.mamoe.yamlkt:yamlkt` 0.13.0, `com.soywiz:korlibs-serialization-yaml` | The one not maintained since 2023, the other without a stable release |
| `org.snakeyaml:snakeyaml-engine`, Jackson | JVM only |
| `Load` and `Compose` of snakeyaml-engine-kmp 5.0.0 itself | See the next table |
| A parser of our own | The scanner is the hard part, and that of snakeyaml is mature |

What hostile input did, each on a thread with a stack of 1 MiB:

| Input | `Load` | `Compose` | kaml | maryk-yaml | Events and our builder |
| --- | --- | --- | --- | --- | --- |
| Nested aliases that expand to hundreds of millions of nodes | refused | refused | refused | refused | refused, by the number of nodes they expand to |
| `&x [*x]` | stack overflow | stack overflow | refused | refused | refused: an anchor counts once its node is closed |
| 10,000 nested sequences | stack overflow | stack overflow | stack overflow | refused at 128 | refused at the depth limit, without recursion |
| `server:` twice in one cluster | refused, message shows input | accepted, the last wins | refused | refused | refused |
| A syntax error on the line of a token | message shows the line | message shows the line | message shows the line | refused | refused, with line and column and no input |
| `!!python/object/apply:os.system` | refused | accepted | accepted | refused, message shows the tag | refused: core tags only |
| 50 MB in 20 documents | read, the limit is per document | read | refused | refused | refused before the parser starts |

Events and our builder read a stream of 135 KiB in 6 ms at best on a desktop JVM, `Compose` the same in 7 ms. JSON is about ten
times faster than YAML. Android and iOS were not measured.

## What a scalar means

kubectl reads YAML through go-yaml v2: YAML 1.1, then JSON. That is what the author of a kubeconfig or a manifest meant, so it
is the default (`YamlSchema.KUBERNETES`): `yes` and `on` are true, `0644` is 420, `<<` merges, a timestamp stays text. The
fixtures in the tests of `kube-kmp-yaml` were made with kubectl v1.37.3. `YamlSchema.CORE` is YAML 1.2, for what is not of
Kubernetes. On purpose different from kubectl:

- A key that comes twice is an error. A kubeconfig whose second `server:` wins without a word could smuggle in another server.
- An integer beyond 64 bits keeps its digits, and a key keeps its text (kubectl makes `"true"` of a key `on`).
- A tag that is unknown or custom is refused.

An error has a line, a column and a fixed reason, never a piece of the input and never a cause: the line of a syntax error may hold
a token.

## Why an emitter of our own

The text is meant to be pasted back into kubectl. `Dump` of snakeyaml-engine-kmp and kaml at its best setting leave `yes`,
`on` or a timestamp without quotes, which kubectl then reads as something else; maryk-yaml leaves `<<` so. None of them
escapes characters that reorder or hide text.

- The layout is kubectl's: block style, two spaces, sequences in a mapping not indented. The order of keys is the server's, or
  sorted as `kubectl get -o yaml` prints them.
- A string is quoted when a YAML 1.1 or 1.2 reader could take it for anything else.
- Control characters, bidirectional controls and zero-width characters are always escaped. What a cluster serves is not trusted, and a
  reader must see what is there.
- Not taken from kubectl: folding at 80 columns, and rounding of large integers.
- What it writes reads back to the same tree under both schemas.

It does not mask Secrets: whoever shows one masks the tree before it is written as text.

## Crypto: the decision

No crypto library. `Sha256` and `SecureRandomBytes` are interfaces, and `kube-kmp-crypto` implements them with what each platform has:
`MessageDigest` and `SecureRandom` on the JVM and Android, CommonCrypto and `SecRandomCopyBytes` on iOS. Common code takes them as
parameters, so tests can use fakes.

- `dev.whyoleg.cryptography` 0.6.0 works on all three, but would bring several dependencies for two small functions, and it reads no
  certificates.
- The library ships the implementations, and does not leave them to its users: a wrong one, `kotlin.random.Random` for
  instance, is a security fault.

A CA pin is the SHA-256 of the certificate's SubjectPublicKeyInfo. iOS has no call that returns it, so `Spki` walks the DER of the
certificate in common code, the same on every platform. It gives the bytes that the JDK gives for RSA, P-256 and Ed25519
keys. It refuses malformed or oversized DER and checks no signature: whether a certificate is trusted is for the platform to
say.

## What follows

- YAML only through `KubeYaml`. The limits are in `YamlLimits`, with presets for a kubeconfig, for manifests and for small files.
- `Kubeconfig.fromYaml` maps a YAML error to a `KubeconfigException` with its line and column.
- Whether snakeyaml-engine-kmp is raised or replaced is no matter of the API.
- Not done: the common tests have not run on iOS, and no fuzzer has run against the reader.
