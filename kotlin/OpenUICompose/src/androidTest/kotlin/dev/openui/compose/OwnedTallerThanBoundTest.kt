package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The library's own content taller than the bound a column gives its items
 * in a host that doesn't scroll (the tallest Compose's Constraints hold at
 * the item's width, [tallestBound]: 262,142 px on a phone), #262 round 5.
 * CSS has no such bound: a column item is its content height (`min-height:
 * auto`), what follows it comes after it, and its background covers it. What
 * a person must see here is the same: every line drawn, in order, nothing
 * drawn over another, and the Card's surface behind all of it; and if any of
 * it could not be drawn, the host told (as a long program is cut with a
 * notice), never a silent cut. Read from unclipped bounds and ink; the
 * drawing is moved by placement only to bring each part into the window.
 */
@RunWith(AndroidJUnit4::class)
class OwnedTallerThanBoundTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    private var current by mutableStateOf<LiveProgram?>(null)
    private var shift by mutableStateOf(IntOffset.Zero)
    private var started = false
    private var lineHeights = emptyMap<String, Int>()

    /** Draws [source] in a 300 dp host that doesn't scroll; the host is tagged "host". */
    private fun draw(source: String) {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(source) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        shift = IntOffset.Zero
        current = live
        if (!started) {
            started = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    val measurer = rememberTextMeasurer()
                    val styles: Map<String, TextStyle> = mapOf("default" to MaterialTheme.typography.bodyLarge, "large-heavy" to MaterialTheme.typography.headlineSmall)
                    lineHeights = styles.mapValues { measurer.measure("l", it.value).size.height }
                    Surface(Modifier.fillMaxSize()) {
                        // A Box between: a Surface passes its own minimum size on to its content.
                        Box {
                            Box(Modifier.fillMaxWidth().height(300.dp).testTag("host")) {
                                val now = current
                                if (now != null) key(now) {
                                    // Moved by placement, in the parent's canvas (an offset layer's
                                    // recording bounds can leave what it moves undrawn).
                                    Box(Modifier.layout { measurable, constraints ->
                                        val placeable = measurable.measure(constraints)
                                        layout(placeable.width, placeable.height) { placeable.placeRelative(shift.x, shift.y) }
                                    }) { ElementView(now) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun hostTop(): Float = compose.onNodeWithTag("host").fetchSemanticsNode().unclippedBoundsInRoot().top

    /** The ink in [area] (root coordinates, unshifted), after moving the drawing so the area's top is at the host's top. */
    private fun inkAt(area: Rect): Int {
        val dy = (area.top - hostTop()).toInt()
        shift = IntOffset(0, -dy)
        compose.waitForIdle()
        val ink = compose.inkIn(area.translate(0f, -dy.toFloat()))
        shift = IntOffset.Zero
        compose.waitForIdle()
        return ink
    }

    /** A short text's source (4,096 units at most): [count] lines, the first [first], each other one letter. */
    private fun lines(first: String, count: Int) = (0 until count).joinToString("\\n") { if (it == 0) first else "x" }
        .also { check(it.replace("\\n", "\n").length <= longTextFrom) { "a short text" } }

    private fun rectOf(source: String): Rect =
        compose.onAllNodes(hasWholeText(source.replace("\\n", "\n")), useUnmergedTree = true).fetchSemanticsNodes().single().unclippedBoundsInRoot()

    /** Its last line: the strip one line tall at its bottom. */
    private fun lastLine(rect: Rect, style: String) = Rect(rect.left, rect.bottom - lineHeights.getValue(style), rect.right, rect.bottom)

    /**
     * A Card of eight texts of 2,000 lines each, taller together than the
     * bound at both test sizes (384,000 px at density 160), then a text
     * "after", in a Stack in a 300 dp host. What a person must see: the eight
     * texts in order, each line drawn, the Card's surface down to the last
     * one, and "after" below it, not drawn over its lines.
     */
    @Test
    fun aCardTallerThanTheBoundIsDrawnWholeAndNothingIsDrawnOverIt() {
        val texts = (1..8).map { lines("t$it", 2_000) }
        draw("root = Stack([Card([${texts.joinToString(", ") { "TextContent(\"$it\")" }}]), TextContent(\"after\")])")
        val rects = texts.map(::rectOf)
        val after = compose.drawnText("after")
        val card = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
            .fetchSemanticsNodes().single().unclippedBoundsInRoot()
        val bound = tallestBound(card.width.toInt())
        val content = rects.last().bottom - rects.first().top
        val lastInk = inkAt(lastLine(rects.last(), "default"))
        val afterInk = inkAt(after.rect)
        Log.i("OpenUICompose", "OwnedTallerThanBoundTest Card: bound $bound, content $content, card $card, texts ${rects.map { "${it.top.toInt()}..${it.bottom.toInt()}" }}, after ${after.rect}, last line ink $lastInk, after ink $afterInk")
        assertTrue("its content $content is taller than the bound $bound (else this proves nothing)", content > bound)
        rects.zipWithNext().forEachIndexed { i, (a, b) -> assertTrue("text ${i + 2} starts below text ${i + 1}: $a, $b", b.top >= a.bottom) }
        assertTrue("after (${after.rect}) is below the last text (${rects.last()}), not drawn over it", after.rect.top >= rects.last().bottom)
        assertTrue("the Card's surface ($card) reaches its last text (${rects.last()})", card.bottom >= rects.last().bottom)
        assertTrue("the last text's last line is drawn", lastInk > 0)
        assertTrue("after is drawn", afterInk > 0)
    }

    /**
     * One text taller than the bound, then "after", in a Stack in a 300 dp
     * host: its last line drawn, "after" below it. A short text (4,096 units
     * at most, so 4,095 lines, empty but its first and last) can be that tall
     * only where its lines are tall enough: 4,095 lines of `large-heavy` are
     * 343,980 px at density 420 but 131,040 at density 160, so at a density
     * where it can't be built the case says so in the log and checks nothing.
     */
    @Test
    fun aTextTallerThanTheBoundIsDrawnWholeAndNothingIsDrawnOverIt() {
        draw("root = TextContent(\"probe\")")
        val count = longTextFrom - 1
        val line = lineHeights.getValue("large-heavy")
        val window = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.widthPixels
        val wanted = count.toLong() * line
        if (wanted <= tallestBound(window)) {
            Log.i("OpenUICompose", "OwnedTallerThanBoundTest text: not buildable at this density, $count lines of $line px")
            return
        }
        val text = "t" + "\\n".repeat(count - 2) + "\\nz"
        check(text.replace("\\n", "\n").length == longTextFrom)
        draw("root = Stack([TextContent(\"$text\", \"large-heavy\"), TextContent(\"after\")])")
        val rect = rectOf(text)
        val after = compose.drawnText("after")
        val bound = tallestBound(rect.width.toInt())
        // Where its last line ("z") is laid out, from its line height.
        val last = Rect(rect.left, rect.top + wanted - line, rect.right, rect.top + wanted)
        val lastInk = inkAt(last)
        Log.i("OpenUICompose", "OwnedTallerThanBoundTest text: bound $bound, wanted $wanted, laid out $rect, after ${after.rect}, last line ink $lastInk")
        assertTrue("it is as tall as its lines ($wanted), past the bound $bound: $rect", rect.height >= wanted - line)
        assertTrue("after (${after.rect}) is below its last line ($last)", after.rect.top >= last.bottom - 0.5f)
        assertTrue("its last line is drawn", lastInk > 0)
    }
}
