package io.github.johnnycube.kubekmp.transport

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Everything one cluster connection needs: where, how to verify, how to authenticate.
 *
 * Construction rejects combinations that would leak credentials: an `http://` endpoint with a client
 * certificate, or with a TLS trust other than [TlsTrust.SystemRoots] (which is then meaningless). A bearer
 * token for an `http://` endpoint is refused per request.
 */
public class ClusterConnection(
    /** The API server. */
    public val endpoint: ServerEndpoint,
    /** TLS settings. Ignored for `http` endpoints, which must use the defaults. */
    public val tls: TlsConfig,
    /** Where credentials come from. */
    public val credentials: CredentialSource,
) {
    init {
        if (!endpoint.isHttps) {
            require(tls.clientIdentity == null) { "A client certificate is never used over http" }
            require(tls.trust == TlsTrust.SystemRoots && tls.serverName == null) { "TLS settings make no sense for an http server" }
        }
    }

    override fun toString(): String = "ClusterConnection($endpoint, ${tls.trust})"
}

/**
 * What an engine is configured with. Engines are shared by all clusters with equal [key]s, and never across
 * different keys, so a client certificate or a custom CA can never be used for another cluster
 * (transport requirements 2, 7 and 8).
 */
public class EngineSpec(
    /** TLS settings. */
    public val tls: TlsConfig,
    /** Timeouts. */
    public val timeouts: Timeouts,
    /** Size limits; the WebSocket frame limit is an engine setting. */
    public val limits: TransportLimits,
) {
    /** The identity of this configuration. The client identity counts by its [ClientIdentity.id]. */
    public val key: EngineKey get() = EngineKey(tls.trust, tls.serverName, tls.clientIdentity?.id, timeouts, limits)

    override fun equals(other: Any?): Boolean = other is EngineSpec &&
        other.tls == tls &&
        other.timeouts == timeouts &&
        other.limits == limits

    override fun hashCode(): Int {
        var result = tls.hashCode()
        result = 31 * result + timeouts.hashCode()
        result = 31 * result + limits.hashCode()
        return result
    }

    override fun toString(): String = "EngineSpec(tls=$tls, timeouts=$timeouts, limits=$limits)"
}

/** Equality key of an [EngineSpec]. */
public class EngineKey(
    /** Trust. */
    public val trust: TlsTrust,
    /** SNI and verification name override. */
    public val serverName: String?,
    /** Id of the client identity, or null. */
    public val clientIdentityId: String?,
    /** Timeouts. */
    public val timeouts: Timeouts,
    /** Limits. */
    public val limits: TransportLimits,
) {
    override fun equals(other: Any?): Boolean = other is EngineKey &&
        other.trust == trust &&
        other.serverName == serverName &&
        other.clientIdentityId == clientIdentityId &&
        other.timeouts == timeouts &&
        other.limits == limits

    override fun hashCode(): Int {
        var result = trust.hashCode()
        result = 31 * result + serverName.hashCode()
        result = 31 * result + clientIdentityId.hashCode()
        result = 31 * result + timeouts.hashCode()
        result = 31 * result + limits.hashCode()
        return result
    }

    override fun toString(): String = "EngineKey(trust=$trust, serverName=$serverName, clientIdentityId=$clientIdentityId, " +
        "timeouts=$timeouts, limits=$limits)"
}

/**
 * Creates HTTP engines, one per [EngineSpec]. The Ktor implementation is `EngineFactory<HttpClientEngine>`
 * (OkHttp on JVM and Android, Darwin on iOS). This module stays free of Ktor so its contracts are usable and
 * testable without an HTTP stack.
 *
 * An engine created here must meet the transport requirements of the security review:
 * 1. Verify certificates always, unless the trust is [TlsTrust.InsecureAcknowledged].
 * 2. [TlsTrust.CustomCa] replaces the system roots for this engine only; never touch global trust.
 * 3. With [TlsTrust.SystemRoots], trust what the platform trusts by default and add nothing to it. A CA the user installed
 *    counts only where the app itself opted in to those (on Android, its network security config).
 * 4. Use [TlsConfig.serverName] for SNI and hostname verification; never disable hostname verification.
 * 5. Verify IP-address servers against IP SANs.
 * 6. For [TlsTrust.Pinned], call [CaPinning.check] on every handshake, including WebSocket upgrades and
 *    reconnects, and fail with its exception.
 * 7. Present [TlsConfig.clientIdentity] only on connections of this engine.
 * 8. Use the same TLS setup for WebSockets as for REST.
 * 9. Do not follow redirects; a 3xx is `TransportFailure.RedirectRefused`.
 * 10. Apply [Timeouts.connect] at the engine level, and [TransportLimits.maxWebSocketFrameBytes] where the engine can.
 */
public fun interface EngineFactory<out E : AutoCloseable> {
    /**
     * A new engine for [spec]. Throws [IllegalArgumentException] for a [ClientIdentity] type it does not support and for a
     * [TlsTrust.CustomCa] whose bundle the platform cannot read. What the identity itself throws, when its key store is
     * asked for the key, comes through as it is.
     */
    public fun create(spec: EngineSpec): E
}

/**
 * Keeps one engine per [EngineKey] for the whole process, so connection pools are shared where it is safe and
 * separated where it is not. Thread-safe.
 *
 * Its functions suspend because they share a lock with [engineFor], which holds it while it builds an engine: that reads
 * certificates and may ask a key store, and no thread should wait for it. Call [close] from a coroutine that outlives the
 * screens, for example the one that owns the pool; it and [evict] finish what they began when their caller is cancelled.
 *
 * An engine stops when it was evicted or its pool closed, and every client built on it is closed. Until then those clients
 * keep working, with the trust and the client certificate the engine was built with. Close them; do not rely on their calls
 * going on after [evict] or [close].
 */
public class EnginePool<E : AutoCloseable>(private val factory: EngineFactory<E>) {
    private val mutex = Mutex()
    private val engines = LinkedHashMap<EngineKey, E>()
    private var closed = false

    /**
     * The engine for [spec], created on first use. Throws [IllegalStateException] after [close], and what
     * [EngineFactory.create] throws for a [spec] it cannot serve; nothing is kept then.
     */
    public suspend fun engineFor(spec: EngineSpec): E = mutex.withLock {
        check(!closed) { "The engine pool is closed" }
        engines.getOrPut(spec.key) { factory.create(spec) }
    }

    /** Number of engines alive. */
    public suspend fun size(): Int = mutex.withLock { engines.size }

    /**
     * Forgets the engine of [spec], for example after a CA change was confirmed or a client certificate was removed: the
     * next [engineFor] builds a new one. The old engine stops once every client on it is closed.
     */
    public suspend fun evict(spec: EngineSpec) {
        withContext(NonCancellable) { mutex.withLock { engines.remove(spec.key) }?.close() }
    }

    /** Forgets every engine. Later calls of [engineFor] fail. Each engine stops once every client on it is closed. */
    public suspend fun close() {
        withContext(NonCancellable) {
            val toClose = mutex.withLock {
                closed = true
                engines.values.toList().also { engines.clear() }
            }
            toClose.forEach { it.close() }
        }
    }
}
