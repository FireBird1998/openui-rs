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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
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

    private fun drawsTheDeepest(
        level: (Int, String) -> String,
        drawing: ElementDrawing = ElementDrawing(),
        lazy: Boolean = false,
    ) {
        val depth = coreMaximum(level)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(program(depth, level)) }
        assertFalse("at the core's maximum ($depth) nothing is cut", live.depthLimited)
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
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
        compose.onNodeWithText("deepest", useUnmergedTree = true).assertExists()
    }

    private val card = { _: Int, inner: String -> "Card([$inner])" }
    private val stack = { _: Int, inner: String -> "Stack([$inner])" }

    @Test
    fun cardsNestedToTheCoresMaximumAreDrawn() = drawsTheDeepest(card)

    @Test
    fun stacksNestedToTheCoresMaximumAreDrawn() = drawsTheDeepest(stack)

    @Test
    fun cardsAndStacksInTurnToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String -> if (i % 2 == 0) "Stack([$inner])" else "Card([$inner])" })

    @Test
    fun rowsOfCardsAndSiblingsToTheCoresMaximumAreDrawn() =
        drawsTheDeepest(level = { i: Int, inner: String ->
            if (i % 2 == 0) "Stack([Tag(\"t\"), Card([$inner], \"sunk\")], \"row\")"
            else "Card([CardHeader(\"h\"), $inner, Callout(\"info\", \"c\", \"d\")], \"card\", \"row\", \"s\", \"center\", \"between\", true)"
        })

    @Test
    fun cardsToTheCoresMaximumAreDrawnWithAWrapperInALazyList() =
        drawsTheDeepest(card, ElementDrawing(wrapper = { _, content -> Box { content() } }), lazy = true)
}
