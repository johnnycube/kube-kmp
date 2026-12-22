package io.github.johnnycube.kubekmp.consumer

import org.jetbrains.kotlin.cli.common.ExitCode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every Kotlin example of README.md compiles as a consumer with every module and the writes opt-in would compile it. An
 * example is the body of a function; what it leaves open (`json`, `pods`, ...) comes from [PRELUDE] and the function's
 * parameters, and what it names is imported by the package, as an IDE would by name. An excerpt of a build file is left
 * out: its first line says what it is.
 */
class ReadmeExamplesTest {
    private val readme = File(System.getProperty("kubekmp.consumer.readme") ?: fail("kubekmp.consumer.readme is not set")).readText()

    private val examples: List<String> = FENCED.findAll(readme).map { it.groupValues[2].trimIndent() }
        .filterNot { it.startsWith("// build.gradle.kts") || it.startsWith("// settings.gradle.kts") }.toList()

    @Test
    fun theExamplesCompile() {
        assertTrue(examples.size >= 3, "the README has its examples: ${examples.size}")
        examples.forEachIndexed { index, example ->
            val (code, output) = compileAsConsumer(source(example), consumerClasspath(withWrites = true))
            assertEquals(ExitCode.OK, code, "example ${index + 1} of README.md:\n$example\n$output")
        }
    }

    @Test
    fun anExampleThatDoesNotCompileIsFound() {
        val (code, output) = compileAsConsumer(source("client.restart(pods)"), consumerClasspath(withWrites = true))
        assertEquals(ExitCode.COMPILATION_ERROR, code, output)
    }

    private fun source(example: String) = "$PRELUDE\nprivate suspend fun example($PARAMETERS) {\n$example\n}\n"

    private companion object {
        val FENCED = Regex("""^( *)```kotlin\n(.*?)^\1```$""", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

        const val PARAMETERS = "client: KubeClient, pods: ResourceRef, json: String"

        val PRELUDE = """
            package probe

            import io.github.johnnycube.kubekmp.client.*
            import io.github.johnnycube.kubekmp.core.*
            import io.github.johnnycube.kubekmp.transport.*
            import io.github.johnnycube.kubekmp.writes.*
        """.trimIndent()
    }
}
