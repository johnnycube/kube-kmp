package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi

// One options object per verb. New server parameters become new properties with defaults, so the
// signatures of KubeClient stay stable. Before 1.0 these are data classes; binary compatibility of their
// generated members is not promised yet.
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
public data class WatchOptions(
    /** Label selector. */
    val labelSelector: String? = null,
    /** Field selector. */
    val fieldSelector: String? = null,
    /** Version to start after: usually the list's resource version or the last event's. */
    val resourceVersion: String? = null,
    /** Only [ResourceVersionMatch.NOT_OLDER_THAN], and only together with [sendInitialEvents]. */
    val resourceVersionMatch: ResourceVersionMatch? = null,
    /** Stream the current state first (WatchList). Null leaves the server default. */
    val sendInitialEvents: Boolean? = null,
    /** Ask for periodic bookmarks. On by default: they keep the resume version fresh and the connection alive. */
    val allowWatchBookmarks: Boolean = true,
    /** Server-side end of the watch. */
    val timeoutSeconds: Int? = null,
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

    public companion object {
        /** Options for a WatchList start: current state as events, then the initial-events-end bookmark. */
        public fun initialEvents(labelSelector: String? = null, fieldSelector: String? = null): WatchOptions = WatchOptions(
            labelSelector = labelSelector,
            fieldSelector = fieldSelector,
            resourceVersion = "",
            resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN,
            sendInitialEvents = true,
        )
    }
}

/** Options of Table requests. */
public data class TableOptions(
    /** How much of each object the rows carry. */
    val includeObject: IncludeObject = IncludeObject.METADATA,
) {
    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = listOf("includeObject" to includeObject.value)
}

/** Options of a get call. */
public data class GetOptions(
    /** Resource version to read at; `"0"` allows a cached answer. */
    val resourceVersion: String? = null,
) {
    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList { resourceVersion?.let { add("resourceVersion" to it) } }
}

/** Options of [serverSideApply]. */
public data class ApplyOptions(
    /**
     * Name of this client in `managedFields`. Use one name per actor, for example the app's name. Not empty, at most
     * 128 bytes of UTF-8, printable characters and plain spaces only, not spaces alone; such a name fails here with
     * [IllegalArgumentException] before any request.
     */
    val fieldManager: String,
    /** Take over fields that other managers own instead of failing with a conflict. */
    val force: Boolean = false,
    /** Validate, admit and report conflicts, but do not persist (`dryRun=All`). */
    val dryRun: Boolean = false,
    /** Server-side field validation, see [WriteOptions.fieldValidation]. */
    val fieldValidation: FieldValidation? = null,
) {
    init {
        requireFieldManager(fieldManager)
    }
}
