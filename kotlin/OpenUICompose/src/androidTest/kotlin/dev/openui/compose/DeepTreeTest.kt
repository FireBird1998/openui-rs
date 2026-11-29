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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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

/**
 * A tree nested as deep as the core lets a program nest it is drawn whole,
 * for each base component that nests and for mixes of them: Compose lays a
 * tree out by recursing on the main thread's stack, and before #262's fix
 * 64 nested Cards overflowed it (StackOverflowError) inside the 127 the core
 * admits. Each test finds the core's maximum for its shape (the deepest that
 * is not cut, one more being cut), so it follows the core if that changes.
 *
 * Drawn means drawn: the deepest text keeps a non-zero size, at least its
 * own width (its minimum, one word), where the overflow puts it. Each Card's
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

    /**
     * Draws [level] nested to the core's maximum and checks the deepest text
     * is drawn at its own width or more and a non-zero height; [cardsAbove]
     * says how many Cards hold it, when the test knows where it sits: one
     * Card's padding right of the screen's left edge for each.
     */
    private fun drawsTheDeepest(
        level: (Int, String) -> String,
        drawing: ElementDrawing = ElementDrawing(),
        lazy: Boolean = false,
        cardsAbove: ((depth: Int) -> Int)? = null,
    ) {
        val depth = coreMaximum(level)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(program(depth, level)) }
        assertFalse("at the core's maximum ($depth) nothing is cut", live.depthLimited)
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        compose.mainClock.autoAdvance = false
        var wordWidth = 0
        var cardPadding = 0
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                // The word's own width in the style TextContent draws it in, and a Card's padding.
                val measurer = rememberTextMeasurer()
                wordWidth = measurer.measure("deepest", MaterialTheme.typography.bodyLarge).size.width
                cardPadding = with(LocalDensity.current) { 16.dp.roundToPx() }
                CompositionLocalProvider(LocalElementDrawing provides drawing) {
                    if (lazy) {
                        Scaffold { padding -> LazyColumn(Modifier.padding(padding)) { item { ElementView(live) } } }
                    } else {
                        Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val drawn = compose.onNodeWithText("deepest", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the word measures something: $wordWidth", wordWidth > 0)
        assertTrue("at depth $depth the deepest text is drawn at least its own width $wordWidth: $drawn", drawn.width >= wordWidth)
        assertTrue("and has a height: $drawn", drawn.height > 0f)
        if (cardsAbove != null) {
            assertEquals("where the overflow puts it: a Card's padding right for each of ${cardsAbove(depth)} Cards", (cardsAbove(depth) * cardPadding).toFloat(), drawn.left, 0.5f)
        }
    }

    private val card = { _: Int, inner: String -> "Card([$inner])" }
    private val stack = { _: Int, inner: String -> "Stack([$inner])" }

    @Test
    fun cardsNestedToTheCoresMaximumAreDrawn() = drawsTheDeepest(card, cardsAbove = { it })

    @Test
    fun stacksNestedToTheCoresMaximumAreDrawn() = drawsTheDeepest(stack, cardsAbove = { 0 })

    @Test
    fun cardsAndStacksInTurnToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String -> if (i % 2 == 0) "Stack([$inner])" else "Card([$inner])" }, cardsAbove = { it / 2 })

    @Test
    fun rowsOfCardsAndSiblingsToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String ->
            if (i % 2 == 0) "Stack([Tag(\"t\"), Card([$inner], \"sunk\")], \"row\")"
            else "Card([CardHeader(\"h\"), $inner, Callout(\"info\", \"c\", \"d\")], \"card\", \"row\", \"s\", \"center\", \"between\", true)"
        })

    @Test
    fun cardsToTheCoresMaximumAreDrawnWithAWrapperInALazyList() =
        drawsTheDeepest(card, ElementDrawing(wrapper = { _, content -> Box { content() } }), lazy = true, cardsAbove = { it })
}
