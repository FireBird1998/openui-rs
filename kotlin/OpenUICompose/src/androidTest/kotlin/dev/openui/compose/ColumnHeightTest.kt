package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
    private var started = false
    private var lineHeight = 0

    /** Draws [source] with [using] in a 300 dp host that doesn't scroll; the host is tagged "host". */
    private fun draw(source: String, using: ElementDrawing) {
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
                                Box(Modifier.fillMaxWidth().height(300.dp).testTag("host")) {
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
        val itemHeight = with(compose.density) { 40.dp.roundToPx() }
        for ((place, source, component) in places) {
            draw(source, appComponent(component))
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
            val count = Constraints.fitPrioritizingHeight(0, 0, 0, tallestInline).maxHeight / buttonHeight + 3
            Column(Modifier.testTag("app")) { repeat(count) { Button(onClick = {}, Modifier.testTag("button$it")) { Text("Button $it") } } }
        }
        draw("root = Stack([TextContent(\"app\"), TextContent(\"after\")])", appComponent(buttons))
        val app = compose.onNodeWithTag("app", useUnmergedTree = true).fetchSemanticsNode()
        val width = app.layoutInfo.width
        val bound = Constraints.fitPrioritizingHeight(0, width, 0, tallestInline).maxHeight
        Log.i("OpenUICompose", "ColumnHeightTest tall app Column: ${app.layoutInfo.height} px at width $width, bound $bound")
        assertEquals("laid out at the bound", bound, app.layoutInfo.height)
        val after = compose.drawnText("after")
        val gap = with(compose.density) { 12.dp.roundToPx() }
        assertEquals("the next text after the bound", app.unclippedBoundsInRoot().top + bound + gap, after.rect.top, 0.5f)
        assertTrue("its first button is drawn", inkOf { compose.onNodeWithTag("button0", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot() } > 0)
    }
}
