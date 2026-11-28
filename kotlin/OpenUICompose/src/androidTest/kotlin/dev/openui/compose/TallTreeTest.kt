package dev.openui.compose

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A tree whose parts are each short enough for one Compose layout but add up
 * past the 16,777,215 pixels one layout may be, in an unbounded height (a
 * scrolling column, a lazy list's item), is drawn rather than stopping the
 * app ("Size(...) is out of range"), with nothing cut: a container whose
 * items add up too tall scrolls itself (FlexBox), as one long text does.
 * Checked through the semantics tree: every text is there whole, and the
 * container offers TalkBack's scroll through all of it.
 */
@RunWith(AndroidJUnit4::class)
class TallTreeTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    /** The test's own text size and line height, so a text's height is known. */
    private val typography = Typography(bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 30.sp))

    /**
     * How many lines make a text about [share] of the tallest layout, at this
     * device's density and font scale, in [typography]'s body line height.
     */
    private fun linesFor(share: Double): Int {
        val metrics = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val linePx = 30 * metrics.displayMetrics.density * metrics.configuration.fontScale
        return (largestLayout * share / linePx).toInt()
    }

    /** A TextContent statement of [lines] lines, each break written `\n`, ending in [last]. */
    private fun tall(name: String, lines: Int, last: String) = "$name = TextContent(\"$name" + "\\n".repeat(lines) + "$last\")"

    private fun drawn(name: String, lines: Int, last: String) = name + "\n".repeat(lines) + last

    private fun show(program: String, lazy: Boolean = false): LiveProgram {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(program) }
        assertFalse("inside the core's size limit", live.sizeLimited)
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                if (lazy) {
                    Scaffold { padding -> LazyColumn(Modifier.padding(padding)) { item { ElementView(live) } } }
                } else {
                    Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        return live
    }

    private fun waitForTexts(vararg texts: String) {
        assertTrue(
            "every text is drawn whole",
            compose.framesUntil { texts.all { compose.onAllNodes(hasWholeText(it)).fetchSemanticsNodes().isNotEmpty() } },
        )
    }

    /** The largest scroll a node within the tree offers TalkBack. */
    private fun largestScroll(): Float = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        .fetchSemanticsNodes().maxOfOrNull { it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() } ?: 0f

    @Test
    fun threeTallTextsInAStackAreDrawnAndTheStackScrollsThroughAll() {
        // Each about 0.4 of the tallest layout: each fits, the three don't.
        val lines = linesFor(0.4)
        show(listOf("root = Stack([a, b, c])", tall("a", lines, "A end"), tall("b", lines, "B end"), tall("c", lines, "C end")).joinToString("\n"))
        waitForTexts(drawn("a", lines, "A end"), drawn("b", lines, "B end"), drawn("c", lines, "C end"))
        // The stack scrolls itself through more than one layout's height.
        assertTrue("scrolls through ${largestScroll()}", largestScroll() > largestLayout)
        // TalkBack's scroll reaches the end, and is clamped there.
        val node = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNodes()
            .maxBy { it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() }
        val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
        compose.onMain { node.config[SemanticsActions.ScrollBy].action?.invoke(0f, Float.MAX_VALUE) }
        assertEquals(range.maxValue(), range.value())
    }

    @Test
    fun aCardHoldingATallTextAmongTallTextsIsDrawn() {
        val lines = linesFor(0.4)
        show(listOf("root = Stack([a, Card([b]), c])", tall("a", lines, "A end"), tall("b", lines, "B end"), tall("c", lines, "C end")).joinToString("\n"))
        waitForTexts(drawn("a", lines, "A end"), drawn("b", lines, "B end"), drawn("c", lines, "C end"))
        assertTrue(largestScroll() > largestLayout)
    }

    @Test
    fun oneTallTextUsedThreeTimesInALazyListItemIsDrawn() {
        val lines = linesFor(0.4)
        show(listOf("root = Stack([a, a, a])", tall("a", lines, "A end")).joinToString("\n"), lazy = true)
        val text = drawn("a", lines, "A end")
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().size == 3 })
        assertTrue(largestScroll() > largestLayout)
    }

    @Test
    fun twoTextsEachTallerThanHalfALayoutAreDrawn() {
        // The review's case: 222,222 line breaks each, 888,948 bytes of program.
        show(listOf("root = Stack([a, b])", tall("a", 222_222, ""), tall("b", 222_222, "")).joinToString("\n"))
        waitForTexts(drawn("a", 222_222, ""), drawn("b", 222_222, ""))
    }
}
