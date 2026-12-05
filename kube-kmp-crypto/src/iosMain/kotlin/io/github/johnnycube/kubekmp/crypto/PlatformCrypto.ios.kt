package io.github.johnnycube.kubekmp.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault

/**
 * CommonCrypto `CC_SHA256` and Security `SecRandomCopyBytes`, through the platform libraries Kotlin/Native ships, so
 * no cinterop definition and no third-party code is involved.
 */
@OptIn(ExperimentalForeignApi::class)
public actual object PlatformCrypto {
    /** `CC_SHA256`. Stateless, so thread-safe. */
    public actual val sha256: Sha256 = Sha256 { input ->
        val out = UByteArray(CC_SHA256_DIGEST_LENGTH)
        out.usePinned { output ->
            if (input.isEmpty()) {
                CC_SHA256(null, 0u, output.addressOf(0))
            } else {
                input.usePinned { data -> CC_SHA256(data.addressOf(0), input.size.convert(), output.addressOf(0)) }
            }
        }
        out.asByteArray()
    }

    /** `SecRandomCopyBytes` with the default generator. Fails loudly rather than return predictable bytes. */
    public actual val secureRandom: SecureRandomBytes = SecureRandomBytes { size ->
        require(size >= 0) { "size must not be negative" }
        val out = ByteArray(size)
        if (size > 0) {
            val status = out.usePinned { SecRandomCopyBytes(kSecRandomDefault, size.convert(), it.addressOf(0)) }
            check(status == errSecSuccess) { "SecRandomCopyBytes failed with status $status" }
        }
        out
    }
}
