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

    sourceSets {
        commonMain.dependencies {
            api(project(":kube-kmp-core"))
            implementation(project(":kube-kmp-yaml"))
        }
        commonTest.dependencies {
            // Only for ReadyContextTest: what the report calls ready is what the transport's types take.
            implementation(project(":kube-kmp-transport"))
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
