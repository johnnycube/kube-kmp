package io.github.johnnycube.kubekmp.auth.http

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable

/**
 * Reads a response body with a hard size limit, so a hostile provider cannot exhaust memory. The engines
 * decompress transparently, so the decompressed bytes are counted.
 */
internal object BoundedBody {
    private const val CHUNK = 8 * 1024

    /** The body, or null when [declaredLength] or the bytes read exceed [limit]. */
    suspend fun readOrNull(channel: ByteReadChannel, limit: Long, declaredLength: Long?): ByteArray? {
        if (declaredLength != null && declaredLength > limit) return null
        var buffer = ByteArray(CHUNK)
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
}
