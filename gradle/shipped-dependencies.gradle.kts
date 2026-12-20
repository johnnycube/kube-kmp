import groovy.json.JsonOutput
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.spi.ToolProvider
import javax.xml.parsers.DocumentBuilderFactory

// What the published modules bring to their users: everything here reads the resolved classpaths of the JVM target, not what
// the build files say. For each module
//
//   writeSbom                a CycloneDX list of what it brings, in build/sbom/. CI looks it up in the vulnerability database,
//                            and publication/ puts it beside the artifact
//   checkLicenses            each of those has a licence of the list below
//   checkUnusedDependencies  the code uses every library the build file declares
//
// The versions are those Gradle resolves. Maven resolves in its own way and may take an older one that a POM names, of
// kotlin-stdlib for example.
//
// No Gradle plugin does this, so that none has to be trusted for it.

// By the name in the POM. Add one only when it is compatible with the Apache License 2.0 of this library, and nobody who uses
// the library has to do more for it than keep a notice.
val allowedLicences = mapOf(
    "Apache-2.0" to "Apache-2.0",
    "The Apache Software License, Version 2.0" to "Apache-2.0",
    "The Apache License, Version 2.0" to "Apache-2.0",
    "MIT" to "MIT",
)

// Their POM names no licence and takes it from a parent. This is what the parent says.
val inheritedLicences = mapOf(
    "org.slf4j:slf4j-api" to "MIT",
)

/** The name of the JVM artifact: a module of this build is published under its name with -jvm at the end. */
fun nameOf(component: ResolvedComponentResult) =
    component.moduleVersion!!.name + if (component.id is ProjectComponentIdentifier) "-jvm" else ""

fun purl(component: ResolvedComponentResult) =
    "pkg:maven/${component.moduleVersion!!.group}/${nameOf(component)}@${component.moduleVersion!!.version}"

/** Every component the edges from [root] lead to, [root] first, with the components each needs. Constraints bring nothing. */
fun graph(root: ResolvedComponentResult): Map<ResolvedComponentResult, List<ResolvedComponentResult>> {
    val found = linkedMapOf<ResolvedComponentResult, List<ResolvedComponentResult>>()
    val open = ArrayDeque(listOf(root))
    while (open.isNotEmpty()) {
        val component = open.removeFirst()
        if (component in found) continue
        val needs = component.dependencies.filterNot { it.isConstraint }.map {
            (it as? ResolvedDependencyResult ?: throw GradleException("$it is not resolved")).selected
        }.distinct().filter { it != component }
        found[component] = needs
        open += needs
    }
    return found
}

/** The names of the licences in the POM of each of [components] that come from outside. */
fun Project.licences(components: Collection<ResolvedComponentResult>): Map<ComponentIdentifier, List<String>> {
    val external = components.map { it.id }.filterIsInstance<ModuleComponentIdentifier>()
    val answer = dependencies.createArtifactResolutionQuery().forComponents(external)
        .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java).execute()
    return answer.resolvedComponents.associate { component ->
        val pom = component.getArtifacts(MavenPomArtifact::class.java).filterIsInstance<ResolvedArtifactResult>().single().file
        val names = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom).getElementsByTagName("license")
        val own = (0 until names.length).map { index ->
            val children = names.item(index).childNodes
            (0 until children.length).map { children.item(it) }.first { it.nodeName == "name" }.textContent.trim()
        }
        val module = (component.id as ModuleComponentIdentifier).moduleIdentifier.toString()
        component.id to own.ifEmpty { listOfNotNull(inheritedLicences[module]) }
    }
}

/** What is on [classpath] and comes from no repository and no module, `files("x.jar")` for example. */
fun filesOf(classpath: Configuration): FileCollection = classpath.incoming.artifactView {
    componentFilter { it !is ModuleComponentIdentifier && it !is ProjectComponentIdentifier }
}.files

fun refuseFiles(files: FileCollection) {
    if (files.isEmpty) return
    val names = files.files.map { it.name }
    throw GradleException("Added as a file, so it can be in no list, has no known licence and reaches no user: $names")
}

subprojects {
    if (!name.startsWith("${rootProject.name}-")) return@subprojects
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        val runtime = provider { configurations.getByName("jvmRuntimeClasspath") }
        val looseFiles = files(runtime.map { filesOf(it) })

        val writeSbom = tasks.register("writeSbom") {
            group = "publishing"
            description = "Writes what the JVM artifact of this module brings, as CycloneDX."
            val sbom = layout.buildDirectory.file("sbom/${project.name}.cdx.json")
            // The jars of the other modules are not made for this: they are named, without a checksum.
            val jars = runtime.map { classpath ->
                classpath.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.artifacts
            }
            inputs.files(jars.map { it.artifactFiles }).withNormalizer(ClasspathNormalizer::class.java)
            inputs.property("components", runtime.map { classpath -> graph(classpath.incoming.resolutionResult.root).keys.map { "$it" } })
            inputs.file(rootProject.file("gradle/shipped-dependencies.gradle.kts")).withPathSensitivity(PathSensitivity.NONE)
            inputs.files(looseFiles).withPathSensitivity(PathSensitivity.NAME_ONLY)
            outputs.file(sbom)
            doLast {
                refuseFiles(looseFiles)
                val graph = graph(runtime.get().incoming.resolutionResult.root)
                val licences = project.licences(graph.keys)
                val files = jars.get().artifacts.associate { it.id.componentIdentifier to it.file }

                fun entry(component: ResolvedComponentResult): Map<String, Any> {
                    val id = component.id
                    return buildMap {
                        put("type", "library")
                        put("bom-ref", purl(component))
                        put("group", component.moduleVersion!!.group)
                        put("name", nameOf(component))
                        put("version", component.moduleVersion!!.version)
                        files[id]?.let { file ->
                            val sum = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
                            put("hashes", listOf(mapOf("alg" to "SHA-256", "content" to sum)))
                        }
                        val licence = if (id is ProjectComponentIdentifier) {
                            listOf(mapOf("id" to "Apache-2.0"))
                        } else {
                            licences.getValue(id).map { name -> mapOf(allowedLicences[name]?.let { "id" to it } ?: ("name" to name)) }
                        }
                        put("licenses", licence.map { mapOf("license" to it) })
                        put("purl", purl(component))
                    }
                }
                val sorted = graph.keys.drop(1).sortedBy { purl(it) }
                val document = mapOf(
                    "bomFormat" to "CycloneDX",
                    "specVersion" to "1.6",
                    "version" to 1,
                    "metadata" to mapOf("component" to entry(graph.keys.first())),
                    "components" to sorted.map { entry(it) },
                    "dependencies" to graph.map { (component, needs) ->
                        mapOf("ref" to purl(component), "dependsOn" to needs.map { purl(it) }.sorted())
                    }.sortedBy { it["ref"].toString() },
                )
                sbom.get().asFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(document)) + "\n")
            }
        }

        val checkLicenses = tasks.register("checkLicenses") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Checks that what this module brings has a licence of the allow list."
            val report = layout.buildDirectory.file("reports/licences.txt")
            inputs.property("components", runtime.map { classpath -> graph(classpath.incoming.resolutionResult.root).keys.map { "$it" } })
            inputs.property("allowed", allowedLicences.keys.sorted() + inheritedLicences.map { "$it" })
            inputs.files(looseFiles).withPathSensitivity(PathSensitivity.NAME_ONLY)
            outputs.file(report)
            doLast {
                refuseFiles(looseFiles)
                val found = project.licences(graph(runtime.get().incoming.resolutionResult.root).keys)
                val refused = found.filterValues { names -> names.isEmpty() || names.any { it !in allowedLicences } }
                if (refused.isNotEmpty()) {
                    throw GradleException(
                        refused.entries.joinToString("\n", "A licence is not in the list of gradle/shipped-dependencies.gradle.kts:\n") {
                            "  ${it.key}: ${it.value.ifEmpty { listOf("the POM names none") }.joinToString()}"
                        },
                    )
                }
                report.get().asFile.writeText(found.entries.map { "${it.key}: ${it.value.joinToString()}\n" }.sorted().joinToString(""))
            }
        }

        val checkUnusedDependencies = tasks.register("checkUnusedDependencies") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Checks that the code of this module uses every library and module it declares."
            val report = layout.buildDirectory.file("reports/unused-dependencies.txt")
            val jar = tasks.named("jvmJar")
            val classpath = runtime.map { it.incoming.artifacts }
            inputs.files(jar).withNormalizer(ClasspathNormalizer::class.java)
            inputs.files(classpath.map { it.artifactFiles }).withNormalizer(ClasspathNormalizer::class.java)
            outputs.file(report)
            doLast {
                val root = runtime.get().incoming.resolutionResult.root
                val graph = graph(root)
                val files = classpath.get().artifacts.groupBy({ it.id.componentIdentifier }, { it.file })
                // jdeps of the JDK that runs Gradle: the jars that classes of this module name directly.
                val out = StringWriter()
                val arguments =
                    listOf("--multi-release", "17", "-s", "-cp", classpath.get().artifactFiles.asPath) +
                        jar.get().outputs.files.map { it.path }
                val code = ToolProvider.findFirst("jdeps").orElseThrow().run(PrintWriter(out), PrintWriter(out), *arguments.toTypedArray())
                if (code != 0) throw GradleException("jdeps: $out")
                val used = out.toString().lines().map { it.substringAfter(" -> ", "").trim() }.toSet()
                // A multiplatform library has no jar of its own; what it leads to for the JVM has.
                val unused = graph.getValue(root).filter { it.moduleVersion!!.group != "org.jetbrains.kotlin" }.filter { declared ->
                    val jars = files[declared.id] ?: graph.getValue(declared).flatMap { files[it.id].orEmpty() }
                    jars.none { it.path in used }
                }
                if (unused.isNotEmpty()) {
                    throw GradleException(
                        "Declared and not used by ${project.name}: ${unused.joinToString {
                            "${it.id}"
                        }}",
                    )
                }
                report.get().asFile.writeText(out.toString())
            }
        }

        tasks.named("check") { dependsOn(writeSbom, checkLicenses, checkUnusedDependencies) }
    }
}
