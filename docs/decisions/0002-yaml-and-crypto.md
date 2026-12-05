# 0002: YAML library and crypto library (spike M0-5)

Date: 5 December 2026. Status: accepted, implemented in `kube-kmp-yaml` and `kube-kmp-crypto` (and
`Kubeconfig.fromYaml` in `kube-kmp-config`). Deviations from the proposal below are listed under "Implementation".
Inputs: `docs/decisions/0001-review-decisions.md`, `docs/reviews/2026-12-05-security-review.md` (findings 12, 13,
17), the app's spec (kubeconfig import by paste and QR, descriptors, YAML viewer M3-7, descriptor errors
with line and reason M6-1, PKCE, CA pinning, backup crypto).
Prototype code: `spike-yaml/`, `spike-yaml-kaml/`, `spike-crypto/` on branch `spike/m0-5-yaml-crypto`. All of it is
spike code: no explicit API, no KDoc polish, to be rewritten into the modules proposed below, not moved.

## Decision

**YAML parsing:** `it.krzeminski:snakeyaml-engine-kmp:5.0.0`, used **only through its event API**
(`Parse(settings).parse(text)`), behind our own adapter that builds the `JsonElement` tree iteratively and owns
every limit, the scalar schema and the error messages. The library's `Load` and `Compose` APIs and its own
exceptions must never see untrusted input or reach a log.

**JSON tree to YAML text:** our own emitter (about 200 lines, prototype `KubeYamlEmitter`). No library emits
`kubectl get -o yaml` style correctly.

**Placement:** a new module `kube-kmp-yaml` in this repository (depends on kotlinx-serialization-json, with
snakeyaml-engine-kmp as an `implementation` dependency so it never appears in the public API). `kube-kmp-config` and
the app (descriptors, manifests, YAML viewer) use it.

**Crypto for kube-kmp:** no crypto library. Keep the ports `Sha256` and `SecureRandomBytes`; kube-kmp ships tiny,
dependency-free platform implementations of them (JCA on JVM and Android, CommonCrypto and Security on iOS), plus a
common-code DER walker that extracts the SubjectPublicKeyInfo for CA pinning. `dev.whyoleg.cryptography:0.6.0` works
but buys nothing for two primitives, offers no X.509 parsing, and has no synchronous SHA-256 on WebCrypto either.

**Crypto for the app** (vault, backup export with Argon2id and AEAD) is out of this spike's measured scope; see
"App-side crypto" for the finding that cryptography-kotlin 0.6.0 has no Argon2id.

## YAML candidates

Versions checked against Maven Central `maven-metadata.xml` on 5 December 2026; repository state from GitHub.

| Candidate | Latest stable | Released | Repository | License | Verdict |
| --- | --- | --- | --- | --- | --- |
| `it.krzeminski:snakeyaml-engine-kmp` | 5.0.0 | 8 Oct 2026 | active (push 5 Dec 2026) | Apache-2.0 | **Chosen**, event API only |
| `com.charleskorn.kaml:kaml` | 0.104.0 | 18 Nov 2025 | **archived** (Nov 2025) | Apache-2.0 | Rejected |
| `io.maryk:maryk-yaml` | 0.14.0 | 16 Nov 2026 | active, part of the Maryk database | Apache-2.0 | Rejected |
| `net.mamoe.yamlkt:yamlkt` | 0.13.0 | 1 May 2023 | unmaintained | Apache-2.0 | Not prototyped |
| `com.soywiz:korlibs-serialization-yaml` | 6.0.0-alpha2 | Jun 2024 | no stable release | MIT | Not prototyped |
| `org.snakeyaml:snakeyaml-engine`, Jackson YAML | 3.2, 2.23.0 | Oct and Nov 2026 | active | Apache-2.0 | JVM only, out |
| Write our own parser | - | - | - | - | Not needed: the scanner/parser is the hard part and snakeyaml's is mature |

Why the others lost:

- **kaml**: archived; 0.104.0 is compiled against snakeyaml-engine-kmp 4.0.1 and fails at runtime with
  `NoSuchMethodError` (LoadSettings constructor) as soon as 5.0.0 is on the classpath, which is why it lives in a
  separate spike module. Its `YamlNode` tree drops the quoting style, so `port: "8080"` and `port: 8080`, `'true'` and
  `true` become the same scalar: a schemaless `JsonElement` cannot be built correctly. No multi-document streams. Its
  node reader is recursive (stack overflow on deep nesting) and its error messages embed a snippet of the input line.
- **maryk-yaml**: fails on the realistic multi-document stream (`---` after a block mapping is read as one mapping,
  "Duplicate field name apiVersion") and on a two-document kubeconfig paste; turns timestamps into `LocalDateTime`
  and drops the zone (`2024-01-01T00:00:00Z` becomes `2024-01-01T00:00`), reads `1:20` as 80, throws on integers
  beyond 64 bits, has no input size limit (a 50 MB document parsed), a fixed depth limit of 128, and messages that
  echo values. Its writer emits `yes`, `on` and `<<` unquoted and breaks multi-line strings with leading spaces.
  Its exceptions extend `kotlin.Error`, so `catch (e: Exception)` misses them.
- **snakeyaml-engine-kmp high-level APIs** (`Load`, `Compose`): the composer is recursive (stack overflow on a
  10,000-deep input and on `&x [*x]`), there is no depth limit, the size limit is per document (a stream of many
  3 MB documents passes), `Compose` accepts duplicate keys and arbitrary tags, and every `MarkedYamlEngineException`
  message carries a snippet of the offending line. The event layer has none of these problems: the parser is a state
  machine, so depth costs heap in our builder, not stack.

## Target coverage

Compiled on this Linux host with Kotlin 2.5.0 (Kotlin/Native klib cross-compilation). iOS tests compile but cannot
run without a Mac; wasmJs compiles with `-Pspike.wasm` (kept off by default so `./gradlew build` does not download
Node and yarn).

| Library | jvm (Android uses it) | iosArm64 | iosSimulatorArm64 | wasmJs | Pure Kotlin | Transitive dependencies |
| --- | --- | --- | --- | --- | --- | --- |
| snakeyaml-engine-kmp 5.0.0 | published, tests green | published, main + test klib compiled | published, main + test klib compiled | published, compiled | yes | okio 3.18.2, urlencoder-lib 1.6.0 (jar 473 KB + 392 KB + 7 KB before R8) |
| kaml 0.104.0 | published, probed | published, compiled | published, compiled | published, compiled | yes | snakeyaml-engine-kmp **4.0.1**, okio, kotlinx-serialization-core |
| maryk-yaml 0.14.0 | published, probed | published, compiled | published, compiled | published, compiled | yes | maryk-json, maryk-lib, kotlinx-datetime |
| cryptography-kotlin 0.6.0 | JDK provider, tests green | Apple provider, compiled | Apple provider, compiled | WebCrypto provider, compiled (no `hashBlocking`) | wrappers over platform crypto | kotlinx-io, cryptography-bigint/random |
| Platform ports (prototype) | JCA, tests green | CommonCrypto + Security, compiled | same, compiled | `crypto.getRandomValues` + KotlinCrypto sha2 0.8.0, compiled | yes | none (wasmJs: KotlinCrypto sha2) |

## Benchmark

JMH-free microbenchmark (`./gradlew :spike-yaml:bench`, `./gradlew :spike-yaml-kaml:probe`): one JVM per module,
60 warm-up calls, 41 measured calls, median reported; "first" is the first (cold) call; allocation per call from
`ThreadMXBean`. JDK 27, 16 CPUs, 2 GiB heap. **The host was shared with other Gradle builds (load average 17 to 38
on 16 CPUs)**, so absolute numbers are inflated and noisy; the table gives the median of the per-run medians over
five runs and the best single-run minimum. The ratios between candidates were stable across runs.

Input: a generated but realistic stream of 79 documents (a CRD with a 60-field schema, 26 Deployments with status,
Services and ConfigMaps with block scalars), 5,131 lines, 135 KiB; and the same objects as one `kind: List`
document, 5,055 lines, 145 KiB (for kaml, which cannot read streams). The JSON baseline parses the same tree as JSON.

Parse, YAML text to `JsonElement`:

| Candidate | Input | Median of medians (ms) | Best min (ms) | Alloc per call | Correct tree |
| --- | --- | ---: | ---: | ---: | --- |
| **kube-yaml** (snakeyaml-engine-kmp events + our builder) | stream | 16.0 | 6.3 | 14.3 MB | yes, equals kubectl |
| **kube-yaml** | List | 13.0 | 5.8 | 14.3 MB | yes |
| kube-yaml with source map (JSON pointer to line) | List | 12.8 | 8.5 | 15.5 MB | yes |
| snakeyaml-engine-kmp `Compose` + conversion | stream | 16.3 | 6.9 | 16.8 MB | YAML 1.2 semantics (0644 = 644) |
| snakeyaml-engine-kmp `Compose` + conversion | List | 17.0 | 7.9 | 16.8 MB | same |
| maryk-yaml | stream | fails | - | - | no |
| maryk-yaml | List | 9.9 | 4.4 | 7.2 MB | yes for this input |
| kaml (own module, snakeyaml-engine-kmp 4.0.1) | List | 21.4 | 12.8 | 16 MB | no (quoting lost) |
| kotlinx.serialization JSON, same content as JSON | JSON | 1.4 | 0.6 | 0.9 MB | baseline |

Emit, `JsonElement` of the List document to YAML text:

| Candidate | Median of medians (ms) | Best min (ms) | Alloc per call | Reads back identically (Kubernetes / YAML 1.2 schema) |
| --- | ---: | ---: | ---: | --- |
| **own emitter** (server key order) | 3.3 | 1.6 | 1.6 MB | yes / yes |
| own emitter, `sortKeys` (kubectl order) | 3.7 | 1.5 | 1.6 MB | yes / yes |
| snakeyaml-engine-kmp `Dump` | 15.3 | 9.0 | 8.6 MB | **no** / yes |
| maryk-yaml `YamlWriter` | 5.5 | 2.6 | 5.1 MB | **no** / yes |
| kaml `encodeToString` (default, everything double-quoted) | 9.1 | 5.5 | 3.0 MB | see sample |
| kaml `encodeToString` (PlainExceptAmbiguous, Literal) | 7.6 | 3.2 | 3.6 MB | **no** (`yes`, `on`, timestamps unquoted) |
| kotlinx.serialization JSON | 0.9 | 0.5 | 0.1 MB | baseline |

Reading: YAML costs about ten times JSON. A 5,000-line object parses in roughly 6 to 13 ms on a JVM desktop and
emits in 2 to 4 ms, so the YAML viewer's budget (M3-7, 5,000 lines without dropped frames) is dominated by text
layout, not by the emitter. Android ART and Kotlin/Native were not measured (no device, no Mac); expect a constant
factor of 2 to 5. Parsing belongs on `Dispatchers.Default` regardless. Cold first calls cost 13 to 90 ms (class
loading); kaml's cold call was 80 to 345 ms.

## Security behaviour

Probe: `./gradlew :spike-yaml:probe` and `:spike-yaml-kaml:probe`. Every input runs on a fresh thread with a 1 MiB
stack (Android's worker default; iOS secondary threads have 512 KiB, and on Kotlin/Native a stack overflow kills the
process instead of throwing). "Echoes input" means the exception message or its cause chain contains the token, the
attacker URL or the tag payload from the input.

| Input | snakeyaml-engine-kmp `Load`, defaults | snakeyaml-engine-kmp `Compose` | kaml 0.104.0 defaults | kaml, aliases 50 + 8 MiB | maryk-yaml 0.14.0 | **kube-yaml (proposal)** |
| --- | --- | --- | --- | --- | --- | --- |
| Billion laughs (9 levels x 9 aliases) | rejected: more than 50 collection aliases | rejected (same) | rejected: anchors disabled | rejected: alias count | rejected: 100k token budget | **rejected at line 6**: aliases expand to more than 100,000 nodes; modest alias use still works |
| `&x [*x]` | **StackOverflowError** | **StackOverflowError** | rejected: anchors disabled | rejected: unknown anchor | rejected | **rejected**: alias to an undefined anchor (anchors are registered when the node closes) |
| 10,000-deep flow sequence | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | rejected at fixed depth 128 | **rejected at depth 256** (configurable), line 1 column 257, no recursion |
| 10,000-deep flow mapping | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | rejected (128) | **rejected** (256) |
| 10,000-deep block sequence (`- - - …`) | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | **StackOverflowError** | rejected (128) | **rejected** (256) |
| Duplicate key (`server:` twice in a cluster) | rejected, **echoes input** | **accepted, last wins** | rejected, names the key | same | rejected, names the key | **rejected**: `line 7, column 5: duplicate key 'server'` (key name only, never values) |
| Syntax error on the line that holds a token | **echoes input** (snippet) | **echoes input** | **echoes input** (whole line) | same | no echo | **no echo**: `line 4, column 31: mapping values are not allowed here`, no cause chain |
| `!!python/object/apply:os.system [...]` | rejected (no constructor) | **accepted silently** | **accepted silently** | same | rejected, echoes tag | **rejected**: unsupported tag; only core tags are accepted, nothing is ever constructed |
| 50 MB single document | rejected after 0.6 s (3 MiB per-document limit) | same | rejected after 0.7 s (3 MiB per document) | rejected after 1 s (8 MiB) | **parsed in 2.5 s** | **rejected in 0 ms**, before the parser runs (whole input, all documents) |
| 50 MB stream of 20 documents of 2.5 MB | **parsed in 2.6 s** (limit is per document) | **parsed in 2.1 s** | rejected (cannot read streams at all) | same | fails (stream bug) | **rejected in 0 ms** (whole-input limit; `maxDocuments` as well) |
| Arbitrary type construction | none in the KMP port | none | none (schema-driven) | none | none | none: the output is only `JsonElement` |

The kube-yaml column is asserted by `spike-yaml/src/commonTest/.../KubeYamlTest.kt` (common code, so the same
tests are meant to run on iOS).

## Semantics

kubectl and client-go read YAML through `sigs.k8s.io/yaml`, which is go-yaml v2: YAML 1.1 resolution into
`interface{}`, then JSON. This is what a kubeconfig or manifest means to its author, so the adapter's default schema
(`Kubernetes`) reproduces it. Checked against kubectl v1.37.3 offline (`kubectl patch --local -o json`,
`kubectl config view --raw -o json`); the goldens are in `spike-yaml/src/jvmTest/resources/kubectl/` and
`KubectlParityTest` compares all 79 documents of the large stream and the multi-context kubeconfig (through the
existing `Kubeconfig.fromJson`) with kubectl's output.

| Plain scalar | kubectl | **kube-yaml `Kubernetes`** | kube-yaml `Core` (YAML 1.2) | snakeyaml `Load`, defaults | maryk | kaml (see note) |
| --- | --- | --- | --- | --- | --- | --- |
| `yes`, `on`, `y` / `N`, `Off` | `true` / `false` | `true` / `false` | strings | strings | strings | strings |
| `0777` (e.g. `defaultMode: 0644`) | 511 | 511 | 777 | 777 | 511 | 777 |
| `0o17`, `0x1F`, `0b101` | 15, 31, 5 | 15, 31, 5 | 15, 31, `"0b101"` | 15, 31, `"0b101"` | `"0o17"`, 31, 5 | 15, 31, `"0b101"` |
| `1e3`, `1_000`, `+12`, `.5` | 1000, 1000, 12, 0.5 | 1000.0, 1000, 12, 0.5 | 1000.0, `"1_000"`, 12, 0.5 | 1000.0, `"1_000"`, 12, 0.5 | 1000.0, 1000, 12, 0.5 | 1000.0, `"1_000"`, 12, 0.5 |
| `2024-01-01T00:00:00Z` | string | string | string | string | `"2024-01-01T00:00"` (zone lost) | string |
| `1:20` | `"1:20"` | `"1:20"` | `"1:20"` | `"1:20"` | 80 | `"1:20"` |
| `null`, `~`, empty | null | null | null | null | null | null |
| `12345678901234567890` | 12345678901234567000 (float64) | exact digits | exact digits | exact digits | error | exact digits |
| `.inf` | error (JSON cannot hold it) | error, line and column | error | Infinity (not JSON) | Infinity | `".inf"` |
| `"8080"`, `'true'` | strings | strings | strings | strings | strings | **8080, true** |
| `<<: {a: 1}` + `b: 2` | merged | merged, explicit keys win | literal `<<` key | merged | merged | merged |
| Duplicate keys | last wins | **error** | error | error | error | error |

Note: kaml's tree carries no types and no quoting style, so its column is the spike wrapper applying the YAML 1.2
core rules to every scalar; that guess is exactly what turns `"8080"` into a number.

Deliberate deviations from kubectl: duplicate keys are an error (a kubeconfig whose second `server:` silently wins
is a smuggling vector; the import is a security boundary); integers beyond 64 bits keep their digits; mapping keys
keep their text (kubectl turns a key `on:` into `"true"`); unknown and custom tags are rejected (go-yaml ignores
local tags). `ScalarSchema.Core` exists for content that is not Kubernetes YAML; nothing in the plan needs it yet.

Multi-document streams: kube-yaml returns every document (empty documents become `null`); anchors never cross
documents; a kubeconfig paste with two documents is reported, not merged (the import flow decides).
Line and column: 1-based, from the parser's marks, on every syntax, limit and duplicate-key error. For errors found
later by a validator on the JSON tree (descriptor schema, M6-1), `parseAllWithPositions` returns a source map from
RFC 6901 JSON pointer to line and column for about 10 % more allocation (tested in `KubeYamlPositionsTest`).

## Emitter

Own emitter, because every library got the semantics wrong for a viewer whose output users copy back into kubectl:
snakeyaml `Dump` and kaml's best configuration leave `yes`, `on`, `y`, timestamps unquoted (go-yaml reads them as
booleans), maryk leaves `<<` unquoted (becomes a merge key) and breaks block scalars with leading spaces, kaml's
default double-quotes every key and value, snakeyaml folds long lines unless told not to, and none escapes bidi or
zero-width characters.

Rules (prototype `KubeYamlEmitter`, tests in `KubeYamlEmitterTest` and `KubectlParityTest`):

- Block style, two-space indent, sequences inside mappings not indented, `- ` items inline, `{}` and `[]` for
  empty collections: kubectl's layout.
- A string is double-quoted when a YAML 1.1 or 1.2 reader could take it for anything else: bools in every 1.1
  spelling, null spellings, any integer or float form (`0777`, `1e3`, `1.20`, `0x1F`, `1_000`, `.inf`), timestamps,
  sexagesimal `1:20`, `<<`, `=`. Strings that cannot be plain because of indicators (`*`, `- x`, `a: b`, `# x`,
  leading or trailing space) are single-quoted. This matches kubectl's quoting byte for byte on the samples.
- Multi-line strings become literal blocks with `|`, `|-` or `|+` and an indentation indicator when the text starts
  with a space or a line break; strings with a line ending in a space, a `\r` or a control character are
  double-quoted with escapes instead (as go-yaml does).
- Control characters, DEL, C1, U+2028/2029, BOM, bidi controls (U+202A to U+202E, U+2066 to U+2069, U+061C) and
  zero-width characters (U+200B to U+200F) are always escaped (`"admin‮gnp.exe"`), so the viewer never shows
  invisible or reordered text (decision 0001: cluster strings are untrusted).
- Key order: the server's order by default (`kind`, `apiVersion`, `metadata`, ...); `sortKeys = true` gives
  kubectl's alphabetical order. With `sortKeys`, a real Deployment and a Secret render **byte-identical to
  `kubectl get -o yaml`** (`KubectlParityTest`; kubectl hides `managedFields`, so the test removes them too).
- Not copied from kubectl: folding at 80 columns (a viewer should not fold) and float64 rounding of huge integers.
- Every emitted document reads back to the identical `JsonElement` under both schemas, including the 5,000-line
  List and the tricky sample.
- Masking of Secret `data`, `stringData` and the last-applied annotation (decision 0001) is done by the app on the
  tree before emitting, not inside the emitter.

## Required safe configuration

The adapter is the only place that touches snakeyaml-engine-kmp. This is the whole configuration; everything else is
enforced by the adapter (prototype `spike-yaml/src/commonMain/.../KubeYaml.kt`):

```kotlin
// 1. Whole-input limit before the parser sees a character (codePointLimit is per document only).
if (text.length > limits.maxInputChars) throw YamlDecodeException(Limit, 0, 0, "input exceeds ${limits.maxInputChars} characters")

// 2. Event API only. Never Load, never Compose, never Dump for untrusted input.
val settings = LoadSettings(
    label = "yaml",                        // never a file name or URL in any message
    codePointLimit = limits.maxInputChars,
    parseComments = false,
    envConfig = null,                      // no ${VAR} substitution
    useMarks = true,                       // line and column for errors
)
for (event in Parse(settings).parse(text)) builder.accept(event)   // iterative builder, see below

// 3. Map library exceptions to our own, keeping only line, column and a sanitised reason; never attach the cause.
catch (e: MarkedYamlEngineException) {
    throw YamlDecodeException(Syntax, e.problemMark.line1(), e.problemMark.column1(), sanitizeReason(e.problem))
}
```

The builder (iterative, one explicit stack) enforces: `maxDepth` (256 for manifests, 64 for kubeconfig), `maxNodes`
(2,000,000 / 200,000, counted after alias expansion), `maxAliasExpandedNodes` (100,000 / 10,000), `maxDocuments`
(10,000 / 100), `maxKeyChars` (4,096), duplicate keys, scalar keys only, core tags only (`str`, `int`, `float`,
`bool`, `null`, `binary` and `timestamp` as strings, `map`, `seq`), anchors only to closed nodes of the same document,
non-finite floats rejected. Presets: `YamlLimits.MANIFESTS` (8 MiB) and `YamlLimits.KUBECONFIG` (1 MiB, fits any
QR code and real kubeconfig); descriptors should get their own (256 KiB, depth 64). `maxDepth` should be the same
constant as the transport's JSON depth limit (finding 12), so a tree from YAML and a tree from the API server are
equally safe for recursive consumers.

## Placement and API

New module `kube-kmp-yaml` (targets jvm, iosArm64, iosSimulatorArm64; wasmJs when the rest of the library gets it;
the dependency already publishes wasmJs). Package `io.github.johnnycube.kubekmp.yaml`. Proposed public API:

```kotlin
public object KubeYaml {
    public fun decode(text: String, limits: YamlLimits = YamlLimits.Kubeconfig, schema: YamlSchema = YamlSchema.Kubernetes): JsonElement
    public fun decodeAll(text: String, limits: YamlLimits = YamlLimits.Manifests, schema: YamlSchema = YamlSchema.Kubernetes): List<JsonElement>
    public fun decodeAllWithPositions(text: String, limits: YamlLimits = YamlLimits.Manifests, schema: YamlSchema = YamlSchema.Kubernetes): List<YamlDocument>
    public fun encode(element: JsonElement, options: YamlEncodeOptions = YamlEncodeOptions()): String
    public fun encodeAll(elements: List<JsonElement>, options: YamlEncodeOptions = YamlEncodeOptions()): String
}

public data class YamlLimits(
    val maxInputChars: Int, val maxDepth: Int, val maxNodes: Int,
    val maxAliasExpandedNodes: Int, val maxDocuments: Int, val maxKeyChars: Int,
) { public companion object { public val Manifests: YamlLimits; public val Kubeconfig: YamlLimits; public val Descriptor: YamlLimits } }

public enum class YamlSchema { Kubernetes, Core }

/** Never carries input text and never has a cause. line and column are 1-based, 0 when there is no position. */
public class YamlDecodeException(public val kind: Kind, public val line: Int, public val column: Int, public val reason: String) : Exception() {
    public enum class Kind { Syntax, Limit, DuplicateKey, Unsupported, InvalidValue }
}

public data class YamlPosition(val line: Int, val column: Int)
public class YamlDocument(public val element: JsonElement, public val positions: Map<String, YamlPosition>)
public data class YamlEncodeOptions(val sortKeys: Boolean = false)
```

`kube-kmp-config` adds `Kubeconfig.fromYaml(text: String): Kubeconfig` and `Kubeconfig.fromYamlAll(text): List<Kubeconfig>`
on top of `KubeYaml.decode` with `YamlLimits.Kubeconfig`; `fromJson` stays the core. The app uses `decodeAll` for
pasted manifests (M4), `decodeAllWithPositions` with `YamlLimits.Descriptor` for descriptors (M6-1), and `encode`
for the YAML viewer (M3-7). A later addition for the viewer: an outline (line ranges per JSON pointer) for folding,
which the emitter can produce in the same pass. Whether `YamlDecodeException` becomes a case of the planned sealed
`KubeException.Decode` is left to that module's design; it must keep the "no cause, no input" rule either way.

## Crypto

What kube-kmp needs in common code: SHA-256 (PKCE S256, CA SPKI pin), secure random bytes (PKCE verifier, `state`,
`nonce`), base64url (already `kotlin.io.encoding.Base64`), maybe HMAC later. Both options were prototyped in
`spike-crypto` and plugged into the real `Pkce` of `kube-kmp-auth` (RFC 7636 appendix B vector passes with both).

| | cryptography-kotlin 0.6.0 (`dev.whyoleg.cryptography`) | Platform ports (prototype `PlatformPorts`) |
| --- | --- | --- |
| Released | 2 Apr 2026; repository active; Apache-2.0 | - |
| JVM and Android | JDK provider (JCA underneath) | `MessageDigest`, `SecureRandom()` (never `getInstanceStrong`, it can block) |
| iOS | Apple provider (CommonCrypto underneath), or CryptoKit | `CC_SHA256`, `SecRandomCopyBytes` from the platform libraries; 30 lines |
| wasmJs | WebCrypto: `hashBlocking` unavailable, digest is async only | `crypto.getRandomValues`; SHA-256 via `org.kotlincrypto.hash:sha2:0.8.0` (pure Kotlin) or a suspend port |
| X.509 / SPKI | no certificate parsing; ASN.1 modules only describe `SubjectPublicKeyInfo` | common DER walker, 70 lines, verified below |
| HMAC, AES-GCM, HKDF, PBKDF2 | yes | HMAC is 10 lines over SHA-256 or `Mac`/`CCHmac` when needed |
| Argon2id | **no** | no |
| Dependencies | core, provider per platform, kotlinx-io, bigint, random | none (wasmJs: KotlinCrypto sha2) |

Decision: kube-kmp ships the ports and their platform implementations itself, with no crypto dependency. The ports
are tiny, a wrong implementation (for example `kotlin.random.Random`) is a security bug, and every consumer of the
library would otherwise write the same 30 lines. Proposed shape, in a new small module `kube-kmp-crypto` (the ports
move out of `kube-kmp-auth`, because `kube-kmp-transport` needs SHA-256 for pins too; coordinate with the auth and
transport work):

```kotlin
public fun interface Sha256 { public fun digest(input: ByteArray): ByteArray }
public fun interface SecureRandomBytes { public fun next(size: Int): ByteArray }
public expect object PlatformCrypto { public val sha256: Sha256; public val secureRandom: SecureRandomBytes }   // jvm, ios actuals
public object Spki {
    public fun certificatesFromPem(pem: String): List<ByteArray>
    public fun fromCertificate(der: ByteArray): ByteArray            // DER SubjectPublicKeyInfo
    public fun pinSha256(certificateDer: ByteArray, sha256: Sha256): String   // base64, RFC 7469 style
}
```

Common code still takes the ports as parameters (the repository rule "no platform crypto in common code" holds: tests use fakes); only the platform
source sets touch platform crypto. The app wires `PlatformCrypto` in `AppGraph`. If wasmJs is added, its actual uses
KotlinCrypto sha2 so the port can stay synchronous.

SPKI extraction for pinning, per platform:

- **All platforms (recommended):** the common DER walk `Spki.fromCertificate` on the certificate's DER. It returns
  exactly the bytes JCA returns for `X509Certificate.publicKey.encoded` for RSA-2048, EC P-256 and Ed25519 CAs, and
  its pins equal `openssl x509 -pubkey | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64`
  (`JvmCryptoTest`, `SpkiTest`). It rejects indefinite lengths, truncation, lengths beyond 3 bytes, certificates over
  64 KiB and trailing garbage. It verifies nothing cryptographically; trust evaluation stays with the platform.
- **JVM and Android:** `CertificateFactory.getInstance("X.509").generateCertificate(...).publicKey.encoded` is the
  DER SPKI (what OkHttp's `CertificatePinner` hashes). At connection time the chain comes from the trust manager
  or OkHttp's `handshake.peerCertificates`.
- **iOS:** there is no API that returns the SPKI: `SecCertificateCopyKey` + `SecKeyCopyExternalRepresentation` give
  the bare key (PKCS#1 for RSA, X9.63 point for EC), which would need a per-algorithm ASN.1 header. Use
  `SecTrustCopyCertificateChain` (in the Darwin engine's challenge handler), `SecCertificateCopyData` for the DER,
  then the common walker and `CC_SHA256`.

### App-side crypto (not decided here)

The spec asks for "a multiplatform crypto library for AEAD and Argon2id" (backup export) and AES-256-GCM in the
vault. The vault keys live in Android Keystore and the iOS Keychain, so that code is platform code anyway.
cryptography-kotlin 0.6.0 covers AES-GCM and ChaCha20-Poly1305 but **has no Argon2id**. The candidate that has both
is `com.ionspin.kotlin:multiplatform-crypto-libsodium-bindings:0.9.6` (12 Nov 2026, Apache-2.0, jvm, Android, iOS;
no wasmJs; native libsodium inside). That belongs to a separate app spike with its own benchmark (Argon2id
parameters on a mid-range phone) before the backup format is fixed.

## Reproduce

```
./gradlew :spike-yaml:jvmTest :spike-crypto:jvmTest      # behaviour, kubectl parity, SPKI and PKCE
./gradlew :spike-yaml:probe                                # hostile inputs, semantics, emitter samples
./gradlew :spike-yaml-kaml:probe                           # the same for kaml, plus its benchmark
./gradlew :spike-yaml:bench                                # parse and emit benchmark
./gradlew :spike-yaml:compileTestKotlinIosArm64 :spike-crypto:compileTestKotlinIosSimulatorArm64
./gradlew -Pspike.wasm :spike-yaml:compileKotlinWasmJs :spike-crypto:compileKotlinWasmJs
./gradlew :spike-yaml:probe -PprobeArgs=dump               # writes fixtures for regenerating the kubectl goldens
```

## Implementation

Implemented on 5 December 2026 as proposed, with these differences:

- `YamlDecodeException` never names a duplicate key or a tag: both are input text. The reason is
  `duplicate mapping key` or `unsupported tag`; the line and column identify the place. Parser messages are mapped
  from a list of known prefixes to fixed text; anything unknown becomes `malformed YAML`.
- Floats are formatted as Go's `encoding/json` does (`1e3` and `1.0` become `1000` and `1`, `1e-7` stays), so
  decoded trees equal kubectl's JSON. `!!binary` stays base64 text (go-yaml decodes it to raw bytes, which a JSON
  string cannot hold).
- `KubeYaml.decode` returns `JsonNull` for an empty stream and rejects more than one document.
- `YamlEncodeOptions` has `maxDepth` (default 256) because the emitter recurses; a string at the document root is
  always quoted; keys longer than an implicit key allows use the explicit `? key` form; non-string primitives must be
  JSON numbers or booleans.
- `Spki.pinSha256Hex` gives the hex form `ServerOrigin.caSpkiSha256` stores; `CertificateFormatException` carries a
  fixed reason only.
- `Kubeconfig.fromYaml` maps YAML errors to `KubeconfigException` (`MALFORMED`, `DUPLICATE_KEY`, `TOO_LARGE`,
  `UNSUPPORTED_YAML`, `MULTIPLE_DOCUMENTS`) with a `line L, column C` location and a `detail`.

## Open points

- Run the common tests on an iOS simulator (Mac) and measure parse and emit on a mid-range Android phone and on iOS.
- Fuzz the adapter (random and mutated YAML) for anything that escapes as a non-`YamlDecodeException`.
- Confirm `maxDepth` 256 against the deepest real CRD schemas in the descriptor packs (Flux, Argo CD,
  CloudNativePG, cert-manager, Cilium) and align it with the transport's JSON depth limit.
- Viewer outline (folding ranges) from the emitter; Secret masking on the tree in the app.
- The spike modules were never merged; branch `spike/m0-5-yaml-crypto` can be deleted.
