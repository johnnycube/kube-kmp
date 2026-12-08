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
        commonMain.dependencies {
            api(project(":kube-kmp-core"))
            api(project(":kube-kmp-transport"))
            api(project(":kube-kmp-stream"))
            api(libs.kotlinx.coroutines.core)
            api(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmTest {
            // The kubeconfig loading of the live tests, shared with the live contract run in kube-kmp-testing.
            kotlin.srcDir(rootProject.file("kube-kmp-client/src/liveTestSupport/kotlin"))
            dependencies {
                implementation(project(":kube-kmp-config"))
                implementation(libs.okhttp.mockwebserver)
                implementation(libs.okhttp.tls)
            }
        }
    }
}
