package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException

/**
 * Every failure of a call that got as far as the network or the credentials.
 *
 * Callers can be exhaustive over five cases: the server answered with an error ([Api]), no usable
 * credentials ([Unauthenticated]), the connection failed ([Transport]), a response could not be read
 * ([Decode]), or the caller's last-moment check stopped a write before it left ([NotSent]).
 *
 * Guarantees:
 * - A [CancellationException] is never wrapped; constructing any subclass with one as cause throws.
 * - Messages and causes never carry response bodies, headers or tokens. The server's `Status.message` is
 *   kept, shortened and with control characters escaped, because it is the only explanation a user gets.
 *
 * What a call throws besides these is a mistake of the caller, found before any I/O: [IllegalArgumentException] for an
 * argument that cannot be sent ([InvalidPathException] for a part of a path), and [IllegalStateException] for a client
 * that is closed ([KubeClientClosedException]) or a write that did not come through a writer
 * ([KubeFenceRefusedException]).
 *
 * The exceptions are not meant for Java serialization, although `Throwable` is `Serializable`: their properties are
 * plain classes that are not.
 */
public sealed class KubeException(message: String, cause: Throwable?) : Exception(message, cause) {
    init {
        require(cause !is CancellationException) { "CancellationException must propagate, never be wrapped" }
    }

    /**
     * The API server answered with an error status. [status] carries the HTTP status code from the status
     * line, never the code claimed in the body. For an `ERROR` event inside a watch stream there is no status
     * line; the body code is used then, or 500 when it has none. For the kubelet's error inside a started log
     * answer (`LOG_NOT_RETRIEVABLE`) it is 400, the code the kubelet meant to send: an `HttpEventListener` reports the
     * HTTP 200 of that answer while the flow fails with this synthetic 400.
     */
    public class Api(
        /** The status, with [KubeStatus.code] from the HTTP status line. */
        public val status: KubeStatus,
        /** The `Retry-After` header in seconds, if the server sent one as a number. */
        retryAfterHeaderSeconds: Long? = null,
    ) : KubeException(apiMessage(status), null) {
        /**
         * The exception for an answer that came with [warnings], which [KubeException.Api.warnings] then carries. The
         * message stays the status's: warning texts never reach it.
         */
        public constructor(
            status: KubeStatus,
            retryAfterHeaderSeconds: Long?,
            warnings: List<KubeWarning>,
        ) : this(status, retryAfterHeaderSeconds) {
            warningList = warnings.take(KubeLimits.MAX_WARNINGS)
        }

        private var warningList: List<KubeWarning> = emptyList()

        /**
         * The warnings the server sent in the `Warning` headers of this error answer, for example of the admission
         * webhook that refused a write. Empty when there were none, for a watch's `ERROR` event, and for errors a
         * consumer or a fake built without them. Untrusted cluster content, see [KubeWarning]; never part of the
         * message. At most [KubeLimits.MAX_WARNINGS]. A `collectWarnings` around the call gets them as well, with the
         * warnings of the call's earlier attempts.
         *
         * There is no flag here for warnings left out (malformed, past the limit, texts cut): this list may be
         * incomplete without saying so. Where that matters, call inside `collectWarnings`, whose `truncated` says it.
         */
        public val warnings: List<KubeWarning> get() = warningList

        /** HTTP status code. */
        public val code: Int get() = status.code

        /** Typed details, if the server sent any. */
        public val details: StatusDetails? get() = status.details

        /** Seconds to wait before a retry: the `Retry-After` header, else `details.retryAfterSeconds`. */
        public val retryAfterSeconds: Long? = retryAfterHeaderSeconds?.takeIf { it > 0 } ?: status.details?.retryAfterSeconds

        /**
         * 401. For a read the client already called `CredentialSource.onUnauthorized` and retried once. A write is never
         * sent again after an answer; see [isCredentialRejection] for who refused it.
         */
        public val isUnauthorized: Boolean get() = code == 401

        /**
         * True for the API server's own refusal of the request's credentials: a 401 whose `Status` is the one the
         * authentication of a Kubernetes API server sends, reason `Unauthorized` and message `Unauthorized` (an
         * unknown, expired or revoked token, a certificate it does not accept).
         *
         * False for every other 401, so for every answer a renewal of the credentials cannot fix: an admission webhook
         * may refuse a write with any code from 400 up, 401 included, and the API server keeps the code and starts the
         * message with `admission webhook "<name>" denied the request`; a proxy in front of the server may answer 401
         * without a `Status`. After a write's 401 the client asks the credential source for renewed credentials only
         * when this is true, so a webhook cannot make the source discard a valid token.
         */
        public val isCredentialRejection: Boolean
            get() = code == 401 && status.reason == StatusReasons.UNAUTHORIZED && status.message == StatusReasons.UNAUTHORIZED

        /** 403: RBAC denies the call. */
        public val isForbidden: Boolean get() = code == 403

        /** 404: the object or the resource does not exist. */
        public val isNotFound: Boolean get() = code == 404

        /** The causes in [details]: one per invalid field of a 422, one per field and owner of an apply conflict. Empty when the server sent none. */
        public val causes: List<StatusCause> get() = status.details?.causes.orEmpty()

        /**
         * The fields a server-side apply could not set because other field managers own them with different values,
         * each with its current owner. Empty for every other answer.
         *
         * An app shows them as a conflict view and offers the two ways out the API has: repeat the apply with
         * `force`, which takes the fields over, or drop the fields from the applied configuration, which leaves them
         * to their owner. A dry run reports the same conflicts without changing anything.
         *
         * The list holds what could be read. An answer too large to be read as a `Status` (more than 10,000 JSON
         * values, some 2,500 conflicts) arrives as a 409 without causes and without message, and this list is empty
         * then.
         */
        public val fieldManagerConflicts: List<FieldManagerConflict> =
            if (status.code == CONFLICT) causes.mapNotNull { FieldManagerConflictCauses.read(it) } else emptyList()

        /** 409 from a server-side apply that sets fields other field managers own. [fieldManagerConflicts] lists them. */
        public val isFieldManagerConflict: Boolean get() = fieldManagerConflicts.isNotEmpty()

        /**
         * 409 with a reason other than `AlreadyExists`: the write lost against the current state of the object.
         * Two different things arrive this way, and they need different answers:
         *
         * - [isStaleConflict]: the object changed since it was read. Reading it again and repeating the write helps.
         * - [isFieldManagerConflict]: a server-side apply sets fields that other field managers own. Repeating the
         *   same apply fails the same way, however often: only `force` or another configuration changes the answer.
         *
         * A loop that retries on conflict must therefore ask [isStaleConflict], never this, and must be bounded.
         */
        public val isConflict: Boolean get() = code == CONFLICT && status.reason != StatusReasons.ALREADY_EXISTS

        /**
         * A conflict ([isConflict]) that is not about field managers: `metadata.resourceVersion` of an update, or of
         * an apply configuration that carries one, is stale; or a precondition of a delete (uid, resource version)
         * did not hold. The server sends no causes with it. Read the object again and decide anew.
         *
         * It is told apart by the absence of field manager causes, so the unreadable answer described at
         * [fieldManagerConflicts] counts as stale too.
         */
        public val isStaleConflict: Boolean get() = isConflict && !isFieldManagerConflict

        /** 409 with reason `AlreadyExists`, on create. */
        public val isAlreadyExists: Boolean get() = code == CONFLICT && status.reason == StatusReasons.ALREADY_EXISTS

        /** 410: the resource version or continue token expired. A watch must start again with a fresh list. */
        public val isGone: Boolean
            get() = code == 410 || status.reason == StatusReasons.EXPIRED || status.reason == StatusReasons.GONE

        /**
         * 422: the object, or the options of the request, failed validation. [causes] lists the fields with a reason
         * from [StatusCauseReasons] and the server's text. [details] names the object, or `PatchOptions` and the
         * like when an option was refused (for example `fieldManager` for a server-side apply without one).
         */
        public val isInvalid: Boolean get() = code == 422 || status.reason == StatusReasons.INVALID

        /** 400. */
        public val isBadRequest: Boolean get() = code == 400

        /**
         * 405: the server knows the path but not this verb for it, for example a watch of a resource that can only be
         * listed.
         */
        public val isMethodNotAllowed: Boolean get() = code == 405

        /** 429: throttled by API priority and fairness. Wait [retryAfterSeconds]. */
        public val isTooManyRequests: Boolean get() = code == 429 || status.reason == StatusReasons.TOO_MANY_REQUESTS

        /** The server did not finish in time (reason `ServerTimeout` or `Timeout`, or 504). Retrying is reasonable. */
        public val isServerTimeout: Boolean
            get() = code == 504 || status.reason == StatusReasons.SERVER_TIMEOUT || status.reason == StatusReasons.TIMEOUT

        /**
         * True when the server could not read a server-side apply configuration against the schema of its kind: it
         * sets a field the kind does not have, or gives a field a value of the wrong type. The message names the
         * field, for example `.spec.bogus: field not declared in schema` or `.spec.replicas: expected numeric (int
         * or float), got string`.
         *
         * It is the caller's configuration that is wrong, but a 1.37 server reports it as a 500 without reason or
         * causes, whatever `fieldValidation` says. Only the wording tells it apart from a server failure: the message
         * starts with `failed to create typed patch object`. Observed on Kubernetes 1.37 only: a server that words
         * it differently is not recognised, and the answer is then an ordinary 500.
         */
        public val isApplySchemaError: Boolean
            get() = code in SCHEMA_ERROR_CODES && status.message?.startsWith(TYPED_PATCH_FAILED) == true

        /**
         * True for answers where the same request can succeed later: 429, server timeouts, 500, 502, 503, 504. An
         * [isApplySchemaError] is a 500 and still not retryable: the same configuration fails the same way.
         */
        public val isRetryable: Boolean
            get() = isTooManyRequests || isServerTimeout || (code in RETRYABLE_CODES && !isApplySchemaError)

        public companion object {
            private const val CONFLICT = 409
            private val RETRYABLE_CODES = setOf(500, 502, 503)

            // 500 is what a 1.37 server answers; 400 and 422 are what such an error should be, should a server change.
            private val SCHEMA_ERROR_CODES = setOf(400, 422, 500)
            private const val TYPED_PATCH_FAILED = "failed to create typed patch object"
            private val REASONS = mapOf(
                400 to StatusReasons.BAD_REQUEST,
                401 to StatusReasons.UNAUTHORIZED,
                403 to StatusReasons.FORBIDDEN,
                404 to StatusReasons.NOT_FOUND,
                409 to StatusReasons.CONFLICT,
                410 to StatusReasons.GONE,
                422 to StatusReasons.INVALID,
                429 to StatusReasons.TOO_MANY_REQUESTS,
                504 to StatusReasons.TIMEOUT,
            )

            /**
             * Builds the exception for an HTTP error response. The code comes from [httpStatus]; [body] is read
             * only if it is a `Status` object, and never copied into the message otherwise. Never throws.
             */
            @InternalKubeKmpApi
            public fun fromResponse(httpStatus: Int, body: String?, retryAfterHeader: String? = null): Api =
                fromResponse(httpStatus, body, retryAfterHeader, emptyList())

            /** Like the other `fromResponse`, for an answer that came with [warnings]. Never throws. */
            @InternalKubeKmpApi
            public fun fromResponse(httpStatus: Int, body: String?, retryAfterHeader: String?, warnings: List<KubeWarning>): Api {
                val parsed = body?.takeIf { it.isNotBlank() }?.let {
                    try {
                        KubeJson.parse(it, JsonLimits(maxDepth = 16, maxElements = 10_000)) as? JsonObject
                    } catch (e: Decode) {
                        null
                    }
                }
                val fromBody = parsed?.takeIf { KubeStatus.isStatus(it) }?.let { KubeStatus.fromJson(it) }
                val status = fromBody?.withCode(httpStatus, fromBody.status ?: "Failure")
                    ?: KubeStatus(code = httpStatus, status = "Failure", reason = REASONS[httpStatus])
                return Api(status, parseRetryAfter(retryAfterHeader), warnings)
            }

            /** Builds the exception for an `ERROR` event of a watch stream. */
            @InternalKubeKmpApi
            public fun fromWatchError(status: KubeStatus): Api =
                Api(if (status.code in 100..599) status else status.withCode(500))

            /** `Retry-After` as seconds. HTTP dates are ignored: they need a clock and the API server never sends them. */
            @InternalKubeKmpApi
            public fun parseRetryAfter(value: String?): Long? = value?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        }
    }

    /**
     * No usable credentials. [reason] tells the UI what to offer: a login, unlocking the vault, or fixing the
     * credential. Never carries the credential itself.
     *
     * [problem] says more exactly what is wrong, where the credential source knows it; it is what an app branches on, since
     * [detail] is text for a person.
     *
     * After a 401 its cause is the server's answer, a [KubeException.Api] with the `Status`: for a read the answer to its
     * last attempt, for a write the answer to its only attempt. [KubeException.Api.isCredentialRejection] tells the API
     * server's own refusal of the credentials from any other 401, an admission webhook's for one.
     */
    public class Unauthenticated(
        /** Why the call could not be authenticated. */
        public val reason: UnauthenticatedReason,
        /** Explanation from the credential source, shown to the user. Must not contain secrets. */
        public val detail: String? = null,
        cause: Throwable? = null,
        /**
         * True when the server refused this call's credentials with a 401 of its own
         * ([KubeException.Api.isCredentialRejection]), the credential source then handed out other credentials, and
         * the call did not send them: a write is never sent again after an answer, so the renewed credentials go out
         * with the next request, not with this one. The write was not applied; whether to send it again is the
         * caller's decision, with the user's confirmation.
         *
         * False when the source had nothing better (a static token, a client certificate, an OIDC token younger than
         * 30 seconds), when it needs a login or is unavailable ([reason] says so), for a 401 that was not the API
         * server's refusal of the credentials (an admission webhook's: the source is not asked then), and always for a
         * read, which sends renewed credentials itself and fails only when they were refused too.
         */
        public val credentialsRenewed: Boolean = false,
        /** What is wrong with the credentials, as far as the credential source knows; [CredentialProblem.UNSPECIFIED] otherwise. */
        public val problem: CredentialProblem = CredentialProblem.UNSPECIFIED,
    ) : KubeException("Unauthenticated (${reason.name.lowercase()})${detail?.let { ": ${sanitizeMessage(it)}" } ?: ""}", cause)

    /** The request did not get a usable HTTP answer. [failure] says why. */
    public class Transport(
        /** What failed. */
        public val failure: TransportFailure,
        message: String = failure.toString(),
        cause: Throwable? = null,
    ) : KubeException(message, cause)

    /**
     * A response could not be decoded: not JSON, or not the expected shape. Carries neither the response text
     * nor the parser exception, because both can contain Secret data.
     */
    public class Decode(
        message: String,
        /**
         * True when the answer was refused for a limit of [JsonLimits]. The same request then fails again until the object
         * that is too deep or too large has changed, or the limit has; for a list with too many values a smaller page helps.
         * False for text that is no JSON or not what was asked for.
         */
        public val overLimit: Boolean = false,
    ) : KubeException(message, null)

    /**
     * A write was not sent: the caller's last-moment check (`SendCheck` of kube-kmp-writes) refused the attempt, or
     * threw, right before it would have left. Nothing of that attempt left the device, and no earlier attempt of the
     * same call reached the server: a write is tried again only after an attempt whose connect failed, never after an
     * answer. So the call as a whole changed nothing, and the outcome is certain: no read is needed to learn it.
     *
     * Strict and final: the check is asked before every attempt, also after the client's backoff after a failed
     * connect or a slow credential source, and a refusal at any of those moments ends the call here. The client never
     * sends that attempt anyway, never tries again, and never treats a refusal as a credential problem: no
     * `onUnauthorized`, no refresh, no login. Whether to ask the user again is the caller's
     * decision, with a new check.
     *
     * The message names the reason and the attempt, never the request: its body or query may carry Secret data.
     */
    public class NotSent(
        /** Why the attempt was not sent. */
        public val reason: NotSentReason,
        /**
         * The attempt that was stopped, from 1. Above 1 the attempts before failed to connect, the client waited its
         * backoff, and the check refused after that wait; their failures are the suppressed exceptions of this one.
         */
        public val attempt: Int,
        /** What the check threw, for [NotSentReason.CHECK_FAILED]. Never a [CancellationException]. */
        cause: Throwable? = null,
    ) : KubeException("Not sent (${reason.name.lowercase()}, attempt $attempt)", cause) {
        init {
            require(attempt >= 1) { "attempt counts from 1" }
        }
    }
}

/** Why a write was not sent, see [KubeException.NotSent]. New reasons may be added; keep an `else` branch. */
public enum class NotSentReason {
    /** The check answered false. */
    REFUSED,

    /** The check threw. A check that fails counts as a refusal: the write is not sent. */
    CHECK_FAILED,
}

/** Why a call could not be authenticated. New reasons may be added; keep an `else` branch. */
public enum class UnauthenticatedReason {
    /**
     * The credential source needs a person before it can hand out credentials: a login, for example after an OIDC session
     * ended, or a confirmation it asks for first. [KubeException.Unauthenticated.problem] tells the two apart.
     */
    LOGIN_REQUIRED,

    /**
     * There are no credentials to send now, and no login was asked for: a locked vault, an identity provider that does not
     * answer, a source that failed, or a token that cannot be sent as it is. The request was not sent.
     */
    CREDENTIALS_UNAVAILABLE,

    /**
     * The server answered 401. For a read the client called `onUnauthorized` once and the retry failed or was not
     * possible. A write is never sent again: the client called `onUnauthorized` only when the 401 was the API server's
     * refusal of the credentials, and `KubeException.Unauthenticated.credentialsRenewed` says whether that renewed them.
     */
    REJECTED,
}

/**
 * What is wrong with the credentials, more exactly than [UnauthenticatedReason]. A credential source reports it, and a
 * source that does not know leaves [UNSPECIFIED]. New problems may be added; keep an `else` branch.
 */
public enum class CredentialProblem {
    /** The source gave no code. Its text, if any, is all there is. */
    UNSPECIFIED,

    /** There is no session yet: nobody has logged in. */
    NO_SESSION,

    /** The session ended, or the identity provider no longer renews it. A login starts a new one. */
    SESSION_EXPIRED,

    /**
     * The person has to confirm the login: the identity provider renewed the session but sent no ID token, or an earlier
     * renewal ended without a usable one.
     */
    REAUTHENTICATION_REQUIRED,

    /**
     * The identity provider sent an ID token that failed the checks, for example one of another person. Reported once, by
     * the renewal that got it; after that the problem is [REAUTHENTICATION_REQUIRED] until the next login.
     */
    ID_TOKEN_REJECTED,

    /** Nobody has confirmed yet that the credentials may go to this server. */
    SERVER_NOT_CONFIRMED,

    /** The CA of the server is not the one the credentials were confirmed for. */
    CA_CHANGED,

    /** The credentials go only to a server whose CA is verified, and it is not. */
    CA_NOT_VERIFIED,

    /** The credentials go only over `https`, and the server's address is not. */
    NOT_HTTPS,

    /** The store that holds the credentials is locked. */
    STORE_LOCKED,

    /** The identity provider could not be reached, or did not answer properly. */
    PROVIDER_UNREACHABLE,

    /** The token is empty or has a character that no token has, such as a line break. It was not sent. */
    MALFORMED_TOKEN,
}

/** Phase of a request that took too long. New phases may be added; keep an `else` branch. */
public enum class TimeoutPhase {
    /**
     * Connection setup. With the OkHttp engine the TCP connection only: the TLS handshake after it counts against the
     * read timeout and is reported as [READ].
     */
    CONNECT,

    /**
     * No bytes between two reads of a response. With the OkHttp engine also a TLS handshake that did not go on, but for a
     * followed log, which has no read timeout.
     */
    READ,

    /** The whole request, from start to the end of the body. Not applied to watches and streams. */
    REQUEST,

    /** No event and no bookmark on a watch for longer than the watch idle timeout. */
    WATCH_IDLE,
}

/** Which size limit a response exceeded. New limits may be added; keep an `else` branch. */
public enum class SizeLimit {
    /** [KubeLimits.MAX_BODY_BYTES] or its configured value. */
    BODY,

    /** [KubeLimits.MAX_WATCH_LINE_BYTES] or its configured value. */
    WATCH_LINE,

    /** [KubeLimits.MAX_WEBSOCKET_FRAME_BYTES] or its configured value. */
    WEBSOCKET_FRAME,

    /** [KubeLimits.MAX_STREAM_BACKLOG_BYTES] or its configured value: output the consumer did not read in time. */
    STREAM_BACKLOG,
}

/**
 * Why a TLS connection was not accepted, as far as the engine can tell. It is for the text an app shows; the connection is
 * refused all the same. New problems may be added; keep an `else` branch.
 */
public enum class TlsProblem {
    /** The engine does not say, or it is none of the others: a failed handshake, a certificate the server refused. */
    UNKNOWN,

    /** The server's certificate is not for the host name or address of the connection. */
    HOST_NAME_MISMATCH,

    /** A certificate of the server's chain has expired. */
    CERTIFICATE_EXPIRED,

    /** A certificate of the server's chain is not valid yet: the clock of the device or of the server may be wrong. */
    CERTIFICATE_NOT_YET_VALID,

    /** No certificate authority the client trusts issued the server's certificate. */
    UNTRUSTED_ISSUER,
}

/**
 * Why a request failed below the HTTP level. New kinds may be added; keep an `else` branch.
 *
 * Nothing of the request reached the server with [Unreachable], [CaChanged], [InsecureTransportRefused] and a [Timeout] of
 * [TimeoutPhase.CONNECT]. With [Tls] that is so too, but for one case: with TLS 1.3 a server refuses the client's
 * certificate only after the handshake, when the request may be on its way. That server did not accept the client and does
 * not act on the request.
 */
public sealed interface TransportFailure {
    /**
     * The TLS handshake or the verification of the server's certificate failed, or the server does not speak TLS at all.
     * Never retried automatically. A connection that broke later, encrypted or not, is [ConnectionLost].
     */
    public class Tls(
        /** Why, as far as the engine can tell. */
        public val reason: TlsProblem = TlsProblem.UNKNOWN,
    ) : TransportFailure {
        override fun equals(other: Any?): Boolean = other is Tls && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Tls(reason=$reason)"
    }

    /**
     * The server presented a chain without any of the pinned CA keys. The connection is blocked until the user
     * confirms the new CA; [presentedSpkiSha256] is what to show and, after confirmation, to pin.
     */
    public class CaChanged(
        /** The pins that were expected. */
        public val pinnedSpkiSha256: Set<Sha256Fingerprint>,
        /** SHA-256 of the SPKI of each CA certificate the server presented, closest to the leaf first. */
        public val presentedSpkiSha256: List<Sha256Fingerprint>,
    ) : TransportFailure {
        override fun equals(other: Any?): Boolean = other is CaChanged &&
            other.pinnedSpkiSha256 == pinnedSpkiSha256 &&
            other.presentedSpkiSha256 == presentedSpkiSha256

        override fun hashCode(): Int {
            var result = pinnedSpkiSha256.hashCode()
            result = 31 * result + presentedSpkiSha256.hashCode()
            return result
        }

        override fun toString(): String = "CaChanged(pinnedSpkiSha256=$pinnedSpkiSha256, presentedSpkiSha256=$presentedSpkiSha256)"
    }

    /** A timeout in [phase]. */
    public class Timeout(public val phase: TimeoutPhase) : TransportFailure {
        override fun equals(other: Any?): Boolean = other is Timeout && other.phase == phase

        override fun hashCode(): Int = phase.hashCode()

        override fun toString(): String = "Timeout(phase=$phase)"
    }

    /** DNS failure, connection refused, no route. */
    public data object Unreachable : TransportFailure

    /**
     * The connection broke after the request was sent, before or while the answer was read. The server may have
     * received and applied the request, so the client never sends a write again after this; read to learn the
     * outcome.
     */
    public data object ConnectionLost : TransportFailure

    /** A response exceeded [limit], configured as [limitBytes]. */
    public class ResponseTooLarge(public val limit: SizeLimit, public val limitBytes: Long) : TransportFailure {
        override fun equals(other: Any?): Boolean = other is ResponseTooLarge && other.limit == limit && other.limitBytes == limitBytes

        override fun hashCode(): Int {
            var result = limit.hashCode()
            result = 31 * result + limitBytes.hashCode()
            return result
        }

        override fun toString(): String = "ResponseTooLarge(limit=$limit, limitBytes=$limitBytes)"
    }

    /** The server answered with a redirect. Redirects are never followed, so credentials cannot leak to another origin. */
    public data object RedirectRefused : TransportFailure

    /** A credential would have been sent over plain `http://`. The request was not sent. */
    public data object InsecureTransportRefused : TransportFailure

    /** The answer was not valid HTTP or not what the protocol requires, for example a WebSocket subprotocol that was not offered. */
    public class Protocol(public val detail: String) : TransportFailure {
        override fun equals(other: Any?): Boolean = other is Protocol && other.detail == detail

        override fun hashCode(): Int = detail.hashCode()

        override fun toString(): String = "Protocol(detail=$detail)"
    }
}

/**
 * A SHA-256 fingerprint, kept as 64 lowercase hex characters. Used for CA pins (SHA-256 of the
 * SubjectPublicKeyInfo). Computing it is platform crypto and happens in the engines; this type only carries
 * and compares the value.
 */
public class Sha256Fingerprint private constructor(
    /** The fingerprint as 64 lowercase hex characters. */
    public val hex: String,
) {
    override fun equals(other: Any?): Boolean = other is Sha256Fingerprint && other.hex == hex

    override fun hashCode(): Int = hex.hashCode()

    /** `sha256:<hex>`. A fingerprint is not secret. */
    override fun toString(): String = "sha256:$hex"

    public companion object {
        private const val BYTES = 32

        /**
         * Parses 64 hex characters (case-insensitive, `:` separators allowed, optional `sha256:` prefix) or the
         * base64 form of 32 bytes (optional `sha256/` prefix, as in HPKP). Throws [IllegalArgumentException].
         */
        public fun parse(text: String): Sha256Fingerprint =
            parseOrNull(text) ?: throw IllegalArgumentException("Not a SHA-256 fingerprint")

        /** Like [parse], but returns null for malformed input. */
        public fun parseOrNull(text: String): Sha256Fingerprint? {
            val trimmed = text.trim()
            val hexCandidate = trimmed.removePrefix("sha256:").replace(":", "").lowercase()
            if (hexCandidate.length == BYTES * 2 && hexCandidate.all { it in '0'..'9' || it in 'a'..'f' }) {
                return Sha256Fingerprint(hexCandidate)
            }
            val bytes = decodeBase64(trimmed.removePrefix("sha256/")) ?: return null
            return if (bytes.size == BYTES) fromBytes(bytes) else null
        }

        /** From the 32 raw digest bytes. */
        public fun fromBytes(bytes: ByteArray): Sha256Fingerprint {
            require(bytes.size == BYTES) { "A SHA-256 digest has 32 bytes" }
            return Sha256Fingerprint(bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
        }

        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private fun decodeBase64(text: String): ByteArray? {
            val body = text.trimEnd('=')
            if (body.isEmpty() || text.length % 4 != 0) return null
            val out = ArrayList<Byte>(body.length * 3 / 4)
            var buffer = 0
            var bits = 0
            for (char in body) {
                val value = ALPHABET.indexOf(char)
                if (value < 0) return null
                buffer = (buffer shl 6) or value
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.add(((buffer shr bits) and 0xFF).toByte())
                }
            }
            return out.toByteArray()
        }
    }
}

private const val STATUS_MESSAGE_MAX = 1024

private fun apiMessage(status: KubeStatus): String = buildString {
    append(status.code)
    status.reason?.let { append(' ').append(sanitizeMessage(it)) }
    status.message?.let { append(": ").append(sanitizeMessage(it)) }
}

internal fun sanitizeMessage(text: String): String {
    val cut = if (text.length > STATUS_MESSAGE_MAX) text.take(STATUS_MESSAGE_MAX) + "..." else text
    return buildString(cut.length) {
        for (char in cut) {
            if (char.isControlCharacter()) append("\\u").append(char.code.toString(16).padStart(4, '0')) else append(char)
        }
    }
}
