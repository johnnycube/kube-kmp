package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** One line of a watch stream. */
public sealed interface WatchEvent {
    public data class Added(val obj: KubeObject) : WatchEvent
    public data class Modified(val obj: KubeObject) : WatchEvent
    public data class Deleted(val obj: KubeObject) : WatchEvent

    /** Carries only a resource version, so a client can resume without replaying events. */
    public data class Bookmark(val resourceVersion: String) : WatchEvent

    /** The server ended the watch with an error, for example `410 Gone`. */
    public data class Error(val status: KubeStatus) : WatchEvent
}

public object WatchEvents {
    private val json = Json { ignoreUnknownKeys = true }

    /** Parses one newline-delimited JSON frame of a watch response. */
    public fun parseLine(line: String): WatchEvent {
        val frame = json.parseToJsonElement(line)
        require(frame is JsonObject) { "A watch frame must be a JSON object" }
        val type = frame.string("type") ?: throw IllegalArgumentException("Watch frame without type")
        val payload = frame.obj("object") ?: throw IllegalArgumentException("Watch frame without object")
        return when (type) {
            "ADDED" -> WatchEvent.Added(KubeObject(payload))
            "MODIFIED" -> WatchEvent.Modified(KubeObject(payload))
            "DELETED" -> WatchEvent.Deleted(KubeObject(payload))
            "BOOKMARK" -> WatchEvent.Bookmark(KubeObject(payload).resourceVersion.orEmpty())
            "ERROR" -> WatchEvent.Error(KubeStatus.fromJson(payload))
            else -> throw IllegalArgumentException("Unknown watch event type: $type")
        }
    }
}

/**
 * The local copy of one resource collection, kept current by a list followed by a watch.
 *
 * It is a plain data structure without concurrency of its own. The informer that owns it
 * applies events from a single coroutine and publishes [snapshot] after each change.
 */
public class ResourceStore {
    private val objects = LinkedHashMap<String, KubeObject>()

    /** The resource version to resume a watch from. */
    public var resourceVersion: String? = null
        private set

    public val size: Int get() = objects.size

    /** Replaces the whole content with the result of a list call. */
    public fun replace(items: List<KubeObject>, listResourceVersion: String?) {
        objects.clear()
        for (item in items) objects[item.key] = item
        resourceVersion = listResourceVersion
    }

    /**
     * Applies one watch event. Returns true when the visible content changed.
     * [WatchEvent.Error] is not handled here. The informer decides whether to list again.
     */
    public fun apply(event: WatchEvent): Boolean = when (event) {
        is WatchEvent.Added -> put(event.obj)
        is WatchEvent.Modified -> put(event.obj)
        is WatchEvent.Deleted -> {
            event.obj.resourceVersion?.let { resourceVersion = it }
            objects.remove(event.obj.key) != null
        }
        is WatchEvent.Bookmark -> {
            if (event.resourceVersion.isNotEmpty()) resourceVersion = event.resourceVersion
            false
        }
        is WatchEvent.Error -> false
    }

    public operator fun get(key: String): KubeObject? = objects[key]

    /** An immutable copy in insertion order. */
    public fun snapshot(): List<KubeObject> = objects.values.toList()

    private fun put(obj: KubeObject): Boolean {
        obj.resourceVersion?.let { resourceVersion = it }
        val previous = objects.put(obj.key, obj)
        return previous != obj
    }
}
