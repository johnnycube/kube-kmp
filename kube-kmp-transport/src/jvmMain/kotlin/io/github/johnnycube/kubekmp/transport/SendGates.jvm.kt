package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.security.SecureRandom

/** An OkHttp engine whose client has a [SendGateInterceptor], as every engine of [OkHttpEngineFactory] has. */
internal actual fun engineAsksGates(engine: Any): Boolean {
    val config = (engine as? HttpClientEngine)?.config as? OkHttpConfig ?: return false
    return config.preconfigured?.interceptors?.any { it is SendGateInterceptor } == true
}

/** 128 bits of [SecureRandom], as hex. */
@OptIn(ExperimentalStdlibApi::class)
internal actual fun newGateToken(): String = ByteArray(16).also { random.nextBytes(it) }.toHexString()

private val random = SecureRandom()

internal actual fun refusedByFence(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(16).any { it is SendFenceException }

/**
 * Asks the gate of a request where it leaves OkHttp's dispatcher: an application interceptor runs on the dispatcher's
 * thread once the call was let out of the queue, before the connection is made, for REST calls and WebSocket upgrades
 * alike (network interceptors do not run for upgrades). A request with [SendGates.HEADER] passes, without the header,
 * only when its gate says yes; otherwise it fails with [SendGateClosedException] and nothing of it is sent. A gate is
 * asked once: a second request with the same id fails, and so does a request with more than one id.
 *
 * It is also the run-time fence of [SendGates], and fails closed: a request without a gate passes only when
 * [SendGates.allows] says so for its mark ([SendGates.MARK_HEADER]), unmarked requests included; otherwise it fails
 * with [SendFenceException], nothing of it sent. WebSocket upgrades carry their `Upgrade` header here already. Both
 * headers are removed from what leaves. [withClientCertificate] is whether the engine presents a client certificate.
 */
internal class SendGateInterceptor(private val withClientCertificate: Boolean) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val ids = request.headers(SendGates.HEADER)
        val marks = request.headers(SendGates.MARK_HEADER)
        if (ids.isNotEmpty()) {
            if (ids.size != 1 || marks.size > 1 || !SendGates.pass(ids.single())) throw SendGateClosedException()
        } else {
            val allowed = marks.size <= 1 &&
                SendGates.allows(
                    marks.singleOrNull(),
                    request.method,
                    request.url.pathSegments,
                    request.url.encodedPath,
                    request.url.encodedQuery,
                    request::headers,
                    listOfNotNull(request.body?.contentType()?.toString()) + request.headers("Content-Type"),
                    withClientCertificate,
                )
            if (!allowed) throw SendFenceException(request.method)
        }
        return chain.proceed(request.newBuilder().removeHeader(SendGates.HEADER).removeHeader(SendGates.MARK_HEADER).build())
    }
}

/** The gate of a request said no where it left the engine's queue; nothing of it was sent. */
internal class SendGateClosedException : IOException("The request's gate was closed when it left the queue")

/** A request that the fence of [SendGates] does not let out tried to leave; nothing of it was sent. */
internal class SendFenceException(method: String) : IOException("A $method that the fence does not allow tried to leave the engine")
