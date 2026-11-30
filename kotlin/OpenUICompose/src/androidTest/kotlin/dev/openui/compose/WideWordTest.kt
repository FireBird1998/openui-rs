package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * One word wider than Compose's `Constraints` can hold a width at all
 * (262,142 px, 2^18 - 2), in a row, which widens a child to its minimum:
 * the row fits the constraints (#262 round 6), so the word is given that
 * width and breaks inside itself onto more lines, where CSS would lay it out
 * on one line and let it spill (the same platform bound as #426's height,
 * sideways; README, Limits). This is the short-text path (a Material `Text`
 * of 4,096 units or fewer): a long text works its minimum out from pieces
 * of at most 2,048 units, each laid out on its own lines. Nothing is cut:
 * every character is laid out, and ink is sampled along every line, each
 * line supplying its own samples.
 */
@RunWith(AndroidJUnit4::class)
class WideWordTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    /** A body text 100 px tall in any density, so 4,000 W's are wider than the bound at every screen size. */
    private val typography: Typography = run {
        val metrics = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val perSp = metrics.displayMetrics.density * metrics.configuration.fontScale
        Typography(bodyLarge = TextStyle(fontSize = (100f / perSp).sp, lineHeight = (130f / perSp).sp))
    }

    private var shift by mutableStateOf(IntOffset.Zero)

    @Test
    fun aWordWiderThanConstraintsHoldBreaksInsideItselfAndInkIsSampledAlongEveryLine() {
        // 4,000 units: a Material Text (4,096 or fewer), so the row's fitted width is what breaks it.
        val word = "W".repeat(4_000)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = Stack([TextContent(\"$word\")], \"row\")") }
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                Surface(Modifier.fillMaxSize()) {
                    // A host that doesn't scroll; the drawing is moved by placement only.
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            layout(placeable.width, placeable.height) { placeable.placeRelative(shift.x, shift.y) }
                        }) { ElementView(live) }
                    }
                }
            }
        }
        compose.waitForIdle()
        val node = compose.onNode(hasWholeText(word), useUnmergedTree = true).fetchSemanticsNode()
        val results = ArrayList<TextLayoutResult>()
        compose.runOnIdle { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) }
        val text = results.single()
        val widest = Constraints.fitPrioritizingWidth(0, Int.MAX_VALUE - 1, 0, 0).maxWidth
        val wordWidth = text.multiParagraph.maxIntrinsicWidth
        Log.i("OpenUICompose", "WideWordTest: box ${node.layoutInfo.width}, bound $widest, word ${wordWidth.toInt()} px, ${text.lineCount} lines, last line end ${text.getLineEnd(text.lineCount - 1)}")
        assertEquals("the widest width Constraints hold", 262_142, widest)
        assertTrue("the word is wider than that: $wordWidth", wordWidth > widest)
        assertEquals("given that width", widest, node.layoutInfo.width)
        assertTrue("so it breaks inside itself: ${text.lineCount} lines", text.lineCount >= 2)
        assertEquals("every character is laid out", word.length, text.getLineEnd(text.lineCount - 1))
        for (line in 0 until text.lineCount) {
            assertTrue("line $line is within the box", text.getLineRight(line) <= widest + 0.5f)
        }

        val screen = compose.onRoot().fetchSemanticsNode().size
        val checked = ArrayList<Int>()
        val blank = ArrayList<String>()
        val perLine = IntArray(text.lineCount)
        for (line in 0 until text.lineCount) {
            val first = text.getLineStart(line)
            val last = text.getLineEnd(line) - 1
            val left = text.getBoundingBox(first).left
            val right = text.getBoundingBox(last).right
            val windows = 25
            for (k in 0..windows) {
                // Windows the screen's width, from the line's start to its end.
                val x0 = left + (right - left - screen.width).coerceAtLeast(0f) * k / windows
                shift = IntOffset(-x0.toInt(), -text.getLineTop(line).toInt())
                compose.waitForIdle()
                val origin = compose.onNode(hasWholeText(word), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot().topLeft
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                // Every character whose box lies wholly on the screen in this window.
                var i = first + ((x0 - left) / (text.getBoundingBox(first).width)).toInt().coerceAtLeast(0) - 1
                i = i.coerceIn(first, last)
                while (i <= last) {
                    val box = text.getBoundingBox(i).translate(origin)
                    if (box.left >= screen.width) break
                    if (box.left >= 0f && box.right <= screen.width && box.top >= 0f && box.bottom <= screen.height) {
                        val ink = darkIn(bitmap, box)
                        checked += ink
                        perLine[line]++
                        if (ink == 0) blank += "line $line char $i at $box"
                    }
                    i++
                }
            }
        }
        shift = IntOffset.Zero
        compose.waitForIdle()
        Log.i("OpenUICompose", "WideWordTest: ${checked.size} characters sampled, by line ${perLine.toList()}, ink per character min ${checked.minOrNull()} max ${checked.maxOrNull()}, blank ${blank.size}")
        // Each line supplies its own samples: at least one character in each of its 26 windows.
        for (line in 0 until text.lineCount) assertTrue("line $line sampled in each of its 26 windows: ${perLine.toList()}", perLine[line] >= 26)
        assertTrue("every character sampled draws its ink; blank: ${blank.take(10)}", blank.isEmpty())
    }

    /**
     * A host that asks the drawing for its minimum width
     * (`Modifier.width(IntrinsicSize.Min)`) around the same wide word:
     * Compose turns the reported intrinsic width into `Constraints.fixedWidth`
     * before applying its own bounds, and a word wider than Constraints hold
     * (356,000 px) threw there. The library reports no intrinsic size that
     * Constraints can't hold, so the word is laid out and its ink drawn.
     */
    @Test
    fun aHostAskingTheMinimumWidthOfAWordWiderThanConstraintsHoldGetsItDrawn() {
        val word = "W".repeat(4_000)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = Stack([TextContent(\"$word\")], \"row\")") }
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()) {
                        ElementView(live, Modifier.width(androidx.compose.foundation.layout.IntrinsicSize.Min))
                    }
                }
            }
        }
        compose.waitForIdle()
        val drawn = compose.drawnText(word)
        Log.i("OpenUICompose", "WideWordTest IntrinsicSize.Min: $drawn")
        assertTrue("laid out: $drawn", drawn.rect.width > 0f && drawn.rect.height > 0f)
        assertTrue("its part on the screen draws ink: $drawn", drawn.ink > 0)
    }

    /** Dark pixels (ink on the light surface) inside [area] of [bitmap]. */
    private fun darkIn(bitmap: android.graphics.Bitmap, area: Rect): Int {
        var dark = 0
        for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(bitmap.width)) {
                val c = bitmap.getPixel(x, y)
                val luminance = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
                if (luminance < 0.45 * 255) dark++
            }
        }
        return dark
    }
}
