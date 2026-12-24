package io.github.johnnycube.kubekmp.yaml

import io.github.johnnycube.kubekmp.yaml.YamlDecodeException.Kind
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class HostileInputTest {
    private fun fails(kind: Kind, text: String, limits: YamlLimits = YamlLimits.Manifests): YamlDecodeException {
        val error = assertFailsWith<YamlDecodeException> { KubeYaml.decodeAll(text, limits) }
        assertEquals(kind, error.kind, error.message)
        assertNull(error.cause, "a cause would carry the library's message with a snippet of the input")
        return error
    }

    @Test
    fun rejectsBillionLaughsEarly() {
        val error = fails(Kind.LIMIT, HostileInputs.BILLION_LAUGHS)
        assertTrue(error.line in 4..7, "fails while the aliases grow, at line ${error.line}")
        fails(Kind.LIMIT, HostileInputs.BILLION_LAUGHS, YamlLimits.Kubeconfig)
    }

    @Test
    fun rejectsSelfReferencingAliases() {
        val error = fails(Kind.SYNTAX, HostileInputs.SELF_ALIAS)
        assertEquals("alias to an undefined anchor", error.reason)
        assertEquals(1, error.line)
        assertEquals(8, error.column)
        fails(Kind.SYNTAX, "a: &x {b: *x}\n")
    }

    @Test
    fun anchorsNeverCrossDocuments() {
        fails(Kind.SYNTAX, "a: &x 1\n---\nb: *x\n")
    }

    @Test
    fun rejectsDeepNestingWithoutUsingTheStack() {
        for (text in listOf(HostileInputs.deepFlowSequence(), HostileInputs.deepFlowMapping(), HostileInputs.deepBlockSequence())) {
            val error = fails(Kind.LIMIT, text)
            assertEquals(1, error.line)
        }
        assertEquals(257, fails(Kind.LIMIT, HostileInputs.deepFlowSequence()).column)
        // The configured limit is the real bound, not the stack.
        KubeYaml.decodeAll(HostileInputs.deepFlowSequence(256))
        fails(Kind.LIMIT, HostileInputs.deepFlowSequence(257))
        KubeYaml.decode(HostileInputs.deepFlowSequence(64))
        fails(Kind.LIMIT, HostileInputs.deepFlowSequence(65), YamlLimits.Kubeconfig)
    }

    @Test
    fun rejectsDuplicateKeysWithTheirPositionButNotTheirName() {
        val error = fails(Kind.DUPLICATE_KEY, HostileInputs.DUPLICATE_SERVER)
        assertEquals(7, error.line)
        assertEquals(5, error.column)
        assertEquals("YAML error at line 7, column 5: duplicate mapping key", error.message)
        fails(Kind.DUPLICATE_KEY, "{a: 1, a: 2}\n")
        fails(Kind.DUPLICATE_KEY, "a: 1\n\"a\": 2\n")
    }

    @Test
    fun rejectsNonScalarKeys() {
        fails(Kind.UNSUPPORTED, "? [a, b]\n: c\n")
        fails(Kind.UNSUPPORTED, "? {a: 1}\n: c\n")
        fails(Kind.UNSUPPORTED, "base: &k [1]\n*k : v\n")
    }

    @Test
    fun rejectsInputOverTheLimitBeforeParsing() {
        val fiftyMegabytes = HostileInputs.huge(50 * 1024 * 1024)
        val start = TimeSource.Monotonic.markNow()
        val error = fails(Kind.LIMIT, fiftyMegabytes)
        assertTrue(start.elapsedNow().inWholeMilliseconds < 1_000, "the parser never ran")
        assertEquals(0, error.line)
        assertEquals("input exceeds 8388608 characters", error.reason)
        fails(Kind.LIMIT, HostileInputs.huge(YamlLimits.Kubeconfig.maxInputChars + 1), YamlLimits.Kubeconfig)
        KubeYaml.decode(HostileInputs.huge(YamlLimits.Kubeconfig.maxInputChars - 200), YamlLimits.Kubeconfig)
    }

    /** `decode` is for one manifest, so without limits it takes what `decodeAll` takes, not what a kubeconfig may have. */
    @Test
    fun everyDecodeTakesAManifestLargerThanAKubeconfigByDefault() {
        val manifest = HostileInputs.huge(2 * YamlLimits.Kubeconfig.maxInputChars)
        val decoded = KubeYaml.decode(manifest)
        assertEquals(listOf(decoded), KubeYaml.decodeAll(manifest))
        assertEquals(decoded, KubeYaml.decodeAllWithPositions(manifest).single().element)
    }

    @Test
    fun limitsDocumentsNodesAndKeys() {
        fails(Kind.LIMIT, "---\n1\n".repeat(101), YamlLimits.Kubeconfig)
        fails(Kind.LIMIT, "[" + "1,".repeat(1_000) + "]\n", YamlLimits.Kubeconfig.changed(maxNodes = 1_000))
        // Plain keys end at 1024 characters in the parser itself; longer keys need the explicit form.
        fails(Kind.LIMIT, "? " + "k".repeat(4_097) + "\n: v\n")
        KubeYaml.decodeAll("? " + "k".repeat(4_096) + "\n: v\n")
    }

    @Test
    fun neverConstructsAnythingFromTags() {
        val error = fails(Kind.UNSUPPORTED, HostileInputs.PYTHON_TAG)
        assertEquals("unsupported tag", error.reason)
        assertFalse("python" in error.toString())
        val tags = listOf("!!set {a, b}\n", "a: !!omap [b: 1]\n", "a: !custom 1\n", "a: !<tag:example.com,2026:x> 1\n", "!!java.io.File x")
        for (text in tags) fails(Kind.UNSUPPORTED, text)
    }

    @Test
    fun errorsCarryPositions() {
        val descriptor = "kind: ResourceDescriptor\nspec:\n  columns:\n  - name: Ready\n   path: .status\n"
        val error = fails(Kind.SYNTAX, descriptor)
        assertEquals(5, error.line)
        assertTrue(error.column > 0)
        assertEquals("expected the end of a block", error.reason)

        val colon = fails(Kind.SYNTAX, "users:\n- name: x\n  user:\n    token: abc: def\n")
        assertEquals(4, colon.line)
        assertEquals(15, colon.column)
        assertEquals("mapping values are not allowed here", colon.reason)

        val control = fails(Kind.SYNTAX, "a: 1\nb: x\u0001\n")
        assertEquals(2, control.line)
        assertEquals(5, control.column)
        assertEquals("special characters are not allowed", control.reason)
    }

    @Test
    fun errorsNeverEchoInput() {
        val secret = HostileInputs.SECRET
        val inputs = listOf(
            "users:\n- name: x\n  user:\n    token: ${secret}abc: def: ghi\n",
            "token: \"abc\\q$secret\"\n",
            "token: \"$secret\n",
            "token: '$secret\n",
            "port: !!int $secret\n",
            "a: !$secret 1\n",
            "a: !!$secret 1\n",
            "%TAG !$secret! tag:example.com,2026:\n--- !$secret!x 1\n",
            "%YAML 1.$secret\n--- 1\n",
            "a: *$secret\n",
            "a: |$secret\n  x\n",
            "[$secret\n",
            "{$secret: 1\n",
            "$secret: 1\n$secret: 2\n",
            "\t$secret: 1\n",
            "a:\n  - $secret\n b: 1\n",
            "a: `$secret`\n",
            "a: @$secret\n",
            "a: b\n$secret\n",
            "token: $secret\u0001\n",
            "key: \"\\u$secret\"\n",
            "? $secret\n? $secret\n",
        )
        for (input in inputs) {
            val error = assertFailsWith<YamlDecodeException>(input) { KubeYaml.decodeAll(input) }
            assertFalse(secret in error.toString(), "echoed: $error for ${input.replace(secret, "<secret>")}")
            assertFalse(secret.lowercase() in error.toString().lowercase())
            assertNull(error.cause)
            assertTrue(error.reason.isNotBlank())
        }
    }

    @Test
    fun aRealKubeconfigStillParsesWithTheKubeconfigLimits() {
        val config = """
            apiVersion: v1
            kind: Config
            clusters:
            - cluster:
                insecure-skip-tls-verify: yes
                server: https://10.0.0.5:6443
              name: lab
        """.trimIndent()
        val cluster = KubeYaml.decode(config).jsonObject["clusters"].toString()
        assertEquals("""[{"cluster":{"insecure-skip-tls-verify":true,"server":"https://10.0.0.5:6443"},"name":"lab"}]""", cluster)
    }
}
