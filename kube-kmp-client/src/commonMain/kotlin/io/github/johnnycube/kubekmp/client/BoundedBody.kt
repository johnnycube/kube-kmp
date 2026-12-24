package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable

/**
 * Reads response bodies with a hard size limit. The engines decompress gzip transparently (OkHttp, Darwin), so
 * the bytes counted here are the decompressed bytes and a small compressed body cannot expand past the limit.
 */
internal object BoundedBody {
    private const val CHUNK = 16 * 1024

    /** The first buffer, whatever length the server declares: the memory grows with what has arrived. */
    private const val MAX_INITIAL = 64 * 1024

    /** The largest array every JVM can make. */
    private const val MAX_ARRAY = Int.MAX_VALUE - 8L

    /**
     * Reads [channel] to the end. Fails with `ResponseTooLarge(BODY)` as soon as more than [limit] bytes arrived,
     * or before reading when [declaredLength] already exceeds it.
     */
    suspend fun read(channel: ByteReadChannel, limit: Long, declaredLength: Long?): ByteArray =
        readOrNull(channel, limit, declaredLength) ?: throw tooLarge(limit)

    /** Like [read], but returns null instead of failing when the body is too large. Used for error bodies. */
    suspend fun readOrNull(channel: ByteReadChannel, limit: Long, declaredLength: Long?): ByteArray? {
        if (declaredLength != null && declaredLength > limit) return null
        val most = minOf(limit, MAX_ARRAY)
        var buffer = ByteArray((declaredLength ?: 0).coerceIn(CHUNK.toLong(), MAX_INITIAL.toLong()).toInt())
        var size = 0
        val chunk = ByteArray(CHUNK)
        while (true) {
            val read = channel.readAvailable(chunk)
            if (read < 0) break
            if (size.toLong() + read > most) return null
            if (size + read > buffer.size) buffer = buffer.copyOf(maxOf(size + read, minOf(buffer.size * 2L, most).toInt()))
            chunk.copyInto(buffer, size, 0, read)
            size += read
        }
        channel.closedCause?.let { throw it }
        return if (size == buffer.size) buffer else buffer.copyOf(size)
    }

    fun tooLarge(limit: Long): KubeException.Transport =
        KubeException.Transport(TransportFailure.ResponseTooLarge(SizeLimit.BODY, limit), "The response exceeds $limit bytes")
}
