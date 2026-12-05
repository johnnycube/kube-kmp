package io.github.johnnycube.kubekmp.core

/** API group and version, for example `apps/v1`, or `v1` for the core group. */
public data class GroupVersion(
    /** API group. Empty for the legacy core group. */
    val group: String,
    /** Version, for example `v1` or `v1beta1`. */
    val version: String,
) {
    /** True for the legacy core group that is served under `/api`. */
    val isCore: Boolean get() = group.isEmpty()

    /** The value of the `apiVersion` field of an object in this group version. */
    val apiVersion: String get() = if (isCore) version else "$group/$version"

    override fun toString(): String = apiVersion

    public companion object {
        /** Parses an `apiVersion` value such as `v1` or `apps/v1`. Throws [IllegalArgumentException] if malformed. */
        public fun parse(apiVersion: String): GroupVersion =
            parseOrNull(apiVersion) ?: throw IllegalArgumentException("apiVersion is malformed: $apiVersion")

        /** Parses an `apiVersion` value such as `v1` or `apps/v1`, or returns null if it is malformed. */
        public fun parseOrNull(apiVersion: String): GroupVersion? {
            if (apiVersion.isBlank()) return null
            val slash = apiVersion.indexOf('/')
            if (slash < 0) return GroupVersion("", apiVersion)
            if (apiVersion.indexOf('/', slash + 1) >= 0) return null
            val group = apiVersion.substring(0, slash)
            val version = apiVersion.substring(slash + 1)
            if (group.isEmpty() || version.isEmpty()) return null
            return GroupVersion(group, version)
        }
    }
}

/** Identifies a kind, for example `apps/v1 Deployment`. */
public data class GroupVersionKind(
    /** API group. Empty for the core group. */
    val group: String,
    /** Version. */
    val version: String,
    /** Kind in CamelCase. */
    val kind: String,
) {
    /** Group and version without the kind. */
    val groupVersion: GroupVersion get() = GroupVersion(group, version)
}

/**
 * Identifies a REST resource, for example `apps/v1 deployments`.
 *
 * A plain value without validation, so it can serve as a map key for anything discovery reports. Requests
 * are built from a [ResourceRef], which validates every segment.
 */
public data class GroupVersionResource(
    /** API group. Empty for the core group. */
    val group: String,
    /** Version. */
    val version: String,
    /** Plural resource name, for example `deployments`. */
    val resource: String,
) {
    /** Group and version without the resource. */
    val groupVersion: GroupVersion get() = GroupVersion(group, version)

    override fun toString(): String = if (group.isEmpty()) "$version/$resource" else "$group/$version/$resource"
}
