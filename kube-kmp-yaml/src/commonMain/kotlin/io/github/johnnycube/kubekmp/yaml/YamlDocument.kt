package io.github.johnnycube.kubekmp.yaml

import kotlinx.serialization.json.JsonElement

/** A 1-based position in YAML text. */
public class YamlPosition(public val line: Int, public val column: Int) {
    override fun equals(other: Any?): Boolean = other is YamlPosition && other.line == line && other.column == column

    override fun hashCode(): Int {
        var result = line.hashCode()
        result = 31 * result + column.hashCode()
        return result
    }

    override fun toString(): String = "YamlPosition(line=$line, column=$column)"
}

/**
 * One decoded document plus the position of every value in the text.
 *
 * Exists so that a validator working on the JSON tree (for example the descriptor schema check) can still report
 * "line 12: unknown column type" to the author of the YAML.
 */
public class YamlDocument(
    /** The document as JSON. An empty document is `JsonNull`. */
    public val element: JsonElement,
    /**
     * Start position of every value, keyed by RFC 6901 JSON pointer: `""` is the root, `/spec/columns/0/path` a
     * nested value. Values that came from a merge key (`<<`) have no entry of their own.
     */
    public val positions: Map<String, YamlPosition>,
) {
    override fun toString(): String = "YamlDocument(${positions.size} positions)"
}
