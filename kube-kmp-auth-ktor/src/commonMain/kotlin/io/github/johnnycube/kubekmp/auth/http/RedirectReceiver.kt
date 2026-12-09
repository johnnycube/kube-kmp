package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import kotlin.time.Duration

/**
 * Receives the one redirect that answers an authorization request.
 *
 * Exists as a common interface so the login flow is the same on every platform and for every redirect: the JVM and
 * Android have a loopback HTTP listener (`LoopbackRedirectReceiver`, RFC 8252 section 7.3), every platform has the
 * https app link ([AppLinkRedirects], section 7.2), and iOS can implement it over `ASWebAuthenticationSession` later.
 *
 * Contract:
 * - The receiver is ready before [redirectUri] is read: a loopback listener is bound when the receiver exists, so
 *   the browser is never sent to a port another process holds.
 * - [awaitCallback] hands every callback that arrives at exactly [redirectUri] to `validate` and returns the first
 *   result that proves the state, that is anything but [CallbackProblem.STATE_MISMATCH] and
 *   [CallbackProblem.REDIRECT_MISMATCH]. `validate` is `PendingAuthorization.validateCallback`, so the state is
 *   checked before anyone sees the code, and a callback without the one right `state` is a mismatch, however
 *   malformed. A callback with another state (a browser tab of an earlier login reloading its page, another app) is
 *   refused and does not end the login: it can never complete it, and ending the login for it would let anyone who
 *   reaches the redirect cancel the user's login. Any callback after the result is refused.
 * - `validate` may be called on the thread that hands the callback in (the app's main thread for an app link). It
 *   is `PendingAuthorization.validateCallback`: quick, non-blocking and safe to call from any thread.
 * - [awaitCallback] throws [RedirectTimeoutException] after the receiver's timeout and honours cancellation.
 * - [awaitCallback] fails with [IllegalStateException] when the owner's [close] ends the wait, on every receiver.
 * - [close] releases everything and is idempotent. [awaitCallback] closes the receiver when it returns or fails.
 */
public interface RedirectReceiver : AutoCloseable {
    /** The redirect URI to send in the authorization request, for example `http://localhost:8000`. */
    public val redirectUri: String

    /** Waits for the callback and returns what `validate` made of it. Call once. */
    public suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult

    /** Stops listening. */
    override fun close()
}

/**
 * True when this result answers the login it was checked for: the callback held the login's one `state`. A receiver
 * ends the login only on such a result; everything else may come from anyone and leaves the login waiting.
 */
internal val CallbackResult.provesState: Boolean
    get() = this !is CallbackResult.Rejected || (problem != CallbackProblem.STATE_MISMATCH && problem != CallbackProblem.REDIRECT_MISMATCH)

/** Creates a ready [RedirectReceiver] for one login. Throws [RedirectPortUnavailableException] when it cannot listen. */
public fun interface RedirectReceiverFactory {
    /** A bound, listening receiver. */
    public suspend fun open(): RedirectReceiver
}

/**
 * None of the loopback ports could be bound, typically because another program (another kubelogin, a dev
 * server) holds 8000 and 18000. Fail closed: the app tells the user which [ports] are busy. Never falls back to
 * a port the provider registration does not allow.
 */
public class RedirectPortUnavailableException(
    /** The ports tried, in order; 0 stands for an ephemeral port. */
    public val ports: List<Int>,
) : Exception("No loopback port could be bound for the login redirect: ${ports.joinToString()}")

/** No callback arrived within [timeout]. The listener is closed; start a new login. */
public class RedirectTimeoutException(
    /** The timeout that expired. */
    public val timeout: Duration,
) : Exception("No login redirect arrived within $timeout")
