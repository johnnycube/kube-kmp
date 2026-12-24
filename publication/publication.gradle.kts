import groovy.json.JsonSlurper
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

// What goes to Maven Central. The root build applies this only with -Pkubekmp.publication, and only then has the Gradle plugin
// com.vanniktech.maven.publish on its classpath (docs/decisions/0009-maven-central-by-plugin.md), so an ordinary build has no
// task that publishes. With the property the modules have no
// iOS target (see build.gradle.kts and docs/decisions/0005-jvm-artifacts-only.md), and so neither the publications nor their
// Gradle metadata name one: what is left of each module is
//
//   kube-kmp-client        Gradle metadata that leads to the JVM artifact; what a build names
//   kube-kmp-client-jvm    the JVM artifact; a Maven build, which does not read the metadata, names this one
//
// iOS can come later beside them without a change for anybody.
//
//   publishToMavenCentral                       uploads a deployment to the Central Portal; somebody presses Publish there
//   publishAllPublicationsToRehearsalRepository the same files into build/publication/repository; uploads nothing
//   checkPublication                            checks what the rehearsal made, see below
//
// Every publication is signed, with the key in the Gradle properties signingInMemoryKey and signingInMemoryKeyPassword. With
// -Pkubekmp.next the rehearsal is made once more, as the next minor version, into build/publication/next: publication/consumer
// asks for one artifact at that version and checks that it raises the others.

val descriptions = mapOf(
    "kube-kmp-core" to "The object model of kube-kmp: dynamic Kubernetes objects, validated resource paths, statuses and failures.",
    "kube-kmp-transport" to "The HTTP transport of kube-kmp: credentials, TLS trust, timeouts, retries, limits and the engines.",
    "kube-kmp-client" to "A Kubernetes client in pure Kotlin: discovery, reads, watches, informers, logs and the Service proxy read.",
    "kube-kmp-stream" to "The exec and port-forward sessions of kube-kmp over WebSocket.",
    "kube-kmp-writes" to "The write API of kube-kmp-client: create, update, patch, apply, delete, exec and port-forward, each asked first.",
    "kube-kmp-auth" to "The OIDC login logic of kube-kmp: sessions, PKCE and ID token checks, without I/O.",
    "kube-kmp-auth-ktor" to "OIDC over HTTP for kube-kmp: discovery, code exchange, refresh, revocation and the redirect receivers.",
    "kube-kmp-config" to "Reads a kubeconfig, for the Kubernetes client kube-kmp-client.",
    "kube-kmp-yaml" to "Safe YAML for Kubernetes: decodes to a JSON tree with limits and kubectl's rules, and writes YAML.",
    "kube-kmp-crypto" to "SHA-256, secure random bytes and SPKI pins for kube-kmp.",
    "kube-kmp-testing" to "A fake of the Kubernetes client kube-kmp-client, for tests.",
)
val repository = "github.com/johnnycube/kube-kmp"
val ownGroup = "io.github.johnnycube"

if (!providers.gradleProperty("signingInMemoryKey").isPresent) {
    throw GradleException(
        "A publication is signed: set the Gradle property signingInMemoryKey, see \"The publication\" in CONTRIBUTING.md",
    )
}

val released = version.toString()
val next = Regex("""(\d+)\.(\d+)\..*""").matchEntire(released)!!.destructured.let { (major, minor) -> "$major.${minor.toInt() + 1}.0" }
// -Pkubekmp.next and -Pkubekmp.next=true set it, =false or no property leave it out, as -Pkubekmp.publication in build.gradle.kts.
val asNext = when (val value = providers.gradleProperty("kubekmp.next").orNull) {
    null, "false" -> false
    "", "true" -> true
    else -> throw GradleException("kubekmp.next is \"$value\": give it no value, true or false")
}
if (asNext) allprojects { version = next }
val rehearsal = layout.buildDirectory.dir(if (asNext) "publication/next" else "publication/repository")

// The rehearsal starts empty, so that checkPublication sees what this run made and nothing older.
val cleanRehearsal = tasks.register<Delete>("cleanRehearsal") { delete(rehearsal) }

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        // The base plugin does nothing until it is told to. This script compiles against Gradle's API alone and cannot name the
        // plugin's classes, so it reaches them through the class loader of its extension: what the root build's would say as
        //   mavenPublishing {
        //       configure(KotlinMultiplatform(javadocJar = JavadocJar.None(), sourcesJar = SourcesJar.Sources()))
        //       publishToMavenCentral(automaticRelease = false)
        //       signAllPublications()
        //   }
        // The documentation jar is this script's: one with a pointer to the guide, not an empty one. The deployment waits,
        // validated, in the portal until the maintainer presses Publish: that cannot be undone.
        apply(plugin = "com.vanniktech.maven.publish.base")
        val mavenPublishing = extensions.getByName("mavenPublishing")
        val plugin = mavenPublishing.javaClass.classLoader
        fun type(name: String): Class<*> = plugin.loadClass("com.vanniktech.maven.publish.$name")
        val javadocJar = type("JavadocJar\$None").getConstructor().newInstance()
        val sourcesJar = type("SourcesJar\$Sources").getConstructor().newInstance()
        val constructor = type("KotlinMultiplatform").getConstructor(type("JavadocJar"), type("SourcesJar"))
        val platform = constructor.newInstance(javadocJar, sourcesJar)
        mavenPublishing.withGroovyBuilder {
            "configure"(platform)
            "publishToMavenCentral"(false)
            "signAllPublications"()
        }

        // The sources jars are of this type, the parent of the one a build script calls Jar.
        tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach {
            val texts = listOf(rootProject.file("LICENSE"), rootProject.file("NOTICE"))
            // A file that is not there would only be left out.
            texts.forEach { if (!it.isFile) throw GradleException("$it is missing: every jar has to have it") }
            into("META-INF") {
                from(texts)
                filesMatching("**/NOTICE") { filter { it.replace("tag of the version", "tag v$version") } }
            }
        }

        // Whichever artifact a build asks for at a higher version raises the others: KubeWriter is in one and implemented in
        // another, and a mix would lack the members a later version adds. A constraint is no dependency: kube-kmp-yaml still
        // brings what it needs alone.
        dependencies.constraints {
            (descriptions.keys - project.name).forEach { add("commonMainApi", project(":$it")) }
        }

        val publishing = extensions.getByType<PublishingExtension>()
        publishing.repositories.maven {
            name = "rehearsal"
            url = uri(rehearsal.get().asFile)
        }
        tasks.withType<PublishToMavenRepository>().configureEach {
            if (name.endsWith("ToRehearsalRepository")) dependsOn(cleanRehearsal)
        }
        publishing.publications.withType<MavenPublication>().configureEach {
            val publication = this
            // Central asks for a documentation jar beside every jar. The KDoc is in the sources; a jar of its own for each
            // publication, because each is signed.
            val documentation = tasks.register<Jar>("${publication.name}DocumentationJar") {
                archiveAppendix = publication.name.lowercase()
                archiveClassifier = "javadoc"
                val text = "The documentation of ${project.name} is the KDoc in its sources jar, and the guide is\n" +
                    "https://$repository/blob/v$version/README.md\n"
                from(resources.text.fromString(text)) { rename { "README.md" } }
            }
            artifact(documentation)
            // What the JVM artifact brings along, see gradle/shipped-dependencies.gradle.kts. The other one has no code.
            if (publication.name == "jvm") {
                artifact(tasks.named("writeSbom")) {
                    classifier = "cyclonedx"
                    extension = "json"
                }
            }
            pom {
                name = project.name
                description = descriptions.getValue(project.name)
                url = "https://$repository"
                licenses {
                    license {
                        name = "Apache-2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                    }
                }
                developers {
                    developer {
                        id = "johnnycube"
                        name = "Johannes Küber"
                        url = "https://github.com/johnnycube"
                    }
                }
                scm {
                    connection = "scm:git:https://$repository.git"
                    developerConnection = "scm:git:ssh://git@$repository.git"
                    url = "https://$repository"
                }
            }
        }
    }
}

/**
 * What the rehearsal published, checked as Central and a user see it. Central itself checks the POM fields, the signatures and
 * the checksums once more when it validates the deployment; the rest is our own rule:
 *
 * - exactly the files of [expectedFiles], each with its signature and its four checksums;
 * - no file, POM, Gradle metadata or jar names an iOS target (decision 0005);
 * - the POM has what Central requires, the licence, and [NEVER_EXPORTED] only in the runtime scope: with kube-kmp-writes in
 *   compile scope a module that does not declare it could write, and OkHttp, which no public signature names, would be on the
 *   class path of every user for the whole of 1.x;
 * - each library variant of the Gradle metadata has every other artifact of this version as a constraint, and its API does
 *   not name [NEVER_EXPORTED];
 * - the SBOM beside each JVM artifact is its own, and names a licence for everything;
 * - the jars have the licences, a NOTICE that names the tag, and the JVM ones their classes and sources.
 */
abstract class CheckPublication : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val repository: DirectoryProperty

    @get:Input
    abstract val version: Property<String>

    /** Checks a copy of the repository with faults planted in it, and fails unless each is found. */
    @get:Input
    abstract val plantFaults: Property<Boolean>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val version = version.get()
        if (plantFaults.get()) return findsFaults(version)
        val problems = problems(repository.get().asFile, version)
        if (problems.isNotEmpty()) {
            throw GradleException("The publication is not what it should be:\n" + problems.joinToString("\n") { "  $it" })
        }
        report.get().asFile.writeText("${expectedFiles(version).size} files with their signatures and checksums.\n")
    }

    @Suppress("UNCHECKED_CAST")
    private fun findsFaults(version: String) {
        val root = temporaryDir.resolve("repository")
        root.deleteRecursively()
        repository.get().asFile.copyRecursively(root)
        val path = { artifact: String, end: String -> root.resolve("${GROUP.replace('.', '/')}/$artifact/$version/$artifact-$version$end") }
        // The writes in compile scope, and a snapshot.
        path("kube-kmp-client-jvm", ".pom").let { pom ->
            val writes = Regex("""(<artifactId>kube-kmp-writes-jvm</artifactId>\s*<version>[^<]*</version>\s*<scope>)runtime<""")
            pom.writeText(
                writes.replace(pom.readText(), "$1compile<").replace("<version>$version</version>", "<version>2.0.0-SNAPSHOT</version>"),
            )
        }
        // OkHttp in compile scope.
        path("kube-kmp-transport-jvm", ".pom").let { pom ->
            val okhttp = Regex("""(<artifactId>okhttp(?:-jvm)?</artifactId>\s*<version>[^<]*</version>\s*<scope>)runtime<""")
            pom.writeText(okhttp.replace(pom.readText(), "$1compile<"))
        }
        // A constraint less.
        path("kube-kmp-config-jvm", ".module").let { module ->
            val json = JsonSlurper().parseText(module.readText()) as Map<String, Any>
            (json["variants"] as List<MutableMap<String, Any>>).forEach { variant ->
                (variant["dependencyConstraints"] as MutableList<Map<String, Any>>?)?.removeIf { it["module"] == "kube-kmp-client" }
            }
            module.writeText(groovy.json.JsonOutput.toJson(json))
        }
        // iOS named, and a signature gone.
        path("kube-kmp-testing", ".pom").let { it.writeText(it.readText().replace("</description>", " for iosArm64</description>")) }
        path("kube-kmp-writes", ".jar.asc").delete()

        val found = problems(root, version)
        val wanted = listOf(
            "kube-kmp-client-jvm-$version.pom: the dependency on kube-kmp-writes-jvm has the scope 'compile', not 'runtime'",
            "kube-kmp-client-jvm-$version.pom: the dependency on kube-kmp-core-jvm has the version '2.0.0-SNAPSHOT'",
            "kube-kmp-transport-jvm-$version.pom: the dependency on okhttp",
            "kube-kmp-config-jvm-$version.module: the variant jvmApiElements-published has the constraints",
            "kube-kmp-testing-$version.pom: names an iOS target",
            "kube-kmp-writes-$version.jar.asc: missing",
        )
        val missed = wanted.filter { fault -> found.none { fault in it } }
        if (missed.isNotEmpty()) {
            throw GradleException("checkPublication misses planted faults:\n" + missed.joinToString("\n") { "  $it" })
        }
        report.get().asFile.writeText("${wanted.size} planted faults found.\n")
    }

    private fun problems(root: File, version: String): List<String> {
        val found = root.walk().filter { it.isFile && !it.name.startsWith("maven-metadata.xml") && it.extension !in CHECKSUMS }
            .map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        val expected = expectedFiles(version)
        val wanted = expected.flatMap { listOf(it, "$it.asc") }.toSet()
        val problems = ((wanted - found).sorted().map { "$it: missing" } + (found - wanted).sorted().map { "$it: not ours" })
            .toMutableList()
        for (name in expected.filter { it in found }) {
            val file = root.resolve(name)
            val artifact = file.parentFile.parentFile.name
            val here = CHECKSUMS.filter { checksum ->
                val beside = file.resolveSibling("${file.name}.$checksum")
                !beside.isFile || beside.readText().trim() != digest(file, checksum)
            }.map { "the $it is missing or wrong" }.toMutableList()
            if (file.extension == "jar") {
                here += jarProblems(file, artifact, version)
            } else {
                val text = file.readText()
                if (IOS.containsMatchIn(text)) here += "names an iOS target"
                here += when {
                    name.endsWith(".pom") -> pomProblems(text, artifact, version)
                    name.endsWith(".module") -> moduleProblems(text, artifact, version)
                    name.endsWith(SBOM) -> sbomProblems(text, artifact, version)
                    else -> emptyList()
                }
            }
            problems += here.map { "$name: $it" }
        }
        return problems
    }

    private fun expectedFiles(version: String): List<String> = MODULES.flatMap { module ->
        listOf(
            module to listOf(".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom", "-kotlin-tooling-metadata.json"),
            "$module-jvm" to listOf(".jar", "-sources.jar", "-javadoc.jar", ".module", ".pom", SBOM),
        ).flatMap { (artifact, ends) -> ends.map { "${GROUP.replace('.', '/')}/$artifact/$version/$artifact-$version$it" } }
    }

    private fun digest(file: File, checksum: String): String {
        val algorithm = mapOf("md5" to "MD5", "sha1" to "SHA-1", "sha256" to "SHA-256", "sha512" to "SHA-512").getValue(checksum)
        return java.security.MessageDigest.getInstance(algorithm).digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }

    private fun pomProblems(text: String, artifact: String, version: String): List<String> {
        val pom = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(text.byteInputStream()).documentElement
        fun children(parent: org.w3c.dom.Element, tag: String) =
            (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<org.w3c.dom.Element>()
                .filter { it.tagName == tag }
        fun value(path: String): String = path.split("/").fold(listOf(pom)) { elements, tag -> elements.flatMap { children(it, tag) } }
            .firstOrNull()?.textContent?.trim().orEmpty()
        val problems = mutableListOf<String>()
        for ((path, wanted) in listOf("groupId" to GROUP, "artifactId" to artifact, "version" to version)) {
            if (value(path) != wanted) problems += "<$path> is '${value(path)}', not '$wanted'"
        }
        val required = listOf(
            "name", "description", "url", "licenses/license/name", "licenses/license/url", "developers/developer/name",
            "scm/connection", "scm/developerConnection", "scm/url",
        )
        problems += required.filter { value(it).isEmpty() }.map { "<$it> is missing" }
        val licences = children(pom, "licenses").flatMap { children(it, "license") }.map { l -> children(l, "name").single().textContent }
        val wanted = listOf("Apache-2.0")
        if (licences != wanted) problems += "the licences are $licences, not $wanted"
        // Not those of dependencyManagement, the constraints: they bring nothing.
        for (dependency in children(pom, "dependencies").flatMap { children(it, "dependency") }) {
            val (name, asked, scope) =
                listOf("artifactId", "version", "scope").map { tag -> children(dependency, tag).singleOrNull()?.textContent.orEmpty() }
            if (asked.isBlank() || "SNAPSHOT" in asked) problems += "the dependency on $name has the version '$asked'"
            if (name.removeSuffix("-jvm") in NEVER_EXPORTED && scope != "runtime") {
                problems += "the dependency on $name has the scope '$scope', not 'runtime'"
            }
        }
        return problems
    }

    @Suppress("UNCHECKED_CAST")
    private fun moduleProblems(text: String, artifact: String, version: String): List<String> {
        val others = (MODULES - artifact.removeSuffix("-jvm")).associateWith { version }
        val problems = mutableListOf<String>()
        for (variant in (JsonSlurper().parseText(text) as Map<String, Any>)["variants"] as List<Map<String, Any>>) {
            val name = variant["name"]
            val attributes = variant["attributes"] as Map<String, Any>
            fun entries(key: String) = variant[key] as List<Map<String, Any>>? ?: emptyList()
            // A variant that is in another artifact has its constraints there, and documentation has none.
            if ("available-at" !in variant && attributes["org.gradle.category"] == "library") {
                val constraints = entries("dependencyConstraints").filter { it["group"] == GROUP }
                    .associate { it["module"] as String to (it["version"] as Map<String, Any>)["requires"] }
                if (constraints != others) problems += "the variant $name has the constraints $constraints, not $others"
            }
            val platform = attributes["org.jetbrains.kotlin.platform.type"]
            if (platform !in listOf("jvm", "common")) problems += "the variant $name is for $platform"
            if (attributes["org.gradle.usage"] == "java-api") {
                val exported = entries("dependencies").map { it["module"].toString().removeSuffix("-jvm") }
                problems += exported.filter { it in NEVER_EXPORTED }.map { "the variant $name exports $it" }
            }
        }
        return problems
    }

    @Suppress("UNCHECKED_CAST")
    private fun sbomProblems(text: String, artifact: String, version: String): List<String> {
        val sbom = JsonSlurper().parseText(text) as Map<String, Any>
        val own = ((sbom["metadata"] as Map<String, Any>)["component"] as Map<String, Any>)["purl"]
        val wanted = "pkg:maven/$GROUP/$artifact@$version"
        val components = sbom["components"] as List<Map<String, Any>>
        return listOfNotNull(
            "is the list of $own, not $wanted".takeIf { own != wanted },
            "lists nothing, not even the standard library".takeIf { components.isEmpty() },
        ) + components.filter { "SNAPSHOT" in it["version"].toString() || (it["licenses"] as List<*>).isEmpty() }
            .map { "${it["purl"]} is a snapshot or has no licence" }
    }

    private fun jarProblems(file: File, artifact: String, version: String): List<String> = ZipFile(file).use { jar ->
        val entries = jar.entries().toList().associateBy { it.name }
        fun read(name: String) = jar.getInputStream(entries.getValue(name)).readBytes().decodeToString()
        val problems = entries.keys.filter { IOS.containsMatchIn(it) }.map { "has $it" }.toMutableList()
        val texts = listOf("META-INF/LICENSE", "META-INF/NOTICE")
        problems += texts.filter { it !in entries || read(it).isBlank() }.map { "has no $it, or an empty one" }
        if ("META-INF/NOTICE" in entries && "tag v$version." !in read("META-INF/NOTICE")) {
            problems += "META-INF/NOTICE does not name the tag v$version"
        }
        // The artifact without -jvm has the metadata alone.
        val content = mapOf("$artifact-$version.jar" to ".class", "$artifact-$version-sources.jar" to ".kt")[file.name]
        if (artifact.endsWith("-jvm") && content != null && entries.keys.none { it.endsWith(content) }) problems += "has no $content file"
        problems += entries.keys.filter { it.endsWith(".json") && IOS.containsMatchIn(read(it)) }.map { "$it names an iOS target" }
        problems
    }

    private companion object {
        const val GROUP = "io.github.johnnycube"
        val MODULES = listOf(
            "kube-kmp-core",
            "kube-kmp-transport",
            "kube-kmp-client",
            "kube-kmp-stream",
            "kube-kmp-writes",
            "kube-kmp-auth",
            "kube-kmp-auth-ktor",
            "kube-kmp-config",
            "kube-kmp-yaml",
            "kube-kmp-crypto",
            "kube-kmp-testing",
        )
        val NEVER_EXPORTED = listOf("kube-kmp-writes", "okhttp", "ktor-client-okhttp")
        val CHECKSUMS = listOf("md5", "sha1", "sha256", "sha512")
        val IOS = Regex("""ios_?(?:x64|arm64|simulator|main)|\bios\b""", RegexOption.IGNORE_CASE)
        const val SBOM = "-cyclonedx.json"
    }
}

val published = subprojects.filter { it.name in descriptions }

// A check that finds nothing is no check: checkPublication first plants faults in a copy and fails unless it finds each.
val checkPublicationFindsFaults = tasks.register<CheckPublication>("checkPublicationFindsFaults") {
    description = "Checks that checkPublication finds faults planted in a copy of the rehearsal."
    repository.set(rehearsal)
    version.set(project.version.toString())
    plantFaults.set(true)
    report.set(layout.buildDirectory.file("reports/publication/faults.txt"))
    dependsOn(published.map { "${it.path}:publishAllPublicationsToRehearsalRepository" })
}

tasks.register<CheckPublication>("checkPublication") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks what publishAllPublicationsToRehearsalRepository made."
    repository.set(rehearsal)
    version.set(project.version.toString())
    plantFaults.set(false)
    report.set(layout.buildDirectory.file("reports/publication/check.txt"))
    dependsOn(checkPublicationFindsFaults)
}

// publication/consumer, a build outside this one, as a user's build sees the artifacts: with OlderKotlinUse.kt of consumer-check,
// which uses every module, the version catalog, the sums of the dependencies with a trust in our own group, which it takes from
// the rehearsal, and the two versions.
tasks.register<Sync>("rehearsalConsumer") {
    description = "Writes the build of publication/consumer to build/publication/consumer."
    into(layout.buildDirectory.dir("publication/consumer"))
    from("publication/consumer") { exclude("build", ".gradle", ".kotlin") }
    from("consumer-check/src/test/kotlin/io/github/johnnycube/kubekmp/consumer/OlderKotlinUse.kt") { into("src") }
    from("gradle/libs.versions.toml") { into("gradle") }
    from("gradle/verification-metadata.xml") {
        into("gradle")
        val trust = "<trusted-artifacts>\n         <trust group=\"$ownGroup\"/>"
        filter { it.replace("<trusted-artifacts>", trust) }
    }
    from(resources.text.fromString("kubekmp.version=$released\nkubekmp.next=$next\n")) { rename { "gradle.properties" } }
}
