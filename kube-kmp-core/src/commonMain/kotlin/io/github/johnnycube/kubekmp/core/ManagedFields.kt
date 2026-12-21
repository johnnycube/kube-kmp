package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads `metadata.managedFields`: which field manager owns which fields of an object, and how it wrote them. An editor
 * shows it next to a change ("image: managed by argocd-controller (Apply)"), and a diff or a merge learns from it how
 * the items of a list are matched ([listKeys]).
 *
 * ```kotlin
 * val entries = ManagedFields.of(deployment)
 * val image = listOf(PathStep.Field("spec"), PathStep.Field("template"), PathStep.Field("spec"),
 *     PathStep.Field("containers"), PathStep.Index(0), PathStep.Field("image"))
 * ManagedFields.owners(entries, image, deployment).map { it.entry.manager }   // [kubectl-edit]
 * ```
 *
 * Reads keep `managedFields` as the server sends it, `get` included; a list that was slimmed (`KubeObject.slimmed()`)
 * has none. Pure, on every platform, and never throws: everything in it is untrusted cluster content. A manager name
 * is chosen by whoever wrote the object, and a set can be built to exhaust a reader; see [ManagedFieldsEntry.fields]
 * for the bounds.
 *
 * The reader has no schema. The server writes a field it holds as one value (an atomic list such as `args`, a
 * `LabelSelector`) and a map or a struct that was set empty (`resources: {}`, `data: {}`) the same way, as a member
 * with nothing below it. [owners] tells them apart only by the other entries: see [Owner.Coverage.ENCLOSING].
 */
public object ManagedFields {
    /** `operation` of an entry written by server-side apply. */
    public const val APPLY: String = "Apply"

    /** `operation` of an entry written by create, update or a patch other than apply. */
    public const val UPDATE: String = "Update"

    /** The one `fieldsType` the API server writes, and the only one this reader reads. */
    public const val FIELDS_V1: String = "FieldsV1"

    /** Deepest set read: 64 levels of path elements. A deeper set is unreadable. */
    public const val MAX_DEPTH: Int = 64

    /**
     * Most nodes read over all the sets of one object: 100,000. The sets read after the budget ran out are unreadable.
     * A Deployment's sets have a few hundred; a ConfigMap with 10,000 keys has some 10,000.
     */
    public const val MAX_NODES: Int = 100_000

    /** Longest path element read, `k:` and `v:` with their JSON included: 8 Ki characters. A longer one makes the set unreadable. */
    public const val MAX_ELEMENT_CHARS: Int = 8 * 1024

    /**
     * The entries of `metadata.managedFields` of [obj], in the server's order. Empty when the object has none.
     *
     * Whatever cannot be read is said, never left out, so that a caller does not mistake it for "nobody owns this": an
     * item that is no JSON object is an entry with nothing known and [ManagedFieldsEntry.fieldsUnreadable] set, and so
     * is a `managedFields` that is no array. When [JsonLimits] cut [obj] when it was read ([KubeObject.truncated]),
     * every entry is unreadable (its fields are not read; manager, operation and time are kept where they are
     * there), and a truncated object without `managedFields` answers one unreadable entry: the cut may have taken
     * the entries or the items their keys name.
     */
    public fun of(obj: KubeObject): List<ManagedFieldsEntry> {
        val metadata = obj.raw["metadata"]
        val items = (metadata as? JsonObject)?.get("managedFields")
        if (items !is JsonArray) {
            val metadataReadable = metadata == null || (metadata is JsonObject && !metadata.containsKey(JsonLimits.PLACEHOLDER_KEY))
            val none = items == null && metadataReadable && !obj.truncated
            return if (none) emptyList() else listOf(UNREADABLE)
        }
        val budget = intArrayOf(MAX_NODES)
        return items.map { item -> entry(item, budget, readFields = !obj.truncated) }
    }

    /**
     * The owners of the field at [path] of [obj] among [entries] (read from [obj], or from the object a change was based
     * on), each with how it holds the field. An index into a list is mapped to the item the sets name, by its key fields
     * (`k:{"name":"web"}`), its value (`v:`), or its index (`i:`), read from [obj]: a path built from the object's own
     * lists finds the owners of a keyed item even though the sets do not know its index.
     *
     * An entry whose fields are unreadable is never an owner here; ask [ManagedFieldsEntry.fieldsUnreadable] before
     * saying that nobody else owns a field.
     */
    public fun owners(entries: List<ManagedFieldsEntry>, path: List<PathStep>, obj: KubeObject): List<Owner> {
        val walks = entries.map { it.fields?.walk(path, obj) }
        return entries.indices.mapNotNull { index ->
            val walk = walks[index] ?: return@mapNotNull null
            // A member with nothing below it that another entry owns parts of was a map or a struct set empty, not an
            // atomic value: an atomic value has no owners of its parts in an object the server wrote.
            val enclosing = walk.enclosingDepth?.let { path.subList(0, it) }
            if (enclosing != null && entries.indices.any { it != index && entries[it].fields?.hasNodesBelow(enclosing, obj) == true }) {
                return@mapNotNull null
            }
            Owner(entries[index], walk.coverage)
        }
    }

    /** [owners] among the entries of [obj] itself. */
    public fun owners(obj: KubeObject, path: List<PathStep>): List<Owner> = owners(of(obj), path, obj)

    /**
     * The names of the key fields of the list at [path] of [obj], as the sets of [entries] name its items
     * (`k:{"containerPort":80,"protocol":"TCP"}` gives `containerPort`, `protocol`), for a diff or a merge that matches
     * items by key. Null when no set names an item of it by key: then the list is not known to be keyed and is best
     * treated as atomic, compared and replaced as a whole.
     */
    public fun listKeys(entries: List<ManagedFieldsEntry>, path: List<PathStep>, obj: KubeObject): List<String>? {
        val names = LinkedHashSet<String>()
        for (entry in entries) entry.fields?.listKeys(path, obj)?.let { names += it }
        return names.takeIf { it.isNotEmpty() }?.toList()
    }

    private val UNREADABLE = ManagedFieldsEntry(null, null, null, null, null, null, null, fieldsUnreadable = true)

    private fun entry(item: JsonElement, budget: IntArray, readFields: Boolean): ManagedFieldsEntry {
        val fields = item as? JsonObject ?: return UNREADABLE
        val fieldsType = fields.text("fieldsType")
        val raw = fields["fieldsV1"]
        val cut = fields.containsKey(JsonLimits.PLACEHOLDER_KEY) ||
            fields.values.any { it is JsonObject && it.containsKey(JsonLimits.PLACEHOLDER_KEY) }
        val set: FieldSet? = when {
            !readFields || cut -> null
            raw == null && (fieldsType == null || fieldsType == FIELDS_V1) -> FieldSet.EMPTY
            fieldsType != FIELDS_V1 -> null
            else -> raw?.let { FieldSetReader(budget).read(it) }
        }
        return ManagedFieldsEntry(
            manager = fields.text("manager"),
            operation = fields.text("operation"),
            apiVersion = fields.text("apiVersion"),
            time = fields.text("time"),
            subresource = fields.text("subresource")?.takeIf { it.isNotEmpty() },
            fieldsType = fieldsType,
            fields = set,
            fieldsUnreadable = set == null,
        )
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/**
 * One entry of `metadata.managedFields`: a field manager, how it wrote ([operation]) and the fields it owns ([fields]).
 * Every string is untrusted cluster content; `toString` names the manager, the operation and the size of the set.
 */
public class ManagedFieldsEntry(
    /** The field manager, for example `kubectl-client-side-apply`, `argocd-controller` or `pock8s`. */
    public val manager: String?,
    /** [ManagedFields.APPLY] or [ManagedFields.UPDATE] from a Kubernetes server; any other text is kept as it is. */
    public val operation: String?,
    /** The `apiVersion` the manager wrote with. */
    public val apiVersion: String?,
    /** RFC 3339 time of the manager's last write that changed its set. */
    public val time: String?,
    /** The subresource it wrote through, `status` or `scale`; null for the object itself. */
    public val subresource: String?,
    /** [ManagedFields.FIELDS_V1] from a Kubernetes server. */
    public val fieldsType: String?,
    /**
     * The fields it owns. An empty set when the entry has none. Null when they could not be read: another
     * [fieldsType], or a set that is malformed (a key without one of the prefixes `f:`, `k:`, `v:`, `i:` or `.`, JSON
     * in a `k:` or `v:` that does not parse, a member whose value is no object), deeper than [ManagedFields.MAX_DEPTH],
     * with an element longer than [ManagedFields.MAX_ELEMENT_CHARS], or past the object's [ManagedFields.MAX_NODES];
     * also when the object or the entry was cut by [JsonLimits] when it was read. A set is read whole or not at all.
     */
    public val fields: FieldSet?,
    /**
     * True when the entry had fields that could not be read ([fields] is null), was no JSON object, or stands for
     * entries a cut object may have lost (see [ManagedFields.of]).
     */
    public val fieldsUnreadable: Boolean,
) {
    /** Whether the entry was written by server-side apply. */
    public val isApply: Boolean get() = operation == ManagedFields.APPLY

    override fun equals(other: Any?): Boolean = other is ManagedFieldsEntry &&
        other.manager == manager &&
        other.operation == operation &&
        other.apiVersion == apiVersion &&
        other.time == time &&
        other.subresource == subresource &&
        other.fieldsType == fieldsType &&
        other.fields == fields &&
        other.fieldsUnreadable == fieldsUnreadable

    override fun hashCode(): Int = listOf(
        manager,
        operation,
        apiVersion,
        time,
        subresource,
        fieldsType,
        fields,
        fieldsUnreadable,
    ).hashCode()

    /** The manager, the operation and the subresource, cut and with everything but printable ASCII escaped. */
    override fun toString(): String = buildString {
        append("ManagedFieldsEntry(").append(shown(manager))
        append(", ").append(shown(operation))
        subresource?.let { append(", ").append(shown(it)) }
        append(", ").append(fields?.let { "${it.size} nodes" } ?: "unreadable").append(')')
    }

    private companion object {
        const val MAX_SHOWN = 128

        fun shown(text: String?): String = if (text == null) {
            "?"
        } else {
            buildString {
                for (char in text.take(MAX_SHOWN)) {
                    if (char in ' '..'~') append(char) else append("\\u").append(char.code.toString(16).padStart(4, '0'))
                }
                if (text.length > MAX_SHOWN) append("...")
            }
        }
    }
}

/**
 * A step of a path into an object, as an app builds it from the object's tree: a field of a map or a struct, or an
 * item of a list by its position. [ManagedFields.owners] maps a position to the item the sets name.
 */
public sealed class PathStep {
    /** The field [name] of a map or a struct. */
    public class Field(public val name: String) : PathStep() {
        override fun equals(other: Any?): Boolean = other is Field && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "Field(name=$name)"
    }

    /** The item at [index] of a list, from 0. */
    public class Index(public val index: Int) : PathStep() {
        init {
            require(index >= 0) { "A list index is not negative" }
        }

        override fun equals(other: Any?): Boolean = other is Index && other.index == index

        override fun hashCode(): Int = index.hashCode()

        override fun toString(): String = "Index(index=$index)"
    }
}

/** An owner of a field: the [entry] that holds it and how ([coverage]). */
public class Owner(
    /** The entry of `managedFields`: manager, operation, time, subresource. */
    public val entry: ManagedFieldsEntry,
    /** How the entry holds the field. */
    public val coverage: Coverage,
) {
    /** How an entry holds the field at a path. */
    public enum class Coverage {
        /** It owns the field itself: a value, or a map or an item it created as a whole (`.`). */
        FIELD,

        /**
         * It holds a field above the path as a member with nothing recorded below it, and no other entry owns anything
         * below that field: for example an item of `args` when the entry owns `args`, or `matchLabels.app` when it owns
         * `selector`. The server writes atomic values this way (lists such as `args`, a `LabelSelector`), and also maps
         * and structs set empty (`resources: {}`); without the schema the reader cannot tell which. Whether the value
         * is atomic is the schema's to say (`x-kubernetes-list-type`, `x-kubernetes-map-type`). [ManagedFields.owners]
         * leaves the entry out as soon as another entry owns a field below that member (`resources.limits.cpu`),
         * because an atomic value has no owners of its parts. [FieldSet.coverage], one set alone, cannot.
         */
        ENCLOSING,

        /** It owns fields inside the path, not the field itself: for example `labels.app` when the path is `labels`. */
        PART,
    }

    override fun equals(other: Any?): Boolean = other is Owner && other.entry == entry && other.coverage == coverage

    override fun hashCode(): Int = entry.hashCode() * 31 + coverage.hashCode()

    override fun toString(): String = "Owner($entry, $coverage)"
}

/**
 * The fields one manager owns, as a tree of path elements (`FieldsV1`): each node may be a member itself ([isMember]:
 * the field, or the item or map as a whole, `.` in the server's form) and has [children]. Read with
 * [ManagedFields.of]; equal when the trees are.
 */
public class FieldSet internal constructor(
    /** Whether the set holds this node itself. For a leaf, always. */
    public val isMember: Boolean,
    /** The elements below this node, each with its own set. */
    public val children: Map<Element, FieldSet>,
) {
    /** Nodes in this tree, this one included. */
    public val size: Int = 1 + children.values.sumOf { it.size }

    /** Whether the set holds nothing. */
    public val isEmpty: Boolean get() = !isMember && children.isEmpty()

    /** One element of a path in a set, as the server writes them. */
    public sealed class Element {
        /** `f:<name>`: a field of a map or a struct. */
        public class Field(public val name: String) : Element() {
            override fun equals(other: Any?): Boolean = other is Field && other.name == name

            override fun hashCode(): Int = name.hashCode()

            override fun toString(): String = "Field(name=$name)"
        }

        /** `k:{...}`: the item of a keyed list whose key fields have these values, `{"name":"web"}`. */
        public class Key(public val fields: JsonObject) : Element() {
            override fun equals(other: Any?): Boolean = other is Key && other.fields == fields

            override fun hashCode(): Int = fields.hashCode()

            override fun toString(): String = "Key(fields=$fields)"
        }

        /** `v:<json>`: the item of a set (a list of distinct scalars) with this value. */
        public class Value(public val value: JsonElement) : Element() {
            override fun equals(other: Any?): Boolean = other is Value && other.value == value

            override fun hashCode(): Int = value.hashCode()

            override fun toString(): String = "Value(value=$value)"
        }

        /** `i:<n>`: the item of a list at this position. */
        public class Index(public val index: Int) : Element() {
            override fun equals(other: Any?): Boolean = other is Index && other.index == index

            override fun hashCode(): Int = index.hashCode()

            override fun toString(): String = "Index(index=$index)"
        }
    }

    /** Every path this set holds as a member, depth first. */
    public fun members(): List<List<Element>> {
        val out = ArrayList<List<Element>>()
        val stack = ArrayList<Pair<FieldSet, List<Element>>>()
        stack.add(this to emptyList())
        while (stack.isNotEmpty()) {
            val (node, prefix) = stack.removeAt(stack.lastIndex)
            if (node.isMember && prefix.isNotEmpty()) out += prefix
            for ((element, child) in node.children.entries.reversed()) stack.add(child to prefix + element)
        }
        return out
    }

    /**
     * How this set alone holds the field at [path] of [obj], or null when it holds nothing of it. [Owner.Coverage.ENCLOSING]
     * here only says that the set holds a field above the path as a member with nothing below it; [ManagedFields.owners]
     * weighs it against the other entries.
     */
    public fun coverage(path: List<PathStep>, obj: KubeObject): Owner.Coverage? = walk(path, obj)?.coverage

    internal class Walk(val coverage: Owner.Coverage, val enclosingDepth: Int?)

    /** [coverage], and for ENCLOSING the number of steps of [path] down to the member that encloses it. */
    internal fun walk(path: List<PathStep>, obj: KubeObject): Walk? {
        var node = this
        var json: JsonElement? = obj.raw
        for ((at, step) in path.withIndex()) {
            val element = resolve(node, step, json) ?: return null
            node = node.children[element] ?: return null
            json = descend(json, step)
            // A member without children that the path goes on below: a value held as a whole, or an empty map.
            if (at < path.lastIndex && node.isMember && node.children.isEmpty()) return Walk(Owner.Coverage.ENCLOSING, at + 1)
        }
        return when {
            node.isMember -> Walk(Owner.Coverage.FIELD, null)
            node.children.isNotEmpty() -> Walk(Owner.Coverage.PART, null)
            else -> null
        }
    }

    /** Whether this set holds anything below the field at [path] of [obj]. */
    internal fun hasNodesBelow(path: List<PathStep>, obj: KubeObject): Boolean {
        var node = this
        var json: JsonElement? = obj.raw
        for (step in path) {
            val element = resolve(node, step, json) ?: return false
            node = node.children[element] ?: return false
            json = descend(json, step)
        }
        return node.children.isNotEmpty()
    }

    /** The key field names of the items of the list at [path] of [obj] this set names by key, or null. See [ManagedFields.listKeys]. */
    public fun listKeys(path: List<PathStep>, obj: KubeObject): List<String>? {
        var node = this
        var json: JsonElement? = obj.raw
        for (step in path) {
            val element = resolve(node, step, json) ?: return null
            node = node.children[element] ?: return null
            json = descend(json, step)
        }
        val names = LinkedHashSet<String>()
        for (element in node.children.keys) if (element is Element.Key) names += element.fields.keys
        return names.takeIf { it.isNotEmpty() }?.toList()
    }

    override fun equals(other: Any?): Boolean = other is FieldSet && other.isMember == isMember && other.children == children

    override fun hashCode(): Int = isMember.hashCode() * 31 + children.hashCode()

    /** The size, not the paths: a key's value is cluster content. */
    override fun toString(): String = "FieldSet($size nodes)"

    public companion object {
        /** The set that holds nothing. */
        public val EMPTY: FieldSet = FieldSet(false, emptyMap())

        /**
         * [path] in the notation of server-side apply's conflicts (`FieldManagerConflict.field`):
         * `.spec.template.spec.containers[name="web"].image`, `[=<value>]` for an item of a set, `[3]` for a position.
         * It matches the server's text (`Path.String()` of structured-merge-diff) for fields and for keys and values
         * that are strings, numbers or booleans written the way the server writes them; for other values (an object
         * or a list in a key, a number the server spells differently) the two may differ, so compare such paths as
         * elements, not as text.
         */
        public fun format(path: List<Element>): String = buildString {
            for (element in path) {
                when (element) {
                    is Element.Field -> append('.').append(element.name)
                    is Element.Key -> element.fields.entries.joinTo(this, ",", "[", "]") { (name, value) -> "$name=$value" }
                    is Element.Value -> append("[=").append(element.value.toString()).append(']')
                    is Element.Index -> append('[').append(element.index).append(']')
                }
            }
        }

        /** The element of [node] that [step] names, reading the item at an index from [json] to find its key or value. */
        private fun resolve(node: FieldSet, step: PathStep, json: JsonElement?): Element? = when (step) {
            is PathStep.Field -> Element.Field(step.name)
            is PathStep.Index -> {
                val byIndex = Element.Index(step.index)
                if (byIndex in node.children) {
                    byIndex
                } else {
                    val item = (json as? JsonArray)?.getOrNull(step.index)
                    item?.let { found -> node.children.keys.firstOrNull { it.names(found) } }
                }
            }
        }

        private fun Element.names(item: JsonElement): Boolean = when (this) {
            is Element.Key -> item is JsonObject && fields.all { (name, value) -> item[name] == value }
            is Element.Value -> item == value
            else -> false
        }

        private fun descend(json: JsonElement?, step: PathStep): JsonElement? = when (step) {
            is PathStep.Field -> (json as? JsonObject)?.get(step.name)
            is PathStep.Index -> (json as? JsonArray)?.getOrNull(step.index)
        }
    }
}

/**
 * Reads one `fieldsV1` tree into a [FieldSet], or null when it is malformed or over the limits, charging every node to
 * the object's [budget]. Never throws; recursion is bounded by [ManagedFields.MAX_DEPTH].
 */
private class FieldSetReader(private val budget: IntArray) {
    fun read(raw: JsonElement): FieldSet? {
        val root = raw as? JsonObject ?: return null
        // An empty set at the root owns nothing; below the root an empty object is a member.
        if (root.isEmpty()) return FieldSet.EMPTY.takeIf { --budget[0] >= 0 }
        return node(root, depth = 0)
    }

    private fun node(json: JsonObject, depth: Int): FieldSet? {
        if (depth > ManagedFields.MAX_DEPTH) return null
        if (--budget[0] < 0) return null
        if (json.isEmpty()) return FieldSet(isMember = true, children = emptyMap())
        var member = false
        val children = LinkedHashMap<FieldSet.Element, FieldSet>()
        for ((key, value) in json) {
            val child = value as? JsonObject ?: return null
            if (key == ".") {
                if (child.isNotEmpty()) return null
                member = true
                continue
            }
            val element = element(key) ?: return null
            if (element in children) return null
            children[element] = node(child, depth + 1) ?: return null
        }
        return FieldSet(member, children)
    }

    private fun element(key: String): FieldSet.Element? {
        if (key.length > ManagedFields.MAX_ELEMENT_CHARS || key.length < 2 || key[1] != ':') return null
        val rest = key.substring(2)
        return when (key[0]) {
            'f' -> FieldSet.Element.Field(rest)
            'k' -> (json(rest) as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { FieldSet.Element.Key(it) }
            'v' -> json(rest)?.let { FieldSet.Element.Value(it) }
            'i' -> rest.takeIf { it.isNotEmpty() && it.length <= MAX_INDEX_DIGITS && it.all { c -> c in '0'..'9' } }
                ?.toIntOrNull()?.let { FieldSet.Element.Index(it) }
            else -> null
        }
    }

    /** A small JSON value of a `k:` or `v:` element, or null when it does not parse or the limits cut it. */
    private fun json(text: String): JsonElement? {
        val parsed = try {
            KubeJson.parse(text, ELEMENT_LIMITS, what = "managed field")
        } catch (e: KubeException.Decode) {
            return null
        }
        return parsed.element.takeUnless { parsed.truncated }
    }

    private companion object {
        val ELEMENT_LIMITS = JsonLimits(maxDepth = 8, maxElements = 256)
        const val MAX_INDEX_DIGITS = 9
    }
}
