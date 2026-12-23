import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.codehaus.mojo.animal_sniffer.ClassListBuilder
import org.codehaus.mojo.animal_sniffer.SignatureChecker
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

buildscript {
    dependencies {
        // checkAndroidApi below. A plain Maven Central artifact (covered by gradle/verification-metadata.xml), not a
        // third-party Gradle plugin.
        classpath(libs.animal.sniffer)
        // Kover makes its HTML report with it. The version Kover asks for has known faults.
        constraints { classpath(libs.freemarker) }
        // The Gradle plugin that makes the publication (docs/decisions/0009-maven-central-by-plugin.md), for a publication
        // alone: an app that includes this build checks the plugins of the build against its own sums, and has none for it.
        // As publication below, which the build script cannot see from here.
        val publication = when (val value = providers.gradleProperty("kubekmp.publication").orNull) {
            null, "false" -> false
            "", "true" -> true
            else -> throw GradleException("kubekmp.publication is \"$value\": give it no value, true or false")
        }
        if (publication) classpath(libs.maven.publish.plugin)
    }
}

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kover) apply false
}

allprojects {
    group = "io.github.johnnycube"
    version = "0.5.0"
}

// What the published modules bring along: the SBOMs, the licences, and no dependency that nothing uses.
apply(from = "gradle/shipped-dependencies.gradle.kts")

// Set for a publication alone: it has the JVM artifacts only (docs/decisions/0005-jvm-artifacts-only.md), see
// publication/publication.gradle.kts. Only then is the plugin that publishes on the classpath, see buildscript above.
// -Pkubekmp.publication and -Pkubekmp.publication=true set it, =false or no property leave it out.
val publication = when (val value = providers.gradleProperty("kubekmp.publication").orNull) {
    null, "false" -> false
    "", "true" -> true
    else -> throw GradleException("kubekmp.publication is \"$value\": give it no value, true or false")
}
if (publication) apply(from = "publication/publication.gradle.kts")

// Modules that use plumbing marked with InternalKubeKmpApi. Consumers outside this build must opt in
// explicitly, which is the point of the marker.
val sharesInternals = setOf(
    "kube-kmp-core",
    "kube-kmp-transport",
    "kube-kmp-client",
    "kube-kmp-stream",
    "kube-kmp-testing",
    "kube-kmp-auth-ktor",
)

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<KotlinMultiplatformExtension> {
            // Compiled in every build and left out of a publication, which would name every target the module has.
            if (!publication) {
                iosArm64()
                iosSimulatorArm64()
            }
            // What a consumer needs: its compiler reads class files up to one version above its own. So the code and the
            // standard library it asks for stay at 2.3 while the build's compiler moves on; consumer-check compiles with
            // Kotlin 2.3.0. A consumer still resolves the standard library 2.4.10, which kotlinx.serialization and
            // snakeyaml-engine-kmp ask for, so Kotlin 2.2 is not enough (gradle/libs.versions.toml).
            compilerOptions {
                languageVersion = KotlinVersion.KOTLIN_2_3
                apiVersion = KotlinVersion.KOTLIN_2_3
            }
            coreLibrariesVersion = libs.versions.kotlin.consumer.stdlib.get()
            // The class library of Java 17, which the JVM artifacts need, and not the one of the JDK that builds: what came
            // later would compile, pass every test here and be missing at run time. The tests may use it. checkAndroidApi
            // below holds the same classes to Android API 30.
            targets.withType<KotlinJvmTarget>().configureEach {
                compilations.named("main") {
                    compileTaskProvider.configure { compilerOptions.freeCompilerArgs.add("-Xjdk-release=17") }
                }
            }
            // Kotlin's built-in ABI validation: the public API of every module is recorded in api/ (a JVM dump and
            // a klib dump for the iOS targets) and `check` fails when it changes. After a deliberate API change, run
            // `./gradlew updateKotlinAbi` and commit the dumps. Plumbing marked InternalKubeKmpApi is not public API
            // for consumers, so it stays out of the dumps, except in kube-kmp-writes and kube-kmp-client: their tests
            // read their dumps (the writes' to prove that nothing there leads to a writer but a client, the client's to
            // classify every entry as a read, the writer or inert), and a filtered declaration would be invisible to
            // them while any consumer that opts in could still call it.
            val dumpsPlumbing = project.name == "kube-kmp-writes" || project.name == "kube-kmp-client"
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation {
                if (!dumpsPlumbing) {
                    filters {
                        exclude {
                            annotatedWith.add("io.github.johnnycube.kubekmp.core.InternalKubeKmpApi")
                        }
                    }
                }
            }
            if (project.name in sharesInternals) {
                compilerOptions {
                    optIn.add("io.github.johnnycube.kubekmp.core.InternalKubeKmpApi")
                }
            }
            // Without data classes, equals, hashCode and toString are written by hand (docs/decisions/0004): PublicModelsTest
            // checks them for every class of the module's JVM dump.
            sourceSets.matching { it.name == "jvmTest" }.configureEach {
                kotlin.srcDir(rootProject.file("kube-kmp-core/src/modelTestSupport/kotlin"))
            }
            val dump = layout.projectDirectory.file("api/${project.name}.api")
            // It also reads the constructors of the other modules' classes from their dumps.
            val dumps = rootProject.fileTree(rootProject.rootDir) { include("kube-kmp-*/api/*.api") }
            tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
                inputs.files(dumps).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("modelsDumps")
                systemProperty("kubekmp.models.dump", dump.asFile.absolutePath)
            }
            sourceSets.configureEach {
                // Tests drive virtual time with TestCoroutineScheduler, whose API is still marked experimental.
                if (name.endsWith("Test")) languageSettings.optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
            }
        }

        // Android consumes the JVM artifacts, so their own classes must only call what Android API 30 has. The JDK
        // used to compile them has more (ServerSocketChannel.open(ProtocolFamily) is JDK 15 and Android 34).
        val androidApiSignature = configurations.create("androidApiSignature") {
            isCanBeConsumed = false
            isTransitive = false
        }
        dependencies {
            androidApiSignature(variantOf(libs.gummy.bears.api30) { artifactType("signature") })
        }
        val checkAndroidApi = tasks.register<CheckAndroidApi>("checkAndroidApi") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Checks that the JVM main classes only call Android API 30, the minSdk of pock8s."
            val main = project.extensions.getByType<KotlinMultiplatformExtension>().targets.getByName("jvm").compilations.getByName("main")
            classes.from(main.output.classesDirs)
            classpath.from(main.compileDependencyFiles)
            signature.from(androidApiSignature)
            report.set(layout.buildDirectory.file("reports/android-api/check.txt"))
        }
        tasks.named("check") {
            dependsOn(checkAndroidApi)
        }
    }
}

// The percentage of its lines that the tests of a module have to run (`./gradlew koverVerify`, part of `check`): a little below
// what they ran on 20 December 2026. Raise one when the tests got better; lower none without a reason in the commit.
val coverage = mapOf(
    "kube-kmp-core" to 82,
    "kube-kmp-transport" to 83,
    "kube-kmp-client" to 95,
    "kube-kmp-stream" to 96,
    "kube-kmp-writes" to 95,
    "kube-kmp-auth" to 95,
    "kube-kmp-auth-ktor" to 95,
    "kube-kmp-config" to 97,
    "kube-kmp-yaml" to 97,
    "kube-kmp-crypto" to 95,
    "kube-kmp-testing" to 96,
)

subprojects {
    val bound = coverage[name] ?: return@subprojects
    apply(plugin = "org.jetbrains.kotlinx.kover")
    extensions.configure<KoverProjectExtension> {
        // The classes of the libraries run as they are: looking at them too costs every test seconds.
        currentProject.instrumentation.includedClasses.add("io.github.johnnycube.*")
        reports.total.verify.rule { minBound(bound) }
    }
}

/**
 * Checks the classes compiled from this build's JVM sources against an animal-sniffer signature of the Android API.
 * Classes of the dependencies and of the module itself are known; every other class, method or field they reference
 * must be in the signature. The dependencies are not checked themselves: they are someone else's Android support.
 */
abstract class CheckAndroidApi : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classes: ConfigurableFileCollection

    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val signature: ConfigurableFileCollection

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val problems = mutableListOf<String>()
        val log = object : org.codehaus.mojo.animal_sniffer.logging.Logger {
            override fun info(message: String) = Unit
            override fun info(message: String, t: Throwable) = Unit
            override fun debug(message: String) = Unit
            override fun debug(message: String, t: Throwable) = Unit
            override fun warn(message: String) = Unit
            override fun warn(message: String, t: Throwable) = Unit
            override fun error(message: String) {
                problems += message
            }
            override fun error(message: String, t: Throwable) {
                problems += "$message: $t"
            }
        }
        val own = classes.files.filter { it.exists() }.toTypedArray()
        val known = ClassListBuilder(log)
        known.process(classpath.files.filter { it.exists() }.toTypedArray())
        known.process(own)
        val checker = signature.singleFile.inputStream().buffered().use { SignatureChecker(it, known.packages, log) }
        checker.setSourcePath(emptyList())
        checker.process(own)
        if (checker.isSignatureBroken || problems.isNotEmpty()) {
            throw GradleException("Calls outside the Android API 30 signature:\n" + problems.joinToString("\n"))
        }
        report.get().asFile.writeText("No calls outside the Android API 30 signature.\n")
    }
}

// ktlint runs from its Maven Central artifact (covered by gradle/verification-metadata.xml), not through a third-party
// Gradle plugin. The rules and their exceptions live in .editorconfig. `check`, and so `build`, runs ktlintCheck.
val ktlint: Configuration = configurations.create("ktlint") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    ktlint(libs.ktlint.cli)
}

val ktlintPatterns = listOf("**/src/**/*.kt", "*.kts", "*/*.kts", "!**/build/**")
val ktlintInputs = fileTree(rootDir) {
    include("**/src/**/*.kt", "*.kts", "*/*.kts", ".editorconfig")
    exclude("**/build/**")
}

val ktlintCheck = tasks.register<JavaExec>("ktlintCheck") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks the Kotlin sources and build scripts with ktlint."
    val report = layout.buildDirectory.file("reports/ktlint/ktlint.txt")
    inputs.files(ktlintInputs).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(report)
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    // ktlint embeds the IntelliJ PSI, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    // The forked JVM's heap; without a limit it may take a quarter of the machine's memory.
    maxHeapSize = "1g"
    workingDir = rootDir
    // The plain reporter prints to the console; the second one writes the report that makes the task up to date.
    args(listOf("--relative", "--reporter=plain", "--reporter=plain,output=${report.get().asFile}") + ktlintPatterns)
}

tasks.register<JavaExec>("ktlintFormat") {
    group = "formatting"
    description = "Fixes the ktlint findings that can be fixed automatically."
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    // ktlint embeds the IntelliJ PSI, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    // The forked JVM's heap; without a limit it may take a quarter of the machine's memory.
    maxHeapSize = "1g"
    workingDir = rootDir
    args(listOf("--relative", "--format") + ktlintPatterns)
}

// detekt looks for faults, with the rules of config/detekt.yml. It runs as ktlint does, from its Maven Central artifact, once
// over the main code of all published modules, with their classpath: most of its rules need the types. That takes a while, so
// `check` leaves it out; CI runs `./gradlew build detektCheck`.
val detekt: Configuration = configurations.create("detekt") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    detekt(libs.detekt.cli)
    // The versions detekt's Kotlin analysis asks for have known faults: guava is raised, and lz4 is not needed here.
    constraints { detekt(libs.guava) }
}
detekt.exclude(group = "org.lz4", module = "lz4-java")

val published = subprojects.filter { it.name.startsWith("${rootProject.name}-") }

// What the main code of the published modules is compiled against, the modules themselves included.
val detektClasspath: Configuration = configurations.create("detektClasspath") {
    isCanBeConsumed = false
    attributes {
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    published.forEach { detektClasspath(it) }
}

tasks.register<JavaExec>("detektCheck") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Looks for faults in the main code with detekt."
    val sources =
        files(published.flatMap { listOf(it.file("src/commonMain/kotlin"), it.file("src/jvmMain/kotlin")) }.filter { it.isDirectory })
    val config = layout.projectDirectory.file("config/detekt.yml")
    val baseline = layout.projectDirectory.file("config/detekt-baseline.xml")
    val report = layout.buildDirectory.file("reports/detekt/detekt.md")
    inputs.files(sources).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(config, baseline).withPathSensitivity(PathSensitivity.NAME_ONLY)
    inputs.files(detektClasspath).withNormalizer(ClasspathNormalizer::class.java)
    outputs.file(report)
    outputs.cacheIf { true }
    classpath = detekt
    mainClass.set("dev.detekt.cli.Main")
    // detekt embeds the Kotlin compiler, which still uses sun.misc.Unsafe.
    jvmArgs("--sun-misc-unsafe-memory-access=allow")
    maxHeapSize = "1g"
    workingDir = rootDir
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf("--input", sources.joinToString(":"), "--config", config.asFile.path, "--baseline", baseline.asFile.path) +
                listOf("--analysis-mode", "full", "--classpath", detektClasspath.asPath, "--jvm-target", "17") +
                listOf("--base-path", rootDir.path, "--report", "markdown:${report.get().asFile}") +
                // For the compiler: the common and the JVM code are one module here.
                listOf("--", "-Xmulti-platform", "-opt-in=io.github.johnnycube.kubekmp.core.InternalKubeKmpApi")
        },
    )
}

tasks.named("check") {
    dependsOn(ktlintCheck)
}

/**
 * docs/COMPATIBILITY.md shows the supported Kubernetes minors and the pins of compatibility/versions.json, the file
 * the compatibility workflow builds its matrix from. Fails when they disagree: the minors of the matrix header, or
 * the block between the markers, which the failure prints as it should read.
 */
abstract class CheckCompatibilityDoc : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val versions: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val doc: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    @Suppress("UNCHECKED_CAST")
    fun check() {
        val json = groovy.json.JsonSlurper().parse(versions.get().asFile) as Map<String, Any?>
        val kind = json["kind"] as Map<String, String>
        val kubernetes = json["kubernetes"] as List<Map<String, String>>
        val minors = kubernetes.map { it.getValue("minor") }
        val expected = buildList {
            add(BEGIN)
            add("| Kubernetes | kind node image |")
            add("| --- | --- |")
            kubernetes.forEach { add("| ${it.getValue("minor")} | `${it.getValue("nodeImage")}` |") }
            add("")
            add("kind `${kind.getValue("version")}`, `kind-linux-amd64` with SHA-256 `${kind.getValue("sha256")}`.")
            add(END)
        }.joinToString("\n")

        val text = doc.get().asFile.readText()
        val problems = mutableListOf<String>()
        val start = text.indexOf(BEGIN)
        val end = text.indexOf(END)
        if (start < 0 || end < start) {
            problems += "The markers `$BEGIN` and `$END` are missing."
        } else if (text.substring(start, end + END.length) != expected) {
            problems += "The supported versions differ from compatibility/versions.json. They should read:\n\n$expected"
        }
        val header = text.lineSequence().firstOrNull { it.startsWith("| kube-kmp | older |") }
        val columns = header?.split("|")?.map { it.trim() }?.filter { it.isNotEmpty() }?.drop(2)
        if (columns != minors) {
            problems += "The matrix header names $columns, compatibility/versions.json $minors."
        }
        if (problems.isNotEmpty()) {
            throw GradleException("docs/COMPATIBILITY.md and compatibility/versions.json disagree.\n" + problems.joinToString("\n"))
        }
        report.get().asFile.writeText("docs/COMPATIBILITY.md matches compatibility/versions.json: $minors\n")
    }

    private companion object {
        const val BEGIN = "<!-- compatibility/versions.json: begin -->"
        const val END = "<!-- compatibility/versions.json: end -->"
    }
}

val checkCompatibilityDoc = tasks.register<CheckCompatibilityDoc>("checkCompatibilityDoc") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that docs/COMPATIBILITY.md shows the versions of compatibility/versions.json."
    versions.set(layout.projectDirectory.file("compatibility/versions.json"))
    doc.set(layout.projectDirectory.file("docs/COMPATIBILITY.md"))
    report.set(layout.buildDirectory.file("reports/compatibility/check.txt"))
}

tasks.named("check") {
    dependsOn(checkCompatibilityDoc)
}

/**
 * No public class is a data class (docs/decisions/0004-api-that-can-grow.md): its generated `copy` and `componentN` would make
 * every property added later a break. Reads the ABI dumps, which checkKotlinAbi ties to the code, and fails on any public
 * `copy` or `componentN` in them, so a data class that comes back fails the build with the next dump update. Most dumps leave
 * out what is marked InternalKubeKmpApi, which a consumer can still opt in to: so the main sources are read as well, and
 * every data class there has to say `private` or `internal` on its own line, or be one of [NESTED_IN_INTERNAL].
 */
abstract class CheckNoDataClasses : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val dumps: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val generated = Regex("""\bfun (copy|component\d+) ?\(""")
        val found = dumps.files.sortedBy { it.path }.flatMap { dump ->
            var owner = ""
            dump.readLines().mapNotNull { line ->
                if (CLASS.containsMatchIn(line)) owner = line.trim().substringBefore(" {")
                if (generated.containsMatchIn(line)) "${dump.name}: $owner: ${line.trim().substringBefore(" //")}" else null
            }
        } + sources.files.sortedBy { it.path }.flatMap { source ->
            source.readLines().mapIndexedNotNull { index, line ->
                val name = SOURCE.find(line)?.groupValues?.last()
                if (name != null && "${source.name}: $name" !in NESTED_IN_INTERNAL) "${source.name}:${index + 1}: ${line.trim()}" else null
            }
        }
        if (found.isNotEmpty()) {
            throw GradleException(
                "Public data classes, or functions that look like theirs, are in the API. Write a plain class with equals, " +
                    "hashCode and toString instead (CONTRIBUTING.md, \"The public API\"):\n" + found.joinToString("\n"),
            )
        }
        val checked = "${dumps.files.size} dumps and ${sources.files.size} sources"
        report.get().asFile.writeText("No public copy or componentN and no public data class in $checked.\n")
    }

    private companion object {
        val CLASS = Regex("""^\s*(public |final |open |abstract |sealed |data )*(class|interface|object) """)

        /** A data class that does not say private or internal. */
        val SOURCE = Regex("""^\s*((public|open|final|sealed|abstract|inner|expect|actual|@\S+)\s+)*data\s+class\s+(\w+)""")

        /** Data classes in an internal interface, which cannot say internal themselves. */
        val NESTED_IN_INTERNAL = setOf("PortForwardSessions.kt: Opened", "PortForwardSessions.kt: Error")
    }
}

val checkNoDataClasses = tasks.register<CheckNoDataClasses>("checkNoDataClasses") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that no public class is a data class, by the ABI dumps and the main sources."
    dumps.from(fileTree(rootDir) { include("kube-kmp-*/api/*.api") })
    sources.from(fileTree(rootDir) { include("kube-kmp-*/src/*Main/**/*.kt") })
    report.set(layout.buildDirectory.file("reports/api/no-data-classes.txt"))
    // After a dump update in the same build.
    mustRunAfter(published.map { "${it.path}:updateKotlinAbi" })
}

tasks.named("check") {
    dependsOn(checkNoDataClasses)
}

// checkKotlinAbi ties the dumps in api/ to the code, but passes after any change once updateKotlinAbi has run. This holds
// them to the baselines of the releases in compatibility/api-baseline/, see the header of compatibility/api_baseline.py.
// Both tasks need python3, the standard library only.
val checkApiBaseline = tasks.register<Exec>("checkApiBaseline") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks that the public API still has what the baselines of the releases have."
    inputs.files("compatibility/api_baseline.py", "build.gradle.kts").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("compatibility/api-baseline").withPathSensitivity(PathSensitivity.RELATIVE)
    // The dumps, and the sources for their opt-in markers and the plumbing.
    inputs.files(fileTree(rootDir) { include("kube-kmp-*/api/*.api", "kube-kmp-*/src/*Main/**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val report = layout.buildDirectory.file("reports/compatibility/api-baseline.txt")
    outputs.file(report)
    workingDir = rootDir
    commandLine("python3", "-B", "compatibility/api_baseline.py", "check")
    doLast { report.get().asFile.writeText("ok\n") }
    // After a dump update in the same build.
    mustRunAfter(published.map { "${it.path}:updateKotlinAbi" })
}

val testCompatibilityScripts = tasks.register<Exec>("testCompatibilityScripts") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Runs the self-tests of the scripts in compatibility/."
    inputs.files(fileTree("compatibility") { include("*.py") }).withPathSensitivity(PathSensitivity.RELATIVE)
    val report = layout.buildDirectory.file("reports/compatibility/scripts.txt")
    outputs.file(report)
    workingDir = rootDir.resolve("compatibility")
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", ".")
    doLast { report.get().asFile.writeText("ok\n") }
}

tasks.named("check") {
    dependsOn(checkApiBaseline, testCompatibilityScripts)
}
