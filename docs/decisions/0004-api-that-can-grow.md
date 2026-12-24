# 0004: An API that can grow

Date: 21 December 2026 (after 0.5.0). Status: accepted.

## Question

From 1.0 on a break needs a new major version. Kubernetes adds fields, parameters and failure details with every minor, and the
options and results of this library follow them. About 140 public classes were data classes. What has to be given up before 1.0
so that the library can follow?

## Decision

- No public data class. A data class's `copy` and `componentN` take every property, so a property added later changes their
  signatures: compiled callers break, and a destructuring `val (a, b) = x` that the source allows today breaks with it. The
  classes are plain classes with `equals`, `hashCode` and `toString` written out; they compare and print as before.
- A new property goes last in the constructor, with a default, and into all three functions. The old constructor stays for
  compiled code, hidden (`@Deprecated(level = HIDDEN)`), with the defaults it had.
- A `data object` stays: it has no properties, so no `copy` and no `componentN`.
- `checkNoDataClasses` (part of `check`) reads the ABI dumps and fails on any public `copy` or `componentN`, so a data class that
  comes back fails the build with its dump.

## What follows

- Callers lose `copy`. They call the constructor with the properties they keep, by name; inside the library, a class whose
  copy is needed has a function for it (`ListOptions.nextPage`; `ListOptions.withoutPaging` and `KubeStatus.withCode` as
  plumbing, `@InternalKubeKmpApi`). The notes of 1.0.0 (`docs/releases/v1.0.0.md`) list the change.
- `equals`, `hashCode` and `toString` are written by hand, and a property can be forgotten in one of them.
  `PublicModelsTest` (in `kube-kmp-core/src/modelTestSupport`, added to the JVM tests of every module by the root build) finds
  every class of the module's JVM dump that has an `equals`. One with a public constructor is built from sample values and
  each constructor parameter is changed on its own: the change has to show in all three. One without (`ServerOrigin`,
  `WebUrl`, `ServerEndpoint`, `Sha256Fingerprint`) is built by its factories, and two of those have to be equal exactly when
  their public properties are. Every instance has to equal one built from copies of its values, so an `equals` by identity
  fails, and no `toString` may show what a sample `Secret` holds. What a class leaves out on purpose, such as the token of
  a `Secret` or the body of a patch in `toString`, is listed in the test with its reason. It found two gaps in a class that
  was hand-written already: `ExecConfig` hashed neither `env` nor `apiVersion` and did not print `apiVersion`.
- Not covered: `FieldSet`, which only the managedFields of an object build, and the data objects, whose `equals` the
  compiler writes. A class marked `InternalKubeKmpApi` is not in most dumps; `checkNoDataClasses` reads the main sources for
  it as well, and every data class there has to say `private` or `internal`, or sit in an internal interface (two, listed in
  the task).
- Same as for talos-kmp, the sibling library: its decision 0003.
