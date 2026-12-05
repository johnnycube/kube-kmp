package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import kotlin.coroutines.cancellation.CancellationException

/** What a [CredentialSource] hands to the client for one request. */
public sealed interface Credentials {
    /** Send `Authorization: Bearer <token>`. Used for service account tokens, OIDC ID tokens and cloud tokens. */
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

    /** An interactive login is needed first, for example after `invalid_grant`. [reason] is shown to the user. */
    public data class LoginRequired(val reason: String) : Credentials

    /** The credential exists but cannot be read now, for example while the vault is locked. */
    public class Unavailable(
        /** Shown to the user. Must not contain secrets. */
        public val reason: String,
        /** The underlying failure, for diagnostics. Must not be a [CancellationException]. */
        public val cause: Throwable? = null,
    ) : Credentials {
        override fun toString(): String = "Unavailable($reason)"
    }
}

/**
 * The port through which every credential type reaches the client: static token, OIDC, client certificate
 * (as [Credentials.None] plus a TLS identity), cloud logins. The auth module provides the OIDC adapter.
 *
 * Contract for implementations:
 * - [credentials] is called before every request and must be cheap: cache and refresh proactively.
 * - Neither method throws, except [CancellationException]. Failures are [Credentials.LoginRequired] or
 *   [Credentials.Unavailable]. The client maps any other exception to `Unavailable` defensively.
 * - [onUnauthorized] is called at most once per request, with the credentials the server rejected with 401.
 *   It returns the credentials to retry with. Returning credentials equal to [rejected] means "nothing better
 *   available" and the client does not retry. Sources must rate-limit refreshes there (for example, not
 *   refresh a token younger than 30 seconds), because one misconfigured cluster must not cause a refresh
 *   storm on an identity shared by others.
 *
 * Contract of the client (see [CredentialExecutor], which implements it): attach the credentials of
 * [credentials] to every request; on 401 call [onUnauthorized] once and retry once if it returned different
 * credentials; never loop; a second 401 ends in `KubeException.Unauthenticated(REJECTED)`. Credentials are
 * never sent over `http://`.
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
public sealed interface AttemptOutcome<out R> {
    /** Anything other than 401, including other errors the attempt chose to return instead of throwing. */
    public data class Done<out R>(val value: R) : AttemptOutcome<R>

    /** The server answered 401. [error] is the decoded status, kept as cause of the final failure. */
    public data class Unauthorized(val error: KubeException.Api) : AttemptOutcome<Nothing>
}

/**
 * Implements the client side of the [CredentialSource] contract, independent of any HTTP engine, so it is
 * tested without a server. The Ktor client wraps every request in [execute].
 */
public class CredentialExecutor(
    private val endpoint: ServerEndpoint,
    private val source: CredentialSource,
) {
    /**
     * Runs [attempt] with credentials from the source. On [AttemptOutcome.Unauthorized] it calls
     * [CredentialSource.onUnauthorized] once and runs [attempt] at most once more.
     *
     * Throws [KubeException.Unauthenticated] when the source needs a login, is unavailable, or the server
     * rejects the credentials after the one retry; [KubeException.Transport] with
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

    private suspend fun fetch(block: suspend () -> Credentials): Credentials = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Credentials.Unavailable("The credential source failed", e)
    }

    private fun usable(credentials: Credentials): Credentials = when (credentials) {
        is Credentials.LoginRequired ->
            throw KubeException.Unauthenticated(UnauthenticatedReason.LOGIN_REQUIRED, credentials.reason)
        is Credentials.Unavailable -> throw KubeException.Unauthenticated(
            UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
            credentials.reason,
            credentials.cause?.takeIf { it !is CancellationException },
        )
        is Credentials.Bearer -> {
            if (!endpoint.isHttps) {
                throw KubeException.Transport(TransportFailure.InsecureTransportRefused, "Credentials are never sent over http")
            }
            credentials
        }
        Credentials.None -> credentials
    }

    private fun rejected(error: KubeException.Api): KubeException.Unauthenticated =
        KubeException.Unauthenticated(UnauthenticatedReason.REJECTED, error.status.message, error)
}
