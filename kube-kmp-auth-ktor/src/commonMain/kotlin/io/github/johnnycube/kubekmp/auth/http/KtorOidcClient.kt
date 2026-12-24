package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadata
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadataException
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.RevocationResult
import io.github.johnnycube.kubekmp.auth.oidc.TokenEndpoint
import io.github.johnnycube.kubekmp.auth.oidc.TokenResponse
import io.github.johnnycube.kubekmp.auth.oidc.TokenRevocation
import io.github.johnnycube.kubekmp.auth.oidc.TokenTypeHint
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.EngineErrors
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.SendGates
import io.github.johnnycube.kubekmp.transport.SensitiveHeaders
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.http.encodeURLParameter
import io.ktor.http.formUrlEncode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The HTTP side of OIDC over Ktor: discovery, the authorization code exchange, refresh ([TokenEndpoint]) and
 * RFC 7009 revocation ([TokenRevocation]).
 *
 * Exists so that the session logic of `kube-kmp-auth` stays pure while every request to an identity provider
 * follows the same rules:
 * - It runs on an engine of the process-wide [engines] pool, with the provider's own TLS trust from
 *   [settings], so a custom CA for the provider is used for the provider only.
 * - Redirects are never followed; a 3xx is [OidcHttpProblem.REDIRECT_REFUSED]. The form body (code, verifier,
 *   refresh token, client secret) therefore only ever reaches the endpoint named by the validated discovery
 *   document.
 * - Every exchange ends after [OidcHttpConfig.requestTimeout]; bodies are read up to
 *   [OidcHttpConfig.maxBodyBytes].
 * - Nothing it throws or returns carries a token, a body or a header ([OidcHttpException]); the optional
 *   [listener] sees redacted headers only.
 * - [CancellationException] is always rethrown.
 * - On the OkHttp engines of kube-kmp every request carries the OIDC client's mark (`SendGates`): a GET, or a form
 *   POST, without bearer token, cookie or method override. A request the fence refuses would be a fault of kube-kmp;
 *   it is reported as [OidcHttpProblem.TRANSPORT], nothing sent, so that the session logic sees the one failure type
 *   it handles (a refresh is then a transient failure, the session stays).
 *
 * Discovery documents are cached per identity for [OidcHttpConfig.metadataMaxAge]. Create one instance per
 * process and pass it to `OidcSessionRegistry` as both endpoint and revocation.
 */
public class KtorOidcClient(
    private val engines: EnginePool<HttpClientEngine>,
    private val settings: OidcClientSettingsProvider = OidcClientSettingsProvider.PUBLIC_CLIENTS,
    private val config: OidcHttpConfig = OidcHttpConfig(),
    private val listener: OidcHttpListener? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : TokenEndpoint, TokenRevocation {
    private val cacheLock = Mutex()
    private val metadataCache = HashMap<String, Pair<ProviderMetadata, TimeMark>>()

    /**
     * The validated discovery document of [identity]'s provider, from the cache while it is younger than
     * [OidcHttpConfig.metadataMaxAge]. Throws [OidcHttpException]; [OidcHttpProblem.METADATA_REJECTED] when the
     * document's issuer differs from [OidcIdentity.issuer] or an endpoint is not https.
     */
    public suspend fun discover(identity: OidcIdentity): ProviderMetadata {
        cacheLock.withLock {
            val cached = metadataCache[identity.key]
            // The key takes two spellings of an issuer for one; the document is valid for the one it names.
            if (cached != null && cached.first.issuer == identity.issuer && cached.second.elapsedNow() < config.metadataMaxAge) {
                return cached.first
            }
        }
        val metadata = fetchMetadata(identity)
        cacheLock.withLock { metadataCache[identity.key] = metadata to timeSource.markNow() }
        return metadata
    }

    /** Drops the cached discovery document of [identity], for example after the user changed the provider's CA. */
    public suspend fun forgetMetadata(identity: OidcIdentity) {
        cacheLock.withLock { metadataCache.remove(identity.key) }
    }

    /**
     * Exchanges the code of a validated callback ([CallbackResult.Success]) at [metadata]'s token endpoint, with
     * the PKCE verifier and the redirect URI of the request. Throws [OidcHttpException], with
     * [OidcHttpProblem.OAUTH_ERROR] when the provider refuses the code. Validate the ID token of the result with
     * `PendingAuthorization.validateIdToken` before storing anything.
     */
    public suspend fun exchangeCode(identity: OidcIdentity, metadata: ProviderMetadata, callback: CallbackResult.Success): TokenResponse {
        requireSameIssuer(identity, metadata)
        val form = listOf(
            "grant_type" to "authorization_code",
            "code" to callback.code.reveal(),
            "redirect_uri" to callback.redirectUri,
            "code_verifier" to callback.codeVerifier.reveal(),
        )
        return tokenRequest(OidcOperation.CODE_EXCHANGE, identity, metadata, form)
    }

    /**
     * `grant_type=refresh_token` at the token endpoint. Follows the [TokenEndpoint] contract: `invalid_grant` is
     * [RefreshResult.InvalidGrant] with the sanitized description; every other failure, including other OAuth
     * errors, discovery failures, timeouts and refused redirects, is [RefreshResult.TransientFailure] with an
     * [OidcHttpException] as cause.
     */
    override suspend fun refresh(identity: OidcIdentity, refreshToken: Secret): RefreshResult = try {
        val metadata = discover(identity)
        val form = listOf("grant_type" to "refresh_token", "refresh_token" to refreshToken.reveal())
        RefreshResult.Success(tokenRequest(OidcOperation.REFRESH, identity, metadata, form))
    } catch (e: CancellationException) {
        throw e
    } catch (e: OidcHttpException) {
        if (e.problem == OidcHttpProblem.OAUTH_ERROR && e.oauthError == "invalid_grant") {
            RefreshResult.InvalidGrant(e.errorDescription)
        } else {
            RefreshResult.TransientFailure(e)
        }
    } catch (e: Exception) {
        RefreshResult.TransientFailure(e)
    }

    /**
     * RFC 7009 revocation of [token]. [RevocationResult.NotSupported] when the provider advertises no
     * `revocation_endpoint`; [RevocationResult.Failed] with an [OidcHttpException] for anything but a 200.
     */
    override suspend fun revoke(identity: OidcIdentity, token: Secret, hint: TokenTypeHint): RevocationResult = try {
        val metadata = discover(identity)
        val endpoint = metadata.revocationEndpoint
        if (endpoint == null) {
            RevocationResult.NotSupported
        } else {
            val hintValue = when (hint) {
                TokenTypeHint.REFRESH_TOKEN -> "refresh_token"
                TokenTypeHint.ACCESS_TOKEN -> "access_token"
            }
            val form = listOf("token" to token.reveal(), "token_type_hint" to hintValue)
            formPost(OidcOperation.REVOCATION, identity, metadata, endpoint, form) { status, body ->
                if (status == HTTP_OK) RevocationResult.Revoked else throw errorResponse(OidcOperation.REVOCATION, status, body)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        RevocationResult.Failed(e)
    }

    private suspend fun fetchMetadata(identity: OidcIdentity): ProviderMetadata {
        val url = ProviderMetadata.discoveryUrl(identity.issuer)
        val clientSettings = settings.settingsFor(identity)
        val headers = listOf(HttpHeaders.Accept to JSON, HttpHeaders.UserAgent to config.userAgent)
        return exchange(OidcOperation.DISCOVERY, clientSettings, url, HttpMethod.Get, headers, body = null) { status, body ->
            if (status != HTTP_OK) throw OidcHttpException(OidcOperation.DISCOVERY, OidcHttpProblem.HTTP_STATUS, status)
            val document = parseObject(body) ?: throw OidcHttpException(OidcOperation.DISCOVERY, OidcHttpProblem.MALFORMED_RESPONSE, status)
            try {
                ProviderMetadata.fromJson(document, identity)
            } catch (e: ProviderMetadataException) {
                throw OidcHttpException(OidcOperation.DISCOVERY, OidcHttpProblem.METADATA_REJECTED, status, metadataProblem = e.problem)
            }
        }
    }

    private suspend fun tokenRequest(
        operation: OidcOperation,
        identity: OidcIdentity,
        metadata: ProviderMetadata,
        form: List<Pair<String, String>>,
    ): TokenResponse = formPost(operation, identity, metadata, metadata.tokenEndpoint, form) { status, body ->
        if (status != HTTP_OK) throw errorResponse(operation, status, body)
        val document = parseObject(body) ?: throw OidcHttpException(operation, OidcHttpProblem.MALFORMED_RESPONSE, status)
        TokenResponse(
            idToken = document.secret("id_token"),
            refreshToken = document.secret("refresh_token"),
            accessToken = document.secret("access_token"),
            expiresInSeconds = document.expiresIn(),
        )
    }

    /** A form POST with the client authentication [identity]'s settings call for. */
    private suspend fun <T> formPost(
        operation: OidcOperation,
        identity: OidcIdentity,
        metadata: ProviderMetadata,
        endpoint: String,
        form: List<Pair<String, String>>,
        handle: (status: Int, body: ByteArray) -> T,
    ): T {
        requireSameIssuer(identity, metadata)
        val clientSettings = settings.settingsFor(identity)
        val headers = mutableListOf(HttpHeaders.Accept to JSON, HttpHeaders.UserAgent to config.userAgent)
        val body = form.toMutableList()
        val secret = clientSettings.clientSecret
        when (if (secret == null) null else authenticationFor(clientSettings, metadata)) {
            null -> body += "client_id" to identity.clientId
            ClientAuthentication.CLIENT_SECRET_POST -> {
                body += "client_id" to identity.clientId
                body += "client_secret" to secret!!.reveal()
            }
            else -> headers += HttpHeaders.Authorization to basicCredentials(identity.clientId, secret!!)
        }
        return exchange(operation, clientSettings, endpoint, HttpMethod.Post, headers, body.formUrlEncode(), handle)
    }

    /**
     * One HTTP exchange on the engine for [clientSettings]' trust. Maps every failure to [OidcHttpException],
     * except cancellation of the caller, and reports an event when a listener is installed.
     */
    private suspend fun <T> exchange(
        operation: OidcOperation,
        clientSettings: OidcClientSettings,
        url: String,
        method: HttpMethod,
        headers: List<Pair<String, String>>,
        body: String?,
        handle: (status: Int, body: ByteArray) -> T,
    ): T {
        val started = timeSource.markNow()
        var status: Int? = null
        var problem: OidcHttpProblem? = null
        try {
            val engine = engines.engineFor(EngineSpec(TlsConfig(clientSettings.trust), config.engineTimeouts, TransportLimits()))
            val marked = SendGates.covers(engine)
            val client = HttpClient(engine) {
                expectSuccess = false
                followRedirects = false
            }
            try {
                val received = withTimeoutOrNull(config.requestTimeout) {
                    client.prepareRequest {
                        this.method = method
                        url(url)
                        for ((name, value) in headers) header(name, value)
                        // The fence of kube-kmp's OkHttp engines lets out only marked requests (SendGates).
                        if (marked) header(SendGates.MARK_HEADER, SendGates.oidcMark())
                        if (body != null) setBody(TextContent(body, ContentType.Application.FormUrlEncoded))
                    }.execute { response ->
                        status = response.status.value
                        if (response.status.value in REDIRECTS) throw OidcHttpException(operation, OidcHttpProblem.REDIRECT_REFUSED, status)
                        val bytes = BoundedBody.readOrNull(response.bodyAsChannel(), config.maxBodyBytes, response.contentLength())
                            ?: throw OidcHttpException(operation, OidcHttpProblem.RESPONSE_TOO_LARGE, status)
                        response.status.value to bytes
                    }
                } ?: throw OidcHttpException(
                    operation,
                    OidcHttpProblem.TIMEOUT,
                    status,
                    transportFailure = TransportFailure.Timeout(TimeoutPhase.REQUEST),
                )
                return handle(received.first, received.second)
            } finally {
                client.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OidcHttpException) {
            problem = e.problem
            throw e
        } catch (e: Throwable) {
            val mapped = engineFailure(operation, e, status)
            problem = mapped.problem
            throw mapped
        } finally {
            listener?.let { report(it, operation, url, status, problem, started, headers) }
        }
    }

    private fun engineFailure(operation: OidcOperation, error: Throwable, status: Int?): OidcHttpException {
        val timeout = when (error) {
            is HttpRequestTimeoutException -> TimeoutPhase.REQUEST
            is ConnectTimeoutException -> TimeoutPhase.CONNECT
            is SocketTimeoutException -> TimeoutPhase.READ
            else -> null
        }
        if (timeout != null) {
            return OidcHttpException(operation, OidcHttpProblem.TIMEOUT, status, transportFailure = TransportFailure.Timeout(timeout))
        }
        val failure = (EngineErrors.classify(error) as? KubeException.Transport)?.failure
        val problem = if (failure is TransportFailure.Timeout) OidcHttpProblem.TIMEOUT else OidcHttpProblem.TRANSPORT
        return OidcHttpException(operation, problem, status, transportFailure = failure)
    }

    private fun report(
        listener: OidcHttpListener,
        operation: OidcOperation,
        url: String,
        status: Int?,
        problem: OidcHttpProblem?,
        started: TimeMark,
        headers: List<Pair<String, String>>,
    ) {
        val parsed = Url(url)
        val redacted = headers.map { (name, value) -> name to SensitiveHeaders.redact(name, value) }
        listener.onEvent(OidcHttpEvent(operation, parsed.host, parsed.encodedPath, status, problem, started.elapsedNow(), redacted))
    }

    private fun errorResponse(operation: OidcOperation, status: Int, body: ByteArray): OidcHttpException {
        // RFC 6749 section 5.2: 400, or 401 for client authentication failures. Other statuses are not OAuth errors.
        val document = if (status in OAUTH_ERROR_STATUSES) parseObject(body) else null
        val error = (document?.get("error") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return OidcHttpException(operation, OidcHttpProblem.HTTP_STATUS, status)
        val description = (document["error_description"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return OidcHttpException(
            operation,
            OidcHttpProblem.OAUTH_ERROR,
            status,
            oauthError = ProviderText.errorCode(error),
            errorDescription = description?.let(ProviderText::display),
        )
    }

    private fun parseObject(body: ByteArray): JsonObject? = try {
        KubeJson.parseObject(body.decodeToString(throwOnInvalidSequence = true), what = "provider response")
    } catch (_: KubeException.Decode) {
        null
    } catch (_: CharacterCodingException) {
        null
    }

    private fun JsonObject.secret(key: String): Secret? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.let { Secret(it.content) }

    /** `expires_in`; some providers send it as a string. Absent, negative or nonsense values count as absent. */
    private fun JsonObject.expiresIn(): Long? {
        val primitive = this["expires_in"] as? JsonPrimitive ?: return null
        val value = primitive.longOrNull ?: primitive.doubleOrNull?.takeIf { it.isFinite() }?.toLong() ?: primitive.content.toLongOrNull()
        return value?.takeIf { it >= 0 }
    }

    private fun authenticationFor(clientSettings: OidcClientSettings, metadata: ProviderMetadata): ClientAuthentication =
        when (clientSettings.clientAuthentication) {
            ClientAuthentication.AUTO -> {
                val methods = metadata.tokenEndpointAuthMethodsSupported
                if (methods != null && "client_secret_basic" !in methods && "client_secret_post" in methods) {
                    ClientAuthentication.CLIENT_SECRET_POST
                } else {
                    ClientAuthentication.CLIENT_SECRET_BASIC
                }
            }
            else -> clientSettings.clientAuthentication
        }

    private fun requireSameIssuer(identity: OidcIdentity, metadata: ProviderMetadata) {
        require(metadata.issuer == identity.issuer) { "The provider metadata belongs to another issuer" }
    }

    private companion object {
        const val HTTP_OK = 200
        const val JSON = "application/json"
        val REDIRECTS = 300..399
        val OAUTH_ERROR_STATUSES = setOf(400, 401)

        /** RFC 6749 section 2.3.1: both parts are form-encoded before they are joined and base64-encoded. */
        fun basicCredentials(clientId: String, secret: Secret): String {
            val pair = clientId.encodeURLParameter(spaceToPlus = true) + ":" + secret.reveal().encodeURLParameter(spaceToPlus = true)
            return "Basic " + Base64.Default.encode(pair.encodeToByteArray())
        }
    }
}

/** Makes provider text safe for display and logs. */
internal object ProviderText {
    private const val MAX_ERROR_CODE = 64
    private const val MAX_DESCRIPTION = 256

    /** An OAuth error code: printable ASCII without quote and backslash (RFC 6749 NQSCHAR), at most 64 characters. */
    fun errorCode(value: String): String =
        value.take(MAX_ERROR_CODE).map { if (it.code in 0x20..0x7E && it != '"' && it != '\\') it else '?' }.joinToString("")

    /** Control, bidi and zero-width characters become U+FFFD; at most 256 characters. */
    fun display(value: String): String {
        val result = StringBuilder()
        for (char in value) {
            if (result.length >= MAX_DESCRIPTION) {
                result.append('…')
                break
            }
            val code = char.code
            val unsafe = code < 0x20 || code in 0x7F..0x9F || code == 0x061C || code in 0x200B..0x200F ||
                code in 0x2028..0x202E || code in 0x2066..0x2069 || code == 0xFEFF
            result.append(if (unsafe) '�' else char)
        }
        return result.toString()
    }
}
