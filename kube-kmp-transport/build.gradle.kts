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

    sourceSets {
        commonMain.dependencies {
            api(project(":kube-kmp-core"))
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // Ktor stays out of commonMain: the contracts are usable without an HTTP stack. Only the engine factories
        // of each platform depend on it.
        jvmMain.dependencies {
            implementation(project(":kube-kmp-crypto"))
            api(libs.ktor.client.core)
            api(libs.ktor.client.okhttp)
            api(libs.okhttp)
            implementation(libs.ktor.client.cio)
        }
        jvmTest.dependencies {
            implementation(libs.okhttp.mockwebserver)
            implementation(libs.okhttp.tls)
        }
        // Only where the root build adds the iOS targets: a publication has none.
        matching { it.name == "iosMain" }.configureEach {
            dependencies {
                implementation(project(":kube-kmp-crypto"))
                api(libs.ktor.client.core)
                implementation(libs.ktor.client.darwin)
            }
        }
    }
}
