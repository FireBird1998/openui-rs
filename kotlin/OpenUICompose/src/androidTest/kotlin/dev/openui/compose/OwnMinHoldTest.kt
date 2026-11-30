package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A long text while its worker is held back (#442): behind an app's wrapper
 * OwnMin, and unwrapped the long text itself, answers the last minimum its
 * worker found for the inputs the width depends on now (font, size, letter
 * spacing), never 0 or another font's when one is known.
 * Each test draws the long text in a row after a word wider than the window,
 * so it is given exactly the minimum OwnMin answers and no more: the box it
 * is drawn in is that answer.
 */
@RunWith(AndroidJUnit4::class)
class OwnMinHoldTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()
    private val found = CopyOnWriteArrayList<Int>()

    @After
    fun dispose() {
        LongTextProbe.minFound = null
        LongTextProbe.beforeMinimum = null
        LongTextProbe.beforeLayout = null
        LongTextProbe.laidOut = null
        shown.forEach(LiveProgram::dispose)
    }

    /** Words of 2 to 5 letters, more than 4,096 units, then [word]: a long text whose minimum is [word]'s. */
    private fun longWords(word: String): String {
        val text = StringBuilder()
        var i = 0
        while (text.length < 6_000) {
            text.append(listOf("ab", "word", "lines", "and")[i % 4]).append(' ')
            i++
        }
        return text.append(word).toString()
    }

    private val text = longWords("Pneumonoultramicroscopicsilicovolcanoconiosis")

    /** The long text, behind a Box ([wrapped]) or not, after a word wider than the window, its body style [body] of the default one. */
    private fun draw(wrapped: Boolean = true, body: (TextStyle) -> TextStyle) {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = Stack([TextContent(\"${"W".repeat(60)}\"), TextContent(\"$text\")], \"row\")") }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        LongTextProbe.minFound = { min, _ -> found.add(min) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = Typography()
            MaterialTheme(colorScheme = lightColorScheme(), typography = base.copy(bodyLarge = body(base.bodyLarge))) {
                CompositionLocalProvider(LocalElementDrawing provides if (wrapped) boxWrapper else ElementDrawing()) {
                    Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
                }
            }
        }
    }

    /** The width the long text is drawn at; null when it is not drawn. */
    private fun box(): Int? = compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().singleOrNull()?.layoutInfo?.width

    /** Five frames, the box after each. */
    private fun fiveFrames(): List<Int?> = List(5) {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        box()
    }

    /**
     * Only the line height changed (doubled), while the worker is held back:
     * the width depends on none of it, so OwnMin answers the minimum already
     * found in every frame, not 0; and the worker, once let go, finds that
     * same minimum.
     */
    @Test
    fun aLineHeightChangeKeepsTheMinimumFoundWhileTheWorkerIsHeld() {
        var tall by mutableStateOf(false)
        draw { if (tall) it.copy(lineHeight = it.lineHeight * 2) else it }
        assertTrue("drawn at its minimum", compose.framesUntil { found.isNotEmpty() && box() == found.last() })
        val known = found.last()
        assertTrue("a minimum is known: $known", known > 0)
        val release = CountDownLatch(1)
        LongTextProbe.beforeMinimum = { release.await(30, TimeUnit.SECONDS) }
        val boxes: List<Int?>
        try {
            tall = true
            boxes = fiveFrames()
        } finally {
            release.countDown()
            LongTextProbe.beforeMinimum = null
        }
        Log.i("OpenUICompose", "OwnMinHoldTest line height: known minimum $known, boxes while held $boxes")
        for ((frame, b) in boxes.withIndex()) {
            assertEquals("frame $frame, worker held after a line height change: the known minimum, never 0: $boxes", known, b)
        }
        val before = found.size
        assertTrue("the worker finds the minimum again", compose.framesUntil { found.size > before })
        assertEquals("the line height changes no minimum", known, found.last())
        assertTrue("still drawn at it", compose.framesUntil { box() == known })
    }

    /**
     * Font A, then B (monospace) published while the layout drawn is still
     * A's (the worker held before laying B out), then A again with the worker
     * held: OwnMin answers A's minimum, found before, in every frame, never 0
     * and never B's; once let go, the text is drawn at A's minimum.
     */
    @Test
    fun aFontSwitchedAwayAndBackKeepsTheMinimumFoundInTheFirstFont() {
        var mono by mutableStateOf(false)
        draw { if (mono) it.copy(fontFamily = FontFamily.Monospace) else it }
        assertTrue("drawn at its minimum in A", compose.framesUntil { found.isNotEmpty() && box() == found.last() })
        val a = found.last()
        assertTrue("A's minimum is known: $a", a > 0)
        val release = CountDownLatch(1)
        val boxes: List<Int?>
        val b: Int
        try {
            // B's minimum is published and given; its layout is held, so the layout drawn stays A's.
            LongTextProbe.beforeLayout = { release.await(30, TimeUnit.SECONDS) }
            val before = found.size
            mono = true
            assertTrue("B's minimum published and given", compose.framesUntil { found.size > before && box() == found.last() })
            b = found.last()
            assertNotEquals("A and B have different minimums, so the test tells them apart", a, b)
            LongTextProbe.beforeMinimum = { release.await(30, TimeUnit.SECONDS) }
            mono = false
            boxes = fiveFrames()
        } finally {
            release.countDown()
            LongTextProbe.beforeLayout = null
            LongTextProbe.beforeMinimum = null
        }
        Log.i("OpenUICompose", "OwnMinHoldTest A to B to A: A's minimum $a, B's $b, boxes back in A while held $boxes")
        for ((frame, box) in boxes.withIndex()) {
            assertEquals("frame $frame, back in A, worker held: A's known minimum, never 0 or B's ($b): $boxes", a, box)
        }
        assertTrue("drawn at A's minimum once let go", compose.framesUntil { found.last() == a && box() == a })
    }

    /**
     * Unwrapped, the long text answers its container itself: font A, then B
     * (monospace) found and laid out, so the layout drawn is B's, then A
     * again with the worker held. Every held frame answers A's minimum,
     * found before, never B's (the last layout's) or 0; once let go, the
     * text is drawn at A's minimum.
     */
    @Test
    fun unwrappedAFontSwitchedAwayAndBackKeepsTheMinimumFoundInTheFirstFont() {
        var mono by mutableStateOf(false)
        val widths = CopyOnWriteArrayList<Int>()
        LongTextProbe.laidOut = { _, pieces -> widths.add(pieces.first().layout.width) }
        draw(wrapped = false) { if (mono) it.copy(fontFamily = FontFamily.Monospace) else it }
        assertTrue("drawn at its minimum in A", compose.framesUntil { found.isNotEmpty() && box() == found.last() })
        val a = found.last()
        assertTrue("A's minimum is known: $a", a > 0)
        val before = found.size
        mono = true
        assertTrue("B's minimum found, given and laid out", compose.framesUntil { found.size > before && box() == found.last() && widths.lastOrNull() == found.last() })
        val b = found.last()
        assertNotEquals("A and B have different minimums, so the test tells them apart", a, b)
        val release = CountDownLatch(1)
        LongTextProbe.beforeMinimum = { release.await(30, TimeUnit.SECONDS) }
        val boxes: List<Int?>
        try {
            mono = false
            boxes = fiveFrames()
        } finally {
            release.countDown()
            LongTextProbe.beforeMinimum = null
        }
        Log.i("OpenUICompose", "OwnMinHoldTest unwrapped A to B to A: A's minimum $a, B's $b, boxes back in A while held $boxes")
        for ((frame, box) in boxes.withIndex()) {
            assertEquals("frame $frame, unwrapped, back in A, worker held: A's known minimum, never 0 or B's ($b): $boxes", a, box)
        }
        assertTrue("drawn at A's minimum once let go", compose.framesUntil { found.last() == a && box() == a })
    }
}
