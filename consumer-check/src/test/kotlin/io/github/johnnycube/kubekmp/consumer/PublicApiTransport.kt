@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.UrlProblem
import io.github.johnnycube.kubekmp.core.WebUrl
import io.github.johnnycube.kubekmp.crypto.CertificateFormatException
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import io.github.johnnycube.kubekmp.crypto.Spki
import io.github.johnnycube.kubekmp.transport.AttemptOutcome
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.CaPinning
import io.github.johnnycube.kubekmp.transport.ClientIdentity
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialExecutor
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.Credentials
import io.github.johnnycube.kubekmp.transport.EngineFactory
import io.github.johnnycube.kubekmp.transport.EngineKey
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.HttpMethod
import io.github.johnnycube.kubekmp.transport.InsecureTlsApi
import io.github.johnnycube.kubekmp.transport.InvalidServerUrlException
import io.github.johnnycube.kubekmp.transport.JvmClientIdentity
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.RetryDecision
import io.github.johnnycube.kubekmp.transport.RetryPolicy
import io.github.johnnycube.kubekmp.transport.SensitiveHeaders
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.yaml.KubeYaml
import io.github.johnnycube.kubekmp.yaml.YamlDecodeException
import io.github.johnnycube.kubekmp.yaml.YamlDocument
import io.github.johnnycube.kubekmp.yaml.YamlEncodeOptions
import io.github.johnnycube.kubekmp.yaml.YamlLimits
import io.github.johnnycube.kubekmp.yaml.YamlPosition
import io.github.johnnycube.kubekmp.yaml.YamlSchema
import io.ktor.client.engine.HttpClientEngine
import kotlinx.serialization.json.JsonElement
import javax.net.ssl.X509KeyManager
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Every public declaration of kube-kmp-crypto, kube-kmp-yaml and kube-kmp-transport, as PublicApiCore.kt says.

private const val USER_AGENT: String = TransportConfig.DEFAULT_USER_AGENT

private class CryptoApi {
    fun ports(der: ByteArray) {
        val sha256: Sha256 = PlatformCrypto.sha256
        val random: SecureRandomBytes = PlatformCrypto.secureRandom
        val digest: ByteArray = sha256.digest(input = der)
        val bytes: ByteArray = random.next(size = 16)
        val own = Sha256 { input -> input }
        val ownRandom = SecureRandomBytes { size -> ByteArray(size) }
    }

    fun spki(pem: String, der: ByteArray, sha256: Sha256) {
        val certificates: List<ByteArray> = Spki.certificatesFromPem(pem = pem)
        val spki: ByteArray = Spki.fromCertificate(certificateDer = der)
        val pin: String = Spki.pinSha256(certificateDer = der, sha256 = sha256)
        val hex: String = Spki.pinSha256Hex(certificateDer = der, sha256 = sha256)
        val refused = CertificateFormatException(reason = "not a certificate")
        val reason: String = refused.reason
    }
}

private class YamlApi {
    fun decode(text: String, element: JsonElement) {
        val one: JsonElement = KubeYaml.decode(text = text, limits = YamlLimits.Kubeconfig, schema = YamlSchema.Kubernetes)
        val oneByDefault: JsonElement = KubeYaml.decode(text = text)
        val all: List<JsonElement> = KubeYaml.decodeAll(text = text, limits = YamlLimits.Manifests, schema = YamlSchema.Core)
        val allByDefault: List<JsonElement> = KubeYaml.decodeAll(text = text)
        val positioned: List<YamlDocument> = KubeYaml.decodeAllWithPositions(
            text = text,
            limits = YamlLimits.Descriptor,
            schema = YamlSchema.Kubernetes,
        )
        val positionedByDefault: List<YamlDocument> = KubeYaml.decodeAllWithPositions(text = text)
        val written: String = KubeYaml.encode(element = element, options = YamlEncodeOptions(sortKeys = true, maxDepth = 64))
        val writtenByDefault: String = KubeYaml.encode(element = element)
        val writtenAll: String = KubeYaml.encodeAll(elements = listOf(element), options = YamlEncodeOptions(sortKeys = true))
        val writtenAllByDefault: String = KubeYaml.encodeAll(elements = listOf(element))
    }

    fun types(element: JsonElement) {
        val position = YamlPosition(line = 1, column = 2)
        val positionParts: List<Int> = listOf(position.line, position.column)
        val document = YamlDocument(element = element, positions = mapOf("/a" to position))
        val documentParts: List<Any> = listOf(document.element, document.positions)
        val options = YamlEncodeOptions(sortKeys = false, maxDepth = 32)
        val optionParts: List<Any> = listOf(options.sortKeys, options.maxDepth)
        val limits = YamlLimits(
            maxInputChars = 1024,
            maxDepth = 16,
            maxNodes = 100,
            maxAliasExpandedNodes = 10,
            maxDocuments = 1,
            maxKeyChars = 64,
        )
        val limitParts: List<Int> = listOf(
            limits.maxInputChars,
            limits.maxDepth,
            limits.maxNodes,
            limits.maxAliasExpandedNodes,
            limits.maxDocuments,
            limits.maxKeyChars,
        )
        val schemas: List<YamlSchema> = listOf(YamlSchema.Core, YamlSchema.Kubernetes)
        val failure = YamlDecodeException(kind = YamlDecodeException.Kind.Syntax, line = 1, column = 1, reason = "bad")
        val failureParts: List<Any> = listOf(failure.kind, failure.line, failure.column, failure.reason)
        val kinds: List<YamlDecodeException.Kind> = listOf(
            YamlDecodeException.Kind.DuplicateKey,
            YamlDecodeException.Kind.InvalidValue,
            YamlDecodeException.Kind.Limit,
            YamlDecodeException.Kind.Syntax,
            YamlDecodeException.Kind.Unsupported,
        )
    }
}

private class TransportApi {
    suspend fun credentials(token: Secret, error: KubeException.Api, endpoint: ServerEndpoint) {
        val all: List<Credentials> = listOf(
            Credentials.Bearer(token = token),
            Credentials.None,
            Credentials.LoginRequired(reason = "expired"),
            Credentials.Unavailable(reason = "no helper", cause = IllegalStateException()),
            Credentials.Unavailable(reason = "no helper"),
        )
        val bearerToken: Secret = Credentials.Bearer(token = token).token
        val loginReason: String = Credentials.LoginRequired(reason = "x").reason
        val unavailable = Credentials.Unavailable(reason = "x")
        val unavailableParts: List<Any?> = listOf(unavailable.reason, unavailable.cause)
        val static = StaticTokenCredentialSource(token = token)
        val fromStatic: Credentials = static.credentials()
        val renewedStatic: Credentials = static.onUnauthorized(rejected = fromStatic)
        val none: Credentials = NoCredentialSource.credentials()
        val renewedNone: Credentials = NoCredentialSource.onUnauthorized(rejected = none)
        val source: CredentialSource = static
        val fromSource: Credentials = source.credentials()
        val renewedSource: Credentials = source.onUnauthorized(rejected = fromSource)
        val done = AttemptOutcome.Done(value = 1)
        val doneValue: Int = done.value
        val unauthorized = AttemptOutcome.Unauthorized(error = error)
        val unauthorizedError: KubeException.Api = unauthorized.error
        val executor = CredentialExecutor(endpoint = endpoint, source = source)
        val executed: Int = executor.execute { credentials -> AttemptOutcome.Done(value = 1) }
        val executedOnce: Int = executor.executeOnce { credentials -> AttemptOutcome.Done(value = 1) }
    }

    fun endpoints(url: WebUrl, origin: ServerOrigin) {
        val parsed: ServerEndpoint = ServerEndpoint.parse(url = "https://192.0.2.1:6443", allowInsecureHttp = false)
        val parsedByDefault: ServerEndpoint = ServerEndpoint.parse(url = "https://192.0.2.1:6443")
        val of: ServerEndpoint = ServerEndpoint.of(
            scheme = "https",
            host = "192.0.2.1",
            port = 6443,
            basePath = "",
            allowInsecureHttp = false,
        )
        val ofByDefault: ServerEndpoint = ServerEndpoint.of(scheme = "https", host = "192.0.2.1", port = 6443)
        val ofOrigin: ServerEndpoint = ServerEndpoint.of(origin = origin, basePath = "/k8s", allowInsecureHttp = false)
        val ofOriginByDefault: ServerEndpoint = ServerEndpoint.of(origin = origin)
        val fromWebUrl: ServerEndpoint = ServerEndpoint.fromWebUrl(url = url, allowInsecureHttp = false)
        val fromWebUrlByDefault: ServerEndpoint = ServerEndpoint.fromWebUrl(url = url)
        val parts: List<Any> = listOf(
            parsed.scheme,
            parsed.host,
            parsed.port,
            parsed.basePath,
            parsed.isHttps,
            parsed.origin,
            parsed.isIpAddress,
            parsed.originUrl,
        )
        val full: String = parsed.url(pathAndQuery = "/api")
        val invalid = InvalidServerUrlException(reason = "no host", urlProblem = UrlProblem.INVALID_HOST, cause = null)
        val invalidShort = InvalidServerUrlException(reason = "no host")
        val invalidParts: List<Any?> = listOf(invalid.reason, invalid.urlProblem)
    }

    @OptIn(InsecureTlsApi::class)
    fun tls(fingerprint: Sha256Fingerprint, identity: ClientIdentity, jvmIdentity: JvmClientIdentity, presented: List<Sha256Fingerprint>) {
        val trusts: List<TlsTrust> = listOf(
            TlsTrust.SystemRoots,
            TlsTrust.CustomCa(pemBundle = "-----BEGIN CERTIFICATE-----"),
            TlsTrust.Pinned(caSpkiSha256 = setOf(fingerprint), base = TlsTrust.SystemRoots),
            TlsTrust.Pinned(caSpkiSha256 = setOf(fingerprint)),
            TlsTrust.InsecureAcknowledged(),
        )
        val custom = TlsTrust.CustomCa(pemBundle = "")
        val customParts: List<Any> = listOf(custom.pemBundle, custom.certificateCount)
        val pinned = TlsTrust.Pinned(caSpkiSha256 = setOf(fingerprint))
        val pinnedParts: List<Any> = listOf(pinned.caSpkiSha256, pinned.base)
        val id: String = identity.id
        val keyManager: X509KeyManager = jvmIdentity.keyManager()
        val config = TlsConfig(trust = custom, serverName = "kubernetes", clientIdentity = identity)
        val configShort = TlsConfig(trust = custom)
        val configParts: List<Any?> = listOf(config.trust, config.serverName, config.clientIdentity)
        val checked: KubeException.Transport? = CaPinning.check(trust = pinned, presentedCaSpkiSha256 = presented)
    }

    suspend fun engines(endpoint: ServerEndpoint, source: CredentialSource) {
        val connection = ClusterConnection(endpoint = endpoint, tls = TlsConfig(), credentials = source)
        val connectionParts: List<Any> = listOf(connection.endpoint, connection.tls, connection.credentials)
        val spec = EngineSpec(tls = TlsConfig(), timeouts = Timeouts(), limits = TransportLimits())
        val specParts: List<Any> = listOf(spec.tls, spec.timeouts, spec.limits, spec.key)
        val key = EngineKey(
            trust = TlsTrust.SystemRoots,
            serverName = null,
            clientIdentityId = null,
            timeouts = Timeouts(),
            limits = TransportLimits(),
        )
        val keyParts: List<Any?> = listOf(key.trust, key.serverName, key.clientIdentityId, key.timeouts, key.limits)
        val okHttp = OkHttpEngineFactory()
        val plain = PlainHttpEngineFactory()
        val factory: EngineFactory<HttpClientEngine> = okHttp
        val fromFactory: HttpClientEngine = factory.create(spec = spec)
        val fromOkHttp: HttpClientEngine = okHttp.create(spec = spec)
        val fromPlain: HttpClientEngine = plain.create(spec = spec)
        val pool = EnginePool(factory = okHttp)
        val engine: HttpClientEngine = pool.engineFor(spec = spec)
        val size: Int = pool.size()
        pool.evict(spec = spec)
        pool.close()
    }

    fun settings(failure: KubeException) {
        val timeouts = Timeouts(connect = 5.seconds, read = 10.seconds, request = 20.seconds, watchIdle = 60.seconds)
        val timeoutParts: List<Duration> = listOf(
            timeouts.connect,
            timeouts.read,
            timeouts.request,
            timeouts.watchIdle,
            timeouts.webSocketPing,
        )
        val backoff = Backoff(initial = 1.seconds, max = 10.seconds, multiplier = 2.0)
        val backoffParts: List<Any> = listOf(backoff.initial, backoff.max, backoff.multiplier, backoff.jitter)
        val delay: Duration = backoff.delay(attempt = 1, random = Random(1))
        val methods: List<HttpMethod> = listOf(
            HttpMethod.DELETE,
            HttpMethod.GET,
            HttpMethod.HEAD,
            HttpMethod.PATCH,
            HttpMethod.POST,
            HttpMethod.PUT,
        )
        val idempotent: Boolean = HttpMethod.GET.idempotent
        val retry = RetryPolicy(maxAttempts = 2, backoff = backoff)
        val retryParts: List<Any> = listOf(retry.maxAttempts, retry.backoff, retry.maxRetryAfter)
        val decision: RetryDecision = retry.decide(attempt = 1, method = HttpMethod.GET, failure = failure, random = Random(1))
        val retryDelay: Duration? = (decision as? RetryDecision.Retry)?.delay
        val giveUp: RetryDecision = RetryDecision.GiveUp
        val limits = TransportLimits(
            maxBodyBytes = 1024,
            maxWatchLineBytes = 1024,
            maxWebSocketFrameBytes = 1024,
            json = JsonLimits(),
            maxLogLineBytes = 1024,
            maxStreamBacklogBytes = 1024,
        )
        val limitsShort = TransportLimits(maxBodyBytes = 1024)
        val limitParts: List<Any> = listOf(
            limits.maxBodyBytes,
            limits.maxWatchLineBytes,
            limits.maxWebSocketFrameBytes,
            limits.json,
            limits.maxLogLineBytes,
            limits.maxStreamBacklogBytes,
        )
        val config = TransportConfig(
            timeouts = timeouts,
            retry = retry,
            limits = limits,
            userAgent = USER_AGENT,
            gzip = true,
        )
        val configShort = TransportConfig(gzip = false)
        val configParts: List<Any> = listOf(config.timeouts, config.retry, config.limits, config.userAgent, config.gzip)
        val sensitive: Boolean = SensitiveHeaders.isSensitive(name = "Authorization")
        val redacted: String = SensitiveHeaders.redact(name = "Authorization", value = "Bearer x")
    }
}

// A companion that holds only constants is never named by a call: this names it.
private val transportCompanions: List<Any> = listOf(TransportConfig.Companion)
