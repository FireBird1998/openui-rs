package dev.openui.compose

import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A long text and the overflow rule (#262 round 5): its minimum width is
 * found on its own worker, never on the main thread, and a container gives
 * it at least that, behind an app's wrapper too; it lays out at exactly the
 * width it is given, so given less (a wrapper's own width) it breaks inside
 * its box and draws nothing past it. Before its worker answers, a height
 * worked out from its length places what is below it, which may move once
 * when the layout arrives (README); that move is measured and logged.
 */
@RunWith(AndroidJUnit4::class)
class LongTextOverflowTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()
    private val heartbeats = mutableListOf<MainHeartbeat>()
    private val layouts = CopyOnWriteArrayList<Pair<Thread, List<Piece>>>()
    private val found = CopyOnWriteArrayList<Pair<Int, Int>>()

    @Before
    fun watch() {
        LongTextProbe.laidOut = { thread, pieces -> layouts.add(thread to pieces) }
        LongTextProbe.minFound = { min, given -> found.add(min to given) }
    }

    @After
    fun dispose() {
        heartbeats.forEach(MainHeartbeat::stop)
        shown.forEach(LiveProgram::dispose)
        LongTextProbe.laidOut = null
        LongTextProbe.minFound = null
        LongTextProbe.beforeLayout = null
        LongTextProbe.beforeMinimum = null
    }

    /** Words of 2 to 5 letters, [length] units, then one long word: the text's minimum is that word's. */
    private fun longText(length: Int, word: String = "Incomprehensibilities"): String {
        val text = StringBuilder()
        var i = 0
        while (text.length < length) {
            text.append(listOf("ab", "word", "lines", "and")[i % 4]).append(' ')
            i++
        }
        return text.append(word).toString()
    }

    private var current by mutableStateOf<LiveProgram?>(null)
    private var drawingNow by mutableStateOf(ElementDrawing())
    private var started = false

    /** Shows [source] with [drawing], a new tree each time, in a scrolling column; frames advance only when the test says. */
    private fun draw(source: String, drawing: ElementDrawing): LiveProgram {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        drawingNow = drawing
        current = live
        if (!started) {
            started = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    CompositionLocalProvider(LocalElementDrawing provides drawingNow) {
                        Surface {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                val now = current
                                if (now != null) key(now) { ElementView(now) }
                            }
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onMain { live.show(source) }
        return live
    }

    private fun wholeText(text: String) = compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes()

    private fun rectOf(text: String): Rect = wholeText(text).single().unclippedBoundsInRoot()

    /**
     * A long text (about 268,000 units) before "zz" in a row in a Card,
     * unwrapped and behind a Box: its minimum is found on
     * a worker (the main thread never held past the backstop), its box is
     * at least that, it is laid out at its box's width, nothing of it is
     * drawn between its box and zz, and zz moves at most once.
     */
    @Test
    fun aLongTextKeepsTheMinimumItsWorkerFoundAndDrawsInsideItsBox() {
        val text = longText(268_000)
        longTextBeforeZz(text, "root = Card([Stack([TextContent(\"$text\"), TextContent(\"zz\")], \"row\")])", "in a Card")
    }

    /**
     * The same in tree 1's shape, as the round-5 review drew it: the row in
     * the first of two growing Cards in a row, short of room, so the row
     * spills out of its Card toward the second. On a 320 px screen the strip
     * between the long text's box and zz lies on the second Card, under its
     * opaque surface and across its text "x": x's ink is not counted, and a
     * spill there would be hidden by that surface, so there the strip's
     * pixels prove less than at 1080 px and the layout at its box's width
     * (its drawing is clipped to its box) carries the claim.
     */
    @Test
    fun aLongTextInTree1sShapeKeepsTheMinimumItsWorkerFoundAndDrawsInsideItsBox() {
        val text = longText(268_000)
        longTextBeforeZz(text, "root = Stack([Card([Stack([TextContent(\"$text\"), TextContent(\"zz\")], \"row\")]), Card([TextContent(\"x\")])], \"row\")", "in tree 1's shape")
    }

    private fun longTextBeforeZz(text: String, source: String, scene: String) {
        for ((wrapping, drawing) in listOf("unwrapped" to ElementDrawing(), "Box" to boxWrapper)) {
            val name = "$scene $wrapping"
            layouts.clear()
            found.clear()
            val heartbeat = MainHeartbeat().also(heartbeats::add)
            heartbeat.start()
            draw(source, drawing)
            // Every frame's place, so a return counts as a move too.
            val zzLefts = ArrayList<Float>()
            val drawn = compose.framesUntil {
                compose.onAllNodesWithText("zz", useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.let { zzLefts += it.unclippedBoundsInRoot().left }
                wholeText(text).isNotEmpty()
            }
            repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
            zzLefts += compose.drawnText("zz").rect.left
            heartbeat.stop()
            assertTrue("$name: drawn whole", drawn)
            val main = Looper.getMainLooper().thread
            assertTrue("$name: laid out, never on the main thread", layouts.isNotEmpty() && layouts.none { it.first === main })
            val min = found.last().first
            val box = wholeText(text).single().layoutInfo.width
            val rect = rectOf(text)
            val zz = compose.drawnText("zz")
            val pieces = layouts.last().second
            val strip = Rect(rect.left + box, rect.top, zz.rect.left, rect.top + 400f)
            // The second Card's own text, "x", is no part of the long text:
            // in tree 1's shape on a 320 px screen it lies in the strip (15
            // dark pixels at x 182..188), so its ink is not counted.
            val xs = compose.onAllNodesWithText("x", useUnmergedTree = true).fetchSemanticsNodes().map { it.unclippedBoundsInRoot() }
            val inkBetween = compose.inkIn(strip) - xs.filter { it.overlaps(strip) }.sumOf { compose.inkIn(it.intersect(strip)) }
            val cards = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
                .fetchSemanticsNodes().map { it.unclippedBoundsInRoot() }
            // Where the strip lies under a later Card's opaque surface (tree 1's
            // shape on a 320 px screen: the second Card starts left of it),
            // anything drawn there is hidden by that surface, so the pixels can't
            // show a spill; "laid out at its box's width" (its drawing is clipped
            // to its box) is what proves it there.
            val first = cards.filter { it.top <= strip.top }.minOfOrNull { it.left } ?: 0f
            val underNext = cards.any { it.left > first && it.left <= strip.left && strip.right <= it.right && it.top <= strip.top }
            Log.i("OpenUICompose", "LongTextOverflowTest row $name: heartbeat ${heartbeat.longestGapMs} ms, min $min, box $box, laid ${pieces.first().layout.width}, text $rect, strip $strip, under the next Card $underNext, inkBetween (x excluded) $inkBetween, zz lefts $zzLefts, $zz, cards $cards, x $xs")
            assertTrue("$name: the main thread was held ${heartbeat.longestGapMs} ms, under 1000", heartbeat.longestGapMs < 1_000)
            assertTrue("$name: its box $box is at least the minimum its worker found, $min", box >= min && min > 0)
            assertTrue("$name: laid out at its box's width", pieces.all { it.layout.width == box })
            assertEquals("$name: nothing of it drawn between its box and zz", 0, inkBetween)
            assertTrue("$name: zz moved at most once: ${movesIn(zzLefts)} moves in $zzLefts", movesIn(zzLefts) <= 1)
        }
    }

    /** What "moved at most once" counts: a return to an earlier place is a second move, which counting distinct places missed. */
    @Test
    fun aReturnToAnEarlierPlaceCountsAsASecondMove() {
        val there = listOf(10f, 10f, 20f, 20f, 10f)
        assertEquals("distinct places, the count these tests used, call it one move", 2, there.toSet().size)
        assertEquals("every change counts", 2, movesIn(there))
        assertEquals(1, movesIn(listOf(10f, 10f, 20f, 20f)))
        assertEquals(0, movesIn(listOf(10f, 10f)))
    }

    /** A long text behind a wrapper of a fixed 50 dp width: laid out at that width, breaking inside words, with no ink past its box. */
    @Test
    fun aLongTextGivenLessThanItsMinimumByAWrapperBreaksInsideItsBox() {
        val text = longText(6_000, "Pneumonoultramicroscopicsilicovolcanoconiosis")
        val source = "root = Stack([TextContent(\"$text\"), TextContent(\"zz\")], \"row\")"
        draw(source, fixedWidthAroundTexts)
        assertTrue("drawn whole", compose.framesUntil { wholeText(text).isNotEmpty() })
        repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        val box = wholeText(text).single().layoutInfo.width
        val rect = rectOf(text)
        val pieces = layouts.last().second
        val min = found.last().first
        val inkPast = compose.inkIn(Rect(rect.left + box, rect.top, compose.drawnText("zz").rect.left, rect.top + 600f))
        Log.i("OpenUICompose", "LongTextOverflowTest fixed: box $box, min $min, laid ${pieces.first().layout.width}, ink past $inkPast")
        assertTrue("given less than its minimum: $box < $min", box < min)
        assertTrue("laid out at its box's width", pieces.all { it.layout.width == box })
        assertEquals("nothing drawn past its box", 0, inkPast)
    }

    /**
     * Where what is below a long text is placed before its worker answers
     * (the worker held back), and after: it moves at most once, and the move
     * is logged, for three long texts: words in a column; words behind a Box
     * in a Card; and short lines, which the estimate from length alone
     * places worst.
     */
    @Test
    fun whatIsBelowALongTextMovesAtMostOnceAndTheMoveIsMeasured() {
        val words = longText(30_000)
        val lines = (0 until 3_000).joinToString("\\n") { "l$it" }
        val cases = listOf(
            Triple("words in a column", "root = Stack([TextContent(\"$words\"), TextContent(\"below\")])", ElementDrawing()),
            Triple("words behind a Box in a Card", "root = Card([TextContent(\"$words\"), TextContent(\"below\")])", boxWrapper),
            Triple("short lines in a column", "root = Stack([TextContent(\"$lines\"), TextContent(\"below\")])", ElementDrawing()),
        )
        for ((name, source, drawing) in cases) {
            layouts.clear()
            val release = CountDownLatch(1)
            LongTextProbe.beforeLayout = { release.await(30, TimeUnit.SECONDS) }
            // Every frame's place, so a return counts as a move too.
            val tops = ArrayList<Float>()
            val text = if (name.startsWith("short")) lines.replace("\\n", "\n") else words
            try {
                draw(source, drawing)
                repeat(5) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    tops += compose.drawnText("below").rect.top
                }
            } finally {
                release.countDown()
                LongTextProbe.beforeLayout = null
            }
            val before = tops.last()
            val heldTops = tops.size
            assertTrue("$name: drawn whole", compose.framesUntil {
                compose.onAllNodesWithText("below", useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.let { tops += it.unclippedBoundsInRoot().top }
                wholeText(text).isNotEmpty()
            })
            repeat(3) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
            val after = compose.drawnText("below").rect.top
            tops += after
            Log.i("OpenUICompose", "LongTextOverflowTest move $name: below at $before before the layout, $after after: moved ${after - before} px; tops $tops")
            assertTrue("$name: placed below something before the layout: $before", before > 0f)
            assertTrue("$name: moved at most once: ${movesIn(tops)} moves in $tops (the first $heldTops while held)", movesIn(tops) <= 1)
        }
    }

    /** Ordinary texts (4,096 units or fewer) behind a wrapper settle in the first frame: nothing moves after it. */
    @Test
    fun ordinaryTextsBehindAWrapperDoNotMoveAfterTheFirstFrame() {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        kotlinx.coroutines.runBlocking { live.show(tree1) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                CompositionLocalProvider(LocalElementDrawing provides boxWrapper) { Surface { ElementView(live) } }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val first = tree1Texts.map { compose.drawnText(it).let { d -> d.box to d.rect } }
        repeat(10) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        val later = tree1Texts.map { compose.drawnText(it).let { d -> d.box to d.rect } }
        assertEquals("the first frame is where they stay", first, later)
    }

    /**
     * A wrapped text that grows past the long-text length while it streams,
     * in a row short of room: until its worker answers (held back), its box is
     * at least its short placeholder's minimum (the long word it ends with),
     * not 0, so its sibling is not drawn over it.
     */
    @Test
    fun aWrappedTextGrowingLongKeepsItsPlaceholdersMinimumUntilItsWorkerAnswers() {
        val word = "Pneumonoultramicroscopicsilicovolcanoconiosis"
        val short = longText(longTextFrom - word.length - 10, word)
        val long = short + " and" + " more".repeat(400)
        assertTrue(short.length <= longTextFrom && long.length > longTextFrom)
        val row = { t: String -> "root = Stack([TextContent(\"Alphabetical\"), TextContent(\"$t\"), TextContent(\"zz\")], \"row\")" }
        var wordMin = 0
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                wordMin = ceil(rememberTextMeasurer().measure(word, MaterialTheme.typography.bodyLarge).multiParagraph.minIntrinsicWidth).toInt()
                CompositionLocalProvider(LocalElementDrawing provides boxWrapper) { Surface { ElementView(live) } }
            }
        }
        compose.onMain { live.show(row(short)) }
        assertTrue(compose.framesUntil { wholeText(short).isNotEmpty() })
        val release = CountDownLatch(1)
        // Held back before the worker finds the minimum.
        LongTextProbe.beforeMinimum = { release.await(30, TimeUnit.SECONDS) }
        try {
            compose.onMain { live.show(row(long)) }
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val nodes = wholeText(short)
                assertFalse("frame $it: the short text is still drawn", nodes.isEmpty())
                val box = nodes.single().layoutInfo.width
                Log.i("OpenUICompose", "LongTextOverflowTest placeholder frame $it: box $box, word $wordMin")
                assertTrue("frame $it: its box $box is at least its placeholder's minimum $wordMin", box >= wordMin)
            }
        } finally {
            release.countDown()
            LongTextProbe.beforeMinimum = null
        }
        assertTrue(compose.framesUntil { wholeText(long).isNotEmpty() })
    }
}
