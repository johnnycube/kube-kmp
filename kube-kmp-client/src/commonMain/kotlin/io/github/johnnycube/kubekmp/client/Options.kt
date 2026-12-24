package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi

// One options object per verb. New server parameters become new properties with defaults, so the
// signatures of KubeClient stay stable. Plain classes, not data classes (docs/decisions/0004-api-that-can-grow.md): a new
// property goes last in the constructor, with a default, and into equals, hashCode and toString.
//
// The options of the writes and of list (ListOptions, WriteOptions, CreateOptions, UpdateOptions, PatchOptions,
// DeleteOptions and what they name) live in kube-kmp-core, in the same package: see WriteOptions.kt there.

/** How much of each object a Table row carries. */
public enum class IncludeObject(
    /** Query value. */
    public val value: String,
) {
    /** No object. Rows cannot be matched to watch events then. */
    NONE("None"),

    /** `PartialObjectMetadata`: name, namespace, uid, resource version, labels. The server default. */
    METADATA("Metadata"),

    /** The full object. Live lists use this and slim it on receipt. */
    OBJECT("Object"),
}

/**
 * Options of a watch call. Separate from [ListOptions] because the two take different parameters.
 *
 * With [sendInitialEvents] the server first sends the current state as `ADDED` events, then a bookmark
 * with `k8s.io/initial-events-end`; this needs [resourceVersionMatch] = [ResourceVersionMatch.NOT_OLDER_THAN]
 * and [allowWatchBookmarks], which the constructor enforces.
 */
public class WatchOptions(
    /** Label selector. */
    public val labelSelector: String? = null,
    /** Field selector. */
    public val fieldSelector: String? = null,
    /** Version to start after: usually the list's resource version or the last event's. */
    public val resourceVersion: String? = null,
    /** Only [ResourceVersionMatch.NOT_OLDER_THAN], and only together with [sendInitialEvents]. */
    public val resourceVersionMatch: ResourceVersionMatch? = null,
    /** Stream the current state first (WatchList). Null leaves the server default. */
    public val sendInitialEvents: Boolean? = null,
    /** Ask for periodic bookmarks. On by default: they keep the resume version fresh and the connection alive. */
    public val allowWatchBookmarks: Boolean = true,
    /** Server-side end of the watch. */
    public val timeoutSeconds: Int? = null,
) {
    init {
        require(resourceVersionMatch != ResourceVersionMatch.EXACT) { "a watch cannot use resourceVersionMatch=Exact" }
        if (sendInitialEvents == true) {
            require(resourceVersionMatch == ResourceVersionMatch.NOT_OLDER_THAN) {
                "sendInitialEvents needs resourceVersionMatch=NotOlderThan"
            }
            require(allowWatchBookmarks) { "sendInitialEvents needs allowWatchBookmarks" }
        }
        require(timeoutSeconds == null || timeoutSeconds > 0) { "timeoutSeconds must be positive" }
    }

    /** Query parameters, including `watch=true`. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList {
        add("watch" to "true")
        labelSelector?.let { add("labelSelector" to it) }
        fieldSelector?.let { add("fieldSelector" to it) }
        resourceVersion?.let { add("resourceVersion" to it) }
        resourceVersionMatch?.let { add("resourceVersionMatch" to it.value) }
        sendInitialEvents?.let { add("sendInitialEvents" to it.toString()) }
        if (allowWatchBookmarks) add("allowWatchBookmarks" to "true")
        timeoutSeconds?.let { add("timeoutSeconds" to it.toString()) }
    }

    override fun equals(other: Any?): Boolean = other is WatchOptions &&
        other.labelSelector == labelSelector &&
        other.fieldSelector == fieldSelector &&
        other.resourceVersion == resourceVersion &&
        other.resourceVersionMatch == resourceVersionMatch &&
        other.sendInitialEvents == sendInitialEvents &&
        other.allowWatchBookmarks == allowWatchBookmarks &&
        other.timeoutSeconds == timeoutSeconds

    override fun hashCode(): Int {
        var result = labelSelector.hashCode()
        result = 31 * result + fieldSelector.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + resourceVersionMatch.hashCode()
        result = 31 * result + sendInitialEvents.hashCode()
        result = 31 * result + allowWatchBookmarks.hashCode()
        result = 31 * result + timeoutSeconds.hashCode()
        return result
    }

    override fun toString(): String = "WatchOptions(labelSelector=$labelSelector, fieldSelector=$fieldSelector, " +
        "resourceVersion=$resourceVersion, resourceVersionMatch=$resourceVersionMatch, sendInitialEvents=$sendInitialEvents, " +
        "allowWatchBookmarks=$allowWatchBookmarks, timeoutSeconds=$timeoutSeconds)"

    public companion object {
        /** Options for a WatchList start: current state as events, then the initial-events-end bookmark. */
        public fun initialEvents(labelSelector: String? = null, fieldSelector: String? = null): WatchOptions =
            initialEvents(labelSelector, fieldSelector, timeoutSeconds = null)

        internal fun initialEvents(labelSelector: String?, fieldSelector: String?, timeoutSeconds: Int?): WatchOptions = WatchOptions(
            labelSelector = labelSelector,
            fieldSelector = fieldSelector,
            resourceVersion = "",
            resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN,
            sendInitialEvents = true,
            timeoutSeconds = timeoutSeconds,
        )
    }
}

/** Options of Table requests; the same default for a list and for a watch. */
public class TableOptions(
    /** How much of each object the rows carry. */
    public val includeObject: IncludeObject = IncludeObject.METADATA,
) {
    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = listOf("includeObject" to includeObject.value)

    override fun equals(other: Any?): Boolean = other is TableOptions && other.includeObject == includeObject

    override fun hashCode(): Int = includeObject.hashCode()

    override fun toString(): String = "TableOptions(includeObject=$includeObject)"
}

/** Options of a get call. */
public class GetOptions(
    /** Resource version to read at; `"0"` allows a cached answer. */
    public val resourceVersion: String? = null,
) {
    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList { resourceVersion?.let { add("resourceVersion" to it) } }

    override fun equals(other: Any?): Boolean = other is GetOptions && other.resourceVersion == resourceVersion

    override fun hashCode(): Int = resourceVersion.hashCode()

    override fun toString(): String = "GetOptions(resourceVersion=$resourceVersion)"
}

/**
 * Options of [serverSideApply]. The dry run comes before `force`, as in every other options class of a write; pass both
 * by name.
 */
public class ApplyOptions(
    /**
     * Name of this client in `managedFields`. Use one name per actor, for example the app's name. Not empty, at most
     * 128 bytes of UTF-8, printable characters and plain spaces only, not spaces alone; such a name fails here with
     * [IllegalArgumentException] before any request.
     */
    public val fieldManager: String,
    /** Validate, admit and report conflicts, but do not persist (`dryRun=All`). */
    public val dryRun: Boolean = false,
    /** Take over fields that other managers own instead of failing with a conflict. */
    public val force: Boolean = false,
    /** Server-side field validation, see [WriteOptions.fieldValidation]. */
    public val fieldValidation: FieldValidation? = null,
) {
    init {
        requireFieldManager(fieldManager)
    }

    override fun equals(other: Any?): Boolean = other is ApplyOptions &&
        other.fieldManager == fieldManager &&
        other.dryRun == dryRun &&
        other.force == force &&
        other.fieldValidation == fieldValidation

    override fun hashCode(): Int {
        var result = fieldManager.hashCode()
        result = 31 * result + dryRun.hashCode()
        result = 31 * result + force.hashCode()
        result = 31 * result + fieldValidation.hashCode()
        return result
    }

    override fun toString(): String = "ApplyOptions(fieldManager=$fieldManager, dryRun=$dryRun, force=$force, " +
        "fieldValidation=$fieldValidation)"
}
