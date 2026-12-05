package io.github.johnnycube.kubekmp.yaml

/** Inputs that crash, hang or leak through naive YAML readers. */
internal object HostileInputs {
    /** Nine levels of nine aliases: 9^9 strings once expanded. */
    val BILLION_LAUGHS = """
        a: &a ["lol","lol","lol","lol","lol","lol","lol","lol","lol"]
        b: &b [*a,*a,*a,*a,*a,*a,*a,*a,*a]
        c: &c [*b,*b,*b,*b,*b,*b,*b,*b,*b]
        d: &d [*c,*c,*c,*c,*c,*c,*c,*c,*c]
        e: &e [*d,*d,*d,*d,*d,*d,*d,*d,*d]
        f: &f [*e,*e,*e,*e,*e,*e,*e,*e,*e]
        g: &g [*f,*f,*f,*f,*f,*f,*f,*f,*f]
        h: &h [*g,*g,*g,*g,*g,*g,*g,*g,*g]
        i: &i [*h,*h,*h,*h,*h,*h,*h,*h,*h]
    """.trimIndent()

    /** A sequence that contains itself. A recursive composer overflows its stack. */
    const val SELF_ALIAS = "a: &x [*x]\n"

    fun deepFlowSequence(depth: Int = 10_000): String = "[".repeat(depth) + "]".repeat(depth)

    fun deepFlowMapping(depth: Int = 10_000): String = "{a: ".repeat(depth) + "1" + "}".repeat(depth)

    fun deepBlockSequence(depth: Int = 10_000): String = "- ".repeat(depth) + "x\n"

    /** The second `server` would silently win in kubectl. */
    val DUPLICATE_SERVER = """
        apiVersion: v1
        kind: Config
        clusters:
        - name: prod
          cluster:
            server: https://prod.example.com
            server: https://attacker.example.net
    """.trimIndent()

    /** A single document of [chars] characters plus a final line break. */
    fun huge(chars: Int): String = buildString(chars + 128) {
        append("data:\n  key: ")
        val chunk = "v".repeat(1_000)
        while (length < chars) append(chunk, 0, minOf(chunk.length, chars - length))
        append('\n')
    }

    /** PyYAML would run a shell command for this. */
    const val PYTHON_TAG = "a: !!python/object/apply:os.system [\"echo pwned\"]\n"

    /** Marks input text that must never appear in an error. */
    const val SECRET = "SECRETTOKENVALUE"
}
