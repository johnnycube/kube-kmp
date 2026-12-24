package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.ConsentReason
import io.github.johnnycube.kubekmp.auth.oidc.LoginReason
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionManager
import io.github.johnnycube.kubekmp.auth.oidc.RefusalReason
import io.github.johnnycube.kubekmp.auth.oidc.ServerAllowList
import io.github.johnnycube.kubekmp.auth.oidc.ServerBinding
import io.github.johnnycube.kubekmp.auth.oidc.SessionResult
import io.github.johnnycube.kubekmp.core.CredentialProblem
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where the consumer keeps the [ServerAllowList] of each identity. Backed by the app's storage; the list is not
 * secret but must survive restarts, because it records the user's consent.
 *
 * [load] runs before every request, as `TokenStore.load` does, so it must be fast and must not hang; where the storage is
 * locked, it throws.
 */
public interface ServerAllowListStore {
    /** The list for [identityKey]; an empty list when none was stored. May throw, for example while locked. */
    public suspend fun load(identityKey: String): ServerAllowList

    /** Persists [list] under its [ServerAllowList.identityKey]. */
    public suspend fun save(list: ServerAllowList)
}

/**
 * The [CredentialSource] of one cluster that authenticates with an OIDC identity: the ID token of [session], sent
 * only to [server] while the identity's [ServerAllowList] allows it.
 *
 * Exists so that every consumer maps the session results onto the transport contract the same way, and so that
 * no token leaves without the per-server binding check: an imported kubeconfig that names a known identity must not get
 * that identity's session for a server of its own. The mapping:
 *
 * | Result | Credentials |
 * | --- | --- |
 * | `SessionResult.Valid(token)` | `Bearer(token)` |
 * | `SessionResult.LoginRequired(reason)` | `LoginRequired(text for reason)`, problem `NO_SESSION`, `SESSION_EXPIRED` (`NO_REFRESH_TOKEN`, `REFRESH_REJECTED`), `ID_TOKEN_REJECTED` or `REAUTHENTICATION_REQUIRED` (`MISSING_ID_TOKEN`, `NEEDS_REAUTHENTICATION`) |
 * | `SessionResult.Unavailable(cause)` | `Unavailable(text, cause)`, problem `PROVIDER_UNREACHABLE` |
 * | `SessionResult.RejectedByServer` (after a 401) | the rejected credentials unchanged, so the client does not retry |
 * | `ServerBinding.Allowed(updated)` | `updated` persisted, then the session result |
 * | `ServerBinding.ConsentRequired` | `LoginRequired(consent text)`, problem `SERVER_NOT_CONFIRMED` or `CA_CHANGED` |
 * | `ServerBinding.Refused` | `Unavailable(refusal text)`, problem `NOT_HTTPS` or `CA_NOT_VERIFIED` |
 * | an exception of a store | `Unavailable(text, exception)`, problem `UNSPECIFIED`: a locked store and a broken one look alike here |
 *
 * The binding is checked before every token is handed out, after a 401 too. Check it when the cluster is opened
 * as well and show the consent screen there; the check here is the safety net.
 *
 * [server] is the cluster's origin with the CA fingerprint the transport verified
 * (`endpoint.origin.withCaSpkiSha256(pin.hex)`); with no pin, pass the origin without fingerprint. Two things the source
 * cannot see and the caller must keep to:
 * - The connection it is given to goes to [server]. Nothing compares the two: make one source per connection, from the
 *   same endpoint, and never reuse one for another.
 * - That connection verifies the server's certificate. An origin without fingerprint passes the check for a server that
 *   was allowed without one, so a connection with `TlsTrust.InsecureAcknowledged` would give the token to anybody in
 *   between. Give such a connection no OIDC identity.
 *
 * Never throws except [CancellationException], and that only when the caller was cancelled: store failures become
 * [Credentials.Unavailable].
 */
public class OidcCredentialSource(
    private val session: OidcSessionManager,
    private val server: ServerOrigin,
    private val allowLists: ServerAllowListStore,
) : CredentialSource {
    override suspend fun credentials(): Credentials = guarded {
        binding() ?: map(session.bearerToken(), rejected = null)
    }

    override suspend fun onUnauthorized(rejected: Credentials): Credentials {
        if (rejected !is Credentials.Bearer) return rejected
        return guarded { binding() ?: map(session.onUnauthorized(rejected.token), rejected) }
    }

    /** Null when the token may go to [server]; otherwise the credentials that stop the request. */
    private suspend fun binding(): Credentials? {
        val identity = session.identity
        return when (val result = allowLists.load(identity.key).check(identity, server)) {
            is ServerBinding.Allowed -> {
                result.updatedList?.let { allowLists.save(it) }
                null
            }
            is ServerBinding.ConsentRequired -> Credentials.LoginRequired(
                when (result.reason) {
                    ConsentReason.NEW_SERVER -> "Consent required before this login is used for ${server.host}"
                    ConsentReason.CA_CHANGED -> "Consent required: ${server.host} presents a different certificate authority"
                },
                problem = when (result.reason) {
                    ConsentReason.NEW_SERVER -> CredentialProblem.SERVER_NOT_CONFIRMED
                    ConsentReason.CA_CHANGED -> CredentialProblem.CA_CHANGED
                },
            )
            is ServerBinding.Refused -> Credentials.Unavailable(
                when (result.reason) {
                    RefusalReason.NOT_HTTPS -> "The login is never sent over an unencrypted connection"
                    RefusalReason.CA_NOT_VERIFIED -> "The certificate authority of ${server.host} is not verified yet"
                },
                problem = when (result.reason) {
                    RefusalReason.NOT_HTTPS -> CredentialProblem.NOT_HTTPS
                    RefusalReason.CA_NOT_VERIFIED -> CredentialProblem.CA_NOT_VERIFIED
                },
            )
        }
    }

    private fun map(result: SessionResult, rejected: Credentials?): Credentials = when (result) {
        is SessionResult.Valid -> Credentials.Bearer(result.bearerToken)
        is SessionResult.LoginRequired -> Credentials.LoginRequired(loginText(result.reason), loginProblem(result.reason))
        is SessionResult.Unavailable ->
            Credentials.Unavailable(
                "The login cannot be renewed right now",
                result.cause?.takeIf { it !is CancellationException },
                CredentialProblem.PROVIDER_UNREACHABLE,
            )
        // Only onUnauthorized yields this. Returning the rejected credentials tells the client not to retry.
        SessionResult.RejectedByServer -> rejected ?: Credentials.Unavailable("The server does not accept this login")
    }

    private suspend fun guarded(block: suspend () -> Credentials): Credentials = try {
        block()
    } catch (e: Exception) {
        // Only the caller's own cancellation is one; a store's is a failure of the store.
        currentCoroutineContext().ensureActive()
        Credentials.Unavailable("The login could not be read", e)
    }

    override fun toString(): String = "OidcCredentialSource(${session.identity}, ${server.endpoint})"

    private companion object {
        fun loginText(reason: LoginReason): String = when (reason) {
            LoginReason.NO_SESSION -> "Log in to use this cluster"
            LoginReason.NO_REFRESH_TOKEN -> "The login expired; log in again"
            LoginReason.REFRESH_REJECTED -> "The provider ended the session; log in again"
            LoginReason.MISSING_ID_TOKEN, LoginReason.NEEDS_REAUTHENTICATION -> "The provider asks to confirm the login"
            LoginReason.ID_TOKEN_REJECTED -> "The provider returned an unexpected identity; log in again"
        }

        fun loginProblem(reason: LoginReason): CredentialProblem = when (reason) {
            LoginReason.NO_SESSION -> CredentialProblem.NO_SESSION
            LoginReason.NO_REFRESH_TOKEN, LoginReason.REFRESH_REJECTED -> CredentialProblem.SESSION_EXPIRED
            LoginReason.ID_TOKEN_REJECTED -> CredentialProblem.ID_TOKEN_REJECTED
            LoginReason.MISSING_ID_TOKEN, LoginReason.NEEDS_REAUTHENTICATION -> CredentialProblem.REAUTHENTICATION_REQUIRED
        }
    }
}
