import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    id("org.jetbrains.kotlin.jvm") apply false
}

val ours = "io.github.johnnycube"
val released = providers.gradleProperty("kubekmp.version").get()
val next = providers.gradleProperty("kubekmp.next").get()
val modules = listOf(
    "core", "transport", "client", "stream", "writes", "auth", "auth-ktor", "config", "yaml", "crypto", "testing",
).map { "kube-kmp-$it" }

subprojects {
    val pomsOnly = name == "maven"
    apply(plugin = "org.jetbrains.kotlin.jvm")

    repositories {
        // `repository` has what is to be published, `next` the same files as the version after it.
        for (folder in listOf("repository", "next")) {
            maven {
                url = uri(rootDir.resolveSibling(folder))
                content { includeGroup(ours) }
                metadataSources {
                    mavenPom()
                    artifact()
                    if (pomsOnly) ignoreGradleMetadataRedirection()
                }
            }
        }
        mavenCentral {
            content { excludeGroup(ours) }
            if (pomsOnly) {
                metadataSources {
                    mavenPom()
                    artifact()
                    ignoreGradleMetadataRedirection()
                }
            }
        }
    }

    extensions.configure<KotlinJvmProjectExtension> {
        compilerOptions.jvmTarget = JvmTarget.JVM_17
        sourceSets.getByName("main").kotlin.srcDir(rootDir.resolve("src"))
    }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    val end = if (pomsOnly) "-jvm" else ""
    dependencies {
        // What OlderKotlinUse.kt and Main.kt name; the other modules come along.
        for (module in listOf("client", "writes", "testing", "config", "yaml", "auth-ktor")) {
            add("implementation", "$ours:kube-kmp-$module$end:$released")
        }
    }

    // OlderKotlinUse.kt compiles with what the artifacts export, and Main.kt runs with what they bring along, on the oldest Java
    // that the README promises. Without a Java 17 the build fails; it never runs on another.
    val java17 = extensions.getByType<JavaToolchainService>().launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    val main = extensions.getByType<SourceSetContainer>()["main"]
    val runs = tasks.register<JavaExec>("runs") {
        javaLauncher = java17
        classpath = main.runtimeClasspath
        mainClass = "MainKt"
        maxHeapSize = "256m"
    }
    tasks.named("check") { dependsOn(runs) }
}

// Whichever artifact is asked for at a higher version, all of them come at that version.
project(":gradle") {
    val raising = modules.associateWith { raised ->
        listOf("compileClasspath", "runtimeClasspath").map { like ->
            configurations.create("$raised-$like") {
                isCanBeConsumed = false
                val attributesOfKotlin = configurations[like].attributes
                attributes {
                    for (key in attributesOfKotlin.keySet()) {
                        @Suppress("UNCHECKED_CAST")
                        attribute(key as Attribute<Any>, attributesOfKotlin.getAttribute(key)!!)
                    }
                }
                for (module in modules) {
                    project.dependencies.add(name, "$ours:$module:${if (module == raised) next else released}")
                }
            }.incoming.resolutionResult.rootComponent
        }
    }
    val oneVersion = tasks.register("oneVersion") {
        val results = raising
        val (wanted, owner) = next to ours
        val all = modules.size
        doLast {
            for ((raised, roots) in results) {
                for (root in roots) {
                    val found = mutableSetOf<ModuleVersionIdentifier>()
                    val open = ArrayDeque(listOf(root.get()))
                    while (open.isNotEmpty()) {
                        for (edge in open.removeFirst().dependencies) {
                            val selected = (edge as? ResolvedDependencyResult ?: throw GradleException("$edge")).selected
                            if (found.add(selected.moduleVersion!!)) open += selected
                        }
                    }
                    val versions = found.filter { it.group == owner }.associate { it.name to it.version }
                    if (versions.size < all || versions.values.toSet() != setOf(wanted)) {
                        throw GradleException("$raised at $wanted does not raise all: $versions")
                    }
                }
            }
        }
    }
    tasks.named("check") { dependsOn(oneVersion) }
}
