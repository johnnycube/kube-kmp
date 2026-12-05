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

    /**
     * Reads [channel] to the end. Fails with `ResponseTooLarge(BODY)` as soon as more than [limit] bytes arrived,
     * or before reading when [declaredLength] already exceeds it.
     */
    suspend fun read(channel: ByteReadChannel, limit: Long, declaredLength: Long?): ByteArray =
        readOrNull(channel, limit, declaredLength) ?: throw tooLarge(limit)

    /** Like [read], but returns null instead of failing when the body is too large. Used for error bodies. */
    suspend fun readOrNull(channel: ByteReadChannel, limit: Long, declaredLength: Long?): ByteArray? {
        if (declaredLength != null && declaredLength > limit) return null
        var buffer = ByteArray(minOf(declaredLength ?: CHUNK.toLong(), limit).toInt().coerceAtLeast(CHUNK))
        var size = 0
        val chunk = ByteArray(CHUNK)
        while (true) {
            val read = channel.readAvailable(chunk)
            if (read < 0) break
            if (size.toLong() + read > limit) return null
            if (size + read > buffer.size) buffer = buffer.copyOf(maxOf(size + read, minOf(buffer.size.toLong() * 2, limit).toInt()))
            chunk.copyInto(buffer, size, 0, read)
            size += read
        }
        channel.closedCause?.let { throw it }
        return buffer.copyOf(size)
    }

    fun tooLarge(limit: Long): KubeException.Transport =
        KubeException.Transport(TransportFailure.ResponseTooLarge(SizeLimit.BODY, limit), "The response exceeds $limit bytes")
}
