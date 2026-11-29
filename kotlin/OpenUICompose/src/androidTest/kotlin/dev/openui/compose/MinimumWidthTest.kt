package dev.openui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How a container gives its items their widths where they have a minimum
 * (#262): an app's layout that subcomposes is never asked its intrinsic
 * sizes, and a wrapping row of growing Cards breaks its lines as CSS does.
 */
@RunWith(AndroidJUnit4::class)
class MinimumWidthTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    private var treeWidth = 0
    private var padding = 0
    private var gapS = 0
    private var boxWidth = 0

    private var current by mutableStateOf<LiveProgram?>(null)
    private var drawing by mutableStateOf(ElementDrawing())
    private var started = false

    /** Draws [source] in a scrolling column on a light surface, with [using]; the tree is tagged "tree". */
    private fun draw(source: String, using: ElementDrawing = ElementDrawing()) {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(source) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        drawing = using
        current = live
        if (!started) {
            started = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    with(LocalDensity.current) {
                        padding = 16.dp.roundToPx()
                        gapS = 8.dp.roundToPx()
                        boxWidth = 60.dp.roundToPx()
                    }
                    CompositionLocalProvider(LocalElementDrawing provides drawing) {
                        Surface {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                // A new tree for each program, so nothing of the last is kept.
                                val shownNow = current
                                if (shownNow != null) key(shownNow) { Box(Modifier.testTag("tree")) { ElementView(shownNow) } }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        treeWidth = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode().layoutInfo.width
    }

    // An app's component that subcomposes, drawing a 60 by 20 dp black box.

    private val lazyRow: @Composable () -> Unit = {
        LazyRow(Modifier.testTag("app")) { item { Box(Modifier.size(60.dp, 20.dp).background(Color.Black)) } }
    }
    private val withConstraints: @Composable () -> Unit = {
        BoxWithConstraints(Modifier.testTag("app")) { Box(Modifier.size(60.dp, 20.dp).background(Color.Black)) }
    }

    /**
     * Each place an element can sit in a container this library draws, at
     * the root and in each container that lays out elements (Stack and Card,
     * column stretched and not, row, wrapping row; Tag's icon). CardHeader
     * and Callout lay out only their own texts, never an element, so an app's
     * component can't be in them. The width each is given: the column's
     * when stretched (the tree's, less a Card's padding); otherwise its own
     * content's, 60 dp.
     */
    private val places: List<Triple<String, String, (MinimumWidthTest) -> Int>> = listOf(
        Triple("the root", "root = TextContent(\"app\")", { it.treeWidth }),
        Triple("a Stack column, stretched", "root = Stack([TextContent(\"app\")])", { it.treeWidth }),
        Triple("a Stack column, at its start", "root = Stack([TextContent(\"app\")], \"column\", \"m\", \"start\")", { it.boxWidth }),
        Triple("a Stack row", "root = Stack([TextContent(\"app\"), TextContent(\"app\")], \"row\")", { it.boxWidth }),
        Triple("a wrapping Stack row", "root = Stack([TextContent(\"app\"), TextContent(\"app\")], \"row\", \"m\", \"start\", \"start\", true)", { it.boxWidth }),
        Triple("a Card column, stretched", "root = Card([TextContent(\"app\")])", { it.treeWidth - 2 * it.padding }),
        Triple("a Card column, at its start", "root = Card([TextContent(\"app\")], \"card\", \"column\", \"m\", \"start\")", { it.boxWidth }),
        Triple("a Card row", "root = Card([TextContent(\"app\"), TextContent(\"app\")], \"card\", \"row\")", { it.boxWidth }),
        Triple("a wrapping Card row", "root = Card([TextContent(\"app\"), TextContent(\"app\")], \"card\", \"row\", \"m\", \"start\", \"start\", true)", { it.boxWidth }),
        Triple("a Tag's icon", "root = Stack([Tag(\"tag\", Icon(\"app\"))], \"column\", \"m\", \"start\")", { it.boxWidth }),
    )

    private fun subcomposingAppComponentsDraw(name: String, component: @Composable () -> Unit) {
        val drawing = ElementDrawing(component = { e -> if (e.typeName == "TextContent" || e.typeName == "Icon") component else null })
        for ((place, source, width) in places) {
            draw(source, drawing)
            val nodes = compose.onAllNodesWithTag("app", useUnmergedTree = true).fetchSemanticsNodes()
            assertTrue("$name in $place: drawn", nodes.isNotEmpty())
            nodes.forEach { node ->
                val bounds = node.unclippedBoundsInRoot()
                assertEquals("$name in $place: its width", width(this), node.layoutInfo.width)
                assertTrue("$name in $place: its box's ink is drawn: $bounds", compose.inkIn(bounds) > 0)
            }
        }
    }

    /** Compose refuses intrinsic sizes of a layout that subcomposes; the library asks none of an app's layout, so these draw. */
    @Test
    fun aLazyRowAsAnAppsComponentDrawsInEveryContainerAndAtTheRoot() = subcomposingAppComponentsDraw("a LazyRow", lazyRow)

    @Test
    fun aBoxWithConstraintsAsAnAppsComponentDrawsInEveryContainerAndAtTheRoot() = subcomposingAppComponentsDraw("a BoxWithConstraints", withConstraints)

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = node.children.flatMap { listOf(it) + descendants(it) }

    /**
     * Thirty Cards in a wrapping row break into lines as CSS breaks them:
     * a Card grows (`flex: 1`, basis 0), but a line is filled by each item's
     * hypothetical size, its basis clamped by its minimum, and a border-box
     * Card is never narrower than its padding, so a line holds as many Cards
     * as fit at their padding with the gaps between them. On the 1080 px
     * arm64 emulator (padding 42 px, gap 21 px) that is 10 a line, 3 lines.
     * Each line's Cards then share the line, none narrower than its padding.
     */
    @Test
    fun aWrappingRowOfCardsBreaksIntoTheLinesCssGives() {
        val count = 30
        val cards = (0 until count).joinToString(", ") { "Card([TextContent(\"w$it\")], \"sunk\")" }
        draw("root = Stack([$cards], \"row\", \"s\", \"start\", \"start\", true)")
        val floor = 2 * padding
        val perLine = (treeWidth + gapS) / (floor + gapS)
        val lines = (count + perLine - 1) / perLine
        val tree = compose.onNodeWithTag("tree", useUnmergedTree = true).fetchSemanticsNode()
        val drawn = descendants(tree).filter { it.config.contains(SemanticsProperties.IsTraversalGroup) }.map { it.unclippedBoundsInRoot() }
        assertEquals("every Card is drawn", count, drawn.size)
        val byLine = drawn.groupBy { it.top }.toSortedMap().values.toList()
        assertEquals("$count Cards at $floor px with $gapS px gaps in $treeWidth px: $perLine a line, $lines lines", lines, byLine.size)
        byLine.forEachIndexed { i, line ->
            assertEquals("line $i holds as many as fit", minOf(perLine, count - i * perLine), line.size)
            line.forEach { assertTrue("no Card narrower than its padding: $it", it.width >= floor) }
            assertEquals("line $i's Cards share the line", (treeWidth - gapS * (line.size - 1)).toFloat(), line.sumOf { it.width.toDouble() }.toFloat(), 0.5f)
        }
    }
}
