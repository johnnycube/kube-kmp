package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One entry of `metadata.managedFields`: who wrote, how, and through which subresource. */
internal data class FieldOwner(val manager: String, val operation: String, val subresource: String?) {
    companion object {
        const val APPLY = "Apply"
        const val UPDATE = "Update"
    }
}

/** A path from the root of an object to one of its fields. */
internal typealias FieldPath = List<String>

/**
 * The field ownership of one object, as [FakeKubeClient] models it: per owner, the leaf fields it owns.
 *
 * A leaf is any value that is not a non-empty object. Lists are leaves: the fake has no schema, so it cannot know
 * the merge key of a list and treats every list as atomic, where the API server tracks the items of keyed lists
 * one by one. Identity and system fields (`apiVersion`, `kind`, name, namespace, uid, versions, timestamps) have no
 * owner, as on the server.
 */
internal class FieldOwners(private val sets: LinkedHashMap<FieldOwner, Set<FieldPath>> = LinkedHashMap()) {
    fun copy(): FieldOwners = FieldOwners(LinkedHashMap(sets))

    val isEmpty: Boolean get() = sets.isEmpty()

    /**
     * The conflicts of an apply of [configuration] by [owner] onto [current]: every leaf it would change that
     * another owner holds.
     */
    fun conflicts(owner: FieldOwner, current: JsonObject, configuration: JsonObject, apiVersion: String?): List<FieldManagerConflict> {
        val conflicts = ArrayList<FieldManagerConflict>()
        for (path in JsonTree.leaves(configuration)) {
            if (JsonTree.at(current, path) == JsonTree.at(configuration, path)) continue
            for ((other, owned) in sets) {
                if (other == owner || owned.none { overlaps(it, path) }) continue
                conflicts += FieldManagerConflict(
                    field = "." + path.joinToString("."),
                    manager = other.manager,
                    subresource = other.subresource,
                    apiVersion = apiVersion.takeIf { other.operation == FieldOwner.UPDATE },
                )
            }
        }
        return conflicts
    }

    /**
     * Applies [configuration] as [owner]: fields it changes are taken from their other owners (the caller checked
     * [conflicts] first, or forces), fields [owner] applied before and no longer does are removed unless someone
     * else owns them, and [owner] owns exactly the leaves of [configuration] afterwards.
     */
    fun apply(owner: FieldOwner, current: JsonObject, configuration: JsonObject): JsonObject {
        val leaves = JsonTree.leaves(configuration)
        val changed = leaves.filter { JsonTree.at(current, it) != JsonTree.at(configuration, it) }
        for ((other, owned) in sets.entries.toList()) {
            if (other != owner) sets[other] = owned.filterTo(LinkedHashSet()) { path -> changed.none { overlaps(it, path) } }
        }
        var result = current
        for (path in sets[owner].orEmpty() - leaves) {
            val shared = sets.any { (other, owned) -> other != owner && owned.any { overlaps(it, path) } }
            if (!shared) result = JsonTree.remove(result, path)
        }
        for (path in leaves) {
            val value = JsonTree.at(configuration, path) ?: JsonNull
            // An empty object in a configuration claims the field, it does not empty the object that is there.
            if (value is JsonObject && JsonTree.at(result, path) is JsonObject) continue
            result = JsonTree.set(result, path, value)
        }
        sets[owner] = leaves
        prune(result)
        return result
    }

    /** Records a create, update or patch by [owner]: it owns what it changed, and nobody owns what is gone. */
    fun update(owner: FieldOwner, old: JsonObject?, new: JsonObject) {
        val leaves = JsonTree.leaves(new)
        val changed = leaves.filterTo(LinkedHashSet()) { old == null || JsonTree.at(old, it) != JsonTree.at(new, it) }
        for ((other, owned) in sets.entries.toList()) {
            if (other != owner) sets[other] = owned.filterTo(LinkedHashSet()) { path -> changed.none { overlaps(it, path) } }
        }
        if (changed.isNotEmpty()) sets[owner] = sets[owner].orEmpty() + changed
        prune(new)
    }

    /** Reads `metadata.managedFields` of a seeded [obj]. Items of lists (`k:`, `v:`, `i:` keys) count as their whole list. */
    fun read(obj: JsonObject) {
        sets.clear()
        val entries = (obj["metadata"] as? JsonObject)?.get("managedFields") as? JsonArray ?: return
        for (entry in entries) {
            if (entry !is JsonObject) continue
            val manager = (entry["manager"] as? JsonPrimitive)?.content ?: continue
            val operation = (entry["operation"] as? JsonPrimitive)?.content ?: FieldOwner.UPDATE
            val subresource = (entry["subresource"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
            val paths = LinkedHashSet<FieldPath>()
            (entry["fieldsV1"] as? JsonObject)?.let { readFields(it, emptyList(), paths) }
            val owner = FieldOwner(manager, operation, subresource)
            sets[owner] = sets[owner].orEmpty() + paths
        }
        prune(obj)
    }

    /** `metadata.managedFields` for [apiVersion], in the server's `FieldsV1` form, or null when nobody owns anything. */
    fun toJson(apiVersion: String?): JsonArray? {
        if (sets.isEmpty()) return null
        return JsonArray(
            sets.map { (owner, paths) ->
                var fields = JsonObject(emptyMap())
                for (path in paths) fields = JsonTree.set(fields, path.map { "f:$it" }, JsonObject(emptyMap()))
                JsonObject(
                    buildMap {
                        put("manager", JsonPrimitive(owner.manager))
                        put("operation", JsonPrimitive(owner.operation))
                        apiVersion?.let { put("apiVersion", JsonPrimitive(it)) }
                        put("fieldsType", JsonPrimitive("FieldsV1"))
                        put("fieldsV1", fields)
                        owner.subresource?.let { put("subresource", JsonPrimitive(it)) }
                    },
                )
            },
        )
    }

    private fun readFields(fields: JsonObject, prefix: FieldPath, out: MutableSet<FieldPath>) {
        if (fields.keys.any { it != "." && !it.startsWith("f:") }) {
            out += prefix
            return
        }
        for ((key, value) in fields) {
            if (key == ".") continue
            val path = prefix + key.removePrefix("f:")
            val children = value as? JsonObject
            if (children == null || children.isEmpty()) out += path else readFields(children, path, out)
        }
    }

    /** Owners keep only fields the object still has; owners without fields disappear. */
    private fun prune(obj: JsonObject) {
        val leaves = JsonTree.leaves(obj)
        for ((owner, owned) in sets.entries.toList()) {
            val kept = owned.filterTo(LinkedHashSet()) { it in leaves }
            if (kept.isEmpty()) sets.remove(owner) else sets[owner] = kept
        }
    }

    private fun overlaps(a: FieldPath, b: FieldPath): Boolean {
        val shared = minOf(a.size, b.size)
        return a.subList(0, shared) == b.subList(0, shared)
    }
}

/** Path operations on the JSON tree of an object. Pure; every change returns a new tree. */
internal object JsonTree {
    private val UNOWNED_METADATA = setOf(
        "name",
        "namespace",
        "uid",
        "resourceVersion",
        "generation",
        "creationTimestamp",
        "deletionTimestamp",
        "deletionGracePeriodSeconds",
        "managedFields",
        "selfLink",
    )

    /** The leaves of [obj] that a field manager can own. */
    fun leaves(obj: JsonObject): Set<FieldPath> {
        val out = LinkedHashSet<FieldPath>()
        for ((key, value) in obj) {
            when (key) {
                "apiVersion", "kind" -> Unit
                "metadata" -> (value as? JsonObject)?.forEach { (field, child) ->
                    if (field !in UNOWNED_METADATA) collect(child, listOf("metadata", field), out)
                }
                else -> collect(value, listOf(key), out)
            }
        }
        return out
    }

    private fun collect(element: JsonElement, path: FieldPath, out: MutableSet<FieldPath>) {
        if (element is JsonObject && element.isNotEmpty()) {
            for ((key, value) in element) collect(value, path + key, out)
        } else {
            out += path
        }
    }

    fun at(root: JsonObject, path: FieldPath): JsonElement? {
        var current: JsonElement = root
        for (segment in path) current = (current as? JsonObject)?.get(segment) ?: return null
        return current
    }

    fun set(root: JsonObject, path: FieldPath, value: JsonElement): JsonObject {
        if (path.isEmpty()) return root
        val head = path.first()
        val child = if (path.size == 1) value else set(root[head] as? JsonObject ?: JsonObject(emptyMap()), path.drop(1), value)
        return JsonObject(root + (head to child))
    }

    /** Removes the field at [path], and the objects that become empty by it. */
    fun remove(root: JsonObject, path: FieldPath): JsonObject {
        if (path.isEmpty()) return root
        val head = path.first()
        if (path.size == 1) return JsonObject(root - head)
        val child = root[head] as? JsonObject ?: return root
        val pruned = remove(child, path.drop(1))
        return if (pruned.isEmpty()) JsonObject(root - head) else JsonObject(root + (head to pruned))
    }
}

/** RFC 6902 on a JSON tree, for [FakeKubeClient]. A malformed patch or a failed operation throws [IllegalArgumentException]. */
internal object JsonPatch {
    fun apply(document: JsonElement, operations: JsonArray): JsonElement {
        var result = document
        for (operation in operations) {
            val op = operation as? JsonObject ?: throw IllegalArgumentException("a JSON patch operation must be an object")
            val name = (op["op"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("a JSON patch operation needs an op")
            val path = pointer(op, "path")
            result = when (name) {
                "add" -> add(result, path, value(op))
                "remove" -> remove(result, path)
                "replace" -> replace(result, path, value(op))
                "move" -> pointer(op, "from").let { from -> add(remove(result, from), path, get(result, from)) }
                "copy" -> add(result, path, get(result, pointer(op, "from")))
                "test" -> result.also { require(get(it, path) == value(op)) { "the test of ${op["path"]} failed" } }
                else -> throw IllegalArgumentException("unknown JSON patch operation $name")
            }
        }
        return result
    }

    private fun value(op: JsonObject): JsonElement = op["value"] ?: throw IllegalArgumentException("the operation needs a value")

    private fun pointer(op: JsonObject, field: String): List<String> {
        val text = (op[field] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("the operation needs a $field")
        if (text.isEmpty()) return emptyList()
        require(text.startsWith("/")) { "a JSON pointer starts with /" }
        return text.substring(1).split('/').map { it.replace("~1", "/").replace("~0", "~") }
    }

    private fun get(document: JsonElement, path: List<String>): JsonElement {
        var current = document
        for (segment in path) {
            current = when (current) {
                is JsonObject -> current[segment]
                is JsonArray -> segment.toIntOrNull()?.let { current.getOrNull(it) }
                else -> null
            } ?: throw IllegalArgumentException("the path /${path.joinToString("/")} does not exist")
        }
        return current
    }

    private fun add(document: JsonElement, path: List<String>, value: JsonElement): JsonElement {
        if (path.isEmpty()) return value
        val head = path.first()
        val rest = path.drop(1)
        return when (document) {
            is JsonObject -> {
                val child = if (rest.isEmpty()) value else add(document[head] ?: throw missing(path), rest, value)
                JsonObject(document + (head to child))
            }
            is JsonArray -> {
                val items = document.toMutableList()
                if (rest.isEmpty()) {
                    val index = if (head == "-") items.size else head.toIntOrNull() ?: throw missing(path)
                    require(index in 0..items.size) { "the index $head is out of range" }
                    items.add(index, value)
                } else {
                    val index = head.toIntOrNull()?.takeIf { it in items.indices } ?: throw missing(path)
                    items[index] = add(items[index], rest, value)
                }
                JsonArray(items)
            }
            else -> throw missing(path)
        }
    }

    /** Like remove and add at the same place, but a member of an object keeps its position. */
    private fun replace(document: JsonElement, path: List<String>, value: JsonElement): JsonElement {
        if (path.isEmpty()) return value
        val head = path.first()
        val rest = path.drop(1)
        return when (document) {
            is JsonObject -> JsonObject(document + (head to replace(document[head] ?: throw missing(path), rest, value)))
            is JsonArray -> {
                val index = head.toIntOrNull()?.takeIf { it in document.indices } ?: throw missing(path)
                JsonArray(document.toMutableList().also { it[index] = replace(it[index], rest, value) })
            }
            else -> throw missing(path)
        }
    }

    private fun remove(document: JsonElement, path: List<String>): JsonElement {
        if (path.isEmpty()) throw IllegalArgumentException("the root cannot be removed")
        val head = path.first()
        val rest = path.drop(1)
        return when (document) {
            is JsonObject -> {
                val child = document[head] ?: throw missing(path)
                if (rest.isEmpty()) JsonObject(document - head) else JsonObject(document + (head to remove(child, rest)))
            }
            is JsonArray -> {
                val index = head.toIntOrNull()?.takeIf { it in document.indices } ?: throw missing(path)
                val items = document.toMutableList()
                if (rest.isEmpty()) items.removeAt(index) else items[index] = remove(items[index], rest)
                JsonArray(items)
            }
            else -> throw missing(path)
        }
    }

    private fun missing(path: List<String>) = IllegalArgumentException("the path /${path.joinToString("/")} does not exist")
}
