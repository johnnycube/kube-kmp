package io.github.johnnycube.kubekmp.auth.oidc

import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.UrlProblem
import io.github.johnnycube.kubekmp.core.WebUrl

/** Small text helpers shared by the OIDC types. Internal, so the public surface stays the protocol API. */
internal object OidcText {
    private const val HEX = "0123456789ABCDEF"

    /**
     * Canonical form of an issuer for identity keys: https only, lowercase scheme and host, default port left
     * out, no trailing slash. Query, fragment and user info are rejected, as OpenID Connect Discovery requires.
     */
    fun canonicalIssuer(issuer: String): String {
        val url = WebUrl.parse(issuer)
        if (!url.isHttps) throw InvalidUrlException(UrlProblem.UNSUPPORTED_SCHEME)
        if (url.hasUserInfo || url.query != null || url.fragment != null) throw InvalidUrlException(UrlProblem.ILLEGAL_CHARACTER)
        return url.origin.endpoint + url.path.trimEnd('/')
    }

    /** `application/x-www-form-urlencoded` encoding of one key or value, spaces as `%20`. */
    fun formEncode(value: String): String {
        val result = StringBuilder(value.length)
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            if (code < 0x80 && (char.isLetterOrDigit() || char in "-._~")) {
                result.append(char)
            } else {
                result.append('%').append(HEX[code shr 4]).append(HEX[code and 0x0F])
            }
        }
        return result.toString()
    }

    /** Decodes one form-encoded component, or returns null when an escape or the UTF-8 is malformed. */
    fun formDecode(value: String): String? {
        val bytes = ArrayList<Byte>(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '+' -> bytes += ' '.code.toByte()
                char == '%' -> {
                    if (index + 2 >= value.length) return null
                    val high = value[index + 1].digitToIntOrNull(16) ?: return null
                    val low = value[index + 2].digitToIntOrNull(16) ?: return null
                    bytes += ((high shl 4) or low).toByte()
                    index += 2
                }
                char.code < 0x80 -> bytes += char.code.toByte()
                else -> return null
            }
            index++
        }
        return try {
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /**
     * Makes provider-supplied text safe to show: control, bidi and zero-width characters become U+FFFD, and the
     * length is capped. A visible marker is better than silent removal, because removal can change meaning.
     */
    fun display(value: String, maxLength: Int = 256): String {
        val result = StringBuilder(minOf(value.length, maxLength))
        for (char in value) {
            if (result.length >= maxLength) {
                result.append('…')
                break
            }
            result.append(if (isUnsafe(char)) '�' else char)
        }
        return result.toString()
    }

    private fun isUnsafe(char: Char): Boolean {
        val code = char.code
        return code < 0x20 || code in 0x7F..0x9F || code == 0x061C || code in 0x200B..0x200F || code in 0x2028..0x202E ||
            code in 0x2066..0x2069 || code == 0xFEFF
    }
}
