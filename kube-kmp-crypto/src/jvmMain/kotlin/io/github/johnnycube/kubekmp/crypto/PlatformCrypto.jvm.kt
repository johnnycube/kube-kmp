package io.github.johnnycube.kubekmp.crypto

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * JCA. `SecureRandom()` picks the platform default (NativePRNG on Linux and macOS, the OpenSSL-backed provider on
 * Android); `SecureRandom.getInstanceStrong()` is avoided on purpose because it can block on entropy.
 */
public actual object PlatformCrypto {
    private val random = SecureRandom()

    /** `MessageDigest.getInstance("SHA-256")`, one instance per call because `MessageDigest` is not thread-safe. */
    public actual val sha256: Sha256 = Sha256 { input -> MessageDigest.getInstance("SHA-256").digest(input) }

    /** One shared `SecureRandom`, which is thread-safe. */
    public actual val secureRandom: SecureRandomBytes = SecureRandomBytes { size ->
        require(size >= 0) { "size must not be negative" }
        ByteArray(size).also(random::nextBytes)
    }
}
