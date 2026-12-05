package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.ConsentReason
import io.github.johnnycube.kubekmp.auth.oidc.LoginReason
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionManager
import io.github.johnnycube.kubekmp.auth.oidc.RefusalReason
import io.github.johnnycube.kubekmp.auth.oidc.ServerAllowList
import io.github.johnnycube.kubekmp.auth.oidc.ServerBinding
import io.github.johnnycube.kubekmp.auth.oidc.SessionResult
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where the consumer keeps the [ServerAllowList] of each identity. Backed by the app's storage; the list is not
 * secret but must survive restarts, because it records the user's consent.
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
 * no token leaves without the per-server binding check (security review finding 2). The mapping:
 *
 * | Result | Credentials |
 * | --- | --- |
 * | `SessionResult.Valid(token)` | `Bearer(token)` |
 * | `SessionResult.LoginRequired(reason)` | `LoginRequired(text for reason)` |
 * | `SessionResult.Unavailable(cause)` | `Unavailable(text, cause)` |
 * | `SessionResult.RejectedByServer` (after a 401) | the rejected credentials unchanged, so the client does not retry |
 * | `ServerBinding.Allowed(updated)` | `updated` persisted, then the session result |
 * | `ServerBinding.ConsentRequired` | `LoginRequired(consent text)` |
 * | `ServerBinding.Refused` | `Unavailable(refusal text)` |
 *
 * The binding is checked before every token is handed out, after a 401 too. Check it when the cluster is opened
 * as well and show the consent screen there; the check here is the safety net.
 *
 * [server] is the cluster's origin with the CA fingerprint the transport verified
 * (`endpoint.origin.withCaSpkiSha256(pin.hex)`); with no pin, pass the origin without fingerprint.
 *
 * Never throws except [CancellationException]: store failures become [Credentials.Unavailable].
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
            )
            is ServerBinding.Refused -> Credentials.Unavailable(
                when (result.reason) {
                    RefusalReason.NOT_HTTPS -> "The login is never sent over an unencrypted connection"
                    RefusalReason.CA_NOT_VERIFIED -> "The certificate authority of ${server.host} is not verified yet"
                },
            )
        }
    }

    private fun map(result: SessionResult, rejected: Credentials?): Credentials = when (result) {
        is SessionResult.Valid -> Credentials.Bearer(result.bearerToken)
        is SessionResult.LoginRequired -> Credentials.LoginRequired(loginText(result.reason))
        is SessionResult.Unavailable ->
            Credentials.Unavailable("The login cannot be renewed right now", result.cause?.takeIf { it !is CancellationException })
        // Only onUnauthorized yields this. Returning the rejected credentials tells the client not to retry.
        SessionResult.RejectedByServer -> rejected ?: Credentials.Unavailable("The server does not accept this login")
    }

    private suspend fun guarded(block: suspend () -> Credentials): Credentials = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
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
    }
}
