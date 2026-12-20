import org.codehaus.mojo.animal_sniffer.ClassListBuilder
import org.codehaus.mojo.animal_sniffer.SignatureChecker
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

buildscript {
    dependencies {
        // checkAndroidApi below. A plain Maven Central artifact (covered by gradle/verification-metadata.xml), not a
        // third-party Gradle plugin.
        classpath(libs.animal.sniffer)
    }
}

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
}

allprojects {
    group = "io.github.johnnycube"
    version = "0.5.0"
}

// What the published modules bring along: the SBOMs, the licences, and no dependency that nothing uses.
apply(from = "gradle/shipped-dependencies.gradle.kts")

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
