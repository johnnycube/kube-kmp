package io.github.johnnycube.kubekmp.yaml

/**
 * Upper bounds applied while YAML is decoded. Every limit is enforced by kube-kmp's own code, not by the parser
 * library, and a violation is a [YamlDecodeException] of kind [YamlDecodeException.Kind.LIMIT] with the position
 * where it was detected.
 *
 * Exists because YAML reaches this library from untrusted places: a kubeconfig pasted or scanned from a QR code, a
 * manifest from the clipboard, a file from the network. Without bounds, a few hundred bytes of aliases expand to gigabytes
 * (billion laughs), deep nesting overflows the stack of every recursive consumer (`equals`, renderers), and a large
 * paste stalls the UI. Pick the preset for the source; build a custom instance only with a reason.
 */
public class YamlLimits(
    /** Characters in the whole input, all documents together. Checked before the parser sees a single character. */
    public val maxInputChars: Int,
    /**
     * Open mappings and sequences on one path. Bounds the recursion depth of every consumer of the tree; should equal
     * the transport's JSON depth limit, so trees from YAML and from the API server are equally safe.
     */
    public val maxDepth: Int,
    /** Nodes (scalars and collections) in all documents, counted after alias expansion. */
    public val maxNodes: Int,
    /** Nodes produced by alias expansion alone. Stops billion-laughs inputs while allowing modest anchor use. */
    public val maxAliasExpandedNodes: Int,
    /** Documents in one `---` separated stream. */
    public val maxDocuments: Int,
    /** Characters in one mapping key. */
    public val maxKeyChars: Int,
) {
    init {
        require(maxInputChars > 0 && maxDepth > 0 && maxNodes > 0 && maxDocuments > 0 && maxKeyChars > 0) { "Limits must be positive" }
        require(maxAliasExpandedNodes >= 0) { "maxAliasExpandedNodes must not be negative" }
    }

    override fun equals(other: Any?): Boolean = other is YamlLimits &&
        other.maxInputChars == maxInputChars &&
        other.maxDepth == maxDepth &&
        other.maxNodes == maxNodes &&
        other.maxAliasExpandedNodes == maxAliasExpandedNodes &&
        other.maxDocuments == maxDocuments &&
        other.maxKeyChars == maxKeyChars

    override fun hashCode(): Int {
        var result = maxInputChars.hashCode()
        result = 31 * result + maxDepth.hashCode()
        result = 31 * result + maxNodes.hashCode()
        result = 31 * result + maxAliasExpandedNodes.hashCode()
        result = 31 * result + maxDocuments.hashCode()
        result = 31 * result + maxKeyChars.hashCode()
        return result
    }

    override fun toString(): String = "YamlLimits(maxInputChars=$maxInputChars, maxDepth=$maxDepth, maxNodes=$maxNodes, " +
        "maxAliasExpandedNodes=$maxAliasExpandedNodes, maxDocuments=$maxDocuments, maxKeyChars=$maxKeyChars)"

    public companion object {
        /** Manifests and multi-document streams (pasted or rendered Helm output, `kubectl get -o yaml`): 8 MiB, depth 256. */
        public val Manifests: YamlLimits = YamlLimits(
            maxInputChars = 8 * 1024 * 1024,
            maxDepth = 256,
            maxNodes = 2_000_000,
            maxAliasExpandedNodes = 100_000,
            maxDocuments = 10_000,
            maxKeyChars = 4_096,
        )

        /** Kubeconfig import by paste, file or QR code: 1 MiB (larger than any QR code and any real kubeconfig), depth 64. */
        public val Kubeconfig: YamlLimits = YamlLimits(
            maxInputChars = 1024 * 1024,
            maxDepth = 64,
            maxNodes = 200_000,
            maxAliasExpandedNodes = 10_000,
            maxDocuments = 100,
            maxKeyChars = 4_096,
        )

        /** Small files of a known shape, such as an app's own settings: 256 KiB, depth 64. */
        public val Small: YamlLimits = YamlLimits(
            maxInputChars = 256 * 1024,
            maxDepth = 64,
            maxNodes = 100_000,
            maxAliasExpandedNodes = 10_000,
            maxDocuments = 100,
            maxKeyChars = 4_096,
        )
    }
}
