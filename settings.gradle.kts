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
    ":kube-kmp-client",
    ":kube-kmp-stream",
    ":kube-kmp-auth",
    ":kube-kmp-config",
    ":kube-kmp-crypto",
    ":kube-kmp-yaml",
)
