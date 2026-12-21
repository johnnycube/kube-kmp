package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenClaims
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenProblem
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.PendingAuthorization
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Who logged in, for the consent and allow-list step that follows a successful login. */
public class LoggedInIdentity(
    /** The identity whose session was stored. */
    public val identity: OidcIdentity,
    /** `iss` of the ID token, equal to [OidcIdentity.issuer]. */
    public val issuer: String,
    /** `sub` of the ID token: the stable user id at the provider. */
    public val subject: String,
    /** `email`, sanitized for display, if the provider sent it. */
    public val email: String?,
    /** `preferred_username`, sanitized for display, if the provider sent it. */
    public val preferredUsername: String?,
) {
    /** What to show as "logged in as": the email, else the preferred user name, else the subject. */
    public val displayName: String get() = email ?: preferredUsername ?: subject

    override fun toString(): String = "LoggedInIdentity($identity, subject=$subject)"
}

/** Outcome of [OidcLoginFlow.login]. Only [Success] stored anything. */
public sealed interface LoginResult {
    /** Tokens validated and stored with `storeLogin`. Ask the user about the servers next. */
    public class Success(public val loggedIn: LoggedInIdentity) : LoginResult {
        override fun toString(): String = "Success($loggedIn)"
    }

    /**
     * The provider answered with an OAuth error, for example `access_denied` when the user cancelled, or
     * `login_required` after a silent attempt with `prompt=none`. Both values are sanitized provider text.
     */
    public class ProviderError(public val error: String, public val description: String?) : LoginResult {
        override fun equals(other: Any?): Boolean = other is ProviderError && other.error == error && other.description == description

        override fun hashCode(): Int {
            var result = error.hashCode()
            result = 31 * result + description.hashCode()
            return result
        }

        override fun toString(): String = "ProviderError(error=$error, description=$description)"
    }

    /** The redirect was not a valid answer to this login (state, issuer, replay, expiry). Nothing was exchanged. */
    public class CallbackRejected(public val problem: CallbackProblem) : LoginResult {
        override fun equals(other: Any?): Boolean = other is CallbackRejected && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "CallbackRejected(problem=$problem)"
    }

    /** The token response had no usable ID token, or one that fails the checks against this login. Nothing was stored. */
    public class IdTokenRejected(public val problem: IdTokenProblem) : LoginResult {
        override fun equals(other: Any?): Boolean = other is IdTokenRejected && other.problem == problem

        override fun hashCode(): Int = problem.hashCode()

        override fun toString(): String = "IdTokenRejected(problem=$problem)"
    }
}

/**
 * The interactive login, RFC 8252 style: authorization code with PKCE in the system browser, redirect to a
 * receiver the app owns.
 *
 * Sequence: discovery (validated, exact issuer) → receiver ready (bound, for a loopback listener) → [PendingAuthorization.create]
 * with the receiver's redirect URI → `openBrowser(url)` (Custom Tabs on Android) → callback validated with
 * [PendingAuthorization.validateCallback] (state, RFC 9207 `iss`, single use, TTL) → receiver closed → the caller's
 * `beforeExchange`, if any → code exchange with the PKCE verifier → [PendingAuthorization.validateIdToken] (issuer,
 * audience, nonce, expiry) → `storeLogin`.
 *
 * Exists so the order of these steps, which is where the security lives, is written once. Nothing is stored and
 * no code is exchanged unless every earlier step succeeded. The pending request lives only in this call's
 * memory, never in saved state.
 *
 * Failures of the protocol come back as [LoginResult]; failures of I/O are thrown: [OidcHttpException] from
 * discovery or the exchange, [RedirectPortUnavailableException], [RedirectTimeoutException], and the
 * [io.github.johnnycube.kubekmp.auth.oidc.TokenStore]'s exceptions. Cancelling the call closes the receiver.
 */
public class OidcLoginFlow(
    private val http: KtorOidcClient,
    private val registry: OidcSessionRegistry,
    private val random: SecureRandomBytes,
    private val sha256: Sha256,
    private val clock: EpochClock,
) {
    /**
     * Logs [identity] in. [receivers] opens the redirect receiver and so chooses the redirect URI of this login: the
     * loopback redirect (`LoopbackRedirectReceiver.factory()` on the JVM and Android, `http://localhost:8000`), or an
     * https app link ([AppLinkRedirects], whose callback the app hands in). Both are checked alike: state, single use,
     * expiry and the RFC 9207 `iss` parameter before the code is used, and the code is exchanged with the same redirect
     * URI. [openBrowser] shows the authorization URL to the user and returns once the browser was launched.
     * [extraParameters] go into the authorization request, for example `prompt=login`; reserved parameters are
     * rejected with [IllegalArgumentException].
     */
    public suspend fun login(
        identity: OidcIdentity,
        receivers: RedirectReceiverFactory,
        openBrowser: suspend (authorizationUrl: String) -> Unit,
        extraParameters: Map<String, String> = emptyMap(),
    ): LoginResult = login(identity, receivers, openBrowser, extraParameters, beforeExchange = {})

    /**
     * [login] with a step between the redirect and the code exchange: [beforeExchange] runs after a callback passed
     * [PendingAuthorization.validateCallback] and the receiver is closed, and the code is exchanged when it returns.
     *
     * Exists for Android: while the browser covers the app, the platform blocks the app's network after a few
     * seconds (loopback stays open, so the redirect still arrives), and an exchange started then cannot reach the
     * provider. The app suspends here until it is in the foreground again. When [beforeExchange] throws or the call
     * is cancelled, the login ends without exchanging the code, and nothing is stored, also when [beforeExchange]
     * swallows the cancellation. The library puts no bound on the wait: only the provider's code lifetime limits it
     * (Keycloak's default is one minute), so the caller bounds it.
     */
    public suspend fun login(
        identity: OidcIdentity,
        receivers: RedirectReceiverFactory,
        openBrowser: suspend (authorizationUrl: String) -> Unit,
        extraParameters: Map<String, String> = emptyMap(),
        beforeExchange: suspend () -> Unit,
    ): LoginResult {
        val metadata = http.discover(identity)
        val callback = receivers.open().use { receiver ->
            val pending = PendingAuthorization.create(identity, receiver.redirectUri, random, sha256, clock.nowEpochSeconds())
            val url = pending.authorizationUrl(metadata.authorizationEndpoint, extraParameters)
            openBrowser(url)
            val result = receiver.awaitCallback { uri ->
                pending.validateCallback(uri, clock.nowEpochSeconds(), metadata.issuerParameterSupported)
            }
            pending to result
        }
        val (pending, result) = callback
        val success = when (result) {
            is CallbackResult.Success -> result
            is CallbackResult.ProviderError -> return LoginResult.ProviderError(result.error, result.description)
            is CallbackResult.Rejected -> return LoginResult.CallbackRejected(result.problem)
        }
        beforeExchange()
        // A cancellation that beforeExchange swallowed must still keep the code from the provider.
        currentCoroutineContext().ensureActive()
        val response = http.exchangeCode(identity, metadata, success)
        val now = clock.nowEpochSeconds()
        val idToken = response.idToken ?: return LoginResult.IdTokenRejected(IdTokenProblem.MALFORMED)
        pending.validateIdToken(idToken, now)?.let { return LoginResult.IdTokenRejected(it) }
        // validateIdToken decoded it successfully, so the claims are present and checked.
        val claims = IdTokenClaims.decode(idToken) ?: return LoginResult.IdTokenRejected(IdTokenProblem.MALFORMED)
        registry.session(identity).storeLogin(TokenSet.fromResponse(response, now))
        return LoginResult.Success(
            LoggedInIdentity(identity, identity.issuer, claims.subject.orEmpty(), claims.email, claims.preferredUsername),
        )
    }
}
