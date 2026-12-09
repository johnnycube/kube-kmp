package io.github.johnnycube.kubekmp.writes

/**
 * Marks the calls that change a cluster or run code in it: [KubeWriter], and the entry of kube-kmp-client that hands
 * one out. Opt in only in the module that is meant to write, best in its build file:
 * `compilerOptions { optIn.add("io.github.johnnycube.kubekmp.writes.KubeWriteApi") }`.
 *
 * The marker is the signal for readers and a second wall, not the fence: `@Suppress("OPT_IN_USAGE_ERROR")` opens it
 * without a word. The fence is the classpath: the client is to depend on this artifact with `implementation` (from
 * 0.3.0), so a JVM or Android module that does not declare kube-kmp-writes itself cannot name a writer, and no
 * annotation in its sources changes that. On Kotlin/Native the klibs of a dependency's dependencies are visible, so there only the
 * marker stands.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "This call changes the cluster.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
@MustBeDocumented
public annotation class KubeWriteApi
