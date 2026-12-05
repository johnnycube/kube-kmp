import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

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
