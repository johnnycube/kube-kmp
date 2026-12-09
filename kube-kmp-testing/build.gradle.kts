import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // Explicit API mode: every public declaration of a published library is a decision, not an accident.
    explicitApi()

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        // The fake opts in to KubeWriteApi only where it implements the writer; its tests write freely.
        matching { it.name.endsWith("Test") }.configureEach {
            languageSettings.optIn("io.github.johnnycube.kubekmp.writes.KubeWriteApi")
        }
        commonMain.dependencies {
            api(project(":kube-kmp-client"))
            // Not api, as in the client: a test set without kube-kmp-writes uses the fake for reads only.
            implementation(project(":kube-kmp-writes"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmTest {
            // The write contract also runs against a real cluster; it loads its kubeconfig as the client's live tests do.
            kotlin.srcDir(rootProject.file("kube-kmp-client/src/liveTestSupport/kotlin"))
            dependencies {
                implementation(project(":kube-kmp-config"))
                // KubeWriterContract runs the client's writer against a local TLS server.
                implementation(libs.okhttp.mockwebserver)
                implementation(libs.okhttp.tls)
            }
        }
    }
}
