package io.github.johnnycube.kubekmp.core

/** API group and version, for example `apps/v1`, or `v1` for the core group. */
public data class GroupVersion(val group: String, val version: String) {
    /** True for the legacy core group that is served under `/api`. */
    val isCore: Boolean get() = group.isEmpty()

    /** The value of the `apiVersion` field of an object in this group version. */
    val apiVersion: String get() = if (isCore) version else "$group/$version"

    public companion object {
        /** Parses an `apiVersion` value such as `v1` or `apps/v1`. */
        public fun parse(apiVersion: String): GroupVersion {
            require(apiVersion.isNotBlank()) { "apiVersion must not be blank" }
            val slash = apiVersion.indexOf('/')
            if (slash < 0) return GroupVersion("", apiVersion)
            require(apiVersion.indexOf('/', slash + 1) < 0) { "apiVersion has more than one slash: $apiVersion" }
            val group = apiVersion.substring(0, slash)
            val version = apiVersion.substring(slash + 1)
            require(group.isNotEmpty() && version.isNotEmpty()) { "apiVersion is malformed: $apiVersion" }
            return GroupVersion(group, version)
        }
    }
}

/** Identifies a kind, for example `apps/v1 Deployment`. */
public data class GroupVersionKind(val group: String, val version: String, val kind: String) {
    val groupVersion: GroupVersion get() = GroupVersion(group, version)
}

/** Identifies a REST resource, for example `apps/v1 deployments`. */
public data class GroupVersionResource(val group: String, val version: String, val resource: String) {
    val groupVersion: GroupVersion get() = GroupVersion(group, version)
}
