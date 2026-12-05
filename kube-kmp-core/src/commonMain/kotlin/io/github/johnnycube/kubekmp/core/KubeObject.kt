package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** A reference from an object to its owner, as found in `metadata.ownerReferences`. */
public data class OwnerReference(
    val apiVersion: String,
    val kind: String,
    val name: String,
    val uid: String,
    val controller: Boolean,
)

/** One entry of `status.conditions`. Every field except [type] and [status] is optional. */
public data class Condition(
    val type: String,
    val status: String,
    val reason: String? = null,
    val message: String? = null,
    val lastTransitionTime: String? = null,
    val observedGeneration: Long? = null,
)

/**
 * A Kubernetes object of any kind, kept as its JSON tree.
 *
 * The client is dynamic first. It never needs a compiled model to read, list, watch or patch
 * a resource, which is what makes unknown CRDs work. Typed accessors cover the conventions
 * every object shares.
 */
public class KubeObject(public val raw: JsonObject) {
    public val apiVersion: String? get() = raw.string("apiVersion")
    public val kind: String? get() = raw.string("kind")
    public val metadata: JsonObject? get() = raw.obj("metadata")
    public val spec: JsonObject? get() = raw.obj("spec")
    public val status: JsonObject? get() = raw.obj("status")

    public val name: String? get() = metadata?.string("name")
    public val namespace: String? get() = metadata?.string("namespace")
    public val uid: String? get() = metadata?.string("uid")
    public val resourceVersion: String? get() = metadata?.string("resourceVersion")
    public val generation: Long? get() = metadata?.long("generation")
    public val creationTimestamp: String? get() = metadata?.string("creationTimestamp")
    public val deletionTimestamp: String? get() = metadata?.string("deletionTimestamp")

    /** True once deletion was requested and finalizers are still running. */
    public val isTerminating: Boolean get() = deletionTimestamp != null

    public val labels: Map<String, String> get() = metadata?.stringMap("labels") ?: emptyMap()
    public val annotations: Map<String, String> get() = metadata?.stringMap("annotations") ?: emptyMap()
    public val finalizers: List<String> get() = metadata?.stringList("finalizers") ?: emptyList()

    public val ownerReferences: List<OwnerReference>
        get() = metadata?.array("ownerReferences")?.mapNotNull { element ->
            val owner = element.asObjectOrNull() ?: return@mapNotNull null
            OwnerReference(
                apiVersion = owner.string("apiVersion") ?: return@mapNotNull null,
                kind = owner.string("kind") ?: return@mapNotNull null,
                name = owner.string("name") ?: return@mapNotNull null,
                uid = owner.string("uid") ?: "",
                controller = owner.boolean("controller") ?: false,
            )
        } ?: emptyList()

    /** The owner that manages this object, if any. */
    public val controller: OwnerReference? get() = ownerReferences.firstOrNull { it.controller }

    public val observedGeneration: Long? get() = status?.long("observedGeneration")

    public val conditions: List<Condition>
        get() = status?.array("conditions")?.mapNotNull { element ->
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

    public fun condition(type: String): Condition? = conditions.firstOrNull { it.type == type }

    public val groupVersionKind: GroupVersionKind?
        get() {
            val version = apiVersion ?: return null
            val objectKind = kind ?: return null
            val groupVersion = runCatching { GroupVersion.parse(version) }.getOrNull() ?: return null
            return GroupVersionKind(groupVersion.group, groupVersion.version, objectKind)
        }

    /** Stable key inside one resource collection: `namespace/name`, or `name` when cluster scoped. */
    public val key: String
        get() {
            val objectName = name.orEmpty()
            val objectNamespace = namespace
            return if (objectNamespace.isNullOrEmpty()) objectName else "$objectNamespace/$objectName"
        }

    override fun equals(other: Any?): Boolean = other is KubeObject && other.raw == raw

    override fun hashCode(): Int = raw.hashCode()

    override fun toString(): String = "KubeObject(${kind ?: "?"} $key)"

    public companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Parses one object from its JSON text. Throws if the text is not a JSON object. */
        public fun parse(text: String): KubeObject {
            val element = json.parseToJsonElement(text)
            require(element is JsonObject) { "A Kubernetes object must be a JSON object" }
            return KubeObject(element)
        }
    }
}
