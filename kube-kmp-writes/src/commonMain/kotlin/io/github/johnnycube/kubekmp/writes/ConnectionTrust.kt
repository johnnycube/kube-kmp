package io.github.johnnycube.kubekmp.writes

/**
 * How the connection of a write verifies the server it goes to, see [ConnectionTrust].
 *
 * New kinds may come in a minor release, so a `when` over it needs an `else`; in a [SendCheck] that `else` answers false.
 */
public enum class TrustKind {
    /** The platform's system roots verify the server's certificate. */
    SYSTEM_ROOTS,

    /** Only the certificates of a CA bundle the client was given, [ConnectionTrust.caCertificatesSha256], verify it. */
    CUSTOM_CA,

    /** No certificate is verified: an `InsecureAcknowledged` trust the user opted in to for this cluster. */
    INSECURE_SKIP_VERIFY,

    /** No TLS at all: an `http` server the client was allowed to use. */
    PLAIN_HTTP,

    /**
     * kube-kmp does not know which certificates the connection accepts: the client's engine was not built by one of
     * kube-kmp's engine factories (a consumer built it and passed it to the `KtorKubeClient` constructor), so its TLS
     * setup is the consumer's; or an `https` server goes through the engine of plain http clusters, which accepts no
     * certificate. A check that binds a write to a confirmed trust must treat it as not matching any. Added in 0.3.1,
     * last, so the other values keep their ordinals; talos-kmp's [TrustKind] has the same value with the same meaning.
     */
    UNKNOWN,
}

/**
 * The TLS trust a write's attempt goes out with: which certificates the client's connection accepts from the server,
 * described in neutral terms. The client reads it from its engine, as kube-kmp's engine factory recorded it when it
 * built the engine, never from the caller of the write nor from the connection the client was given with the engine;
 * [TrustKind.UNKNOWN] for an engine kube-kmp did not build. A check can bind a write to the trust the user confirmed
 * for the cluster. talos-kmp has the same type with the same property names ([kind], [caCertificatesSha256]), but
 * the kinds only partly overlap: both have [TrustKind.CUSTOM_CA] and [TrustKind.UNKNOWN]; [TrustKind.SYSTEM_ROOTS],
 * [TrustKind.INSECURE_SKIP_VERIFY] and [TrustKind.PLAIN_HTTP] are kube-kmp's only, and talos-kmp has no
 * [pinnedCaSpkiSha256].
 *
 * What is hashed. [caCertificatesSha256] has the SHA-256 of the DER encoding of each certificate the engine took as a
 * trust anchor from a custom CA bundle, in the bundle's order, as lowercase hex without separators: the value
 * `openssl x509 -noout -fingerprint -sha256` prints for that certificate, without its colons. On iOS that is one per
 * `CERTIFICATE` block; on the JVM every certificate the JDK reads from the bundle, which also takes blocks with other
 * labels (`X509 CERTIFICATE`, `TRUSTED CERTIFICATE`, `PKCS7`). The PEM text itself is not hashed, so line breaks and
 * comments do not change it. Every certificate listed is a trust anchor, so a check that binds to a confirmed CA
 * compares the whole list, not its first entry.
 *
 * [pinnedCaSpkiSha256] has the CA pins of a pinned trust (`TlsTrust.Pinned`): SHA-256 of a CA certificate's
 * SubjectPublicKeyInfo, lowercase hex. The verified chain must also contain a CA with one of them. [kind] is then the
 * kind the pin is added to, [TrustKind.SYSTEM_ROOTS] or [TrustKind.CUSTOM_CA].
 *
 * The constructor is public so that a check can be tested with values of its own. It lowercases the digests and
 * refuses a combination the client never reports: certificates for any kind but [TrustKind.CUSTOM_CA], none for it,
 * pins for [TrustKind.INSECURE_SKIP_VERIFY], [TrustKind.PLAIN_HTTP] or [TrustKind.UNKNOWN], a digest that is not 32
 * bytes of hex. Equal when kind, certificates (in order) and pins are equal.
 */
public class ConnectionTrust(
    /** Which certificates the connection accepts. */
    public val kind: TrustKind,
    caCertificatesSha256: List<String> = emptyList(),
    pinnedCaSpkiSha256: Set<String> = emptySet(),
) {
    /**
     * For [TrustKind.CUSTOM_CA], the SHA-256 of the DER of each certificate of the bundle, in order, lowercase hex;
     * empty for every other kind. Read-only, also through a cast to a mutable list.
     */
    public val caCertificatesSha256: List<String> = ReadOnlyList(caCertificatesSha256.map(::digest))

    /**
     * The SHA-256 SPKI pins of a pinned trust, lowercase hex; empty without pins. The same text as the pins of the
     * transport: `trust.caSpkiSha256.map { it.hex }.toSet()` of a `TlsTrust.Pinned`. Read-only, also through a cast.
     */
    public val pinnedCaSpkiSha256: Set<String> = ReadOnlySet(pinnedCaSpkiSha256.map(::digest))

    init {
        require((kind == TrustKind.CUSTOM_CA) == this.caCertificatesSha256.isNotEmpty()) {
            "the certificates of a CA bundle come with CUSTOM_CA, and only with it"
        }
        require(this.pinnedCaSpkiSha256.isEmpty() || kind == TrustKind.SYSTEM_ROOTS || kind == TrustKind.CUSTOM_CA) {
            "a pin is added to SYSTEM_ROOTS or CUSTOM_CA only"
        }
    }

    override fun equals(other: Any?): Boolean = other is ConnectionTrust &&
        other.kind == kind &&
        other.caCertificatesSha256 == caCertificatesSha256 &&
        other.pinnedCaSpkiSha256 == pinnedCaSpkiSha256

    override fun hashCode(): Int = (kind.hashCode() * 31 + caCertificatesSha256.hashCode()) * 31 + pinnedCaSpkiSha256.hashCode()

    override fun toString(): String = buildString {
        append("ConnectionTrust(").append(kind)
        if (caCertificatesSha256.isNotEmpty()) append(", ca=").append(caCertificatesSha256.joinToString(prefix = "[", postfix = "]"))
        if (pinnedCaSpkiSha256.isNotEmpty()) append(", pins=").append(pinnedCaSpkiSha256.joinToString(prefix = "[", postfix = "]"))
        append(')')
    }

    // Read-only on every platform: kotlin.collections.AbstractList and AbstractSet have no mutators, and the arrays
    // behind them are private (see OutgoingWrite.query).
    private class ReadOnlyList(items: List<String>) : AbstractList<String>() {
        private val items: Array<String> = items.toTypedArray()

        override val size: Int get() = items.size

        override fun get(index: Int): String = items[index]
    }

    private class ReadOnlySet(items: Collection<String>) : AbstractSet<String>() {
        private val items: Array<String> = items.distinct().toTypedArray()

        override val size: Int get() = items.size

        override fun iterator(): Iterator<String> = items.iterator()
    }

    private companion object {
        const val SHA256_HEX = 64

        fun digest(text: String): String {
            val hex = text.lowercase()
            require(hex.length == SHA256_HEX && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                "a SHA-256 digest is 64 hex digits"
            }
            return hex
        }
    }
}
