import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// A JVM consumer of kube-kmp-client, as a module that only reads has it: the client and nothing else. Its test
// compiles code against that classpath, and against it with kube-kmp-writes added, and checks which code the
// compiler refuses. Not published.
plugins {
    kotlin("jvm")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The same bytecode level as the libraries (there is no Java source; Kotlin's check wants the two to agree).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(project(":kube-kmp-client"))
    testImplementation(project(":kube-kmp-writes"))
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlin.compiler.embeddable)
}

tasks.test {
    val readOnly = configurations.compileClasspath
    val withWrites = configurations.testCompileClasspath
    inputs.files(readOnly).withNormalizer(ClasspathNormalizer::class.java)
    inputs.files(withWrites).withNormalizer(ClasspathNormalizer::class.java)
    val readme = rootProject.layout.projectDirectory.file("README.md")
    inputs.file(readme).withPathSensitivity(PathSensitivity.NONE).withPropertyName("readme")
    systemProperty("kubekmp.consumer.readme", readme.asFile.absolutePath)
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dkubekmp.consumer.readOnly=${readOnly.get().asPath}",
                "-Dkubekmp.consumer.withWrites=${withWrites.get().asPath}",
            )
        },
    )
    maxHeapSize = "1g"
}
