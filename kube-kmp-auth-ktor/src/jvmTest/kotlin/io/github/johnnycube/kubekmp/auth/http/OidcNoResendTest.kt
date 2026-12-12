package io.github.johnnycube.kubekmp.auth.http

import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.RefreshResult
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsTrust
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The token POST is sent once. With OkHttp's `retryOnConnectionFailure` on, a refresh whose connection broke after
 * the provider had read it was sent again: a provider that rotates refresh tokens answers the second one with
 * `invalid_grant`, which ends the session, and may revoke the new tokens it had just issued. Through the engines of
 * [OkHttpEngineFactory], the refresh fails as transient instead, and the provider saw it once.
 */
class OidcNoResendTest {
    private val root = HeldCertificate.Builder().certificateAuthority(1).commonName("idp-ca").ecdsa256().build()
    private val leaf = HeldCertificate.Builder()
        .commonName("localhost")
        .addSubjectAlternativeName("localhost")
        .signedBy(root)
        .ecdsa256()
        .build()

    @Test
    fun aRefreshIsSentOnceWhenTheConnectionBreaksAfterTheProviderReadIt() = refreshSentOnce(
        MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build(),
    ) { result, protocols ->
        val failure = assertIs<OidcHttpException>(assertIs<RefreshResult.TransientFailure>(result, "$protocols").cause)
        assertEquals(OidcHttpProblem.TRANSPORT, failure.problem, "$protocols")
        assertEquals(TransportFailure.ConnectionLost, failure.transportFailure, "$protocols")
    }

    /**
     * OkHttp follows a `503` with `Retry-After: 0` by sending the request again, whatever `retryOnConnectionFailure`
     * says, unless the body is one-shot; the engines of [OkHttpEngineFactory] make every body one-shot.
     */
    @Test
    fun aRefreshIsSentOnceAfterA503WithRetryAfter0() = refreshSentOnce(
        MockResponse.Builder().code(503).addHeader("Retry-After", "0").body("busy").build(),
    ) { result, protocols ->
        assertIs<RefreshResult.TransientFailure>(result, "$protocols")
    }

    private fun refreshSentOnce(answer: MockResponse, verify: (RefreshResult, List<Protocol>) -> Unit) = runBlocking {
        withTimeout(60.seconds) {
            for (protocols in listOf(listOf(Protocol.HTTP_1_1), listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))) {
                val server = MockWebServer()
                server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, root.certificate).build().sslSocketFactory())
                server.protocols = protocols
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val engines = EnginePool(OkHttpEngineFactory())
                try {
                    val issuer = "https://localhost:${server.port}"
                    val client = KtorOidcClient(
                        engines,
                        settings = { OidcClientSettings(trust = TlsTrust.CustomCa(root.certificatePem())) },
                        config = OidcHttpConfig(
                            requestTimeout = 20.seconds,
                            engineTimeouts = Timeouts(connect = 5.seconds, read = 5.seconds),
                        ),
                    )
                    // Discovery warms the connection.
                    server.enqueue(
                        MockResponse.Builder().body(
                            """{"issuer":"$issuer","authorization_endpoint":"$issuer/auth","token_endpoint":"$issuer/token",""" +
                                """"code_challenge_methods_supported":["S256"]}""",
                        ).build(),
                    )
                    // The provider reads the refresh whole, then answers it.
                    server.enqueue(answer)
                    // What a resend of the rotated refresh token would get.
                    server.enqueue(MockResponse.Builder().code(400).body("""{"error":"invalid_grant"}""").build())

                    val result = client.refresh(OidcIdentity(issuer, "kubernetes", setOf("openid")), Secret("refresh-1"))

                    verify(result, protocols)
                    assertEquals(2, server.requestCount, "$protocols: discovery and one token request")
                    assertEquals("GET", server.takeRequest().method)
                    assertEquals("POST", server.takeRequest().method)
                } finally {
                    engines.close()
                    server.close()
                }
            }
        }
    }
}
