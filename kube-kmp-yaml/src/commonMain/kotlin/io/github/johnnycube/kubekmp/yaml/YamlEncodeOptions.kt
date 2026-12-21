package io.github.johnnycube.kubekmp.yaml

/** How [KubeYaml.encode] writes YAML. */
public class YamlEncodeOptions(
    /**
     * Sort mapping keys by code point, as kubectl does because it round-trips through a Go map. The default keeps
     * the order of the tree, which for an object from the API server is `apiVersion`, `kind`, `metadata`, `spec`,
     * `status` and reads better. With `true`, output matches `kubectl get -o yaml` byte for byte except for line
     * folding and the deliberate escapes described on [KubeYaml.encode].
     */
    public val sortKeys: Boolean = false,
    /**
     * Deepest nesting of mappings and sequences that is written; deeper trees are rejected with an
     * [IllegalArgumentException] instead of risking a stack overflow. Defaults to the manifest decode limit.
     */
    public val maxDepth: Int = YamlLimits.Manifests.maxDepth,
) {
    init {
        require(maxDepth > 0) { "maxDepth must be positive" }
    }

    override fun equals(other: Any?): Boolean = other is YamlEncodeOptions && other.sortKeys == sortKeys && other.maxDepth == maxDepth

    override fun hashCode(): Int {
        var result = sortKeys.hashCode()
        result = 31 * result + maxDepth.hashCode()
        return result
    }

    override fun toString(): String = "YamlEncodeOptions(sortKeys=$sortKeys, maxDepth=$maxDepth)"
}
