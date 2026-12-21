package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.transport.Backoff
import io.github.johnnycube.kubekmp.transport.ClusterConnection
import io.github.johnnycube.kubekmp.transport.CredentialSource
import io.github.johnnycube.kubekmp.transport.RetryPolicy
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.StaticTokenCredentialSource
import io.github.johnnycube.kubekmp.transport.TlsConfig
import io.github.johnnycube.kubekmp.transport.TransportConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlin.random.Random

/** One request as the fake server saw it. */
internal class Seen(val method: String, val url: Url, val headers: Headers, val body: String?, val contentType: String?) {
    val path: String get() = url.encodedPath
    val query: String get() = url.encodedQuery

    override fun toString(): String = "$method ${url.encodedPathAndQuery}"
}

internal typealias Reply = suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData

/**
 * A scripted API server on Ktor's MockEngine: answers are queued in order, every request is recorded. The
 * engine runs on the test scheduler, so retries, backoff and the watch idle timer use virtual time.
 */
internal class MockApi(scope: TestScope) {
    val seen = ArrayList<Seen>()
    private val replies = ArrayDeque<Reply>()

    val engine = MockEngine(
        MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler { request ->
                val body = request.body.toByteArray().takeIf { it.isNotEmpty() }?.decodeToString()
                seen += Seen(request.method.value, request.url, request.headers, body, request.body.contentType?.toString())
                val reply = replies.removeFirstOrNull() ?: error("No answer queued for ${request.url}")
                reply(request)
            }
        },
    )

    fun reply(reply: Reply): MockApi = apply { replies.addLast(reply) }

    fun json(body: String, status: Int = 200, vararg headers: Pair<String, String>): MockApi = reply {
        val all = listOf("Content-Type" to listOf("application/json")) + headers.map { it.first to listOf(it.second) }
        respond(body, HttpStatusCode.fromValue(status), headersOf(*all.toTypedArray()))
    }

    fun status(code: Int, reason: String, message: String = reason, vararg headers: Pair<String, String>): MockApi =
        json(
            """{"kind":"Status","apiVersion":"v1","status":"Failure","reason":"$reason","message":"$message","code":$code}""",
            code,
            *headers,
        )

    /** Streams [channel] as the body; the test writes watch lines into it. */
    fun stream(channel: ByteReadChannel, status: Int = 200): MockApi = reply {
        respond(channel, HttpStatusCode.fromValue(status), headersOf("Content-Type", "application/json"))
    }

    fun client(
        config: KubeClientConfig = fastConfig(),
        credentials: CredentialSource = StaticTokenCredentialSource(Secret(TOKEN)),
        endpoint: ServerEndpoint = ServerEndpoint.parse("https://kube.example:6443/k8s/clusters/c-1"),
        listener: HttpEventListener? = null,
    ): KtorKubeClient = KtorKubeClient(ClusterConnection(endpoint, TlsConfig(), credentials), engine, config, Random(7), listener)

    companion object {
        const val TOKEN = "s3cr3t-token"
        const val BASE = "/k8s/clusters/c-1"

        /** [transport] with the jitter of its retries off, so that the delays are known. */
        fun fastConfig(transport: TransportConfig = TransportConfig(), defaultFieldManager: String? = null): KubeClientConfig {
            val retry = transport.retry
            val backoff = retry.backoff
            val steady = RetryPolicy(
                retry.maxAttempts,
                Backoff(backoff.initial, backoff.max, backoff.multiplier, jitter = 0.0),
                retry.maxRetryAfter,
            )
            return KubeClientConfig(
                TransportConfig(transport.timeouts, steady, transport.limits, transport.userAgent, transport.gzip),
                defaultFieldManager,
            )
        }
    }
}

/** A watch body the test writes lines into. */
internal class WatchBody {
    val channel = ByteChannel(autoFlush = true)

    suspend fun line(text: String) {
        channel.writeStringUtf8(text + "\n")
    }

    suspend fun raw(text: String) {
        channel.writeStringUtf8(text)
    }

    fun end() {
        channel.close()
    }
}

internal fun pod(name: String, rv: String = "1", namespace: String = "shop"): String =
    """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"$namespace","resourceVersion":"$rv","uid":"uid-$name"}}"""

internal fun podList(rv: String, continueToken: String? = null, vararg names: String): String =
    """{"apiVersion":"v1","kind":"PodList","metadata":{"resourceVersion":"$rv"${continueToken?.let { ",\"continue\":\"$it\"" } ?: ""}},""" +
        """"items":[${names.joinToString(",") { pod(it) }}]}"""

internal fun event(type: String, name: String, rv: String = "1"): String = """{"type":"$type","object":${pod(name, rv)}}"""
