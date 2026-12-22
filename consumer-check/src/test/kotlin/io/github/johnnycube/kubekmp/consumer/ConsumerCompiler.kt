package io.github.johnnycube.kubekmp.consumer

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.fail

/** The compiler option that opts a consumer in to the writes. */
internal const val WRITES_OPT_IN = "-opt-in=io.github.johnnycube.kubekmp.writes.KubeWriteApi"

/** The compile classpath of a module that depends on kube-kmp-client, and on every other module when [withWrites]. */
internal fun consumerClasspath(withWrites: Boolean): String = consumerClasspath(if (withWrites) "withWrites" else "readOnly")

/** One of the classpaths of consumer-check's build file by its name there. */
internal fun consumerClasspath(name: String): String {
    val property = "kubekmp.consumer.$name"
    return System.getProperty(property) ?: fail("$property is not set")
}

/** Compiles [source] against [classpath] with the Kotlin compiler of the build, in this JVM: how it ended and what it said. */
internal fun compileAsConsumer(source: String, classpath: String, vararg options: String): Pair<ExitCode, String> {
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
