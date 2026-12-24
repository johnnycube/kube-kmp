package io.github.johnnycube.kubekmp.writes

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Holds kube-kmp-writes to what it is for.
 *
 * One session for reads and writes: a writer is a view of an existing client, never a second login. This artifact can
 * only keep that true if it offers no other way to a writer and nothing that sets up a session. So:
 * - it declares the marker, `SendCheck`, `OutgoingWrite` with `WriteKind`, `ConnectionTrust` and `TrustKind`, and
 *   `KubeWriter`, and nothing else (`ConnectionTrust` only describes a trust, as text: it holds no certificate, key
 *   or TLS setting, and nothing takes it);
 * - its declarations name only an exact list of types: nothing of the transport, auth, config or Ktor, no client, no
 *   frame socket, no closeable. So nothing here takes a server, a credential, a TLS setting, an engine or a client;
 * - every member of every declaration, in both dumps, is pinned in `pinned-api.txt` (a test resource): `KubeWriter`
 *   has its seven writes with their exact signatures and nothing else (no login, no overload that takes a token, no
 *   close) and no supertype;
 * - `KubeWriter` is named only by its own headers and as the receiver of its default-argument bridges, so nothing here
 *   hands out a writer, the writer itself neither, also not wrapped in a list, a nullable type, a generic bound or a
 *   lambda: a writer comes from a client only;
 * - `SendCheck.allows` is not `suspend`: a check cannot start a login or ask the user at the last moment;
 * - nothing is `InternalKubeKmpApi`: the build keeps such declarations in this artifact's dumps, and the compiled
 *   classes must not carry the marker at all.
 *
 * The rules read the committed ABI dumps, which `checkKotlinAbi` ties to the compiled code (JVM, and the klib of the
 * iOS targets, where generics are not erased). Two more read the compiled JVM classes themselves. Every rule is shown
 * to fire on a planted fixture (the `...SeesPlanted...` tests), so a rule that silently stops matching is seen too.
 *
 * A change that breaks one of these is a change of the design of the writes (`docs/ARCHITECTURE.md`), not of this test.
 */
class WritesArtifactTest {
    private val apiDir = File(property("kubekmp.writes.apiDir"))
    private val jvm = File(apiDir, "kube-kmp-writes.api").readLines()
    private val klib = klibDeclarations(File(apiDir, "kube-kmp-writes.klib.api").readLines())
    private val pinned = pinnedBlocks(WritesArtifactTest::class.java.getResource("pinned-api.txt")!!.readText().lines())

    @Test
    fun theDumpsHoldNoFinding() {
        val findings = Rules.all(jvm, klib, pinned)
        assertTrue(pinned.size >= 12, "the pinned list is read: ${pinned.keys}")
        assertTrue(findings.isEmpty(), "kube-kmp-writes breaks its rules:\n" + findings.joinToString("\n"))
        assertTrue(jvm.any { "kubekmp/client/DeleteOptions" in it }, "the rules read the dumps")
    }

    @Test
    fun theCompiledClassesHandOutNoWriterAndCarryNoInternalApi() {
        val classesDirs = property("kubekmp.writes.classesDirs").split(File.pathSeparator).map(::File).filter { it.isDirectory }
        val files = classesDirs.flatMap { dir -> dir.walk().filter { it.isFile && it.extension == "class" }.map { dir to it } }
        assertTrue(files.size >= 5, "the classes of kube-kmp-writes are found: $classesDirs")
        val internal = files.filter { (_, file) -> Rules.carriesInternalApi(file.readBytes()) }.map { it.second.name }
        val classes = files.map { (dir, file) ->
            Class.forName(file.relativeTo(dir).path.removeSuffix(".class").replace(File.separatorChar, '.'))
        }
        val handOuts = Rules.writerHandOuts(classes)
        assertTrue(
            internal.isEmpty() && handOuts.isEmpty(),
            "InternalKubeKmpApi in kube-kmp-writes: $internal; a writer comes only from a client, handed out by: $handOuts",
        )
    }

    @Test
    fun theDumpRulesSeePlantedShapes() {
        fun findings(jvmLines: List<String> = jvm, klibLines: List<String> = klib) =
            Rules.all(jvmLines, klibLines, pinned).joinToString("\n")

        // A second login, as plumbing: a writer from a server and a credential.
        val writerFor = "final fun io.github.johnnycube.kubekmp.writes/writerFor(io.github.johnnycube.kubekmp.transport/ServerEndpoint, " +
            "io.github.johnnycube.kubekmp.transport/CredentialSource, io.github.johnnycube.kubekmp.writes/SendCheck): " +
            "io.github.johnnycube.kubekmp.writes/KubeWriter"
        val planted = findings(klibLines = klib + writerFor)
        assertTrue("not a class" in planted && "transport/ServerEndpoint" in planted && "names KubeWriter" in planted, planted)
        val jvmWriterFor = listOf(
            "public final class io/github/johnnycube/kubekmp/writes/PlantedKt {",
            "\tpublic static final fun writerFor (Lio/github/johnnycube/kubekmp/transport/ServerEndpoint;" +
                "Lio/github/johnnycube/kubekmp/transport/CredentialSource;Lio/github/johnnycube/kubekmp/writes/SendCheck;)" +
                "Lio/github/johnnycube/kubekmp/writes/KubeWriter;",
            "}",
        )
        val plantedJvm = findings(jvmLines = jvm + jvmWriterFor)
        assertTrue("PlantedKt" in plantedJvm && "transport/CredentialSource" in plantedJvm && "names KubeWriter" in plantedJvm, plantedJvm)

        // Wrapped writers: a list, a nullable return, a generic bound, a lambda (OutgoingWrite.writers()).
        for (member in listOf(
            "    final fun writers(): kotlin.collections/List<io.github.johnnycube.kubekmp.writes/KubeWriter>",
            "    final fun writerOrNull(): io.github.johnnycube.kubekmp.writes/KubeWriter?",
            "    final fun <#A1: io.github.johnnycube.kubekmp.writes/KubeWriter> pick(): #A1",
            "    final fun withWriter(kotlin/Function1<io.github.johnnycube.kubekmp.writes/KubeWriter, kotlin/Unit>)",
        )) {
            assertTrue("names KubeWriter" in findings(klibLines = insertInto(klib, KLIB_OUTGOING, member)), member)
        }
        val nullable = "\tpublic final fun writerOrNull ()Lio/github/johnnycube/kubekmp/writes/KubeWriter;"
        assertTrue("names KubeWriter" in findings(jvmLines = insertInto(jvm, JVM_OUTGOING, nullable)))

        // A writer with a login, and one that is closeable.
        val login = "\tpublic abstract fun login (Ljava/lang/String;Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue("members of jvm $JVM_WRITER" in findings(jvmLines = insertInto(jvm, JVM_WRITER, login)))
        val klibLogin = "    abstract suspend fun login(kotlin/String, kotlin/String)"
        assertTrue("members of klib $KLIB_WRITER" in findings(klibLines = insertInto(klib, KLIB_WRITER, klibLogin)))

        // Overloads of a write under its own name: a create that logs in and hands out a
        // writer, a delete that takes a token. The JVM dump erases the first one's return type; the pinned members
        // see both, and the klib dump names the writer inside the writer.
        val create = "\tpublic abstract fun create (Ljava/lang/String;Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue("members of jvm $JVM_WRITER" in findings(jvmLines = insertInto(jvm, JVM_WRITER, create)))
        val klibCreate = "    abstract suspend fun create(kotlin/String, kotlin/String): io.github.johnnycube.kubekmp.writes/KubeWriter"
        val plantedCreate = findings(klibLines = insertInto(klib, KLIB_WRITER, klibCreate))
        assertTrue(
            "members of klib $KLIB_WRITER" in plantedCreate && "names KubeWriter: abstract suspend fun create" in plantedCreate,
            plantedCreate,
        )
        val delete = "\tpublic abstract fun delete (L$KUBEKMP/core/ObjectRef;Ljava/lang/String;Lkotlin/coroutines/Continuation;)" +
            "Ljava/lang/Object;"
        assertTrue("members of jvm $JVM_WRITER" in findings(jvmLines = insertInto(jvm, JVM_WRITER, delete)))
        val klibDelete = "    abstract suspend fun delete(io.github.johnnycube.kubekmp.core/ObjectRef, kotlin/String): " +
            "io.github.johnnycube.kubekmp.client/DeleteResult"
        assertTrue("members of klib $KLIB_WRITER" in findings(klibLines = insertInto(klib, KLIB_WRITER, klibDelete)))
        val defaultImpl = "\tpublic static fun login (L$KUBEKMP/writes/KubeWriter;Ljava/lang/String;)L$KUBEKMP/writes/KubeWriter;"
        val plantedDefault = findings(jvmLines = insertInto(jvm, JVM_DEFAULT_IMPLS, defaultImpl))
        assertTrue(
            "members of jvm $JVM_DEFAULT_IMPLS" in plantedDefault && "names KubeWriter: public static fun login" in plantedDefault,
            plantedDefault,
        )
        val outgoingMember = "    final fun token(): kotlin/String"
        assertTrue("members of klib $KLIB_OUTGOING" in findings(klibLines = insertInto(klib, KLIB_OUTGOING, outgoingMember)))
        val closeable = jvm.map { if (it == JVM_WRITER) "$JVM_WRITER_PREFIX : java/lang/AutoCloseable {" else it }
        val plantedClose = findings(jvmLines = closeable)
        assertTrue("supertype" in plantedClose && "java/lang/AutoCloseable" in plantedClose, plantedClose)

        // A type of the stream package that is not part of a write's call, and a suspending check.
        val socket = "\tpublic final fun socket ()Lio/github/johnnycube/kubekmp/stream/FrameSocket;"
        assertTrue("stream/FrameSocket" in findings(jvmLines = insertInto(jvm, JVM_OUTGOING, socket)))
        val suspending = jvm.map {
            if (it.trim() == ALLOWS) {
                "\tpublic abstract fun allows (Lio/github/johnnycube/kubekmp/writes/OutgoingWrite;" +
                    "Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
            } else {
                it
            }
        }
        assertTrue("SendCheck's members" in findings(jvmLines = suspending))

        // A sixth class.
        val extra = listOf("public final class io/github/johnnycube/kubekmp/writes/Session {", "}")
        assertTrue("classes of the JVM dump" in findings(jvmLines = jvm + extra))
    }

    @Test
    fun theClassRulesSeePlantedShapes() {
        val handOuts = Rules.writerHandOuts(listOf(PlantedHandOuts::class.java))
        assertEquals(
            setOf("writers", "writerOrNull", "pick", "withWriter", "getLazyWriter"),
            handOuts.map {
                it.substringAfterLast('.')
            }.toSet(),
        )
        assertTrue(Rules.carriesInternalApi(classFile(PlantedPlumbing::class.java)))
        assertTrue(!Rules.carriesInternalApi(classFile(PlantedHandOuts::class.java)))
    }

    /** Fixture: every shape of handing out a writer that the class rule must see. Never in the main sources. */
    @Suppress("unused")
    class PlantedHandOuts {
        fun writers(): List<KubeWriter> = emptyList()

        fun writerOrNull(): KubeWriter? = null

        fun <T : KubeWriter> pick(): T? = null

        fun withWriter(block: (KubeWriter) -> Unit) = Unit

        val lazyWriter: Lazy<KubeWriter> = lazy { error("planted") }
    }

    /** Fixture: plumbing, which the byte rule must see. */
    class PlantedPlumbing {
        @InternalKubeKmpApi
        fun plumbing(): Int = 1
    }

    /** The rules, pure over the dumps and the classes, so they can be shown to fire on fixtures. */
    private object Rules {
        fun all(jvm: List<String>, klib: List<String>, pinned: Map<String, List<String>>): List<String> = buildList {
            val classes = jvm.mapNotNull { JVM_CLASS.find(it)?.groupValues?.get(1) }.toSet()
            if (classes != JVM_CLASSES) add("the classes of the JVM dump are $classes, not $JVM_CLASSES")
            klib.filter { it.isNotBlank() && !it.startsWith(" ") && it != "}" }.forEach { line ->
                val name = KLIB_TOP_LEVEL.find(line)?.groupValues?.get(1)
                if (name == null) {
                    add("not a class: $line")
                } else if (name !in KLIB_CLASSES) {
                    add("an unexpected class: $name")
                }
            }
            val named = (jvm + klib).flatMap { line ->
                TYPE.findAll(line).map {
                    it.groupValues[1].replace('.', '/') + "/" +
                        it.groupValues[2]
                }
            }
            named.filterNot { it in ALLOWED_TYPES }.toSet().forEach { add("names a type it must not: $it") }
            if (JVM_WRITER !in jvm) add("KubeWriter has a supertype: ${jvm.filter { JVM_WRITER_PREFIX in it }}")
            if (KLIB_WRITER !in klib) add("KubeWriter has a supertype in the klib dump: ${klib.filter { "writes/KubeWriter " in it }}")
            val dumped = blocks("jvm", jvm) + blocks("klib", klib)
            for (header in dumped.keys + pinned.keys) {
                val have = dumped[header].orEmpty()
                val want = pinned[header].orEmpty()
                if (header !in dumped || header !in pinned || have != want) {
                    add("the members of $header are not the pinned ones: added ${have - want.toSet()}, missing ${want - have.toSet()}")
                }
            }
            val checkMembers = block(jvm, JVM_SEND_CHECK).map { it.trim() }.filter { it.startsWith("public abstract fun") }
            if (checkMembers != listOf(ALLOWS)) add("SendCheck's members are $checkMembers, not a plain allows")
            // KubeWriter is named only by its own headers and as the receiver of its default-argument bridges; nowhere
            // else, inside the writer neither: a writer that hands out a writer is a second way to one.
            (jvm + klib).filterNot { it in WRITER_HEADERS }
                .map { it.replace("\$default (L$KUBEKMP/writes/KubeWriter;", "\$default (") }
                .filter { WRITER_TYPE.containsMatchIn(it) }
                .forEach { add("names KubeWriter: ${it.trim()}") }
        }

        /** The public members of public classes whose generic signature names KubeWriter, outside KubeWriter itself. */
        fun writerHandOuts(classes: List<Class<*>>): List<String> = classes
            .filter {
                Modifier.isPublic(it.modifiers) && it != KubeWriter::class.java &&
                    it.name != KubeWriter::class.java.name + "\$DefaultImpls"
            }
            .flatMap { type ->
                val methods = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) }.map { method ->
                    method.name to (listOf(method.toGenericString()) + method.typeParameters.flatMap { p -> p.bounds.map { it.typeName } })
                }
                val fields = type.declaredFields.filter { Modifier.isPublic(it.modifiers) }.map { it.name to listOf(it.toGenericString()) }
                (methods + fields).filter { (_, texts) -> texts.any { WRITER_CLASS in it } }.map { "${type.name}.${it.first}" }
            }

        /** True when a class file refers to InternalKubeKmpApi: on a declaration, a parameter or anywhere else. */
        fun carriesInternalApi(classFile: ByteArray): Boolean = INTERNAL_API in String(classFile, Charsets.ISO_8859_1)

        private fun block(lines: List<String>, header: String): List<String> =
            lines.dropWhile { it != header }.drop(1).takeWhile { it != "}" }

        /**
         * The blocks of a dump by header, "<dump> <header line>", with their member lines trimmed. A top-level line
         * without a block (a top-level function in the klib dump) is a header with no members.
         */
        fun blocks(dump: String, lines: List<String>): Map<String, List<String>> {
            val blocks = linkedMapOf<String, List<String>>()
            var header: String? = null
            val members = mutableListOf<String>()
            for (line in lines) {
                when {
                    header != null && line == "}" -> {
                        blocks["$dump $header"] = members.toList()
                        header = null
                    }
                    header != null -> if (line.isNotBlank()) members += line.trim()
                    line.isBlank() || line.first().isWhitespace() || line == "}" -> Unit
                    line.trimEnd().endsWith("{") -> {
                        header = line
                        members.clear()
                    }
                    else -> blocks["$dump $line"] = emptyList()
                }
            }
            return blocks
        }
    }

    private companion object {
        const val KUBEKMP = "io/github/johnnycube/kubekmp"
        const val JVM_WRITER_PREFIX = "public abstract interface class $KUBEKMP/writes/KubeWriter"
        const val JVM_WRITER = "$JVM_WRITER_PREFIX {"
        const val JVM_DEFAULT_IMPLS = "public final class $KUBEKMP/writes/KubeWriter\$DefaultImpls {"
        const val JVM_SEND_CHECK = "public abstract interface class $KUBEKMP/writes/SendCheck {"
        const val JVM_OUTGOING = "public final class $KUBEKMP/writes/OutgoingWrite {"
        const val ALLOWS = "public abstract fun allows (L$KUBEKMP/writes/OutgoingWrite;)Z"
        const val KLIB_WRITER = "abstract interface io.github.johnnycube.kubekmp.writes/KubeWriter {"
        const val KLIB_OUTGOING = "final class io.github.johnnycube.kubekmp.writes/OutgoingWrite {"
        const val WRITER_CLASS = "io.github.johnnycube.kubekmp.writes.KubeWriter"
        const val INTERNAL_API = "L$KUBEKMP/core/InternalKubeKmpApi;"

        val WRITER_HEADERS = setOf(JVM_WRITER, JVM_DEFAULT_IMPLS, KLIB_WRITER)
        val JVM_CLASSES = setOf(
            "ConnectionTrust",
            "KubeWriteApi",
            "KubeWriter",
            "KubeWriter\$DefaultImpls",
            "OutgoingWrite",
            "SendCheck",
            "SendCheck\$Companion",
            "TrustKind",
            "WriteKind",
        )
        val KLIB_CLASSES = setOf("ConnectionTrust", "KubeWriteApi", "KubeWriter", "OutgoingWrite", "SendCheck", "TrustKind", "WriteKind")

        // Every type the declarations may name, exactly. A new one is a reviewed change of this list.
        val ALLOWED_TYPES = setOf(
            "$KUBEKMP/writes/ConnectionTrust",
            "$KUBEKMP/writes/TrustKind",
            "$KUBEKMP/writes/KubeWriteApi",
            "$KUBEKMP/writes/KubeWriter",
            "$KUBEKMP/writes/KubeWriter\$DefaultImpls",
            "$KUBEKMP/writes/OutgoingWrite",
            "$KUBEKMP/writes/SendCheck",
            "$KUBEKMP/writes/SendCheck\$Companion",
            "$KUBEKMP/writes/WriteKind",
            // The option and result types the writes take and return; they live in kube-kmp-core.
            "$KUBEKMP/client/CreateOptions",
            "$KUBEKMP/client/UpdateOptions",
            "$KUBEKMP/client/PatchOptions",
            "$KUBEKMP/client/DeleteOptions",
            "$KUBEKMP/client/ListOptions",
            "$KUBEKMP/client/Patch",
            "$KUBEKMP/client/DeleteResult",
            "$KUBEKMP/client/DeleteCollectionResult",
            "$KUBEKMP/core/CollectionRef",
            "$KUBEKMP/core/ObjectRef",
            "$KUBEKMP/core/KubeObject",
            // What an earlier attempt of the same write failed with (OutgoingWrite.earlierFailures): a description,
            // as the exceptions a write throws anyway; nothing in it sends or takes a credential.
            "$KUBEKMP/core/KubeException",
            "$KUBEKMP/stream/ExecOptions",
            "$KUBEKMP/stream/ExecSession",
            "$KUBEKMP/stream/PortForwardOptions",
            "$KUBEKMP/stream/PortForwardConnection",
            "java/lang/Object",
            "java/lang/String",
            "java/lang/Enum",
            "java/lang/annotation/Annotation",
            "java/util/List",
            "java/util/Set",
            "kotlin/Annotation",
            "kotlin/Any",
            "kotlin/Array",
            "kotlin/Boolean",
            "kotlin/ByteArray",
            "kotlin/Enum",
            "kotlin/Int",
            "kotlin/Pair",
            "kotlin/String",
            "kotlin/collections/List",
            "kotlin/collections/Set",
            "kotlin/coroutines/Continuation",
            "kotlin/coroutines/SuspendFunction1",
            "kotlin/enums/EnumEntries",
            "kotlin/jvm/functions/Function2",
            "kotlin/jvm/internal/DefaultConstructorMarker",
        )

        val JVM_CLASS = Regex("""^public .*class $KUBEKMP/writes/(\S+)""")
        val KLIB_TOP_LEVEL = Regex("""^(?:[a-z]+ )*(?:class|interface|object) io\.github\.johnnycube\.kubekmp\.writes/(\w+)""")
        val TYPE = Regex("""([a-z][a-z0-9_]*(?:[./][a-z][a-z0-9_]*)*)/([A-Z][A-Za-z0-9_$]*)""")
        val WRITER_TYPE = Regex("""writes[./]KubeWriter\b""")

        fun property(name: String): String = System.getProperty(name) ?: fail("$name is not set")

        /** The declarations of a klib dump: no header comments, no signature comments. */
        fun klibDeclarations(lines: List<String>): List<String> = lines.filterNot { it.startsWith("//") }.map { it.substringBefore(" // ") }

        fun classFile(type: Class<*>): ByteArray =
            type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")!!.use { it.readBytes() }

        /** The committed pinned list: "== <dump> <header>" lines, each followed by its members. */
        fun pinnedBlocks(lines: List<String>): Map<String, List<String>> {
            val blocks = linkedMapOf<String, MutableList<String>>()
            var current: MutableList<String>? = null
            for (line in lines) {
                when {
                    line.startsWith("#") || line.isBlank() -> Unit
                    line.startsWith("== ") -> current = mutableListOf<String>().also { blocks[line.removePrefix("== ")] = it }
                    else -> current?.add(line.trim()) ?: fail("a member before any header: $line")
                }
            }
            return blocks
        }

        fun insertInto(lines: List<String>, header: String, member: String): List<String> {
            val at = lines.indexOf(header)
            check(at >= 0) { "no $header" }
            return lines.take(at + 1) + member + lines.drop(at + 1)
        }
    }
}
