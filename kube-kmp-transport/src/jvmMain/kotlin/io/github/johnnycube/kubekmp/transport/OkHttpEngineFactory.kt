package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Ktor engines over OkHttp for the JVM and Android, one per [EngineSpec], each with its own TLS context,
 * connection pool and dispatcher. Use it through one process-wide `EnginePool`.
 *
 * How the requirements of [EngineFactory] are met:
 * 1. Verification is the platform trust manager; only [TlsTrust.InsecureAcknowledged] installs a trust-all
 *    manager and hostname verifier.
 * 2. [TlsTrust.CustomCa] builds a key store from the PEM bundle and a trust manager over it for this engine.
 *    Nothing global (`SSLContext.setDefault`, `HttpsURLConnection` defaults) is touched.
 * 3. [TlsTrust.SystemRoots] is the platform default trust manager. On Android it follows the app's network
 *    security config, which must trust system CAs only (pock8s decision 0003).
 * 4. [TlsConfig.serverName] is sent as SNI and OkHttp's own hostname verifier checks the certificate against it.
 * 5. IP hosts are checked against IP SANs by OkHttp's hostname verifier.
 * 6. [TlsTrust.Pinned]: the trust manager checks the pin after normal verification, inside every handshake of
 *    this engine, which covers WebSocket upgrades and reconnects. A mismatch fails the handshake; the client
 *    reports `TransportFailure.CaChanged`.
 * 7. [TlsConfig.clientIdentity] must be a [JvmClientIdentity]; its key manager is used by this engine only.
 *    Other identities are rejected with [IllegalArgumentException].
 * 8. WebSockets go through the same OkHttp client, so the same TLS setup.
 * 9. `followRedirects` and `followSslRedirects` are off.
 * 10. The connect, read and write timeouts are set on the client; the WebSocket frame limit is applied by the
 *     Ktor WebSockets plugin of the stream module (`maxFrameSize`), because OkHttp has no such setting.
 *
 * On Android, OkHttp refuses cleartext connections when the network security config forbids them. Opted-in
 * `http://` clusters therefore use [PlainHttpEngineFactory].
 */
public class OkHttpEngineFactory : EngineFactory<HttpClientEngine> {
    override fun create(spec: EngineSpec): HttpClientEngine {
        val timeouts = spec.timeouts
        val base = OkHttpClient.Builder()
        val tls = JvmTlsSetup.of(spec.tls, base.build().hostnameVerifier)
        val dispatcher = Dispatcher().apply {
            // Every watch holds a call for minutes. OkHttp's default of 5 calls per host would queue the sixth.
            maxRequests = MAX_CONCURRENT_CALLS
            maxRequestsPerHost = MAX_CONCURRENT_CALLS
        }
        base.connectionPool(ConnectionPool())
            .dispatcher(dispatcher)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(timeouts.connect.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .readTimeout(timeouts.read.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .writeTimeout(timeouts.read.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .sslSocketFactory(tls.socketFactory, tls.trustManager)
        tls.hostnameVerifier?.let { base.hostnameVerifier(it) }
        val client = base.build()
        return OkHttp.create { preconfigured = client }
    }

    private companion object {
        const val MAX_CONCURRENT_CALLS = 256
    }
}
