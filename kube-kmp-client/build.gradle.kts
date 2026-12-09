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
        // The main code opts in to KubeWriteApi declaration by declaration, only where KtorKubeClient builds its writer;
        // the writer's entries carry the marker themselves. A new file that writes does not compile without an opt-in
        // of its own, which ClientWritesApiTest refuses. The tests write freely.
        matching { it.name.endsWith("Test") }.configureEach {
            languageSettings.optIn("io.github.johnnycube.kubekmp.writes.KubeWriteApi")
        }
        commonMain.dependencies {
            api(project(":kube-kmp-core"))
            api(project(":kube-kmp-transport"))
            api(project(":kube-kmp-stream"))
            api(libs.kotlinx.coroutines.core)
            api(libs.ktor.client.core)
            // The SHA-256 of a custom CA's certificates that OutgoingWrite.trust names (PlatformCrypto, Spki).
            implementation(project(":kube-kmp-crypto"))
            // Not api: a JVM or Android module that does not declare kube-kmp-writes itself cannot name the writer, so it
            // cannot write. Kotlin/Native and shared metadata compilations still see it; there the opt-in is the fence.
            implementation(project(":kube-kmp-writes"))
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

// LocalPortForwardIoTest needs a small Dispatchers.IO, which is fixed when the JVM first uses it: it runs alone, in a
// JVM of its own, and jvmTest leaves it out.
val ioStarvationTest = "*.LocalPortForwardIoTest"
val jvmTest = tasks.named<Test>("jvmTest") {
    filter { excludeTestsMatching(ioStarvationTest) }
    // ClientWritesApiTest and ReadEntriesTest read the committed ABI dumps, which checkKotlinAbi ties to the compiled
    // code, and api/public-api.txt, which classifies every entry of them; ClientWritesApiTest also reads the main
    // sources and the build files, for the rules that a dump cannot show.
    val api = layout.projectDirectory.dir("api")
    val sources = layout.projectDirectory.dir("src")
    inputs.dir(api).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("sourceRules")
    inputs.files(layout.projectDirectory.file("build.gradle.kts"), rootProject.layout.projectDirectory.file("build.gradle.kts"))
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("buildFiles")
    systemProperty("kubekmp.client.apiDir", api.asFile.absolutePath)
    systemProperty("kubekmp.client.srcDir", sources.asFile.absolutePath)
    systemProperty("kubekmp.client.buildFile", layout.projectDirectory.file("build.gradle.kts").asFile.absolutePath)
    systemProperty("kubekmp.rootBuildFile", rootProject.layout.projectDirectory.file("build.gradle.kts").asFile.absolutePath)
    systemProperty("kubekmp.client.buildDir", layout.buildDirectory.dir("public-api").get().asFile.absolutePath)
    mustRunAfter("updateKotlinAbi")
}
val jvmIoStarvationTest = tasks.register<Test>("jvmIoStarvationTest") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Runs LocalPortForwardIoTest with kotlinx.coroutines.io.parallelism=4."
    testClassesDirs = jvmTest.get().testClassesDirs
    classpath = jvmTest.get().classpath
    useJUnit()
    filter { includeTestsMatching(ioStarvationTest) }
    systemProperty("kotlinx.coroutines.io.parallelism", "4")
}
tasks.named("check") {
    dependsOn(jvmIoStarvationTest)
}
