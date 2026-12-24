# Compatibility

Which kube-kmp version can talk to which Kubernetes version. As of 24 December 2026.

1.0.0 is tested on each of 1.34, 1.35, 1.36 and 1.37: all 62 live tests passed on 24 December 2026, by hand on a development machine,
on k3s and not on kind (note 6). No version before it has committed result files, so none of them is recorded as tested.

A cell has one of three states:

| State | Meaning |
| --- | --- |
| **tested** | A live test of that library version ran against a cluster of that Kubernetes minor (kind in the workflow; k3s for 1.0.0, note 6) and passed, and its result file is committed under `docs/compatibility/<version>/`: library commit, server version, result per test. The run is of the release's last commit that changes the library; the release commit after it changes only the version, the API baseline and the documents |
| **expected** | No recorded test. The server features that library version uses exist in that Kubernetes minor, see "What decides compatibility" |
| **not supported** | Below the floor of the feature list. It may work; nobody checks it and no fix is promised |

"Best effort" in the column "older" is not a fourth state. It is "expected" for the minors between the floor and
the tested window, and nothing is promised for them. Below the floor the state is "not supported".

(?) marks a statement that is not confirmed.

## Matrix

| kube-kmp | older | 1.34 | 1.35 | 1.36 | 1.37 |
| --- | --- | --- | --- | --- | --- |
| 0.1.0 | best effort (expected down to the floor below) | expected | expected | expected | expected (1) |
| 0.1.1 | best effort (expected down to the floor below) | expected | expected | expected | expected (1) |
| 0.1.2 | best effort (expected down to the floor below) | expected | expected | expected | expected (2) |
| 0.1.3 | best effort (expected down to the floor below) | expected | expected | expected | expected (2) |
| 0.1.4 | best effort (expected down to the floor below) | expected (3) | expected (3) | expected (3) | expected (3) |
| 0.2.0 | best effort (expected down to the floor below) | expected (4) | expected (4) | expected (4) | expected (4) |
| 0.3.0 | best effort (expected down to the floor below) | expected (5) | expected (5) | expected (5) | expected (5) |
| 0.3.1 | best effort (expected down to the floor below) | expected (5) | expected (5) | expected (5) | expected (5) |
| 0.4.0 | best effort (expected down to the floor below) | expected (5) | expected (5) | expected (5) | expected (5) |
| 0.5.0 | best effort (expected down to the floor below) | expected (5) | expected (5) | expected (5) | expected (5) |
| 1.0.0 | best effort (expected down to the floor below) | tested (6) | tested (6) | tested (6) | tested (6) |
| next (`main`) | best effort (expected down to the floor below) | expected | expected | expected | expected |

The four numbered columns are the four newest Kubernetes minors: the window kube-kmp tests, as decided on
7 December 2026. Older versions are best effort down to the floor the feature list gives: "expected", never
promised. 1.37 is the newest minor this repository has met: kubectl v1.37.3 and k3s v1.37.3+k3s1. On
7 December 2026 it is also the newest Kubernetes minor released (release tags of the upstream
repository); the workflow warns when a newer one appears.

The runs behind the numbers. "The live suite" is the one of the version it ran on; it grew with the library.

1. 0.1.0 and 0.1.1: the live suite was run by hand against a throwaway k3d cluster while they were written, not at the tag. The
   version of that server was not recorded.
2. 0.1.2 and 0.1.3: no run. `kube-kmp-client` is the code of 0.1.1 in both.
3. 0.1.4: `compatibility.yml` passed on GitHub on all four minors, on kind, on 7 December 2026. The run was in an earlier,
   private copy of this repository and cannot be opened, and its result files were not committed. It ran for the library code
   that 0.1.4 holds.
4. 0.2.0: no run on kind. On 8 December 2026, by hand on k3s, 45 of 45 tests passed on each of `v1.34.11+k3s1`, `v1.35.5+k3s1`,
   `v1.36.7+k3s1` and `v1.37.3+k3s1`.
5. 0.3.0 to 0.5.0: no run of the whole suite for a released version. On 9 December 2026, before 0.3.0, 53 of 53 passed by hand on
   k3s `v1.34.11+k3s1` and `v1.37.3+k3s1`; the library changed between that run and the tag. For 0.4.0, `LiveApplyTest` was run by
   hand on k3s `v1.37.3+k3s1`.
6. 1.0.0: 62 of 62 passed, none skipped, on each of `v1.34.11+k3s1`, `v1.35.5+k3s1`, `v1.36.7+k3s1` and `v1.37.3+k3s1`, on
   24 December 2026, for commit 03be92d, the last one that changes the library. No run on GitHub and none on kind is recorded for it:
   this one was made by hand on a development machine, with `images.sh`, `samples.sh`, the test classes and `results.py` of
   `compatibility.yml`, against one throwaway k3d cluster per minor, one at a time, from the images `rancher/k3s:v1.34.11-k3s1`,
   `rancher/k3s:v1.35.5-k3s1`, `rancher/k3s:v1.36.7-k3s1` and `rancher/k3s:v1.37.3-k3s1`. So the patch versions are those of k3s, not
   those of the kind images below. The result files in [docs/compatibility/1.0.0/](compatibility/1.0.0/) name each image by digest,
   and the last commit that changes the library, the one directly before the release commit.
   What differed from the workflow, beside k3d and k3s: `samples.sh` reads the admin kubeconfig where kind has it,
   `/etc/kubernetes/admin.conf`, and in each k3s node that path was a symlink to k3s's own kubeconfig, made by hand; the cluster had no
   Traefik, no k3d load balancer, and three CPUs at most; Gradle ran with the limits of that machine. The tests, the images they
   start and the rule that none may be skipped were the same.
   The minors differ in one answer the suite sees: for a missing Service, asked for without a port number, 1.34 to 1.36 answer 404,
   where 1.37 finds no endpoints. The KDoc of `ServiceProxyFailure` says so, and the test takes either answer.

What the code and its documentation call "seen on 1.37" (the wording of apply, exec and port-forward failures) comes from k3s
`v1.37.3+k3s1` with containerd.

`ci.yml` sets neither `KUBEKMP_IT_KUBECONFIG` nor `KUBEKMP_IT_DEX_ISSUER`, so the build skips the live tests. The
workflow `compatibility.yml` runs them against every supported minor, see "The test matrix".

## The test matrix

`.github/workflows/compatibility.yml` creates one throwaway kind cluster per minor of the table below, applies the
sample workloads of `compatibility/samples.yaml` and runs the live suite against it: `LiveConformanceTest` (with the
informer and the 410 test), `LiveApplyTest`, `LiveExecTest`, `LivePortForwardTest`, `LiveInformerTest` (the
informer while its connections are reset) and `LiveServiceProxyTest` in `kube-kmp-client`, `LiveWriteContractTest` in `kube-kmp-testing`.
`LiveDexLoginTest` is not part of it: it tests a login against Dex and says nothing about a Kubernetes version.

It runs every Monday on `main`, on every push to `main` that changes the library, its build or the test setup, and by
hand ("Run workflow", on the branch or tag chosen under "Use workflow from"). `release.yml` runs it on a release tag before
the upload. Not on pull requests, to keep those quick: it takes four runners at once, for about 5 minutes on 7 December 2026, with
fewer tests than now. GitHub disables a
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
`/version` answers it (those of 1.0.0 name k3d and its k3s image instead, note 6); the job fails when that minor is not the
column's. A green run is "tested" for that commit only, and changes no cell of the matrix above by itself: a
release commits the result files of its run and sets its row (`CONTRIBUTING.md`, "The tag").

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
| Port-forward over WebSocket, `v4.channel.k8s.io` | `KubeWriter.portForward` and `forwardLocalPort` offer `v4.channel.k8s.io` alone, one WebSocket per connection. The API server passes that subprotocol through to the kubelet, which speaks port-forward over it (port frames first, a data and an error channel per port) | The kubelet's WebSocket port-forward is old (it predates the window by years (?)); the frames were looked at by hand on k3s 1.37.3, and `LivePortForwardTest` passed on k3s 1.34 to 1.37 (note 6). From 1.30 (`PortForwardWebsockets`, on by default from 1.31) the API server also accepts `SPDY/3.1+portforward.k8s.io`, SPDY tunnelled in WebSocket messages, which kubectl uses; it still passes every other subprotocol to the kubelet | No fallback. A server or proxy that refuses it fails with `PROTOCOL_NOT_SUPPORTED` |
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

## Why the test matrix is built like this

- **kind, not k3d:** kind runs the upstream API server on etcd, which is what a column "1.36" should mean; k3s is a
  distribution with its own datastore layer. k3d is used for work by hand, and was for the recorded run of 1.0.0 (note 6).
- **The tests hold on a fresh cluster and on an old one.** The paging test goes through namespaces, because kind has a single
  deployment in `kube-system`. The 410 test watches a custom resource whose definition it has just created: a cluster
  minutes old answers a watch from version 1 by replaying every object from its watch cache, not with a 410.
- **Fixtures:** the two workloads the log tests read are in `compatibility/samples.yaml`. `compatibility/samples.sh` applies them
  and waits until `web` is ready and `batch-worker` is unschedulable. A missing workload skips the test in a run by hand; in the
  matrix a skipped test fails the job.
- **The tests of a previous log make their own pods.** Right after a crash the kubelet reports the container that just exited as the
  current one, so "previous" names the one before it, which is already removed, and the answer is a 200 that says "unable
  to retrieve container logs", until the next start or the kubelet's next sync of the pod, up to about 85 seconds later on
  1.37. `previousLogsOfARestartedContainer` therefore uses a pod that crashes once and then runs (a marker in an `emptyDir`
  survives the restart), so its previous log stays readable.
- **The kubelet's log error is typed.** `logs` always asks for timestamps, and an answer that is nothing but
  `unable to retrieve container logs for <runtime>://<hex id>` fails the flow with `LogUnavailableReason.LOG_NOT_RETRIEVABLE`. The
  kubelet sources of the four minors write it the same way: after a zero-byte write has committed the 200, as the whole
  body, without timestamp and without line break, with follow too.
  `thePreviousLogOfACrashLoopingContainerIsTheWholeLogOrNotRetrievable` reads "previous" of a pod that keeps crashing until
  it has seen the whole log and that failure twice each.
- **The gate before a tag:** `release.yml` calls this workflow on the tagged commit, and the job that uploads to Maven Central
  waits for it: without a pass on every minor nothing is uploaded. A tag cannot move, so `CONTRIBUTING.md`, "The tag", asks
  for a green run on the commit before it is tagged.

## Not built yet

The matrix above is kept by hand, also where a release has committed its result files. A script (not written yet) is to generate
it from those files, which `compatibility/results.py record` writes. Rows of released versions then stay as they were at the
release, and CI checks that the table is the generated one.

## Support policy

Decided on 7 December 2026:

- kube-kmp tests the four newest Kubernetes minors.
- Older versions are best effort down to the floor the feature list above gives: "expected", never promised.
- A Kubernetes version is dropped only in a minor release of the library.
- The supported range is part of the 1.0 promise.

A release without committed result files says "expected" in the matrix; the latest run of `compatibility.yml` says what is
tested for the commit it ran on.
