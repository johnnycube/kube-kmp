package io.github.johnnycube.kubekmp.core

/** The part of a request path that failed validation. New parts may be added; keep an `else` branch. */
public enum class PathComponent {
    /** API group. */
    GROUP,

    /** API version. */
    VERSION,

    /** Plural resource name. */
    RESOURCE,

    /** Namespace. */
    NAMESPACE,

    /** Object name. */
    NAME,

    /** Subresource such as `status`, `scale` or `log`. */
    SUBRESOURCE,

    /** A segment of a raw path or of a server base path. */
    SEGMENT,
}

/**
 * Thrown before any I/O when a path segment is not acceptable. It is a programming or input error, never
 * retried. The rejected value is included escaped and shortened, so control characters cannot forge log lines.
 */
public class InvalidPathException(
    /** Which part of the path was rejected. */
    public val component: PathComponent,
    /** Why it was rejected. */
    public val reason: String,
    value: String,
) : IllegalArgumentException("Invalid ${component.name.lowercase()} ${escapeForMessage(value)}: $reason")

/**
 * Where a collection lives: cluster wide, all namespaces, or one namespace.
 *
 * There is deliberately no "null means all namespaces": an empty or missing namespace was the cause of
 * accidental cluster-wide calls. Every scope is explicit. New scopes may be added; keep an `else` branch.
 */
public sealed interface Scope {
    /** The collection of a cluster-scoped resource such as nodes. */
    public data object Cluster : Scope

    /** A namespaced resource across all namespaces. Valid for list and watch only. */
    public data object AllNamespaces : Scope

    /** A namespaced resource in one namespace. [name] is validated as a DNS-1123 label. */
    public class Namespace(public val name: String) : Scope {
        init {
            ResourcePaths.requireNamespace(name)
        }

        override fun equals(other: Any?): Boolean = other is Namespace && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "Namespace(name=$name)"
    }
}

/**
 * A resource with its scope as discovery reports it. Every segment is validated when the reference is
 * built, so a hostile discovery document or user input cannot produce `..`, `%2F` or an empty segment in
 * a request path.
 */
public class ResourceRef(
    /** Group, version and plural name. */
    public val resource: GroupVersionResource,
    /** True for namespaced resources, false for cluster-scoped ones. Comes from discovery. */
    public val namespaced: Boolean,
) {
    init {
        if (resource.group.isNotEmpty()) ResourcePaths.requireSegment(resource.group, PathComponent.GROUP)
        ResourcePaths.requireSegment(resource.version, PathComponent.VERSION)
        ResourcePaths.requireSegment(resource.resource, PathComponent.RESOURCE)
    }

    /** The API group, empty for the core group. The same as `resource.group`. */
    public val group: String get() = resource.group

    /** The API version, for example `v1`. The same as `resource.version`. */
    public val version: String get() = resource.version

    /** The plural name, for example `deployments`. The same as `resource.resource`. */
    public val plural: String get() = resource.resource

    /** The collection in one namespace. Throws [InvalidPathException] for cluster-scoped resources. */
    public fun inNamespace(namespace: String): CollectionRef = CollectionRef(this, Scope.Namespace(namespace))

    /** The collection across all namespaces. Throws [InvalidPathException] for cluster-scoped resources. */
    public fun allNamespaces(): CollectionRef = CollectionRef(this, Scope.AllNamespaces)

    /** The collection of a cluster-scoped resource. Throws [InvalidPathException] for namespaced resources. */
    public fun clusterWide(): CollectionRef = CollectionRef(this, Scope.Cluster)

    /**
     * One object. [namespace] must be given for namespaced resources and must be null for cluster-scoped
     * ones; anything else throws [InvalidPathException].
     */
    public fun obj(name: String, namespace: String? = null): ObjectRef = ObjectRef(this, namespace, name)

    /** The reference to the existing [obj], from its metadata. Throws [InvalidPathException] when it has no name. */
    public fun of(obj: KubeObject): ObjectRef =
        ObjectRef(this, if (namespaced) obj.namespace ?: "" else null, obj.name ?: "")

    override fun equals(other: Any?): Boolean = other is ResourceRef && other.resource == resource && other.namespaced == namespaced

    override fun hashCode(): Int {
        var result = resource.hashCode()
        result = 31 * result + namespaced.hashCode()
        return result
    }

    override fun toString(): String = "ResourceRef(resource=$resource, namespaced=$namespaced)"
}

/** A collection: a resource and a [Scope] that fits it. Built through [ResourceRef]. */
public class CollectionRef(
    /** The resource. */
    public val resource: ResourceRef,
    /** Where the collection lives. */
    public val scope: Scope,
) {
    init {
        val fits = if (resource.namespaced) scope != Scope.Cluster else scope == Scope.Cluster
        if (!fits) {
            val reason = if (resource.namespaced) {
                "a namespaced resource needs a namespace or AllNamespaces"
            } else {
                "a cluster-scoped resource has no namespace"
            }
            throw InvalidPathException(PathComponent.NAMESPACE, reason, scope.toString())
        }
    }

    /** The API group, empty for the core group. */
    public val group: String get() = resource.group

    /** The API version, for example `v1`. */
    public val version: String get() = resource.version

    /** The plural name, for example `deployments`. */
    public val plural: String get() = resource.plural

    /** The namespace, or null for [Scope.Cluster] and [Scope.AllNamespaces]. */
    public val namespace: String? get() = (scope as? Scope.Namespace)?.name

    /** One object of this collection. Throws [InvalidPathException] for [Scope.AllNamespaces]. */
    public fun obj(name: String): ObjectRef {
        if (scope == Scope.AllNamespaces) {
            throw InvalidPathException(PathComponent.NAMESPACE, "an object needs its namespace", "AllNamespaces")
        }
        return ObjectRef(resource, namespace, name)
    }

    override fun equals(other: Any?): Boolean = other is CollectionRef && other.resource == resource && other.scope == scope

    override fun hashCode(): Int {
        var result = resource.hashCode()
        result = 31 * result + scope.hashCode()
        return result
    }

    override fun toString(): String = "CollectionRef(resource=$resource, scope=$scope)"
}

/**
 * One object, optionally one of its subresources. Built with [ResourceRef.obj], [ResourceRef.of], [CollectionRef.obj] and
 * [subresource], which name what they take, so that a namespace and a name cannot be swapped unnoticed. Validated when built:
 * the namespace must fit the scope of the resource, and every segment must pass [ResourcePaths.requireSegment].
 *
 * A Namespace has the subresources `status` and `finalize` only. Any other is refused, because the API server reads
 * `/api/v1/namespaces/shop/pods` as all the pods of `shop`: a delete of that "subresource" would delete them.
 */
public class ObjectRef internal constructor(
    /** The resource. */
    public val resource: ResourceRef,
    /** Namespace for namespaced resources, null for cluster-scoped ones. */
    public val namespace: String?,
    /** Object name. */
    public val name: String,
    /** Subresource such as `status` or `scale`, or null for the object itself. */
    public val subresource: String? = null,
) {
    init {
        if (resource.namespaced) {
            if (namespace == null) {
                throw InvalidPathException(PathComponent.NAMESPACE, "a namespaced resource needs a namespace", "null")
            }
            ResourcePaths.requireNamespace(namespace)
        } else if (namespace != null) {
            throw InvalidPathException(PathComponent.NAMESPACE, "a cluster-scoped resource has no namespace", namespace)
        }
        ResourcePaths.requireSegment(name, PathComponent.NAME)
        if (subresource != null) {
            ResourcePaths.requireSegment(subresource, PathComponent.SUBRESOURCE)
            if (resource.group.isEmpty() && resource.plural == "namespaces" && subresource !in NAMESPACE_SUBRESOURCES) {
                throw InvalidPathException(PathComponent.SUBRESOURCE, "a namespace has no such subresource", subresource)
            }
        }
    }

    /** The API group, empty for the core group. */
    public val group: String get() = resource.group

    /** The API version, for example `v1`. */
    public val version: String get() = resource.version

    /** The plural name, for example `deployments`. */
    public val plural: String get() = resource.plural

    /** The same object addressed through [subresource]. */
    public fun subresource(subresource: String): ObjectRef = ObjectRef(resource, namespace, name, subresource)

    /** The collection the object belongs to. */
    public val collection: CollectionRef
        get() = CollectionRef(resource, namespace?.let { Scope.Namespace(it) } ?: Scope.Cluster)

    /** The key of the object inside its collection. */
    public val key: ObjectKey get() = ObjectKey(namespace, name)

    override fun equals(other: Any?): Boolean = other is ObjectRef &&
        other.resource == resource &&
        other.namespace == namespace &&
        other.name == name &&
        other.subresource == subresource

    override fun hashCode(): Int {
        var result = resource.hashCode()
        result = 31 * result + namespace.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + subresource.hashCode()
        return result
    }

    override fun toString(): String = "ObjectRef(resource=$resource, namespace=$namespace, name=$name, subresource=$subresource)"

    private companion object {
        val NAMESPACE_SUBRESOURCES = setOf("status", "finalize")
    }
}

/**
 * Builds request paths. Pure string work, so every engine and every test shares it.
 *
 * Segments are validated, not only encoded: empty values, `.`, `..`, anything containing `/` or `%`, and
 * control characters are rejected with [InvalidPathException]. Validation alone would suffice for safety;
 * encoding everything outside `[A-Za-z0-9-._~]` on top makes the result independent of how an HTTP stack
 * normalises paths.
 */
public object ResourcePaths {
    private val DNS_1123_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
    private const val DNS_1123_LABEL_MAX = 63

    /** `/api/v1` for the core group, `/apis/<group>/<version>` for all others. Validates both segments. */
    public fun groupVersionRoot(groupVersion: GroupVersion): String {
        requireSegment(groupVersion.version, PathComponent.VERSION)
        if (groupVersion.isCore) return "/api/${encodeSegment(groupVersion.version)}"
        requireSegment(groupVersion.group, PathComponent.GROUP)
        return "/apis/${encodeSegment(groupVersion.group)}/${encodeSegment(groupVersion.version)}"
    }

    /** Path of a collection: `/api/v1/pods`, `/api/v1/namespaces/shop/pods` or `/apis/apps/v1/deployments`. */
    public fun collection(ref: CollectionRef): String = buildString {
        append(groupVersionRoot(ref.resource.resource.groupVersion))
        ref.namespace?.let { append("/namespaces/").append(encodeSegment(it)) }
        append('/').append(encodeSegment(ref.resource.resource.resource))
    }

    /** Path of one object, or of its subresource when [ObjectRef.subresource] is set. */
    public fun item(ref: ObjectRef): String = buildString {
        append(collection(ref.collection))
        append('/').append(encodeSegment(ref.name))
        ref.subresource?.let { append('/').append(encodeSegment(it)) }
    }

    /**
     * Joins validated segments into an absolute path, for raw requests such as `/version` or
     * `/openapi/v3/apis/apps/v1`. Throws [InvalidPathException] for any segment that fails [requireSegment].
     */
    public fun raw(segments: List<String>): String {
        require(segments.isNotEmpty()) { "A raw path needs at least one segment" }
        return segments.joinToString(separator = "/", prefix = "/") { encodeSegment(requireSegment(it, PathComponent.SEGMENT)) }
    }

    /** Appends an encoded query string. Returns [path] unchanged when [query] is empty. */
    @InternalKubeKmpApi
    public fun withQuery(path: String, query: List<Pair<String, String>>): String {
        if (query.isEmpty()) return path
        return query.joinToString(separator = "&", prefix = "$path?") { (key, value) ->
            "${percentEncode(key)}=${percentEncode(value)}"
        }
    }

    /**
     * Returns [value] if it can be a path segment, else throws [InvalidPathException]. The rules follow the
     * API server's own path segment validation, plus a ban on control characters.
     */
    public fun requireSegment(value: String, component: PathComponent): String {
        val reason = segmentProblem(value)
        if (reason != null) throw InvalidPathException(component, reason, value)
        return value
    }

    /** True if [value] passes [requireSegment]. */
    public fun isValidSegment(value: String): Boolean = segmentProblem(value) == null

    /** Returns [value] if it is a valid namespace (a DNS-1123 label), else throws [InvalidPathException]. */
    public fun requireNamespace(value: String): String {
        requireSegment(value, PathComponent.NAMESPACE)
        if (value.length > DNS_1123_LABEL_MAX || !DNS_1123_LABEL.matches(value)) {
            throw InvalidPathException(PathComponent.NAMESPACE, "must be a DNS-1123 label", value)
        }
        return value
    }

    /** True if [value] passes [requireNamespace]. */
    public fun isValidNamespace(value: String): Boolean =
        isValidSegment(value) && value.length <= DNS_1123_LABEL_MAX && DNS_1123_LABEL.matches(value)

    private fun segmentProblem(value: String): String? = when {
        value.isEmpty() -> "must not be empty"
        value == "." || value == ".." -> "must not be a dot segment"
        '/' in value -> "must not contain '/'"
        '%' in value -> "must not contain '%'"
        value.any { it.isControlCharacter() } -> "must not contain control characters"
        else -> null
    }

    internal fun encodeSegment(value: String): String = percentEncode(value)

    private const val HEX = "0123456789ABCDEF"

    private fun percentEncode(value: String): String {
        val bytes = value.encodeToByteArray()
        val result = StringBuilder(bytes.size)
        for (byte in bytes) {
            val code = byte.toInt() and 0xFF
            if (isUnreserved(code)) {
                result.append(code.toChar())
            } else {
                result.append('%').append(HEX[code shr 4]).append(HEX[code and 0x0F])
            }
        }
        return result.toString()
    }

    private fun isUnreserved(code: Int): Boolean =
        code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code || code in '0'.code..'9'.code ||
            code == '-'.code || code == '.'.code || code == '_'.code || code == '~'.code
}

internal fun Char.isControlCharacter(): Boolean = code < 0x20 || code in 0x7F..0x9F || this == ' ' || this == ' '

private const val MESSAGE_VALUE_MAX = 80

internal fun escapeForMessage(value: String): String = buildString {
    append('"')
    for ((index, char) in value.withIndex()) {
        if (index >= MESSAGE_VALUE_MAX) {
            append("...")
            break
        }
        if (char.isControlCharacter() || char == '"' || char == '\\') {
            append("\\u").append(char.code.toString(16).padStart(4, '0'))
        } else {
            append(char)
        }
    }
    append('"')
}
