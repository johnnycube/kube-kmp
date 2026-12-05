package io.github.johnnycube.kubekmp.core

/**
 * A credential value: bearer token, refresh token, password, client secret, PKCE verifier.
 *
 * Exists so that a secret never reaches a log line, an exception message or a crash report by accident.
 * Data classes print every property in `toString`, and a single `println(result)` would otherwise leak a
 * refresh token. Reading the value is an explicit call to [reveal], which is easy to find in review.
 *
 * Equality compares the values in constant time, so tests and state comparisons work without leaking
 * timing information.
 */
public class Secret(private val value: String) {
    /** The plain value. Call it only where the value leaves the process: a header, a request body, the vault. */
    public fun reveal(): String = value

    /** True when the value is empty. Lets callers validate without revealing. */
    public val isEmpty: Boolean get() = value.isEmpty()

    override fun toString(): String = "Secret(***)"

    override fun equals(other: Any?): Boolean {
        if (other !is Secret) return false
        val a = value
        val b = other.value
        var diff = a.length xor b.length
        for (i in 0 until maxOf(a.length, b.length)) {
            val ca = if (i < a.length) a[i].code else 0
            val cb = if (i < b.length) b[i].code else 0
            diff = diff or (ca xor cb)
        }
        return diff == 0
    }

    override fun hashCode(): Int = 0
}
