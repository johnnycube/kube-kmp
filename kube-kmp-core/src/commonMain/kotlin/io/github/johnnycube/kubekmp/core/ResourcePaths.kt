package io.github.johnnycube.kubekmp.core

/** Options of list and watch calls. Null and false values are left out of the query. */
public data class ListOptions(
    val labelSelector: String? = null,
    val fieldSelector: String? = null,
    val limit: Int? = null,
    val continueToken: String? = null,
    val resourceVersion: String? = null,
    val watch: Boolean = false,
    val allowWatchBookmarks: Boolean = false,
    val timeoutSeconds: Int? = null,
) {
    public fun toQuery(): List<Pair<String, String>> = buildList {
        labelSelector?.let { add("labelSelector" to it) }
        fieldSelector?.let { add("fieldSelector" to it) }
        limit?.let { add("limit" to it.toString()) }
        continueToken?.let { add("continue" to it) }
        resourceVersion?.let { add("resourceVersion" to it) }
        if (watch) add("watch" to "true")
        if (allowWatchBookmarks) add("allowWatchBookmarks" to "true")
        timeoutSeconds?.let { add("timeoutSeconds" to it.toString()) }
    }
}

/** Builds request paths. Pure string work, so every engine and every test shares it. */
public object ResourcePaths {
    /** `/api/v1` for the core group, `/apis/<group>/<version>` for all others. */
    public fun groupVersionRoot(groupVersion: GroupVersion): String =
        if (groupVersion.isCore) "/api/${encodeSegment(groupVersion.version)}"
        else "/apis/${encodeSegment(groupVersion.group)}/${encodeSegment(groupVersion.version)}"

    /** Path of a collection. A null [namespace] means cluster scope or all namespaces. */
    public fun collection(resource: GroupVersionResource, namespace: String? = null): String = buildString {
        append(groupVersionRoot(resource.groupVersion))
        if (!namespace.isNullOrEmpty()) append("/namespaces/").append(encodeSegment(namespace))
        append('/').append(encodeSegment(resource.resource))
    }

    /** Path of one object, optionally of one of its subresources such as `scale` or `log`. */
    public fun item(
        resource: GroupVersionResource,
        namespace: String?,
        name: String,
        subresource: String? = null,
    ): String = buildString {
        require(name.isNotEmpty()) { "name must not be empty" }
        append(collection(resource, namespace))
        append('/').append(encodeSegment(name))
        if (!subresource.isNullOrEmpty()) append('/').append(encodeSegment(subresource))
    }

    /** Appends an encoded query string. Returns [path] unchanged when [query] is empty. */
    public fun withQuery(path: String, query: List<Pair<String, String>>): String {
        if (query.isEmpty()) return path
        return query.joinToString(separator = "&", prefix = "$path?") { (key, value) ->
            "${encodeComponent(key)}=${encodeComponent(value)}"
        }
    }

    internal fun encodeSegment(value: String): String = percentEncode(value, SEGMENT_SAFE)

    internal fun encodeComponent(value: String): String = percentEncode(value, COMPONENT_SAFE)

    private const val UNRESERVED = "-._~"
    private const val SEGMENT_SAFE = "$UNRESERVED:@!$'()*,;="
    private const val COMPONENT_SAFE = UNRESERVED
    private const val HEX = "0123456789ABCDEF"

    private fun percentEncode(value: String, safe: String): String {
        val bytes = value.encodeToByteArray()
        val result = StringBuilder(bytes.size)
        for (byte in bytes) {
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            val isPlain = code < 0x80 && (char.isLetterOrDigit() || char in safe)
            if (isPlain) {
                result.append(char)
            } else {
                result.append('%').append(HEX[code shr 4]).append(HEX[code and 0x0F])
            }
        }
        return result.toString()
    }
}
