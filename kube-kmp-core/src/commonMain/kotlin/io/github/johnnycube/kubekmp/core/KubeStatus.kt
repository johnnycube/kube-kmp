package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject

/** The `Status` object the API server returns for errors and for some successful calls. */
public data class KubeStatus(
    val code: Int,
    val status: String? = null,
    val reason: String? = null,
    val message: String? = null,
    val details: JsonObject? = null,
) {
    val isSuccess: Boolean get() = status == "Success"

    public companion object {
        /**
         * Reads a `Status` object. [fallbackCode] is used when the body carries no `code`,
         * which happens on the error channel of streaming calls.
         */
        public fun fromJson(json: JsonObject, fallbackCode: Int = 0): KubeStatus = KubeStatus(
            code = json.int("code") ?: fallbackCode,
            status = json.string("status"),
            reason = json.string("reason"),
            message = json.string("message"),
            details = json.obj("details"),
        )
    }
}

/** Thrown for every non-successful answer of the API server. */
public class KubeApiException(public val status: KubeStatus) :
    Exception(status.message ?: status.reason ?: "Kubernetes API error ${status.code}") {

    public val isUnauthorized: Boolean get() = status.code == HTTP_UNAUTHORIZED
    public val isForbidden: Boolean get() = status.code == HTTP_FORBIDDEN
    public val isNotFound: Boolean get() = status.code == HTTP_NOT_FOUND
    public val isConflict: Boolean get() = status.code == HTTP_CONFLICT

    /** The resource version is too old. A watch must start again with a fresh list. */
    public val isGone: Boolean get() = status.code == HTTP_GONE || status.reason == "Expired"

    private companion object {
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
        const val HTTP_GONE = 410
    }
}
