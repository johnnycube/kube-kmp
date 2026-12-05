package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.auth.oidc.TokenStore
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import io.github.johnnycube.kubekmp.transport.EngineFactory
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

internal const val ISSUER = "https://idp.example/dex"
internal const val CLIENT_ID = "kubernetes"
internal val IDENTITY = OidcIdentity(ISSUER, CLIENT_ID, setOf("offline_access", "email"))

/** One request as the fake provider saw it. */
internal class SeenRequest(val method: String, val url: Url, val headers: Headers, val body: String, val contentType: String?) {
    val form: Map<String, String> get() = parseQueryString(body).entries().associate { (key, values) -> key to values.single() }

    override fun toString(): String = "$method ${url.encodedPath}"
}

internal typealias IdpReply = suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData

/**
 * An OpenID provider on MockEngine. Discovery answers from [document] unless a [discovery] reply is queued; token
 * and revocation requests take the [reply] queue in order. Every request is recorded in [seen].
 */
internal class FakeIdp(dispatcher: CoroutineDispatcher? = null) {
    val seen = ArrayList<SeenRequest>()
    private val replies = ArrayDeque<IdpReply>()
    private val discoveryReplies = ArrayDeque<IdpReply>()
    val specs = ArrayList<EngineSpec>()
    var document: String = discoveryDocument()

    val engine = MockEngine(
        MockEngineConfig().apply {
            dispatcher?.let { this.dispatcher = it }
            addHandler { request ->
                val body = request.body.toByteArray().decodeToString()
                seen += SeenRequest(request.method.value, request.url, request.headers, body, request.body.contentType?.toString())
                if (request.url.encodedPath.endsWith("/.well-known/openid-configuration")) {
                    discoveryReplies.removeFirstOrNull()?.invoke(this, request) ?: json(document)
                } else {
                    val reply = replies.removeFirstOrNull() ?: error("No answer queued for ${request.url.encodedPath}")
                    reply(request)
                }
            }
        },
    )

    val pool: EnginePool<HttpClientEngine> = EnginePool(
        EngineFactory { spec ->
            specs += spec
            engine
        },
    )

    fun reply(reply: IdpReply): FakeIdp = apply { replies.addLast(reply) }

    fun discovery(reply: IdpReply): FakeIdp = apply { discoveryReplies.addLast(reply) }

    fun discoveryJson(body: String, status: Int = 200): FakeIdp = discovery { json(body, status) }

    fun json(body: String, status: Int = 200): FakeIdp = reply { json(body, status) }

    fun tokens(idToken: Secret? = null, refreshToken: String? = "refresh-2", expiresIn: Long? = 300): FakeIdp =
        json(tokenResponse(idToken, refreshToken, expiresIn))

    fun oauthError(error: String, description: String? = null, status: Int = 400): FakeIdp =
        json(
            buildJsonObject {
                put("error", error)
                description?.let { put("error_description", it) }
            }.toString(),
            status,
        )

    fun client(
        settings: OidcClientSettingsProvider = OidcClientSettingsProvider.PUBLIC_CLIENTS,
        config: OidcHttpConfig = OidcHttpConfig(),
        listener: OidcHttpListener? = null,
    ): KtorOidcClient = KtorOidcClient(pool, settings, config, listener)

    companion object {
        fun discoveryDocument(issuer: String = ISSUER, extra: String = ""): String =
            """{"issuer":"$issuer","authorization_endpoint":"$ISSUER/auth","token_endpoint":"$ISSUER/token",""" +
                """"code_challenge_methods_supported":["S256"]$extra}"""

        fun tokenResponse(idToken: Secret?, refreshToken: String?, expiresIn: Long?): String = buildJsonObject {
            idToken?.let { put("id_token", it.reveal()) }
            refreshToken?.let { put("refresh_token", it) }
            put("access_token", "access-1")
            put("token_type", "bearer")
            expiresIn?.let { put("expires_in", it) }
        }.toString()
    }
}

internal fun MockRequestHandleScope.json(body: String, status: Int = 200): HttpResponseData =
    respond(body, HttpStatusCode.fromValue(status), headersOf("Content-Type", "application/json"))

/** Unsigned JWTs. The library never checks signatures; the API server does. */
internal object TestJwt {
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun token(
        exp: Long,
        sub: String = "alice",
        iss: String = ISSUER,
        aud: String = CLIENT_ID,
        nonce: String? = null,
        email: String? = null,
    ): Secret {
        val payload = buildJsonObject {
            put("iss", iss)
            put("sub", sub)
            put("aud", JsonArray(listOf(JsonPrimitive(aud))))
            put("exp", exp)
            put("iat", exp - 600)
            nonce?.let { put("nonce", it) }
            email?.let { put("email", it) }
        }
        val header = base64Url.encode("""{"alg":"RS256"}""".encodeToByteArray())
        return Secret("$header.${base64Url.encode(payload.toString().encodeToByteArray())}.c2ln")
    }
}

internal class MemoryTokenStore : TokenStore {
    val tokens = HashMap<String, TokenSet>()
    var failLoads = false

    override suspend fun load(identityKey: String): TokenSet? {
        check(!failLoads) { "vault locked" }
        return tokens[identityKey]
    }

    override suspend fun save(identityKey: String, tokens: TokenSet) {
        this.tokens[identityKey] = tokens
    }

    override suspend fun clear(identityKey: String) {
        tokens.remove(identityKey)
    }
}

/** Deterministic randomness: state, nonce and verifier differ but are reproducible. */
internal class CountingRandom : SecureRandomBytes {
    private var counter = 0

    override fun next(size: Int): ByteArray = ByteArray(size) { (counter++).toByte() }
}

/** Not a real SHA-256; the provider in these tests does not check the challenge. */
internal object FakeSha256 : Sha256 {
    override fun digest(input: ByteArray): ByteArray = ByteArray(32) { input.getOrElse(it) { 0 } }
}
