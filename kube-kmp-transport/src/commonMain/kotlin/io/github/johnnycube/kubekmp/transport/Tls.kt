package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.TransportFailure

/**
 * Marks the construction of a TLS configuration without certificate verification. Opting in is a statement
 * that a user explicitly acknowledged the risk for one non-production cluster.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Disables TLS verification. Only for a cluster the user explicitly marked as insecure; never from an import.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
@MustBeDocumented
public annotation class InsecureTlsApi

/**
 * Which server certificates a cluster connection accepts. Verification is always on except for
 * [InsecureAcknowledged]. New kinds may be added; keep an `else` branch.
 */
public sealed interface TlsTrust {
    /**
     * What the platform trusts by default. On a JVM that is its default trust store. On Android it is what the network
     * security config of the app allows: the system's CAs, and the ones the user installed only if the app's config trusts
     * them, which it does not by default.
     */
    public data object SystemRoots : TlsTrust

    /**
     * The certificates in [pemBundle] replace the system roots for this cluster only, never globally. This is
     * what `certificate-authority-data` of a kubeconfig becomes.
     *
     * The constructor looks only for a PEM block. The certificates are read when an engine is built for them, so a bundle
     * that no platform can read fails there, in `KubeClients.create`, with [IllegalArgumentException].
     */
    public class CustomCa(
        /** One or more PEM `CERTIFICATE` blocks. Private keys are rejected. */
        public val pemBundle: String,
    ) : TlsTrust {
        init {
            require(CERT_BEGIN in pemBundle) { "The CA bundle contains no PEM certificate" }
            require("PRIVATE KEY" !in pemBundle) { "The CA bundle must not contain a private key" }
        }

        /** Number of certificates in the bundle. */
        public val certificateCount: Int get() = pemBundle.windowed(CERT_BEGIN.length).count { it == CERT_BEGIN }

        override fun equals(other: Any?): Boolean = other is CustomCa && other.pemBundle == pemBundle

        override fun hashCode(): Int = pemBundle.hashCode()

        override fun toString(): String = "CustomCa($certificateCount certificates)"

        private companion object {
            const val CERT_BEGIN = "-----BEGIN CERTIFICATE-----"
        }
    }

    /**
     * Verification with [base] plus a CA pin: the verified chain must contain a CA certificate whose
     * SubjectPublicKeyInfo has one of the SHA-256 digests in [caSpkiSha256]. Several pins allow a CA
     * rotation. A mismatch fails with [TransportFailure.CaChanged] and blocks the cluster until the user
     * confirms the new CA. The pin is checked on every connection, including WebSocket upgrades and
     * reconnects (see [CaPinning]).
     */
    public class Pinned(
        caSpkiSha256: Set<Sha256Fingerprint>,
        /** The verification the pin is added to: [SystemRoots] or [CustomCa]. */
        public val base: TlsTrust = SystemRoots,
    ) : TlsTrust {
        /** Accepted CA SPKI digests. Not empty. A copy: a change of the set given to the constructor does not reach it. */
        public val caSpkiSha256: Set<Sha256Fingerprint> = caSpkiSha256.toSet()

        init {
            require(this.caSpkiSha256.isNotEmpty()) { "A pinned trust needs at least one pin" }
            require(base is SystemRoots || base is CustomCa) { "A pin is added to SystemRoots or CustomCa only" }
        }

        override fun equals(other: Any?): Boolean = other is Pinned && other.caSpkiSha256 == caSpkiSha256 && other.base == base

        override fun hashCode(): Int = caSpkiSha256.hashCode() * 31 + base.hashCode()

        override fun toString(): String = "Pinned(${caSpkiSha256.joinToString()}, base=$base)"
    }

    /**
     * No verification at all. Exists for homelab clusters with a self-signed certificate the user cannot
     * export, after an explicit per-cluster opt-in with a permanent warning.
     *
     * Must never be built from an imported kubeconfig: `insecure-skip-tls-verify: true` in a file is reported
     * to the user, who then decides. Never allowed for a production cluster. The constructor needs
     * [InsecureTlsApi] so every place that builds one is easy to find in review.
     */
    public class InsecureAcknowledged @InsecureTlsApi constructor() : TlsTrust {
        override fun equals(other: Any?): Boolean = other is InsecureAcknowledged

        override fun hashCode(): Int = INSECURE_HASH

        override fun toString(): String = "InsecureAcknowledged"

        private companion object {
            const val INSECURE_HASH = 0x1ce
        }
    }
}

/**
 * A client certificate and its private key, as an opaque handle implemented by the consumer per platform.
 *
 * The private key is typically non-exportable (Android Keystore, iOS keychain), so the library never sees
 * key bytes. Each engine factory documents the platform interface it expects in addition to this one, for
 * example a JVM `X509KeyManager` or a Darwin `SecIdentity`, and rejects identities that do not implement it.
 * The identity is presented only to the cluster it belongs to: engines are created per identity.
 */
public interface ClientIdentity {
    /**
     * Non-secret identifier of exactly one private key with one certificate chain, for example the keystore alias and the
     * certificate's fingerprint. Part of the engine key and of logs.
     *
     * Identities of one id share an engine, and the engine keeps the identity it was built with. After a certificate was
     * renewed under the same id, the old one stays in use until the engine is evicted (`EnginePool.evict`): give the
     * renewed certificate an id of its own, or evict.
     */
    public val id: String
}

/** TLS settings of one cluster connection. */
public class TlsConfig(
    /** Which server certificates are accepted. */
    public val trust: TlsTrust = TlsTrust.SystemRoots,
    /**
     * `tls-server-name` of a kubeconfig: the name used for SNI and for hostname verification instead of the
     * URL host. An ASCII DNS name: at most 253 characters, 63 per label, no dot at the end. Never implemented by disabling
     * hostname verification.
     */
    public val serverName: String? = null,
    /** Client certificate for mTLS, or null. */
    public val clientIdentity: ClientIdentity? = null,
) {
    init {
        require(serverName == null || isDnsName(serverName.lowercase())) { "serverName must be an ASCII DNS name" }
    }

    override fun equals(other: Any?): Boolean = other is TlsConfig &&
        other.trust == trust &&
        other.serverName == serverName &&
        other.clientIdentity == clientIdentity

    override fun hashCode(): Int {
        var result = trust.hashCode()
        result = 31 * result + serverName.hashCode()
        result = 31 * result + clientIdentity.hashCode()
        return result
    }

    override fun toString(): String = "TlsConfig(trust=$trust, serverName=$serverName, clientIdentity=$clientIdentity)"

    private companion object {
        const val MAX_NAME = 253
        const val MAX_LABEL = 63
        val LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")

        // The lengths first: what SNI refuses must not get as far as a handshake, nor a long text to the expression.
        fun isDnsName(name: String): Boolean =
            name.length <= MAX_NAME && name.split('.').all { it.length <= MAX_LABEL && LABEL.matches(it) }
    }
}

/**
 * The pure part of CA pinning: a comparison of pin values, no crypto. The engine computes the SHA-256 of the
 * SPKI of every CA certificate in the chain it verified, with `Spki.pinSha256` and the `Sha256` port of
 * `kube-kmp-crypto`, and asks [check]. Keeping the decision here makes it the same on every platform and
 * testable without a TLS stack. This module defines no crypto ports of its own.
 */
public object CaPinning {
    /**
     * Returns null when [presentedCaSpkiSha256] (CA certificates of the verified chain, closest to the leaf
     * first) contains a pin of [trust], else the exception to fail the connection with. An empty chain never matches.
     *
     * The leaf is not among them, with one exception: a serving certificate that is self-signed, or is itself what the
     * trust holds, has no CA to pin and counts as its own.
     */
    public fun check(trust: TlsTrust.Pinned, presentedCaSpkiSha256: List<Sha256Fingerprint>): KubeException.Transport? {
        if (presentedCaSpkiSha256.any { it in trust.caSpkiSha256 }) return null
        return KubeException.Transport(
            TransportFailure.CaChanged(trust.caSpkiSha256, presentedCaSpkiSha256),
            "The cluster presented a CA that does not match the pin",
        )
    }
}
