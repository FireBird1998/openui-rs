package dev.openui.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The form rules' cases on ART (`ValidationChecks`, shared with the JVM's
 * FormValidationTest): ART's regular expressions are ICU's and its
 * `Double.toString` isn't the shortest text, so the port is held to
 * upstream's answers here too.
 */
@RunWith(AndroidJUnit4::class)
class ValidationDeviceTest {
    @Test
    fun patternsNumbersUrlsAndRulesAreJavaScriptsOnArt() {
        val wrong = ValidationChecks.mismatches()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun aValueNested100000DeepIsReadWithoutRecursionOnArt() {
        val wrong = ValidationChecks.deepValues()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }
}
