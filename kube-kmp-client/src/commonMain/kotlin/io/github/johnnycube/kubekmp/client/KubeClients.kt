package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.EngineSpec
import io.github.johnnycube.kubekmp.transport.NoCredentialSource
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * The HTTP engines of a process: one pool for TLS clusters and, optionally, one for opted-in plain `http`
 * clusters. Create it once per process (in the app's dependency graph), share it by every client, and
 * [close] it at process end. [platformDefault] gives the right engines for the platform.
 *
 * Why two pools: on Android the TLS engine (OkHttp) obeys the network security config, which forbids cleartext
 * for every host. An opted-in http cluster therefore needs an engine that does not (CIO), while everything else
 * keeps the strict engine as a fail-closed second line.
 */
public class KubeEngines(
    /** Engines for `https` endpoints, one per TLS configuration. */
    public val tls: EnginePool<HttpClientEngine>,
    /** Engines for opted-in `http` endpoints, or null when the consumer never allows http. */
    public val plainHttp: EnginePool<HttpClientEngine>? = null,
) {
    /**
     * Closes both pools: no client can be built on them any more. A client that is still open keeps working, and its engine
     * stops once it is closed too, so close the clients first.
     */
    public suspend fun close() {
        try {
            tls.close()
        } finally {
            withContext(NonCancellable) { plainHttp?.close() }
        }
    }

    public companion object
}

/**
 * The engines of this platform: OkHttp plus CIO for opted-in http on the JVM and Android, Darwin on iOS (no
 * plain http engine there; App Transport Security decides about cleartext).
 */
public expect fun KubeEngines.Companion.platformDefault(): KubeEngines

/**
 * Builds [KubeClient]s. This is the one place that decides which engine a cluster gets.
 *
 * ```kotlin
 * val engines = KubeEngines.platformDefault()                          // once per process
 * val connection = ClusterConnection(endpoint, TlsConfig(trust, serverName, identity), credentialSource)
 * val client = KubeClients.create(connection, engines)                 // once per cluster
 * ```
 */
public object KubeClients {
    /**
     * A client for [connection]. Credentials come from `connection.credentials`, TLS settings from
     * `connection.tls`; [config] sets timeouts, retries, limits and the default field manager.
     *
     * - `https` endpoints get the engine of [KubeEngines.tls] for `EngineSpec(connection.tls, timeouts, limits)`,
     *   shared with every cluster of equal TLS settings and never with another.
     * - `http` endpoints (only possible with `ServerEndpoint.parse(url, allowInsecureHttp = true)`, the explicit
     *   per-cluster opt-in) get the engine of [KubeEngines.plainHttp], and must use [NoCredentialSource]: an
     *   http cluster never has credentials. Throws [IllegalArgumentException] otherwise, or when there is no
     *   plain http pool.
     *
     * [listener] receives a redacted event per HTTP exchange; null (the default) means no request log at all.
     * Throws [IllegalStateException] when the pool is closed. The engine is built here when the pool has none that fits, so
     * this also throws [IllegalArgumentException] for a CA bundle that the platform cannot read and for a client identity
     * the engine does not support, and whatever the identity's own `keyManager()` throws, a locked key store for one.
     */
    public suspend fun create(
        connection: ClusterConnection,
        engines: KubeEngines,
        config: KubeClientConfig = KubeClientConfig(),
        listener: HttpEventListener? = null,
        random: Random = Random.Default,
    ): KtorKubeClient {
        val spec = EngineSpec(connection.tls, config.transport.timeouts, config.transport.limits)
        val engine = if (connection.endpoint.isHttps) {
            engines.tls.engineFor(spec)
        } else {
            require(connection.credentials === NoCredentialSource) { "An http cluster must not have credentials; use NoCredentialSource" }
            val pool = requireNotNull(engines.plainHttp) { "No engine for plain http clusters is configured" }
            pool.engineFor(spec)
        }
        return KtorKubeClient(connection, engine, config, random, listener)
    }
}
