package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.core.WebUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The redirect to an https link the app owns (Android App Links, iOS universal links), RFC 8252 section 7.2: the
 * platform opens the app with the callback URL, and the app hands that URL in with [deliver].
 *
 * Exists beside the loopback receiver because some identity providers, or their admins, allow no `http://localhost`
 * redirect, and because no port has to be free. The link only reaches the app when the platform verified that the
 * domain names the app (`/.well-known/assetlinks.json` on Android); until then the browser opens the URL as a web page,
 * and the login times out. PKCE keeps a code that reaches anyone else useless.
 *
 * The callback URL comes from outside the process: on Android any app can start the app's exported activity with any
 * URL. So [deliver] trusts nothing:
 * - URLs longer than [MAX_CALLBACK_LENGTH], with characters outside printable ASCII, or at another scheme, host, port or
 *   path than [redirectUri] are refused at once and reach no login.
 * - Every other URL is checked at once by each waiting login, with the `validate` it passed to
 *   [RedirectReceiver.awaitCallback]: `PendingAuthorization.validateCallback` checks that the query holds exactly one
 *   `state` and that it matches (in constant time) before anything else, then the single use, the expiry and the
 *   RFC 9207 `iss` parameter, exactly as for the loopback receiver. Only a URL that proves a login's state ends that
 *   login, as its success or its failure; any other URL, however malformed, leaves every login waiting.
 * - [deliver] answers true only when a login took the URL as its answer. The app acts on that (brings itself to the
 *   front, which closes the browser tab), so a forged URL must change nothing the user can see.
 * - Without a waiting login a URL is dropped. A login keeps at most [MAX_EARLY_CALLBACKS] URLs that arrive between
 *   [open] and [RedirectReceiver.awaitCallback], when it cannot check them yet; more are dropped, so a flood cannot
 *   grow memory. Once it waits, nothing is kept.
 *
 * One instance serves the whole process: [open] is the [RedirectReceiverFactory] of [OidcLoginFlow.login], and the
 * platform's link handler calls [deliver]. Logins may overlap; each takes only the URL with its own state. Each login
 * waits at most [timeout] ([RedirectTimeoutException]) and stops waiting when cancelled.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AppLinkRedirects(
    /**
     * The https URL the identity provider redirects to, registered there as an allowed redirect URI, for example
     * `https://app.example.com/oidc/callback`. No user info, query or fragment.
     */
    public val redirectUri: String,
    private val timeout: Duration = DEFAULT_TIMEOUT,
) : RedirectReceiverFactory {
    init {
        require(timeout.isPositive()) { "The timeout must be positive" }
        val url = requireNotNull(WebUrl.parseOrNull(redirectUri)) { "The redirect URI is not a valid URL" }
        require(url.isHttps) { "An app link redirect URI must be https" }
        require(!url.hasUserInfo) { "The redirect URI must not carry user info" }
        require(url.query == null && url.fragment == null && '?' !in redirectUri && '#' !in redirectUri) {
            "The redirect URI must not have a query or fragment"
        }
        // The callback is compared with the URI as written; a URI that is not in its canonical form could never match.
        require(url.toString() == redirectUri) { "The redirect URI must be in canonical form: lowercase scheme and host, no default port" }
    }

    private val waiting = AtomicReference<List<Receiver>>(emptyList())

    /** A receiver for one login. It takes URLs from [deliver] until it returns a result, times out or is closed. */
    override suspend fun open(): RedirectReceiver = Receiver().also { receiver -> waiting.update { it + receiver } }

    /**
     * Hands a URL the platform opened the app with to every waiting login. Returns true only when a login took it as
     * its answer: the URL is at [redirectUri] and holds that login's one `state`. The login then ends with it, as a
     * success or, for example with another issuer, as a failure. Returns false otherwise, and keeps nothing of the URL
     * once the logins wait for their callbacks. Runs each login's `validate` on the caller's thread. Never throws.
     */
    public fun deliver(callbackUri: String): Boolean {
        if (!isAtRedirectUri(callbackUri)) return false
        var taken = false
        for (receiver in waiting.load()) {
            if (receiver.offer(callbackUri)) taken = true
        }
        return taken
    }

    /** True while at least one login waits for its callback. */
    public val hasWaitingLogin: Boolean get() = waiting.load().isNotEmpty()

    override fun toString(): String = "AppLinkRedirects($redirectUri)"

    private fun isAtRedirectUri(callbackUri: String): Boolean {
        if (callbackUri.length > MAX_CALLBACK_LENGTH || !callbackUri.all(::isPrintableAscii)) return false
        val target = callbackUri.substringBefore('#').substringBefore('?')
        return target == redirectUri
    }

    /** What a receiver does with a URL: keep it until its login can check it, check it at once, or drop it. */
    private sealed interface Phase {
        class Early(val callbacks: List<String>) : Phase

        class Listening(val validate: (String) -> CallbackResult) : Phase

        object Closed : Phase
    }

    private inner class Receiver : RedirectReceiver {
        private val phase = AtomicReference<Phase>(Phase.Early(emptyList()))
        private val answer = CompletableDeferred<CallbackResult>()
        private val used = AtomicBoolean(false)

        override val redirectUri: String get() = this@AppLinkRedirects.redirectUri

        /** True when this login took [callbackUri] as its answer. */
        fun offer(callbackUri: String): Boolean {
            while (true) {
                when (val current = phase.load()) {
                    is Phase.Early -> {
                        if (current.callbacks.size >= MAX_EARLY_CALLBACKS) return false
                        if (phase.compareAndSet(current, Phase.Early(current.callbacks + callbackUri))) return false
                    }

                    is Phase.Listening -> return answerWith(current.validate, callbackUri)

                    Phase.Closed -> return false
                }
            }
        }

        private fun answerWith(validate: (String) -> CallbackResult, callbackUri: String): Boolean {
            val result = try {
                validate(callbackUri)
            } catch (_: Exception) {
                // validateCallback does not throw; a validator that does has not been answered.
                return false
            }
            // Not this login's callback: another login's, a stale tab, or another app. It can never complete this one
            // and must not end it.
            return result.provesState && answer.complete(result)
        }

        override suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult {
            check(used.compareAndSet(expectedValue = false, newValue = true)) { "awaitCallback may be called once" }
            try {
                while (true) {
                    when (val current = phase.load()) {
                        is Phase.Early -> if (phase.compareAndSet(current, Phase.Listening(validate))) {
                            for (callbackUri in current.callbacks) answerWith(validate, callbackUri)
                            break
                        }

                        is Phase.Listening -> error("awaitCallback may be called once")

                        Phase.Closed -> throw IllegalStateException("The redirect receiver was closed")
                    }
                }
                return withTimeoutOrNull(timeout) { answer.await() } ?: throw RedirectTimeoutException(timeout)
            } finally {
                close()
            }
        }

        override fun close() {
            if (phase.exchange(Phase.Closed) != Phase.Closed) {
                waiting.update { it - this }
                answer.completeExceptionally(IllegalStateException("The redirect receiver was closed"))
            }
        }

        override fun toString(): String = "AppLinkRedirects.Receiver($redirectUri)"
    }

    public companion object {
        /** Default wait for the callback, as for the loopback receiver. */
        public val DEFAULT_TIMEOUT: Duration = 5.minutes

        /** Longest callback URL accepted, as long as the loopback receiver's request head. */
        public const val MAX_CALLBACK_LENGTH: Int = 8 * 1024

        /** URLs a login keeps between [open] and [RedirectReceiver.awaitCallback], before it can check them. */
        public const val MAX_EARLY_CALLBACKS: Int = 8

        private fun isPrintableAscii(char: Char): Boolean = char.code in 0x21..0x7E && char != '\\'
    }
}
