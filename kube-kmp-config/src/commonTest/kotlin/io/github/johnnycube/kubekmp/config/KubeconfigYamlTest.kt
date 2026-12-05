package io.github.johnnycube.kubekmp.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KubeconfigYamlTest {
    private val token = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJzZWNyZXQifQ.c2lnbmF0dXJl"

    private fun rejected(text: String): KubeconfigException {
        val error = assertFailsWith<KubeconfigException> { Kubeconfig.fromYaml(text) }
        assertNull(error.cause)
        assertFalse(token in error.toString(), error.toString())
        return error
    }

    @Test
    fun readsKubectlScalarSemantics() {
        val config = Kubeconfig.fromYaml(
            """
            clusters:
            - name: lab
              cluster: {server: "https://10.0.0.5:6443", insecure-skip-tls-verify: yes}
            contexts:
            - name: lab
              context: {cluster: lab, user: "on", namespace: "0777"}
            users:
            - name: "on"
              user: {token: $token}
            """.trimIndent(),
        )
        assertTrue(config.cluster("lab")!!.insecureSkipTlsVerify)
        assertEquals("on", config.contexts.single().user)
        assertEquals("0777", config.contexts.single().namespace)
        assertEquals(token, config.user("on")!!.token?.reveal())
    }

    @Test
    fun readsJsonKubeconfigsToo() {
        val config = Kubeconfig.fromYaml("""{"clusters": [{"name": "c", "cluster": {"server": "https://h"}}], "current-context": "x"}""")
        assertEquals("https://h", config.cluster("c")?.server)
    }

    @Test
    fun rejectsADuplicateServerWithItsPosition() {
        val error = rejected(
            """
            clusters:
            - name: prod
              cluster:
                server: https://prod.example.com
                server: https://attacker.example.net
            """.trimIndent(),
        )
        assertEquals(KubeconfigProblem.DUPLICATE_KEY, error.problem)
        assertEquals("line 5, column 5", error.location)
        assertFalse("attacker" in error.toString())
    }

    @Test
    fun mapsYamlErrorsToProblemsWithoutEchoingInput() {
        val syntax = rejected("users:\n- name: x\n  user:\n    token: $token: x\n")
        assertEquals(KubeconfigProblem.MALFORMED, syntax.problem)
        // The colon right after the token.
        val column = "    token: ".length + token.length + 1
        assertEquals("line 4, column $column", syntax.location)
        assertEquals("mapping values are not allowed here", syntax.detail)
        assertEquals("Kubeconfig rejected: MALFORMED at line 4, column $column: mapping values are not allowed here", syntax.message)

        assertEquals(KubeconfigProblem.UNSUPPORTED_YAML, rejected("users: !!python/object/apply:os.system [x]\n").problem)
        val deep = rejected("clusters: " + "[".repeat(100) + "]".repeat(100) + "\n")
        assertEquals(KubeconfigProblem.TOO_LARGE, deep.problem)
        assertEquals(KubeconfigProblem.TOO_LARGE, rejected("a: " + "x".repeat(1024 * 1024) + "\n").problem)
        assertNull(rejected("a: " + "x".repeat(1024 * 1024) + "\n").location)
    }

    @Test
    fun fromYamlWantsExactlyOneObject() {
        val several = rejected("clusters: []\n---\nusers: []\n")
        assertEquals(KubeconfigProblem.MULTIPLE_DOCUMENTS, several.problem)
        assertEquals("found 2 documents", several.detail)
        assertEquals(KubeconfigProblem.NOT_AN_OBJECT, rejected("").problem)
        assertEquals(KubeconfigProblem.NOT_AN_OBJECT, rejected("- a\n- b\n").problem)
        assertEquals(emptyList(), Kubeconfig.fromYaml("---\nclusters: []\n---\n").clusters)
    }

    @Test
    fun fromYamlAllNamesTheDocumentOfAnError() {
        assertEquals(emptyList(), Kubeconfig.fromYamlAll("---\n---\n"))
        val duplicate = assertFailsWith<KubeconfigException> {
            Kubeconfig.fromYamlAll("users: []\n---\nusers: [{name: a}, {name: a}]\n")
        }
        assertEquals(KubeconfigProblem.DUPLICATE_NAME, duplicate.problem)
        assertEquals("document 2, users[1]", duplicate.location)
        val scalar = assertFailsWith<KubeconfigException> { Kubeconfig.fromYamlAll("users: []\n---\njust text\n") }
        assertEquals(KubeconfigProblem.NOT_AN_OBJECT, scalar.problem)
        assertEquals("document 2", scalar.location)
        val syntax = assertFailsWith<KubeconfigException> { Kubeconfig.fromYamlAll("users: []\n---\na: b: c\n") }
        assertEquals("line 3, column 5", syntax.location)
    }
}
