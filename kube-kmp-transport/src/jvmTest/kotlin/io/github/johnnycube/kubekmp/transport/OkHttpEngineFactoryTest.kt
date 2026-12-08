package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.OkHttpClient
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Point 11 of [OkHttpEngineFactory] for the WebSocket client, which `NoResendTest` (kube-kmp-client) cannot reach:
 * an upgrade is only sent again over a second address of the host. The requests' client is checked there, through
 * the wire, because Ktor's engine builds it from the preconfigured one.
 */
class OkHttpEngineFactoryTest {
    private fun clients(ping: Duration): List<OkHttpClient> {
        val engine = OkHttpEngineFactory().create(EngineSpec(TlsConfig(), Timeouts(webSocketPing = ping), TransportLimits()))
        try {
            val config = engine.config as OkHttpConfig
            val webSockets = config.webSocketFactory as OkHttpWebSockets
            return listOf(config.preconfigured!!, webSockets.delegate as OkHttpClient)
        } finally {
            engine.close()
        }
    }

    @Test
    fun okHttpNeverResendsARequestOrAWebSocketUpgrade() {
        for (ping in listOf(30.seconds, Duration.ZERO)) {
            for (client in clients(ping)) assertFalse(client.retryOnConnectionFailure, "ping $ping")
        }
    }
}
