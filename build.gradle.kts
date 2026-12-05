import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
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
