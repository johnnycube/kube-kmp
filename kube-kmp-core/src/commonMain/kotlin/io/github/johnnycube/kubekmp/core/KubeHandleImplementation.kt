package io.github.johnnycube.kubekmp.core

/**
 * Marks the handles that kube-kmp hands out and that only kube-kmp implements: `KubeWriter` of kube-kmp-writes, which
 * `writer(check)` returns, and the handles given to the block of a call, `ExecSession` and `PortForwardConnection` of
 * kube-kmp-stream and `LocalPortForward` of kube-kmp-client. New members are added to them in minor releases, so a
 * class outside the library that implements one may stop compiling with any of them. Using a handle needs no opt-in;
 * for a writer that means none beyond `KubeWriteApi`, which does not cover implementing one.
 *
 * Tests get real handles from `FakeKubeClient` of kube-kmp-testing, which runs the library's own sessions over a fake
 * connection. A class that implements a handle opts in with `@OptIn(KubeHandleImplementation::class)` and takes on
 * the risk the marker names; a class that delegates with `by` keeps compiling, but one compiled against an older
 * release lacks a new member until it is compiled again.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This handle gets new members in minor releases. Take the handle kube-kmp gives, also from FakeKubeClient.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
public annotation class KubeHandleImplementation
