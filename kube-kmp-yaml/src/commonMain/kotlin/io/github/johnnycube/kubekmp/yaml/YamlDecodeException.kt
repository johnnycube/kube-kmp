package io.github.johnnycube.kubekmp.yaml

/**
 * YAML could not be decoded.
 *
 * Never carries input text and never has a cause: no snippet of the offending line, no scalar value, no key, no
 * tag. The parser library's own exceptions embed a snippet of the line, and the input is often a kubeconfig with
 * tokens and keys, while exception messages end up in logs and crash reports. [reason] is a fixed description such as
 * "mapping values are not allowed here"; [line] and [column] say where.
 */
public class YamlDecodeException(
    /** The class of problem, for handling in code. */
    public val kind: Kind,
    /** 1-based line of the problem, or 0 when there is no position (for example the input size limit). */
    public val line: Int,
    /** 1-based column of the problem, or 0 when there is no position. */
    public val column: Int,
    /** What is wrong, in words. Never contains input text. */
    public val reason: String,
) : Exception(if (line > 0) "YAML error at line $line, column $column: $reason" else "YAML error: $reason") {
    /** The class of a [YamlDecodeException]. */
    public enum class Kind {
        /** Not well-formed YAML, or an alias to an anchor that is not defined (yet) in this document. */
        SYNTAX,

        /** A [YamlLimits] bound was exceeded. */
        LIMIT,

        /** A mapping has the same key twice. */
        DUPLICATE_KEY,

        /** Well-formed YAML this library does not accept: a custom tag, a non-scalar key, several documents. */
        UNSUPPORTED,

        /** A value contradicts its tag (`!!int abc`), a merge key has no mapping, or a number cannot be JSON (`.inf`). */
        INVALID_VALUE,
    }
}
