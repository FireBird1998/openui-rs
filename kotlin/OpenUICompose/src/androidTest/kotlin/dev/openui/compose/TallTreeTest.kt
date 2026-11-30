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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.material3.Text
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

    private val perSp: Float = InstrumentationRegistry.getInstrumentation().targetContext.resources.let {
        it.displayMetrics.density * it.configuration.fontScale
    }

    /**
     * The test's own line height in pixels: 30 sp, as these tests were
     * written (78.75 px on the 2.625-density phone, 1080x2400, so the line
     * counts there are the original ones). Only where 30 sp is under 40 px
     * (GitHub's 160-density 320x640 emulator: 30 px) is it 80 px instead,
     * with fewer lines for the same heights: three texts each 0.4 of the
     * tallest layout in 30 px lines need 671,088 line breaks, 1.34 MB of
     * program, past the core's 1 MiB program size limit; at 40 px or more
     * they fit (1,006,632 bytes at exactly 40).
     */
    private val linePx: Float = (30f * perSp).let { if (it >= 40f) it else 80f }

    /** The test's own text size and line height, so a text's height is known. */
    private val typography: Typography =
        Typography(bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = if (linePx == 30f * perSp) 30.sp else (linePx / perSp).sp))

    /** How many lines make a text about [share] of the tallest layout, in [typography]'s body line height. */
    private fun linesFor(share: Double): Int = (largestLayout * share / linePx).toInt()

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

    /**
     * What Compose refuses when a layout reports [height] pixels: its own
     * `MeasureScope.layout` checks the size, the check a node of this library
     * would meet in a scrolling column.
     */
    private fun refusalOf(height: Int): Throwable? {
        val scope = object : androidx.compose.ui.layout.MeasureScope {
            override val density = 1f
            override val fontScale = 1f
            override val layoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr
        }
        return try {
            scope.layout(1080, height) {}
            null
        } catch (e: IllegalStateException) {
            e
        }
    }

    @Test
    fun theTallestLayoutIsComposesOwnBound() {
        // The library's bound, checked against Compose: it lays out, one more pixel is refused.
        assertEquals(null, refusalOf(largestLayout))
        val refused = refusalOf(largestLayout + 1)
        assertTrue("one pixel more is refused: $refused", refused?.message?.contains("out of range") == true)
        assertEquals(largestLayout / 2, tallestInline)
    }

    /**
     * TalkBack's scroll by [y] on [node]: its ScrollBy action (the one Compose's
     * `scrollable` gives it, which animates), then time for the animation.
     */
    private fun talkBackScroll(node: androidx.compose.ui.test.SemanticsNodeInteraction, y: Float) {
        val action = node.fetchSemanticsNode().config[SemanticsActions.ScrollBy].action
        assertTrue("TalkBack has a scroll action", action != null)
        compose.onMain { action!!.invoke(0f, y) }
        compose.mainClock.advanceTimeBy(2_000)
    }

    /** A swipe up across the part of [node] that is on screen. */
    private fun swipeUpOn(node: androidx.compose.ui.semantics.SemanticsNode) {
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val bounds = node.boundsInRoot
        val top = maxOf(bounds.top, screen.top) + 40f
        val bottom = minOf(bounds.bottom, screen.bottom) - 40f
        compose.onRoot().performTouchInput {
            swipe(androidx.compose.ui.geometry.Offset(bounds.center.x, bottom), androidx.compose.ui.geometry.Offset(bounds.center.x, top), 300)
        }
    }

    /** How many pixels of [node]'s part of the screen are not the theme's surface colour. */
    private fun paintedIn(node: androidx.compose.ui.semantics.SemanticsNode): Int {
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val bounds = node.boundsInRoot
        val surface = lightColorScheme().surface
        var painted = 0
        val top = bounds.top.toInt().coerceAtLeast(0)
        val bottom = bounds.bottom.toInt().coerceAtMost(pixels.height)
        for (y in top until bottom step 2) for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(pixels.width) step 2) {
            if (pixels[x, y] != surface) painted++
        }
        return painted
    }

    /**
     * A text too tall to lay out whole, in a lazy list's item: a swipe on it
     * scrolls it inside itself, TalkBack's scroll takes it to its last
     * character and back to its first, and past its end a swipe moves the
     * list. The text is blank between its first and last word, so pixels
     * painted in it (what this test reads, since what is shown is what it
     * checks) are one of those two words.
     */
    @Test
    fun aTallTextInALazyListScrollsByTouchAndByTalkBackToItsFirstAndLastCharacter() {
        val lines = linesFor(0.6)
        val list = androidx.compose.foundation.lazy.LazyListState()
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = TextContent(\"FIRST" + "\\n".repeat(lines) + "LAST\")") }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                Scaffold { padding ->
                    LazyColumn(Modifier.padding(padding), state = list) {
                        item { Text("above") }
                        item { ElementView(live) }
                        item { Text("below") }
                    }
                }
            }
        }
        val text = "FIRST" + "\n".repeat(lines) + "LAST"
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        val node = compose.onNode(hasWholeText(text))
        fun range() = node.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("it scrolls itself: ${range().maxValue()}", range().maxValue() > tallestInline)
        assertTrue("its first word is painted", paintedIn(node.fetchSemanticsNode()) > 0)

        // Touch: a swipe on the text scrolls it inside itself, not the list.
        val listBefore = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        swipeUpOn(node.fetchSemanticsNode())
        // Let the fling that follows settle.
        compose.mainClock.advanceTimeBy(10_000)
        assertTrue("a swipe scrolled it: ${range().value()}", range().value() > 0f)
        assertEquals(listBefore, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset)

        // Halfway, only blank lines are in view: nothing is painted.
        talkBackScroll(node, range().maxValue() / 2 - range().value())
        assertEquals("halfway", range().maxValue() / 2, range().value(), range().maxValue() / 100)
        assertEquals(0, paintedIn(node.fetchSemanticsNode()))

        // TalkBack to the end: the last word is painted once the list brings it into view.
        talkBackScroll(node, Float.MAX_VALUE)
        assertEquals(range().maxValue(), range().value())
        // Past its end, a swipe moves the list around it.
        repeat(3) {
            swipeUpOn(node.fetchSemanticsNode())
            compose.mainClock.advanceTimeBy(10_000)
        }
        assertTrue("the list moved past the text's end", list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset != listBefore)
        assertTrue("its last word is painted", paintedIn(node.fetchSemanticsNode()) > 0)

        // And back to the start.
        compose.onMain { list.scrollToItem(1) }
        talkBackScroll(node, -Float.MAX_VALUE)
        assertEquals(0f, range().value())
        assertTrue("its first word is painted again", paintedIn(node.fetchSemanticsNode()) > 0)
    }

    /**
     * A text too tall to lay out whole offers TalkBack its scroll in the
     * frame its text first appears in, not a frame later: both come from its
     * layout (before #262's last round the scroll waited for a measure and a
     * recomposition after the text, and a test that read them together raced).
     */
    @Test
    fun aTallTextsScrollComesInTheFrameItsTextDoes() {
        val lines = linesFor(0.6)
        val text = "FIRST" + "\n".repeat(lines) + "LAST"
        show("root = TextContent(\"FIRST" + "\\n".repeat(lines) + "LAST\")", lazy = true)
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        val config = compose.onNode(hasWholeText(text)).fetchSemanticsNode().config
        assertTrue("its scroll range is there with its text", SemanticsProperties.VerticalScrollAxisRange in config)
        assertTrue("and TalkBack's scroll action", SemanticsActions.ScrollBy in config)
        assertTrue("through all of it: ${config[SemanticsProperties.VerticalScrollAxisRange].maxValue()}", config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > tallestInline)
    }

    @Test
    fun twoTextsEachTallerThanHalfALayoutAreDrawn() {
        // The review's case: 222,222 line breaks each, 888,948 bytes of program.
        show(listOf("root = Stack([a, b])", tall("a", 222_222, ""), tall("b", 222_222, "")).joinToString("\n"))
        waitForTexts(drawn("a", 222_222, ""), drawn("b", 222_222, ""))
    }
}
