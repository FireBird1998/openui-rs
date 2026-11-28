package dev.openui.compose

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The corpus functions' JavaScript conversions, against what JavaScript
 * gives (node 22): a helper that disagreed with upstream could hide a real
 * difference in the record.
 */
class CorpusFunctionsTest {
    @Test
    fun numberIsJavaScriptsNumber() {
        for ((text, want) in listOf(
            "\u001C5" to Double.NaN, // U+001C isn't JavaScript white space
            "﻿5" to 5.0, // the BOM is
            "  12　 " to 12.0,
            "0x１" to Double.NaN, // a fullwidth digit
            "0x٣" to Double.NaN, // an Arabic-Indic digit
            "٣" to Double.NaN,
            "0x1F" to 31.0, "0o17" to 15.0, "0b101" to 5.0, "-0x1" to Double.NaN,
            "" to 0.0, "  " to 0.0, "1e3" to 1000.0, ".5" to 0.5, "5." to 5.0, "+Infinity" to Double.POSITIVE_INFINITY,
            "infinity" to Double.NaN, "1_000" to Double.NaN,
        )) {
            assertEquals(text.map { it.code.toString(16) }.toString(), want, jsNumber(JsonPrimitive(text)), 0.0)
        }
    }

    /** Number text comes from the core's writer, as the library's own does (#261). */
    @Test
    fun stringOfANumberIsJavaScriptsNumberToString() {
        for ((n, want) in listOf(
            5e-324 to "5e-324", 1.7976931348623157e308 to "1.7976931348623157e+308", 1e21 to "1e+21",
            1e20 to "100000000000000000000", 123.456 to "123.456", 1e-7 to "1e-7", 0.000001 to "0.000001",
            -0.0 to "0", 0.1 + 0.2 to "0.30000000000000004", -1.5 to "-1.5", 2.5e-8 to "2.5e-8", 100.0 to "100",
            2e23 to "2e+23", 4.9406564584124654e-324 to "5e-324", -1e-7 to "-1e-7", Double.NaN to "NaN",
            Double.NEGATIVE_INFINITY to "-Infinity",
        )) {
            assertEquals(want, jsNumberText(n))
        }
    }
}
