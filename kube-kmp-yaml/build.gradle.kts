import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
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
            api(libs.kotlinx.serialization.json)
            // Never part of the public API: only the event parser is used, behind KubeYaml (decision 0002).
            implementation(libs.snakeyaml.engine.kmp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
