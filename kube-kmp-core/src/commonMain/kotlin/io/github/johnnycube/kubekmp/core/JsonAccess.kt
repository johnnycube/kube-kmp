package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Small helpers for reading the dynamic JSON tree of Kubernetes objects.
// They never throw on a missing or mistyped field. Kubernetes objects are open-ended and a
// client for arbitrary CRDs must tolerate every shape.

public fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

public fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

public fun JsonElement?.asPrimitiveOrNull(): JsonPrimitive? =
    if (this is JsonPrimitive && this !is JsonNull) this else null

public fun JsonObject.obj(key: String): JsonObject? = this[key].asObjectOrNull()

public fun JsonObject.array(key: String): JsonArray? = this[key].asArrayOrNull()

public fun JsonObject.string(key: String): String? = this[key].asPrimitiveOrNull()?.content

public fun JsonObject.long(key: String): Long? = this[key].asPrimitiveOrNull()?.content?.toLongOrNull()

public fun JsonObject.int(key: String): Int? = this[key].asPrimitiveOrNull()?.content?.toIntOrNull()

public fun JsonObject.boolean(key: String): Boolean? =
    when (this[key].asPrimitiveOrNull()?.content) {
        "true" -> true
        "false" -> false
        else -> null
    }

public fun JsonObject.stringMap(key: String): Map<String, String> {
    val source = obj(key) ?: return emptyMap()
    val result = LinkedHashMap<String, String>(source.size)
    for ((name, value) in source) {
        val text = value.asPrimitiveOrNull()?.content ?: continue
        result[name] = text
    }
    return result
}

public fun JsonObject.stringList(key: String): List<String> =
    array(key)?.mapNotNull { it.asPrimitiveOrNull()?.content } ?: emptyList()
