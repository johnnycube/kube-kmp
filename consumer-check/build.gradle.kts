import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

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

// Every published module, for OlderKotlinUse.kt.
val published = rootProject.subprojects.map { it.name }.filter { it.startsWith("kube-kmp-") }

dependencies {
    implementation(project(":kube-kmp-client"))
    testImplementation(project(":kube-kmp-writes"))
    published.forEach { testImplementation(project(":$it")) }
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlin.compiler.embeddable)
}

// What a consumer with an older Kotlin has on its compile classpath, its standard library included: the one the modules ask
// for, not the one of this build.
val olderConsumer = configurations.create("olderConsumer") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
    }
}
val olderCompiler = configurations.create("olderCompiler") { isCanBeConsumed = false }

dependencies {
    published.forEach { olderConsumer(project(":$it")) }
    olderCompiler(libs.kotlin.compiler.older)
}

// OlderKotlinUse.kt uses every published module, so this reads the metadata of all of them with that compiler.
val compileWithOlderKotlin = tasks.register<JavaExec>("compileWithOlderKotlin") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Compiles OlderKotlinUse.kt with the oldest Kotlin a consumer is tested with."
    val source = layout.projectDirectory.file("src/test/kotlin/io/github/johnnycube/kubekmp/consumer/OlderKotlinUse.kt")
    val classes = layout.buildDirectory.dir("older-kotlin")
    inputs.file(source).withPathSensitivity(PathSensitivity.NONE)
    inputs.files(olderConsumer).withNormalizer(ClasspathNormalizer::class.java)
    outputs.dir(classes)
    classpath = olderCompiler
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    maxHeapSize = "1g"
    argumentProviders.add(
        CommandLineArgumentProvider {
            // kotlin.time.Instant, the type of some properties, is stable since Kotlin 2.3.
            listOf("-opt-in=kotlin.time.ExperimentalTime", "-no-stdlib", "-no-reflect", "-jvm-target", "17") +
                listOf("-classpath", olderConsumer.asPath, "-d", classes.get().asFile.path, source.asFile.path)
        },
    )
}

tasks.check {
    dependsOn(compileWithOlderKotlin)
}

tasks.test {
    val readOnly = configurations.compileClasspath
    val withWrites = configurations.testCompileClasspath
    inputs.files(readOnly).withNormalizer(ClasspathNormalizer::class.java)
    inputs.files(withWrites).withNormalizer(ClasspathNormalizer::class.java)
    val readme = rootProject.layout.projectDirectory.file("README.md")
    inputs.file(readme).withPathSensitivity(PathSensitivity.NONE).withPropertyName("readme")
    systemProperty("kubekmp.consumer.readme", readme.asFile.absolutePath)
    // PublicApiTest holds PublicApi*.kt to the dumps, without what the baseline leaves out.
    inputs.files(rootProject.fileTree(".") { include("kube-kmp-*/api/*.api") })
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("apiDumps")
    inputs.files(rootProject.fileTree("compatibility/api-baseline") { include("*.txt") })
        .withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("outsideThePromise")
    systemProperty("kubekmp.consumer.root", rootProject.layout.projectDirectory.asFile.absolutePath)
    // After a dump update in the same build.
    mustRunAfter(published.map { ":$it:updateKotlinAbi" })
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
