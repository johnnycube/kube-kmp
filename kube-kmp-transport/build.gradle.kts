import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// The version the default `User-Agent` carries: the build's, never a text to keep in step by hand.
abstract class WriteVersion : DefaultTask() {
    @get:Input
    abstract val version: Property<String>

    @get:OutputDirectory
    abstract val directory: DirectoryProperty

    @TaskAction
    fun write() {
        directory.file("io/github/johnnycube/kubekmp/transport/Version.kt").get().asFile.apply { parentFile.mkdirs() }.writeText(
            """
            |package io.github.johnnycube.kubekmp.transport
            |
            |internal const val KUBE_KMP_VERSION: String = "${version.get()}"
            |
            """.trimMargin(),
        )
    }
}
val writeVersion = tasks.register<WriteVersion>("writeVersion") {
    description = "Writes the version of the build as a constant."
    version.set(project.version.toString())
    directory.set(layout.buildDirectory.dir("generated/version/kotlin"))
}
// The test that holds the User-Agent to it.
tasks.withType<Test>().configureEach { systemProperty("kubekmp.version", project.version.toString()) }

kotlin {
    // Explicit API mode: every public declaration of a published library is a decision, not an accident.
    explicitApi()

    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(writeVersion)
            dependencies {
                api(project(":kube-kmp-core"))
                api(libs.kotlinx.coroutines.core)
            }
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
            // Not api: no OkHttp type is in the public API, and a consumer gets no compile dependency on its version.
            implementation(libs.ktor.client.okhttp)
            implementation(libs.okhttp)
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
