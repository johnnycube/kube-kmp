import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
}

allprojects {
    group = "io.github.johnnycube"
    version = "0.1.0-SNAPSHOT"
}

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
            // for consumers, so it stays out of the dumps.
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation {
                filters {
                    exclude {
                        annotatedWith.add("io.github.johnnycube.kubekmp.core.InternalKubeKmpApi")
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
    workingDir = rootDir
    args(listOf("--relative", "--format") + ktlintPatterns)
}

tasks.named("check") {
    dependsOn(ktlintCheck)
}
