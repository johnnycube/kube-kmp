package io.github.johnnycube.kubekmp.core

/**
 * Marks plumbing that the kube-kmp modules share with each other: JSON helpers, query builders, media types,
 * request and response codecs.
 *
 * These declarations are public only because Kotlin has no visibility between the modules of one library.
 * They are not part of the supported API, can change in any release, and need an explicit opt-in.
 * Consumers read objects through the accessors of [KubeObject] and talk to a cluster through `KubeClient`.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal plumbing of kube-kmp. It can change in any release without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
    AnnotationTarget.CONSTRUCTOR,
)
@MustBeDocumented
public annotation class InternalKubeKmpApi
