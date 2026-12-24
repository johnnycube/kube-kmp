package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.KubeClientConfig
import io.github.johnnycube.kubekmp.client.KubeClients
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.TrustKind
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [KubeWriterContract] for the writer of `KtorKubeClient`, over the OkHttp engine of kube-kmp to a local TLS server, so
 * with the second asking where a request leaves the engine's queue.
 */
class KtorWriterContractTest : KubeWriterContract() {
    private val root = HeldCertificate.Builder().certificateAuthority(0).commonName("cluster-ca").ecdsa256().build()

    override fun subject(throttled: Int, unreachable: Boolean, fieldManager: String?): Subject {
        val received = CopyOnWriteArrayList<RecordedRequest>()
        val throttle = AtomicInteger(throttled)
        val server = MockWebServer()
        val leaf = HeldCertificate.Builder().commonName(
            "localhost",
        ).addSubjectAlternativeName("localhost").signedBy(root).ecdsa256().build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received += request
                if (throttle.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                    return json(429, """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"TooManyRequests","code":429}""")
                }
                return when {
                    request.method == "DELETE" && request.target.endsWith("/configmaps") ->
                        json(200, """{"kind":"ConfigMapList","apiVersion":"v1","metadata":{},"items":[]}""")
                    request.method == "DELETE" -> json(200, """{"kind":"Status","apiVersion":"v1","status":"Success","code":200}""")
                    else -> json(200, configMap("c").raw.toString())
                }
            }
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        // Unreachable: a port that was free a moment ago, where the server starts listening only when told.
        val port = if (unreachable) ServerSocket(0, 1, loopback).use { it.localPort } else 0
        val started = AtomicBoolean(!unreachable)
        if (!unreachable) server.start(loopback, 0)
        val engines = KubeEngines(EnginePool(OkHttpEngineFactory()))
        val endpoint = "https://localhost:${if (unreachable) port else server.port}"
        val client = runBlocking {
            KubeClients.create(
                ClusterConnection(
                    ServerEndpoint.parse(endpoint),
                    TlsConfig(TlsTrust.CustomCa(root.certificatePem())),
                    StaticTokenCredentialSource(Secret("token-1")),
                ),
                engines,
                KubeClientConfig(defaultFieldManager = fieldManager),
            )
        }
        return object : Subject {
            override val client = client
            override val server = endpoint

            // The SHA-256 of the CA certificate's DER, as `openssl x509 -fingerprint -sha256` shows it.
            override val trust = ConnectionTrust(
                TrustKind.CUSTOM_CA,
                listOf(MessageDigest.getInstance("SHA-256").digest(root.certificate.encoded).joinToString("") { "%02x".format(it) }),
            )

            override fun reached() = received.map { "${it.method} ${it.target}" }

            override fun bodies() = received.map { it.body?.utf8().orEmpty() }

            override fun reachable() {
                if (started.compareAndSet(false, true)) server.start(loopback, port)
            }

            override fun close() {
                client.close()
                runBlocking { engines.close() }
                if (started.get()) server.close()
            }
        }
    }

    private fun json(code: Int, body: String) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
}
