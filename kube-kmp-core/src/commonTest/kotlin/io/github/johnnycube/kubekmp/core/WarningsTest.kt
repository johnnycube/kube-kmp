package io.github.johnnycube.kubekmp.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The `Warning` header parser and `collectWarnings`. */
class WarningsTest {
    private fun parse(vararg values: String) = KubeWarnings.parse(values.toList())

    private fun texts(vararg values: String) = parse(*values).warnings.map { it.text }

    private fun warning(text: String) = KubeWarning(299, "-", text)

    @Test
    fun readsWhatAKubernetesServerSends() {
        val parsed = parse("""299 - "apps/v1beta1 Deployment is deprecated in v1.9+, unavailable in v1.16+; use apps/v1 Deployment"""")
        assertEquals(
            listOf(warning("apps/v1beta1 Deployment is deprecated in v1.9+, unavailable in v1.16+; use apps/v1 Deployment")),
            parsed.warnings,
        )
        assertFalse(parsed.truncated)
        assertEquals(0, parsed.dropped)
    }

    @Test
    fun decodesTheQuotedStringAndKeepsCommasInside() {
        assertEquals(listOf("""say "hi", then \leave"""), texts("""299 - "say \"hi\", then \\leave""""))
        // A quoted-pair may escape any visible character, tab and space too; the backslash goes.
        assertEquals(listOf("a b\tc"), texts("299 - \"\\a\\ b\\\tc\""))
        assertEquals(listOf("ünïcödé ✓"), texts("""299 - "ünïcödé ✓""""))
        assertEquals(listOf(""), texts("""299 - """""))
    }

    @Test
    fun readsSeveralWarningsPerValueAndSeveralValues() {
        assertEquals(
            listOf("one, still one", "two", "three", "four"),
            texts("""299 - "one, still one", 299 - "two"""", """ ,299 - "three",, 199 kube-apiserver:6443 "four" """),
        )
        val parsed = parse("""299 - "a"""", """110 proxy.example "b"""")
        assertEquals(listOf(110), parsed.warnings.drop(1).map { it.code })
        assertEquals(listOf("-", "proxy.example"), parsed.warnings.map { it.agent })
    }

    @Test
    fun skipsAnOptionalWarnDate() {
        assertEquals(
            listOf("stale", "next"),
            texts("""110 - "stale" "Wed, 21 Oct 2015 07:28:00 GMT", 299 - "next""""),
        )
    }

    @Test
    fun aMalformedWarningIsDroppedWithTheRestOfItsValueAndCounted() {
        val cases = listOf(
            """299 - unquoted""",
            """99 - "two digits"""",
            """2990 - "four digits"""",
            """29a - "letter"""",
            """299  - "two spaces"""",
            """299 "no agent"""",
            """299 - "unterminated""",
            """299 - "ends in a backslash\""",
            "299 - \"a control \u0001 character\"",
            "299 - \"an escaped control \\\u0001\"",
            "299 - \"a delete \u007f\"",
            """299 - "trailing" garbage""",
            """299 a"b "quote in the agent"""",
            "299 - \"line\nbreak\"",
        )
        for (value in cases) {
            val parsed = parse(value)
            assertEquals(emptyList(), parsed.warnings, value)
            assertEquals(1, parsed.dropped, value)
            assertTrue(parsed.truncated, value)
        }
        // The warnings before the malformed one stay; what follows it in the same value goes; the next value is read.
        val mixed = parse("""299 - "kept", 299 - broken, 299 - "lost"""", """299 - "next value"""")
        assertEquals(listOf("kept", "next value"), mixed.warnings.map { it.text })
        assertEquals(1, mixed.dropped)
    }

    @Test
    fun blankValuesAreNothing() {
        val parsed = parse("", "   ", " , ,")
        assertEquals(emptyList(), parsed.warnings)
        assertFalse(parsed.truncated)
        assertSame(ParsedWarnings.NONE, KubeWarnings.parse(emptyList()))
    }

    @Test
    fun aLongTextIsCutAndFlaggedNeverInsideASurrogatePair() {
        val long = "x".repeat(KubeLimits.MAX_WARNING_TEXT_CHARS + 10)
        val parsed = parse("299 - \"$long\"")
        assertEquals("x".repeat(KubeLimits.MAX_WARNING_TEXT_CHARS), parsed.warnings.single().text)
        assertEquals(1, parsed.shortened)
        assertTrue(parsed.truncated)
        // A pair that would straddle the limit goes whole.
        val emoji = "x".repeat(KubeLimits.MAX_WARNING_TEXT_CHARS - 1) + "\uD83D\uDE00" + "tail"
        val cut = parse("299 - \"$emoji\"").warnings.single().text
        assertEquals(KubeLimits.MAX_WARNING_TEXT_CHARS - 1, cut.length)
        assertFalse(cut.last().isHighSurrogate())
        // Exactly at the limit is not cut.
        val exact = parse("299 - \"${"y".repeat(KubeLimits.MAX_WARNING_TEXT_CHARS)}\"")
        assertFalse(exact.truncated)
    }

    @Test
    fun anOverlongValueOrAgentIsDropped() {
        val huge = "299 - \"" + "z".repeat(KubeWarnings.MAX_HEADER_VALUE_CHARS) + "\""
        val parsed = parse(huge, """299 - "small"""")
        assertEquals(listOf("small"), parsed.warnings.map { it.text })
        assertEquals(1, parsed.dropped)
        val agent = "a".repeat(KubeWarnings.MAX_AGENT_CHARS + 1)
        assertEquals(1, parse("""299 $agent "text"""").dropped)
        assertEquals(listOf("text"), texts("""299 ${"a".repeat(KubeWarnings.MAX_AGENT_CHARS)} "text""""))
    }

    @Test
    fun noMoreThanTheLimitPerAnswer() {
        val many = (1..KubeLimits.MAX_WARNINGS + 5).map { """299 - "w$it"""" }
        val inOneValue = KubeWarnings.parse(listOf(many.joinToString(", ")))
        val inValues = KubeWarnings.parse(many)
        for (parsed in listOf(inOneValue, inValues)) {
            assertEquals(KubeLimits.MAX_WARNINGS, parsed.warnings.size)
            assertEquals("w1", parsed.warnings.first().text)
            assertTrue(parsed.truncated)
        }
    }

    @Test
    fun randomInputNeverThrowsAndStaysWithinTheLimits() {
        val random = Random(42)
        val alphabet = "29 -\"\\,\t\u0001aZ\u00e9\uD83D\uDE00"
        repeat(20_000) {
            val values = List(random.nextInt(0, 4)) {
                CharArray(random.nextInt(0, 80)) { alphabet[random.nextInt(alphabet.length)] }.concatToString()
            }
            val parsed = KubeWarnings.parse(values)
            assertTrue(parsed.warnings.size <= KubeLimits.MAX_WARNINGS)
            assertTrue(parsed.warnings.all { it.code in 0..999 && it.text.length <= KubeLimits.MAX_WARNING_TEXT_CHARS })
            assertTrue(parsed.warnings.all { w -> w.text.none { it.code < 0x20 && it != '\t' } })
        }
        // Mutations of a valid value: one character changed, dropped or doubled.
        val valid = """299 - "a \"quoted\", text", 299 kube "b""""
        for (i in valid.indices) {
            for (mutation in listOf(
                valid.removeRange(i, i + 1),
                valid.substring(0, i) + valid[i] + valid.substring(i),
                valid.replaceRange(
                    i,
                    i + 1,
                    "\"",
                ),
            )) {
                val parsed = KubeWarnings.parse(listOf(mutation))
                assertTrue(parsed.warnings.size <= 2)
            }
        }
    }

    @Test
    fun anyTextSurvivesTheServersQuoting() {
        val random = Random(7)
        repeat(2_000) {
            val text = CharArray(random.nextInt(0, 60)) { visibleOrSpace(random) }.concatToString()
            val header = "299 - \"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            assertEquals(listOf(warning(text)), parse(header).warnings, header)
        }
    }

    private fun visibleOrSpace(random: Random): Char = when (random.nextInt(4)) {
        0 -> '"'
        1 -> '\\'
        2 -> ','
        else -> random.nextInt(0x20, 0x7f).toChar()
    }

    @Test
    fun theTextIsNeverInToString() {
        val secret = "token=abc"
        val warning = warning(secret)
        assertFalse(secret in warning.toString())
        assertEquals("KubeWarning(299, 9 characters)", warning.toString())
        val collected = WarningsCollected("value-$secret", listOf(warning), truncated = false)
        assertFalse(secret in collected.toString())
        val parsed = parse("""299 - "$secret"""")
        assertFalse(secret in parsed.toString())
        assertFailsWith<IllegalArgumentException> { KubeWarning(1000, "-", "x") }
        assertFailsWith<IllegalArgumentException> { KubeWarning(-1, "-", "x") }
    }

    @Test
    fun anApiErrorCarriesItsWarningsButNotInItsMessage() {
        val body = """{"kind":"Status","status":"Failure","code":422,"reason":"Invalid","message":"refused"}"""
        val error = KubeException.Api.fromResponse(422, body, null, listOf(warning("webhook says hidden-text")))
        assertEquals(listOf(warning("webhook says hidden-text")), error.warnings)
        assertFalse("hidden-text" in error.message.orEmpty())
        assertFalse("hidden-text" in error.toString())
        assertEquals(emptyList(), KubeException.Api.fromResponse(422, body).warnings)
        assertEquals(emptyList(), KubeException.Api(KubeStatus(code = 500)).warnings)
        val many = KubeException.Api(KubeStatus(code = 500), null, List(KubeLimits.MAX_WARNINGS + 1) { warning("w$it") })
        assertEquals(KubeLimits.MAX_WARNINGS, many.warnings.size)
    }

    @Test
    fun collectsWhatIsDeliveredInTheBlocksContext() = runTest {
        val outside = parse("""299 - "outside"""")
        KubeWarnings.deliver(currentCoroutineContext(), outside)
        val result = collectWarnings {
            KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "one"""", """299 - "two""""))
            KubeWarnings.deliver(currentCoroutineContext(), ParsedWarnings.NONE)
            KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "three""""))
            "done"
        }
        assertEquals("done", result.value)
        assertEquals(listOf("one", "two", "three"), result.warnings.map { it.text })
        assertFalse(result.truncated)
        // Nothing is collected outside the block.
        assertEquals(emptyList(), collectWarnings { }.warnings)
    }

    @Test
    fun aDroppedValueMarksTheCollectionTruncated() = runTest {
        val result = collectWarnings { KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - broken""")) }
        assertEquals(emptyList(), result.warnings)
        assertTrue(result.truncated)
    }

    @Test
    fun theInnermostCollectorGetsThem() = runTest {
        val outer = collectWarnings {
            KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "outer before""""))
            val inner = collectWarnings { KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "inner"""")) }
            assertEquals(listOf("inner"), inner.warnings.map { it.text })
            KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "outer after""""))
        }
        assertEquals(listOf("outer before", "outer after"), outer.warnings.map { it.text })
    }

    @Test
    fun childCoroutinesReportAndTheLimitHoldsAcrossAnswers() = runTest {
        val result = withContext(Dispatchers.Default) {
            collectWarnings {
                coroutineScope {
                    List(200) { i ->
                        async { KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "w$i"""")) }
                    }.awaitAll()
                }
            }
        }
        assertEquals(KubeLimits.MAX_WARNINGS, result.warnings.size)
        assertEquals(KubeLimits.MAX_WARNINGS, result.warnings.toSet().size)
        assertTrue(result.truncated)
        val fewer = withContext(Dispatchers.Default) {
            collectWarnings {
                coroutineScope { repeat(50) { i -> launch { KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "w$i"""")) } } }
            }
        }
        assertEquals((0 until 50).map { "w$it" }.toSet(), fewer.warnings.map { it.text }.toSet())
        assertFalse(fewer.truncated)
    }

    @Test
    fun nothingArrivesAfterTheBlockReturned() = runTest {
        var context: kotlin.coroutines.CoroutineContext? = null
        val result = collectWarnings { context = currentCoroutineContext() }
        KubeWarnings.deliver(context!!, parse("""299 - "late""""))
        assertEquals(emptyList(), result.warnings)
    }

    @Test
    fun theBlocksFailurePropagates() = runTest {
        val thrown = assertFailsWith<IllegalStateException> {
            collectWarnings<Unit> {
                KubeWarnings.deliver(currentCoroutineContext(), parse("""299 - "lost""""))
                throw IllegalStateException("boom")
            }
        }
        // The same failure; in debug mode kotlinx.coroutines may hand over a copy with the stack trace of this frame.
        assertEquals("boom", thrown.message)
    }
}
