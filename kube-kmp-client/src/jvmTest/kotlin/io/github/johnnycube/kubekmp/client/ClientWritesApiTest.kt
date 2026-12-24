package io.github.johnnycube.kubekmp.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Nothing in the client's public API writes but the writer (design section 5.6). The committed ABI dumps, which
 * checkKotlinAbi ties to the compiled code, list every public entry, those marked InternalKubeKmpApi included (the
 * client's dumps are not filtered, so plumbing a consumer can opt in to is seen too); `api/public-api.txt` classifies
 * each:
 * - `GATED`: the writer's entries. It returns a type of kube-kmp-writes (`writer`), or it is an extension of
 *   `KubeWriter` (`serverSideApply`, `execAndCollect`, `forwardLocalPort`). A module without kube-kmp-writes cannot
 *   use what it returns, nor name the writer it extends.
 * - `INERT`: decided from the dump alone: not `suspend`, no `Flow` returned, no client or channel type (see
 *   [CHANNEL_JVM]) as a parameter or receiver, and not an instance member of a class that holds one. Value types,
 *   request builders, decoders, constants. A class all of whose entries are INERT is listed once, as a class, but
 *   for file facades, objects and companions, whose entries are listed one by one.
 * - `READ`: every other entry. ReadEntriesTest calls each against a local server and allows only reads.
 *
 * The test fails on an entry the file does not list or lists otherwise; on a type of the writes package in a
 * parameter of an entry that is not GATED (a defaulted `SendCheck` would let a module without kube-kmp-writes call
 * it), or a write option or result type (`DeleteOptions`, `Patch`, ...) in a parameter of a READ entry; on a public
 * class with a writes supertype; on a nullable `KubeWriter` receiver; and on an entry that only the klib dump has (a
 * platform-only declaration, out of reach of the JVM-run behaviour test) unless it is INERT.
 *
 * A dump cannot show what a function does inside, so the main sources are held to rules too: KubeWriteApi is
 * mentioned only on the writer's entries, the marked writer class and the one opt-in of KtorKubeClient (newWriter);
 * nothing suppresses an opt-in error, in any spelling; nothing calls `runBlocking`; no GlobalScope, thread, new scope
 * or executor, and `launch` and `async` only in the files that use them today; the OIDC mark is never named; and every
 * line that could send a non-GET method or an upgrade, reach exec, attach, port-forward or proxy, or reach the engine
 * or the request pipeline is on a reviewed list. Text rules can be dodged; on the OkHttp engines the run-time fence
 * (SendGates, SendFenceTest) holds where they are, and elsewhere these rules and the tests are the fence.
 */
class ClientWritesApiTest {
    private val apiDir = File(property("kubekmp.client.apiDir"))
    private val jvm = apiDir.resolve("kube-kmp-client.api").readLines()
    private val klib = apiDir.resolve("kube-kmp-client.klib.api").readLines()
    private val listed = apiDir.resolve("public-api.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    /** Every code line of the client's main sources, as `File.kt: trimmed line`, comments left out. */
    private val mainLines: List<String> = File(property("kubekmp.client.srcDir")).listFiles().orEmpty()
        .filter { it.isDirectory && it.name.endsWith("Main") }
        .flatMap { set -> set.walk().filter { it.isFile && it.extension == "kt" }.toList() }
        .sortedBy { it.invariantSeparatorsPath }
        .flatMap { file -> codeLines(file.readLines()).map { "${file.name}: $it" } }

    @Test
    fun everyPublicEntryIsListedAsTheDumpSaysItIs() {
        val expected = classify(jvm)
        if (expected != listed) {
            val out = File(property("kubekmp.client.buildDir")).resolve("public-api.expected.txt")
            out.parentFile.mkdirs()
            out.writeText(expected.joinToString("\n", postfix = "\n"))
            fail(
                "api/public-api.txt differs from the dump (the dump's classification is in $out).\n" +
                    "not listed so: ${expected - listed.toSet()}\nlisted but not so: ${listed - expected.toSet()}",
            )
        }
    }

    @Test
    fun noWritesTypeOutsideTheGatedEntriesAndNoWritesSupertype() {
        assertEquals(emptyList(), violations(jvm, klib))
    }

    @Test
    fun theMainCodeOptsInOnlyWhereTheWriterIsBuilt() {
        assertEquals(OPT_INS, optIns(mainLines), "the mentions of KubeWriteApi in the client's main code")
        // The build files opt in for the tests only.
        val build = File(property("kubekmp.client.buildFile")).readLines().filterNot { it.trim().startsWith("//") }
        val at = build.indexOfFirst { "KubeWriteApi" in it }
        assertEquals(1, build.count { "KubeWriteApi" in it }, "one opt-in in the client's build file")
        assertTrue("matching { it.name.endsWith(\"Test\") }" in build[at - 1], "the client's build file opts in its tests only")
        assertTrue(File(property("kubekmp.rootBuildFile")).readLines().none { "KubeWriteApi" in it || "writes.Kube" in it })
    }

    @Test
    fun theMainCodeSuppressesNoOptInAndNeverBlocks() {
        assertEquals(emptyList(), suppressions(mainLines))
        assertEquals(emptyList(), blocking(mainLines))
        assertEquals(emptyList(), strayConcurrency(mainLines))
        assertEquals(emptyList(), oidcMarks(mainLines))
    }

    @Test
    fun onlyTheReviewedLinesCanSendAWrite() {
        assertEquals(SENDS, sends(mainLines), "the lines of the client's main code that can send a write or an upgrade")
    }

    @Test
    fun theDumpRulesSeeWhatTheyGuardAgainst() {
        val reads = "public abstract interface class $CLIENT/KubeClient : java/lang/AutoCloseable {"
        // A read with a defaulted, and one with a nullable, check parameter: the JVM descriptor is the same.
        val defaulted = "\tpublic static synthetic fun get\$default (L$CLIENT/KubeClient;L$CORE/ObjectRef;L$WRITES/SendCheck;" +
            "Lkotlin/coroutines/Continuation;ILjava/lang/Object;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, defaulted), klib).size)
        // A read-looking extension with a defaulted check: `fun KubeClient.tidyUp(ref, check: SendCheck = Always)`.
        val tidyUpChecked = "\tpublic static synthetic fun tidyUp\$default (L$CLIENT/KubeClient;L$CORE/ObjectRef;L$WRITES/SendCheck;" +
            "Lkotlin/coroutines/Continuation;ILjava/lang/Object;)Ljava/lang/Object;"
        assertEquals(1, violations(jvm + "public final class $CLIENT/TidyKt {" + tidyUpChecked + "}", klib).size)
        // A client entry that takes delete options.
        val options = "\tpublic abstract fun remove " +
            "(L$CORE/ObjectRef;L$CLIENT/DeleteOptions;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertEquals(1, violations(plant(jvm, reads, options), klib).size)
        // A client class with a writes supertype, on the JVM and in the klib.
        val subtype = "public final class $CLIENT/Both : $CLIENT/KubeClient, $WRITES/KubeWriter {"
        assertEquals(1, violations(jvm + subtype + "}", klib).size)
        val klibSubtype =
            "abstract interface $CLIENT_DOTS/Both : $CLIENT_DOTS/KubeClient, $WRITES_DOTS/KubeWriter { // $CLIENT_DOTS/Both|null[0]"
        assertEquals(1, violations(jvm, klib + klibSubtype + "}").size)
        // A klib read with a defaulted check parameter, and one with a nullable check.
        for (type in listOf("$WRITES_DOTS/SendCheck = ...", "$WRITES_DOTS/SendCheck? = ...")) {
            val line = "    abstract suspend fun serverVersion($type): $CLIENT_DOTS/ServerVersion" +
                " // $CLIENT_DOTS/KubeClient.serverVersion|serverVersion(){}[0]"
            assertEquals(1, violations(jvm, plant(klib, KLIB_READS, line)).size, line)
        }
        // A writer extension on a nullable writer, which `null.x()` calls without naming the writer.
        val nullable = "final suspend fun ($WRITES_DOTS/KubeWriter?).$CLIENT_DOTS/forceDelete($CORE_DOTS/ObjectRef)" +
            " // $CLIENT_DOTS/forceDelete|forceDelete@io.github.johnnycube.kubekmp.writes.KubeWriter?(){}[0]"
        assertEquals(1, violations(jvm, klib + nullable).size)

        // The review's C3 shape, a write that looks like a read: `suspend fun KubeClient.tidyUp(ref) = writer().delete(ref)`.
        // It is READ, so it must be listed as one, and ReadEntriesTest must call it.
        val facade = "public final class $CLIENT/TidyKt {"
        val tidyUp = "\tpublic static final fun tidyUp " +
            "(L$CLIENT/KubeClient;L$CORE/ObjectRef;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue(
            "READ   TidyKt.tidyUp (L$CLIENT/KubeClient;L$CORE/ObjectRef;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" in
                classify(jvm + facade + tidyUp + "}"),
        )
        // Its blocking and its Flow variants: `fun KubeClient.tidyUpNow(ref) = runBlocking { ... }`, and a Flow.
        val blocking = "\tpublic static final fun tidyUpNow (L$CLIENT/KubeClient;L$CORE/ObjectRef;)L$CLIENT/DeleteResult;"
        assertTrue(
            "READ   TidyKt.tidyUpNow (L$CLIENT/KubeClient;L$CORE/ObjectRef;)L$CLIENT/DeleteResult;" in
                classify(jvm + facade + blocking + "}"),
        )
        val flow = "\tpublic static final fun tidyUps (L$CORE/ObjectRef;)Lkotlinx/coroutines/flow/Flow;"
        assertTrue("READ   TidyKt.tidyUps (L$CORE/ObjectRef;)Lkotlinx/coroutines/flow/Flow;" in classify(jvm + facade + flow + "}"))
        // An overload of a read is an entry of its own.
        val overload = "\tpublic abstract fun get (L$CORE/ObjectRef;ZLkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue(
            "READ   KubeClient.get (L$CORE/ObjectRef;ZLkotlin/coroutines/Continuation;)Ljava/lang/Object;" in
                classify(plant(jvm, reads, overload)),
        )
        // A suspend function is never INERT, nor a function taking an engine pool.
        val helpers = "public final class $CLIENT/HelpersKt {"
        val suspending = "\tpublic static final fun quick (Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        assertTrue(
            "READ   HelpersKt.quick (Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" in
                classify(jvm + helpers + suspending + "}"),
        )
        val pool = "\tpublic static final fun raw (L$TRANSPORT/EnginePool;)Ljava/lang/String;"
        assertTrue("READ   HelpersKt.raw (L$TRANSPORT/EnginePool;)Ljava/lang/String;" in classify(jvm + helpers + pool + "}"))
        // A value type that gains a member taking the client is no longer INERT as a whole.
        val member = "\tpublic final fun refresh (L$CLIENT/KubeClient;)V"
        val version = "public final class $CLIENT/ServerVersion {"
        assertTrue("INERT  class ServerVersion" !in classify(plant(jvm, version, member)))

        // A platform-only entry that is not INERT.
        val native =
            "final suspend fun ($CLIENT_DOTS/KubeClient).$CLIENT_DOTS/nativeOnly(): kotlin/String" +
                " // $CLIENT_DOTS/nativeOnly|nativeOnly@io.github.johnnycube.kubekmp.client.KubeClient(){}[0]"
        assertEquals(1, violations(jvm, klib + native).size)
    }

    @Test
    fun theSourceRulesSeeWhatTheyGuardAgainst() {
        // A file that writes and opts in by itself.
        assertNotEquals(OPT_INS, optIns(mainLines + "Tidy.kt: @OptIn(KubeWriteApi::class)"))
        // Suppressed opt-in errors, in every spelling the review tried: directly, through a constant, a split string,
        // an import alias and a type alias of Suppress, and for the whole file.
        for (planted in listOf(
            listOf("Tidy.kt: @Suppress(\"OPT_IN_USAGE_ERROR\")"),
            listOf("Tidy.kt: @Suppress(\"OPT_IN_USAGE\")"),
            listOf("Tidy.kt: private const val QUIET = \"OPT_IN_USAGE_ERROR\"", "Tidy.kt: @Suppress(QUIET)"),
            listOf("Tidy.kt: @Suppress(\"OPT_\" + \"IN_USAGE_ERROR\")"),
            listOf("Tidy.kt: import kotlin.Suppress as Quiet", "Tidy.kt: @Quiet(\"OPT_\" + \"IN_USAGE_ERROR\")"),
            listOf("Tidy.kt: private typealias Quiet = kotlin.Suppress"),
            listOf("Tidy.kt: @file:kotlin.Suppress(\"OPT_IN_USAGE_ERROR\")"),
        )) {
            assertTrue(suppressions(mainLines + planted).isNotEmpty(), "$planted")
        }
        // The review's runBlocking writer: `@Suppress("OPT_IN_USAGE_ERROR") fun tidyUp(client, ref) = runBlocking { ... }`,
        // INERT by its signature. The suppression, the runBlocking and the writer() each fail a rule.
        val tidyUp = listOf(
            "Tidy.kt: @Suppress(\"OPT_IN_USAGE_ERROR\")",
            "Tidy.kt: fun tidyUp(ref: ObjectRef): DeleteResult = runBlocking { client.writer().delete(ref) }",
        )
        assertTrue(suppressions(mainLines + tidyUp).isNotEmpty())
        assertEquals(listOf(tidyUp[1]), blocking(mainLines + tidyUp))
        assertNotEquals(SENDS, sends(mainLines + tidyUp))
        // The review's overload of a read that deletes through the client's own path: a second line identical to the
        // writer's is still a change, because the list counts lines.
        val overload = "KtorKubeClient.kt: val spec = KubeRequests.delete(target, options)"
        assertTrue(overload in SENDS)
        assertNotEquals(SENDS, sends(mainLines + overload))
        // Other ways to a write or an upgrade, aliases and explicit type arguments included.
        for (line in listOf(
            "Verbs.kt: private typealias Verb = io.ktor.http.HttpMethod",
            "Tidy.kt: http.request(url) { method = verb(\"DEL\" + \"ETE\") }",
            "Tidy.kt: http.request<HttpResponse>(url) { this.method = it }",
            "Tidy.kt: val remover = HttpClient<OkHttpConfig>(OkHttp) { }",
            "Tidy.kt: import io.ktor.client.request.request",
            "Tidy.kt: import okhttp3.Request",
            "Tidy.kt: headers.remove(SendGates.MARK_HEADER)",
            "Tidy.kt: http.request(url) { method = io.ktor.http.HttpMethod.Delete }",
            "Tidy.kt: import io.ktor.client.request.delete",
            "Tidy.kt: RequestSpec(HttpMethod.valueOf(\"DELETE\"), path)",
            "Tidy.kt: header(HttpHeaders.Upgrade, \"websocket\")",
            "Tidy.kt: val path = ref.subresource(\"proxy\")",
            "Tidy.kt: val path = ref.subresource(\"attach\")",
            "Tidy.kt: val path = ref.subresource(EXEC)",
            "Tidy.kt: import io.github.johnnycube.kubekmp.client.KubeRequests as R",
            // The review's P1, line by line: a second HttpClient through a function reference on the client's engine,
            // the request builder of a write reached through with(), and the request sent with prepareRequest { }.
            "KtorKubeClient.kt: private val make: (HttpClientEngine, HttpClientConfig<*>.() -> Unit) -> HttpClient = ::HttpClient",
            "KtorKubeClient.kt: val plain = make(http.engine) { expectSuccess = false }",
            "KtorKubeClient.kt: val spec = with(KubeRequests) { delete(target, DeleteOptions()) }",
            "KtorKubeClient.kt: val builder = KubeRequests::delete",
            "KtorKubeClient.kt: plain.prepareRequest { build(spec, credentials) }.execute { }",
            "KtorKubeClient.kt: if (options.resourceVersion == \"tidy\") plain.prepareRequest { build(spec) }.execute { }",
            // Dropping the mark in a pipeline step, and OkHttp written in full.
            "KtorKubeClient.kt: http.sendPipeline.intercept(HttpSendPipeline.State) { context.headers.remove(mark) }",
            "KtorKubeClient.kt: http.requestPipeline.intercept(HttpRequestPipeline.Before) { }",
            "KtorKubeClient.kt: okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(url).build())",
            "KtorKubeClient.kt: builder.method(verb, body)",
            // The review's WV: a writer built inside a read. It also needs an opt-in, which only newWriter has.
            "KtorKubeClient.kt: with(Writer(SendCheck.Always)) { delete(target) }",
        )) {
            assertNotEquals(SENDS, sends(mainLines + "$line"), line)
        }
        // The OIDC client's mark lets a POST out; the client's main code never names it.
        assertEquals(
            listOf("KtorKubeClient.kt: header(SendGates.MARK_HEADER, SendGates.oidcMark())"),
            oidcMarks(mainLines + "KtorKubeClient.kt: header(SendGates.MARK_HEADER, SendGates.oidcMark())"),
        )
        // Work that outlives its call, or a coroutine started where none is started today.
        for (line in listOf(
            "Tidy.kt: GlobalScope.launch { client.writer().delete(ref) }",
            "Tidy.kt: thread { runDelete() }",
            "KtorKubeClient.kt: Thread(Runnable { }).start()",
            "Discovery.kt: launch { tidy() }",
            "Discovery.kt: val job = scope.async { tidy() }",
            "Discovery.kt: CoroutineScope(Dispatchers.IO).launch { }",
            "Discovery.kt: MainScope()",
            "Discovery.kt: Executors.newSingleThreadExecutor()",
        )) {
            assertEquals(listOf(line), strayConcurrency(mainLines + line), line)
        }
    }

    // --- Source rules

    private fun optIns(lines: List<String>) = lines.filter { "KubeWriteApi" in it }.sorted()

    /** Lines that suppress a diagnostic, or could: any mention of Suppress, in any form, and the opt-in diagnostics. */
    private fun suppressions(lines: List<String>) = lines.filter { SUPPRESSION.containsMatchIn(it.substringAfter(": ")) }

    private fun blocking(lines: List<String>) = lines.filter { "runBlocking" in it }

    /**
     * Lines that start work beyond the call: GlobalScope, threads, new scopes or executors anywhere, and `launch` or
     * `async` outside the files that use them today (exec's input, the request deadline, the informer, the local port
     * forward).
     */
    private fun strayConcurrency(lines: List<String>) = lines.filter { line ->
        val code = line.substringAfter(": ")
        ANYWHERE.containsMatchIn(code) || (STARTS.containsMatchIn(code) && line.substringBefore(": ") !in STARTING_FILES)
    }

    private fun oidcMarks(lines: List<String>) = lines.filter { "oidcMark" in it }

    private fun sends(lines: List<String>) = lines.filter { SENDING.containsMatchIn(it.substringAfter(": ")) }.sorted()

    private fun codeLines(lines: List<String>): List<String> {
        var inComment = false
        return lines.mapNotNull { raw ->
            val line = raw.trim()
            when {
                inComment -> null.also { if ("*/" in line) inComment = false }
                line.startsWith("/*") -> null.also { if ("*/" !in line) inComment = true }
                line.startsWith("//") || line.isEmpty() -> null
                else -> line
            }
        }
    }

    // --- Dump rules

    /** The classification of every public entry of [jvm], one line each, in dump order. */
    private fun classify(jvm: List<String>): List<String> {
        val classes = jvmClasses(jvm)
        val holders = holders(classes)
        return classes.flatMap { cls ->
            val entries = cls.members.map { it to classOf(cls, it, holders) }
            val wholeClass = !cls.name.endsWith("Kt") && !cls.name.endsWith("\$Companion") &&
                cls.members.none { it.name == "INSTANCE" } && entries.all { it.second == INERT }
            if (wholeClass) {
                listOf("$INERT  class ${cls.name.short()}")
            } else {
                entries.map { (member, kind) -> "${kind.padEnd(5)}  ${cls.name.short()}.${member.name} ${member.descriptor}" }
            }
        }
    }

    private fun classOf(cls: JvmClass, member: JvmMember, holders: Set<String>): String = when {
        WRITES_JVM.containsMatchIn(member.returns) -> GATED
        member.static && cls.name.endsWith("Kt") && member.params.startsWith(WRITER) -> GATED
        CONTINUATION in member.params -> READ
        member.returns.startsWith(FLOW) -> READ
        CHANNEL_JVM.containsMatchIn(member.params) -> READ
        !member.static && cls.name in holders -> READ
        else -> INERT
    }

    /**
     * The classes whose instances can reach the network: the client and channel types themselves, what extends one of
     * them, and what is built from one.
     */
    private fun holders(classes: List<JvmClass>): Set<String> = classes.filter { cls ->
        CHANNEL_JVM.containsMatchIn("L${cls.name};") ||
            cls.supertypes.any { CHANNEL_JVM.containsMatchIn("L$it;") } ||
            cls.members.any { it.name == "<init>" && CHANNEL_JVM.containsMatchIn(it.params) }
    }.map { it.name }.toSet()

    /** Every line of the dumps that breaks a rule. */
    private fun violations(jvm: List<String>, klib: List<String>): List<String> {
        val found = mutableListOf<String>()
        val classes = jvmClasses(jvm)
        val holders = holders(classes)
        for (cls in classes) {
            if (cls.supertypes.any { WRITES_JVM.containsMatchIn("L$it;") }) found += cls.header
            for (member in cls.members) {
                val kind = classOf(cls, member, holders)
                if (kind != GATED && WRITES_JVM.containsMatchIn(member.params)) {
                    found += member.line
                } else if (kind == READ && WRITE_VALUES_JVM.containsMatchIn(member.params)) {
                    found += member.line
                }
            }
        }
        val jvmNames = classes.associate {
            it.name.replace('/', '.').replace('$', '.') to it.members.map { m -> m.name.substringBefore('-') }.toSet()
        }
        val holderOwners = holders.map {
            it.substringBeforeLast('/').replace('/', '.') + "/" + it.substringAfterLast('/').replace('$', '.')
        }.toSet()
        for (line in klibEntries(klib)) {
            val declaration = line.substringBefore(" // ")
            if (KLIB_CLASS.containsMatchIn(declaration) && !line.startsWith(" ")) {
                if (WRITES_KLIB.containsMatchIn(declaration)) found += line
                continue
            }
            if (KLIB_NULLABLE_WRITER.containsMatchIn(declaration)) {
                found += line
                continue
            }
            if (WRITES_KLIB.containsMatchIn(declaration) && !klibGated(declaration)) found += line
            if (!hasJvmCounterpart(line, jvmNames) && !klibInert(line, holderOwners)) found += line
        }
        return found
    }

    private fun klibGated(declaration: String): Boolean {
        val returns = declaration.substringAfterLast("): ", "")
        val receiver = Regex("""\bfun (?:<[^>]*> )?\(([^)]*)\)\.""").find(declaration)?.groupValues?.get(1).orEmpty()
        return WRITES_KLIB.containsMatchIn(returns) || receiver == "$WRITES_DOTS/KubeWriter"
    }

    /** Not `suspend`, no Flow returned, no client or channel type, not a member of a class that holds one. */
    private fun klibInert(line: String, holderOwners: Set<String>): Boolean {
        val declaration = line.substringBefore(" // ")
        val owner = line.substringAfter(" // ", "").substringBefore('|').substringBeforeLast('.', "")
        return " suspend " !in " $declaration" && !CHANNEL_KLIB.containsMatchIn(declaration) &&
            !declaration.substringAfterLast("): ", "").startsWith("kotlinx.coroutines.flow/Flow<") && owner !in holderOwners
    }

    /** Whether the JVM dump has the entry of this klib line: its class and a member of its name, or its getter. */
    private fun hasJvmCounterpart(line: String, jvmNames: Map<String, Set<String>>): Boolean {
        val signature = line.substringAfter(" // ", "").substringBefore('|')
        if (signature.isEmpty()) return true
        val pkg = signature.substringBefore('/').replace('/', '.')
        val local = signature.substringAfter('/')
        val path = "$pkg.$local"
        if (path in jvmNames) return true
        fun accessors(
            name: String,
        ) = setOf(name, "get${name.replaceFirstChar(Char::uppercase)}", "is${name.replaceFirstChar(Char::uppercase)}")
        if ('.' !in local) {
            // A top-level declaration: a member of a file facade of its package.
            return jvmNames.filterKeys { it.startsWith("$pkg.") && it.endsWith("Kt") && '.' !in it.removePrefix("$pkg.") }
                .values.any { names -> names.any { it in accessors(local) } }
        }
        val cls = jvmNames.keys.filter { path.startsWith("$it.") }.maxByOrNull { it.length } ?: return false
        val name = path.removePrefix("$cls.").substringBefore('.')
        return jvmNames.getValue(cls).any { it in accessors(name) }
    }

    private class JvmClass(val name: String, val header: String, val members: List<JvmMember>) {
        /** The names after the colon of the header. */
        val supertypes: List<String> get() = header.substringAfter(" : ", "").removeSuffix("{").split(',').map {
            it.trim()
        }.filter { it.isNotEmpty() }
    }

    private class JvmMember(val line: String, val name: String, val descriptor: String, val static: Boolean) {
        val params: String get() = if (descriptor.startsWith("(")) descriptor.substringAfter('(').substringBeforeLast(')') else ""
        val returns: String get() = if (descriptor.startsWith("(")) descriptor.substringAfterLast(')') else descriptor
    }

    private fun jvmClasses(jvm: List<String>): List<JvmClass> {
        val classes = mutableListOf<JvmClass>()
        var header: String? = null
        var members = mutableListOf<JvmMember>()
        for (line in jvm) {
            when {
                JVM_CLASS.containsMatchIn(line) -> {
                    header = line
                    members = mutableListOf()
                }
                line == "}" && header != null -> {
                    classes += JvmClass(JVM_CLASS.find(header)!!.groupValues[1], header, members)
                    header = null
                }
                header != null && line.isNotBlank() -> {
                    val match = JVM_MEMBER.find(line) ?: fail("not a member: $line")
                    members += JvmMember(line, match.groupValues[2], match.groupValues[3], "static" in match.groupValues[1].split(' '))
                }
            }
        }
        return classes
    }

    /** The declaration lines of the klib dump. */
    private fun klibEntries(klib: List<String>): List<String> = klib.filterNot { it.startsWith("//") || it.isBlank() || it.trim() == "}" }

    private fun plant(dump: List<String>, header: String, line: String): List<String> {
        val at = dump.indexOfFirst { it == header || it.startsWith(header) }
        assertTrue(at >= 0, "no $header")
        return dump.take(at + 1) + line + dump.drop(at + 1)
    }

    private fun String.short() = removePrefix("$CLIENT/")

    private companion object {
        fun property(name: String): String = System.getProperty(name) ?: fail("$name is not set")

        const val CLIENT = "io/github/johnnycube/kubekmp/client"
        const val CORE = "io/github/johnnycube/kubekmp/core"
        const val TRANSPORT = "io/github/johnnycube/kubekmp/transport"
        const val WRITES = "io/github/johnnycube/kubekmp/writes"
        const val CLIENT_DOTS = "io.github.johnnycube.kubekmp.client"
        const val CORE_DOTS = "io.github.johnnycube.kubekmp.core"
        const val WRITES_DOTS = "io.github.johnnycube.kubekmp.writes"
        const val GATED = "GATED"
        const val INERT = "INERT"
        const val READ = "READ"
        const val CONTINUATION = "Lkotlin/coroutines/Continuation;"
        const val FLOW = "Lkotlinx/coroutines/flow/Flow;"
        const val WRITER = "L$WRITES/KubeWriter;"
        const val KLIB_READS = "abstract interface $CLIENT_DOTS/KubeClient "

        /** The only mentions of KubeWriteApi in the client's main code: the writer's entries and the writer. */
        val OPT_INS = listOf(
            "Apply.kt: @KubeWriteApi",
            "Apply.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
            "Exec.kt: @KubeWriteApi",
            "Exec.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
            "KtorKubeClient.kt: @KubeWriteApi",
            "KtorKubeClient.kt: @OptIn(KubeWriteApi::class)",
            "KtorKubeClient.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
            "LocalPortForward.jvm.kt: @KubeWriteApi",
            "LocalPortForward.jvm.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
            "LocalPortForward.kt: @KubeWriteApi",
            "LocalPortForward.kt: @KubeWriteApi",
            "LocalPortForward.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
            "Writer.kt: @KubeWriteApi",
            "Writer.kt: @KubeWriteApi",
            "Writer.kt: import io.github.johnnycube.kubekmp.writes.KubeWriteApi",
        ).sorted()

        /**
         * The reviewed lines of the main code that can send something other than a read: the request builders of the
         * writes, the writer's own internals, the upgrade of exec and port-forward, and the review's POST. A new line
         * that matches [SENDING] fails the test, also when it repeats one of these.
         */
        val SENDS = listOf(
            "HttpEvents.kt: import io.github.johnnycube.kubekmp.transport.HttpMethod",
            "HttpEvents.kt: public val method: HttpMethod,",
            "KtorFrameSocket.kt: import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession",
            "KtorFrameSocket.kt: import io.ktor.websocket.CloseReason",
            "KtorFrameSocket.kt: import io.ktor.websocket.Frame",
            "KtorFrameSocket.kt: import io.ktor.websocket.FrameTooBigException",
            "KtorFrameSocket.kt: import io.ktor.websocket.close",
            "KtorFrameSocket.kt: import io.ktor.websocket.readReason",
            "KtorKubeClient.kt: \"ws://\" +",
            "KtorKubeClient.kt: \"wss://\" + url.removePrefix(\"https://\")",
            "KtorKubeClient.kt: KubeResponses.delete(it.status.value, bodyText(it), limits.json)",
            "KtorKubeClient.kt: const val EXEC = \"exec\"",
            "KtorKubeClient.kt: const val PORT_FORWARD = \"portforward\"",
            "KtorKubeClient.kt: const val SWITCHING_PROTOCOLS = 101",
            "KtorKubeClient.kt: engine: HttpClientEngine,",
            "KtorKubeClient.kt: exchange(KubeRequests.review(resource, body)) { KubeResponses.obj(bodyText(it), limits.json) }",
            "KtorKubeClient.kt: http.prepareRequest {",
            "KtorKubeClient.kt: http.prepareRequest {",
            "KtorKubeClient.kt: if (status != SWITCHING_PROTOCOLS) return@execute refusedUpgrade(status, refusalBody(response), subprotocols, warnings)",
            "KtorKubeClient.kt: import io.github.johnnycube.kubekmp.transport.HttpMethod",
            "KtorKubeClient.kt: import io.github.johnnycube.kubekmp.transport.SendGates",
            "KtorKubeClient.kt: import io.ktor.client.HttpClient",
            "KtorKubeClient.kt: import io.ktor.client.engine.ClientEngineClosedException",
            "KtorKubeClient.kt: import io.ktor.client.engine.HttpClientEngine",
            "KtorKubeClient.kt: import io.ktor.client.plugins.HttpRequestTimeoutException",
            "KtorKubeClient.kt: import io.ktor.client.plugins.HttpTimeout",
            "KtorKubeClient.kt: import io.ktor.client.plugins.HttpTimeoutConfig",
            "KtorKubeClient.kt: import io.ktor.client.plugins.api.createClientPlugin",
            "KtorKubeClient.kt: import io.ktor.client.plugins.timeout",
            "KtorKubeClient.kt: import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession",
            "KtorKubeClient.kt: import io.ktor.client.plugins.websocket.WebSockets",
            "KtorKubeClient.kt: import io.ktor.client.request.HttpRequestBuilder",
            "KtorKubeClient.kt: import io.ktor.client.request.header",
            "KtorKubeClient.kt: import io.ktor.client.request.prepareRequest",
            "KtorKubeClient.kt: import io.ktor.client.request.setBody",
            "KtorKubeClient.kt: import io.ktor.client.request.url",
            "KtorKubeClient.kt: import io.ktor.client.statement.HttpResponse",
            "KtorKubeClient.kt: import io.ktor.client.statement.bodyAsChannel",
            "KtorKubeClient.kt: install(WebSockets) {",
            "KtorKubeClient.kt: internal fun newWriter(check: SendCheck): KubeWriter = Writer(check)",
            "KtorKubeClient.kt: it.key.equals(SendGates.HEADER, ignoreCase = true) || it.key.equals(SendGates.MARK_HEADER, ignoreCase = true)",
            "KtorKubeClient.kt: listOf(HttpHeaders.SecWebSocketProtocol to subprotocols.joinToString(\", \")) + gateHeader,",
            "KtorKubeClient.kt: method = io.ktor.http.HttpMethod.parse(spec.method.name)",
            "KtorKubeClient.kt: method = spec.method,",
            "KtorKubeClient.kt: method = spec.method.name,",
            "KtorKubeClient.kt: if (spec.serviceProxy) attributes.put(SERVICE_PROXY_READ, Unit)",
            "KtorKubeClient.kt: request.headers[SendGates.MARK_HEADER] = if (proxied) proxyMark else mark",
            "KtorKubeClient.kt: val proxied = request.attributes.contains(SERVICE_PROXY_READ)",
            "KtorKubeClient.kt: private inner class Writer(private val check: SendCheck) : KubeWriter {",
            "KtorKubeClient.kt: private suspend fun <R> webSocket(",
            "KtorKubeClient.kt: private suspend fun <R> webSocketAttempt(",
            "KtorKubeClient.kt: private val asksWhereItLeaves = SendGates.covers(engine)",
            "KtorKubeClient.kt: private val http = HttpClient(engine) {",
            "KtorKubeClient.kt: response.headers[HttpHeaders.SecWebSocketProtocol],",
            "KtorKubeClient.kt: return block(listOf(SendGates.HEADER to registration.id))",
            "KtorKubeClient.kt: return webSocket(",
            "KtorKubeClient.kt: return webSocket(spec, listOf(PortForwardSessions.SUBPROTOCOL), write) { socket ->",
            "KtorKubeClient.kt: val mark = SendGates.apiMark(endpoint.basePath)",
            "KtorKubeClient.kt: val proxyMark = SendGates.serviceProxyMark(endpoint.basePath)",
            "KtorKubeClient.kt: val SERVICE_PROXY_READ = AttributeKey<Unit>(\"KubeKmpServiceProxyRead\")",
            "KtorKubeClient.kt: val registration = SendGates.open(gate::ask)",
            "KtorKubeClient.kt: val spec = KubeRequests.create(target, obj, options, config.defaultFieldManager)",
            "KtorKubeClient.kt: val spec = KubeRequests.delete(target, options)",
            "KtorKubeClient.kt: val spec = KubeRequests.deleteCollection(target, list, options, everything)",
            "KtorKubeClient.kt: val spec = KubeRequests.exec(pod, options)",
            "KtorKubeClient.kt: val spec = KubeRequests.patch(target, patch, options, config.defaultFieldManager)",
            "KtorKubeClient.kt: val spec = KubeRequests.portForward(pod, options)",
            "KtorKubeClient.kt: val spec = KubeRequests.update(target, obj, options, config.defaultFieldManager)",
            "KtorKubeClient.kt: val spec = RequestSpec(HttpMethod.GET, path, accept = accept)",
            "KtorKubeClient.kt: val write = WriteIntent.of(WriteKind.EXEC, pod.subresource(EXEC), check)",
            "KtorKubeClient.kt: val write = WriteIntent.of(WriteKind.PORT_FORWARD, pod.subresource(PORT_FORWARD), check)",
            "KtorKubeClient.kt: webSocketAttempt(spec, credentials, subprotocols, gate, trace, session)",
            "KubeClients.kt: import io.ktor.client.engine.HttpClientEngine",
            "KubeClients.kt: public val plainHttp: EnginePool<HttpClientEngine>? = null,",
            "KubeClients.kt: public val tls: EnginePool<HttpClientEngine>,",
            // The one read that reaches a workload: a GET through a Service's proxy, with its own mark (decision 0007).
            "ServiceProxy.kt: private const val PROXY = \"proxy\"",
            "ServiceProxy.kt: return ResourcePaths.raw(listOf(\"api\", \"v1\", \"namespaces\", namespace, \"services\", target, PROXY))",
            "Requests.kt: HttpMethod.DELETE,",
            "Requests.kt: HttpMethod.DELETE,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.GET,",
            "Requests.kt: HttpMethod.POST,",
            "Requests.kt: HttpMethod.POST,",
            "Requests.kt: HttpMethod.PUT,",
            "Requests.kt: RequestSpec(HttpMethod.GET, ResourcePaths.collection(target), options.toQuery(), maxBodyBytes = options.maxBodyBytes)",
            "Requests.kt: RequestSpec(HttpMethod.GET, ResourcePaths.collection(target), options.toQuery(), stream = StreamKind.WATCH)",
            "Requests.kt: ResourcePaths.item(pod.subresource(EXEC_SUBRESOURCE)),",
            "Requests.kt: ResourcePaths.item(pod.subresource(PORT_FORWARD_SUBRESOURCE)),",
            "Requests.kt: import io.github.johnnycube.kubekmp.transport.HttpMethod",
            "Requests.kt: internal val NOT_READ_SUBRESOURCES: Set<String> = setOf(\"exec\", \"attach\", \"portforward\", \"proxy\")",
            "Requests.kt: private const val EXEC_SUBRESOURCE = \"exec\"",
            "Requests.kt: private const val PORT_FORWARD_SUBRESOURCE = \"portforward\"",
            "Requests.kt: RequestSpec(HttpMethod.GET, request.path, request.query, accept = request.accept, maxBodyBytes = request.maxBodyBytes)",
            "Requests.kt: public fun serverVersion(): RequestSpec = RequestSpec(HttpMethod.GET, \"/version\")",
            "Requests.kt: public object KubeRequests {",
            "Requests.kt: public val method: HttpMethod,",
            "Requests.kt: requirePod(pod, \"exec\")",
            "Requests.kt: return RequestSpec(HttpMethod.GET, ResourcePaths.item(target), options.toQuery())",
            "Requests.kt: return RequestSpec(HttpMethod.PATCH, ResourcePaths.item(target), query, contentType = patch.contentType, body = patch.body)",
            "Writer.kt: is KtorKubeClient -> newWriter(check)",
            "Writer.kt: is KubeWriterProvider -> writer(check)",
            "Writer.kt: public fun KubeClient.writer(check: SendCheck = SendCheck.Always): KubeWriter = when (this) {",
            "Writer.kt: public fun writer(check: SendCheck): KubeWriter",
        ).sorted()

        /**
         * A line that can send a write or an upgrade, or reach exec, attach, port-forward or proxy: any mention of a
         * method type or of the gates, any type alias and import alias, the imports of request types, building a
         * client, sending a request (explicit type arguments included), the upgrade, and the writer. Text rules can be
         * dodged; the run-time fence of the OkHttp engines (SendGates) is what holds when they are.
         */
        val SENDING = Regex(
            listOf(
                """\bHttpMethod\b|\bmethod\s*=|\.\s*method\s*\(""",
                """\btypealias\b|^import .* as \w+$""",
                """^import (io\.ktor\.(client\.request|client\.plugins|client\.statement|client\.engine|http\.HttpMethod|websocket)|okhttp3)\b|\bokhttp3\.""",
                """\bHttpClient\w*|\.\s*engine\b|\bSendGates\b""",
                """\.\s*(request|prepareRequest|post|put|patch|delete|options|head)\s*(<[^>]*>)?\s*\(|\bprepareRequest\b""",
                """\b(send|request|receive|response)Pipeline\b|\.\s*intercept\s*\(""",
                """\bwebSocket(Attempt)?\s*\(|\bWebSockets\b|"wss?:""",
                """\bUpgrade\b|SecWebSocket|SWITCHING_PROTOCOLS|\b101\b""",
                """"(exec|attach|portforward|proxy)"""",
                """\b[A-Z_]*(EXEC|ATTACH|PORT_FORWARD|PROXY)[A-Z_]*\b""",
                """\bKubeRequests\b\s*\.\s*(create|update|patch|delete|deleteCollection|exec|portForward|review)\b|\bKubeRequests\b(?!\s*\.)""",
                """\bwriter\s*\(|\bnewWriter\b|\bWriter\s*\(""",
            ).joinToString("|"),
        )

        /** Concurrency that no file of the client's main code uses. */
        val ANYWHERE = Regex("""\bGlobalScope\b|\bthread\s*[({]|\bThread\s*\(|\bCoroutineScope\s*\(|\bMainScope\b|\bExecutors\b""")

        /** Starting a coroutine, allowed in [STARTING_FILES] only. */
        val STARTS = Regex("""\b(launch|async)\b""")

        val STARTING_FILES = setOf("Exec.kt", "KtorKubeClient.kt", "Informer.kt", "LocalPortForward.kt", "LocalPortForward.jvm.kt")

        /** Any way to name Suppress (but `addSuppressed`), and the opt-in diagnostics in any spelling. */
        val SUPPRESSION = Regex("""(?<!add)Suppress|OPT_IN|USAGE_ERROR|_IN_USAGE|"OPT_"""")

        /** A type of the writes package in a JVM signature. */
        val WRITES_JVM = Regex("L$WRITES/")
        val WRITES_KLIB = Regex("""io\.github\.johnnycube\.kubekmp\.writes/""")
        val KLIB_NULLABLE_WRITER = Regex("""io\.github\.johnnycube\.kubekmp\.writes/KubeWriter\?\)\.""")

        /** The option and result types of the writes, which no READ entry takes. */
        val WRITE_VALUES_JVM = Regex(
            "L$CLIENT/(Patch|CreateOptions|UpdateOptions|PatchOptions|DeleteOptions|DeleteResult|DeleteCollectionResult|" +
                "WriteOptions|ApplyOptions|PropagationPolicy|Preconditions)[;$]",
        )

        /** A client or channel type in a JVM signature: what can reach the API server, or another server. */
        val CHANNEL_JVM = Regex(
            "L$CLIENT/(KubeClient|KtorKubeClient|KubeEngines|DiscoveryFetcher|DiscoveryCache|informer/InformerSource|" +
                "LoopbackListener|LocalSocket);|" +
                "L$TRANSPORT/(ClusterConnection|EnginePool|EngineFactory|CredentialSource|CredentialExecutor);|Lio/ktor/|Lokhttp3/",
        )
        val CHANNEL_KLIB = Regex(
            """io\.github\.johnnycube\.kubekmp\.client/(KubeClient|KtorKubeClient|KubeEngines|DiscoveryFetcher|DiscoveryCache|""" +
                """LoopbackListener|LocalSocket)\b|io\.github\.johnnycube\.kubekmp\.client\.informer/InformerSource\b|""" +
                """io\.github\.johnnycube\.kubekmp\.transport/(ClusterConnection|EnginePool|EngineFactory|CredentialSource|""" +
                """CredentialExecutor)\b|io\.ktor\.|okhttp3""",
        )
        val JVM_CLASS = Regex("""^public .*\bclass (\S+)""")
        val JVM_MEMBER = Regex("""^\t((?:public|protected)(?: \S+)*?) (?:fun|field) (\S+) (.*)$""")
        val KLIB_CLASS = Regex("""\b(?:class|interface|object) (\S+).*\{$""")
    }
}
