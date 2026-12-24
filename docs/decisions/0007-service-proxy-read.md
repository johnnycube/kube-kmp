# 0007: A typed GET through the Service proxy, and no proxy in RawGet

Date: 22 December 2026 (before 1.0). Status: accepted. An app wants to read a cluster's Prometheus through the API server,
and the client refused every `proxy` segment.

## The need

An app that shows metrics of a cluster's own Prometheus reaches it through the API server: no second address, no second
credential, no route from the phone into the cluster network. The API server offers this as the `proxy` subresource of a
Service, `GET /api/v1/namespaces/<ns>/services/[scheme:]<name>[:port]/proxy/<path>`. Since 0.3.0 `RawGet`, `get` and the run-time
fence of the OkHttp engines refuse any `proxy` segment, because behind it a GET reaches a workload, a pod or a node, where it may
change things.

## Decision

`KubeClient.serviceProxyGet(ServiceProxyGet)`, a typed read for this one target:

- GET only. `ServiceProxyGet` has no method, no body and no headers but `Accept`; nothing in the library sends another verb
  through a proxy.
- A Service only, never a pod's or a node's proxy. The Service, namespace, port and scheme are validated names; the path the
  workload sees is split into segments that the library validates (no empty, `.` or `..` segment, no `%`, `\` or control
  character) and encodes, so a `?`, `#` or `/` in a segment never becomes a query, a fragment or another target. The query is
  pairs that the library encodes.
- The target is `[scheme:]name[:port]`, as the API server splits it at `:`: one part is the name, two are name and port,
  three are scheme, name and port. A scheme without port is therefore sent as `scheme:name:` with an empty port;
  `scheme:name` would name the Service `scheme`.
- Bounded: `maxBodyBytes` with a default of 4 MiB, never above the client's body limit, for the answer and for an error body; a
  `timeout` of its own, at most 5 minutes (the API server puts no limit on a proxied request), else the client's.
- An answer is final. A redirect is refused as everywhere; an error answer, a timeout or a lost connection is not tried again,
  because the workload may have worked on the request. Only an attempt that the engine proves never left (its connect
  failed, `EngineErrors.neverSent`) is, as for a write; the classified failure is not proof enough, since a reset whose cause
  is a refused connect of an earlier route reads as `Unreachable`.
- A 401 is final and never renews the credentials, also when it reads as the API server's own refusal of them
  (`isCredentialRejection`): the API server takes the credentials off before it forwards, so the workload's 401 says
  nothing about them, and the workload can send the API server's exact `Status`. The next call that is no proxy read
  renews them if they were the cause.
- The run-time fence of the OkHttp engines gets a third mark, given only to this call: a GET without `Upgrade` or method
  override whose decoded path is the base path, `api/v1/namespaces/<ns>/services/[scheme:]<service>[:port]/proxy` and what
  follows, with a DNS-1123 label as namespace, a DNS-1035 label as Service name, and no `.` or `..` segment anywhere. The
  client's own mark still refuses every `proxy` segment.
- `serviceProxyFailure` reads the API server's failures (Service not found, port not found, no endpoints, unreachable) from
  an error. The workload's answer passes the proxy unchanged and can imitate them: a hint, not a proof.
- It needs `get` on `services/proxy`. Granting that reaches every path of every Service in the namespace, from the API
  server's position in the network: the app asks for it per cluster and says so.

## Why not RawGet

`RawGet` takes free segments. Opening it to `proxy` would make every path behind a Service, pod or node a "read" of the
client, and the fence could no longer tell this call from a bug elsewhere in the client. A typed call keeps the decision
in one place: one validated target, one verb, one mark. `RawGet` and `get` keep refusing `exec`, `attach`, `portforward` and
`proxy`, and `ReadEntriesTest` allows a proxy path only to the two `serviceProxyGet` entries.

## Not now

`ServiceProxyGet` is a request object without `equals` and `hashCode`, like `RawGet`.

No pod or node proxy, no other verb, no headers, no streaming: an app that needs more talks to the workload in its own way.
`KubeClient` is an interface, so the new member is a break for a class that implements it outside the library; before 1.0
that is allowed. [Decision 0008](0008-api-before-the-freeze.md) has since made implementing it an opt-in.
