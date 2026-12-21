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
  copy is needed has a function for it (`ListOptions.nextPage`; `ListOptions.withoutPaging` and `KubeStatus.withCode` as plumbing,
  `@InternalKubeKmpApi`).
  `docs/releases/unreleased.md` lists the change.
- `equals`, `hashCode` and `toString` are written by hand, and a property can be forgotten in one of them.
  `PublicModelsTest` (in `kube-kmp-core/src/modelTestSupport`, added to the JVM tests of every module by the root build) finds
  every class of the module's JVM dump that has an `equals` and a public constructor, builds it from sample values and
  changes each constructor parameter on its own: the change has to show in all three. What a class leaves out on purpose,
  such as the token of a `Secret` or the body of a patch in `toString`, is listed in the test with its reason. It found two
  gaps in a class that was hand-written already: `ExecConfig` hashed neither `env` nor `apiVersion` and did not print
  `apiVersion`.
- Same as for talos-kmp, the sibling library: its decision 0003.
