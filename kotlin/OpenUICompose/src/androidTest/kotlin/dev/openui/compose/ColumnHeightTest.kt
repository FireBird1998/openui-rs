package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A column never gives its child less than its content height (CSS Flexbox
 * section 4.5, `min-height: auto` along a column's main axis; #262 round 5),
 * in a host that doesn't scroll: a column of Cards is drawn whole past the
 * host's bottom, visibly, and an app's component the library can't ask its
 * height (a LazyColumn) is given a bound, never squeezed to the room left and
 * never an unbounded height (which Compose refuses for a vertical scroller).
 * Read from unclipped bounds and ink; the drawing is moved by placement only
 * to bring each part into the window.
 */
@RunWith(AndroidJUnit4::class)
class ColumnHeightTest {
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
    /** The host's height: 300 dp, or null for the whole window (still not scrolling). */
    private var hostHeight by mutableStateOf<androidx.compose.ui.unit.Dp?>(300.dp)
    private var started = false
    private var lineHeight = 0

    /** Draws [source] with [using] in a host that doesn't scroll, 300 dp tall unless [height] says (null: the whole window); the host is tagged "host". */
    private fun draw(source: String, using: ElementDrawing, height: androidx.compose.ui.unit.Dp? = 300.dp) {
        hostHeight = height
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(source) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        drawing = using
        shift = IntOffset.Zero
        current = live
        if (!started) {
            started = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    lineHeight = rememberTextMeasurer().measure("One", MaterialTheme.typography.bodyLarge).size.height
                    CompositionLocalProvider(LocalElementDrawing provides drawing) {
                        Surface(Modifier.fillMaxSize()) {
                            // A Box between: a Surface passes its own minimum size on to its content.
                            Box {
                                val tall = hostHeight
                                Box(Modifier.fillMaxWidth().then(if (tall != null) Modifier.height(tall) else Modifier.fillMaxHeight()).testTag("host")) {
                                    val now = current
                                    if (now != null) key(now) { Box(Modifier.offset { shift }) { ElementView(now) } }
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

    /** [rect]'s ink, after moving the drawing so its top is at the host's top. */
    private fun inkOf(read: () -> androidx.compose.ui.geometry.Rect): Int {
        shift = IntOffset.Zero
        compose.waitForIdle()
        val rect = read()
        shift = IntOffset(0, -(rect.top - hostTop()).toInt())
        compose.waitForIdle()
        val ink = compose.inkIn(read())
        shift = IntOffset.Zero
        compose.waitForIdle()
        return ink
    }

    private val six = listOf("One", "Two", "Three", "Four", "Five", "Six")

    /** Six Cards in a 300 dp host: every word one line tall, with its ink, the later ones past the host's bottom. */
    @Test
    fun sixCardsInAHostThatDoesNotScrollAreEachAsTallAsTheirText() {
        val source = "root = Stack([${six.joinToString(", ") { "Card([TextContent(\"$it\")])" }}])"
        for ((name, wrapper) in listOf("unwrapped" to ElementDrawing(), "Box" to boxWrapper)) {
            draw(source, wrapper)
            val words = six.map { word -> word to compose.drawnText(word) }
            Log.i("OpenUICompose", "ColumnHeightTest six Cards $name: ${words.map { it.second }}")
            for ((word, drawn) in words) {
                assertEquals("$name: $word is one line tall: $drawn", lineHeight.toFloat(), drawn.rect.height, 0.5f)
                assertTrue("$name: $word's ink is drawn", inkOf { compose.drawnText(word).rect } > 0)
            }
            val tops = words.map { it.second.rect.top }
            assertEquals("$name: in order, none on another", tops.sorted(), tops)
        }
    }

    /** An app's LazyColumn of twelve 40 dp boxes, black. */
    private val lazyColumn: @Composable () -> Unit = {
        LazyColumn(Modifier.testTag("app")) {
            items(12) { Box(Modifier.size(60.dp, 40.dp).background(Color.Black).testTag("item")) }
        }
    }

    /** The same in an app's Column under a heading. */
    private val columnOfLazyColumn: @Composable () -> Unit = {
        Column { Text("heading"); lazyColumn() }
    }

    private fun appComponent(component: @Composable () -> Unit) = ElementDrawing(component = { e ->
        if (e.typeName == "TextContent" && (e.prop("text") as? PropValue.Scalar)?.json == JsonPrimitive("app")) component else null
    })

    /**
     * An app's LazyColumn at the root, in a Stack and in a Card after a line
     * of text, and inside an app's Column in a Stack, in a 300 dp host that
     * doesn't scroll: drawn whole, every item laid out at its 40 dp with its
     * ink, past the host's bottom; never squeezed to the room left (which
     * would leave its last items unlaid), never given an unbounded height
     * (which Compose refuses: "Vertically scrollable component was measured
     * with an infinity maximum height constraints").
     */
    @Test
    fun anAppsLazyColumnIsDrawnWholeAtTheRootInAStackInACardAndInAnAppsColumn() {
        val places = listOf(
            Triple("the root", "root = TextContent(\"app\")", lazyColumn),
            Triple("a Stack", "root = Stack([TextContent(\"before\"), TextContent(\"app\")])", lazyColumn),
            Triple("a Card", "root = Card([TextContent(\"before\"), TextContent(\"app\")])", lazyColumn),
            Triple("an app's Column in a Stack", "root = Stack([TextContent(\"before\"), TextContent(\"app\")])", columnOfLazyColumn),
        )
        checkLazyColumns(places, 300.dp)
    }

    /**
     * An app's LazyColumn as the only item of a Card, of a Stack, and of a
     * Card in a Stack, in a 300 dp host and in the whole window (neither
     * scrolls): no crash, and every item is shown, 40 dp tall, with its ink.
     */
    @Test
    fun anAppsLazyColumnInsideACardAndInsideAStackDoesNotCrashAndShowsItsItems() {
        val places = listOf(
            Triple("a Card", "root = Card([TextContent(\"app\")])", lazyColumn),
            Triple("a Stack", "root = Stack([TextContent(\"app\")])", lazyColumn),
            Triple("a Card in a Stack", "root = Stack([Card([TextContent(\"app\")])])", lazyColumn),
        )
        checkLazyColumns(places, 300.dp)
        checkLazyColumns(places, null)
    }

    private fun checkLazyColumns(places: List<Triple<String, String, @Composable () -> Unit>>, height: androidx.compose.ui.unit.Dp?) {
        val itemHeight = with(compose.density) { 40.dp.roundToPx() }
        for ((at, source, component) in places) {
            val place = "$at, host ${height ?: "the window"}"
            draw(source, appComponent(component), height)
            val items = compose.onAllNodesWithTag("item", useUnmergedTree = true).fetchSemanticsNodes()
            Log.i("OpenUICompose", "ColumnHeightTest LazyColumn in $place: ${items.size} items laid out, list ${compose.onNodeWithTag("app", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()}")
            assertEquals("in $place: every item is laid out", 12, items.size)
            items.forEachIndexed { i, item ->
                assertEquals("in $place: item $i is 40 dp tall", itemHeight, item.layoutInfo.height)
            }
            for (i in 0 until 12) {
                val ink = inkOf { compose.onAllNodesWithTag("item", useUnmergedTree = true).fetchSemanticsNodes()[i].unclippedBoundsInRoot() }
                assertTrue("in $place: item $i's ink is drawn", ink > 0)
            }
        }
    }

    /**
     * An app's Column of buttons taller than the bound a column gives an
     * app's component (the tallest Compose's Constraints hold at its width;
     * README, "Limits"), in a Stack in a 300 dp host: laid out at exactly that
     * bound, never a crash, its first button drawn, and the text after it
     * placed after the bound.
     */
    @Test
    fun anAppsColumnTallerThanTheBoundIsLaidOutAtTheBound() {
        val buttonHeight = with(compose.density) { 40.dp.roundToPx() }
        val buttons: @Composable () -> Unit = {
            // More buttons than the tallest any width's bound can be: Constraints hold most height at width 0.
            val count = Constraints.fitPrioritizingHeight(0, 0, 0, Constraints.Infinity - 1).maxHeight / buttonHeight + 3
            Column(Modifier.testTag("app")) { repeat(count) { Button(onClick = {}, Modifier.testTag("button$it")) { Text("Button $it") } } }
        }
        draw("root = Stack([TextContent(\"app\"), TextContent(\"after\")])", appComponent(buttons))
        val app = compose.onNodeWithTag("app", useUnmergedTree = true).fetchSemanticsNode()
        val width = app.layoutInfo.width
        val bound = tallestBound(width)
        Log.i("OpenUICompose", "ColumnHeightTest tall app Column: ${app.layoutInfo.height} px at width $width, bound $bound")
        assertEquals("laid out at the bound", bound, app.layoutInfo.height)
        val after = compose.drawnText("after")
        val gap = with(compose.density) { 12.dp.roundToPx() }
        assertEquals("the next text after the bound", app.unclippedBoundsInRoot().top + bound + gap, after.rect.top, 0.5f)
        assertTrue("its first button is drawn", inkOf { compose.onNodeWithTag("button0", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot() } > 0)
    }

    /**
     * The bound a column gives its items in a host that doesn't scroll is
     * Compose's own capacity, not a number of ours: at each width,
     * `Constraints` hold a maximum height of exactly [tallestBound] and
     * refuse one pixel more. At the window's width it is 262,142 px (2^18 - 2,
     * the 18 bits `Constraints` leave a height beside a width under 8,191 px).
     */
    @Test
    fun theBoundIsTheTallestHeightComposesConstraintsHoldAtTheWidth() {
        val window = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.widthPixels
        val bounds = listOf(0, 1, window, 8_190, 8_191, 32_767, 65_535).map { width ->
            val bound = tallestBound(width)
            assertEquals("at width $width it holds the bound", bound, Constraints(0, width, 0, bound).maxHeight)
            org.junit.Assert.assertThrows("at width $width it refuses one pixel more", IllegalArgumentException::class.java) {
                Constraints(0, width, 0, bound + 1)
            }
            width to bound
        }
        Log.i("OpenUICompose", "ColumnHeightTest bounds by width: $bounds")
    }

    /**
     * A row at the root, in the whole window (a host that doesn't scroll),
     * holding one word of 2,000 W's: its minimum width (tens of thousands of
     * pixels) is wider than `Constraints` can hold beside the column's bound
     * (262,142 px needs 18 bits, which leaves a width 13: under 8,191 px), so
     * a row that built its child's constraints by hand from the two threw
     * "Can't represent a width of ... and height of ...". Not a crash: the
     * word is laid out at its minimum width, one line tall, spilling past the
     * window's right edge, and the part on the screen draws its ink.
     */
    @Test
    fun aRowHoldingAWordWiderThanConstraintsHoldBesideTheBoundIsDrawn() {
        val word = "W".repeat(2_000)
        var min = 0
        draw("root = Stack([TextContent(\"$word\")], \"row\")", ElementDrawing(), null)
        val drawn = compose.drawnText(word)
        compose.runOnUiThread {
            val measurer = androidx.compose.ui.text.TextMeasurer(
                androidx.compose.ui.text.font.createFontFamilyResolver(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext),
                compose.density,
                androidx.compose.ui.unit.LayoutDirection.Ltr,
            )
            min = kotlin.math.ceil(measurer.measure(word, androidx.compose.material3.Typography().bodyLarge).multiParagraph.minIntrinsicWidth).toInt()
        }
        val window = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.widthPixels
        Log.i("OpenUICompose", "ColumnHeightTest word wider than Constraints hold: min $min, window $window, $drawn")
        assertTrue("wider than Constraints hold beside the bound: $min", min >= 8_191)
        assertTrue("laid out at its minimum width: $drawn", drawn.box >= min && drawn.rect.width >= min)
        assertEquals("one line tall: $drawn", lineHeight.toFloat(), drawn.rect.height, 0.5f)
        assertTrue("the part on the screen draws its ink: $drawn", drawn.ink > 0)
    }

    /**
     * A long text (over 4,096 units, drawn by its own layer) almost as tall
     * as the bound a column gives it, in a Stack in a 300 dp host: laid out
     * within 40 lines of 262,142 px, its first and its last line drawn with
     * ink, and the text after it placed after it.
     */
    @Test
    fun aLongTextAtTheBoundsHeightDrawsItsFirstAndLastLines() {
        draw("root = TextContent(\"probe\")", ElementDrawing())
        val window = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.widthPixels
        val bound = tallestBound(window)
        val count = bound / lineHeight - 20
        val text = (0 until count).joinToString("\\n") { when (it) { 0 -> "first"; count - 1 -> "last"; else -> "x" } }
        val whole = text.replace("\\n", "\n")
        check(whole.length > 4_096) { "a long text" }
        draw("root = Stack([TextContent(\"$text\"), TextContent(\"after\")])", ElementDrawing())
        assertTrue("laid out", compose.framesUntil { compose.onAllNodes(hasWholeText(whole), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() })
        compose.waitForIdle()
        val rect = { compose.onAllNodes(hasWholeText(whole), useUnmergedTree = true).fetchSemanticsNodes().single().unclippedBoundsInRoot() }
        val laid = rect()
        val after = compose.drawnText("after")
        val firstInk = inkOf { rect().let { androidx.compose.ui.geometry.Rect(it.left, it.top, it.right, it.top + lineHeight) } }
        val lastInk = inkOf { rect().let { androidx.compose.ui.geometry.Rect(it.left, it.bottom - 2 * lineHeight, it.right, it.bottom) } }
        Log.i("OpenUICompose", "ColumnHeightTest long text at the bound: $count lines, bound $bound, laid $laid, after ${after.rect}, first ink $firstInk, last ink $lastInk")
        assertTrue("within the bound and within 40 lines of it: $laid", laid.height <= bound && laid.height >= bound - 40 * lineHeight)
        assertTrue("its first line is drawn", firstInk > 0)
        assertTrue("its last line is drawn", lastInk > 0)
        assertTrue("after is after it", after.rect.top >= laid.bottom)
    }
}
