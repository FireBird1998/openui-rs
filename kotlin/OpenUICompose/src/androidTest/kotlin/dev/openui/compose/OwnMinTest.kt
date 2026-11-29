package dev.openui.compose

import android.content.Context
import android.graphics.Typeface
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A font that loads only when its gate opens, as a downloadable one can arrive late: then it is monospace. */
private class LateFont(val gate: CompletableDeferred<Unit>) : AndroidFont(FontLoadingStrategy.Async, LateLoader, FontVariation.Settings()) {
    override val weight: FontWeight = FontWeight.Normal
    override val style: FontStyle = FontStyle.Normal
}

private object LateLoader : AndroidFont.TypefaceLoader {
    override fun loadBlocking(context: Context, font: AndroidFont): Typeface? = null
    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface {
        Log.i("OpenUICompose", "OwnMinTest late font: loading")
        (font as LateFont).gate.await()
        Log.i("OpenUICompose", "OwnMinTest late font: loaded")
        return Typeface.MONOSPACE
    }
}

/**
 * What OwnMin keeps (#262 round 5): one tree and one set of the inputs text
 * is measured with, never the drawing's identity. A font that loads late
 * clears it, so behind a wrapper the words still have their unwrapped widths;
 * a tree streamed in chunks keeps only the current tree; a drawing made anew
 * on every composition computes nothing again. And every container, each
 * wrapper: every word keeps its minimum and draws its ink.
 */
@RunWith(AndroidJUnit4::class)
class OwnMinTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    private fun live(source: String): LiveProgram {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(source) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        return live
    }

    /** [word]'s two nodes, the wrapped tree's (drawn first, above) and the unwrapped one's. */
    private fun pair(word: String): Pair<DrawnText, DrawnText> {
        val all = compose.drawnTexts(word).sortedBy { it.rect.top }
        assertEquals("$word is drawn twice", 2, all.size)
        return all[0] to all[1]
    }

    /**
     * Whether the part of [drawn] on the screen lies wholly inside a Card
     * right of the first Card of its row: under that Card's opaque surface
     * (tree 1's hidden-ink case, README, until #317 removes the default
     * Card's surface). On a 320x640 screen the monospace Charleston is laid
     * out from x 271 to 376 px and the screen's right edge is at 320 px: its
     * part from 271 to 320 is under the second Card (166 to 320), the part
     * from 320 to 376 past the edge, where no screenshot reaches.
     */
    private fun whollyUnderTheNextCard(drawn: DrawnText): Boolean {
        val window = compose.onRoot().fetchSemanticsNode().size
        val seen = drawn.rect.intersect(androidx.compose.ui.geometry.Rect(0f, 0f, window.width.toFloat(), window.height.toFloat()))
        if (seen.width <= 0f || seen.height <= 0f) return false
        val cards = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.unclippedBoundsInRoot() }
        val row = cards.filter { it.top <= seen.top && seen.bottom <= it.bottom }
        val first = row.minOfOrNull { it.left } ?: return false
        return row.any { it.left > first && it.left <= seen.left && seen.right <= it.right }
    }

    /**
     * Tree 1 in a font that loads late, wrapped and unwrapped one above the
     * other: before the load the wrapped words have the fallback font's
     * widths, after it the loaded font's, the same as unwrapped, with at
     * least 90% of the unwrapped ink, and every word drawing ink.
     */
    @Test
    fun aFontThatLoadsLateGivesTheWrappedWordsTheirNewWidths() {
        val gate = CompletableDeferred<Unit>()
        val family = FontFamily(LateFont(gate) as Font)
        val wrapped = live(tree1)
        val plain = live(tree1)
        // Frames by hand: Compose gives up on an async font after a while, and
        // a test clock that skips ahead through pending waits would give up at once.
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = Typography()
            MaterialTheme(colorScheme = lightColorScheme(), typography = base.copy(bodyLarge = base.bodyLarge.copy(fontFamily = family))) {
                Surface {
                    Column {
                        CompositionLocalProvider(LocalElementDrawing provides boxWrapper) { ElementView(wrapped) }
                        ElementView(plain)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        // Boxes only before the load: Compose waits a limited time for an
        // async font, so the gate opens as soon as they are read.
        fun boxes(word: String): Pair<Int, Int> {
            val all = compose.onAllNodesWithText(word, useUnmergedTree = true).fetchSemanticsNodes().sortedBy { it.unclippedBoundsInRoot().top }
            assertEquals("$word is drawn twice", 2, all.size)
            return all[0].layoutInfo.width to all[1].layoutInfo.width
        }
        val before = tree1Row.map { word ->
            val (w, u) = boxes(word)
            Log.i("OpenUICompose", "OwnMinTest late font before the load: $word wrapped $w, unwrapped $u")
            assertEquals("before the load: $word wrapped as unwrapped", u, w)
            w
        }
        fun same(when_: String): List<Int> = tree1Row.map { word ->
            val (w, u) = pair(word)
            Log.i("OpenUICompose", "OwnMinTest late font $when_: $w | $u")
            assertEquals("$when_: $word wrapped as unwrapped", u.box, w.box)
            assertTrue("$when_: $word's ink as unwrapped", w.ink * 10 >= u.ink * 9)
            // And drawn: in the monospace font Charleston can spill wholly
            // under the next Card's opaque surface (the hidden-ink case,
            // README), wrapped or not; its ink is asked for again when #317
            // removes the default Card's surface.
            for ((which, drawn) in listOf("wrapped" to w, "unwrapped" to u)) {
                val hidden = word == "Charleston" && whollyUnderTheNextCard(drawn)
                if (!hidden) assertTrue("$when_: $word $which draws ink: $drawn", drawn.ink > 0)
            }
            w.box
        }
        val clears = OwnMinProbe.clears
        gate.complete(Unit)
        var polls = 0
        assertTrue("the font loads", compose.framesUntil {
            val widths = compose.onAllNodesWithText("Alphabetical", useUnmergedTree = true).fetchSemanticsNodes().map { it.layoutInfo.width }
            if (polls++ % 100 == 0) Log.i("OpenUICompose", "OwnMinTest late font: waiting, Alphabetical $widths")
            widths.all { it != before[0] }
        })
        val after = same("after the load")
        assertTrue("the loaded font is wider: $before -> $after", after.zip(before).all { (a, b) -> a > b })
        assertTrue("the cache was cleared for it", OwnMinProbe.clears > clears)
    }

    /** Tree 1, wrapped, with its last word streamed in 50 chunks: each chunk works out the 8 elements of its tree, and the cache holds those 8 only. */
    @Test
    fun aTreeStreamedInChunksKeepsOnlyTheCurrentTree() {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                CompositionLocalProvider(LocalElementDrawing provides boxWrapper) { Surface { ElementView(live) } }
            }
        }
        val counts = ArrayList<String>()
        for (chunk in 1..50) {
            val before = OwnMinProbe.computed
            compose.onMain { live.show(tree1.replace("TextContent(\"x\")", "TextContent(\"x${"y".repeat(chunk)}\")")) }
            compose.waitForIdle()
            val computed = OwnMinProbe.computed - before
            counts += "$chunk:+$computed/c${OwnMinProbe.cacheSize}"
            assertEquals("chunk $chunk works out its tree's 8 elements once", 8, computed)
            assertEquals("chunk $chunk keeps its tree's 8 only", 8, OwnMinProbe.cacheSize)
        }
        Log.i("OpenUICompose", "OwnMinTest streamed: $counts")
    }

    /** A drawing made anew in every composition (an app's inline `provides ElementDrawing(...)`): 50 recompositions work nothing out again and make no new OwnMin. */
    @Test
    fun aDrawingMadeAnewOnEveryCompositionComputesNothingAgain() {
        val live = live(tree1)
        var tick by mutableIntStateOf(0)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                val seen = tick
                CompositionLocalProvider(LocalElementDrawing provides ElementDrawing(wrapper = { _, content -> Box { content() } })) {
                    Surface(Modifier.testTag("t$seen")) { ElementView(live) }
                }
            }
        }
        compose.waitForIdle()
        val computed = OwnMinProbe.computed
        val instances = OwnMinProbe.instances
        repeat(50) {
            tick++
            compose.waitForIdle()
        }
        Log.i("OpenUICompose", "OwnMinTest inline drawing: +${OwnMinProbe.computed - computed} computed, +${OwnMinProbe.instances - instances} instances")
        assertEquals("nothing worked out again", computed, OwnMinProbe.computed)
        assertEquals("no new OwnMin", instances, OwnMinProbe.instances)
        assertTrue("still drawn", compose.onAllNodesWithText("Charleston", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }

    /**
     * Every container this library lays elements out in (a stretched column,
     * a row, a wrapping row, a centred column, a Card, a row Card, a clear
     * Card, and the root; CardHeader's, Callout's and Tag's own texts too),
     * behind each wrapper: every word keeps at least its minimum width and at
     * least 90% of its ink unwrapped.
     */
    @Test
    fun everyContainerBehindEveryWrapperKeepsEachWordsMinimumAndInk() {
        val source = """
            root = Stack([
              Stack([TextContent("Alpha"), TextContent("Bravo")]),
              Stack([TextContent("Charlie"), TextContent("Delta")], "row"),
              Stack([TextContent("Echo"), TextContent("Foxtrot")], "row", "m", "start", "start", true),
              Stack([TextContent("Golf")], "column", "m", "center"),
              Card([TextContent("Hotel")]),
              Card([TextContent("India"), TextContent("Juliet")], "card", "row"),
              Card([TextContent("Kilo")], "clear"),
              CardHeader("Lima", "Mike"),
              Callout("info", "November", "Oscar"),
              Tag("Papa"),
              TextContent("Quebec")
            ])
        """.trimIndent()
        val words = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf", "Hotel", "India", "Juliet", "Kilo", "Lima", "Mike", "November", "Oscar", "Papa", "Quebec")
        var drawing by mutableStateOf(ElementDrawing())
        val live = live(source)
        var mins = emptyMap<String, Int>()
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val t = MaterialTheme.typography
                mins = words.associateWith { word ->
                    val style = when (word) {
                        "Lima" -> t.titleMedium
                        "Mike", "Oscar" -> t.bodyMedium
                        "November" -> t.titleSmall
                        "Papa" -> t.labelMedium
                        else -> t.bodyLarge
                    }
                    kotlin.math.ceil(measurer.measure(word, style).multiParagraph.minIntrinsicWidth).toInt()
                }
                CompositionLocalProvider(LocalElementDrawing provides drawing) {
                    Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
                }
            }
        }
        compose.waitForIdle()
        val unwrapped = words.associateWith { compose.drawnText(it) }
        for ((name, wrapper) in listOf("Box" to boxWrapper, "BoxWithConstraints" to withConstraintsWrapper, "LazyRow" to lazyRowAroundTexts)) {
            drawing = wrapper
            compose.waitForIdle()
            val wrapped = words.associateWith { compose.drawnText(it) }
            Log.i("OpenUICompose", "OwnMinTest every container $name: ${wrapped.values}")
            for (word in words) {
                val u = unwrapped.getValue(word)
                val w = wrapped.getValue(word)
                // A Tag shrinks and cuts its label: it has no minimum.
                if (word != "Papa") assertTrue("$name: $word keeps its minimum ${mins[word]}: $w", w.box >= mins.getValue(word))
                assertTrue("$name: $word has ink unwrapped: $u", u.ink > 0)
                assertTrue("$name: $word's ink is at least 90% of unwrapped ($u): $w", w.ink * 10 >= u.ink * 9)
            }
        }
    }
}
