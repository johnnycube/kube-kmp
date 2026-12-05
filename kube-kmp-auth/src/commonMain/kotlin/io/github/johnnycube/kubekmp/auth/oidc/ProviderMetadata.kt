package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.WebUrl
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The parts of an OpenID Provider's discovery document this library uses, after validation.
 *
 * Exists because the discovery document decides where the user's credentials and tokens go. It is accepted only
 * when its `issuer` equals the configured issuer exactly (OpenID Connect Discovery 4.3; this stops a mix-up where
 * one provider's document points at another's endpoints) and every endpoint is https without user info or
 * fragment.
 */
public class ProviderMetadata private constructor(
    /** `issuer`, equal to the configured issuer. */
    public val issuer: String,
    /** `authorization_endpoint`. */
    public val authorizationEndpoint: String,
    /** `token_endpoint`. */
    public val tokenEndpoint: String,
    /** `revocation_endpoint`, RFC 7009, or null when the provider does not offer one. */
    public val revocationEndpoint: String?,
    /** `authorization_response_iss_parameter_supported`, RFC 9207. Pass to [PendingAuthorization.validateCallback]. */
    public val issuerParameterSupported: Boolean,
    /**
     * `token_endpoint_auth_methods_supported`, string entries only, or null when the document does not list them
     * (OAuth 2.0 then means `client_secret_basic`). Decides how a confidential client sends its secret.
     */
    public val tokenEndpointAuthMethodsSupported: List<String>?,
) {
    override fun toString(): String = "ProviderMetadata(issuer=$issuer)"

    public companion object {
        /** The discovery URL of [issuer]: the issuer without a trailing slash plus `/.well-known/openid-configuration`. */
        public fun discoveryUrl(issuer: String): String = issuer.trimEnd('/') + "/.well-known/openid-configuration"

        /** True when the discovered issuer is byte for byte the configured one. No normalisation, by design. */
        public fun issuerMatches(configuredIssuer: String, discoveredIssuer: String?): Boolean = configuredIssuer == discoveredIssuer

        /** Validates [document] for [identity]. Throws [ProviderMetadataException] naming the first problem. */
        public fun fromJson(document: JsonObject, identity: OidcIdentity): ProviderMetadata {
            val issuer = document.text("issuer")
            if (!issuerMatches(identity.issuer, issuer)) throw ProviderMetadataException(ProviderMetadataProblem.ISSUER_MISMATCH)
            val authorization = document.text("authorization_endpoint")
                ?: throw ProviderMetadataException(ProviderMetadataProblem.MISSING_AUTHORIZATION_ENDPOINT)
            val token = document.text("token_endpoint") ?: throw ProviderMetadataException(ProviderMetadataProblem.MISSING_TOKEN_ENDPOINT)
            val revocation = document.text("revocation_endpoint")
            for (endpoint in listOfNotNull(authorization, token, revocation)) requireSecureEndpoint(endpoint)
            val methods = document["code_challenge_methods_supported"] as? JsonArray
            if (methods != null && methods.none { (it as? JsonPrimitive)?.content == "S256" }) {
                throw ProviderMetadataException(ProviderMetadataProblem.S256_NOT_SUPPORTED)
            }
            val issParameter = (document["authorization_response_iss_parameter_supported"] as? JsonPrimitive)?.booleanOrNull ?: false
            val authMethods = (document["token_endpoint_auth_methods_supported"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { entry -> entry.isString }?.content }
            return ProviderMetadata(identity.issuer, authorization, token, revocation, issParameter, authMethods)
        }

        private fun requireSecureEndpoint(endpoint: String) {
            val url = WebUrl.parseOrNull(endpoint)
            if (url == null || !url.isHttps || url.hasUserInfo || url.fragment != null) {
                throw ProviderMetadataException(ProviderMetadataProblem.INSECURE_ENDPOINT)
            }
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** Why a discovery document was rejected. */
public enum class ProviderMetadataProblem {
    /** `issuer` differs from the configured issuer. */
    ISSUER_MISMATCH,
    MISSING_AUTHORIZATION_ENDPOINT,
    MISSING_TOKEN_ENDPOINT,

    /** An endpoint is not https, or carries user info or a fragment. */
    INSECURE_ENDPOINT,

    /** The provider lists its PKCE methods and S256 is not among them. */
    S256_NOT_SUPPORTED,
}

/** A discovery document failed validation. Carries the [problem] only, never document content. */
public class ProviderMetadataException(public val problem: ProviderMetadataProblem) :
    IllegalArgumentException("Provider metadata rejected: ${problem.name}")
