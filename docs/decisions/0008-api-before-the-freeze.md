# 0008: Four API questions before the freeze

Date: 22 December 2026 (before 1.0). Status: accepted. The API review before 1.0 left four questions open: who may implement
`KubeClient`, the default body limit of the Service proxy read, a constant that Java cannot read, and a body limit for lists
and raw reads. From 1.0 on each answer holds for the whole major version.

## 1. Only kube-kmp implements `KubeClient`

`KubeClient` is an interface with abstract members. Every new member, as `serviceProxyGet` was in
[decision 0007](0007-service-proxy-read.md), breaks a class outside the library that implements it, and after 1.0 a
break needs a new major version. Kubernetes keeps adding what a client may want to call.

Decision: `KubeClient` carries `@SubclassOptInRequired(KubeClientImplementation::class)`. `KubeClientImplementation` is a
`RequiresOptIn` marker at level `ERROR`: a class that implements `KubeClient` does not compile without
`@OptIn(KubeClientImplementation::class)`, and calling a client needs nothing. kube-kmp implements it twice, `KtorKubeClient`
and `FakeKubeClient` of kube-kmp-testing, and opts in for both. `FakeKubeClient` is the test double the library supports: it
gets each new member in the release that adds it.

So a minor release may add a member to `KubeClient`, abstract or not. A consumer that opted in has accepted that.

- A wrapper that changes one or two answers delegates the rest with `by` (`class Logged(c: KubeClient) : KubeClient by
  c`) and opts in. Delegation gets new members from the delegate, so such a wrapper keeps compiling. A wrapper compiled
  against an older release lacks the new member until it is compiled again: calling that member on it fails with
  `AbstractMethodError`. The tests of this library use wrappers like that around the fake.
- So the library's own code keeps calling only the members it called before: an informer, an extension or the writer
  of 1.x calls a member added in 1.x only when the caller asked for new API. A wrapper compiled against 1.0 then fails
  only where its user calls the new member, never in code that worked before.
- A consumer that has such wrappers, in its tests for example, adds the opt-in when it takes the release.
- A wrapper covers the reads. `writer(check)` is an extension, no member: it asks the client it is called on for its
  writer, finds none in a wrapper and throws `IllegalArgumentException`. It does not look through the wrapper, because
  writes that go past it would surprise the one who wrote it. Take the writer from the wrapped client.
- A class that implements every member itself breaks with the next member. That is what the marker warns of.
- Not chosen: default bodies for new members (for example one that throws `UnsupportedOperationException`). The compiler
  would accept an implementation that fails at run time, and a rule that every later member needs a default is a rule a
  reviewer has to remember. Not chosen either: a sealed or abstract class. `KubeClient` stays an interface, so delegation
  with `by` still works, and moving to a class would be a break of its own.
- `ConsumerFenceTest` in `consumer-check` compiles a delegating wrapper with and without the opt-in, against the classpath a
  consumer has: without it the compiler refuses (`OPT_IN_TO_INHERITANCE_ERROR`), with it the wrapper compiles. The ABI dumps do
  not record the annotation, so the test is what notices if it goes.

The same holds for the handles the library hands out, which a consumer receives and never needs to implement:
`KubeWriter` (kube-kmp-writes), which `client.writer(check)` returns, and the handles a call gives to its block,
`ExecSession` and `PortForwardConnection` (kube-kmp-stream) and `LocalPortForward` (kube-kmp-client). Each may get a
member in 1.x: a write verb or a subresource for the writer, a resize or an exit code for a session. They carry
`@SubclassOptInRequired(KubeHandleImplementation::class)`, a marker of kube-kmp-core at level `ERROR` that all three
modules can reach. `KubeWriteApi` does not do this job for the writer: it is the opt-in for writing at all, so every
consumer who writes has it and would get no warning when implementing a writer. Tests need no implementation of their
own: `FakeKubeClient` hands out its writer and the library's own sessions over a fake connection. `ConsumerFenceTest`
checks, with the writes opt-in given, that implementing any of the four needs the opt-in and that using them does not.

`DiscoveryCache` (kube-kmp-client) carries the same marker since the review before 1.0: `KtorKubeClient.discoveryCache`
hands one out, and it may get a member such as a listener for changes.

This replaces the last sentence of decision 0007 ("the new member is a break for a class that implements it outside the
library; before 1.0 that is allowed"): from now on a new member breaks only a class that opted in and implements every
member itself.

## 2. The Service proxy read keeps 4 MiB as its default

`ServiceProxyGet.DEFAULT_MAX_BODY_BYTES` is 4 MiB, against 32 MiB for the client (`KubeLimits.MAX_BODY_BYTES`). A constant
is frozen with 1.0, so the value had to be confirmed.

Decision: 4 MiB stays, and the limit stays a parameter of each call (`ServiceProxyGet.of(..., maxBodyBytes = ...)`, from 1
to `KubeLimits.MAX_BODY_BYTES`, never above the client's own limit).

- The first user is Prometheus. A `query_range` answer takes about 30 bytes of JSON per point (`[1734870000.123,"0.25"]`
  and a comma), so 4 MiB holds about 140,000 points: ten series at Prometheus's own limit of 11,000 points per series, or
  ninety series over a day at a 1-minute step. A chart on a phone shows fewer.
- The answer comes from a workload, not from the API server: it is the least trusted body the client reads. A small
  default keeps a wrong or hostile answer cheap, and a caller who knows its query is large names a larger limit for that
  call.
- The default is no promise that a query fits. Kept as it is, a larger default later would change what callers get
  without their asking; that is allowed within 1.x as it breaks no code, but it is not planned.

## 3. A maximum timeout that Java can read

`ServiceProxyGet.MAX_TIMEOUT` is a `Duration`. `Duration` is an inline class, so the getter is compiled with a mangled name
(`getMAX_TIMEOUT-UwyO8pc`) and returns a raw `long` in Duration's internal format: Java cannot call it in any useful way.

Decision: a constant `ServiceProxyGet.MAX_TIMEOUT_SECONDS: Long = 300`, a static field for Java. `MAX_TIMEOUT` stays for
Kotlin and is defined from it, so the two cannot drift. Nothing is removed: nothing is published yet, but a `Duration` is
what Kotlin code wants. `JavaAccessTest` reads both constants of the class as static `long` fields, the way Java does.

Not done here: `ServiceProxyGet.of` takes its `timeout` as a `Duration?`, and `ServiceProxyGet.timeout` returns one. From
Java the parameter can only be null (the client's timeouts), and the other durations of the library's API are as awkward
there. A Java-friendly overload is possible in a minor release, as an addition.

## 4. A body limit for lists and raw reads

The client reads every body up to `TransportLimits.maxBodyBytes`, 32 MiB by default. Only the Service proxy read could ask
for less. A consumer that parses at most 2 MiB of a list still made the client read up to
32 MiB.

Decision: an optional `maxBodyBytes: Long? = null`, the last parameter as [decision 0004](0004-api-that-can-grow.md) asks:

- on `ListOptions`, for one page of `list` and of `listTable`, and so of `listAll` and of the next page (`nextPage` keeps
  it). It goes there and not on `TableOptions`, because `TableOptions` also shapes `watchTable`, where a body limit means
  nothing (a watch has its line limit), and because a plain `list` needs it as much as a Table;
- on `RawGet`, through both `RawGet.of` factories.

Null keeps the client's limit; a value must be from 1 to `KubeLimits.MAX_BODY_BYTES`, and the smaller of it and the client's
limit applies, for the answer and for an error body. A larger body fails with `ResponseTooLarge`
(`KubeException.Transport`) before it is read whole, as every body limit does. A smaller `limit` per page is how a caller
reads a collection whose pages do not fit.

A delete of a collection takes `ListOptions` for its selectors, but not this limit: its answer comes after the delete, and
failing on it would hide that the objects are gone. `withoutPaging`, which builds its options, drops it.

`FakeKubeClient` holds the limits: a page of `list` or `listTable` is measured as the compact JSON `List` or `Table` the fake
would send, which is close to a server's answer but not the same to the byte; a `getRaw` answer by its bytes.

The binary signatures of the `ListOptions` constructor and of `RawGet.of` change. Decision 0004 keeps the old constructor,
hidden, for compiled code; that rule starts at 1.0. Before it, the next release changes binaries anyway (the data classes
went), and a hidden constructor added now would stay in the API for the whole of 1.x for no caller.
