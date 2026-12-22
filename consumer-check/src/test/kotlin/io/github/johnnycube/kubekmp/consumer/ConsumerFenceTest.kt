package io.github.johnnycube.kubekmp.consumer

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What the compiler lets a consumer of kube-kmp-client do. A JVM module without kube-kmp-writes cannot write
 * (`MISSING_DEPENDENCY_CLASS`: the classpath is the fence), and one with it cannot write without opting in to
 * KubeWriteApi (`OPT_IN_USAGE_ERROR`: the second wall, and on Kotlin/Native, where kube-kmp-writes is visible
 * transitively, the only one). Each probe is compiled by the Kotlin compiler of the build, in this test's JVM.
 */
class ConsumerFenceTest {
    private val readOnly = classpath("kubekmp.consumer.readOnly")
    private val withWrites = classpath("kubekmp.consumer.withWrites")

    @Test
    fun theReadOnlyClasspathHasNoWritesArtifact() {
        assertTrue(readOnly.split(java.io.File.pathSeparator).none { "kube-kmp-writes" in it }, readOnly)
        assertTrue(withWrites.split(java.io.File.pathSeparator).any { "kube-kmp-writes" in it }, withWrites)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactReads() {
        assertCompiles(READ, readOnly)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactCannotWriteEvenWithTheOptIn() {
        assertRefused(WRITE, readOnly, "MISSING_DEPENDENCY_CLASS", OPT_IN)
        assertRefused(APPLY, readOnly, "MISSING_DEPENDENCY_CLASS", OPT_IN)
    }

    @Test
    fun aModuleWithoutTheWritesArtifactCannotWriteThroughTheProvider() {
        assertRefused(PROVIDER, readOnly, "MISSING_DEPENDENCY_CLASS", OPT_IN, OPT_IN_INTERNAL)
    }

    @Test
    fun aModuleWithTheWritesArtifactCannotWriteWithoutTheOptIn() {
        assertRefused(WRITE, withWrites, "OPT_IN_USAGE_ERROR")
        assertRefused(APPLY, withWrites, "OPT_IN_USAGE_ERROR")
        assertRefused(PROVIDER, withWrites, "OPT_IN_USAGE_ERROR", OPT_IN_INTERNAL)
    }

    @Test
    fun aModuleWithTheWritesArtifactAndTheOptInWrites() {
        assertCompiles(WRITE, withWrites, OPT_IN)
        assertCompiles(APPLY, withWrites, OPT_IN)
    }

    /**
     * KubeClient gets members in minor releases, so implementing it needs an opt-in; calling it does not ([READ] compiles
     * without). A wrapper that delegates with `by` keeps compiling when a member comes, and opts in.
     */
    @Test
    fun implementingTheClientNeedsTheOptIn() {
        assertRefused(WRAPPER, readOnly, "OPT_IN_TO_INHERITANCE_ERROR")
        assertCompiles("@file:OptIn(io.github.johnnycube.kubekmp.client.KubeClientImplementation::class)\n$WRAPPER", readOnly)
    }

    /**
     * The handles a client gives out (a writer, an exec session, a port-forward connection, a local port-forward) get
     * members in minor releases too, so implementing one needs an opt-in, as a fake for a test would; using one does not.
     * The writes opt-in is given throughout: every consumer who writes has it, so it must not be what fences the writer.
     */
    @Test
    fun implementingAHandleNeedsTheOptIn() {
        assertCompiles(HANDLE_USE, withWrites, OPT_IN)
        assertRefused(HANDLES, withWrites, "OPT_IN_TO_INHERITANCE_ERROR", OPT_IN)
        val output = compile(HANDLES, withWrites, OPT_IN).second
        assertEquals(4, Regex("\\[OPT_IN_TO_INHERITANCE_ERROR]").findAll(output).count(), "one per handle in:\n$output")
        assertCompiles("@file:OptIn(io.github.johnnycube.kubekmp.core.KubeHandleImplementation::class)\n$HANDLES", withWrites, OPT_IN)
    }

    /** The Kotlin under "Usage" in the README, as one file. What it needs is imported by the package, as an IDE would by name. */
    @Test
    fun theUsageExamplesOfTheReadmeCompile() {
        val usage = java.io.File(classpath("kubekmp.consumer.readme")).readText().substringAfter("\n## Usage\n").substringBefore("\n## ")
        val examples = Regex("```kotlin\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(usage).map { it.groupValues[1] }
            .filterNot { it.startsWith("// settings.gradle.kts") }.toList()
        assertEquals(2, examples.size, usage)
        assertCompiles((listOf(README_IMPORTS) + examples).joinToString("\n"), withWrites)
    }

    private fun assertCompiles(source: String, classpath: String, vararg options: String) {
        val (code, output) = compile(source, classpath, *options)
        assertEquals(ExitCode.OK, code, output)
    }

    private fun assertRefused(source: String, classpath: String, diagnostic: String, vararg options: String) {
        val (code, output) = compile(source, classpath, *options)
        assertEquals(ExitCode.COMPILATION_ERROR, code, output)
        assertTrue("[$diagnostic]" in output, "expected $diagnostic in:\n$output")
    }

    private fun compile(source: String, classpath: String, vararg options: String): Pair<ExitCode, String> {
        val dir = createTempDirectory("consumer-check")
        try {
            val file = dir.resolve("Probe.kt").also { it.writeText(source) }
            val output = ByteArrayOutputStream()
            val code = PrintStream(output, true, Charsets.UTF_8).use { stream ->
                K2JVMCompiler().exec(
                    stream,
                    "-classpath",
                    classpath,
                    "-d",
                    dir.resolve("classes").toString(),
                    "-no-stdlib",
                    "-no-reflect",
                    "-jvm-target",
                    "17",
                    "-Xrender-internal-diagnostic-names",
                    *options,
                    file.toString(),
                )
            }
            return code to output.toString(Charsets.UTF_8)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun classpath(property: String) = System.getProperty(property) ?: fail("$property is not set")

    private companion object {
        const val OPT_IN = "-opt-in=io.github.johnnycube.kubekmp.writes.KubeWriteApi"
        const val OPT_IN_INTERNAL = "-opt-in=io.github.johnnycube.kubekmp.core.InternalKubeKmpApi"

        val README_IMPORTS = """
            package probe

            import io.github.johnnycube.kubekmp.client.*
            import io.github.johnnycube.kubekmp.core.*
            import io.github.johnnycube.kubekmp.transport.*
            import io.github.johnnycube.kubekmp.writes.*
        """.trimIndent()

        val READ = """
            package probe

            import io.github.johnnycube.kubekmp.client.KubeClient
            import io.github.johnnycube.kubekmp.core.KubeObject
            import io.github.johnnycube.kubekmp.core.ObjectRef

            suspend fun read(client: KubeClient, ref: ObjectRef): KubeObject = client.get(ref)
        """.trimIndent()

        val WRAPPER = """
            package probe

            import io.github.johnnycube.kubekmp.client.KubeClient
            import io.github.johnnycube.kubekmp.client.KubeList
            import io.github.johnnycube.kubekmp.client.ListOptions
            import io.github.johnnycube.kubekmp.core.CollectionRef

            class Counting(private val client: KubeClient) : KubeClient by client {
                var lists = 0
                override suspend fun list(target: CollectionRef, options: ListOptions): KubeList = client.list(target, options).also { lists++ }
            }
        """.trimIndent()

        val HANDLES = """
            package probe

            import io.github.johnnycube.kubekmp.client.LocalPortForward
            import io.github.johnnycube.kubekmp.stream.ExecSession
            import io.github.johnnycube.kubekmp.stream.PortForwardConnection
            import io.github.johnnycube.kubekmp.writes.KubeWriter

            abstract class ExecSessionFake : ExecSession
            abstract class ConnectionFake : PortForwardConnection
            abstract class LocalForwardFake : LocalPortForward
            abstract class WriterFake : KubeWriter
        """.trimIndent()

        val HANDLE_USE = """
            package probe

            import io.github.johnnycube.kubekmp.client.LocalPortForward
            import io.github.johnnycube.kubekmp.core.ObjectRef
            import io.github.johnnycube.kubekmp.stream.ExecSession
            import io.github.johnnycube.kubekmp.stream.PortForwardConnection
            import io.github.johnnycube.kubekmp.writes.KubeWriter

            fun names(session: ExecSession, connection: PortForwardConnection, forward: LocalPortForward): String =
                "${'$'}{session.protocol} ${'$'}{connection.port} ${'$'}{forward.pod}"

            suspend fun remove(writer: KubeWriter, ref: ObjectRef) = writer.delete(ref)
        """.trimIndent()

        val WRITE = """
            package probe

            import io.github.johnnycube.kubekmp.client.DeleteResult
            import io.github.johnnycube.kubekmp.client.KubeClient
            import io.github.johnnycube.kubekmp.client.writer
            import io.github.johnnycube.kubekmp.core.ObjectRef

            suspend fun write(client: KubeClient, ref: ObjectRef): DeleteResult = client.writer().delete(ref)
        """.trimIndent()

        val APPLY = """
            package probe

            import io.github.johnnycube.kubekmp.client.ApplyOptions
            import io.github.johnnycube.kubekmp.client.KubeClient
            import io.github.johnnycube.kubekmp.client.serverSideApply
            import io.github.johnnycube.kubekmp.client.writer
            import io.github.johnnycube.kubekmp.core.KubeObject
            import io.github.johnnycube.kubekmp.core.ObjectRef

            suspend fun apply(client: KubeClient, ref: ObjectRef, obj: KubeObject): KubeObject =
                client.writer().serverSideApply(ref, obj, ApplyOptions("probe"))
        """.trimIndent()

        val PROVIDER = """
            package probe

            import io.github.johnnycube.kubekmp.client.DeleteResult
            import io.github.johnnycube.kubekmp.client.KubeClient
            import io.github.johnnycube.kubekmp.client.KubeWriterProvider
            import io.github.johnnycube.kubekmp.core.ObjectRef

            suspend fun write(client: KubeClient, ref: ObjectRef): DeleteResult =
                (client as KubeWriterProvider).writer { true }.delete(ref)
        """.trimIndent()
    }
}
