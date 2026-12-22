// A project outside the build that takes kube-kmp from the rehearsal of the publication, as a user takes it from Maven Central.
// The task rehearsalConsumer of publication/publication.gradle.kts copies it to build/publication/consumer, with OlderKotlinUse.kt,
// the version catalog, the sums of the dependencies and the versions beside it; then `./gradlew -p build/publication/consumer
// check` runs there. See "The upload to Maven Central" in CONTRIBUTING.md.
pluginManagement {
    val kotlin = Regex("""(?m)^kotlin = "(.+)"$""").find(file("gradle/libs.versions.toml").readText())!!.groupValues[1]
    repositories { mavenCentral() }
    // By the module, not by its marker, which has no sum: the main build applies the plugin another way.
    resolutionStrategy {
        eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlin") }
    }
}

rootProject.name = "kube-kmp-consumer"

// Reads Gradle's metadata; reads the POMs alone, as Maven does.
include(":gradle", ":maven")
rootProject.children.forEach { it.projectDir.mkdirs() }
