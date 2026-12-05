package io.github.johnnycube.kubekmp.yaml

import kotlin.math.abs

/** Formats finite doubles like Go's `encoding/json`: shortest digits, fixed notation from 1e-6 to below 1e21. */
internal object GoFloat {
    private const val SMALLEST_FIXED = 1e-6
    private const val LARGEST_FIXED = 1e21

    fun format(value: Double): String {
        require(value.isFinite()) { "JSON has no non-finite numbers" }
        // kubectl prints negative zero as 0.
        if (value == 0.0) return "0"
        // Kotlin's toString gives round-tripping digits, but not always the fewest (4.9E-324); see shortest().
        val text = value.toString()
        val sign = if (text.startsWith('-')) "-" else ""
        val unsigned = text.removePrefix("-")
        val mantissa = unsigned.substringBefore('E')
        val exponent = unsigned.substringAfter('E', "0").toInt()
        val integerPart = mantissa.substringBefore('.')
        val allDigits = integerPart + mantissa.substringAfter('.', "")
        val significant = allDigits.trimStart('0')
        // value = 0.<digits> x 10^point
        val (digits, point) = shortest(
            significant.trimEnd('0'),
            integerPart.length + exponent - (allDigits.length - significant.length),
            abs(value),
        )
        val magnitude = abs(value)
        if (magnitude < SMALLEST_FIXED || magnitude >= LARGEST_FIXED) {
            val decimalExponent = point - 1
            val mantissaText = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            val exponentText = when {
                decimalExponent < 0 && decimalExponent > -10 -> "-" + (-decimalExponent)
                decimalExponent < 0 -> "-" + (-decimalExponent).toString().padStart(2, '0')
                else -> "+" + decimalExponent.toString().padStart(2, '0')
            }
            return sign + mantissaText + "e" + exponentText
        }
        return sign + when {
            point <= 0 -> "0." + "0".repeat(-point) + digits
            point >= digits.length -> digits + "0".repeat(point - digits.length)
            else -> digits.substring(0, point) + "." + digits.substring(point)
        }
    }

    /** The fewest digits, rounded half up, that still read back as [magnitude]: Go's shortest representation. */
    private fun shortest(digits: String, point: Int, magnitude: Double): Pair<String, Int> {
        for (count in 1 until digits.length) {
            var rounded = digits.substring(0, count)
            var roundedPoint = point
            if (digits[count] >= '5') {
                val increased = (rounded.toLong() + 1).toString()
                if (increased.length > rounded.length) roundedPoint++
                rounded = increased
            }
            rounded = rounded.trimEnd('0').ifEmpty { "0" }
            if ("0.${rounded}e$roundedPoint".toDouble() == magnitude) return rounded to roundedPoint
        }
        return digits to point
    }
}
