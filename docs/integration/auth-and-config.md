# Integrating kube-kmp-auth and kube-kmp-config

How an app uses the OIDC and kubeconfig APIs. The KDoc of each type is authoritative; this page explains how the pieces fit
together. What a 1.x release may change is in the README, "What 1.x will keep".

## The API

### kube-kmp-core

`ServerOrigin.kt`, shared by auth, config and transport.

| Declaration | Purpose |
| --- | --- |
| `ServerOrigin.of(scheme, host, port, caSpkiSha256 = null)` | Canonical server identity: lowercase scheme and host, effective port, CA SPKI SHA-256 as 64 lowercase hex digits or null. `endpoint`, `isHttps`, `sameEndpoint(other)`, `withCaSpkiSha256(fp)` |
| `WebUrl.parse(text)` / `WebUrl.parseOrNull(text)` | Strict absolute http(s) URL. Rejects whitespace, control and non-ASCII characters, backslashes, bad escapes and dot segments. Keeps `path`, `query`, `fragment`; user info only as `hasUserInfo`, never its value |
| `InvalidUrlException(problem: UrlProblem)` | Carries the problem only, never the input |

### kube-kmp-crypto (`io.github.johnnycube.kubekmp.crypto`)

`kube-kmp-auth` exposes the module through `api`. `PlatformCrypto.sha256` and `PlatformCrypto.secureRandom` are the platform
implementations to pass to `PendingAuthorization.create` and `Pkce`. `Spki.certificatesFromPem`, `Spki.fromCertificate`,
`Spki.pinSha256` and `Spki.pinSha256Hex` compute CA pins; the hex form goes into `ServerOrigin.withCaSpkiSha256`.

### kube-kmp-auth (`io.github.johnnycube.kubekmp.auth.oidc`)

Identity and binding

| Declaration | Notes |
| --- | --- |
| `OidcIdentity(issuer, clientId, scopes, importedSessionId = null)` | `issuer` is kept as configured (exact comparisons); `canonicalIssuer` and the length-prefixed `key` (`oidc1:…`) are normalised. `scopes` always contains `openid`. `imported(sessionId)` and `isImported` for tokens from an imported file. Throws for a non-https issuer, blank client id or invalid scope token |
| `ServerAllowList(identityKey, servers)` | `check(identity, server): ServerBinding`, `allow(server)`, `remove(server)`. One entry per endpoint |
| `ServerBinding.Allowed(updatedList?)`, `ConsentRequired(server, reason, allowedServerCount)`, `Refused(reason)` | Outcome of `check` |
| `ConsentReason { NEW_SERVER, CA_CHANGED }`, `RefusalReason { NOT_HTTPS, CA_NOT_VERIFIED }` | |

Tokens and ports

| Declaration | Notes |
| --- | --- |
| `TokenSet(idToken: Secret?, refreshToken: Secret?, obtainedAtEpochSeconds, expiresAtEpochSeconds, accessToken: Secret? = null, needsReauthentication = false)` | Persist every property. An expiry before the issue time is refused: the two are swapped then. A store that does not know the issue time passes 0. `TokenSet.fromResponse(response, now)` |
| `TokenResponse(idToken, refreshToken, accessToken, expiresInSeconds: Long?)` | Parsed token endpoint response |
| `TokenExpiry.expiresAt(idTokenExpiresAt, expiresInSeconds, now)`, `refreshSkew(tokens)` | `min(exp, now + expires_in)` clamped to [30 s, 24 h]; skew `min(60 s, lifetime / 2)` |
| `TokenStore` | `load` runs before every request, under the identity's lock: fast, never waiting for the user, a throw while locked. The library keeps no copy. Failures reach the caller |
| `TokenEndpoint.refresh(identity, refreshToken: Secret): RefreshResult` | Contract in KDoc: `InvalidGrant` only for `invalid_grant`; may throw; no redirects; nothing returned or thrown carries tokens or bodies |
| `RefreshResult.Success(tokens: TokenResponse)`, `InvalidGrant(description)`, `TransientFailure(cause)` | `Success` wraps a `TokenResponse` |
| `TokenRevocation.revoke(identity, token: Secret, hint: TokenTypeHint): RevocationResult` | Optional, RFC 7009. `RevocationResult.Revoked`, `NotSupported`, `Failed(cause)` |
| `IdTokenClaims.decode(idToken: Secret): IdTokenClaims?`, `validate(expectedIssuer, clientId, nonce: Secret?, now, skew = 60)`, `sameIdentityAs(other)` | Payload only, no signature check. `IdTokenProblem` enum. `email` and `preferredUsername` are sanitized display values |

Sessions

| Declaration | Notes |
| --- | --- |
| `OidcSessionRegistry(store, endpoint, clock, scope, revocation = null, refreshTimeout = 30.seconds)` | One per process. `session(identity)` returns the one manager per identity key |
| `OidcSessionManager` | Constructor internal. `bearerToken()`, `onUnauthorized(rejectedToken: Secret)`, `storeLogin(tokens)`, `logout(): LogoutResult`. Constants `REFRESH_COOLDOWN_SECONDS = 10`, `MIN_TOKEN_AGE_FOR_REACTIVE_REFRESH_SECONDS = 30` |
| `SessionResult.Valid(bearerToken: Secret)`, `LoginRequired(reason)`, `Unavailable(cause)`, `RejectedByServer` | `RejectedByServer`: the API server refused a fresh token |
| `LoginReason` | Among others `ID_TOKEN_REJECTED`, `NEEDS_REAUTHENTICATION` |
| `LogoutResult { REVOKED, NOTHING_TO_REVOKE, REVOCATION_NOT_SUPPORTED, REVOCATION_FAILED }` | Local session is gone in every case |
| `TokenEndpointTimeoutException(timeout)` | Cause of `Unavailable` after a timeout |

Login

| Declaration | Notes |
| --- | --- |
| `PendingAuthorization.create(identity, redirectUri, random, sha256, now, ttlSeconds = 600)` | Fresh state, nonce, PKCE. Redirect URI: https, loopback http, or private-use scheme; no query or fragment |
| `PendingAuthorization.authorizationUrl(endpoint, extraParameters)` | |
| `PendingAuthorization.validateCallback(uri, now, issuerParameterRequired = false): CallbackResult` | Single use once the state matches |
| `PendingAuthorization.validateIdToken(idToken: Secret, now): IdTokenProblem?` | Issuer, audience, azp, subject, expiry, nonce |
| `CallbackResult.Success(code: Secret, codeVerifier: Secret, redirectUri)`, `ProviderError(error, description)`, `Rejected(problem: CallbackProblem)` | |
| `PkceChallenge(verifier: Secret, challenge)`, `Pkce.fromVerifier(Secret, sha256)`, `Pkce.randomToken(random, bytes = 16): Secret` | `randomToken` requires at least 16 bytes |
| `AuthorizationRequest.buildUrl(…, state: Secret, nonce: Secret, …)`, `RESERVED_PARAMETERS` | https endpoint without fragment or user info; reserved parameters rejected; `openid` always requested |
| `ProviderMetadata.fromJson(document, identity)`, `discoveryUrl(issuer)`, `issuerMatches(configured, discovered)` | Exact issuer match, https endpoints, S256. Exposes `authorizationEndpoint`, `tokenEndpoint`, `revocationEndpoint`, `issuerParameterSupported`, `tokenEndpointAuthMethodsSupported`. Throws `ProviderMetadataException(problem)` |

### kube-kmp-config (`io.github.johnnycube.kubekmp.config`)

Model and parsing

| Declaration | Notes |
| --- | --- |
| `ClusterEntry` | `certificateAuthorityFile`; `hasProxyUrl` instead of the address (the value may hold proxy credentials). `toString` drops user info from `server` |
| `UserEntry` | `token`, `clientKeyData`, `password` are `Secret`. `tokenFile`, `clientCertificateFile`, `clientKeyFile`, `impersonates` |
| `ExecConfig(command, args, env: Map<String, Secret>, apiVersion)` | `toString` shows command, arg count, env names |
| `AuthProviderConfig(name, config)` | `toString` shows keys only |
| `Kubeconfig.fromJson(root)` | Rejects duplicate cluster, user and context names. Lists skipped entries in `skippedEntries` |
| `Kubeconfig.fromYaml(text)` | Reads a kubeconfig file (YAML or JSON) through `KubeYaml` with `YamlLimits.Kubeconfig` and kubectl's scalar semantics. One document |
| `Kubeconfig.fromYamlAll(text)` | Reads a `---` separated paste of several files, one `Kubeconfig` each; empty documents are skipped |
| `Kubeconfig.parseJson(text)` | The same as `fromYaml`, since JSON is YAML: the same limits, and a duplicate key is rejected |
| `KubeconfigException(problem: KubeconfigProblem, location, detail = null)` | `MALFORMED` (location `line L, column C`), `NOT_AN_OBJECT`, `DUPLICATE_NAME` (location like `users[3]`, in `fromYamlAll` `document 2, users[3]`), `DUPLICATE_KEY` (a second `server:` and the like), `TOO_LARGE`, `UNSUPPORTED_YAML`, `MULTIPLE_DOCUMENTS`. `detail` is a fixed YAML reason. Never carries content |

Credential plans (`CredentialPlanner.plan(user)`)

| Plan | Meaning |
| --- | --- |
| `StaticToken(token: Secret)` | |
| `ClientCertificate(certificatePem, privateKey: PrivateKeyMaterial)` | `PrivateKeyMaterial.pemBytes()`, `wipe()`, `isWiped` |
| `Oidc(issuerUrl, clientId, clientSecret: Secret?, extraScopes)` | Issuer validated https, kept as written |
| `ImportedOidcSession(oidc, idToken: Secret?, refreshToken: Secret?)` | Legacy `auth-provider: oidc` with tokens |
| `UnsupportedUntilCloudLogin(cloud: CloudLogin)` | `CloudLogin.Eks/Gke/Aks` carry validated values and `droppedParameters`; `AzureEnvironment` enum |
| `NeedsFiles(references: List<FileReference>)` | `FileReference(field: FileField, path)` with sanitized path |
| `UnsupportedExec(command, args, envNames)` | Display-safe: redacted, sanitized, env names only |
| `UnsupportedAuthProvider(name)`, `BasicAuthUnsupported`, `Anonymous` | |
| `Rejected(reason: RejectionReason)` | `INVALID_ISSUER_URL`, `INVALID_CERTIFICATE_DATA`, `INVALID_KEY_DATA`, `INCOMPLETE_CLIENT_CERTIFICATE` |

Import report

| Declaration | Notes |
| --- | --- |
| `ImportReport.of(config)` | `contexts`, `credentials` (one plan per user name), `currentContext`, `skippedEntries` |
| `ContextReport` | `contextName`, `clusterName`, `userName`, `namespace`, `isCurrent`, `server: ServerReport?`, `tls: TlsMode`, `tlsServerName`, `auth: AuthKind`, `credential`, `issuerHost`, `findings`, derived `status: ImportStatus` |
| `ServerReport(url, origin: ServerOrigin, basePath)` | Canonical URL without user info |
| `TlsMode` | `CUSTOM_CA`, `SYSTEM_ROOTS`, `CUSTOM_CA_FILE`, `INSECURE_SKIP_VERIFY`, `PLAINTEXT_HTTP`, `INVALID` |
| `AuthKind` | One value per plan type, `AuthKind.of(plan)` |
| `ImportFinding(code: FindingCode, field)` | `field` names the kubeconfig field, never a value |
| `Severity`, `ImportStatus` | See the contract below |

## Login flow

`OidcLoginFlow` in `kube-kmp-auth-ktor` implements this sequence; see "OIDC over HTTP". The diagram shows what it
does, for a consumer that needs to run the steps itself (for example a future iOS receiver).

```
App                                   kube-kmp-auth                         Provider
 |  identity = OidcIdentity(...)        |                                     |
 |  GET discoveryUrl(issuer) ---------------------------------------------->  |
 |  ProviderMetadata.fromJson(doc, identity)  (exact issuer, https, S256)     |
 |  pending = PendingAuthorization.create(identity, redirectUri, ...)         |
 |  url = pending.authorizationUrl(metadata.authorizationEndpoint)            |
 |  open system browser (Custom Tabs / ASWebAuthenticationSession / loopback) |
 |  <------------------------------------------------ redirect to redirectUri |
 |  pending.validateCallback(uri, now, metadata.issuerParameterSupported)     |
 |    Success(code, verifier, redirectUri)                                    |
 |  beforeExchange()  (Android: wait until the app is in the foreground)      |
 |  POST token_endpoint (code, verifier, redirect_uri), no redirects -------> |
 |  <---------------------------------------------------- TokenResponse       |
 |  pending.validateIdToken(response.idToken, now) == null                    |
 |  registry.session(identity).storeLogin(TokenSet.fromResponse(resp, now))   |
 |  allowList.allow(serverOrigin with pinned CA)  (login itself is consent)   |
```

Rules:

1. Keep the `PendingAuthorization` in memory or in the vault, never in a saved-state bundle.
2. Loopback redirect: bind before opening the browser and fail closed if the port cannot be bound. Hand every
   request on the redirect path to `validateCallback`; only `Success` leads to a code exchange. App link redirect:
   hand every URL the platform opens the app with to `AppLinkRedirects.deliver`, which passes only URLs at exactly
   the redirect URI to the waiting logins' `validateCallback`; the same rule holds. `validateCallback` checks first
   that the query holds exactly one `state` and that it matches; until then every callback, however malformed, is
   `STATE_MISMATCH`, the one result that leaves the login waiting. So nobody who can reach the redirect can end a
   login without its state.
3. `ProviderError` with `login_required` or `interaction_required` after a silent re-authorization (`prompt=none`
   in `extraParameters`) means: show the interactive login. Other errors: show the sanitized `error` and stop.
4. Any `Rejected` or a non-null `validateIdToken` result: discard the response, show a generic login failure.
5. Create the identity with the issuer spelled exactly as the provider spells it (the discovery `issuer`).
   Identities that differ only in case, default port or trailing slash share a key and a manager, but the ID
   token checks compare against the configured spelling.

## Using a session

1. Create exactly one `OidcSessionRegistry` per process with an application-lifetime scope, a `TokenStore` on the
   vault, a `TokenEndpoint` and, when the provider has a revocation endpoint, a `TokenRevocation`. Get managers
   only through `session(identity)`.
2. Before sending a token to a server: let the transport verify TLS and pin the CA, then call
   `allowList.check(identity, origin.withCaSpkiSha256(pinned))`.
   - `Allowed(updatedList)`: send; persist `updatedList` if not null.
   - `ConsentRequired(server, reason, count)`: show the blocking consent screen naming `server.host` and the
     number of other clusters using the identity (the app knows the cluster count; `count` is the number of
     allowed servers). On consent persist `allow(server)`. `CA_CHANGED` uses the CA-change wording.
   - `Refused`: never send. `CA_NOT_VERIFIED` means pin first and check again.
3. Per request: `bearerToken()`.
   - `Valid(token)`: send `Authorization: Bearer token.reveal()`.
   - On a 401 of a read call `onUnauthorized(token)` once and retry once if it returns `Valid`. Never loop. A write
     (an exec, a port-forward) is never sent again: after the API server's own 401 (`isCredentialRejection`) call
     `onUnauthorized(token)` once, so the next request carries the new token, and fail the write; after any other
     401 (an admission webhook's) leave the session alone. kube-kmp-client does both (`CredentialExecutor`).
   - `RejectedByServer`: fail the request as unauthenticated; tell the user the cluster does not accept this
     identity (audience, issuer or RBAC). Do not offer a re-login as the fix.
   - `LoginRequired(reason)`: show one login prompt. `MISSING_ID_TOKEN` and `NEEDS_REAUTHENTICATION`: try a
     silent re-authorization first. `ID_TOKEN_REJECTED`: interactive login. The manager makes no further
     endpoint calls until `storeLogin`.
   - `Unavailable(cause)`: transient; show offline or retry later. Callers within 10 s share the failure.
4. Logout and removal of an identity's last cluster: `logout()`. On `REVOCATION_FAILED` tell the user the provider
   may keep the session until the refresh token expires.
5. Persist the new `TokenSet` fields. The identity key format changed to `oidc1:…`; tokens stored under older keys
   are orphaned (acceptable before the first release).

## OIDC over HTTP (kube-kmp-auth-ktor)

The login with PKCE and a loopback or app link redirect, and the refresh over HTTP.

### Why a separate module

`kube-kmp-auth` stays pure: no Ktor, no transport, so the session logic and its guarantees are tested without an
HTTP stack. `kube-kmp-auth-ktor` (package `io.github.johnnycube.kubekmp.auth.http`) holds everything that does
I/O for OIDC. It depends on auth, transport and `ktor-client-core`, not on `kube-kmp-client`: it takes the
process's `EnginePool<HttpClientEngine>`, which is `KubeEngines.tls`.

### API

```kotlin
// common
class KtorOidcClient(
    engines: EnginePool<HttpClientEngine>,                       // KubeEngines.tls
    settings: OidcClientSettingsProvider = OidcClientSettingsProvider.PUBLIC_CLIENTS,
    config: OidcHttpConfig = OidcHttpConfig(),                   // requestTimeout 30 s, maxBodyBytes 256 KiB, metadataMaxAge 1 h
    listener: OidcHttpListener? = null,                          // redacted events, no bodies
    timeSource: TimeSource = TimeSource.Monotonic,
) : TokenEndpoint, TokenRevocation {
    suspend fun discover(identity: OidcIdentity): ProviderMetadata          // cached, validated
    suspend fun forgetMetadata(identity: OidcIdentity)
    suspend fun exchangeCode(identity: OidcIdentity, metadata: ProviderMetadata, callback: CallbackResult.Success): TokenResponse
    override suspend fun refresh(identity: OidcIdentity, refreshToken: Secret): RefreshResult
    override suspend fun revoke(identity: OidcIdentity, token: Secret, hint: TokenTypeHint): RevocationResult
}
class OidcClientSettings(trust: TlsTrust = SystemRoots, clientSecret: Secret? = null, clientAuthentication = ClientAuthentication.AUTO)
fun interface OidcClientSettingsProvider { suspend fun settingsFor(identity: OidcIdentity): OidcClientSettings }
enum class ClientAuthentication { AUTO, CLIENT_SECRET_BASIC, CLIENT_SECRET_POST }
class OidcHttpException(operation: OidcOperation, problem: OidcHttpProblem, status, oauthError, errorDescription, transportFailure, metadataProblem)
enum class OidcOperation { DISCOVERY, CODE_EXCHANGE, REFRESH, REVOCATION }
enum class OidcHttpProblem { TRANSPORT, TIMEOUT, REDIRECT_REFUSED, RESPONSE_TOO_LARGE, HTTP_STATUS, OAUTH_ERROR, MALFORMED_RESPONSE, METADATA_REJECTED }

class OidcCredentialSource(session: OidcSessionManager, server: ServerOrigin, allowLists: ServerAllowListStore) : CredentialSource
interface ServerAllowListStore { suspend fun load(identityKey: String): ServerAllowList; suspend fun save(list: ServerAllowList) }

interface RedirectReceiver : AutoCloseable {
    val redirectUri: String
    suspend fun awaitCallback(validate: (callbackUri: String) -> CallbackResult): CallbackResult
}
fun interface RedirectReceiverFactory { suspend fun open(): RedirectReceiver }
class RedirectPortUnavailableException(ports: List<Int>)
class RedirectTimeoutException(timeout: Duration)
class AppLinkRedirects(redirectUri: String, timeout: Duration = 5.minutes) : RedirectReceiverFactory {
    val redirectUri: String
    val hasWaitingLogin: Boolean
    fun deliver(callbackUri: String): Boolean
    companion object { DEFAULT_TIMEOUT = 5.minutes; MAX_CALLBACK_LENGTH = 8192; MAX_EARLY_CALLBACKS = 8 }
}

class OidcLoginFlow(http: KtorOidcClient, registry: OidcSessionRegistry, random: SecureRandomBytes, sha256: Sha256, clock: EpochClock) {
    suspend fun login(
        identity: OidcIdentity,
        receivers: RedirectReceiverFactory,
        beforeExchange: suspend () -> Unit = {},
        extraParameters: Map<String, String> = emptyMap(),
        openBrowser: suspend (authorizationUrl: String) -> Unit,       // last: the lambda after the parentheses
    ): LoginResult
}
sealed interface LoginResult { Success(loggedIn: LoggedInIdentity); ProviderError(error, description); CallbackRejected(problem); IdTokenRejected(problem) }
class LoggedInIdentity(identity, issuer, subject, email: String?, preferredUsername: String?) { val displayName: String }

// jvmMain (JVM and Android)
sealed interface LoopbackPort { Fixed(number); Ephemeral; companion { KUBELOGIN_PRIMARY = 8000; KUBELOGIN_SECONDARY = 18000; KUBELOGIN } }
class LoopbackRedirectReceiver : RedirectReceiver {
    val port: Int
    companion object {
        fun bind(ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN, timeout: Duration = 5.minutes): LoopbackRedirectReceiver
        fun factory(ports: List<LoopbackPort> = LoopbackPort.KUBELOGIN, timeout: Duration = 5.minutes): RedirectReceiverFactory
    }
}
```

### Redirect URI

The caller chooses the redirect of each login by the `RedirectReceiverFactory` it passes to `login`: the loopback
receiver or `AppLinkRedirects`. An app can use the loopback redirect by default and the app link where the user
turned it on for a cluster.

#### Loopback

The redirect is RFC 8252 section 7.3 loopback, in kubelogin's form: `http://localhost:8000`, or
`http://localhost:18000` when 8000 is taken, without path (kubelogin's `oauth2cli` builds
`http://localhost:<port>` with an empty callback path and accepts the callback on `/`). A client registration made
for kubelogin therefore works unchanged. `LoopbackPort.Ephemeral` picks a free port; it needs a provider that
accepts any loopback port, as RFC 8252 requires and Dex does for public clients.

The listener binds `127.0.0.1` and, where the device has it, `::1` on the same port, before the browser opens: `localhost`
is both, and a browser may try either first. It fails closed with `RedirectPortUnavailableException` when no candidate
port is free on both, so no other program can hold the second address and get the code. It accepts exactly one `GET /`
with a `Host` of `localhost:<port>`, `127.0.0.1:<port>` or `[::1]:<port>`, passes it to `PendingAuthorization.validateCallback` (state
before code; a request without the login's one `state` does not end the login, however malformed), answers with a
static page that reflects no input (`no-store`, `no-referrer`, CSP `default-src
'none'`) and closes. Other paths, methods, hosts and malformed heads get a static error and do not count. Heads
are limited to 8 KiB and 10 s per connection, and up to 16 connections are served side by side, so a silent one does not
hold up the callback; the whole wait to 5 minutes (`RedirectTimeoutException`);
cancellation closes the socket at once.

#### App link

`AppLinkRedirects(redirectUri)` is RFC 8252 section 7.2: an https URL on a domain the app owns, for example
`https://app.example.org/oidc/callback`. The platform opens the app with the callback URL only when it
verified that the domain names the app (Android App Links with `/.well-known/assetlinks.json`, iOS universal links);
otherwise the browser loads the URL as a web page and the login times out. The redirect URI is a canonical https URL
without user info, query or fragment; the provider must list it as an allowed redirect URI of the client.

One instance serves the process. `open()` is the receiver factory of a login; the platform's link handler calls
`deliver(callbackUri)` with the URL it was opened with. That URL is untrusted: on Android any app can start the
exported activity with any URL. `deliver` refuses at once a URL over 8 KiB, with characters outside printable ASCII,
or at another scheme, host, port or path than the redirect URI. Each waiting login checks every other URL at once,
on the caller's thread, with its `validateCallback`: state first, then single use, expiry and `iss`, exactly as for
loopback. Only a URL with the login's one `state` ends that login, as success or failure; a URL without it, however
malformed, leaves every login waiting, so overlapping logins each take their own callback. `deliver` answers true
only when a login took the URL as its answer, so the app can act on true (come to the front, which closes the
browser tab) without a forged URL changing anything the user sees. Without a waiting login a URL is dropped. A
login keeps at most 8 URLs that arrive before it waits for its callback, and none after. The wait ends after 5
minutes (`RedirectTimeoutException`) or on cancellation, and the login's receiver is gone with it.

### HTTP rules

- Every request runs on `engines.engineFor(EngineSpec(TlsConfig(settings.trust), config.engineTimeouts,
  TransportLimits()))`: system roots, or the provider's own CA (`TlsTrust.CustomCa`, optionally `Pinned`). An
  `InsecureAcknowledged` trust is refused for providers.
- No redirects (`REDIRECT_REFUSED`), bodies bounded, every exchange bounded by `requestTimeout`.
- Every request is sent once, never again: neither the client nor the OkHttp engine retries. A token request whose
  connection broke after it was sent is `TRANSPORT` with `ConnectionLost`, for a refresh a `TransientFailure`. Sent
  twice, a refresh with a rotating refresh token would come back as `invalid_grant` and end the session
  (`OidcNoResendTest`). Before 0.5.0 OkHttp itself sent a token request again after a `503` with `Retry-After: 0`;
  the engines now make every request body one-shot, so the 503 is the answer.
- Discovery: `GET <issuer>/.well-known/openid-configuration`, then `ProviderMetadata.fromJson` (exact issuer, https
  endpoints, S256). Problems are `METADATA_REJECTED` with `metadataProblem`.
- Client authentication: a public client sends `client_id` in the body. With a client secret, `AUTO` uses
  `client_secret_basic` (form-encoded id and secret, RFC 6749 2.3.1) unless the provider lists only
  `client_secret_post`.
- Refresh follows the `TokenEndpoint` contract: `invalid_grant` with status 400 or 401 is `InvalidGrant` (sanitized
  description), everything else `TransientFailure(OidcHttpException)`, including other OAuth errors, discovery
  failures, timeouts and redirects. `CancellationException` is rethrown. The session manager passes on only the
  cancellation of its own scope; one that the endpoint threw by itself is a transient failure.
- Revocation: RFC 7009 form `token`, `token_type_hint`, client authentication. `NotSupported` without
  `revocation_endpoint`, `Failed` for anything but 200.
- `OidcHttpException` carries operation, problem, status, the OAuth error code and the transport failure; never a
  token, body, header or cause. `errorDescription` is sanitized provider text and not part of the message.
- `OidcHttpListener` gets operation, host, path, status, problem, time and headers after `SensitiveHeaders.redact`.

### App-side wiring (Android)

1. Once per process, next to `KubeEngines.platformDefault()`:

   ```kotlin
   val oidc = KtorOidcClient(engines.tls, settings = { identity -> vault.oidcSettings(identity) })
   val registry = OidcSessionRegistry(VaultTokenStore(vault), endpoint = oidc, clock = { System.currentTimeMillis() / 1000 },
       scope = applicationScope, revocation = oidc)
   val loginFlow = OidcLoginFlow(oidc, registry, PlatformCrypto.secureRandom, PlatformCrypto.sha256, clock)
   ```

   `vault.oidcSettings(identity)` returns `OidcClientSettings(trust, clientSecret)`: the kubeconfig's
   `client-secret` (from the `CredentialPlanner` `Oidc` plan, kept in the vault) and, for an in-house provider,
   `TlsTrust.CustomCa(pem)`. Public providers need `OidcClientSettings()`.

2. `TokenStore` on the vault. Persist every field of `TokenSet`, including `obtainedAtEpochSeconds` and
   `needsReauthentication`; call `reveal()` only to write the encrypted record. `save` must be durable before it
   returns, and `load` must neither be slow nor wait for the user: it runs before every request, under the identity's
   lock. Throw while the vault is locked. A later minor release may add a property to `TokenSet`, with a default that
   is safe for a store that does not keep it yet. Example record: `{idToken, refreshToken, accessToken, expiresAt, obtainedAt, needsReauthentication}`
   encrypted with a non-exportable Keystore key, under `identity.key`.

3. Identity from a kubeconfig `Oidc(issuerUrl, clientId, clientSecret, extraScopes)` plan:
   `OidcIdentity(issuerUrl, clientId, extraScopes + "offline_access")` (drop `offline_access` if the provider or
   the app decides against offline sessions; finding 19). Spell the issuer exactly as the provider does.

4. Login, from a scope that survives configuration changes (a ViewModel), because the app goes to the background
   while Custom Tabs is open. The loopback redirect:

   ```kotlin
   val result = loginFlow.login(
       identity,
       receivers = LoopbackRedirectReceiver.factory(),                      // 8000, then 18000
       beforeExchange = { foreground.first { it } },                        // see below
   ) { url -> CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url)) }
   ```

   The app needs the `INTERNET` permission for the listener; the network security config does not apply to it,
   because the browser, not the app, makes the cleartext loopback request. If the process dies while the browser
   is open, the login is lost and times out; start it again. Never put the authorization URL or anything from it
   into saved state.

   Pass `beforeExchange` and suspend in it until the app is in the foreground again. While the Custom Tab covers
   the app, Android blocks the app's network a few seconds after it left the foreground (seen on Android 17 as the
   blocked reason `APP_BACKGROUND` in `dumpsys netpolicy`); loopback stays open, so the redirect arrives, but a code
   exchange started then fails: the resolver refuses the app's DNS lookups at once, and a connection to an IP
   address times out. A login through the provider's session returns within those seconds and works; one where the
   user types a password does not. The library puts no bound on the wait; only the provider's code lifetime limits
   it. Bound it yourself and fail the login when it runs out; nothing is exchanged then, and nothing is exchanged
   after a cancel either, even if `beforeExchange` swallows the cancellation.

   The app link redirect: one `AppLinkRedirects` per process, passed as `receivers`, and an exported activity with
   an `android:autoVerify="true"` intent filter for exactly the redirect URI's scheme, host and path that calls
   `deliver(intent.data.toString())` and finishes. Treat the intent as untrusted; `deliver` checks everything the
   login needs. Bring the app to the front only when `deliver` answers true. Publish `/.well-known/assetlinks.json` on the domain with the package name and the SHA-256 of every
   certificate the app is signed with. `beforeExchange` applies as for loopback.

5. Results:

   | Outcome | UI |
   | --- | --- |
   | `LoginResult.Success(loggedIn)` | Show `loggedIn.displayName` and the issuer. The login is the consent for the cluster it was started from: persist `allowList.allow(origin with pinned CA)` |
   | `ProviderError("access_denied", _)` | The user cancelled. Back to the cluster screen |
   | `ProviderError("login_required" or "interaction_required", _)` after `prompt=none` | Start the interactive login |
   | `ProviderError(other, description)` | Show the sanitized `error` and `description` |
   | `CallbackRejected`, `IdTokenRejected` | Generic "login failed"; nothing was stored |
   | `RedirectPortUnavailableException(ports)` | "Ports 8000 and 18000 are in use by another app"; offer to retry |
   | `RedirectTimeoutException` | "The login was not completed in time" |
   | `OidcHttpException` | Map `problem`: `TRANSPORT`/`TIMEOUT` offline, `METADATA_REJECTED` misconfigured issuer, `OAUTH_ERROR` show `oauthError` |

6. Per cluster: `ClusterConnection(endpoint, tls, OidcCredentialSource(registry.session(identity),
   endpoint.origin.withCaSpkiSha256(pin.hex), allowListStore))`. `ServerAllowListStore` is the app's persisted
   allow-list per identity key. The source maps session results and bindings as in
   `transport-and-client.md`, "Mapping the OIDC session onto CredentialSource"; it never throws except when the
   caller is cancelled. Make one source per connection, from that connection's own `endpoint`: nothing compares the two.
   Only use it with a connection whose certificate is verified. The allow-list sees the address and the pin, not the
   TLS trust: a server allowed without a pin passes also over `InsecureAcknowledged`, where anybody in between would
   get the token.

7. Logout: `registry.session(identity).logout()`; revocation runs when the provider advertises an endpoint.

8. Provider registration: a public client with redirect URIs `http://localhost:8000` and
   `http://localhost:18000`, like kubelogin, and the app link's https URL where the app uses it. Confidential
   clients work too (client secret in the vault).

### Tests

- `commonTest`: `KtorOidcClientTest` (discovery and cache, issuer and https checks, typed failures, no redirects,
  body limits declared and streamed, code exchange form, basic and post client authentication, refresh parsing,
  error mapping, timeout on virtual time, cancellation, no secrets in errors or events, provider trust, revocation),
  `OidcCredentialSourceTest` (the mapping table with its problems, binding before every token, after a 401 too),
  `OidcLoginFlowTest` (whole flow with a fake provider and a fake browser: success, forged state, provider error,
  nonce mismatch, missing ID token, refused code, the exchange waiting for `beforeExchange`, a failing
  `beforeExchange`, a cancel during it, also one it swallows), `AppLinkRedirectsTest` (the whole flow through the app
  link with a fake provider: the https redirect URI in the request and the exchange, forged, missing, repeated and
  malformed state and queries that neither end nor complete the login and are not taken, a wrong or missing `iss`,
  URLs at another scheme, host, port or path, too long or not ASCII, no waiting login, replay after the login,
  cancellation, overlapping logins, an answer before the login waits, the bound on early URLs, the redirect URI's
  form).
- `jvmTest`: `LoopbackRedirectReceiverTest` on real sockets (redirect URI form, loopback only, callback page,
  forged state, malformed queries without the one right state, wrong path, method, absolute target, oversized head,
  Host header, taken and wildcard-held ports, `::1`, silent connections, fallback port, timeout, cancellation), `LoopbackLoginFlowTest` (fake provider, real loopback, simulated browser).
- Live: `LiveDexLoginTest`, gated by `KUBEKMP_IT_DEX_ISSUER`; see `kube-kmp-auth-ktor/dex/README.md`.

## Kubeconfig import

1. Parse with `Kubeconfig.fromYaml(text)` (it reads JSON too). For a paste that may hold several files use
   `Kubeconfig.fromYamlAll(text)` and let the user pick. On `KubeconfigException` show the problem, location and
   detail; never log the input. Parse on `Dispatchers.Default`; the input limit is 1 MiB.
2. `ImportReport.of(config)` and build the review screen from it. Do not re-derive TLS or credential decisions.
3. Show per context: name, `server.url`, `tls`, `auth`, `issuerHost`, `namespace`, `isCurrent`, and every finding.
4. Apply the user's choices per cluster (opt-ins, provided files, replacement credentials). Contexts with status
   `BLOCKED` are not imported.
5. Credentials: import each user's plan once from `report.credentials` (contexts share the instance).
   - `ClientCertificate`: import `privateKey.pemBytes()` as a non-exportable Keystore key, then `wipe()`.
   - `ImportedOidcSession`: store the tokens under `identity.imported(Pkce.randomToken(random).reveal())`, never
     under the identity a login creates, mark it unverified, and allow only the servers of this import. A later
     login replaces it.
   - `UnsupportedUntilCloudLogin`: import the cluster without credentials. Nothing may send a cloud token.
   - Embedded secrets go straight into the vault; drop the parsed tree afterwards (its Strings cannot be wiped).
6. Transport: append request paths to `server.basePath`, never resolve against it. Use `tlsServerName` for
   verification and SNI. A CA from the file replaces the system roots for that cluster only.

### Status

`ContextReport.status` is the most severe finding: `BLOCKING` gives `BLOCKED`, `NEEDS_INPUT` gives
`NEEDS_INPUT`, `NEEDS_OPT_IN` gives `NEEDS_OPT_IN`, everything else `READY`.

| Severity | Expected UI |
| --- | --- |
| `INFO` | Show as a note. No action |
| `WARNING` | Show with a warning icon. Imported; something from the file is ignored |
| `NEEDS_OPT_IN` | Per-cluster opt-in control, off by default, with a permanent warning badge once on. Never allowed on production clusters |
| `NEEDS_INPUT` | The cluster is imported but unusable until the user supplies a file or a replacement credential. Offer the picker or credential form |
| `BLOCKING` | Not importable. Explain why; the user must fix the file |

### Every finding

| `FindingCode` | Severity | Field | Expected UI handling |
| --- | --- | --- | --- |
| `CLUSTER_NOT_FOUND` | BLOCKING | `context.cluster` | "The context points to a cluster that is not in the file." Skip the context |
| `USER_NOT_FOUND` | BLOCKING | `context.user` | "The context points to a user that is not in the file." Skip the context |
| `SERVER_URL_INVALID` | BLOCKING | `cluster.server` | "The server address is not a valid http or https URL." Skip. The rules are those of `ServerEndpoint`: no `_` in the host, plain names in the path |
| `SERVER_URL_HAS_USER_INFO` | BLOCKING | `cluster.server` | "The server address contains a user name or password." Skip; never show the URL as written |
| `SERVER_URL_HAS_QUERY` | BLOCKING | `cluster.server` | "The server address contains a query." Skip |
| `SERVER_URL_HAS_FRAGMENT` | BLOCKING | `cluster.server` | "The server address contains a fragment." Skip |
| `SKIP_VERIFY_WITH_CA` | BLOCKING | `cluster.insecure-skip-tls-verify` | "The file both disables certificate checks and provides a CA." Skip; the user must choose one in the file |
| `CA_DATA_INVALID` | BLOCKING | `cluster.certificate-authority-data` | "The CA certificate in the file is not valid." Skip. Also a bundle that holds a private key |
| `TLS_SERVER_NAME_INVALID` | BLOCKING | `cluster.tls-server-name` | "The TLS server name is not a host name." Skip. The rules are those of `TlsConfig.serverName`: a DNS name, no `_`, no dot at the end |
| `PLAINTEXT_HTTP` | NEEDS_OPT_IN | `cluster.server` | Opt-in "Connect without encryption". Badge permanently. Credentials are never sent (see next row) |
| `INSECURE_SKIP_TLS_VERIFY` | NEEDS_OPT_IN | `cluster.insecure-skip-tls-verify` | Opt-in "Connect without verifying the certificate". Badge permanently. Never on production. Without opt-in, offer to import with verification on |
| `FILE_NOT_READ` | NEEDS_INPUT | `cluster.certificate-authority`, `user.client-certificate`, `user.client-key`, `user.tokenFile` | "The file refers to a file on another computer." Offer a file picker for that field; show the sanitized path from the plan's `FileReference` as a hint. Never resolve the path |
| `CLOUD_LOGIN_REQUIRED` | NEEDS_INPUT | `user` | "Cloud login for EKS, GKE and AKS comes later." Import without credentials or offer a replacement credential |
| `EXEC_PLUGIN_UNSUPPORTED` | NEEDS_INPUT | `user.exec` | Show `command`, `args`, `envNames` from the plan (already redacted and sanitized) and ask for a replacement credential |
| `AUTH_PROVIDER_UNSUPPORTED` | NEEDS_INPUT | `user.auth-provider` | Show the provider name and ask for a replacement credential |
| `BASIC_AUTH_UNSUPPORTED` | NEEDS_INPUT | `user.username` | "Kubernetes no longer supports user name and password." Ask for a replacement credential |
| `CREDENTIAL_INVALID` | NEEDS_INPUT | `user` | Show the plan's `RejectionReason` and ask for a replacement credential |
| `PROXY_URL_UNSUPPORTED` | WARNING | `cluster.proxy-url` | "The proxy in the file is ignored." The connection is direct, or goes through the proxy of the system if one is set. The cluster may be unreachable |
| `CREDENTIALS_WITHHELD_OVER_HTTP` | WARNING | `cluster.server` | "Your credential will not be sent over an unencrypted connection; requests run anonymously" |
| `IMPERSONATION_UNSUPPORTED` | WARNING | `user.as` | "Impersonation is ignored; requests run as the user itself, which may have more rights" |
| `IMPORTED_SESSION_UNVERIFIED` | WARNING | `user.auth-provider` | "Uses a session copied from the file. Log in to replace it." Mark the identity as unverified until login |
| `NAMESPACE_INVALID` | WARNING | `context.namespace` | "The default namespace is not valid and was dropped" |
| `CLOUD_PARAMETER_DROPPED` | INFO | `user.<flag>` | "A cloud setting failed validation and was ignored" |

`ImportReport.skippedEntries` (for example `clusters[2]`) lists entries without a name, server or cluster
reference; show them as a summary line.
