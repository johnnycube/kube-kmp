package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject

/**
 * One cause in [StatusDetails.causes], for example a field that failed validation.
 *
 * [field] comes in two notations, depending on who wrote the cause. Validation (422 `Invalid`) names the field as
 * `spec.replicas` or `spec.template.spec.containers[0].name`: no leading dot, list items by index. Server-side
 * apply (409 with [StatusCauseReasons.FIELD_MANAGER_CONFLICT]) names it as `.spec.replicas` or
 * `.spec.template.spec.containers[name="web"].image`: a leading dot, items of keyed lists by their key. A cause
 * about the request options instead of the object names the option, for example `fieldManager`.
 */
public class StatusCause(
    /** Machine-readable cause, see [StatusCauseReasons]; for exec, `ExitCode`. */
    public val reason: String? = null,
    /** Human-readable text. Untrusted. */
    public val message: String? = null,
    /** The field that caused the error, for example `spec.replicas`. Untrusted. */
    public val field: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is StatusCause &&
        other.reason == reason &&
        other.message == message &&
        other.field == field

    override fun hashCode(): Int {
        var result = reason.hashCode()
        result = 31 * result + message.hashCode()
        result = 31 * result + field.hashCode()
        return result
    }

    override fun toString(): String = "StatusCause(reason=$reason, message=$message, field=$field)"
}

/** Well-known values of [StatusCause.reason]. The server may send others. */
public object StatusCauseReasons {
    /** Server-side apply: another field manager owns the field with a different value. See [FieldManagerConflict]. */
    public const val FIELD_MANAGER_CONFLICT: String = "FieldManagerConflict"

    /** The value is malformed or out of range. */
    public const val FIELD_VALUE_INVALID: String = "FieldValueInvalid"

    /** A required field is missing or empty. */
    public const val FIELD_VALUE_REQUIRED: String = "FieldValueRequired"

    /** The value must be unique and is not, for example two containers with the same name. */
    public const val FIELD_VALUE_DUPLICATE: String = "FieldValueDuplicate"

    /** The value refers to something that does not exist. */
    public const val FIELD_VALUE_NOT_FOUND: String = "FieldValueNotFound"

    /** The value is not one of the supported values; the message lists them. */
    public const val FIELD_VALUE_NOT_SUPPORTED: String = "FieldValueNotSupported"

    /**
     * The field must not be set here, for example an option that does not go with the request. A changed immutable
     * field mostly arrives as [FIELD_VALUE_INVALID] with the text `field is immutable`.
     */
    public const val FIELD_VALUE_FORBIDDEN: String = "FieldValueForbidden"

    /** The value is too long. */
    public const val FIELD_VALUE_TOO_LONG: String = "FieldValueTooLong"

    /** A list or map has too many items. */
    public const val FIELD_VALUE_TOO_MANY: String = "FieldValueTooMany"

    /** The value has the wrong type. */
    public const val FIELD_VALUE_TYPE_INVALID: String = "FieldValueTypeInvalid"
}

/**
 * One field a server-side apply could not set, because another field manager owns it and holds a different value.
 * The server sends one per field and owner in a 409, as a cause with reason
 * [StatusCauseReasons.FIELD_MANAGER_CONFLICT]; [KubeException.Api.fieldManagerConflicts] reads them.
 *
 * The server does not send the owner as data. It writes it into the cause message: `conflict with "<manager>"`,
 * then ` with subresource "<subresource>"` when the owner wrote through one, then ` using <apiVersion>` when the
 * owner wrote with update or patch instead of apply. That is what a Kubernetes 1.37 server sends and what the
 * server's source has written since server-side apply exists; other versions were not asked. This type holds what
 * could be read from the message. When a server words it differently, [manager] is null and [message] still
 * carries the text.
 *
 * All text is untrusted cluster content: a field manager name is chosen by whoever wrote the object.
 */
public class FieldManagerConflict(
    /**
     * The field, in the notation of server-side apply: `.spec.replicas`, or
     * `.spec.template.spec.containers[name="web"].image` for an item of a keyed list. Null when the server named none.
     */
    public val field: String? = null,
    /** The field manager that owns the field now, as in `metadata.managedFields[].manager`. Null when the message could not be read. */
    public val manager: String? = null,
    /** The subresource the owner wrote through, for example `scale` or `status`. Null for the object itself. */
    public val subresource: String? = null,
    /**
     * The `apiVersion` the owner wrote with. The server names it only for an owner that wrote with update or patch
     * (operation `Update` in `managedFields`); it is null for an owner that used server-side apply.
     */
    public val apiVersion: String? = null,
    /** RFC 3339 time of the owner's write, on the servers that name it. A 1.37 server does not. */
    public val time: String? = null,
    /** The cause message as the server sent it. */
    public val message: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is FieldManagerConflict &&
        other.field == field &&
        other.manager == manager &&
        other.subresource == subresource &&
        other.apiVersion == apiVersion &&
        other.time == time &&
        other.message == message

    override fun hashCode(): Int {
        var result = field.hashCode()
        result = 31 * result + manager.hashCode()
        result = 31 * result + subresource.hashCode()
        result = 31 * result + apiVersion.hashCode()
        result = 31 * result + time.hashCode()
        result = 31 * result + message.hashCode()
        return result
    }

    override fun toString(): String = "FieldManagerConflict(field=$field, manager=$manager, subresource=$subresource, " +
        "apiVersion=$apiVersion, time=$time, message=$message)"
}

/** Reads and writes the cause the API server sends for a [FieldManagerConflict]. Shared plumbing, also for test doubles. */
@InternalKubeKmpApi
public object FieldManagerConflictCauses {
    /** Reads [cause], or returns null when it is not a field manager conflict. Never throws. */
    public fun read(cause: StatusCause): FieldManagerConflict? {
        if (cause.reason != StatusCauseReasons.FIELD_MANAGER_CONFLICT) return null
        val message = cause.message
        val field = cause.field
        val reader = QuotedReader(message.orEmpty())
        val manager = if (reader.skip("conflict with ")) reader.quoted() else null
        if (manager == null) return FieldManagerConflict(field = field, message = message)
        val subresource = if (reader.skip(" with subresource ")) reader.quoted() else null
        var apiVersion: String? = null
        var time: String? = null
        if (reader.skip(" using ")) {
            val rest = reader.rest()
            val at = rest.indexOf(" at ")
            apiVersion = (if (at < 0) rest else rest.substring(0, at)).takeIf { it.isNotEmpty() }
            time = if (at < 0) null else rest.substring(at + " at ".length).takeIf { it.isNotEmpty() }
        }
        return FieldManagerConflict(field, manager, subresource, apiVersion, time, message)
    }

    /** The cause the API server sends for [conflict]: its message when it has one, else the server's wording for its owner. */
    public fun write(conflict: FieldManagerConflict): StatusCause = StatusCause(
        reason = StatusCauseReasons.FIELD_MANAGER_CONFLICT,
        message = conflict.message ?: buildString {
            append("conflict with ").append(goQuote(conflict.manager.orEmpty()))
            conflict.subresource?.let { append(" with subresource ").append(goQuote(it)) }
            conflict.apiVersion?.let { append(" using ").append(it) }
            if (conflict.apiVersion != null && conflict.time != null) append(" at ").append(conflict.time)
        },
        field = conflict.field,
    )
}

/** The `details` of a `Status`: which object the error concerns and why. */
public class StatusDetails(
    /** Name of the object, if the error concerns one. */
    public val name: String? = null,
    /** Group of the object. */
    public val group: String? = null,
    /**
     * Kind of the object. Servers are not consistent here: some answers carry the kind (`ConfigMap`), others the
     * plural resource name (`configmaps`). Show it, do not compare it.
     */
    public val kind: String? = null,
    /** UID of the object. */
    public val uid: String? = null,
    /** Individual causes, for example one per invalid field. */
    public val causes: List<StatusCause> = emptyList(),
    /** Seconds the client should wait before retrying, if the server suggests a delay. */
    public val retryAfterSeconds: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is StatusDetails &&
        other.name == name &&
        other.group == group &&
        other.kind == kind &&
        other.uid == uid &&
        other.causes == causes &&
        other.retryAfterSeconds == retryAfterSeconds

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + group.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + uid.hashCode()
        result = 31 * result + causes.hashCode()
        result = 31 * result + retryAfterSeconds.hashCode()
        return result
    }

    override fun toString(): String = "StatusDetails(name=$name, group=$group, kind=$kind, uid=$uid, causes=$causes, " +
        "retryAfterSeconds=$retryAfterSeconds)"
}

/** Well-known values of `Status.reason`. The server may send others. */
public object StatusReasons {
    /** 401. */
    public const val UNAUTHORIZED: String = "Unauthorized"

    /** 403. */
    public const val FORBIDDEN: String = "Forbidden"

    /** 404. */
    public const val NOT_FOUND: String = "NotFound"

    /** 409 on create. */
    public const val ALREADY_EXISTS: String = "AlreadyExists"

    /**
     * 409: the write lost against the state of the object. A stale resource version on update or apply, a failed
     * precondition on delete, or a server-side apply that sets fields another field manager owns.
     */
    public const val CONFLICT: String = "Conflict"

    /** 410: the resource version or continue token is too old. */
    public const val GONE: String = "Gone"

    /** 410 on watch and list: the resource version expired. */
    public const val EXPIRED: String = "Expired"

    /** 422. */
    public const val INVALID: String = "Invalid"

    /** 400. */
    public const val BAD_REQUEST: String = "BadRequest"

    /** 429. */
    public const val TOO_MANY_REQUESTS: String = "TooManyRequests"

    /** 504 or 500: the server could not finish in time; retrying is reasonable. */
    public const val SERVER_TIMEOUT: String = "ServerTimeout"

    /** 504: the request itself timed out. */
    public const val TIMEOUT: String = "Timeout"
}

/** The `Status` object the API server returns for errors and for some successful calls. */
public class KubeStatus(
    /** HTTP status code. For responses it is taken from the status line, not from the body. */
    public val code: Int,
    /** `Success` or `Failure`. */
    public val status: String? = null,
    /** Machine-readable reason, see [StatusReasons]. */
    public val reason: String? = null,
    /** Human-readable message. Untrusted text from the cluster. */
    public val message: String? = null,
    /** Typed details. */
    public val details: StatusDetails? = null,
    /**
     * `metadata.continue` of the status. With an expired continue token the server sends a token here that
     * continues the list inconsistently; the library never uses it for informers, which need consistency.
     */
    public val continueToken: String? = null,
) {
    /** True when the server reported success. */
    public val isSuccess: Boolean get() = status == "Success"

    /** The same status with [code], and with [status] in place of this one's. Shared plumbing for the client. */
    @InternalKubeKmpApi
    public fun withCode(code: Int, status: String? = this.status): KubeStatus =
        KubeStatus(code, status, reason, message, details, continueToken)

    override fun equals(other: Any?): Boolean = other is KubeStatus &&
        other.code == code &&
        other.status == status &&
        other.reason == reason &&
        other.message == message &&
        other.details == details &&
        other.continueToken == continueToken

    override fun hashCode(): Int {
        var result = code.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + reason.hashCode()
        result = 31 * result + message.hashCode()
        result = 31 * result + details.hashCode()
        result = 31 * result + continueToken.hashCode()
        return result
    }

    override fun toString(): String = "KubeStatus(code=$code, status=$status, reason=$reason, message=$message, details=$details, " +
        "continueToken=$continueToken)"

    public companion object {
        /**
         * Reads a `Status` object. [fallbackCode] is used when the body carries no `code`, which happens on
         * the error channel of streaming calls. Never throws on missing or mistyped fields.
         */
        public fun fromJson(json: JsonObject, fallbackCode: Int = 0): KubeStatus {
            val details = json.obj("details")
            return KubeStatus(
                code = json.int("code") ?: fallbackCode,
                status = json.string("status"),
                reason = json.string("reason")?.takeIf { it.isNotEmpty() },
                message = json.string("message")?.takeIf { it.isNotEmpty() },
                details = details?.let(::detailsFromJson),
                continueToken = json.obj("metadata")?.string("continue")?.takeIf { it.isNotEmpty() },
            )
        }

        /** True when [json] looks like a `Status` object. */
        public fun isStatus(json: JsonObject): Boolean = json.string("kind") == "Status"

        private fun detailsFromJson(json: JsonObject): StatusDetails = StatusDetails(
            name = json.string("name")?.takeIf { it.isNotEmpty() },
            group = json.string("group")?.takeIf { it.isNotEmpty() },
            kind = json.string("kind")?.takeIf { it.isNotEmpty() },
            uid = json.string("uid")?.takeIf { it.isNotEmpty() },
            causes = json.array("causes")?.mapNotNull { element ->
                val cause = element.asObjectOrNull() ?: return@mapNotNull null
                StatusCause(reason = cause.string("reason"), message = cause.string("message"), field = cause.string("field"))
            } ?: emptyList(),
            retryAfterSeconds = json.long("retryAfterSeconds")?.takeIf { it > 0 },
        )
    }
}

/** Reads the Go-quoted strings (`%q`) the API server writes into cause messages. */
private class QuotedReader(private val text: String) {
    private var position = 0

    /** Moves past [prefix] when the text continues with it. */
    fun skip(prefix: String): Boolean {
        if (!text.startsWith(prefix, position)) return false
        position += prefix.length
        return true
    }

    /** What is left. */
    fun rest(): String = text.substring(position)

    /** The quoted string at the position, unescaped, or null when there is none or it does not end. */
    fun quoted(): String? {
        if (position >= text.length || text[position] != '"') return null
        val out = StringBuilder()
        var index = position + 1
        while (index < text.length) {
            val char = text[index]
            if (char == '"') {
                position = index + 1
                return out.toString()
            }
            if (char != '\\' || index + 1 >= text.length) {
                out.append(char)
                index++
                continue
            }
            val escape = text[index + 1]
            index += 2
            val digits = when (escape) {
                'x' -> 2
                'u' -> 4
                'U' -> 8
                else -> 0
            }
            if (digits == 0) {
                out.append(SIMPLE_ESCAPES[escape] ?: escape)
                continue
            }
            val code =
                text.substring(index, minOf(index + digits, text.length)).takeIf { it.length == digits }?.toIntOrNull(16) ?: return null
            index += digits
            appendCodePoint(out, code)
        }
        return null
    }

    private fun appendCodePoint(out: StringBuilder, code: Int) {
        when (code) {
            in 0..0xFFFF -> out.append(code.toChar())
            in 0x10000..0x10FFFF -> {
                val offset = code - 0x10000
                out.append((0xD800 + (offset shr 10)).toChar()).append((0xDC00 + (offset and 0x3FF)).toChar())
            }
            else -> out.append('\uFFFD')
        }
    }

    private companion object {
        val SIMPLE_ESCAPES = mapOf('n' to '\n', 'r' to '\r', 't' to '\t')
    }
}

/** Quotes [text] the way Go's `%q` does for the characters a field manager name may hold. */
private fun goQuote(text: String): String = buildString(text.length + 2) {
    append('"')
    for (char in text) {
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(char)
        }
    }
    append('"')
}
