package io.github.johnnycube.kubekmp.yaml

/** How [KubeYaml.encode] writes YAML. */
public data class YamlEncodeOptions(
    /**
     * Sort mapping keys by code point, as kubectl does because it round-trips through a Go map. The default keeps
     * the order of the tree, which for an object from the API server is `apiVersion`, `kind`, `metadata`, `spec`,
     * `status` and reads better. With `true`, output matches `kubectl get -o yaml` byte for byte except for line
     * folding and the deliberate escapes described on [KubeYaml.encode].
     */
    val sortKeys: Boolean = false,
    /**
     * Deepest nesting of mappings and sequences that is written; deeper trees are rejected with an
     * [IllegalArgumentException] instead of risking a stack overflow. Defaults to the manifest decode limit.
     */
    val maxDepth: Int = YamlLimits.Manifests.maxDepth,
) {
    init {
        require(maxDepth > 0) { "maxDepth must be positive" }
    }
}
