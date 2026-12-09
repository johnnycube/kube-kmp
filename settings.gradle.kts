pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "kube-kmp"

include(
    ":kube-kmp-core",
    ":kube-kmp-transport",
    ":kube-kmp-client",
    ":kube-kmp-stream",
    ":kube-kmp-writes",
    ":kube-kmp-auth",
    ":kube-kmp-auth-ktor",
    ":kube-kmp-config",
    ":kube-kmp-testing",
    ":kube-kmp-crypto",
    ":kube-kmp-yaml",
    // Not published: a consumer of the client, whose test compiles code that writes and must fail.
    ":consumer-check",
)
