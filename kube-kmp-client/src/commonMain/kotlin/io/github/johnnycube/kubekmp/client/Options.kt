package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// One options object per verb. New server parameters become new properties with defaults, so the
// signatures of KubeClient stay stable. Before 1.0 these are data classes; binary compatibility of their
// generated members is not promised yet.

/** How a list or watch interprets [ListOptions.resourceVersion] / [WatchOptions.resourceVersion]. */
public enum class ResourceVersionMatch(
    /** Query value. */
    public val value: String,
) {
    /** Data at least as new as the given version. */
    NOT_OLDER_THAN("NotOlderThan"),

    /** Data at exactly the given version. List only. */
    EXACT("Exact"),
}

/** Server-side field validation of writes. */
public enum class FieldValidation(
    /** Query value. */
    public val value: String,
) {
    /** Drop unknown and duplicate fields silently. */
    IGNORE("Ignore"),

    /** Accept, but return warnings. The server default. */
    WARN("Warn"),

    /** Reject unknown and duplicate fields. */
    STRICT("Strict"),
}

/** What happens to dependents when an object is deleted. */
public enum class PropagationPolicy(
    /** Body value. */
    public val value: String,
) {
    /** Delete dependents first, then the object. */
    FOREGROUND("Foreground"),

    /** Delete the object now, dependents in the background. */
    BACKGROUND("Background"),

    /** Keep dependents. */
    ORPHAN("Orphan"),
}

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

/** Options of a list call. */
public data class ListOptions(
    /** Label selector, for example `app=api,tier!=db`. */
    val labelSelector: String? = null,
    /** Field selector, for example `status.phase=Running`. */
    val fieldSelector: String? = null,
    /** Page size. Defaults to [KubeLimits.DEFAULT_PAGE_LIMIT] so a list never pulls an unbounded answer. Null asks for everything. */
    val limit: Int? = KubeLimits.DEFAULT_PAGE_LIMIT,
    /** Continue token of the previous page. */
    val continueToken: String? = null,
    /** Resource version to read at; `"0"` allows a cached answer. */
    val resourceVersion: String? = null,
    /** How to interpret [resourceVersion]. Requires [resourceVersion]. */
    val resourceVersionMatch: ResourceVersionMatch? = null,
    /** Server-side timeout of the call. */
    val timeoutSeconds: Int? = null,
) {
    init {
        require(limit == null || limit > 0) { "limit must be positive" }
        require(resourceVersionMatch == null || resourceVersion != null) { "resourceVersionMatch needs a resourceVersion" }
        require(!(continueToken != null && resourceVersionMatch != null)) { "a continued list keeps the version of its first page" }
    }

    /** The next page: the same options with [token] as continue token. */
    public fun nextPage(token: String): ListOptions = copy(continueToken = token, resourceVersion = null, resourceVersionMatch = null)

    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList {
        labelSelector?.let { add("labelSelector" to it) }
        fieldSelector?.let { add("fieldSelector" to it) }
        limit?.let { add("limit" to it.toString()) }
        continueToken?.let { add("continue" to it) }
        resourceVersion?.let { add("resourceVersion" to it) }
        resourceVersionMatch?.let { add("resourceVersionMatch" to it.value) }
        timeoutSeconds?.let { add("timeoutSeconds" to it.toString()) }
    }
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

/**
 * Options shared by create, update and patch.
 *
 * With [dryRun] the server runs the whole request, including defaulting, validation and admission, and returns
 * the object it would have stored, without storing it: the call fails with the same errors as the real one and
 * its result is what to compare with the live object. Dry run needs the same permission as the write itself.
 */
public data class WriteOptions(
    /** Validate and admit, but do not persist (`dryRun=All`). */
    val dryRun: Boolean = false,
    /**
     * Name of this client in `managedFields`, see [ApplyOptions.fieldManager] for what a name may be. Required for
     * server-side apply. For the other writes the server falls back to the `User-Agent`, up to its first `/`
     * (`kube-kmp` for `kube-kmp/<version>`; observed on Kubernetes 1.37).
     */
    val fieldManager: String? = null,
    /**
     * What the server does with fields the kind does not have, and with duplicates. Null leaves the server default,
     * [FieldValidation.WARN]: the write succeeds, the field is dropped, and the server says so in a `Warning`
     * header, which this client does not surface. [FieldValidation.IGNORE] drops it without the warning.
     *
     * [FieldValidation.STRICT] fails the write. Observed on Kubernetes 1.37, with a message that names the field
     * (`strict decoding error: unknown field "spec.bogus"`):
     * - create and update: 400 `BadRequest`, without details;
     * - the JSON, merge and strategic merge patches: 422 `Invalid` with one `FieldValueInvalid` cause whose field is
     *   `patch`, not the offending field. For a JSON or merge patch the message quotes the whole patched object,
     *   for a strategic merge patch the patch: do not show or log that message for a Secret.
     *
     * A server-side apply refuses unknown fields whatever this says, see [KubeException.Api.isApplySchemaError].
     */
    val fieldValidation: FieldValidation? = null,
) {
    init {
        fieldManager?.let { requireFieldManager(it) }
    }

    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = buildList {
        if (dryRun) add("dryRun" to "All")
        fieldManager?.let { add("fieldManager" to it) }
        fieldValidation?.let { add("fieldValidation" to it.value) }
    }
}

/** Refuses to write an object that the JSON limits cut when it was read. */
internal fun requireComplete(obj: KubeObject) {
    require(!obj.truncated) {
        "The object is truncated: parts of it were cut by the JSON limits when it was read, and writing it would delete them. " +
            "Read it again with limits that fit it."
    }
}

private const val MAX_FIELD_MANAGER_BYTES = 128

/**
 * Refuses a field manager name the server would refuse, before the request. It follows what a Kubernetes 1.37
 * server answered when asked: a name is not empty, at most 128 bytes of UTF-8, and made of letters, marks, numbers,
 * punctuation, symbols and the plain space. Tabs, line breaks, no-break and zero-width spaces and other control or
 * format characters are refused. Characters outside the Basic Multilingual Plane are let through as they are, since
 * common code cannot classify them; the server has the last word in any case, with a 422.
 *
 * One rule is stricter than the server's: a name of spaces only is refused, as it always was here. The server takes
 * it, and nobody means it.
 */
internal fun requireFieldManager(name: String) {
    require(name.isNotBlank()) { "fieldManager must not be blank" }
    require(name.encodeToByteArray().size <= MAX_FIELD_MANAGER_BYTES) { "fieldManager must not be longer than 128 bytes of UTF-8" }
    for (index in name.indices) {
        val char = name[index]
        val allowed = when {
            char.isHighSurrogate() -> index + 1 < name.length && name[index + 1].isLowSurrogate()
            char.isLowSurrogate() -> index > 0 && name[index - 1].isHighSurrogate()
            else -> char == ' ' || char.category in PRINTABLE
        }
        require(allowed) { "fieldManager must be printable: character at position $index is not" }
    }
}

// Go's unicode.IsPrint, which the server uses: letters, marks, numbers, punctuation, symbols, and the ASCII space.
private val PRINTABLE = setOf(
    CharCategory.UPPERCASE_LETTER,
    CharCategory.LOWERCASE_LETTER,
    CharCategory.TITLECASE_LETTER,
    CharCategory.MODIFIER_LETTER,
    CharCategory.OTHER_LETTER,
    CharCategory.NON_SPACING_MARK,
    CharCategory.ENCLOSING_MARK,
    CharCategory.COMBINING_SPACING_MARK,
    CharCategory.DECIMAL_DIGIT_NUMBER,
    CharCategory.LETTER_NUMBER,
    CharCategory.OTHER_NUMBER,
    CharCategory.CONNECTOR_PUNCTUATION,
    CharCategory.DASH_PUNCTUATION,
    CharCategory.START_PUNCTUATION,
    CharCategory.END_PUNCTUATION,
    CharCategory.INITIAL_QUOTE_PUNCTUATION,
    CharCategory.FINAL_QUOTE_PUNCTUATION,
    CharCategory.OTHER_PUNCTUATION,
    CharCategory.MATH_SYMBOL,
    CharCategory.CURRENCY_SYMBOL,
    CharCategory.MODIFIER_SYMBOL,
    CharCategory.OTHER_SYMBOL,
)

/** Options of a create call. */
public data class CreateOptions(
    /** Dry run, field manager and validation. */
    val write: WriteOptions = WriteOptions(),
)

/** Options of an update (PUT) call. The object's `metadata.resourceVersion` makes it a compare-and-swap. */
public data class UpdateOptions(
    /** Dry run, field manager and validation. */
    val write: WriteOptions = WriteOptions(),
)

/** Options of a patch call. For [Patch.Apply] the field manager comes from the patch itself. */
public data class PatchOptions(
    /** Dry run, field manager and validation. */
    val write: WriteOptions = WriteOptions(),
)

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

/**
 * Preconditions of a delete: it fails with a 409 ([KubeException.Api.isConflict], no causes) unless the object
 * still has this uid and resource version.
 */
public data class Preconditions(
    /** Expected uid, so a recreated object with the same name is not deleted by mistake. */
    val uid: String? = null,
    /** Expected resource version, so an object that changed since it was shown is not deleted. */
    val resourceVersion: String? = null,
)

/** Options of delete and delete collection. Sent as a `DeleteOptions` body. */
public data class DeleteOptions(
    /**
     * Grace period in seconds; 0 deletes immediately. Null uses the object's default, 30 seconds for a pod. A pod
     * comes back as [DeleteResult.Object] whatever the grace period is, see there.
     */
    val gracePeriodSeconds: Long? = null,
    /**
     * What happens to dependents, the objects whose owner reference names the deleted one. Null leaves it to the
     * resource's default, and that is not the same everywhere: a `batch/v1` Job deleted without a policy keeps its
     * pods, orphaned (observed on Kubernetes 1.37; the server says so in a warning header, which this client does not
     * surface). Always pass a policy, as kubectl does with [PropagationPolicy.BACKGROUND].
     */
    val propagationPolicy: PropagationPolicy? = null,
    /** Preconditions. */
    val preconditions: Preconditions? = null,
    /**
     * Run the delete without deleting. Sent as `dryRun: ["All"]` in the body and as `dryRun=All` in the query. A
     * Kubernetes 1.37 server reads the options of a delete from the body when there is one and from the query only
     * when there is none, so the body is what counts there; the query covers a server or proxy that drops the body
     * of a DELETE. The answer has the shape of the real one, see [DeleteResult]; a delete collection returns the
     * objects it would delete.
     */
    val dryRun: Boolean = false,
) {
    init {
        require(gracePeriodSeconds == null || gracePeriodSeconds >= 0) { "gracePeriodSeconds must not be negative" }
    }

    /**
     * The query parameters: `dryRun=All` for a dry run, nothing else. The options travel in the body, but a body on
     * a DELETE is the one part of a request that an engine or a proxy may drop, and a dry run that loses its body
     * would be a real delete. The server reads `dryRun` from the query too. Shared plumbing for the engines.
     */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = if (dryRun) listOf("dryRun" to "All") else emptyList()

    /** The `DeleteOptions` body. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toBody(): JsonObject = buildJsonObject {
        put("kind", "DeleteOptions")
        put("apiVersion", "v1")
        gracePeriodSeconds?.let { put("gracePeriodSeconds", it) }
        propagationPolicy?.let { put("propagationPolicy", it.value) }
        preconditions?.let { pre ->
            put(
                "preconditions",
                buildJsonObject {
                    pre.uid?.let { put("uid", it) }
                    pre.resourceVersion?.let { put("resourceVersion", it) }
                },
            )
        }
        if (dryRun) put("dryRun", JsonArray(listOf(JsonPrimitive("All"))))
    }
}
