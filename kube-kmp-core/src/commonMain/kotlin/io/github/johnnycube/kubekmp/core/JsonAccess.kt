package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Small helpers for reading the dynamic JSON tree of Kubernetes objects, shared by the modules of the library.
// They never throw on a missing or mistyped field. Kubernetes objects are open-ended and a client for
// arbitrary CRDs must tolerate every shape. Consumers use the accessors of KubeObject instead.

/** The element as an object, or null when it is missing or of another type. */
@InternalKubeKmpApi
public fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

/** The element as an array, or null when it is missing or of another type. */
@InternalKubeKmpApi
public fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

/** The element as a primitive other than `null`, or null. */
@InternalKubeKmpApi
public fun JsonElement?.asPrimitiveOrNull(): JsonPrimitive? =
    if (this is JsonPrimitive && this !is JsonNull) this else null

/** The child object named [key], or null. */
@InternalKubeKmpApi
public fun JsonObject.obj(key: String): JsonObject? = this[key].asObjectOrNull()

/** The child array named [key], or null. */
@InternalKubeKmpApi
public fun JsonObject.array(key: String): JsonArray? = this[key].asArrayOrNull()

/** The child primitive named [key] as text, or null. Numbers and booleans are returned as their text. */
@InternalKubeKmpApi
public fun JsonObject.string(key: String): String? = this[key].asPrimitiveOrNull()?.content

/** The child named [key] as a [Long], or null when missing or not an integer. */
@InternalKubeKmpApi
public fun JsonObject.long(key: String): Long? = this[key].asPrimitiveOrNull()?.content?.toLongOrNull()

/** The child named [key] as an [Int], or null when missing or not an integer in range. */
@InternalKubeKmpApi
public fun JsonObject.int(key: String): Int? = this[key].asPrimitiveOrNull()?.content?.toIntOrNull()

/** The child named [key] as a [Boolean], or null when missing or not `true` or `false`. */
@InternalKubeKmpApi
public fun JsonObject.boolean(key: String): Boolean? = this[key].asPrimitiveOrNull().toBooleanOrNull()

/** The child object named [key] as a string map. Entries with non-primitive values are skipped. */
@InternalKubeKmpApi
public fun JsonObject.stringMap(key: String): Map<String, String> = this[key].toStringMap()

/** The child array named [key] as strings. Non-primitive entries are skipped. */
@InternalKubeKmpApi
public fun JsonObject.stringList(key: String): List<String> = this[key].toStringList()

/**
 * Walks [path] from this element. A segment selects a field of an object, or an index of an array when it
 * is a non-negative decimal number. Returns null as soon as a step does not exist. Never throws.
 */
@InternalKubeKmpApi
public fun JsonElement?.at(path: List<String>): JsonElement? {
    var current: JsonElement? = this
    for (segment in path) {
        current = when (val node = current) {
            is JsonObject -> node[segment]
            is JsonArray -> segment.toIntOrNull()?.takeIf { it >= 0 }?.let { node.getOrNull(it) }
            else -> null
        }
        if (current == null) return null
    }
    return current
}

internal fun JsonPrimitive?.toBooleanOrNull(): Boolean? =
    when (this?.content) {
        "true" -> true
        "false" -> false
        else -> null
    }

internal fun JsonElement?.toStringMap(): Map<String, String> {
    val source = asObjectOrNull() ?: return emptyMap()
    val result = LinkedHashMap<String, String>(source.size)
    for ((name, value) in source) {
        val text = value.asPrimitiveOrNull()?.content ?: continue
        result[name] = text
    }
    return result
}

internal fun JsonElement?.toStringList(): List<String> =
    asArrayOrNull()?.mapNotNull { it.asPrimitiveOrNull()?.content } ?: emptyList()
