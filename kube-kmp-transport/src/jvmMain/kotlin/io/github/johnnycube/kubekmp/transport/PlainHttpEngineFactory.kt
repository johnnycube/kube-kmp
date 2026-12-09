package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint

/**
 * Ktor CIO engines for `http://` clusters the user explicitly opted in to (`ServerEndpoint.parse(url,
 * allowInsecureHttp = true)`), and for nothing else.
 *
 * Why a second engine: on Android, OkHttp enforces the app's network security config, which forbids cleartext
 * for every host and cannot make a run-time exception for one user-approved cluster. The CIO engine does not
 * consult that policy (pock8s decision 0003). Keeping OkHttp strict for everything else means a bug that sends
 * an https cluster or an identity provider over http still fails closed.
 *
 * Guarantees:
 * - Only the default [TlsConfig] is accepted: a plain http cluster has no CA, pin, server name or client
 *   certificate. Anything else is rejected with [IllegalArgumentException].
 * - An `https` request through such an engine fails: its trust manager refuses every certificate. Its [EngineTrust]
 *   has no trust, so a client given it for an `https` server reports the trust of its writes as unknown.
 * - No redirects (the client disables them), no cookies, and no credentials: the client refuses to build an
 *   http cluster with any credential source but `NoCredentialSource`, and `CredentialExecutor` never sends a
 *   bearer token over http.
 * - The client checks that every request goes to its own endpoint, so a shared engine never reaches another
 *   origin on behalf of a cluster.
 */
public class PlainHttpEngineFactory : EngineFactory<HttpClientEngine> {
    override fun create(spec: EngineSpec): HttpClientEngine {
        require(spec.tls == TlsConfig()) { "A plain http engine has no TLS settings" }
        val engine = CIO.create {
            // Timeouts are set per request by the client; 0 lets watches run without a request timeout.
            requestTimeout = 0
            endpoint {
                connectTimeout = spec.timeouts.connect.inWholeMilliseconds
            }
            https {
                trustManager = RefuseAllTrustManager
            }
        }
        // No trust: an https server through this engine is refused, whatever the client's connection says.
        EngineTrusts.record(engine, EngineTrust(trust = null, serverName = null, caCertificatesSha256 = emptyList()))
        return engine
    }
}
