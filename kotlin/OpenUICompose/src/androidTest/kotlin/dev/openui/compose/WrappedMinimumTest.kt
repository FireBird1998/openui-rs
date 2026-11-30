package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An element behind an app's wrapper keeps the minimum width it has
 * unwrapped (#262 round 5): the library works its minimum out from its own
 * element, never asking the wrapper, so a row short of room gives each word
 * what it gives it unwrapped, and no word is cut to nothing (the review's
 * three cut trees: Charleston 0, Delta 0, and the deepest word 0 from 13
 * Cards down). A text never draws outside the box it is given: with less than
 * its minimum (a wrapper's own fixed width) it breaks inside its box rather
 * than spilling over its sibling.
 *
 * Read from unclipped bounds and the screenshot's ink, in portrait on the
 * 1080 px arm64 emulator.
 */
@RunWith(AndroidJUnit4::class)
class WrappedMinimumTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    private var current by mutableStateOf<LiveProgram?>(null)
    private var drawing by mutableStateOf(ElementDrawing())
    private var shift by mutableStateOf(IntOffset.Zero)
    private var started = false
    private val mins = HashMap<String, Int>()
    private var cardPadding = 0

    /** Draws [source] with [using] in a scrolling column on a light surface; the tree is tagged "tree". */
    private fun draw(source: String, using: ElementDrawing) {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(source) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        assertFalse("nothing is cut", live.depthLimited || live.sizeLimited)
        drawing = using
        shift = IntOffset.Zero
        current = live
        if (!started) {
            started = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    val measurer = rememberTextMeasurer()
                    for (word in tree1Texts + tree2Row + "deepest") {
                        mins[word] = ceil(measurer.measure(word, MaterialTheme.typography.bodyLarge).multiParagraph.minIntrinsicWidth).toInt()
                    }
                    cardPadding = with(LocalDensity.current) { 16.dp.roundToPx() }
                    CompositionLocalProvider(LocalElementDrawing provides drawing) {
                        Surface {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                val now = current
                                if (now != null) key(now) { Box(Modifier.offset { shift }.testTag("tree")) { ElementView(now) } }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun read(words: List<String>): Map<String, DrawnText> = words.associateWith { compose.drawnText(it) }

    /**
     * Tree 1's third word, when it spills wholly past its Card's right edge
     * onto the next Card (on a 320 px screen it starts 53 px into it): the
     * next Card's opaque surface hides its ink, wrapped or not (README, the
     * hidden-ink case). Its box and place are still checked. #317 removes the
     * default Card's surface, and its ink is asked for again then (CSS paints
     * flex items atomically in order-modified document order, CSS Flexible
     * Box Layout Level 1 section 4.3, so a later opaque item covers it in a
     * browser too; upstream shows it only because its default Card is
     * transparent).
     */
    private fun hiddenUnderTheNextCard(source: String): Set<String> {
        if (source != tree1) return emptySet()
        draw(tree1, ElementDrawing())
        val cards = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.unclippedBoundsInRoot() }.sortedBy { it.left }
        val word = compose.drawnText("Charleston")
        // The second Card is the traversal group starting right of the tree's edge.
        val tree = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
        val next = cards.filter { it.left > tree.left + 0.5f }.minByOrNull { it.left }
        return if (next != null && word.rect.left >= next.left && word.rect.left < next.right) setOf("Charleston") else emptySet()
    }

    /**
     * Each of [words] behind each of [wrappers] has the box it has unwrapped,
     * where it has it, at least its minimum width, and at least 90% of its
     * ink unwrapped.
     */
    private fun drawnAsUnwrapped(source: String, words: List<String>, wrappers: Map<String, ElementDrawing>, sameBox: Boolean = true) {
        val hidden = hiddenUnderTheNextCard(source)
        draw(source, ElementDrawing())
        val unwrapped = read(words)
        Log.i("OpenUICompose", "WrappedMinimumTest unwrapped: ${unwrapped.values}")
        for ((name, wrapper) in wrappers) {
            draw(source, wrapper)
            val wrapped = read(words)
            Log.i("OpenUICompose", "WrappedMinimumTest $name: ${wrapped.values}")
            for (word in words) {
                val u = unwrapped.getValue(word)
                val w = wrapped.getValue(word)
                assertTrue("$name: $word keeps its minimum width ${mins[word]}: $w", w.box >= mins.getValue(word))
                if (sameBox) {
                    assertEquals("$name: $word's box as unwrapped ($u): $w", u.box, w.box)
                    assertEquals("$name: $word where it is unwrapped ($u): $w", u.rect.left, w.rect.left, 0.5f)
                }
                if (word in hidden) {
                    Log.i("OpenUICompose", "WrappedMinimumTest $name: $word lies wholly under the next Card's surface, wrapped or not (the hidden-ink case): $u | $w")
                } else {
                    assertTrue("$name: $word has ink unwrapped: $u", u.ink > 0)
                }
                assertTrue("$name: $word's ink is at least 90% of unwrapped ($u): $w", w.ink * 10 >= u.ink * 9)
            }
        }
    }

    @Test
    fun tree1BehindAWrapperGivesEachWordWhatItGivesItUnwrapped() =
        // x, stretched across its Card's column, is un-stretched by a Box (its own loose
        // constraints, a README limit), so only the row's words are compared box for box.
        drawnAsUnwrapped(tree1, tree1Row, mapOf("Box" to boxWrapper, "BoxWithConstraints" to withConstraintsWrapper))

    @Test
    fun tree2BehindAWrapperGivesEachWordWhatItGivesItUnwrapped() =
        drawnAsUnwrapped(tree2, tree2Row, mapOf("Box" to boxWrapper, "BoxWithConstraints" to withConstraintsWrapper))

    /**
     * A LazyRow around each word of tree 1, in portrait, where the row is
     * short of room (its words' minimums and gaps add up past the Card it is
     * in): each word keeps its minimum and draws its ink as unwrapped. A
     * LazyRow lays its item out at the item's own width, which may round a
     * pixel past the box a container gives, so the box is not compared.
     */
    @Test
    fun aLazyRowAroundEachWordOfARowShortOfRoomDrawsEveryWordAsUnwrapped() {
        draw(tree1, ElementDrawing())
        val row = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode().layoutInfo.width
        // Two growing Cards share the row, a 12 dp gap apart; the first's row of three words has two gaps.
        val gap = with(compose.density) { 12.dp.roundToPx() }
        val needs = tree1Row.sumOf { mins.getValue(it) } + 2 * gap
        val room = (row - gap) / 2 - 2 * cardPadding
        assertTrue("portrait and short of room: the row needs $needs px, the Card holds $room", needs > room)
        drawnAsUnwrapped(tree1, tree1Texts, mapOf("LazyRow" to lazyRowAroundTexts), sameBox = false)
    }

    /** The deepest the core evaluates nested Cards without cutting them. */
    private fun coreMaximum(): Int {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        for (depth in 1..256) {
            runBlocking { live.show(tree3(depth)) }
            if (live.depthLimited) return depth - 1
        }
        throw AssertionError("the core cut nothing up to 256 levels")
    }

    /**
     * Tree 3, wrapped Cards around one word, at depths 12, 13, 40 and the
     * core's maximum (from 12 down the Cards' padding leaves the word less
     * than its minimum): the word's box is its minimum width, one Card's padding
     * right of the tree's edge for each Card (each wrapped Card is still as
     * wide as its padding), and its ink is there (the tree is moved by
     * placement only so the word sits on the screen).
     */
    @Test
    fun deepWrappedCardsGiveTheDeepestWordItsMinimumAtEveryDepth() {
        for (depth in listOf(12, 13, 40, coreMaximum())) {
            for ((name, wrapper) in listOf("none" to ElementDrawing(), "Box" to boxWrapper)) {
                draw(tree3(depth), wrapper)
                val tree = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
                val word = compose.drawnText("deepest")
                Log.i("OpenUICompose", "WrappedMinimumTest tree3 d=$depth $name: $word")
                assertEquals("$name d=$depth: the word's box is its minimum: $word", mins.getValue("deepest"), word.box)
                assertEquals("$name d=$depth: laid out at that width: $word", mins.getValue("deepest").toFloat(), word.rect.width, 0.5f)
                assertEquals("$name d=$depth: one Card's padding right a Card", (depth * cardPadding).toFloat(), word.rect.left - tree.left, 0.5f)
                // Every Card, wrapped or not, is at least as wide as its padding (border-box).
                val cards = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
                    .fetchSemanticsNodes().map { it.layoutInfo.width }
                assertTrue("$name d=$depth: one Card a level at least: $cards", cards.size >= depth)
                assertTrue("$name d=$depth: no Card narrower than its padding: $cards", cards.all { it >= 2 * cardPadding })
                shift = IntOffset(-(word.rect.left - tree.left).toInt(), -(word.rect.top - tree.top).toInt())
                compose.waitForIdle()
                val moved = compose.drawnText("deepest")
                assertTrue("$name d=$depth: its ink is drawn: $moved", moved.ink > 0)
            }
        }
    }

    /** No two of [row]'s words overlap where they are laid out, and none is laid out wider than its box. */
    private fun noWordSpillsOverItsSibling(source: String, row: List<String>) {
        for ((name, wrapper) in listOf("Box" to boxWrapper, "fixed 50 dp" to fixedWidthAroundTexts)) {
            draw(source, wrapper)
            val words = read(row)
            Log.i("OpenUICompose", "WrappedMinimumTest overlap $name: ${words.values}")
            val hidden = hiddenUnderTheNextCard(source)
            draw(source, wrapper)
            for (word in words.values) {
                assertTrue("$name: $word is laid out", word.rect.height > 0f)
                if (word.name !in hidden) assertTrue("$name: $word is drawn", word.ink > 0)
                assertTrue("$name: $word is laid out inside its box", word.rect.width <= word.box + 0.5f)
            }
            for (i in row.indices) for (j in i + 1 until row.size) {
                val a = words.getValue(row[i])
                val b = words.getValue(row[j])
                assertFalse("$name: $a and $b overlap", a.rect.overlaps(b.rect))
            }
        }
    }

    @Test
    fun noWordOfTree1SpillsOverItsSiblingBehindAWrapper() = noWordSpillsOverItsSibling(tree1, tree1Row)

    @Test
    fun noWordOfTree2SpillsOverItsSiblingBehindAWrapper() = noWordSpillsOverItsSibling(tree2, tree2Row)
}
