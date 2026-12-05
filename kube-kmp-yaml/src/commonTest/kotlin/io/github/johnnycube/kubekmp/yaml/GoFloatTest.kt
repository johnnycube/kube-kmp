package io.github.johnnycube.kubekmp.yaml

import kotlin.test.Test
import kotlin.test.assertEquals

class GoFloatTest {
    @Test
    fun formatsLikeKubectl() {
        // Expected values from `kubectl patch --local -o json` (v1.37.3) on a YAML list of these floats.
        val cases = mapOf(
            0.0 to "0",
            -0.0 to "0",
            1.0 to "1",
            1000.0 to "1000",
            1.5 to "1.5",
            -7.25 to "-7.25",
            0.5 to "0.5",
            0.1 to "0.1",
            1.2 to "1.2",
            123456.789 to "123456.789",
            0.000001 to "0.000001",
            0.0000001 to "1e-7",
            1.5e-10 to "1.5e-10",
            1e20 to "100000000000000000000",
            1e21 to "1e+21",
            1.2345e300 to "1.2345e+300",
            12345678901234567890.0 to "12345678901234567000",
            Double.MAX_VALUE to "1.7976931348623157e+308",
            Double.MIN_VALUE to "5e-324",
        )
        for ((value, expected) in cases) assertEquals(expected, GoFloat.format(value), value.toString())
    }
}
