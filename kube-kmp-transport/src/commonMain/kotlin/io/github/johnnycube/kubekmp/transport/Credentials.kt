package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.CredentialProblem
import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/** What a [CredentialSource] hands to the client for one request. New kinds may be added; keep an `else` branch. */
public sealed interface Credentials {
    /**
     * Send `Authorization: Bearer <token>`. Used for service account tokens, OIDC ID tokens and cloud tokens.
     *
     * A token is visible ASCII without spaces. One that is empty or has any other character, a line break at its end for
     * example, is not sent: the call fails with `CREDENTIALS_UNAVAILABLE` and [CredentialProblem.MALFORMED_TOKEN]. Trim a
     * token that a person pasted.
     */
    public class Bearer(
        /** The token. Revealed only when the header is written. */
        public val token: Secret,
    ) : Credentials {
        override fun equals(other: Any?): Boolean = other is Bearer && other.token == token

        override fun hashCode(): Int = 0

        override fun toString(): String = "Bearer(***)"
    }

    /**
     * Send no `Authorization` header. Right for anonymous access and for client certificates, which are part
     * of the TLS configuration, not of the request.
     */
    public data object None : Credentials

    /** A person has to act first: log in, for example after `invalid_grant`, or confirm something the source asks for. */
    public class LoginRequired(
        /** Shown to the user. Must not contain secrets. */
        public val reason: String,
        /** What is wrong, for the app to branch on. Reaches it as [KubeException.Unauthenticated.problem]. */
        public val problem: CredentialProblem = CredentialProblem.UNSPECIFIED,
    ) : Credentials {
        override fun equals(other: Any?): Boolean = other is LoginRequired && other.reason == reason && other.problem == problem

        override fun hashCode(): Int = reason.hashCode() * 31 + problem.hashCode()

        override fun toString(): String = "LoginRequired(reason=$reason, problem=$problem)"
    }

    /** There is no credential to send now, for example while the vault is locked. */
    public class Unavailable(
        /** Shown to the user. Must not contain secrets. */
        public val reason: String,
        /** The underlying failure, for diagnostics. Must not be a [CancellationException]. */
        public val cause: Throwable? = null,
        /** What is wrong, for the app to branch on. Reaches it as [KubeException.Unauthenticated.problem]. */
        public val problem: CredentialProblem = CredentialProblem.UNSPECIFIED,
    ) : Credentials {
        override fun toString(): String = "Unavailable($reason, problem=$problem)"
    }
}

/**
 * The port through which every credential type reaches the client: static token, OIDC, client certificate
 * (as [Credentials.None] plus a TLS identity), cloud logins. The auth module provides the OIDC adapter.
 *
 * Contract for implementations:
 * - [credentials] is called before every request and must be cheap: cache and refresh proactively.
 * - Neither method throws, except the [CancellationException] of its caller's cancellation. Failures are
 *   [Credentials.LoginRequired] or [Credentials.Unavailable]. The client maps any other exception to `Unavailable`
 *   defensively, a [CancellationException] of the source's own included: that of a `withTimeout` inside it, or of work it
 *   awaited and something else cancelled.
 * - [onUnauthorized] is called at most once per request, with the credentials the server rejected with 401.
 *   It returns the credentials to retry with. Returning credentials equal to [rejected] means "nothing better
 *   available" and the client does not retry. Sources must rate-limit refreshes there (for example, not
 *   refresh a token younger than 30 seconds), because one misconfigured cluster must not cause a refresh
 *   storm on an identity shared by others.
 *
 * Contract of the client: attach the credentials of
 * [credentials] to every request; for a read, on 401 call [onUnauthorized] once and retry once if it returned
 * different credentials; never loop; a second 401 ends in `KubeException.Unauthenticated(REJECTED)`. A write is never
 * sent again: on its 401 the client calls [onUnauthorized] once only when the answer is the API server's refusal of the
 * credentials (`KubeException.Api.isCredentialRejection`), never for an admission webhook's 401, and fails; the
 * credentials it returned go out with the next request. Credentials are never sent over `http://`.
 */
public interface CredentialSource {
    /** The credentials for the next request. */
    public suspend fun credentials(): Credentials

    /** The server rejected [rejected] with 401. Returns the credentials to retry with, or [rejected] for no retry. */
    public suspend fun onUnauthorized(rejected: Credentials): Credentials
}

/** A fixed bearer token: service account or bootstrap token. A 401 cannot be fixed by retrying, so there is no retry. */
public class StaticTokenCredentialSource(private val token: Secret) : CredentialSource {
    init {
        require(!token.isEmpty) { "token must not be empty" }
    }

    override suspend fun credentials(): Credentials = Credentials.Bearer(token)

    override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected

    override fun toString(): String = "StaticTokenCredentialSource(***)"
}

/** No credentials: anonymous access, or a client certificate configured in the TLS settings. */
public object NoCredentialSource : CredentialSource {
    override suspend fun credentials(): Credentials = Credentials.None

    override suspend fun onUnauthorized(rejected: Credentials): Credentials = rejected
}

/** Outcome of one HTTP attempt as seen by [CredentialExecutor]. */
@InternalKubeKmpApi
public sealed interface AttemptOutcome<out R> {
    /** Anything other than 401, including other errors the attempt chose to return instead of throwing. */
    @InternalKubeKmpApi
    public class Done<out R>(public val value: R) : AttemptOutcome<R> {
        override fun equals(other: Any?): Boolean = other is Done<*> && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "Done(value=$value)"
    }

    /** The server answered 401. [error] is the decoded status, kept as cause of the final failure. */
    @InternalKubeKmpApi
    public class Unauthorized(public val error: KubeException.Api) : AttemptOutcome<Nothing> {
        override fun equals(other: Any?): Boolean = other is Unauthorized && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "Unauthorized(error=$error)"
    }
}

/**
 * Implements the client side of the [CredentialSource] contract, independent of any HTTP engine, so it is
 * tested without a server. The Ktor client wraps every request in [execute] or [executeOnce].
 */
@InternalKubeKmpApi
public class CredentialExecutor(
    private val endpoint: ServerEndpoint,
    private val source: CredentialSource,
) {
    /**
     * Runs [attempt] with credentials from the source, for a read. On [AttemptOutcome.Unauthorized] it calls
     * [CredentialSource.onUnauthorized] once and runs [attempt] at most once more. Never for a write: see
     * [executeOnce].
     *
     * Throws [KubeException.Unauthenticated] when the source needs a login, is unavailable, hands out a token that cannot
     * be sent ([CredentialProblem.MALFORMED_TOKEN]), or the server rejects the credentials after the one retry;
     * [KubeException.Transport] with
     * [TransportFailure.InsecureTransportRefused] when a bearer token would go to an `http://` endpoint.
     */
    public suspend fun <R> execute(attempt: suspend (Credentials) -> AttemptOutcome<R>): R {
        val first = usable(fetch { source.credentials() })
        when (val outcome = attempt(first)) {
            is AttemptOutcome.Done -> return outcome.value
            is AttemptOutcome.Unauthorized -> {
                val second = usable(fetch { source.onUnauthorized(first) })
                if (second == first) throw rejected(outcome.error)
                return when (val retry = attempt(second)) {
                    is AttemptOutcome.Done -> retry.value
                    is AttemptOutcome.Unauthorized -> throw rejected(retry.error)
                }
            }
        }
    }

    /**
     * Runs [attempt] exactly once with credentials from the source, for a request that must never be sent twice: a
     * write, the upgrade of an exec or a port-forward. [attempt] is not run again after an answer, whatever it is.
     *
     * On [AttemptOutcome.Unauthorized]:
     * - when the answer is the API server's refusal of the credentials ([KubeException.Api.isCredentialRejection]), it
     *   calls [CredentialSource.onUnauthorized] once, so that the next request goes out with renewed credentials, and
     *   throws [KubeException.Unauthenticated]: `LOGIN_REQUIRED` or `CREDENTIALS_UNAVAILABLE` when the source says so
     *   (its own failure suppressed), otherwise `REJECTED` with `credentialsRenewed` true when the source handed out
     *   other credentials;
     * - for any other 401, an admission webhook's for one, it does not ask the source, so the refusal of a webhook
     *   cannot make it discard a valid token, and throws `REJECTED` with `credentialsRenewed` false.
     *
     * The cause of each is the 401, with the server's `Status`. Throws as [execute] does before the attempt.
     */
    public suspend fun <R> executeOnce(attempt: suspend (Credentials) -> AttemptOutcome<R>): R {
        val first = usable(fetch { source.credentials() })
        val error = when (val outcome = attempt(first)) {
            is AttemptOutcome.Done -> return outcome.value
            is AttemptOutcome.Unauthorized -> outcome.error
        }
        if (!error.isCredentialRejection) throw rejected(error, renewed = false)
        throw when (val renewed = fetch { source.onUnauthorized(first) }) {
            is Credentials.LoginRequired ->
                KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED, renewed.reason, error, problem = renewed.problem)
            is Credentials.Unavailable -> KubeException.Unauthenticated(
                UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
                renewed.reason,
                error,
                problem = renewed.problem,
            ).apply { renewed.cause?.takeIf { it !is CancellationException }?.let(::addSuppressed) }
            is Credentials.Bearer, Credentials.None -> rejected(error, renewed = renewed != first)
        }
    }

    private suspend fun fetch(block: suspend () -> Credentials): Credentials = try {
        block()
    } catch (e: CancellationException) {
        // Only the caller's own cancellation may end the call as one. Any other is a failure of the source; it is not kept
        // as the cause, which would make the failure look like a cancellation.
        currentCoroutineContext().ensureActive()
        Credentials.Unavailable("The credential source failed")
    } catch (e: Exception) {
        Credentials.Unavailable("The credential source failed", e)
    }

    private fun usable(credentials: Credentials): Credentials = when (credentials) {
        is Credentials.LoginRequired ->
            throw KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED, credentials.reason, problem = credentials.problem)
        is Credentials.Unavailable -> throw KubeException.Unauthenticated(
            UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
            credentials.reason,
            credentials.cause?.takeIf { it !is CancellationException },
            problem = credentials.problem,
        )
        is Credentials.Bearer -> {
            if (!endpoint.isHttps) {
                throw KubeException.Transport(TransportFailure.InsecureTransportRefused, "Credentials are never sent over http")
            }
            // An HTTP stack puts a header value it refuses into the message of its exception, so it must never see such a one.
            if (!isSendable(credentials.token.reveal())) {
                throw KubeException.Unauthenticated(
                    UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
                    "The token is empty or has a character that no token has, such as a space or a line break",
                    problem = CredentialProblem.MALFORMED_TOKEN,
                )
            }
            credentials
        }
        Credentials.None -> credentials
    }

    private fun isSendable(token: String): Boolean = token.isNotEmpty() && token.all { it in '!'..'~' }

    private fun rejected(error: KubeException.Api): KubeException.Unauthenticated =
        KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, error.status.message, error)

    private fun rejected(error: KubeException.Api, renewed: Boolean): KubeException.Unauthenticated =
        KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, error.status.message, error, credentialsRenewed = renewed)
}
