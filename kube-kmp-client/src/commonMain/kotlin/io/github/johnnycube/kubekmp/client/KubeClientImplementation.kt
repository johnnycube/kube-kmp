package io.github.johnnycube.kubekmp.client

/**
 * Marks [KubeClient] as an interface that only kube-kmp implements: [KtorKubeClient], and `FakeKubeClient` of
 * kube-kmp-testing, the test double to use. New members are added to [KubeClient] in minor releases, so a class
 * outside the library that implements it may stop compiling with any of them. Calling a [KubeClient] needs no opt-in.
 *
 * A class that wraps a client with delegation (`class Logged(c: KubeClient) : KubeClient by c`) keeps compiling when a
 * member is added, as long as it overrides only some members: opt in with `@OptIn(KubeClientImplementation::class)` on
 * the class. Such a wrapper covers the reads: `writer(check)` is no member of [KubeClient] and throws
 * [IllegalArgumentException] on the wrapper, so take the writer from the wrapped client. A class that implements every
 * member itself takes on the risk the marker names.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "KubeClient gets new members in minor releases. Use FakeKubeClient in tests, or delegate with `by`.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
public annotation class KubeClientImplementation
