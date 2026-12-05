# kube-kmp

A Kotlin Multiplatform Kubernetes client: pure Kotlin, dynamic first, discovery driven.

Status: early. The core model, transport and client contracts, discovery, the informer state
machine, the stream codec, OIDC session logic and kubeconfig mapping exist and are tested. The
HTTP client on Ktor is not written yet. `kube-kmp-testing` has a fake client for consumers' tests.

```kotlin
val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
ResourcePaths.item(pods.obj("api-1", "shop").subresource("log"))   // /api/v1/namespaces/shop/pods/api-1/log

val pod = KubeObject.parse(json)
pod.condition("Ready")?.status                     // works for any kind, including CRDs
```

Targets: JVM (also used by Android), iOS. Web follows.

License: Apache 2.0.
