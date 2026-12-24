package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The options of the verbs that change a cluster, and the list options a delete collection takes, with everything
// they name. They live in kube-kmp-core under the package of kube-kmp-client, so every import stays as it was: the
// writer interface of kube-kmp-writes names them, and kube-kmp-client depends on kube-kmp-writes, so they cannot stay
// in kube-kmp-client. The options of the reads and of server-side apply stay there, in Options.kt. This file has its
// own name so that its JVM facade class does not collide with one of kube-kmp-client.
//
// One options object per verb. New server parameters become new properties with defaults, so the signatures of
// KubeClient stay stable. Plain classes, not data classes (docs/decisions/0004-api-that-can-grow.md): a new property goes
// last in the constructor, with a default, and into equals, hashCode and toString.

/**
 * How a list or watch interprets [ListOptions.resourceVersion] / [WatchOptions.resourceVersion]. New ways may be added;
 * keep an `else` branch.
 */
public enum class ResourceVersionMatch(
    /** Query value. */
    public val value: String,
) {
    /** Data at least as new as the given version. */
    NOT_OLDER_THAN("NotOlderThan"),

    /** Data at exactly the given version. List only. */
    EXACT("Exact"),
}

/** Server-side field validation of writes. New levels may be added; keep an `else` branch. */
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

/** What happens to dependents when an object is deleted. New policies may be added; keep an `else` branch. */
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

/** Options of a list call. */
public class ListOptions(
    /** Label selector, for example `app=api,tier!=db`. */
    public val labelSelector: String? = null,
    /** Field selector, for example `status.phase=Running`. */
    public val fieldSelector: String? = null,
    /** Page size. Defaults to [KubeLimits.DEFAULT_PAGE_LIMIT] so a list never pulls an unbounded answer. Null asks for everything. */
    public val limit: Int? = KubeLimits.DEFAULT_PAGE_LIMIT,
    /** Continue token of the previous page. */
    public val continueToken: String? = null,
    /** Resource version to read at; `"0"` allows a cached answer. */
    public val resourceVersion: String? = null,
    /** How to interpret [resourceVersion]. Requires [resourceVersion]. */
    public val resourceVersionMatch: ResourceVersionMatch? = null,
    /** Server-side timeout of the call. */
    public val timeoutSeconds: Int? = null,
    /**
     * Largest body read of one page, of `list` and `listTable`, or of an error; null for the client's
     * `TransportLimits.maxBodyBytes`. Never above the client's limit: the smaller of the two applies. A larger page fails
     * with `ResponseTooLarge` (`KubeException.Transport`) before it is read whole; a smaller [limit] is the way to read
     * the collection anyway. Carried to the next page by [nextPage]. Not used by a delete of a collection: its answer
     * comes after the delete, and failing on it would hide that the objects are gone.
     */
    public val maxBodyBytes: Long? = null,
) {
    init {
        require(limit == null || limit > 0) { "limit must be positive" }
        require(maxBodyBytes == null || maxBodyBytes in 1..KubeLimits.MAX_BODY_BYTES) {
            "maxBodyBytes must be from 1 to ${KubeLimits.MAX_BODY_BYTES}"
        }
        require(resourceVersionMatch == null || resourceVersion != null) { "resourceVersionMatch needs a resourceVersion" }
        require(!(continueToken != null && resourceVersionMatch != null)) { "a continued list keeps the version of its first page" }
    }

    /** The next page: the same options with [token] as continue token. */
    public fun nextPage(token: String): ListOptions =
        ListOptions(
            labelSelector = labelSelector,
            fieldSelector = fieldSelector,
            limit = limit,
            continueToken = token,
            resourceVersion = null,
            resourceVersionMatch = null,
            timeoutSeconds = timeoutSeconds,
            maxBodyBytes = maxBodyBytes,
        )

    /**
     * The same options without page size, continue token and [maxBodyBytes]: what a delete collection sends. Shared
     * plumbing.
     */
    @InternalKubeKmpApi
    public fun withoutPaging(): ListOptions =
        ListOptions(
            labelSelector = labelSelector,
            fieldSelector = fieldSelector,
            limit = null,
            continueToken = null,
            resourceVersion = resourceVersion,
            resourceVersionMatch = resourceVersionMatch,
            timeoutSeconds = timeoutSeconds,
        )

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

    override fun equals(other: Any?): Boolean = other is ListOptions &&
        other.labelSelector == labelSelector &&
        other.fieldSelector == fieldSelector &&
        other.limit == limit &&
        other.continueToken == continueToken &&
        other.resourceVersion == resourceVersion &&
        other.resourceVersionMatch == resourceVersionMatch &&
        other.timeoutSeconds == timeoutSeconds &&
        other.maxBodyBytes == maxBodyBytes

    override fun hashCode(): Int {
        var result = labelSelector.hashCode()
        result = 31 * result + fieldSelector.hashCode()
        result = 31 * result + limit.hashCode()
        result = 31 * result + continueToken.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + resourceVersionMatch.hashCode()
        result = 31 * result + timeoutSeconds.hashCode()
        result = 31 * result + maxBodyBytes.hashCode()
        return result
    }

    override fun toString(): String = "ListOptions(labelSelector=$labelSelector, fieldSelector=$fieldSelector, limit=$limit, " +
        "continueToken=$continueToken, resourceVersion=$resourceVersion, resourceVersionMatch=$resourceVersionMatch, " +
        "timeoutSeconds=$timeoutSeconds, maxBodyBytes=$maxBodyBytes)"
}

/**
 * Options shared by create, update and patch.
 *
 * With [dryRun] the server runs the whole request, including defaulting, validation and admission, and returns
 * the object it would have stored, without storing it: the call fails with the same errors as the real one and
 * its result is what to compare with the live object. Dry run needs the same permission as the write itself.
 */
public class WriteOptions(
    /** Validate and admit, but do not persist (`dryRun=All`). */
    public val dryRun: Boolean = false,
    /**
     * Name of this client in `managedFields`, see [ApplyOptions.fieldManager] for what a name may be. Null takes the
     * client's `defaultFieldManager`; without one the server falls back to the `User-Agent`, up to its first `/`
     * (`kube-kmp` for `kube-kmp/<version>`; observed on Kubernetes 1.37).
     *
     * A server-side apply names its manager itself ([ApplyOptions.fieldManager], [Patch.Apply.fieldManager]), and
     * neither this nor the client's default stands in for it: a manager of an apply owns fields, so it is named where
     * the apply is made. A different name here fails such a patch before the request.
     */
    public val fieldManager: String? = null,
    /**
     * What the server does with fields the kind does not have, and with duplicates. Null leaves the server default,
     * [FieldValidation.WARN]: the write succeeds, the field is dropped, and the server says so in a `Warning`
     * header, which a `collectWarnings` around the call receives. [FieldValidation.IGNORE] drops it without the
     * warning.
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
    public val fieldValidation: FieldValidation? = null,
) {
    init {
        fieldManager?.let { requireFieldManager(it) }
    }

    /** Query parameters. Shared plumbing for the engines. */
    @InternalKubeKmpApi
    public fun toQuery(): List<Pair<String, String>> = toQuery(fieldManager)

    /**
     * Query parameters with [fieldManager] in place of this one's: the client's default, or the one of an apply. A name the
     * server would refuse fails here, as in the constructor.
     */
    @InternalKubeKmpApi
    public fun toQuery(fieldManager: String?): List<Pair<String, String>> = buildList {
        if (dryRun) add("dryRun" to "All")
        fieldManager?.let {
            requireFieldManager(it)
            add("fieldManager" to it)
        }
        fieldValidation?.let { add("fieldValidation" to it.value) }
    }

    override fun equals(other: Any?): Boolean = other is WriteOptions &&
        other.dryRun == dryRun &&
        other.fieldManager == fieldManager &&
        other.fieldValidation == fieldValidation

    override fun hashCode(): Int {
        var result = dryRun.hashCode()
        result = 31 * result + fieldManager.hashCode()
        result = 31 * result + fieldValidation.hashCode()
        return result
    }

    override fun toString(): String = "WriteOptions(dryRun=$dryRun, fieldManager=$fieldManager, fieldValidation=$fieldValidation)"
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
@InternalKubeKmpApi
public fun requireFieldManager(name: String) {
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
public class CreateOptions(
    /** Dry run, field manager and validation. */
    public val write: WriteOptions = WriteOptions(),
) {
    override fun equals(other: Any?): Boolean = other is CreateOptions && other.write == write

    override fun hashCode(): Int = write.hashCode()

    override fun toString(): String = "CreateOptions(write=$write)"
}

/**
 * Options of an update (PUT) call. The object's `metadata.resourceVersion` makes it a compare-and-swap: the server refuses
 * the write with a 409 when the object has changed since. Send the object as `get` returned it to keep that.
 *
 * Without a `metadata.resourceVersion` nothing protects the changes of others: most built-in kinds take the object as it
 * is and overwrite what is there; a custom resource is refused with a 422.
 */
public class UpdateOptions(
    /** Dry run, field manager and validation. */
    public val write: WriteOptions = WriteOptions(),
) {
    override fun equals(other: Any?): Boolean = other is UpdateOptions && other.write == write

    override fun hashCode(): Int = write.hashCode()

    override fun toString(): String = "UpdateOptions(write=$write)"
}

/** Options of a patch call. For [Patch.Apply] the field manager comes from the patch itself. */
public class PatchOptions(
    /** Dry run, field manager and validation. */
    public val write: WriteOptions = WriteOptions(),
) {
    override fun equals(other: Any?): Boolean = other is PatchOptions && other.write == write

    override fun hashCode(): Int = write.hashCode()

    override fun toString(): String = "PatchOptions(write=$write)"
}

/**
 * Preconditions of a delete: it fails with a 409 ([KubeException.Api.isConflict], no causes) unless the object
 * still has this uid and resource version.
 */
public class Preconditions(
    /** Expected uid, so a recreated object with the same name is not deleted by mistake. */
    public val uid: String? = null,
    /** Expected resource version, so an object that changed since it was shown is not deleted. */
    public val resourceVersion: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is Preconditions && other.uid == uid && other.resourceVersion == resourceVersion

    override fun hashCode(): Int {
        var result = uid.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        return result
    }

    override fun toString(): String = "Preconditions(uid=$uid, resourceVersion=$resourceVersion)"
}

/** Options of delete and delete collection. Sent as a `DeleteOptions` body. */
public class DeleteOptions(
    /**
     * Grace period in seconds; 0 deletes immediately. Null uses the object's default, 30 seconds for a pod. A pod
     * comes back as [DeleteResult.Object] whatever the grace period is, see there.
     */
    public val gracePeriodSeconds: Long? = null,
    /**
     * What happens to dependents, the objects whose owner reference names the deleted one. [PropagationPolicy.BACKGROUND]
     * unless said otherwise, as kubectl does it. Null sends no policy and leaves it to the resource's default, which is not
     * the same everywhere: a `batch/v1` Job deleted without a policy keeps its pods, orphaned (observed on Kubernetes
     * 1.37; the server says so in a `Warning` header, which a `collectWarnings` around the call receives).
     */
    public val propagationPolicy: PropagationPolicy? = PropagationPolicy.BACKGROUND,
    /** Preconditions. */
    public val preconditions: Preconditions? = null,
    /**
     * Run the delete without deleting. Sent as `dryRun: ["All"]` in the body and as `dryRun=All` in the query. A
     * Kubernetes 1.37 server reads the options of a delete from the body when there is one and from the query only
     * when there is none, so the body is what counts there; the query covers a server or proxy that drops the body
     * of a DELETE. The answer has the shape of the real one, see [DeleteResult]; a delete collection returns the
     * objects it would delete.
     */
    public val dryRun: Boolean = false,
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

    override fun equals(other: Any?): Boolean = other is DeleteOptions &&
        other.gracePeriodSeconds == gracePeriodSeconds &&
        other.propagationPolicy == propagationPolicy &&
        other.preconditions == preconditions &&
        other.dryRun == dryRun

    override fun hashCode(): Int {
        var result = gracePeriodSeconds.hashCode()
        result = 31 * result + propagationPolicy.hashCode()
        result = 31 * result + preconditions.hashCode()
        result = 31 * result + dryRun.hashCode()
        return result
    }

    override fun toString(): String = "DeleteOptions(gracePeriodSeconds=$gracePeriodSeconds, propagationPolicy=$propagationPolicy, " +
        "preconditions=$preconditions, dryRun=$dryRun)"
}
