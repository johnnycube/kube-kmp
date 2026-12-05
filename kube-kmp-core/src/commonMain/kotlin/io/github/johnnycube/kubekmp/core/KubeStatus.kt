package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject

/** One cause in [StatusDetails.causes], for example a field that failed validation. */
public data class StatusCause(
    /** Machine-readable cause, for example `FieldValueRequired` or, for exec, `ExitCode`. */
    val reason: String? = null,
    /** Human-readable text. Untrusted. */
    val message: String? = null,
    /** The field that caused the error, for example `spec.replicas`. */
    val field: String? = null,
)

/** The `details` of a `Status`: which object the error concerns and why. */
public data class StatusDetails(
    /** Name of the object, if the error concerns one. */
    val name: String? = null,
    /** Group of the object. */
    val group: String? = null,
    /** Kind of the object. */
    val kind: String? = null,
    /** UID of the object. */
    val uid: String? = null,
    /** Individual causes, for example one per invalid field. */
    val causes: List<StatusCause> = emptyList(),
    /** Seconds the client should wait before retrying, if the server suggests a delay. */
    val retryAfterSeconds: Long? = null,
)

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

    /** 409 on update with a stale resource version. */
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
public data class KubeStatus(
    /** HTTP status code. For responses it is taken from the status line, not from the body. */
    val code: Int,
    /** `Success` or `Failure`. */
    val status: String? = null,
    /** Machine-readable reason, see [StatusReasons]. */
    val reason: String? = null,
    /** Human-readable message. Untrusted text from the cluster. */
    val message: String? = null,
    /** Typed details. */
    val details: StatusDetails? = null,
    /**
     * `metadata.continue` of the status. With an expired continue token the server sends a token here that
     * continues the list inconsistently; the library never uses it for informers, which need consistency.
     */
    val continueToken: String? = null,
) {
    /** True when the server reported success. */
    val isSuccess: Boolean get() = status == "Success"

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
