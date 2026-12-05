package io.github.johnnycube.kubekmp.crypto

/**
 * SHA-256 over a byte array.
 *
 * A port rather than a dependency, so common code stays free of platform crypto and tests can pass a fake. Used for
 * PKCE S256 challenges and CA public key pins. Production code passes [PlatformCrypto.sha256].
 */
public fun interface Sha256 {
    /** The 32-byte digest of [input]. */
    public fun digest(input: ByteArray): ByteArray
}

/**
 * A source of cryptographically secure random bytes.
 *
 * A port rather than `kotlin.random.Random`, because a predictable PKCE verifier, `state` or `nonce` is a security
 * bug that no test notices. Production code passes [PlatformCrypto.secureRandom].
 */
public fun interface SecureRandomBytes {
    /** [size] fresh random bytes. Callers check the size they get back; implementations must never return fewer. */
    public fun next(size: Int): ByteArray
}

/**
 * The platform implementations of [Sha256] and [SecureRandomBytes]: JCA on the JVM and Android, CommonCrypto and
 * Security on iOS.
 *
 * Shipped by the library so that every consumer does not write the same thirty lines, and so that nobody wires
 * `kotlin.random.Random` into a security parameter by accident. Both members are thread-safe and never block on
 * entropy.
 */
public expect object PlatformCrypto {
    /** SHA-256 from the platform's crypto library. */
    public val sha256: Sha256

    /** The platform's cryptographically secure random number generator. */
    public val secureRandom: SecureRandomBytes
}
