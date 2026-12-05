package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.Secret
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

internal const val ISSUER = "https://idp.example"
internal const val CLIENT_ID = "kubernetes"

/** Builds unsigned JWTs. The library never checks signatures, so tests need none. */
internal object TestJwt {
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun token(
        exp: Long?,
        sub: String = "alice",
        iss: String = ISSUER,
        aud: List<String> = listOf(CLIENT_ID),
        iat: Long? = null,
        nonce: String? = null,
        azp: String? = null,
        marker: String = "",
        claims: Map<String, String> = emptyMap(),
    ): Secret {
        val payload = buildJsonObject {
            put("iss", iss)
            put("sub", sub)
            put("aud", if (aud.size == 1) JsonPrimitive(aud.single()) else JsonArray(aud.map(::JsonPrimitive)))
            exp?.let { put("exp", it) }
            iat?.let { put("iat", it) }
            nonce?.let { put("nonce", it) }
            azp?.let { put("azp", it) }
            if (marker.isNotEmpty()) put("marker", marker)
            for ((key, value) in claims) put(key, value)
        }
        val header = base64Url.encode("""{"alg":"RS256"}""".encodeToByteArray())
        return Secret("$header.${base64Url.encode(payload.toString().encodeToByteArray())}.c2ln")
    }
}

internal class FakeTokenStore(initial: TokenSet? = null) : TokenStore {
    var tokens: TokenSet? = initial
    val saved = mutableListOf<TokenSet>()
    var clears = 0
    var failingSaves = 0
    val firstSave = CompletableDeferred<Unit>()

    override suspend fun load(identityKey: String): TokenSet? = tokens

    override suspend fun save(identityKey: String, tokens: TokenSet) {
        if (failingSaves > 0) {
            failingSaves--
            throw IllegalStateException("vault locked")
        }
        this.tokens = tokens
        saved += tokens
        firstSave.complete(Unit)
    }

    override suspend fun clear(identityKey: String) {
        tokens = null
        clears++
    }
}

/** Answers from a script and records every refresh token it was given. */
internal class FakeTokenEndpoint(private val answers: MutableList<() -> RefreshResult>) : TokenEndpoint {
    val usedRefreshTokens = mutableListOf<String>()

    /** When set, every call announces itself on [entered] and suspends until the gate completes. */
    var gate: CompletableDeferred<Unit>? = null
    val entered = CompletableDeferred<Unit>()

    override suspend fun refresh(identity: OidcIdentity, refreshToken: Secret): RefreshResult {
        usedRefreshTokens += refreshToken.reveal()
        val answer = answers.removeAt(0)
        entered.complete(Unit)
        gate?.await()
        // Suspend like a real network call, so waiting callers get a chance to race.
        yield()
        return answer()
    }
}

internal class FakeRevocation(private val answer: () -> RevocationResult) : TokenRevocation {
    val revoked = mutableListOf<Pair<String, TokenTypeHint>>()

    override suspend fun revoke(identity: OidcIdentity, token: Secret, hint: TokenTypeHint): RevocationResult {
        revoked += token.reveal() to hint
        return answer()
    }
}

internal fun success(idToken: Secret?, refreshToken: String?, expiresIn: Long? = 300): () -> RefreshResult =
    { RefreshResult.Success(TokenResponse(idToken, refreshToken?.let(::Secret), expiresInSeconds = expiresIn)) }
