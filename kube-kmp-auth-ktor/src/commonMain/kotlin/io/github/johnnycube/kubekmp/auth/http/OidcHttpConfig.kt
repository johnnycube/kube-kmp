package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Settings of [KtorOidcClient] that do not depend on the provider.
 *
 * The defaults bound what a provider can make the app do: every call ends after [requestTimeout], no response
 * body larger than [maxBodyBytes] is read, and a discovery document is reused for [metadataMaxAge] at most.
 */
public class OidcHttpConfig(
    /** Upper bound of one HTTP exchange, body included. The session manager adds its own timeout on top. */
    public val requestTimeout: Duration = 30.seconds,
    /**
     * Timeouts of the engine. They are part of the engine key, so with the defaults the identity provider shares
     * the engine (and its connection pool) of clusters with the same TLS settings.
     */
    public val engineTimeouts: Timeouts = Timeouts(),
    /** Largest discovery document or token response read. ID tokens are capped at 64 KiB by the auth module. */
    public val maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    /** How long a discovery document is reused before it is fetched again. */
    public val metadataMaxAge: Duration = 1.hours,
    /** `User-Agent` header. Printable ASCII. */
    public val userAgent: String = TransportConfig.DEFAULT_USER_AGENT,
) {
    init {
        require(requestTimeout.isPositive() && metadataMaxAge.isPositive()) { "durations must be positive" }
        require(maxBodyBytes > 0) { "maxBodyBytes must be positive" }
        require(userAgent.isNotEmpty() && userAgent.all { it.code in 0x20..0x7E }) { "userAgent must be printable ASCII" }
    }

    override fun equals(other: Any?): Boolean = other is OidcHttpConfig &&
        other.requestTimeout == requestTimeout &&
        other.engineTimeouts == engineTimeouts &&
        other.maxBodyBytes == maxBodyBytes &&
        other.metadataMaxAge == metadataMaxAge &&
        other.userAgent == userAgent

    override fun hashCode(): Int {
        var result = requestTimeout.hashCode()
        result = 31 * result + engineTimeouts.hashCode()
        result = 31 * result + maxBodyBytes.hashCode()
        result = 31 * result + metadataMaxAge.hashCode()
        result = 31 * result + userAgent.hashCode()
        return result
    }

    override fun toString(): String = "OidcHttpConfig(requestTimeout=$requestTimeout, engineTimeouts=$engineTimeouts, " +
        "maxBodyBytes=$maxBodyBytes, metadataMaxAge=$metadataMaxAge, userAgent=$userAgent)"

    public companion object {
        /** 256 KiB: a token response with three large tokens fits, a hostile endless body does not. */
        public const val DEFAULT_MAX_BODY_BYTES: Long = 256L * 1024
    }
}

/** How a confidential client authenticates at the token and revocation endpoints (RFC 6749 section 2.3.1). */
public enum class ClientAuthentication {
    /**
     * `client_secret_basic` unless the provider lists only `client_secret_post` in
     * `token_endpoint_auth_methods_supported`. Without a client secret the client is public and sends `client_id`
     * in the body.
     */
    AUTO,

    /** HTTP Basic with the form-encoded client id and secret. */
    CLIENT_SECRET_BASIC,

    /** `client_id` and `client_secret` in the form body. */
    CLIENT_SECRET_POST,
}

/**
 * What [KtorOidcClient] needs to know about one identity's provider: how to verify its TLS certificate and
 * whether the client has a secret.
 *
 * [trust] is [TlsTrust.SystemRoots] for public providers, or [TlsTrust.CustomCa] (optionally [TlsTrust.Pinned])
 * for an in-house provider with its own CA. Disabling verification is refused: an ID token must never travel over
 * an unverified connection.
 */
public class OidcClientSettings(
    /** TLS trust for the provider's endpoints. */
    public val trust: TlsTrust = TlsTrust.SystemRoots,
    /** The client secret of a confidential client (kubeconfig `client-secret`), or null for a public client. */
    public val clientSecret: Secret? = null,
    /** How [clientSecret] is sent. Ignored for public clients. */
    public val clientAuthentication: ClientAuthentication = ClientAuthentication.AUTO,
) {
    init {
        require(trust !is TlsTrust.InsecureAcknowledged) { "TLS verification cannot be disabled for an identity provider" }
        require(clientSecret == null || !clientSecret.isEmpty) { "An empty client secret is no secret; pass null for a public client" }
    }

    override fun toString(): String =
        "OidcClientSettings(trust=$trust, confidential=${clientSecret != null}, clientAuthentication=$clientAuthentication)"
}

/**
 * Looks up the [OidcClientSettings] of an identity. The consumer keeps them next to the identity (the client
 * secret in the vault) and answers here. May suspend, for example to read the vault; an exception fails the call
 * that needed the settings.
 */
public fun interface OidcClientSettingsProvider {
    /** The settings for [identity]. */
    public suspend fun settingsFor(identity: OidcIdentity): OidcClientSettings

    public companion object {
        /** Every identity is a public client of a provider with a publicly trusted certificate. */
        public val PUBLIC_CLIENTS: OidcClientSettingsProvider = OidcClientSettingsProvider { OidcClientSettings() }
    }
}
