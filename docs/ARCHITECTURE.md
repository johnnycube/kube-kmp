# Architecture

How kube-kmp is put together, on one page. The [README](../README.md) says how to use it, [CONTRIBUTING.md](../CONTRIBUTING.md)
has the rules a change has to respect, [integration/](integration/) describes the API in detail, and [decisions/](decisions/) says
why the main things are so.

```mermaid
flowchart LR
    app[App or tool] --> client
    app -. only the module that writes .-> writes
    app --> config & authktor
    tests[Tests of the app] --> testing
    subgraph kube-kmp
        testing ==> client
        client[kube-kmp-client] ==> stream[kube-kmp-stream] ==> transport
        client --> writes[kube-kmp-writes]
        testing[kube-kmp-testing] --> writes
        writes ==> stream
        client ==> transport[kube-kmp-transport] ==> core[kube-kmp-core]
        authktor[kube-kmp-auth-ktor] ==> auth[kube-kmp-auth] ==> crypto[kube-kmp-crypto]
        authktor ==> transport
        auth ==> core
        transport --> crypto
        config[kube-kmp-config] ==> core
        config --> yaml[kube-kmp-yaml]
    end
    client -- HTTPS and WebSocket --> api[Kubernetes API server]
    authktor -- HTTPS --> oidc[OIDC provider]
```

A thick line is an exported dependency. On the JVM the thin ones between the modules reach nobody's compile classpath.

## Modules

- **`kube-kmp-core`** has `KubeObject`, an object of any kind over its JSON, the validated paths, the failures and the limits. It does
  no I/O.
- **`kube-kmp-transport`** says what a connection is (endpoint, trust, credentials, timeouts, retries) and makes the Ktor engines:
  OkHttp on the JVM and Android, Darwin on iOS, CIO for plain `http` where the caller opted in.
- **`kube-kmp-client`** is `KubeClient`, discovery, the informer and the log stream, and implements the writer.
- **`kube-kmp-stream`** is the channel protocol of exec and the sessions of exec and port-forward, over a socket it is given.
- **`kube-kmp-writes`** has the writer, the check a caller gives it and the types of a write. No code in it sends anything.
- **`kube-kmp-auth`** is the logic of an OIDC session without I/O, **`kube-kmp-auth-ktor`** its HTTP and the redirect of a login.
- **`kube-kmp-config`** reads a kubeconfig, **`kube-kmp-yaml`** YAML within limits. Both take text and open no file.
- **`kube-kmp-crypto`** has the hash and the random source of each platform, behind interfaces.
- **`kube-kmp-testing`** is a client without a network, for the tests of an app.
- `consumer-check` is not published. It proves with the compiler what a user of the library can and cannot do.

## The way of a read

1. A `ClusterConnection` names the endpoint, the trust and the source of credentials. `KubeClients.create` takes an engine for it
   from the pool, so that clusters with the same TLS setup share one.
2. A path is built only from validated references, never from text. What kinds exist comes from discovery.
3. The client asks the source for a credential, sends, and follows no redirect. A 401 renews the credential once; a failure that may
   pass is tried again within `RetryPolicy`.
4. The answer is read within a limit and becomes a `KubeObject`. What fails is a `KubeException`, without a token or a body in its
   message.

An informer keeps a list in step with a watch over the same client. A watch that ends or expires (410) is taken up again or listed anew.

## The way of a write

`client.writer(check)` gives a writer of the same client. Right before every attempt it asks the check with what is about to leave. A
write, an exec and a port-forward are sent once: only an attempt whose connect failed is tried again. On the OkHttp engines
a fence behind the queue (`SendGates`) lets out only marked reads and checked writes.

## Boundaries

- No feature needs a compiled model of a kind, and nothing here knows which kinds a cluster has.
- The protocols are pure and apart from I/O: they are tested without a server.
- Common code has no platform crypto and no storage. `TokenStore` is the caller's.
- The dumps in `<module>/api/` record the public API, and the build fails when one changes. Plumbing that modules share is marked
  `@InternalKubeKmpApi`.
- What each JVM artifact brings along is listed in an SBOM (`./gradlew writeSbom`), its licences checked against a list.
