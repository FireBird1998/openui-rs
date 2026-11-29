package dev.openui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil

/**
 * A tree nested as deep as the core lets a program nest it is drawn whole,
 * for each base component that nests and for mixes of them: Compose lays a
 * tree out by recursing on the main thread's stack, and before #262's fix
 * 64 nested Cards overflowed it (StackOverflowError) inside the 127 the core
 * admits. Each test finds the core's maximum for its shape (the deepest that
 * is not cut, one more being cut), so it follows the core if that changes.
 *
 * Drawn means drawn: the deepest text is laid out at its own width (its
 * minimum, one word) where the overflow puts it, read from its unclipped
 * bounds, and its ink is on the screenshot there. Each Card's
 * padding uses up a phone's width after a dozen levels; below that each
 * container is given no width and its content spills out of it, as CSS's
 * visible overflow does (#262's confirm found the deepest text 0 by 0 at
 * depth 20 before this), so a chain of Cards steps right by one Card's
 * padding a level, off the screen, where a host that scrolls sideways would
 * show it. Nothing here scrolls it into view: ElementView adds no scroll.
 *
 * Measured on the arm64 API 36 emulator after the fix, with constructed
 * trees past the core's maximum: 256 nested Cards, Stacks, Card and Stack
 * pairs or row Cards draw, 300 Cards don't; with a wrapper that adds one
 * `Box` per element, 127 Cards draw and 150 don't. Not measured on GitHub's
 * x86_64 emulator.
 */
@RunWith(AndroidJUnit4::class)
class DeepTreeTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    /** `root = ` the shape nested [depth] times around one TextContent. */
    private fun program(depth: Int, level: (Int, String) -> String): String {
        var inner = "TextContent(\"deepest\")"
        for (i in 0 until depth) inner = level(i, inner)
        return "root = $inner"
    }

    /**
     * The deepest the core evaluates [level] nested without cutting it, after
     * checking one more is cut: the core's maximum for that shape.
     */
    private fun coreMaximum(level: (Int, String) -> String): Int {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        // The core admits 128 levels today; this looks up to twice that.
        for (depth in 1..256) {
            runBlocking { live.show(program(depth, level)) }
            if (live.depthLimited) {
                assertTrue("a shallow tree is not cut", depth > 32)
                return depth - 1
            }
        }
        throw AssertionError("the core cut nothing up to 256 levels")
    }

    /** Moves the drawn tree on the screen without laying it out again (placement only). */
    private var shift by mutableStateOf(IntOffset.Zero)

    /**
     * Draws [level] nested to the core's maximum and checks where the
     * deepest text is laid out and that it is drawn there:
     *
     * - its box, the width its parent gave it, is exactly [box] (null: its
     *   minimum width, the word "deepest" in TextContent's style);
     * - its layout, read from its unclipped bounds (clipped bounds are
     *   empty for anything off the screen, as this text is from about 26
     *   Cards down), is exactly [laidOut] wide (null: its minimum width) and
     *   has a height;
     * - its ink is there: the tree is moved, by placement only, so the text
     *   sits on the screen, and the screenshot has dark pixels inside it;
     * - [cardsAbove] says how many Cards hold it, when the test knows: it
     *   is one Card's padding right of the tree's left edge for each, and
     *   with [checkCards] each of those Cards is exactly as wide as the
     *   column it is stretched across or its own padding, whichever is
     *   wider (border-box: never narrower than its padding).
     */
    private fun drawsTheDeepest(
        level: (Int, String) -> String,
        drawing: ElementDrawing = ElementDrawing(),
        lazy: Boolean = false,
        cardsAbove: ((depth: Int) -> Int)? = null,
        checkCards: Boolean = false,
        box: ((treeWidth: Int) -> Int)? = null,
        laidOut: ((treeWidth: Int) -> Int)? = null,
    ) {
        val depth = coreMaximum(level)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(program(depth, level)) }
        assertFalse("at the core's maximum ($depth) nothing is cut", live.depthLimited)
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        compose.mainClock.autoAdvance = false
        var minWord = 0
        var cardPadding = 0
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                // The word's minimum width in the style TextContent draws it in
                // (what Compose lays text out at when given its min-content), and a Card's padding.
                val measurer = rememberTextMeasurer()
                minWord = ceil(measurer.measure("deepest", MaterialTheme.typography.bodyLarge).multiParagraph.minIntrinsicWidth).toInt()
                cardPadding = with(LocalDensity.current) { 16.dp.roundToPx() }
                CompositionLocalProvider(LocalElementDrawing provides drawing) {
                    val tree = @Composable { Box(Modifier.offset { shift }.testTag("tree")) { ElementView(live) } }
                    if (lazy) {
                        Scaffold { padding -> LazyColumn(Modifier.padding(padding)) { item { tree() } } }
                    } else {
                        Surface { Column(Modifier.verticalScroll(rememberScrollState())) { tree() } }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertTrue("the word measures something: $minWord", minWord > 0)
        val treeNode = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode()
        val tree = treeNode.unclippedBoundsInRoot()
        val treeWidth = treeNode.layoutInfo.width
        val textNode = compose.onNodeWithText("deepest", useUnmergedTree = true).fetchSemanticsNode()
        val text = textNode.unclippedBoundsInRoot()
        val wantBox = box?.invoke(treeWidth) ?: minWord
        val wantLaidOut = laidOut?.invoke(treeWidth) ?: minWord
        assertEquals("at depth $depth the deepest text's box", wantBox, textNode.layoutInfo.width)
        assertEquals("at depth $depth the deepest text is laid out at its own width $wantLaidOut: $text", wantLaidOut.toFloat(), text.width, 0.5f)
        assertTrue("and has a height: $text", text.height > 0f)
        if (cardsAbove != null) {
            assertEquals("where the overflow puts it: a Card's padding right for each of ${cardsAbove(depth)} Cards", (cardsAbove(depth) * cardPadding).toFloat(), text.left - tree.left, 0.5f)
        }
        if (checkCards && cardsAbove != null) {
            val cards = descendants(treeNode).filter { it.config.contains(SemanticsProperties.IsTraversalGroup) }.map { it.unclippedBoundsInRoot() }.sortedBy { it.left }
            assertEquals("one Card a level", cardsAbove(depth), cards.size)
            cards.forEachIndexed { k, card ->
                assertEquals("Card $k's left", (k * cardPadding).toFloat(), card.left - tree.left, 0.5f)
                assertEquals("Card $k's width: the column's or its padding", maxOf(treeWidth - 2 * cardPadding * k, 2 * cardPadding).toFloat(), card.width, 0.5f)
            }
        }
        // Its ink: move the tree so the text's top left is at the tree's own
        // top left, inside what the host's scroll clips to, and look.
        shift = IntOffset(-(text.left - tree.left).toInt(), -(text.top - tree.top).toInt())
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val onScreen = compose.onNodeWithText("deepest", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
        assertEquals("moved, not laid out again", text.width, onScreen.width, 0.5f)
        assertTrue("the deepest text's ink is drawn where it is laid out: $onScreen", compose.inkIn(onScreen) > 0)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = node.children.flatMap { listOf(it) + descendants(it) }

    private val card = { _: Int, inner: String -> "Card([$inner])" }
    private val stack = { _: Int, inner: String -> "Stack([$inner])" }

    @Test
    fun cardsNestedToTheCoresMaximumAreDrawn() = drawsTheDeepest(card, cardsAbove = { it }, checkCards = true)

    @Test
    fun stacksNestedToTheCoresMaximumAreDrawn() =
        // Stretched across the full width at every level: the text's box is the tree's width.
        drawsTheDeepest(stack, cardsAbove = { 0 }, box = { it }, laidOut = { it })

    @Test
    fun cardsAndStacksInTurnToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String -> if (i % 2 == 0) "Stack([$inner])" else "Card([$inner])" }, cardsAbove = { it / 2 }, checkCards = true)

    @Test
    fun rowsOfCardsAndSiblingsToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String ->
            if (i % 2 == 0) "Stack([Tag(\"t\"), Card([$inner], \"sunk\")], \"row\")"
            else "Card([CardHeader(\"h\"), $inner, Callout(\"info\", \"c\", \"d\")], \"card\", \"row\", \"s\", \"center\", \"between\", true)"
        })

    @Test
    fun cardsToTheCoresMaximumAreDrawnWithAWrapperInALazyList() =
        // An app's wrapper is a layout this library doesn't own, so it is not
        // asked its minimum width (ItemKind): at this depth the column gives
        // the wrapped text no room, its box is 0 wide, and the text keeps its
        // minimum width itself and spills (keepsMinWidth).
        drawsTheDeepest(card, ElementDrawing(wrapper = { _, content -> Box { content() } }), lazy = true, cardsAbove = { it }, box = { 0 })
}
