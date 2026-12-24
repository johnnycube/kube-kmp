package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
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
 *    security config: the system's CAs, and the ones the user installed only if the app opted in to those.
 * 4. [TlsConfig.serverName] is sent as SNI and OkHttp's own hostname verifier checks the certificate against it.
 * 5. IP hosts are checked against IP SANs by OkHttp's hostname verifier.
 * 6. [TlsTrust.Pinned]: the trust manager checks the pin after normal verification, inside every handshake of
 *    this engine, which covers WebSocket upgrades and reconnects. A mismatch fails the handshake; the client
 *    reports `TransportFailure.CaChanged`.
 * 7. [TlsConfig.clientIdentity] must be a [JvmClientIdentity]; its key manager is used by this engine only.
 *    Other identities are rejected with [IllegalArgumentException].
 * 8. WebSockets go through the same OkHttp client, so the same TLS setup and dispatcher. Their client differs in three
 *    settings: it takes no compression (point 10), it sends a ping every [Timeouts.webSocketPing] and fails a session
 *    whose pong does not come back within that interval, and its connection pool keeps no idle connection. An upgrade
 *    takes its connection for good, so only a refused upgrade would leave one behind, and the API server closes it after some refusals (500
 *    "container not found") without `Connection: close`: the next upgrade on it failed before its answer, and
 *    OkHttp does not send it again (point 11). They are made through [OkHttpWebSockets], which lets the
 *    client read OkHttp's send queue for backpressure and fails a WebSocket instead of letting OkHttp refuse a
 *    message with a close that looks normal.
 * 9. `followRedirects` and `followSslRedirects` are off.
 * 10. The connect, read and write timeouts are set on the client. The connect timeout is OkHttp's for the TCP connection;
 *     the TLS handshake after it has the read timeout. OkHttp has no WebSocket frame limit, and Ktor's
 *     `maxFrameSize` throws on this engine; the exec session checks [TransportLimits.maxWebSocketFrameBytes] on every
 *     message it receives instead, once OkHttp has read it whole. OkHttp would also inflate a compressed message without a
 *     bound, a thousand times its size on the wire: [NoCompression] takes the offer of `permessage-deflate` out of the
 *     upgrade and out of the answer, and OkHttp then fails a compressed message as a protocol error. An uncompressed one
 *     past the limit still costs its size in memory, and the server that sends it the same on the wire.
 * 11. `retryOnConnectionFailure` is off, on the client of every request and of every WebSocket, so OkHttp never sends
 *     a request a second time on its own. With it on (OkHttp's default, which Ktor's engine sets again over a
 *     preconfigured client), a request whose body is not one-shot, POST, PUT, PATCH and DELETE included, was sent
 *     again on a new connection when the first one broke, even after the server had read and applied it: a create
 *     came back as 409 `AlreadyExists`, a delete as 404, a create with `generateName` made two objects. A broken
 *     connection is now `TransportFailure.ConnectionLost`, and the client's `RetryPolicy` decides, which retries it for
 *     GET and HEAD only, so a read on a pooled connection that the server had closed still succeeds. OkHttp still
 *     tries every address of the host while connecting: nothing was sent then. Whatever the setting says, OkHttp
 *     also sends a request again after a `503` with `Retry-After: 0` and after a `421` on a coalesced HTTP/2
 *     connection, unless its body is one-shot: [SendGateInterceptor] makes every request body one-shot
 *     ([SentOnce]), so the answer reaches the client instead. A WebSocket upgrade has no body, and neither a network
 *     interceptor nor an event listener runs for it, so OkHttp would send it again after a `503` with
 *     `Retry-After: 0`, without the check, and an exec could start from that second upgrade. [SendGateInterceptor]
 *     therefore gives every gated request a cookie jar of its own ([SendsOnce]), which OkHttp asks before it writes
 *     each request, follow-ups included: a second asking fails the request before anything of it is written, and an
 *     upgrade fails as the `503` it got.
 * 12. The dispatcher runs up to 256 calls per host; a call past that waits in its queue. A write's check is asked
 *     before the call is queued, so [SendGateInterceptor] asks the write's gate ([SendGates]) again once the call
 *     leaves the queue, for REST calls and upgrades alike, and fails it unsent when the gate is closed. What is left
 *     after it is the connect of the call. The body of an answer is read on a thread of the engine's own view of
 *     `Dispatchers.IO`, one per open watch or followed log and up to 256 at a time: they take none of the 64 threads that
 *     the app and the other engines share.
 * 13. The same interceptor is the fence of [SendGates] and fails closed: a request leaves only with a gate that says
 *     yes, or with the mark of a Kubernetes client as a read, or with the mark of the OIDC client (on an engine without
 *     a client certificate). Every other request, unmarked ones included, fails unsent. Only kube-kmp's own clients
 *     can use these engines.
 * 14. Each engine is recorded with its [EngineTrust]: the trust and server name it was built with, and for a custom CA
 *     the SHA-256 of the DER of each certificate its trust manager holds as an anchor, as the JDK read them from the
 *     bundle. A client reports that as the trust of its writes, whatever connection it was given with the engine.
 * 15. An HTTP/2 connection is pinged every [Timeouts.http2Ping]. One that does not answer within the interval is closed,
 *     and what runs on it, a watch or a followed log above all, fails as `TransportFailure.ConnectionLost` instead of
 *     waiting on a connection that died without a word.
 * 16. OkHttp takes the proxy of the system (`ProxySelector.getDefault()`): on Android the one of the Wi-Fi, on a JVM that of
 *     `https.proxyHost`. TLS goes through it end to end, so it learns the host name and the port of a cluster, nothing
 *     else. There is no setting for a proxy of one cluster.
 *
 * Points 1 to 16 hold for the engine as this factory returns it. Ktor builds the engine's OkHttp clients lazily from
 * `engine.config`, which is public and mutable: setting `preconfigured`, `webSocketFactory` or adding `config { }`
 * afterwards changes what the engine verifies and removes the fence of points 12 and 13, and the [EngineTrust] record
 * then describes the engine as it was built. Never reconfigure an engine of this factory.
 *
 * A WebSocket upgrade that the server refuses (403 without `create` on `pods/exec`, 404 for a missing pod) fails
 * inside OkHttp, which drops the server's answer. [UpgradeRefusalInterceptor] keeps its start for the client, so the
 * failure carries the server's `Status` as a REST call's does (see `EngineErrors.upgradeRefusal`).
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
            .apply(noResend)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(timeouts.connect.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .readTimeout(timeouts.read.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .writeTimeout(timeouts.read.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .sslSocketFactory(tls.socketFactory, tls.trustManager)
            // Point 15. Zero is OkHttp's word for none.
            .pingInterval(timeouts.http2Ping.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            // First: a request whose gate is closed goes no further (point 12).
            .addInterceptor(SendGateInterceptor(withClientCertificate = spec.tls.clientIdentity != null))
            .addInterceptor(UpgradeRefusalInterceptor())
        tls.hostnameVerifier?.let { base.hostnameVerifier(it) }
        val client = base.build()
        val ping = timeouts.webSocketPing
        // A connection whose upgrade was refused goes back to no pool: the API server closes it after some refusals
        // (500 "container not found") without saying so, and the next upgrade on it would fail before its answer.
        val webSockets = client.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            // Zero included: it must not keep the interval of the HTTP/2 pings, which OkHttp has the same setting for.
            .pingInterval(ping.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            // Last, next to the network: it changes what OkHttp itself put into the upgrade.
            .addInterceptor(NoCompression)
            .build()
        val engine = OkHttp.create {
            preconfigured = client
            // Point 12. Ktor reads each body on this dispatcher and blocks a thread of it meanwhile.
            this.dispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_CALLS)
            // Ktor applies its own defaults over a preconfigured client, retryOnConnectionFailure(true) among them.
            config(noResend)
            webSocketFactory = OkHttpWebSockets(webSockets)
        }
        // Point 14: what the engine's trust manager was built from, its anchors as the key store holds them.
        val anchors = tls.caCertificates.map { JvmCertificates.sha256Hex(it.encoded) }
        EngineTrusts.record(engine, EngineTrust(spec.tls.trust, spec.tls.serverName, anchors))
        return engine
    }

    private companion object {
        const val MAX_CONCURRENT_CALLS = 256

        /** Point 11: OkHttp never sends a request again on its own. */
        val noResend: OkHttpClient.Builder.() -> Unit = { retryOnConnectionFailure(false) }
    }
}

/**
 * Keeps compression out of the WebSockets (point 10): OkHttp offers `permessage-deflate` with every upgrade, has no setting
 * against it, and takes it from an answer whether it was offered or not.
 */
internal object NoCompression : Interceptor {
    private const val EXTENSIONS = "Sec-WebSocket-Extensions"

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request().newBuilder().removeHeader(EXTENSIONS).build())
        return if (response.header(EXTENSIONS) == null) response else response.newBuilder().removeHeader(EXTENSIONS).build()
    }
}

/**
 * Keeps the answer of a refused WebSocket upgrade. OkHttp fails an upgrade that is not answered with 101 and closes
 * the answer before anyone reads it; this interceptor reads its start ([UPGRADE_REFUSAL_MAX_BODY_BYTES]) first and
 * fails the call with [UpgradeRefusedException], which `EngineErrors.upgradeRefusal` finds. Every other request
 * passes untouched.
 */
internal class UpgradeRefusalInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (response.code == SWITCHING_PROTOCOLS || !request.header("Upgrade").equals("websocket", ignoreCase = true)) return response
        val body = response.use {
            try {
                it.peekBody(UPGRADE_REFUSAL_MAX_BODY_BYTES).string()
            } catch (e: IOException) {
                null
            }
        }
        throw UpgradeRefusedException(response.code, body)
    }

    private companion object {
        const val SWITCHING_PROTOCOLS = 101
    }
}
