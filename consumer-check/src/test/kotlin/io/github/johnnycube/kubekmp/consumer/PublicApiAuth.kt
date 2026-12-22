@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.auth.http.AppLinkRedirects
import io.github.johnnycube.kubekmp.auth.http.ClientAuthentication
import io.github.johnnycube.kubekmp.auth.http.KtorOidcClient
import io.github.johnnycube.kubekmp.auth.http.LoggedInIdentity
import io.github.johnnycube.kubekmp.auth.http.LoginResult
import io.github.johnnycube.kubekmp.auth.http.LoopbackPort
import io.github.johnnycube.kubekmp.auth.http.LoopbackRedirectReceiver
import io.github.johnnycube.kubekmp.auth.http.OidcClientSettings
import io.github.johnnycube.kubekmp.auth.http.OidcClientSettingsProvider
import io.github.johnnycube.kubekmp.auth.http.OidcCredentialSource
import io.github.johnnycube.kubekmp.auth.http.OidcHttpConfig
import io.github.johnnycube.kubekmp.auth.http.OidcHttpEvent
import io.github.johnnycube.kubekmp.auth.http.OidcHttpException
import io.github.johnnycube.kubekmp.auth.http.OidcHttpListener
import io.github.johnnycube.kubekmp.auth.http.OidcHttpProblem
import io.github.johnnycube.kubekmp.auth.http.OidcLoginFlow
import io.github.johnnycube.kubekmp.auth.http.OidcOperation
import io.github.johnnycube.kubekmp.auth.http.RedirectPortUnavailableException
import io.github.johnnycube.kubekmp.auth.http.RedirectReceiver
import io.github.johnnycube.kubekmp.auth.http.RedirectReceiverFactory
import io.github.johnnycube.kubekmp.auth.http.RedirectTimeoutException
import io.github.johnnycube.kubekmp.auth.http.ServerAllowListStore
import io.github.johnnycube.kubekmp.auth.oidc.AuthorizationRequest
import io.github.johnnycube.kubekmp.auth.oidc.CallbackProblem
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.ConsentReason
import io.github.johnnycube.kubekmp.auth.oidc.EpochClock
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenClaims
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenProblem
import io.github.johnnycube.kubekmp.auth.oidc.LoginReason
import io.github.johnnycube.kubekmp.auth.oidc.LogoutResult
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionManager
import io.github.johnnycube.kubekmp.auth.oidc.OidcSessionRegistry
import io.github.johnnycube.kubekmp.auth.oidc.PendingAuthorization
import io.github.johnnycube.kubekmp.auth.oidc.Pkce
import io.github.johnnycube.kubekmp.auth.oidc.PkceChallenge
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadata
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadataException
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadataProblem
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.auth.oidc.RefusalReason
import io.github.johnnycube.kubekmp.auth.oidc.RevocationResult
import io.github.johnnycube.kubekmp.auth.oidc.ServerAllowList
import io.github.johnnycube.kubekmp.auth.oidc.ServerBinding
import io.github.johnnycube.kubekmp.auth.oidc.SessionResult
import io.github.johnnycube.kubekmp.auth.oidc.TokenEndpoint
import io.github.johnnycube.kubekmp.auth.oidc.TokenEndpointTimeoutException
import io.github.johnnycube.kubekmp.auth.oidc.TokenExpiry
import io.github.johnnycube.kubekmp.auth.oidc.TokenResponse
import io.github.johnnycube.kubekmp.auth.oidc.TokenRevocation
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.auth.oidc.TokenStore
import io.github.johnnycube.kubekmp.auth.oidc.TokenTypeHint
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// Every public declaration of kube-kmp-auth and kube-kmp-auth-ktor, as PublicApiCore.kt says.

private const val SKEW: Long = IdTokenClaims.DEFAULT_SKEW_SECONDS
private const val COOLDOWN: Long = OidcSessionManager.REFRESH_COOLDOWN_SECONDS
private const val MIN_AGE: Long = OidcSessionManager.MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS
private const val TTL: Long = PendingAuthorization.MAX_TTL_SECONDS
private const val MIN_LIFETIME: Long = TokenExpiry.MIN_LIFETIME_SECONDS
private const val MAX_LIFETIME: Long = TokenExpiry.MAX_LIFETIME_SECONDS
private const val MAX_SKEW: Long = TokenExpiry.MAX_REFRESH_SKEW_SECONDS
private const val CALLBACK_LENGTH: Int = AppLinkRedirects.MAX_CALLBACK_LENGTH
private const val EARLY_CALLBACKS: Int = AppLinkRedirects.MAX_EARLY_CALLBACKS
private const val OIDC_BODY: Long = OidcHttpConfig.DEFAULT_MAX_BODY_BYTES
private const val HEAD_BYTES: Int = LoopbackRedirectReceiver.MAX_HEAD_BYTES

private class OidcApi {
    fun identities(origin: ServerOrigin) {
        val identity = OidcIdentity(issuer = "https://example.org", clientId = "k", scopes = setOf("groups"), importedSessionId = null)
        val short = OidcIdentity(issuer = "https://example.org", clientId = "k", scopes = emptySet())
        val parts: List<Any?> = listOf(
            identity.issuer,
            identity.clientId,
            identity.importedSessionId,
            identity.scopes,
            identity.canonicalIssuer,
            identity.isImported,
            identity.key,
        )
        val imported: OidcIdentity = identity.imported(sessionId = "s")
        val list = ServerAllowList(identityKey = identity.key, servers = listOf(origin))
        val listShort = ServerAllowList(identityKey = identity.key)
        val listParts: List<Any> = listOf(list.identityKey, list.servers)
        val binding: ServerBinding = list.check(identity = identity, server = origin)
        val allowed: ServerAllowList = list.allow(server = origin)
        val removed: ServerAllowList = list.remove(server = origin)
        val bindings: List<ServerBinding> = listOf(
            ServerBinding.Allowed(updatedList = null),
            ServerBinding.ConsentRequired(server = origin, reason = ConsentReason.NEW_SERVER, allowedServerCount = 0),
            ServerBinding.Refused(reason = RefusalReason.NOT_HTTPS),
        )
        val updated: ServerAllowList? = ServerBinding.Allowed(updatedList = list).updatedList
        val consent = ServerBinding.ConsentRequired(server = origin, reason = ConsentReason.CA_CHANGED, allowedServerCount = 1)
        val consentParts: List<Any> = listOf(consent.server, consent.reason, consent.allowedServerCount)
        val refusal: RefusalReason = ServerBinding.Refused(reason = RefusalReason.CA_NOT_VERIFIED).reason
        val consentReasons: List<ConsentReason> = listOf(ConsentReason.CA_CHANGED, ConsentReason.NEW_SERVER)
        val refusalReasons: List<RefusalReason> = listOf(RefusalReason.CA_NOT_VERIFIED, RefusalReason.NOT_HTTPS)
    }

    fun claims(idToken: Secret, nonce: Secret) {
        val claims: IdTokenClaims? = IdTokenClaims.decode(idToken = idToken)
        if (claims == null) return
        val parts: List<Any?> = listOf(
            claims.issuer, claims.subject, claims.audience, claims.authorizedParty, claims.expiresAt, claims.issuedAt, claims.nonce,
            claims.email, claims.preferredUsername,
        )
        val problem: IdTokenProblem? = claims.validate(
            expectedIssuer = "https://example.org",
            clientId = "k",
            nonce = nonce,
            nowEpochSeconds = 1,
            allowedSkewSeconds = SKEW,
        )
        val problemByDefault: IdTokenProblem? = claims.validate(
            expectedIssuer = "https://example.org",
            clientId = "k",
            nonce = null,
            nowEpochSeconds = 1,
        )
        val same: Boolean = claims.sameIdentityAs(other = claims)
        val problems: List<IdTokenProblem> = listOf(
            IdTokenProblem.AUDIENCE_MISMATCH, IdTokenProblem.AUTHORIZED_PARTY_MISMATCH, IdTokenProblem.EXPIRED,
            IdTokenProblem.IDENTITY_CHANGED, IdTokenProblem.ISSUED_IN_FUTURE, IdTokenProblem.ISSUER_MISMATCH, IdTokenProblem.MALFORMED,
            IdTokenProblem.MISSING_EXPIRY, IdTokenProblem.MISSING_SUBJECT, IdTokenProblem.NONCE_MISMATCH,
        )
    }

    suspend fun sessions(
        store: TokenStore,
        endpoint: TokenEndpoint,
        revocation: TokenRevocation,
        clock: EpochClock,
        scope: CoroutineScope,
        identity: OidcIdentity,
        token: Secret,
        tokens: TokenSet,
        timeout: TokenEndpointTimeoutException,
    ) {
        val registry = OidcSessionRegistry(store = store, endpoint = endpoint, clock = clock, scope = scope, revocation = revocation)
        val shortRegistry = OidcSessionRegistry(store = store, endpoint = endpoint, clock = clock, scope = scope)
        val defaultTimeout: Duration = OidcSessionRegistry.DEFAULT_REFRESH_TIMEOUT
        val session: OidcSessionManager = registry.session(identity = identity)
        val sessionIdentity: OidcIdentity = session.identity
        val bearer: SessionResult = session.bearerToken()
        val afterRejection: SessionResult = session.onUnauthorized(rejectedToken = token)
        session.storeLogin(tokens = tokens)
        val logout: LogoutResult = session.logout()
        val results: List<SessionResult> = listOf(
            SessionResult.Valid(bearerToken = token),
            SessionResult.LoginRequired(reason = LoginReason.NO_SESSION),
            SessionResult.Unavailable(cause = timeout),
            SessionResult.RejectedByServer,
        )
        val resultParts: List<Any?> = listOf(
            SessionResult.Valid(bearerToken = token).bearerToken,
            SessionResult.LoginRequired(reason = LoginReason.NO_SESSION).reason,
            SessionResult.Unavailable(cause = null).cause,
        )
        val waited: Duration = timeout.timeout
        val loginReasons: List<LoginReason> = listOf(
            LoginReason.ID_TOKEN_REJECTED,
            LoginReason.MISSING_ID_TOKEN,
            LoginReason.NEEDS_REAUTHENTICATION,
            LoginReason.NO_REFRESH_TOKEN,
            LoginReason.NO_SESSION,
            LoginReason.REFRESH_REJECTED,
        )
        val logoutResults: List<LogoutResult> = listOf(
            LogoutResult.NOTHING_TO_REVOKE,
            LogoutResult.REVOCATION_FAILED,
            LogoutResult.REVOCATION_NOT_SUPPORTED,
            LogoutResult.REVOKED,
        )
    }

    fun authorization(identity: OidcIdentity, random: SecureRandomBytes, sha256: Sha256, idToken: Secret, state: Secret) {
        val pending: PendingAuthorization = PendingAuthorization.create(
            identity = identity,
            redirectUri = "http://localhost:8000",
            random = random,
            sha256 = sha256,
            nowEpochSeconds = 1,
            ttlSeconds = TTL,
        )
        val pendingByDefault: PendingAuthorization = PendingAuthorization.create(
            identity = identity,
            redirectUri = "http://localhost:8000",
            random = random,
            sha256 = sha256,
            nowEpochSeconds = 1,
        )
        val parts: List<Any> = listOf(
            pending.identity,
            pending.redirectUri,
            pending.state,
            pending.nonce,
            pending.pkce,
            pending.createdAtEpochSeconds,
            pending.ttlSeconds,
        )
        val url: String = pending.authorizationUrl(
            authorizationEndpoint = "https://example.org/auth",
            extraParameters = mapOf("prompt" to "login"),
        )
        val urlByDefault: String = pending.authorizationUrl(authorizationEndpoint = "https://example.org/auth")
        val callback: CallbackResult = pending.validateCallback(
            callbackUri = "http://localhost:8000/?code=c",
            nowEpochSeconds = 1,
            issuerParameterRequired = true,
        )
        val callbackByDefault: CallbackResult = pending.validateCallback(callbackUri = "http://localhost:8000/?code=c", nowEpochSeconds = 1)
        val idTokenProblem: IdTokenProblem? = pending.validateIdToken(idToken = idToken, nowEpochSeconds = 1)
        val success = CallbackResult.Success(code = state, codeVerifier = state, redirectUri = "http://localhost:8000")
        val successParts: List<Any> = listOf(success.code, success.codeVerifier, success.redirectUri)
        val error = CallbackResult.ProviderError(error = "access_denied", description = null)
        val errorParts: List<String?> = listOf(error.error, error.description)
        val rejected: CallbackProblem = CallbackResult.Rejected(problem = CallbackProblem.EXPIRED).problem
        val problems: List<CallbackProblem> = listOf(
            CallbackProblem.ALREADY_USED,
            CallbackProblem.EXPIRED,
            CallbackProblem.ISSUER_MISMATCH,
            CallbackProblem.ISSUER_MISSING,
            CallbackProblem.MALFORMED,
            CallbackProblem.MISSING_CODE,
            CallbackProblem.REDIRECT_MISMATCH,
            CallbackProblem.STATE_MISMATCH,
        )
        val challenge: PkceChallenge = Pkce.create(random = random, sha256 = sha256)
        val fromVerifier: PkceChallenge = Pkce.fromVerifier(verifier = state, sha256 = sha256)
        val randomToken: Secret = Pkce.randomToken(random = random, bytes = 32)
        val randomTokenByDefault: Secret = Pkce.randomToken(random = random)
        val own = PkceChallenge(verifier = state, challenge = "c")
        val challengeParts: List<Any> = listOf(own.verifier, own.challenge, own.method)
        val reserved: Set<String> = AuthorizationRequest.RESERVED_PARAMETERS
        val built: String = AuthorizationRequest.buildUrl(
            authorizationEndpoint = "https://example.org/auth",
            identity = identity,
            redirectUri = "http://localhost:8000",
            state = state,
            nonce = state,
            pkce = own,
            extraParameters = emptyMap(),
        )
        val builtByDefault: String = AuthorizationRequest.buildUrl(
            authorizationEndpoint = "https://example.org/auth",
            identity = identity,
            redirectUri = "http://localhost:8000",
            state = state,
            nonce = state,
            pkce = own,
        )
    }

    fun metadata(document: JsonObject, identity: OidcIdentity) {
        val url: String = ProviderMetadata.discoveryUrl(issuer = "https://example.org")
        val matches: Boolean = ProviderMetadata.issuerMatches(configuredIssuer = "https://example.org", discoveredIssuer = null)
        val metadata: ProviderMetadata = ProviderMetadata.fromJson(document = document, identity = identity)
        val parts: List<Any?> = listOf(
            metadata.issuer,
            metadata.authorizationEndpoint,
            metadata.tokenEndpoint,
            metadata.revocationEndpoint,
            metadata.issuerParameterSupported,
            metadata.tokenEndpointAuthMethodsSupported,
        )
        val refused = ProviderMetadataException(problem = ProviderMetadataProblem.INSECURE_ENDPOINT)
        val problem: ProviderMetadataProblem = refused.problem
        val problems: List<ProviderMetadataProblem> = listOf(
            ProviderMetadataProblem.INSECURE_ENDPOINT,
            ProviderMetadataProblem.ISSUER_MISMATCH,
            ProviderMetadataProblem.MISSING_AUTHORIZATION_ENDPOINT,
            ProviderMetadataProblem.MISSING_TOKEN_ENDPOINT,
            ProviderMetadataProblem.S256_NOT_SUPPORTED,
        )
    }

    suspend fun tokens(token: Secret, identity: OidcIdentity, store: TokenStore, endpoint: TokenEndpoint, revocation: TokenRevocation) {
        val tokens = TokenSet(
            idToken = token,
            refreshToken = token,
            expiresAtEpochSeconds = 100,
            obtainedAtEpochSeconds = 1,
            accessToken = null,
            needsReauthentication = false,
        )
        val short = TokenSet(idToken = token, refreshToken = null, expiresAtEpochSeconds = 100, obtainedAtEpochSeconds = 1)
        val parts: List<Any?> = listOf(
            tokens.idToken,
            tokens.refreshToken,
            tokens.expiresAtEpochSeconds,
            tokens.obtainedAtEpochSeconds,
            tokens.accessToken,
            tokens.needsReauthentication,
        )
        val response = TokenResponse(idToken = token, refreshToken = null, accessToken = token, expiresInSeconds = 300)
        val shortResponse = TokenResponse(idToken = token, refreshToken = null)
        val responseParts: List<Any?> = listOf(response.idToken, response.refreshToken, response.accessToken, response.expiresInSeconds)
        val fromResponse: TokenSet = TokenSet.fromResponse(response = response, nowEpochSeconds = 1)
        val expires: Long = TokenExpiry.expiresAt(idTokenExpiresAt = null, expiresInSeconds = 300, nowEpochSeconds = 1)
        val skew: Long = TokenExpiry.refreshSkew(tokens = tokens)
        val limits: List<Long> = listOf(MIN_LIFETIME, MAX_LIFETIME, MAX_SKEW, COOLDOWN, MIN_AGE)
        val loaded: TokenSet? = store.load(identityKey = identity.key)
        store.save(identityKey = identity.key, tokens = tokens)
        store.clear(identityKey = identity.key)
        val refresh: RefreshResult = endpoint.refresh(identity = identity, refreshToken = token)
        val refreshes: List<RefreshResult> = listOf(
            RefreshResult.Success(tokens = response),
            RefreshResult.InvalidGrant(description = null),
            RefreshResult.TransientFailure(cause = null),
        )
        val refreshParts: List<Any?> = listOf(
            RefreshResult.Success(tokens = response).tokens,
            RefreshResult.InvalidGrant(description = "d").description,
            RefreshResult.TransientFailure(cause = null).cause,
        )
        val revoked: RevocationResult = revocation.revoke(identity = identity, token = token, hint = TokenTypeHint.REFRESH_TOKEN)
        val hints: List<TokenTypeHint> = listOf(TokenTypeHint.ACCESS_TOKEN, TokenTypeHint.REFRESH_TOKEN)
        val revocations: List<RevocationResult> = listOf(
            RevocationResult.Revoked,
            RevocationResult.NotSupported,
            RevocationResult.Failed(cause = null),
        )
        val failedCause: Throwable? = RevocationResult.Failed(cause = null).cause
        val clock = EpochClock { 1 }
        val now: Long = clock.nowEpochSeconds()
        val ownEndpoint = TokenEndpoint { _, _ -> RefreshResult.InvalidGrant(description = null) }
        val ownRevocation = TokenRevocation { _, _, _ -> RevocationResult.NotSupported }
    }
}

private class OidcHttpApi {
    suspend fun client(
        engines: EnginePool<HttpClientEngine>,
        identity: OidcIdentity,
        callback: CallbackResult.Success,
        token: Secret,
        listener: OidcHttpListener,
    ) {
        val config = OidcHttpConfig(
            requestTimeout = 30.seconds,
            engineTimeouts = Timeouts(),
            maxBodyBytes = OIDC_BODY,
            metadataMaxAge = 60.minutes,
            userAgent = "app",
        )
        val shortConfig = OidcHttpConfig(maxBodyBytes = OIDC_BODY)
        val configParts: List<Any> = listOf(
            config.requestTimeout,
            config.engineTimeouts,
            config.maxBodyBytes,
            config.metadataMaxAge,
            config.userAgent,
        )
        val settings = OidcClientSettings(
            trust = TlsTrust.SystemRoots,
            clientSecret = token,
            clientAuthentication = ClientAuthentication.CLIENT_SECRET_BASIC,
        )
        val shortSettings = OidcClientSettings()
        val settingsParts: List<Any?> = listOf(settings.trust, settings.clientSecret, settings.clientAuthentication)
        val authentications: List<ClientAuthentication> = listOf(
            ClientAuthentication.AUTO,
            ClientAuthentication.CLIENT_SECRET_BASIC,
            ClientAuthentication.CLIENT_SECRET_POST,
        )
        val provider = OidcClientSettingsProvider { settings }
        val publicClients: OidcClientSettingsProvider = OidcClientSettingsProvider.PUBLIC_CLIENTS
        val forIdentity: OidcClientSettings = provider.settingsFor(identity = identity)
        val client = KtorOidcClient(
            engines = engines,
            settings = provider,
            config = config,
            listener = listener,
            timeSource = TimeSource.Monotonic,
        )
        val shortClient = KtorOidcClient(engines = engines)
        val metadata: ProviderMetadata = client.discover(identity = identity)
        client.forgetMetadata(identity = identity)
        val exchanged: TokenResponse = client.exchangeCode(identity = identity, metadata = metadata, callback = callback)
        val refreshed: RefreshResult = client.refresh(identity = identity, refreshToken = token)
        val revoked: RevocationResult = client.revoke(identity = identity, token = token, hint = TokenTypeHint.ACCESS_TOKEN)
    }

    fun errors(failure: OidcHttpException, event: OidcHttpEvent, listener: OidcHttpListener) {
        val parts: List<Any?> = listOf(
            failure.operation,
            failure.problem,
            failure.status,
            failure.oauthError,
            failure.errorDescription,
            failure.transportFailure,
            failure.metadataProblem,
        )
        val operations: List<OidcOperation> = listOf(
            OidcOperation.CODE_EXCHANGE,
            OidcOperation.DISCOVERY,
            OidcOperation.REFRESH,
            OidcOperation.REVOCATION,
        )
        val problems: List<OidcHttpProblem> = listOf(
            OidcHttpProblem.HTTP_STATUS,
            OidcHttpProblem.MALFORMED_RESPONSE,
            OidcHttpProblem.METADATA_REJECTED,
            OidcHttpProblem.OAUTH_ERROR,
            OidcHttpProblem.REDIRECT_REFUSED,
            OidcHttpProblem.RESPONSE_TOO_LARGE,
            OidcHttpProblem.TIMEOUT,
            OidcHttpProblem.TRANSPORT,
        )
        val eventParts: List<Any?> = listOf(
            event.operation,
            event.host,
            event.path,
            event.status,
            event.problem,
            event.elapsed,
            event.requestHeaders,
        )
        listener.onEvent(event = event)
        val own = OidcHttpListener { received -> received.host }
    }

    suspend fun login(
        client: KtorOidcClient,
        registry: OidcSessionRegistry,
        random: SecureRandomBytes,
        sha256: Sha256,
        clock: EpochClock,
        identity: OidcIdentity,
        session: OidcSessionManager,
        origin: ServerOrigin,
        allowLists: ServerAllowListStore,
    ) {
        val flow = OidcLoginFlow(http = client, registry = registry, random = random, sha256 = sha256, clock = clock)
        val receivers = LoopbackRedirectReceiver.factory(ports = LoopbackPort.KUBELOGIN, timeout = 5.minutes)
        val result: LoginResult = flow.login(
            identity = identity,
            receivers = receivers,
            openBrowser = { url -> check(url.isNotEmpty()) },
            extraParameters = emptyMap(),
        )
        val resultByDefault: LoginResult = flow.login(identity = identity, receivers = receivers, openBrowser = {})
        val beforeExchange: LoginResult = flow.login(
            identity = identity,
            receivers = receivers,
            openBrowser = {},
            extraParameters = emptyMap(),
            beforeExchange = {},
        )
        val beforeExchangeByDefault: LoginResult = flow.login(identity = identity, receivers = receivers, openBrowser = {
        }, beforeExchange = {})
        val loggedIn =
            LoggedInIdentity(identity = identity, issuer = "https://example.org", subject = "s", email = null, preferredUsername = "u")
        val loggedInParts: List<Any?> = listOf(
            loggedIn.identity,
            loggedIn.issuer,
            loggedIn.subject,
            loggedIn.email,
            loggedIn.preferredUsername,
            loggedIn.displayName,
        )
        val results: List<LoginResult> = listOf(
            LoginResult.Success(loggedIn = loggedIn),
            LoginResult.ProviderError(error = "access_denied", description = null),
            LoginResult.CallbackRejected(problem = CallbackProblem.STATE_MISMATCH),
            LoginResult.IdTokenRejected(problem = IdTokenProblem.EXPIRED),
        )
        val providerError = LoginResult.ProviderError(error = "access_denied", description = "no")
        val resultParts: List<Any?> = listOf(
            LoginResult.Success(loggedIn = loggedIn).loggedIn,
            providerError.error,
            providerError.description,
            LoginResult.CallbackRejected(problem = CallbackProblem.EXPIRED).problem,
            LoginResult.IdTokenRejected(problem = IdTokenProblem.EXPIRED).problem,
        )
        val source = OidcCredentialSource(session = session, server = origin, allowLists = allowLists)
        val credentials: Credentials = source.credentials()
        val retried: Credentials = source.onUnauthorized(rejected = credentials)
        val list: ServerAllowList = allowLists.load(identityKey = identity.key)
        allowLists.save(list = list)
    }

    suspend fun redirects(receiver: RedirectReceiver, factory: RedirectReceiverFactory, pending: PendingAuthorization) {
        val appLinks = AppLinkRedirects(redirectUri = "app://callback", timeout = 1.minutes)
        val appLinksShort = AppLinkRedirects(redirectUri = "app://callback")
        val delivered: Boolean = appLinks.deliver(callbackUri = "app://callback?code=c")
        val appLinkParts: List<Any> = listOf(appLinks.redirectUri, appLinks.hasWaitingLogin, CALLBACK_LENGTH, EARLY_CALLBACKS)
        val appLinkTimeout: Duration = AppLinkRedirects.DEFAULT_TIMEOUT
        val opened: RedirectReceiver = appLinks.open()
        val fromFactory: RedirectReceiver = factory.open()
        val uri: String = receiver.redirectUri
        val callback: CallbackResult = receiver.awaitCallback(validate = { callbackUri -> pending.validateCallback(callbackUri, 1) })
        receiver.close()
        val ports: List<LoopbackPort> = listOf(LoopbackPort.Fixed(number = 8000), LoopbackPort.Ephemeral)
        val numbers: List<Int> = listOf(LoopbackPort.Fixed(number = 8000).number, LoopbackPort.Ephemeral.number, ports.first().number)
        val kubelogin: List<LoopbackPort> =
            listOf(LoopbackPort.KUBELOGIN_PRIMARY, LoopbackPort.KUBELOGIN_SECONDARY) + LoopbackPort.KUBELOGIN
        val loopback: LoopbackRedirectReceiver = LoopbackRedirectReceiver.bind(ports = listOf(LoopbackPort.Ephemeral), timeout = 1.minutes)
        val loopbackByDefault: LoopbackRedirectReceiver = LoopbackRedirectReceiver.bind()
        val loopbackFactory: RedirectReceiverFactory = LoopbackRedirectReceiver.factory()
        val loopbackParts: List<Any> = listOf(
            loopback.port,
            loopback.redirectUri,
            HEAD_BYTES,
            LoopbackRedirectReceiver.READ_TIMEOUT,
            LoopbackRedirectReceiver.DEFAULT_TIMEOUT,
        )
        val loopbackCallback: CallbackResult = loopback.awaitCallback(validate = { callbackUri ->
            pending.validateCallback(callbackUri, 1)
        })
        loopback.close()
        val portsTaken = RedirectPortUnavailableException(ports = listOf(8000, 18000))
        val takenPorts: List<Int> = portsTaken.ports
    }

    fun timeout(timeout: RedirectTimeoutException) {
        val waited: Duration = timeout.timeout
    }
}

// A companion that holds only constants is never named by a call: these name it.
private val authCompanions: List<Any> = listOf(OidcSessionManager.Companion, OidcHttpConfig.Companion)
