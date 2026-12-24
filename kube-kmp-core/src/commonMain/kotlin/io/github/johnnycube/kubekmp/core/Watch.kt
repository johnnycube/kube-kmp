package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject

/**
 * One event of a watch. [T] is [KubeObject] for object watches and [TableRow] for Table watches.
 *
 * There is no error case: an `ERROR` event of the server ends the watch flow with [KubeException.Api]. Event types
 * the client does not know are skipped. New kinds may be added; keep an `else` branch.
 */
public sealed interface WatchEvent<out T> {
    /** An object was created, or is part of the initial state of a watch. */
    public class Added<out T>(public val obj: T) : WatchEvent<T> {
        override fun equals(other: Any?): Boolean = other is Added<*> && other.obj == obj

        override fun hashCode(): Int = obj.hashCode()

        override fun toString(): String = "Added(obj=$obj)"
    }

    /** An object changed. */
    public class Modified<out T>(public val obj: T) : WatchEvent<T> {
        override fun equals(other: Any?): Boolean = other is Modified<*> && other.obj == obj

        override fun hashCode(): Int = obj.hashCode()

        override fun toString(): String = "Modified(obj=$obj)"
    }

    /** An object was deleted. [obj] is its last state. */
    public class Deleted<out T>(public val obj: T) : WatchEvent<T> {
        override fun equals(other: Any?): Boolean = other is Deleted<*> && other.obj == obj

        override fun hashCode(): Int = obj.hashCode()

        override fun toString(): String = "Deleted(obj=$obj)"
    }

    /**
     * Carries only a resource version, so a client can resume without replaying events.
     *
     * [initialEventsEnd] is true for the bookmark that closes the initial events of a watch with
     * `sendInitialEvents=true` (annotation `k8s.io/initial-events-end`). The state before it is the complete
     * list; [resourceVersion] is the version to resume from.
     */
    public class Bookmark(public val resourceVersion: String, public val initialEventsEnd: Boolean = false) : WatchEvent<Nothing> {
        override fun equals(other: Any?): Boolean = other is Bookmark &&
            other.resourceVersion == resourceVersion &&
            other.initialEventsEnd == initialEventsEnd

        override fun hashCode(): Int {
            var result = resourceVersion.hashCode()
            result = 31 * result + initialEventsEnd.hashCode()
            return result
        }

        override fun toString(): String = "Bookmark(resourceVersion=$resourceVersion, initialEventsEnd=$initialEventsEnd)"
    }
}

/** What one line of a watch stream decodes to. Shared plumbing: a client shows [WatchEvent] only. */
@InternalKubeKmpApi
public sealed interface WatchFrame<out T> {
    /** A usable event. */
    @InternalKubeKmpApi
    public class Event<out T>(public val event: WatchEvent<T>) : WatchFrame<T> {
        override fun equals(other: Any?): Boolean = other is Event<*> && other.event == event

        override fun hashCode(): Int = event.hashCode()

        override fun toString(): String = "Event(event=$event)"
    }

    /** The server ended the watch with an error, for example `410 Gone`. The watch flow fails with [KubeException.Api]. */
    @InternalKubeKmpApi
    public class Error(public val status: KubeStatus) : WatchFrame<Nothing> {
        override fun equals(other: Any?): Boolean = other is Error && other.status == status

        override fun hashCode(): Int = status.hashCode()

        override fun toString(): String = "Error(status=$status)"
    }

    /** A frame of unknown type or without an object. Ignored, never fatal. [type] is the raw type, if any. */
    @InternalKubeKmpApi
    public class Skipped(public val type: String?) : WatchFrame<Nothing> {
        override fun equals(other: Any?): Boolean = other is Skipped && other.type == type

        override fun hashCode(): Int = type.hashCode()

        override fun toString(): String = "Skipped(type=$type)"
    }
}

/** Parses the newline-delimited JSON frames of an object watch. Shared plumbing for the engines. */
@InternalKubeKmpApi
public object WatchEvents {
    /** Annotation on the bookmark that ends the initial events of a `sendInitialEvents` watch. */
    public const val INITIAL_EVENTS_END_ANNOTATION: String = "k8s.io/initial-events-end"

    /**
     * Parses one frame. Unknown types and frames without an object become [WatchFrame.Skipped]. A line that is
     * not JSON, or exceeds [limits], means the stream is broken and throws [KubeException.Decode].
     */
    public fun parseLine(line: String, limits: JsonLimits = JsonLimits()): WatchFrame<KubeObject> {
        val frame = KubeJson.parse(line, limits, what = "watch frame") as? JsonObject ?: return WatchFrame.Skipped(null)
        val type = frame.string("type")
        val payload = frame.obj("object") ?: return WatchFrame.Skipped(type)
        return decode(type, payload) { KubeObject(it) }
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
