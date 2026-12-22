package io.github.johnnycube.kubekmp.consumer

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.FieldVisitor
import org.jetbrains.org.objectweb.asm.Handle
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The files PublicApi*.kt use every public declaration of the published modules, so that a change of any of them does not
 * compile; one file per group of modules. The JVM dumps in api/, which checkKotlinAbi ties to the compiled code, say what
 * there is, without what compatibility/api-baseline/internal.txt and experimental.txt list (outside the promise, rule 6 of
 * the README); the class files of PublicApi*.kt say what they use. Named arguments do not notice two parameters that change
 * places, so what has neighbours of one type is also called by position, in PositionalCallsTest. Ported from talos-kmp.
 */
class PublicApiTest {
    private val root = File(System.getProperty("kubekmp.consumer.root") ?: fail("kubekmp.consumer.root is not set"))
    private val dumps = MODULES.associateWith { root.resolve("$it/api/$it.api").readLines() }
    private val outside = listOf("internal.txt", "experimental.txt").flatMap { name ->
        root.resolve("compatibility/api-baseline/$name").readLines().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") && "|" !in it }.map { it.replace(" ", "") }
    }
    private val sources = root.resolve("consumer-check/src/test/kotlin").walk().filter(::isGuard).toList()
    private val sourceText = sources.joinToString("\n") { it.readText() }
    private val classes = File(PublicApiTest::class.java.protectionDomain.codeSource.location.toURI()).walk()
        .filter { it.extension == "class" }.map { it.readBytes() }.toList()
    private val guard = Uses(classes) { it != null && isGuard(File(it)) }
    private val positional = Uses(classes) { it == "PositionalCallsTest.kt" }

    @Test
    fun everyPublicDeclarationIsUsed() {
        val missing = dumps.flatMap { (module, dump) -> declarations(dump).filterNot { it in guard }.map { "$module: $it" } }
        assertEquals(emptyList(), missing, "use them in PublicApi*.kt")
    }

    @Test
    fun whatHasNeighbouringParametersOfOneTypeIsCalledByPosition() {
        val swappable = dumps.values.flatMap(::declarations).filter(::hasNeighboursOfOneType)
        assertTrue(swappable.size >= 60, "$swappable")
        assertEquals(emptyList(), swappable.filterNot { it in positional }, "call them by position in PositionalCallsTest")
    }

    /** Not the twins with a mask, which a call that leaves an argument out uses. */
    private fun hasNeighboursOfOneType(declaration: String): Boolean {
        if ("\$default(" in declaration || DEFAULTED_CONSTRUCTOR in declaration) return false
        return parameters(declaration).zipWithNext().any { (first, second) -> first == second }
    }

    @Test
    fun theLookupSeesEveryDumpAndWhatIsMissing() {
        assertTrue(sources.size >= 2, "$sources")
        for ((module, dump) in dumps) assertTrue(declarations(dump).size >= 10, "$module: ${declarations(dump)}")
        val ref = "io/github/johnnycube/kubekmp/core/GroupVersionResource"
        val added = listOf(
            "public final class $ref {",
            "\tpublic final fun getGroup ()Ljava/lang/String;",
            "\tpublic final fun getShortNames ()Ljava/util/List;",
            "\tpublic final fun getPlural ()Ljava/lang/String;",
            "\tpublic fun toString ()Ljava/lang/String;",
            "}",
        )
        assertEquals(
            listOf("$ref.getShortNames()Ljava/util/List;", "$ref.getPlural()Ljava/lang/String;"),
            declarations(added).filterNot { it in guard },
        )
    }

    @Test
    fun whatTheBaselineLeavesOutNeedsNoUse() {
        val requests = "io/github/johnnycube/kubekmp/client/RequestSpec"
        val options = "io/github/johnnycube/kubekmp/client/GetOptions"
        val dump = listOf(
            "public final class $requests {",
            "\tpublic final fun getPath ()Ljava/lang/String;",
            "}",
            "public final class $options {",
            "\tpublic final fun toQuery ()Ljava/util/List;",
            "\tpublic final fun getResourceVersion ()Ljava/lang/String;",
            "}",
        )
        assertEquals(listOf("$options.getResourceVersion()Ljava/lang/String;"), declarations(dump))
    }

    @Test
    fun aConstructorHiddenBehindAWiderOneAndItsDefaultsNeedNoUse() {
        val limits = "io/github/johnnycube/kubekmp/yaml/YamlEncodeOptions"
        val grown = listOf(
            "public final class $limits {",
            "\tpublic fun <init> ()V",
            "\tpublic synthetic fun <init> (II)V",
            "\tpublic fun <init> (III)V",
            "\tpublic synthetic fun <init> (IIII$MARKER)V",
            "\tpublic synthetic fun <init> (III$MARKER)V",
            "}",
        )
        assertEquals(
            listOf("$limits.<init>(III)V", "$limits.<init>(IIII$MARKER)V"),
            declarations(grown),
        )
        // Beside a constructor that is not hidden the twin is the one that a call with defaults uses.
        val visible = grown.map { it.replace("synthetic fun <init> (II)V", "fun <init> (II)V") }
        assertContains(declarations(visible), "$limits.<init>(III$MARKER)V")
        // An unsigned parameter is a J with a marker.
        val unsigned = listOf("J$MARKER", "JI$MARKER", "JZ$MARKER", "JZI$MARKER").map { "\tpublic synthetic fun <init> ($it)V" }
        assertEquals(listOf("$limits.<init>(JZI$MARKER)V"), declarations(listOf(grown.first()) + unsigned + "}"))
        assertEquals(listOf("$limits.<init>(JI$MARKER)V"), declarations(listOf(grown.first()) + unsigned.take(2) + "}"))
    }

    /** The members of a JVM dump as `owner.name(descriptor)`, with the `$default` twins that stand for default arguments. */
    private fun declarations(dump: List<String>): List<String> {
        var owner = ""
        val members = dump.mapNotNull { line ->
            CLASS.find(line)?.let { owner = it.groupValues[1] }
            MEMBER.find(line)?.destructured?.let { (_, name, descriptor) -> "$owner.$name$descriptor" }
        }.toSet()
        owner = ""
        return dump.mapNotNull { line ->
            CLASS.find(line)?.let { owner = it.groupValues[1] }
            val (modifiers, name, descriptor) = MEMBER.find(line)?.destructured ?: return@mapNotNull null
            val constructor = name == "<init>"
            when {
                name in GENERATED -> null
                // For code compiled before the interface had its defaults itself; today's calls the twin of the interface.
                owner.endsWith("\$DefaultImpls") -> null
                // Outside the promise: plumbing marked InternalKubeKmpApi, and what is experimental.
                outside.any { owner == it || owner.startsWith("$it\$") || "$owner.$name$descriptor" == it } -> null
                // Its value is compiled into the caller, so only the source shows the use.
                CONSTANT.matches("$modifiers $descriptor") && Regex("\\b$name\\b").containsMatchIn(sourceText) -> null
                // What the compiler adds for Java when every parameter has a default; Kotlin calls the twin with the mask.
                constructor && descriptor == "()V" && DEFAULTED_CONSTRUCTOR in dump.constructorsOf(owner) -> null
                // The static twin of a @JvmStatic function of the companion, for Java; a Kotlin call uses the companion's.
                "static" in modifiers && "$owner\$Companion.$name$descriptor" in members -> null
                // A bridge that the compiler adds beside an override with a narrower type; no source can name it.
                !constructor && "synthetic" in modifiers && "static" !in modifiers -> null
                // Hidden: kept for compiled code, and no source can name it.
                constructor && "synthetic" in modifiers &&
                    (DEFAULTED_CONSTRUCTOR !in descriptor || isTwinOfHidden(descriptor, dump.constructorsOf(owner))) -> null
                else -> "$owner.$name$descriptor"
            }
        }
    }

    /**
     * The twin that stands for the defaults of a hidden constructor: hidden with it, though the dump does not say so. It has
     * the parameters, a mask for each 32 of them and the marker. With an unsigned parameter every constructor is `synthetic`
     * and has the marker; hidden is then the one that a wider constructor begins with, as rule 1 of the README has it.
     */
    private fun isTwinOfHidden(descriptor: String, constructors: String): Boolean {
        val all = parameters(descriptor).dropLast(1)
        val own = all.indices.map { all.take(it) }.first { it.size + (it.size + 31) / 32 == all.size }
        val others = constructors.lines().mapNotNull { MEMBER.find(it)?.destructured }.filter { (_, _, other) -> other != descriptor }
            .map { (modifiers, _, other) -> ("synthetic" in modifiers) to parameters(other) }
        val wider = others.map { (_, other) -> other - MARKER }.any { it.size > own.size && it.take(own.size) == own }
        return (true to own) in others || (wider && (true to own + MARKER) in others)
    }

    private fun parameters(declaration: String): List<String> =
        PARAMETER.findAll(declaration.substringAfter('(', "").substringBefore(')')).map { it.value }.toList()

    private fun List<String>.constructorsOf(owner: String): String {
        val start = indexOfFirst { CLASS.find(it)?.groupValues?.get(1) == owner }
        return drop(start).takeWhile { it != "}" }.filter { "fun <init>" in it }.joinToString("\n")
    }

    /** What the class files of the source files that [source] accepts call, read and override. */
    private class Uses(classes: List<ByteArray>, source: (String?) -> Boolean) {
        private val used = mutableSetOf<String>()

        init {
            for (bytes in classes) {
                val found = mutableSetOf<String>()
                var file: String? = null
                ClassReader(bytes).accept(Collector({ file = it }, found), 0)
                if (source(file)) used += found
            }
            check(used.isNotEmpty()) { "no class of the sources" }
        }

        operator fun contains(declaration: String): Boolean = declaration in used
    }

    private class Collector(
        private val source: (String?) -> Unit,
        private val found: MutableSet<String>,
    ) : ClassVisitor(Opcodes.ASM9) {
        private var supertypes = emptyList<String>()

        override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
            supertypes = listOfNotNull(superName) + interfaces.orEmpty()
        }

        override fun visitSource(source: String?, debug: String?) = source(source)

        override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor? = null

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<String>?,
        ): MethodVisitor {
            // An override uses what it overrides.
            if (name != "<init>") supertypes.forEach { found += "$it.$name$descriptor" }
            return object : MethodVisitor(Opcodes.ASM9) {
                override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                    found += "$owner.$name$descriptor"
                }

                override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                    found += "$owner.$name$descriptor"
                }

                override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: Handle, vararg arguments: Any?) {
                    // A lambda that stands for an interface with one method.
                    found += "${descriptor.substringAfterLast(')').removePrefix("L").removeSuffix(";")}.$name${arguments.firstOrNull()}"
                }
            }
        }
    }

    private companion object {
        val MODULES = listOf(
            "kube-kmp-core", "kube-kmp-crypto", "kube-kmp-yaml", "kube-kmp-transport", "kube-kmp-stream", "kube-kmp-client",
            "kube-kmp-writes", "kube-kmp-config", "kube-kmp-auth", "kube-kmp-auth-ktor", "kube-kmp-testing",
        )
        val CLASS = Regex("""^public .*\b(?:class|interface) (io/\S+)""")
        val MEMBER = Regex("""^\tpublic (.*)\b(?:fun|field) (\S+) (\S+)$""")
        val CONSTANT = Regex("""static final +([ZBCSIJFD]|Ljava/lang/String;)""")
        val PARAMETER = Regex("""\[*(?:[ZBCSIJFD]|L[^;]+;)""")
        val GENERATED = setOf("equals", "hashCode", "toString", "values", "valueOf", "getEntries")
        const val MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
        const val DEFAULTED_CONSTRUCTOR = "I$MARKER"

        /** The files PublicApi*.kt, PublicApiTest.kt aside. */
        fun isGuard(file: File): Boolean = file.name.startsWith("PublicApi") && file.name.endsWith(".kt") && file.name != "PublicApiTest.kt"
    }
}
