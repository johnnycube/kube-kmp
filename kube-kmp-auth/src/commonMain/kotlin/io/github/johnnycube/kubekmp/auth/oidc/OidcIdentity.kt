package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.ServerOrigin

/**
 * One OIDC login. Clusters that share issuer, client id and scopes share one identity, so a single login covers
 * all of them, but only for servers the user allowed: see [ServerAllowList].
 *
 * [issuer] is kept exactly as configured, because the discovery document's `issuer`, the ID token's `iss` and the
 * RFC 9207 `iss` callback parameter must equal it byte for byte. Identity equality and [key] use
 * [canonicalIssuer] instead, so `https://IDP.example/` and `https://idp.example` do not become two logins.
 *
 * [scopes] always contains `openid`: without it the provider returns no ID token and the API server gets nothing
 * to verify.
 *
 * An identity built from tokens found in an imported kubeconfig carries an [importedSessionId]. Its [key] differs
 * from the key of the identity a real login creates, so imported tokens are a separate, unverified session that
 * can never overwrite a session the user created by logging in.
 *
 * Throws [IllegalArgumentException] when the issuer is not an https URL without user info, query or fragment
 * ([InvalidUrlException]), the client id is blank, a scope is not a valid RFC 6749 scope token, or the imported
 * session id is malformed. Messages never contain the rejected values.
 */
public class OidcIdentity(
    /** The issuer URL as configured. */
    public val issuer: String,
    /** The OAuth client id. */
    public val clientId: String,
    scopes: Set<String>,
    /** Set only for a session imported from a kubeconfig. A random value of at least 16 URL-safe characters. */
    public val importedSessionId: String? = null,
) {
    /** The requested scopes, sorted, always including `openid`. */
    public val scopes: Set<String> = (scopes + OPENID).sorted().toCollection(LinkedHashSet())

    /** The issuer in canonical form: lowercase scheme and host, no default port, no trailing slash. */
    public val canonicalIssuer: String = OidcText.canonicalIssuer(issuer)

    /** True when this identity holds tokens taken from an imported file rather than from a login. */
    public val isImported: Boolean get() = importedSessionId != null

    /**
     * Stable, unambiguous storage key. Every component is length-prefixed, so no choice of client id or scope can
     * make two different identities collide, and scope order does not matter.
     */
    public val key: String = buildString {
        append("oidc1")
        val parts = buildList {
            add(canonicalIssuer)
            add(clientId)
            add(this@OidcIdentity.scopes.size.toString())
            addAll(this@OidcIdentity.scopes)
            add(importedSessionId.orEmpty())
        }
        for (part in parts) append(':').append(part.length).append(':').append(part)
    }

    init {
        require(clientId.isNotBlank() && clientId.none { it.code < 0x20 || it.code == 0x7F }) { "Invalid client id" }
        require(this.scopes.all(::isScopeToken)) { "Invalid scope token" }
        require(importedSessionId == null || IMPORTED_ID.matches(importedSessionId)) { "Invalid imported session id" }
    }

    override fun equals(other: Any?): Boolean = other is OidcIdentity && key == other.key

    override fun hashCode(): Int = key.hashCode()

    override fun toString(): String =
        "OidcIdentity(issuer=$canonicalIssuer, clientId=$clientId, scopes=$scopes${if (isImported) ", imported" else ""})"

    /** This identity with [importedSessionId] set, for tokens taken from an imported kubeconfig. */
    public fun imported(sessionId: String): OidcIdentity = OidcIdentity(issuer, clientId, scopes, sessionId)

    private companion object {
        const val OPENID = "openid"
        val IMPORTED_ID = Regex("[A-Za-z0-9_-]{16,128}")

        // RFC 6749 section 3.3: scope-token = 1*( %x21 / %x23-5B / %x5D-7E )
        fun isScopeToken(scope: String): Boolean =
            scope.isNotEmpty() && scope.all { it.code == 0x21 || it.code in 0x23..0x5B || it.code in 0x5D..0x7E }
    }
}

/**
 * The servers an identity may send its ID token to. The consumer persists it per identity and asks the user
 * before adding a server.
 *
 * Exists because an imported kubeconfig chooses the server URL. Without a binding, a crafted file naming the same
 * issuer and client id as a real login would receive that login's ID token. With it, a new server, or a known
 * server presenting a different CA, needs the user's consent first.
 *
 * At most one entry per endpoint (scheme, host, port): [allow] replaces an earlier entry for the same endpoint.
 */
public class ServerAllowList(
    /** The [OidcIdentity.key] this list belongs to. */
    public val identityKey: String,
    servers: Collection<ServerOrigin> = emptyList(),
) {
    /** The allowed servers, one per endpoint. */
    public val servers: List<ServerOrigin> = servers.reversed().distinctBy { it.endpoint }.reversed()

    /**
     * Decides whether [identity] may send its token to [server], by the address and the CA fingerprint of [server].
     *
     * It knows nothing of the connection: the caller must see to it that the server's certificate is verified. A
     * [server] without fingerprint is allowed when the entry has none either, which is right for a server verified
     * against the system roots without a pin, and wrong for one that is not verified at all: never ask for a connection
     * with `TlsTrust.InsecureAcknowledged`, and never send it a token. With a pin, pass the fingerprint the transport verified.
     */
    public fun check(identity: OidcIdentity, server: ServerOrigin): ServerBinding {
        require(identity.key == identityKey) { "The allow-list belongs to another identity" }
        if (!server.isHttps) return ServerBinding.Refused(RefusalReason.NOT_HTTPS)
        val entry = servers.firstOrNull { it.sameEndpoint(server) }
            ?: return ServerBinding.ConsentRequired(server, ConsentReason.NEW_SERVER, servers.size)
        val allowedCa = entry.caSpkiSha256
        val presentedCa = server.caSpkiSha256
        return when {
            allowedCa == presentedCa -> ServerBinding.Allowed(updatedList = null)
            allowedCa == null -> ServerBinding.Allowed(updatedList = allow(server))
            presentedCa == null -> ServerBinding.Refused(RefusalReason.CA_NOT_VERIFIED)
            else -> ServerBinding.ConsentRequired(server, ConsentReason.CA_CHANGED, servers.size)
        }
    }

    /** The list with [server] allowed. Call only after the user consented. */
    public fun allow(server: ServerOrigin): ServerAllowList = ServerAllowList(identityKey, servers + server)

    /** The list without the entry for [server]'s endpoint. */
    public fun remove(server: ServerOrigin): ServerAllowList = ServerAllowList(identityKey, servers.filterNot { it.sameEndpoint(server) })

    override fun equals(other: Any?): Boolean = other is ServerAllowList && identityKey == other.identityKey && servers == other.servers

    override fun hashCode(): Int = identityKey.hashCode() * 31 + servers.hashCode()

    override fun toString(): String = "ServerAllowList(${servers.size} servers)"
}

/** Outcome of [ServerAllowList.check]. */
public sealed interface ServerBinding {
    /**
     * The token may be sent. When [updatedList] is not null the consumer must persist it: the entry was allowed
     * before its CA was known, and now records the fingerprint, so a later CA change is noticed.
     */
    public class Allowed(public val updatedList: ServerAllowList?) : ServerBinding {
        override fun equals(other: Any?): Boolean = other is Allowed && other.updatedList == updatedList

        override fun hashCode(): Int = updatedList.hashCode()

        override fun toString(): String = "Allowed(updatedList=$updatedList)"
    }

    /**
     * Ask the user before sending the token. The consent screen names [server]'s host and how many other servers
     * ([allowedServerCount]) already use the identity. On consent, persist [ServerAllowList.allow].
     */
    public class ConsentRequired(
        public val server: ServerOrigin,
        public val reason: ConsentReason,
        public val allowedServerCount: Int,
    ) : ServerBinding {
        override fun equals(other: Any?): Boolean = other is ConsentRequired &&
            other.server == server &&
            other.reason == reason &&
            other.allowedServerCount == allowedServerCount

        override fun hashCode(): Int {
            var result = server.hashCode()
            result = 31 * result + reason.hashCode()
            result = 31 * result + allowedServerCount.hashCode()
            return result
        }

        override fun toString(): String = "ConsentRequired(server=$server, reason=$reason, allowedServerCount=$allowedServerCount)"
    }

    /** Never send the token, whatever the user says. */
    public class Refused(public val reason: RefusalReason) : ServerBinding {
        override fun equals(other: Any?): Boolean = other is Refused && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Refused(reason=$reason)"
    }
}

/** Why consent is needed. */
public enum class ConsentReason {
    /** The identity was never used with this server. */
    NEW_SERVER,

    /** The server is known, but presented a CA other than the one the user allowed. */
    CA_CHANGED,
}

/** Why a token may never go to a server. */
public enum class RefusalReason {
    /** Plain http. Tokens are never sent without TLS. */
    NOT_HTTPS,

    /** The allowed entry has a pinned CA, but the connection's CA is unknown. Pin first, then check again. */
    CA_NOT_VERIFIED,
}
