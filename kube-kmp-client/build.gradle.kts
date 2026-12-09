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
            // Not api: a module that does not declare kube-kmp-writes itself cannot name the writer, so it cannot write.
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
