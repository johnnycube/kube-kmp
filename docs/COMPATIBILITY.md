# Compatibility

Which kube-kmp version can talk to which Kubernetes version. As of 7 December 2026.

A cell has one of three states:

| State | Meaning |
| --- | --- |
| **tested** | A live test of that library version ran against a cluster of that Kubernetes minor and passed, and the run is recorded: library commit, server version, result per test |
| **expected** | No recorded test. The server features that library version uses exist in that Kubernetes minor, see "What decides compatibility" |
| **not supported** | Below the floor of the feature list. It may work; nobody checks it and no fix is promised |

"Best effort" in the column "older" is not a fourth state. It is "expected" for the minors between the floor and
the tested window, and nothing is promised for them. Below the floor the state is "not supported".

(?) marks a statement that is not confirmed. The test matrix of the plan settles it.

## Matrix

| kube-kmp | older | 1.34 | 1.35 | 1.36 | 1.37 |
| --- | --- | --- | --- | --- | --- |
| 0.1.0 | best effort (expected down to the floor below) | expected | expected | expected | expected (1) |
| 0.1.1 | best effort (expected down to the floor below) | expected | expected | expected | expected (1) |
| 0.1.2 | best effort (expected down to the floor below) | expected | expected | expected | expected (2) |
| 0.1.3 | best effort (expected down to the floor below) | expected | expected | expected | expected (2) |
| next (`main`) | best effort (expected down to the floor below) | expected | expected | expected | expected (3) |

No cell is "tested": no live run has been recorded so far.

The four numbered columns are the four newest Kubernetes minors: the window kube-kmp tests, decided by the owner on
7 December 2026. Older versions are best effort down to the floor the feature list gives: "expected", never
promised. 1.37 is the newest minor this repository has met: kubectl v1.37.3 and k3s v1.37.3+k3s1 on the development
machine. Whether a newer minor exists was not checked.

1. The live suite was run by hand before the tag; the run and the server version were not recorded.
   `LiveConformanceTest` (`kube-kmp-client`, `jvmTest`) ran against the throwaway k3d cluster `k3d-test` while
   0.1.0 and 0.1.1 were written: commit ca54a72 changed the test after a run against a cluster seconds old, commit
   11159a8 says for 0.1.0 "live tests only against k3d or Dex", and commit af7d3f8 describes the log tests against
   the sample workloads of that cluster. Code changed between those commits and the tags, and no run was made or
   recorded at a tag. That cluster answers `v1.37.3+k3s1` on 7 December 2026; what it ran on the day of the runs is
   not recorded.
2. No run was made for 0.1.2 and 0.1.3. 0.1.2 changed the README and the version only. 0.1.3 changed the loopback
   redirect receiver of `kube-kmp-auth-ktor`. `kube-kmp-client` is the code of 0.1.1 in both.
3. The live suite was run by hand on 7 December 2026 while server-side apply and dry run were written:
   `LiveConformanceTest`, `LiveApplyTest` and `LiveWriteContractTest` against the throwaway k3d cluster
   `k3d-test`, which answered `v1.37.3+k3s1`. The run is not recorded as "tested" demands: no result per test is
   kept, and the commit that holds this line is later than the one that ran. What the code and its documentation
   say about the wording of the server's answers ("observed on Kubernetes 1.37") comes from that one cluster, a k3s.

CI sets neither `KUBEKMP_IT_KUBECONFIG` nor `KUBEKMP_IT_DEX_ISSUER`, so it skips the live tests
(`.github/workflows/ci.yml`).

## What decides compatibility

The server features the library uses, and since when Kubernetes has them. "Since" is the release in which the
feature is on by default.

| Feature | How kube-kmp uses it | In Kubernetes since | Without it |
| --- | --- | --- | --- |
| Aggregated discovery (`apidiscovery.k8s.io`) | `DiscoveryCache` asks `/api` and `/apis` for `v2`, then `v2beta1`, then plain JSON | `v2beta1` on by default in 1.27, `v2` stable in 1.30 | Falls back to legacy discovery: `/api`, `/apis` and one resource list per group version |
| Table format (`as=Table;v=v1;g=meta.k8s.io`) | `listTable`, `watchTable` and the table informers, with `includeObject` | `meta.k8s.io/v1` Tables in 1.15; printer columns of `apiextensions.k8s.io/v1` CRDs in 1.16 | A server that answers with a plain list gets a synthesized table (`KubeTable.serverRendered` is false) |
| Paging (`limit`, `continue`) | `list`, `listAll`, informers; an expired `continue` restarts the list | On by default in 1.9, stable in 1.29 (?) | No fallback |
| `resourceVersionMatch` | List and watch options | 1.19 | Optional, off unless the caller sets it |
| Watch bookmarks (`allowWatchBookmarks`) | Every informer watch asks for them | On by default in 1.16, stable in 1.17 | A server may send none; the informer works without them |
| WatchList (`sendInitialEvents`) | Informers only with `useWatchList = true`; off by default | On by default in 1.32 (?) | Falls back to list then watch when the server answers 400 or 422 |
| `410 Gone` on an old resource version | Informers relist | Every version in the table | No fallback needed |
| Dry run (`dryRun=All`) | Write and delete options, in the query of every write; a delete names it in its body too | Stable in 1.18 | No fallback |
| Field validation (`fieldValidation`) | Write options, optional | On by default in 1.25, stable in 1.27 | Optional, off unless the caller sets it |
| Server-side apply (`application/apply-patch+yaml`, `fieldManager`, `force`) | `Patch.Apply`, `serverSideApply`, also through the `status` and `scale` subresources | Stable in 1.22 | No fallback |
| Wording of the server's apply errors | `fieldManagerConflicts` reads the owner of a conflict from the cause message (`conflict with "<manager>" ...`); `isApplySchemaError` knows a configuration that does not fit the schema by the start of the message of a 500 | Seen on 1.37 only (?) | A conflict keeps its field and message, with `manager` null; a schema error is an ordinary 500, and then counts as retryable |
| OpenAPI v3 (`/openapi/v3`) | No call of its own; consumers read it through `getRaw` | On by default in 1.24, stable in 1.27 | Consumers have no schemas |
| `SelfSubjectAccessReview`, `SelfSubjectRulesReview` (`authorization.k8s.io/v1`) | No call of its own; consumers create them as dynamic objects | 1.6 and 1.8 | No fallback |
| `SelfSubjectReview` (`authentication.k8s.io/v1`) | As above | Stable in 1.28 | Consumers cannot name the session |
| Pod logs (`follow`, `previous`, `tailLines`, `sinceSeconds`, `sinceTime`, `timestamps`, `limitBytes`) | `logs` | Every version in the table | No fallback |
| Exec and attach over WebSocket, `v5.channel.k8s.io` | `kube-kmp-stream` has the codec; the session is not built yet | Answered by default from 1.30 (?); kubectl uses it by default since 1.31 | `v4.channel.k8s.io`, without the half-close of input |
| Port-forward over WebSocket | Not built yet | On by default in 1.31 (?) | To be decided with the implementation |

**The floor.** Nothing the released versions call is newer than Kubernetes 1.28 without a fallback: the newest such
feature is `SelfSubjectReview`, which pock8s uses through the library. The library's own calls reach further back,
to server-side apply in 1.22. So "expected down to the floor" means down to 1.28 for a consumer that does what
pock8s does. This is derived from the table, not tested (?).

Exec over WebSocket will not move the floor, because it falls back to `v4.channel.k8s.io`. Whether port-forward
over WebSocket moves it is decided with its implementation.

Not a question of the Kubernetes version: TLS trust, client certificates, bearer tokens and OIDC. They depend on how
the cluster is set up, and `docs/integration/` describes them.

## Plan

The support policy in part 3 is decided. Parts 1 and 2 are PROPOSED: they are the plan for an implementation step
and change with what that step finds.

### 1. A version test matrix

Its own implementation step, planned as the one after the step in work (server-side apply and dry run).

- **Scope:** one throwaway cluster per supported Kubernetes minor, the whole live suite against each.
- **Tool: kind,** with the `kindest/node` image of each minor, kind and the images pinned together. kind runs the
  upstream API server on etcd, which is what a column "1.36" should mean; k3s is a distribution with its own
  datastore layer. The pock8s spec names kind for the conformance suite, and kind publishes the API server on
  loopback, which `LiveConformanceTest` insists on. The k3d cluster `k3d-test` stays the cluster for work by
  hand.
- **Workflow:** `.github/workflows/compatibility.yml`, one job per minor, `fail-fast` off. Triggers: a weekly
  `schedule` on `main`, `workflow_dispatch` with a `ref` input, and `workflow_call`.
- **The gate before a tag:** kube-kmp has no release workflow. Its tags are made by hand, in step 2 of
  the app's release guide. Until the library has a release workflow that calls `compatibility.yml`, the gate
  is a line in those steps: a green run of the workflow for the commit that gets the tag. Nothing enforces it
  until then.
- **Fixtures:** the three log tests read the workloads `shop/web`, `payments/api` and `payments/batch-worker`. Their
  manifest, `.k3d/samples.yaml`, lives in the pock8s workspace, outside this repository, and the tests are skipped
  when the workloads are missing. For the matrix the manifest moves into this repository, the workflow applies it
  to the fresh cluster and waits until `web` is ready, `api` has restarted once and `batch-worker` is
  unschedulable. In the matrix a missing workload fails the run instead of skipping the test.
- **`LiveDexLoginTest` is out.** It tests the login against Dex, an identity provider, and says nothing about a
  Kubernetes version. It stays a test by hand.
- **What a run records,** one file per minor: the library commit, the kind version and the node image digest, the
  server's `gitVersion` as `/version` answers it (not the image tag), and per test passed, failed or skipped. The
  files are kept as workflow artifacts.
- **A skipped test never yields "tested".** A minor is "tested" for a library version only if every test of the
  suite ran and passed there.

### 2. The matrix is generated

- A script in this repository (`scripts/compatibility-matrix`, name proposed) reads the result files and rewrites
  the table of this file between two markers. With `--check` it fails when the committed table differs; CI runs
  that.
- At a release the result files of the run for the release candidate are committed under
  `docs/compatibility/<version>/`, in the release commit, together with the regenerated table. The files name the
  commit they tested.
- Rows of released versions are frozen at the release: they are generated from the committed files of that version
  and never rewritten. The row "next" comes from the latest scheduled run on `main`.
- The notes of every release state the tested range, for example "tested against Kubernetes 1.34 to 1.37".

### 3. Support policy

Decided by the owner on 7 December 2026:

- kube-kmp tests the four newest Kubernetes minors.
- Older versions are best effort down to the floor the feature list above gives: "expected", never promised.
- A Kubernetes version is dropped only in a minor release of the library.
- The supported range is part of the 1.0 promise.

Until step 1 is done, read "expected" as "not yet tested".
