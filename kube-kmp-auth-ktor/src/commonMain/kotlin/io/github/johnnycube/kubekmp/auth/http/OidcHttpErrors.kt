package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadataProblem
import io.github.johnnycube.kubekmp.core.TransportFailure

/** The HTTP calls this module makes to an identity provider. */
public enum class OidcOperation {
    /** `GET /.well-known/openid-configuration`. */
    DISCOVERY,

    /** Token endpoint, `grant_type=authorization_code`. */
    CODE_EXCHANGE,

    /** Token endpoint, `grant_type=refresh_token`. */
    REFRESH,

    /** RFC 7009 revocation endpoint. */
    REVOCATION,
}

/** Why an OIDC HTTP call failed. */
public enum class OidcHttpProblem {
    /** TLS, DNS, connection or protocol failure; [OidcHttpException.transportFailure] says which when known. */
    TRANSPORT,

    /** The exchange did not finish within [OidcHttpConfig.requestTimeout] or an engine timeout. */
    TIMEOUT,

    /** The provider answered with a redirect. Redirects are never followed, so no form body goes elsewhere. */
    REDIRECT_REFUSED,

    /** The body exceeded [OidcHttpConfig.maxBodyBytes]. */
    RESPONSE_TOO_LARGE,

    /** An unexpected status without an OAuth error; see [OidcHttpException.status]. */
    HTTP_STATUS,

    /** An RFC 6749 section 5.2 error response; see [OidcHttpException.oauthError]. */
    OAUTH_ERROR,

    /** A 200 response that is not the JSON object the protocol requires. */
    MALFORMED_RESPONSE,

    /** The discovery document failed validation; see [OidcHttpException.metadataProblem]. */
    METADATA_REJECTED,
}

/**
 * A call to the identity provider failed.
 *
 * Carries no tokens, no request or response bodies and no headers, so it may be logged: the message names the
 * operation, the problem, the status and the OAuth error code. [errorDescription] is provider text with control
 * and bidi characters replaced; it is not part of the message. There is never a cause: engine exceptions can
 * carry URLs and response fragments.
 */
public class OidcHttpException internal constructor(
    /** The call that failed. */
    public val operation: OidcOperation,
    /** What went wrong. */
    public val problem: OidcHttpProblem,
    /** HTTP status, when a response arrived. */
    public val status: Int? = null,
    /** The OAuth `error` code for [OidcHttpProblem.OAUTH_ERROR], printable ASCII, at most 64 characters. */
    public val oauthError: String? = null,
    /** The OAuth `error_description`, sanitized, for display. */
    public val errorDescription: String? = null,
    /** The transport failure for [OidcHttpProblem.TRANSPORT] and [OidcHttpProblem.TIMEOUT], when known. */
    public val transportFailure: TransportFailure? = null,
    /** The validation problem for [OidcHttpProblem.METADATA_REJECTED]. */
    public val metadataProblem: ProviderMetadataProblem? = null,
) : Exception(
    buildString {
        append(operation).append(" failed: ").append(problem)
        status?.let { append(", status ").append(it) }
        oauthError?.let { append(", error ").append(it) }
        transportFailure?.let { append(", ").append(it) }
        metadataProblem?.let { append(", ").append(it) }
    },
)
