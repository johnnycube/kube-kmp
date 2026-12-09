package io.github.johnnycube.kubekmp.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttpConfig
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/** An OkHttp engine whose client has a [SendGateInterceptor], as every engine of [OkHttpEngineFactory] has. */
internal actual fun engineAsksGates(engine: Any): Boolean {
    val config = (engine as? HttpClientEngine)?.config as? OkHttpConfig ?: return false
    return config.preconfigured?.interceptors?.any { it is SendGateInterceptor } == true
}

/**
 * Asks the gate of a request where it leaves OkHttp's dispatcher: an application interceptor runs on the dispatcher's
 * thread once the call was let out of the queue, before the connection is made, for REST calls and WebSocket upgrades
 * alike (network interceptors do not run for upgrades). A request without [SendGates.HEADER] passes untouched. One
 * with it passes, without the header, only when its gate says yes; otherwise it fails with [SendGateClosedException]
 * and nothing of it is sent. A gate is asked once: a second request with the same id fails, and so does a request
 * with more than one id.
 */
internal class SendGateInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val ids = request.headers(SendGates.HEADER)
        if (ids.isEmpty()) return chain.proceed(request)
        if (ids.size != 1 || !SendGates.pass(ids.single())) throw SendGateClosedException()
        return chain.proceed(request.newBuilder().removeHeader(SendGates.HEADER).build())
    }
}

/** The gate of a request said no where it left the engine's queue; nothing of it was sent. */
internal class SendGateClosedException : IOException("The request's gate was closed when it left the queue")
