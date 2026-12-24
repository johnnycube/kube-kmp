package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmName

/** A reference from an object to its owner, as found in `metadata.ownerReferences`. */
public class OwnerReference(
    /** `apiVersion` of the owner, for example `apps/v1`. */
    public val apiVersion: String,
    /** Kind of the owner, for example `ReplicaSet`. */
    public val kind: String,
    /** Name of the owner. Owners are always in the same namespace as the object, or cluster scoped. */
    public val name: String,
    /** UID of the owner. Empty when the server sent none. */
    public val uid: String,
    /** True for the one owner that manages this object. */
    public val controller: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is OwnerReference &&
        other.apiVersion == apiVersion &&
        other.kind == kind &&
        other.name == name &&
        other.uid == uid &&
        other.controller == controller

    override fun hashCode(): Int {
        var result = apiVersion.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + uid.hashCode()
        result = 31 * result + controller.hashCode()
        return result
    }

    override fun toString(): String = "OwnerReference(apiVersion=$apiVersion, kind=$kind, name=$name, uid=$uid, controller=$controller)"
}

/** One entry of `status.conditions`. Every field except [type] and [status] is optional. */
public class Condition(
    /** Condition type, for example `Ready`. */
    public val type: String,
    /** `True`, `False` or `Unknown`. Kept as text because CRDs do not always follow the convention. */
    public val status: String,
    /** Machine-readable reason in CamelCase. */
    public val reason: String? = null,
    /** Human-readable message. Untrusted text from the cluster. */
    public val message: String? = null,
    /** RFC 3339 time of the last status change. */
    public val lastTransitionTime: String? = null,
    /** The `metadata.generation` the condition was computed for. */
    public val observedGeneration: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is Condition &&
        other.type == type &&
        other.status == status &&
        other.reason == reason &&
        other.message == message &&
        other.lastTransitionTime == lastTransitionTime &&
        other.observedGeneration == observedGeneration

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + reason.hashCode()
        result = 31 * result + message.hashCode()
        result = 31 * result + lastTransitionTime.hashCode()
        result = 31 * result + observedGeneration.hashCode()
        return result
    }

    override fun toString(): String = "Condition(type=$type, status=$status, reason=$reason, message=$message, " +
        "lastTransitionTime=$lastTransitionTime, observedGeneration=$observedGeneration)"
}

/**
 * Identifies an object inside one resource collection: its namespace (null when cluster scoped) and name.
 *
 * Objects without a name have no key. They cannot be stored, which is what keeps them from colliding under
 * an empty key.
 */
public class ObjectKey(
    /** Namespace, or null for cluster-scoped objects. Never empty. */
    public val namespace: String?,
    /** Name. Never empty. */
    public val name: String,
) {
    init {
        require(name.isNotEmpty()) { "name must not be empty" }
        require(namespace == null || namespace.isNotEmpty()) { "namespace must be null or not empty" }
    }

    /** `namespace/name`, or `name` when cluster scoped, as kubectl prints it. */
    override fun toString(): String = if (namespace == null) name else "$namespace/$name"

    override fun equals(other: Any?): Boolean = other is ObjectKey && other.namespace == namespace && other.name == name

    override fun hashCode(): Int {
        var result = namespace.hashCode()
        result = 31 * result + name.hashCode()
        return result
    }
}

/**
 * A Kubernetes object of any kind, kept as its JSON tree.
 *
 * The client is dynamic first. It never needs a compiled model to read, list, watch or patch a resource,
 * which is what makes unknown CRDs work. Typed accessors cover the conventions every object shares; the
 * dynamic accessors ([element], [string], [long], [boolean], [objectAt], [arrayAt], [stringMap],
 * [stringList]) read any other field by path. None of them throws on a missing or mistyped field: they
 * return null or an empty value.
 *
 * Derived values are computed once, on first access. The tree is immutable, so this is safe.
 *
 * Equality is identity. Comparing two trees structurally is expensive and, for hostile input, recursive;
 * the library never uses it for change detection. Use [isSameVersionAs], which compares uid and
 * resource version as the API server defines them.
 */
public class KubeObject(
    /** The JSON tree as received. Always the whole object: one that exceeds the [JsonLimits] is refused, never cut. */
    public val raw: JsonObject,
) {
    /** `apiVersion`, for example `apps/v1`. */
    public val apiVersion: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { raw.string("apiVersion") }

    /** `kind`, for example `Deployment`. */
    public val kind: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { raw.string("kind") }

    /** The `metadata` object. */
    public val metadata: JsonObject? get() = raw.obj("metadata")

    /** The `spec` object, absent for kinds without one. */
    public val spec: JsonObject? get() = raw.obj("spec")

    /** The `status` object, absent for kinds without one. */
    public val status: JsonObject? get() = raw.obj("status")

    /** `metadata.name`. */
    public val name: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.string("name")?.takeIf { it.isNotEmpty() } }

    /** `metadata.namespace`. Null for cluster-scoped objects. */
    public val namespace: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        metadata?.string("namespace")?.takeIf { it.isNotEmpty() }
    }

    /** `metadata.uid`. */
    public val uid: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.string("uid")?.takeIf { it.isNotEmpty() } }

    /** `metadata.resourceVersion`. Opaque: compare for equality only, never order. */
    public val resourceVersion: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        metadata?.string("resourceVersion")?.takeIf { it.isNotEmpty() }
    }

    /** `metadata.generation`. */
    public val generation: Long? by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.long("generation") }

    /** `metadata.creationTimestamp` in RFC 3339. */
    public val creationTimestamp: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.string("creationTimestamp") }

    /** `metadata.deletionTimestamp` in RFC 3339. */
    public val deletionTimestamp: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.string("deletionTimestamp") }

    /**
     * True once deletion was requested: the object has a `metadata.deletionTimestamp`. An object read from the
     * cluster with it is waiting for finalizers, a grace period or, for a Namespace, its contents.
     */
    public val isTerminating: Boolean get() = deletionTimestamp != null

    /** `metadata.labels`. */
    public val labels: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.stringMap("labels") ?: emptyMap() }

    /** `metadata.annotations`. */
    public val annotations: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        metadata?.stringMap("annotations") ?: emptyMap()
    }

    /** `metadata.finalizers`. */
    public val finalizers: List<String> by lazy(LazyThreadSafetyMode.PUBLICATION) { metadata?.stringList("finalizers") ?: emptyList() }

    /** `metadata.ownerReferences`. Entries without apiVersion, kind or name are skipped. */
    public val ownerReferences: List<OwnerReference> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        metadata?.array("ownerReferences")?.mapNotNull { element ->
            val owner = element.asObjectOrNull() ?: return@mapNotNull null
            OwnerReference(
                apiVersion = owner.string("apiVersion") ?: return@mapNotNull null,
                kind = owner.string("kind") ?: return@mapNotNull null,
                name = owner.string("name") ?: return@mapNotNull null,
                uid = owner.string("uid") ?: "",
                controller = owner.boolean("controller") ?: false,
            )
        } ?: emptyList()
    }

    /** The owner that manages this object, if any. */
    public val controller: OwnerReference? get() = ownerReferences.firstOrNull { it.controller }

    /** `status.observedGeneration`. */
    public val observedGeneration: Long? get() = status?.long("observedGeneration")

    /** `status.conditions`. Entries without type or status are skipped. */
    public val conditions: List<Condition> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        status?.array("conditions")?.mapNotNull { element ->
            val condition = element.asObjectOrNull() ?: return@mapNotNull null
            Condition(
                type = condition.string("type") ?: return@mapNotNull null,
                status = condition.string("status") ?: return@mapNotNull null,
                reason = condition.string("reason"),
                message = condition.string("message"),
                lastTransitionTime = condition.string("lastTransitionTime"),
                observedGeneration = condition.long("observedGeneration"),
            )
        } ?: emptyList()
    }

    /** The condition of [type], or null. */
    public fun condition(type: String): Condition? = conditions.firstOrNull { it.type == type }

    /** Group, version and kind from `apiVersion` and `kind`, or null when either is missing or malformed. */
    public val groupVersionKind: GroupVersionKind? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val version = apiVersion ?: return@lazy null
        val objectKind = kind ?: return@lazy null
        val groupVersion = GroupVersion.parseOrNull(version) ?: return@lazy null
        GroupVersionKind(groupVersion.group, groupVersion.version, objectKind)
    }

    /** Key inside one resource collection, or null when the object has no name. */
    public val key: ObjectKey? by lazy(LazyThreadSafetyMode.PUBLICATION) { name?.let { ObjectKey(namespace, it) } }

    /**
     * True when both objects carry the same uid and the same resource version, which means the server
     * stored the same state. False whenever either value is missing, because nothing can be concluded then.
     */
    public fun isSameVersionAs(other: KubeObject): Boolean {
        val thisUid = uid ?: return false
        val thisVersion = resourceVersion ?: return false
        return thisUid == other.uid && thisVersion == other.resourceVersion
    }

    /** The element at [path], for example `element("spec", "containers", "0", "image")`. Index segments select array items. */
    public fun element(vararg path: String): JsonElement? = raw.at(path.asList())

    /** The primitive at [path] as text. Numbers and booleans come back as their JSON text. */
    public fun string(vararg path: String): String? = element(*path).asPrimitiveOrNull()?.content

    /** The integer at [path], or null when missing or not an integer. `longAt` in Java, where `long` is a keyword. */
    @JvmName("longAt")
    public fun long(vararg path: String): Long? = string(*path)?.toLongOrNull()

    /** The boolean at [path], or null when missing or not a boolean. `booleanAt` in Java, where `boolean` is a keyword. */
    @JvmName("booleanAt")
    public fun boolean(vararg path: String): Boolean? = element(*path).asPrimitiveOrNull().toBooleanOrNull()

    /** The object at [path], or null. */
    public fun objectAt(vararg path: String): JsonObject? = element(*path) as? JsonObject

    /** The array at [path], or null. */
    public fun arrayAt(vararg path: String): JsonArray? = element(*path) as? JsonArray

    /** The object at [path] as a string map, for example `stringMap("spec", "selector", "matchLabels")`. */
    public fun stringMap(vararg path: String): Map<String, String> = element(*path).toStringMap()

    /** The array at [path] as strings. Non-primitive items are skipped. */
    public fun stringList(vararg path: String): List<String> = element(*path).toStringList()

    /**
     * A copy without `metadata.managedFields` and without the `kubectl.kubernetes.io/last-applied-configuration`
     * annotation. Those two are often larger than the rest of the object, are never shown in a list, and the
     * annotation can carry a full copy of a Secret. Live lists keep only slimmed objects.
     *
     * For reading only. An update (PUT) replaces the whole object, so sending this copy would delete the annotation that
     * the next `kubectl apply` of its owner needs. Read the object again with `get` before an update.
     */
    public fun slimmed(): KubeObject {
        val meta = metadata ?: return this
        val metaAnnotations = meta.obj("annotations")
        val hasLastApplied = metaAnnotations != null && metaAnnotations.containsKey(LAST_APPLIED_ANNOTATION)
        if (!meta.containsKey("managedFields") && !hasLastApplied) return this
        val newMeta = LinkedHashMap(meta)
        newMeta.remove("managedFields")
        if (metaAnnotations != null && hasLastApplied) {
            val remaining = metaAnnotations.filterKeys { it != LAST_APPLIED_ANNOTATION }
            if (remaining.isEmpty()) newMeta.remove("annotations") else newMeta["annotations"] = JsonObject(remaining)
        }
        val newRaw = LinkedHashMap(raw)
        newRaw["metadata"] = JsonObject(newMeta)
        return KubeObject(JsonObject(newRaw))
    }

    override fun toString(): String = "KubeObject(${kind ?: "?"} ${key ?: "<no name>"})"

    public companion object {
        /** Annotation in which `kubectl apply` keeps the last applied configuration. */
        public const val LAST_APPLIED_ANNOTATION: String = "kubectl.kubernetes.io/last-applied-configuration"

        /**
         * Parses one object from its JSON text. Throws [KubeException.Decode] if the text is not a JSON object or
         * exceeds [limits]. The exception never carries the text.
         */
        public fun parse(text: String, limits: JsonLimits = JsonLimits()): KubeObject =
            KubeObject(KubeJson.parseObject(text, limits, what = "object"))
    }
}
