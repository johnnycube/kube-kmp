# Compatibility

Which kube-kmp version can talk to which Kubernetes version. As of 24 December 2026.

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
| 0.1.4 | best effort (expected down to the floor below) | expected (4) | expected (4) | expected (4) | expected (3, 4) |
| 0.2.0 | best effort (expected down to the floor below) | expected (6) | expected (6) | expected (6) | expected (3, 5, 6) |
| 0.3.0 | best effort (expected down to the floor below) | expected (9) | expected (9) | expected (9) | expected (9) |
| 0.3.1 | best effort (expected down to the floor below) | expected (9) | expected (9) | expected (9) | expected (9) |
| 0.4.0 | best effort (expected down to the floor below) | expected (9) | expected (9) | expected (9) | expected (9) |
| 0.5.0 | best effort (expected down to the floor below) | expected (9) | expected (9) | expected (9) | expected (9) |
| next (`main`) | best effort (expected down to the floor below) | expected (8, 10) | expected (10) | expected (10) | expected (3, 5, 7, 8, 10) |

No cell is "tested": no results of a live run have been committed so far.

The four numbered columns are the four newest Kubernetes minors: the window kube-kmp tests, as decided on
7 December 2026. Older versions are best effort down to the floor the feature list gives: "expected", never
promised. 1.37 is the newest minor this repository has met: kubectl v1.37.3 and k3s v1.37.3+k3s1. On
7 December 2026 it is also the newest Kubernetes minor released (release tags of the upstream
repository); the workflow warns when a newer one appears.

1. The live suite was run by hand before the tag; the run and the server version were not recorded.
   `LiveConformanceTest` (`kube-kmp-client`, `jvmTest`) ran against a throwaway k3d cluster while
   0.1.0 and 0.1.1 were written: commit ca54a72 changed the test after a run against a cluster seconds old, commit
   11159a8 says for 0.1.0 "live tests only against k3d or Dex", and commit af7d3f8 describes the log tests against
   the sample workloads of that cluster. Code changed between those commits and the tags, and no run was made or
   recorded at a tag. That cluster answers `v1.37.3+k3s1` on 7 December 2026; what it ran on the day of the runs is
   not recorded.
2. No run was made for 0.1.2 and 0.1.3. 0.1.2 changed the README and the version only. 0.1.3 changed the loopback
   redirect receiver of `kube-kmp-auth-ktor`. `kube-kmp-client` is the code of 0.1.1 in both.
3. The live suite was run by hand on 7 December 2026 while server-side apply and dry run were written:
   `LiveConformanceTest`, `LiveApplyTest` and `LiveWriteContractTest` against a throwaway k3d cluster, which
   answered `v1.37.3+k3s1`. The run is not recorded as "tested" demands: no result per test is
   kept, and the commit that holds this line is later than the one that ran. What the code and its documentation
   say about the wording of the server's answers ("observed on Kubernetes 1.37") comes from that one cluster, a k3s.
4. 0.1.4 holds the library code of commit 091c555; its release commit changes only the version and the
   documentation. For 091c555, `compatibility.yml` passed against all four minors of the table on 7 December 2026,
   run 47893698662 after the push to `main`. Its result files are artifacts of that run and are not committed, so
   the cells say "expected" until results are committed at a release, see "Plan", part 2.
5. `LiveExecTest` was run by hand on 8 December 2026 while exec was written, against a throwaway k3d cluster
   (`v1.37.3+k3s1`), and passed; not recorded as "tested" demands. It passed too against throwaway
   k3s clusters `v1.34.11+k3s1`, in the review and with its RBAC cases. It has not run on kind yet. The wording of
   the exec failures in the code ("seen on 1.37") comes from k3s.
6. 0.2.0 holds the library code of commit c60616a; its release commit changes only the documentation.
   `compatibility.yml` did not run for it, so there is no kind result. The live suite of the workflow
   (`LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LiveWriteContractTest`) was run by hand on c60616a on
   8 December 2026 against k3d clusters, each run recorded with `compatibility/results.py record`:
   - 1.34: server `v1.34.11+k3s1`, image `rancher/k3s:v1.34.11-k3s1`, a throwaway cluster;
   - 1.35: server `v1.35.5+k3s1`, image `rancher/k3s:v1.35.5-k3s1`, a throwaway cluster;
   - 1.36: server `v1.36.7+k3s1`, image `rancher/k3s:v1.36.7-k3s1`, a throwaway cluster;
   - 1.37: server `v1.37.3+k3s1`, image `rancher/k3s:v1.37.3-k3s1`, a throwaway cluster.

   45 of 45 passed per minor, run by hand on k3s, not kind. The result files are not committed, so the cells say
   "expected", see "Plan", part 2.
7. `LivePortForwardTest` was run by hand on 8 December 2026 while port-forward was written, against a throwaway
   k3d cluster (`v1.37.3+k3s1`), and passed; not recorded as "tested" demands. The protocol, the
   wording of the failures and the RBAC verbs were measured there first with a WebSocket client of its own. It has
   not run against 1.34, 1.35, 1.36 or on kind yet. The wording of the port-forward failures in the code ("seen on
   1.37") comes from k3s with containerd. The changes after the review (send backpressure, close codes other than
   1000 as a lost connection, the listener's own threads, `open()` for Android 30) ran against local test servers
   only, not against a cluster yet. The first two apply to exec too (the same WebSocket), and `LiveExecTest` has not
   run with them either.
8. The live suite of the workflow (`LiveConformanceTest`, `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`,
   `LiveInformerTest`, `LiveWriteContractTest`) was run by hand on 9 December 2026 on the library code of commit
   dd05eb7, against k3d clusters, each run recorded with `compatibility/results.py record`:
   - 1.34: server `v1.34.11+k3s1`, image `rancher/k3s:v1.34.11-k3s1`, a throwaway cluster;
   - 1.37: server `v1.37.3+k3s1`, image `rancher/k3s:v1.37.3-k3s1`, a throwaway cluster.

   53 of 53 passed per minor, run by hand on k3s, not kind; 1.35 and 1.36 were not run. It is the first run of
   `LiveInformerTest` against a cluster, and the first of `LiveExecTest` and `LivePortForwardTest` with the changes
   that footnote 7 names. The run before it, on d5617bd against the 1.37 cluster, failed 4 of 53: two tests that held
   only on a fresh cluster (the informer's comparison did not allow for `kube-root-ca.crt`, and the sample pods had
   restarted with their node; 60d026e), the end of a WatchList in Table form, which the informer never saw
   (b61adbb), and an exec after a refused one, which went out on a connection the server had closed (dd05eb7). The
   result files are not committed, so the cells say "expected", see "Plan", part 2.
9. No run of the live suite was recorded for 0.3.0, 0.3.1, 0.4.0 or 0.5.0. The notes of 0.4.0 name `LiveApplyTest`, run by
   hand on k3s v1.37.3.
10. The live suite of the workflow, with `LiveServiceProxyTest` now, was run by hand on 24 December 2026 on the code with the
   fixes of the review before 1.0, against throwaway k3d clusters:
   - 1.34: server `v1.34.11+k3s1`, image `rancher/k3s:v1.34.11-k3s1`;
   - 1.35: server `v1.35.5+k3s1`, image `rancher/k3s:v1.35.5-k3s1`;
   - 1.36: server `v1.36.7+k3s1`, image `rancher/k3s:v1.36.7-k3s1`;
   - 1.37: server `v1.37.3+k3s1`, image `rancher/k3s:v1.37.3-k3s1`.

   62 of 62 passed per minor, none was skipped, on k3s, not kind: `LiveServiceProxyTest` has not run on kind yet. The run
   on 1.37 was made first. The first one on 1.34 failed one test: without a port number 1.34 to 1.36 answer 404 for a
   missing Service, where 1.37 finds no endpoints. The test now takes either answer, and the KDoc of `ServiceProxyFailure`
   says so; the code that reads the answer is unchanged. The result files are not committed.

`ci.yml` sets neither `KUBEKMP_IT_KUBECONFIG` nor `KUBEKMP_IT_DEX_ISSUER`, so the build skips the live tests. The
workflow `compatibility.yml` runs them against every supported minor, see "The test matrix".

## The test matrix

`.github/workflows/compatibility.yml` creates one throwaway kind cluster per minor of the table below, applies the
sample workloads of `compatibility/samples.yaml` and runs the live suite against it: `LiveConformanceTest` (with the
informer and the 410 test), `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest` (the
informer while its connections are reset) and `LiveServiceProxyTest` in `kube-kmp-client`, `LiveWriteContractTest` in `kube-kmp-testing`.
`LiveDexLoginTest` is not part of it: it tests a login against Dex and says nothing about a Kubernetes version.

It runs every Monday on `main`, on every push to `main` that changes the library, its build or the test setup, and by
hand ("Run workflow", with an optional branch, tag or commit). Not on pull requests: one run takes about 10 minutes
on four runners at once, an estimate from the steps run by hand until the first run on GitHub. GitHub disables a
scheduled workflow of a public repository after 60 days without activity in it; a push or "Enable workflow" turns
it back on.

### Supported versions

`compatibility/versions.json` is the single source: the workflow builds its matrix from it, and the table below
shows it. `./gradlew build` fails when the two disagree (the task `checkCompatibilityDoc` compares this table and
the minors of the matrix header above with the file). To move the window, change the file, then this table and the
matrix header, as the failing check prints them.

<!-- compatibility/versions.json: begin -->
| Kubernetes | kind node image |
| --- | --- |
| 1.34 | `kindest/node:v1.34.11@sha256:44e222ee2132dab25ff87301682f89eb82c7880ea3a1bf543bfe9708fd08d67d` |
| 1.35 | `kindest/node:v1.35.8@sha256:07b2536e30b803ed61d1677a79df6115f798ce64c80f9e22f6ed45afd09323c0` |
| 1.36 | `kindest/node:v1.36.4@sha256:099e049362a1526b2db71494e1947aae99bd16290d7c895f2b7ea312e3cbfaed` |
| 1.37 | `kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5` |

kind `v0.33.0`, `kind-linux-amd64` with SHA-256 `aee6151561422756b764a4ae28e7f44cda5af5a9eead3cc9985112b1de8d8e0d`.
<!-- compatibility/versions.json: end -->

The node images are the ones the kind release names in its notes, pinned by digest, as kind asks; a kind release
builds its images for itself, so kind and the images move together; the Kubernetes components and CoreDNS come
inside the node image. The images of the sample workloads are pinned by digest in `compatibility/samples.yaml`, and
so are the images of the pods the tests create themselves, `registry.k8s.io/pause:3.10` and
`docker.io/library/busybox:1.37`. `compatibility/images.sh` pulls all of them into the node before the samples are
applied, with retries: no test waits for a registry, and an anonymous pull from Docker Hub, slow and rate-limited on
hosted runners, happens before the tests or fails the job as "no result". It fails on every image field of those
files that is not a fully qualified reference pinned by digest, or a constant of the same file that is one: an
unqualified, tag-only or computed name. `compatibility/images.sh --check` runs only that check.

### Reading a result

The latest results are on the Actions tab of the repository, workflow "Compatibility": open a run, and its job
"Summary" shows one row per minor; each job "Kubernetes 1.x" shows every test. The artifact
`compatibility-<minor>-attempt-<n>` of a run holds the result file `build/compatibility/<minor>.json` of the run
attempt `n` and the test reports; GitHub keeps it 90 days. Nothing is committed by the workflow.

| Result | Meaning |
| --- | --- |
| **tested** | Every test of the suite ran against that minor and passed |
| **incomplete** | No test failed, but at least one was skipped, for example a log test without its sample workload. Not "tested", and the job fails |
| **failed** | A test failed, or a test class did not run at all |
| **no result** | The job stopped before its tests ran: kind, the node image, the image pulls or the sample workloads. It still records a result file without tests, and the row says "stopped before the tests"; "no result file" means the job did not get that far. The job's log says which |

A result file names the library commit, the kind version, the node image and the server's own `gitVersion` as
`/version` answers it; the job fails when that minor is not the column's. A green run is "tested" for that commit
only. The matrix above stays as it is until results are committed at a release, see "Plan", part 2.

**A rerun.** "Re-run failed jobs" runs the failed minors and the job "Summary" again, as attempt 2 (3, ...) of the
same run, for the same commit. Each attempt uploads its own artifact, and the summary takes the newest attempt of
each minor that recorded a result: a minor that passed before keeps its attempt 1, a rerun minor shows its rerun.
So a minor that fails once and passes on the rerun is shown as **tested**, and its row says in the column "Attempt"
which attempt passed; below the table the summary lists every earlier attempt that was not tested, with its failed
tests. A pass that needed a rerun points to a flaky test or runner, and stays visible as such. The artifact of the
failed attempt is kept, with its test reports. A job records its result file and uploads it unless the run is
cancelled, also when it stopped before its tests; so after "Re-run all jobs" every minor's row is that of the new
attempt, and a job that stopped early shows "no result" there instead of an older attempt's result. A result file
that names no attempt, or two files of the same attempt, count as failed, as a file of another minor or commit
does.

To run the same by hand against a throwaway cluster (needs docker and kind):

```
kind create cluster --name matrix-1-37 --image <node image of the table> --kubeconfig /tmp/matrix-1-37.yaml
compatibility/images.sh matrix-1-37-control-plane
compatibility/samples.sh matrix-1-37-control-plane
KUBEKMP_IT_KUBECONFIG=/tmp/matrix-1-37.yaml ./gradlew --no-build-cache \
  :kube-kmp-client:jvmTest --rerun --tests '*.LiveConformanceTest' --tests '*.LiveApplyTest' --tests '*.LiveExecTest' \
  --tests '*.LivePortForwardTest' --tests '*.LiveInformerTest' --tests '*.LiveServiceProxyTest' \
  :kube-kmp-testing:jvmTest --rerun --tests '*.LiveWriteContractTest'
kind delete cluster --name matrix-1-37
```

With k3d, `k3d kubeconfig write` puts `https://0.0.0.0:<port>` in the `server` field. Change it to
`https://127.0.0.1:<port>` before you set `KUBEKMP_IT_KUBECONFIG`, or `LiveInformerTest`'s `KillingProxy` rejects the
file as "not a loopback server".

## What decides compatibility

The server features the library uses, and since when Kubernetes has them. "Since" is the release in which the
feature is on by default.

| Feature | How kube-kmp uses it | In Kubernetes since | Without it |
| --- | --- | --- | --- |
| Aggregated discovery (`apidiscovery.k8s.io`) | `DiscoveryCache` asks `/api` and `/apis` for `v2`, then `v2beta1`, then plain JSON | `v2beta1` on by default in 1.27, `v2` stable in 1.30 | Falls back to legacy discovery: `/api`, `/apis` and one resource list per group version |
| Table format (`as=Table;v=v1;g=meta.k8s.io`) | `listTable`, `watchTable` and the table informers, with `includeObject` | `meta.k8s.io/v1` Tables in 1.15; printer columns of `apiextensions.k8s.io/v1` CRDs in 1.16 | A server that answers with a plain list gets a synthesized table (`KubeTable.serverRendered` is false) |
| Paging (`limit`, `continue`) | `list`, `listAll`, informers; an expired `continue` restarts the list | On by default in 1.9, stable in 1.29 (?) | No fallback |
| `resourceVersionMatch` | List and watch options | 1.19 | Optional, off unless the caller sets it |
| Watch bookmarks (`allowWatchBookmarks`) | Every informer watch asks for them | On by default in 1.16, stable in 1.17 | A server may send none; the informer works without them: a resumed watch counts as synced a second after the server accepted it. Without any bookmark, a watch silent for 3 minutes is opened again without showing reconnecting; after one, such a watch counts as a dead connection |
| WatchList (`sendInitialEvents`) | Informers only with `useWatchList = true`; off by default | On by default in 1.32 (?) | Falls back to list then watch when the server answers 400 or 422 |
| `410 Gone` on an old resource version | Informers relist: the first 410 since the last watch event at once, later ones after backoff. A 200 followed by an `ERROR` 410 is not shown as synced | Every version in the table | No fallback needed |
| Dry run (`dryRun=All`) | Write and delete options, in the query of every write; a delete names it in its body too | Stable in 1.18 | No fallback |
| Field validation (`fieldValidation`) | Write options, optional | On by default in 1.25, stable in 1.27 | Optional, off unless the caller sets it |
| Server-side apply (`application/apply-patch+yaml`, `fieldManager`, `force`) | `Patch.Apply`, `serverSideApply`, also through the `status` and `scale` subresources | Stable in 1.22 | No fallback |
| Wording of the server's apply errors | `fieldManagerConflicts` reads the owner of a conflict from the cause message (`conflict with "<manager>" ...`); `isApplySchemaError` knows a configuration that does not fit the schema by the start of the message of a 500 | Seen on 1.37 only (?) | A conflict keeps its field and message, with `manager` null; a schema error is an ordinary 500, and then counts as retryable |
| OpenAPI v3 (`/openapi/v3`) | No call of its own; consumers read it through `getRaw` | On by default in 1.24, stable in 1.27 | Consumers have no schemas |
| `SelfSubjectAccessReview`, `SelfSubjectRulesReview` (`authorization.k8s.io/v1`) | No call of its own; consumers create them as dynamic objects | 1.6 and 1.8 | No fallback |
| `SelfSubjectReview` (`authentication.k8s.io/v1`) | As above | Stable in 1.28 | Consumers cannot name the session |
| Pod logs (`follow`, `previous`, `tailLines`, `sinceSeconds`, `sinceTime`, `timestamps`, `limitBytes`) | `logs`, always with `timestamps=true`; the prefix is dropped for callers who did not ask | Every version in the table | No fallback |
| Wording and form of the kubelet's log error | An answer that is nothing but `unable to retrieve container logs for <runtime>://<hex id>`, without timestamp and line break, fails `logs` with `LOG_NOT_RETRIEVABLE` | The kubelet code that writes it is the same in 1.34.11, 1.35.8, 1.36.4 and 1.37.0; seen on kind 1.34 and 1.37 and k3s 1.37 | Another wording arrives as a last line without timestamp, as every other kubelet error after the answer started does |
| Exec over WebSocket, `v5.channel.k8s.io` | `KubeWriter.exec` offers `v5.channel.k8s.io` and `v4.channel.k8s.io` and takes what the server picks; attach is not built yet | Answered by default from 1.30 (?); kubectl uses it by default since 1.31 | `v4.channel.k8s.io`, without the half-close of input (`closeStdin` answers false) |
| `get` and `create` on `pods/exec` for a WebSocket exec | The RBAC a user needs; a 403 is `ExecFailureReason.FORBIDDEN` | `get` alone before 1.35; from 1.35 `get` and `create` (`AuthorizePodWebsocketUpgradeCreatePermission`, beta and on by default). Measured with curl on k3s 1.34.11 (`get` alone works, `create` alone is 403 "cannot get") and 1.37 (both needed) | A role with `get` only fails with 403 from 1.35 |
| Port-forward over WebSocket, `v4.channel.k8s.io` | `KubeWriter.portForward` and `forwardLocalPort` offer `v4.channel.k8s.io` alone, one WebSocket per connection. The API server passes that subprotocol through to the kubelet, which speaks port-forward over it (port frames first, a data and an error channel per port) | The kubelet's WebSocket port-forward is old (it predates the window by years (?)); measured on k3s 1.37.3. From 1.30 (`PortForwardWebsockets`, on by default from 1.31) the API server also accepts `SPDY/3.1+portforward.k8s.io`, SPDY tunnelled in WebSocket messages, which kubectl uses; it still passes every other subprotocol to the kubelet | No fallback. A server or proxy that refuses it fails with `PROTOCOL_NOT_SUPPORTED` |
| `get` and `create` on `pods/portforward` for a WebSocket port-forward | The RBAC a user needs; a 403 is `PortForwardFailureReason.FORBIDDEN` | As for exec: `get` alone before 1.35, `get` and `create` from 1.35 (`AuthorizePodWebsocketUpgradeCreatePermission`). Measured on k3s 1.37.3: `get` alone is 403 `pods "p" is forbidden: `, `create` alone 403 "cannot get", both work. On k3s 1.34.11 (`LivePortForwardTest`, 9 December 2026): `get` alone works, `create` alone is 403 | A role with `create` only, which was enough for kubectl's SPDY port-forward, fails with 403 |

**The floor.** Nothing the released versions call is newer than Kubernetes 1.28 without a fallback: the newest such
feature is `SelfSubjectReview`, which a consumer sends through the library. The library's own calls reach further back,
to server-side apply in 1.22. So "expected down to the floor" means down to 1.28 for a consumer that
sends one. This is derived from the table, not tested (?).

Exec over WebSocket will not move the floor, because it falls back to `v4.channel.k8s.io`. Port-forward does not move
it either, as far as known: it uses only `v4.channel.k8s.io`, which the API server passes through to the kubelet,
not the SPDY tunnel of 1.30 (?).

**Why port-forward does not speak SPDY.** kubectl sends port-forward as SPDY/3.1 tunnelled in WebSocket messages
(`SPDY/3.1+portforward.k8s.io`), so one WebSocket carries many connections as SPDY streams. SPDY/3.1 compresses its
headers with zlib and a fixed dictionary, which has no common Kotlin implementation on every target, and needs stream
and flow control windows on top: a large piece of protocol code for one feature. `v4.channel.k8s.io` works on every
server of the window and gives each connection its own WebSocket, which costs a TLS handshake per connection and
nothing else an app notices. If a server ever stops passing `v4.channel.k8s.io` to the kubelet, the SPDY tunnel is
the way back, behind the same `PortForwardConnection`.

Not a question of the Kubernetes version: TLS trust, client certificates, bearer tokens and OIDC. They depend on how
the cluster is set up, and `docs/integration/` describes them.

## Plan

The support policy in part 3 is decided. Part 1 is built. Part 2 is PROPOSED: it is the plan for an implementation
step and changes with what that step finds.

### 1. A version test matrix

Built, see "The test matrix" above: `compatibility.yml` with kind, one job per minor, `fail-fast` off, triggered
weekly, by pushes to `main` that touch the library, by hand, and by `workflow_call`; each run tests the commit it
starts from. Choices the step made, and why:

- **kind, not k3d:** kind runs the upstream API server on etcd, which is what a column "1.36" should mean; k3s is a
  distribution with its own datastore layer. k3d is used for work by hand.
- **What the first runs found,** by hand against kind on 7 December 2026: two tests
  of `LiveConformanceTest` held only on a long-lived k3s cluster. One expected more than one deployment in `kube-system`, where kind has only CoreDNS; it
  now pages through namespaces. The other asked for a 410 with a ConfigMap watch from version 1, which a cluster
  minutes old answers by replaying every object from its watch cache; it now watches a custom resource whose
  definition it has just created. After that the suite passed against all four node images of the table, with the
  steps of the workflow run by hand; those runs are not recorded as "tested".
- **Fixtures:** the two workloads the log tests read are in `compatibility/samples.yaml` (a subset of the
  sample manifest of the pock8s app's test cluster); `compatibility/samples.sh` applies them and waits until `web` is ready and
  `batch-worker` is unschedulable. The previous log tests create their own pods instead of the crash-looping
  `payments/api` of that manifest. A missing workload still skips the test locally; in the
  matrix a skipped test fails the job instead.
- **What the first runs on GitHub found** (7 December 2026): a rerun of a failed job did not change the summary,
  which read the first attempt's artifact; every attempt now has an artifact of its own, see "Reading a result".
  the previous log test, then `previousLogsOfACrashLoopingContainer`, timed out after 60 seconds on 1.37 and passed
  on the rerun; it had waited about 45 seconds in passing runs too. It read the crash-looping sample `payments/api`. Watched on a kind 1.37
  cluster, right after each crash the kubelet reports the container that just exited as the current one, so
  "previous" names the one before it, which is already removed, and the answer is a 200 that says "unable to
  retrieve container logs", until the next start or the kubelet's next sync of the pod, about 80 seconds later.
  The test, now `previousLogsOfARestartedContainer`, creates its own pod that crashes once and then runs (a marker
  in an `emptyDir` survives the restart), so the previous log stays readable. The pods the tests create pulled their images by tag from Docker
  Hub during the tests; they are pinned and pulled before the tests now.
- **The kubelet's log error is typed** (handled on 7 December 2026, the finding above): `logs` always asks for
  timestamps, and an answer that is nothing but `unable to retrieve container logs for <runtime>://<hex id>` fails
  the flow with `LogUnavailableReason.LOG_NOT_RETRIEVABLE`. The kubelet sources of the four minors write it the same
  way: after a zero-byte write has committed the 200, as the whole body, without timestamp and without line break,
  with follow too. `thePreviousLogOfACrashLoopingContainerIsTheWholeLogOrNotRetrievable` reads "previous" of a pod
  that keeps crashing until it has seen the whole log and that failure twice each; by hand it passed against kind
  1.34 and 1.37 and k3s 1.37 in 8 to 20 seconds. Watched on k3s 1.37 every 2 seconds, the failure lasted about as
  long as the back-off, at most about 85 seconds: about 13, 28, 46, 85 and 81 seconds after crashes with back-offs
  of 10 to 160 seconds.
- **The gate before a tag:** `release.yml` calls this workflow on the tagged commit, and the job that uploads to Maven Central
  waits for it: without a pass on every minor nothing is uploaded. A tag cannot move, so `CONTRIBUTING.md`, "The tag", asks
  for a green run on the commit before it is tagged.

### 2. The matrix is generated

- A script in this repository (`scripts/compatibility-matrix`, name proposed) reads the result files that
  `compatibility/results.py record` writes in every run and rewrites the table of this file between two markers. With `--check` it fails when the committed table differs; CI runs
  that.
- At a release the result files of the run for the release candidate are committed under
  `docs/compatibility/<version>/`, in the release commit, together with the regenerated table. The files name the
  commit they tested.
- Rows of released versions are frozen at the release: they are generated from the committed files of that version
  and never rewritten. The row "next" comes from the latest scheduled run on `main`.
- The notes of every release state the tested range, for example "tested against Kubernetes 1.34 to 1.37".

### 3. Support policy

Decided on 7 December 2026:

- kube-kmp tests the four newest Kubernetes minors.
- Older versions are best effort down to the floor the feature list above gives: "expected", never promised.
- A Kubernetes version is dropped only in a minor release of the library.
- The supported range is part of the 1.0 promise.

Until results are committed at a release (part 2), the matrix says "expected"; the latest run of
`compatibility.yml` says what is tested for the commit it ran on.
