package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject

/**
 * One event of a watch. [T] is [KubeObject] for object watches and [TableRow] for Table watches.
 *
 * There is no error case: an `ERROR` frame ends the watch flow with [KubeException.Api] (see
 * [WatchEvents.parseLine]). Unknown event types are skipped.
 */
public sealed interface WatchEvent<out T> {
    /** An object was created, or is part of the initial state of a watch. */
    public data class Added<out T>(val obj: T) : WatchEvent<T>

    /** An object changed. */
    public data class Modified<out T>(val obj: T) : WatchEvent<T>

    /** An object was deleted. [obj] is its last state. */
    public data class Deleted<out T>(val obj: T) : WatchEvent<T>

    /**
     * Carries only a resource version, so a client can resume without replaying events.
     *
     * [initialEventsEnd] is true for the bookmark that closes the initial events of a watch with
     * `sendInitialEvents=true` (annotation `k8s.io/initial-events-end`). The state before it is the complete
     * list; [resourceVersion] is the version to resume from.
     */
    public data class Bookmark(val resourceVersion: String, val initialEventsEnd: Boolean = false) : WatchEvent<Nothing>
}

/** What one line of a watch stream decodes to. */
public sealed interface WatchFrame<out T> {
    /** A usable event. */
    public data class Event<out T>(val event: WatchEvent<T>) : WatchFrame<T>

    /** The server ended the watch with an error, for example `410 Gone`. The watch flow fails with [KubeException.Api]. */
    public data class Error(val status: KubeStatus) : WatchFrame<Nothing>

    /** A frame of unknown type or without an object. Ignored, never fatal. [type] is the raw type, if any. */
    public data class Skipped(val type: String?) : WatchFrame<Nothing>
}

/** Parses the newline-delimited JSON frames of an object watch. */
public object WatchEvents {
    /** Annotation on the bookmark that ends the initial events of a `sendInitialEvents` watch. */
    public const val INITIAL_EVENTS_END_ANNOTATION: String = "k8s.io/initial-events-end"

    /**
     * Parses one frame. Unknown types and frames without an object become [WatchFrame.Skipped]. A line that is
     * not JSON at all means the stream is broken and throws [KubeException.Decode].
     */
    public fun parseLine(line: String, limits: JsonLimits = JsonLimits()): WatchFrame<KubeObject> {
        val parsed = KubeJson.parse(line, limits, what = "watch frame")
        val frame = parsed.element as? JsonObject ?: return WatchFrame.Skipped(null)
        val type = frame.string("type")
        val payload = frame.obj("object") ?: return WatchFrame.Skipped(type)
        return decode(type, payload) { KubeObject(it, parsed.truncated) }
    }

    /**
     * Turns a parsed frame into an event, throwing [KubeException.Api] for `ERROR` and returning null for
     * frames to skip. This is what the watch flow of a client does for each line.
     */
    public fun <T> eventOrThrow(frame: WatchFrame<T>): WatchEvent<T>? = when (frame) {
        is WatchFrame.Event -> frame.event
        is WatchFrame.Error -> throw KubeException.Api.fromWatchError(frame.status)
        is WatchFrame.Skipped -> null
    }

    internal inline fun <T> decode(
        type: String?,
        payload: JsonObject,
        wrap: (JsonObject) -> T,
    ): WatchFrame<T> = when (type) {
        "ADDED" -> WatchFrame.Event(WatchEvent.Added(wrap(payload)))
        "MODIFIED" -> WatchFrame.Event(WatchEvent.Modified(wrap(payload)))
        "DELETED" -> WatchFrame.Event(WatchEvent.Deleted(wrap(payload)))
        "BOOKMARK" -> bookmark(payload)
        "ERROR" -> WatchFrame.Error(KubeStatus.fromJson(payload))
        else -> WatchFrame.Skipped(type)
    }

    internal fun bookmark(payload: JsonObject): WatchFrame<Nothing> {
        val metadata = payload.obj("metadata")
        val version = metadata?.string("resourceVersion")?.takeIf { it.isNotEmpty() } ?: return WatchFrame.Skipped("BOOKMARK")
        val end = metadata.obj("annotations")?.string(INITIAL_EVENTS_END_ANNOTATION) == "true"
        return WatchFrame.Event(WatchEvent.Bookmark(version, initialEventsEnd = end))
    }
}
