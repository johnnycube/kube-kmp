package io.github.johnnycube.kubekmp.config

/** Makes text from an imported file safe to show on the import review screen. */
internal object DisplayText {
    private const val MAX_LENGTH = 256
    private val SECRET_FLAG = Regex("token|secret|password|passwd|key|credential", RegexOption.IGNORE_CASE)
    private const val JWT_START = "eyJ"
    private const val JWT_MIN_HEADER = 11
    const val REDACTED = "***"

    /**
     * Control, bidi and zero-width characters become U+FFFD and the length is capped. A visible marker is better
     * than silent removal: a bidi override can make `--a=1 --b=2` read as something else.
     */
    fun sanitize(value: String): String {
        val result = StringBuilder(minOf(value.length, MAX_LENGTH))
        for (char in value) {
            if (result.length >= MAX_LENGTH) {
                result.append('…')
                break
            }
            val code = char.code
            val unsafe = code < 0x20 || code in 0x7F..0x9F || code == 0x061C || code in 0x200B..0x200F ||
                code in 0x2028..0x202E || code in 0x2066..0x2069 || code == 0xFEFF
            result.append(if (unsafe) '�' else char)
        }
        return result.toString()
    }

    /**
     * `eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+` anywhere in [text]. Written out, because the expression starts over at every
     * `eyJ` of a run and reads it to its end again: one argument of a megabyte took hours.
     */
    private fun containsJwtLike(text: String): Boolean {
        fun base64Url(char: Char) = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '_' || char == '-'
        var runStart = 0
        for (index in text.indices) {
            if (base64Url(text[index])) continue
            if (text[index] == '.' && index + 1 < text.length && base64Url(text[index + 1])) {
                // The first start of the run has the longest header; if that is too short, so are the others.
                val start = text.substring(runStart, index).indexOf(JWT_START)
                if (start >= 0 && index - runStart - start >= JWT_MIN_HEADER) return true
            }
            runStart = index + 1
        }
        return false
    }

    /** True when a flag name suggests its value is a secret. */
    fun isSecretFlag(name: String): Boolean = SECRET_FLAG.containsMatchIn(name)

    /**
     * Arguments for display: values of secret-looking flags and anything shaped like a JWT are replaced by
     * [REDACTED], in both `--flag=value` and `--flag value` form; everything is sanitized.
     */
    fun redactArgs(args: List<String>): List<String> {
        val result = ArrayList<String>(args.size)
        var redactNext = false
        for (arg in args) {
            val shown = when {
                redactNext && !arg.startsWith("-") -> REDACTED
                arg.startsWith("-") && '=' in arg && isSecretFlag(arg.substringBefore('=')) -> arg.substringBefore('=') + "=" + REDACTED
                containsJwtLike(arg) -> REDACTED
                else -> arg
            }
            redactNext = arg.startsWith("-") && '=' !in arg && isSecretFlag(arg)
            result += sanitize(shown)
        }
        return result
    }
}

/**
 * Reads exec plugin arguments the way spf13/pflag does, which kubelogin, aws-iam-authenticator and the Azure
 * kubelogin use: `--name=value` or `--name value` for value flags, the last occurrence wins, parsing stops at
 * `--`, and a single dash introduces a shorthand letter, never a long name (`-cluster-id` is not `--cluster-id`).
 *
 * [valueFlags] are the long names known to take a value; any other flag without `=` is treated as a boolean, so
 * it does not swallow the next argument. [shorthands] maps shorthand letters to long names.
 */
internal class PflagArgs(args: List<String>, valueFlags: Set<String>, shorthands: Map<Char, String> = emptyMap()) {
    private val values = LinkedHashMap<String, MutableList<String>>()
    private val present = HashSet<String>()

    /** Arguments that are not flags, in order. Subcommands such as `eks get-token` show up here. */
    val positionals: List<String>

    init {
        val positional = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "--" -> {
                    // Everything after `--` is positional and never a flag.
                    positional += args.subList(index + 1, args.size)
                    break
                }
                arg.startsWith("--") && arg.length > 2 -> {
                    val body = arg.substring(2)
                    val equals = body.indexOf('=')
                    if (equals >= 0) {
                        record(body.substring(0, equals), body.substring(equals + 1))
                    } else if (body in valueFlags && index + 1 < args.size) {
                        record(body, args[index + 1])
                        index++
                    } else {
                        present += body
                    }
                }
                arg.startsWith("-") && arg.length > 1 -> {
                    val long = shorthands[arg[1]]
                    val rest = arg.substring(2).removePrefix("=")
                    when {
                        long == null -> Unit
                        rest.isNotEmpty() -> record(long, rest)
                        long in valueFlags && index + 1 < args.size -> {
                            record(long, args[index + 1])
                            index++
                        }
                        else -> present += long
                    }
                }
                else -> positional += arg
            }
            index++
        }
        positionals = positional
    }

    private fun record(name: String, value: String) {
        present += name
        values.getOrPut(name) { mutableListOf() } += value
    }

    fun has(name: String): Boolean = name in present

    /** The last value given for [name], pflag's rule for scalar flags. */
    fun value(name: String): String? = values[name]?.lastOrNull()

    /** Every value given for [name], in order, for repeatable flags. */
    fun values(name: String): List<String> = values[name].orEmpty()
}
