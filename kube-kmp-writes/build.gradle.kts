import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// The write API of kube-kmp and nothing else: the KubeWriteApi marker, SendCheck, OutgoingWrite with WriteKind, and the
// KubeWriter interface. No implementation. From 0.3.0 kube-kmp-client implements the writer over its own pipeline and
// depends on this artifact with implementation, so a JVM or Android consumer that does not declare it cannot name a writer
// (Kotlin/Native and shared metadata compilations see it transitively; there the opt-in is the fence).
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
            // The types the writer names: references, objects and the write options (core), exec and port-forward (stream).
            api(project(":kube-kmp-core"))
            api(project(":kube-kmp-stream"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        configureEach {
            // Only the tests use the writer. The main code declares it and needs no opt-in.
            if (name.endsWith("Test")) languageSettings.optIn("io.github.johnnycube.kubekmp.writes.KubeWriteApi")
        }
    }
}

// WritesArtifactTest reads the committed ABI dumps, which checkKotlinAbi ties to the compiled code, and the compiled
// main classes of the JVM target (on the test classpath anyway).
tasks.named<Test>("jvmTest") {
    val api = layout.projectDirectory.dir("api")
    inputs.dir(api).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    systemProperty("kubekmp.writes.apiDir", api.asFile.absolutePath)
    // When both run, the tests read the dumps as updateKotlinAbi leaves them.
    mustRunAfter("updateKotlinAbi")
    val mainClasses = kotlin.targets.getByName("jvm").compilations.getByName("main").output.classesDirs
    systemProperty("kubekmp.writes.classesDirs", mainClasses.asPath)
}
