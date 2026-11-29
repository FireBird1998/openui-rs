package dev.openui.compose

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.captureToImage
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a chart draws: its plot's laid-out size read unclipped, ink of the
 * theme's colours inside it, whole labels at a large font scale and in a long
 * label, mirrored for right to left, and a name and value for TalkBack for
 * every series in every category.
 */
@RunWith(AndroidJUnit4::class)
class ChartDrawingTest {
    @get:Rule val compose = createComposeRule()
    private val light = lightColorScheme(primary = Color(0xff1749ae))
    private val dark = darkColorScheme(primary = Color(0xffffb4ab))
    private val live = LiveProgram(createLibrary(chartComponents() + layoutComponents()))

    @After fun dispose() = live.dispose()

    private val scheme = mutableStateOf(light)
    private val direction = mutableStateOf(LayoutDirection.Ltr)
    private val fontScale = mutableStateOf<Float?>(null)
    private val host = mutableStateOf(Host())
    private var started = false

    /**
     * Where the drawing sits: a host of a fixed [height], a [zeroWindow] (the window's
     * size reads zero, as before it is measured), a horizontally scrolling host that
     * measures with no width bound, and a [halfClip] planted over the right half.
     */
    private data class Host(
        val height: androidx.compose.ui.unit.Dp? = null,
        val zeroWindow: Boolean = false,
        val scrolls: Boolean = false,
        val halfClip: Boolean = false,
    )

    /** Shows [source] in the given surroundings; the content is set once, and changed through state after. */
    private fun draw(
        source: String,
        scheme: ColorScheme = light,
        direction: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float? = null,
        host: Host = Host(),
    ) {
        compose.mainClock.autoAdvance = false
        compose.onMain { live.show(source) }
        compose.runOnIdle {
            this.scheme.value = scheme
            this.direction.value = direction
            this.fontScale.value = fontScale
            this.host.value = host
        }
        if (!started) {
            started = true
            compose.setContent {
                val density = LocalDensity.current
                val scale = this.fontScale.value
                CompositionLocalProvider(
                    LocalLayoutDirection provides this.direction.value,
                    LocalDensity provides if (scale == null) density else Density(density.density, scale),
                ) {
                    val window = LocalWindowInfo.current
                    val where = this.host.value
                    CompositionLocalProvider(LocalWindowInfo provides if (!where.zeroWindow) window else object : WindowInfo {
                        override val isWindowFocused: Boolean get() = window.isWindowFocused
                        override val containerSize: IntSize get() = IntSize.Zero
                    }) {
                        var outer: Modifier = Modifier
                        if (where.height != null) outer = outer.height(where.height)
                        if (where.halfClip) outer = outer.drawWithContent {
                            clipRect(right = size.width / 2) { this@drawWithContent.drawContent() }
                        }
                        if (where.scrolls) outer = outer.horizontalScroll(rememberScrollState())
                        MaterialTheme(colorScheme = this.scheme.value) {
                            Surface { Box(outer) { ElementView(live) } }
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    /** The plot described by [description], once it is drawn, laid out unclipped. */
    private fun plot(description: String): Rect {
        val matcher = hasContentDescription(description)
        val found = compose.framesUntil { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        if (!found) {
            val tree = compose.onRoot(useUnmergedTree = true).printToString()
            error("$description not drawn; root=${live.root.toString().take(1500)} limited=${live.sizeLimited}; tree:\n${tree.take(4000)}")
        }
        compose.mainClock.advanceTimeByFrame()
        return compose.onNode(matcher).fetchSemanticsNode().unclippedBoundsInRoot()
    }

    private fun rootWidth(): Float = compose.onRoot().fetchSemanticsNode().unclippedBoundsInRoot().width

    private fun px(dp: Float): Float = with(compose.density) { dp.dp.roundToPx().toFloat() }

    private fun clickText(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.mainClock.advanceTimeByFrame()
    }

    @Test fun eachPlotDrawsAtItsStatedHeightAcrossTheWidthWithInkOfThePalette() {
        for ((source, description, height) in listOf(
            Triple("""root = BarChart(["A","B"], [Series("Net",[4,7])])""", "Grouped bar chart, 2 categories, 1 series", 180f),
            Triple("""root = LineChart(["A","B"], [Series("Net",[4,7])], "linear", "", "", 240)""",
                "Linear line chart, 2 categories, 1 series", 240f),
            Triple("""root = PieChart(["A","B"], [4,7])""", "Pie chart, 2 slices", 180f),
        )) {
            draw(source)
            val bounds = plot(description)
            assertEquals(description, px(height), bounds.height)
            assertEquals(description, rootWidth(), bounds.width)
            assertTrue("$description has ink of the primary colour", compose.pixelsOf(light.primary, bounds) > 0)
        }
    }

    @Test fun aHeightThatIsNotPositiveDrawsTheDefaultHeightNotNothing() {
        for (height in listOf("0", "-5")) {
            draw("""root = BarChart(["A"], [Series("Net",[4])], "grouped", "", "", $height)""")
            val bounds = plot("Grouped bar chart, 1 category, 1 series")
            assertEquals("height $height", px(180f), bounds.height)
            assertTrue("height $height has ink", compose.pixelsOf(light.primary, bounds) > 0)
        }
    }

    @Test fun darkThemeDrawsThePlotsInTheDarkPalette() {
        for ((source, description) in listOf(
            """root = BarChart(["A"], [Series("Net",[4])])""" to "Grouped bar chart, 1 category, 1 series",
            """root = PieChart(["A"], [4])""" to "Pie chart, 1 slice",
        )) {
            draw(source, scheme = dark)
            val bounds = plot(description)
            assertTrue("$description in the dark primary", compose.pixelsOf(dark.primary, bounds) > 0)
            assertEquals("$description not in the light primary", 0, compose.pixelsOf(light.primary, bounds))
            val entry = if ("Bar" in source) "Net: 4" else "A: 4"
            assertEquals(dark.primary, compose.onNodeWithText(entry, useUnmergedTree = true)
                .fetchSemanticsNode().textLayout().layoutInput.style.color)
        }
    }

    @Test fun rightToLeftMirrorsThePlotAndTheCategories() {
        val source = """root = BarChart(["A","B","C","D"], [Series("Net",[9,0,0,0])])"""
        val description = "Grouped bar chart, 4 categories, 1 series"
        val centres = mutableMapOf<LayoutDirection, Float>()
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            draw(source, direction = direction)
            val bounds = plot(description)
            assertEquals(rootWidth(), bounds.width)
            centres[direction] = (compose.centreOf(light.primary, bounds) ?: error("$direction: no bar drawn")) - bounds.left
            val a = compose.onNodeWithText("A").fetchSemanticsNode().unclippedBoundsInRoot()
            val b = compose.onNodeWithText("B").fetchSemanticsNode().unclippedBoundsInRoot()
            assertEquals("$direction: the first category comes first", direction == LayoutDirection.Rtl, a.left > b.left)
            for (label in listOf("A", "B", "Net: 9")) {
                assertWhole("$direction $label", compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().textLayout())
            }
            compose.onNodeWithText("Net: 9").assertExists()
            val half = bounds.width / 2
            assertEquals("$direction: the first category's bar is on the starting side",
                direction == LayoutDirection.Rtl, centres.getValue(direction) > half)
        }
    }

    @Test fun atFontScaleTwoEveryLabelIsWholeAndThePlotKeepsItsHeight() {
        draw("""root = BarChart(["Monday","Tuesday"], [Series("Revenue",[4,7]),Series("Costs",[3,1])], "grouped", "Day", "USD")""",
            fontScale = 2f)
        val bounds = plot("Grouped bar chart, 2 categories, 2 series")
        assertEquals(px(180f), bounds.height)
        assertTrue(compose.pixelsOf(light.primary, bounds) > 0)
        for (text in listOf("Monday", "Tuesday", "Revenue: 4", "Costs: 3", "Day", "USD")) {
            val node = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
            val layout = node.textLayout()
            assertWhole(text, layout)
            assertTrue("$text has ink at both ends on screen", inkAtBothEnds(node))
            assertEquals("$text is laid out at font scale 2", 2f, layout.layoutInput.density.fontScale)
            assertTrue("$text has room for its lines", node.unclippedBoundsInRoot().height >= layout.size.height)
        }
    }

    @Test fun aLongCategoryAndSeriesNameAreWholeAndWrapInsideTheWindow() {
        val category = "Quarterly revenue for the northern sales region ".repeat(8).trim()
        val name = "Recurring subscription revenue after refunds ".repeat(6).trim()
        draw("""root = BarChart(["$category","Short"], [Series("$name",[4,7])])""")
        val bounds = plot("Grouped bar chart, 2 categories, 1 series")
        assertTrue("the plot $bounds has ink of the primary colour (dark pixels ${compose.inkIn(bounds)})",
            compose.pixelsOf(light.primary, bounds) > 0)
        for (text in listOf(category, "$name: 4")) {
            val node = compose.onNode(hasWholeText(text), useUnmergedTree = true).fetchSemanticsNode()
            val layout = node.textLayout()
            assertWhole(text.take(40), layout)
            assertTrue("${text.take(40)} has ink at both ends of its first and last lines", inkAtBothEnds(node))
            assertTrue("the long text wraps", layout.lineCount > 1)
            val drawn = node.unclippedBoundsInRoot()
            assertTrue("the long text is inside the window", drawn.width <= rootWidth())
            assertTrue("the long text has room for its lines", drawn.height >= layout.size.height)
        }
    }

    @Test fun unnamedCategoriesSeriesAndSlicesReadByTheirPosition() {
        draw("""${'$'}rows = [["Mon",3],["",5]]
root = BarChart(["day",""], ${'$'}rows)""")
        plot("Grouped bar chart, 2 categories, 1 series")
        compose.onNodeWithText("Series 1: 3").assertExists()
        clickText("Category 2")
        compose.onNodeWithText("Series 1: 5").assertExists()

        draw("""root = LineChart(["A"], [Series("",[2]),Series("Tips",[1])])""")
        plot("Natural line chart, 1 category, 2 series")
        compose.onNodeWithText("Series 1: 2").assertExists()
        compose.onNodeWithText("Tips: 1").assertExists()

        // Slices sort by value; an unnamed one keeps the position it was given.
        draw("""root = PieChart(["Big",""], [1,9])""")
        plot("Pie chart, 2 slices")
        compose.onNodeWithText("Category 2: 9").assertExists()
        clickText("Category 2: 9")
        plot("Pie chart, 1 slice")
    }

    @Test fun talkBackReadsEverySeriesAndItsValueInEveryCategory() {
        val values = mapOf("Net" to listOf(4, -2, 0), "Tax" to listOf(3, 1, 8))
        draw("""root = BarChart(["Jan","Feb","Mar"], [Series("Net",[4,-2,0]),Series("Tax",[3,1,8])])""")
        val description = "Grouped bar chart, 3 categories, 2 series"
        plot(description)
        for ((i, category) in listOf("Jan", "Feb", "Mar").withIndex()) {
            clickText(category)
            val plotNode = compose.onNode(hasContentDescription(description)).fetchSemanticsNode()
            assertEquals(category, plotNode.config.getOrNull(SemanticsProperties.StateDescription))
            val tab = compose.onNodeWithText(category).fetchSemanticsNode().config
            assertEquals(Role.Tab, tab.getOrNull(SemanticsProperties.Role))
            assertEquals(true, tab.getOrNull(SemanticsProperties.Selected))
            for ((name, column) in values) {
                val entry = compose.onNode(hasText("$name: ${column[i]}") and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).fetchSemanticsNode().config
                assertEquals(ToggleableState.On, entry[SemanticsProperties.ToggleableState])
                assertEquals(Role.Checkbox, entry.getOrNull(SemanticsProperties.Role))
            }
        }
    }

    /**
     * Every line's glyphs sit inside the text's laid-out box and no line is dropped.
     * (hasVisualOverflow compares the box with the paragraph's layout width, which
     * this library's text sets wider than a short word, so it reads true for an uncut word.)
     */
    private fun assertWhole(text: String, layout: androidx.compose.ui.text.TextLayoutResult) {
        assertFalse("$text drops no line", layout.multiParagraph.didExceedMaxLines)
        for (line in 0 until layout.lineCount) {
            assertTrue("$text line $line starts inside: ${layout.getLineLeft(line)}", layout.getLineLeft(line) >= 0f)
            assertTrue("$text line $line ends inside: ${layout.getLineRight(line)} of ${layout.size.width}",
                layout.getLineRight(line) <= layout.size.width)
        }
        assertTrue("$text's last line is inside: ${layout.getLineBottom(layout.lineCount - 1)} of ${layout.size.height}",
            layout.getLineBottom(layout.lineCount - 1) <= layout.size.height)
    }

    // A chart in a row beside a long text is measured at zero width by the row as #262
    // round 4 lays it out (a layout the library doesn't own gets no minimum); #262's
    // round 5 gives each item its own content's minimum at composition time.
    /**
     * Ink, read from the screen, near both ends of [node]'s first and last lines: a clip
     * from any ancestor after layout, which leaves the text's own layout whole, fails it.
     */
    private fun inkAtBothEnds(node: SemanticsNode): Boolean {
        val layout = node.textLayout()
        val box = node.unclippedBoundsInRoot()
        for (line in setOf(0, layout.lineCount - 1)) {
            val left = box.left + layout.getLineLeft(line)
            val right = box.left + layout.getLineRight(line)
            val top = box.top + layout.getLineTop(line)
            val bottom = box.top + layout.getLineBottom(line)
            val end = maxOf((right - left) * 0.15f, 4f)
            if (compose.inkIn(Rect(left, top, left + end, bottom)) == 0) return false
            if (compose.inkIn(Rect(right - end, top, right, bottom)) == 0) return false
        }
        return true
    }

    @Test fun theLabelInkCheckCatchesAClipPlantedOverHalfTheScreen() {
        val category = "Northern region quarterly revenue total for the whole year"
        draw("""root = BarChart(["$category"], [Series("Net",[4])])""")
        plot("Grouped bar chart, 1 category, 1 series")
        val whole = compose.onNodeWithText(category, useUnmergedTree = true).fetchSemanticsNode()
        // The end window inkAtBothEnds reads (the last 15% of the first line) lies wholly past the middle.
        val firstLine = whole.textLayout()
        val start = whole.unclippedBoundsInRoot().left
        val lineEnd = start + firstLine.getLineRight(0)
        val window = start + firstLine.getLineLeft(0) + (firstLine.getLineRight(0) - firstLine.getLineLeft(0)) * 0.85f
        assertTrue("the label's end window ($window..$lineEnd) is past the middle", window > rootWidth() / 2)
        assertTrue("unclipped, the label has ink at both ends", inkAtBothEnds(whole))
        draw("""root = BarChart(["$category"], [Series("Net",[4])])""", host = Host(halfClip = true))
        plot("Grouped bar chart, 1 category, 1 series")
        val clipped = compose.onNodeWithText(category, useUnmergedTree = true).fetchSemanticsNode()
        assertEquals("the planted clip leaves the layout as it was", whole.textLayout().size, clipped.textLayout().size)
        // A clip is a drawing change: give the frame that draws it a few frames to land.
        val caught = compose.framesUntil(frames = 40) { !inkAtBothEnds(clipped) }
        val box = clipped.unclippedBoundsInRoot()
        assertTrue("the planted clip is caught: label $box in a root ${rootWidth()} wide, ink at its right end " +
            compose.inkIn(Rect(box.right - box.width * 0.15f, box.top, box.right, box.bottom)), caught)
    }

    /** The horizontal extent of the dark, non-[bar] ink in the bottom [band] dp of [plot]: Vico's painted tick labels. */
    private fun tickInk(plot: Rect, bar: Color, band: Float = 14f): ClosedFloatingPointRange<Float>? {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val want = bar.toArgb()
        var first = Float.NaN
        var last = Float.NaN
        for (y in (plot.bottom - px(band)).toInt().coerceAtLeast(0) until plot.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in plot.left.toInt().coerceAtLeast(0) until plot.right.toInt().coerceAtMost(bitmap.width)) {
                val c = bitmap.getPixel(x, y)
                val nearBar = kotlin.math.abs(((c shr 16) and 255) - ((want shr 16) and 255)) <= 24 &&
                    kotlin.math.abs(((c shr 8) and 255) - ((want shr 8) and 255)) <= 24 &&
                    kotlin.math.abs((c and 255) - (want and 255)) <= 24
                val luminance = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
                if (!nearBar && luminance < 0.45 * 255) {
                    if (first.isNaN() || x < first) first = x.toFloat()
                    if (last.isNaN() || x > last) last = x.toFloat()
                }
            }
        }
        return if (first.isNaN()) null else first..last
    }

    /** The ink width of [text] as the axis paints it (12 sp, the default typeface): its glyphs' bounds. */
    private fun tickWidth(text: String): Float {
        val paint = android.text.TextPaint().apply {
            isAntiAlias = true
            typeface = android.graphics.Typeface.DEFAULT
            textSize = with(compose.density) { 12.sp.toPx() }
        }
        val bounds = android.graphics.Rect()
        paint.getTextBounds(text, 0, text.length, bounds)
        return bounds.width().toFloat()
    }

    @Test fun vicoPaintsEachTickLabelWholeEvenWhenItIsWiderThanAColumn() {
        for (labels in listOf(listOf("MMMMMMMMMMMMMMMMMMMM"), listOf("MMMMMMMMMM", "WWWWWWWWWW"))) {
            val quoted = labels.joinToString(",") { "\"$it\"" }
            val values = labels.indices.joinToString(",") { "${it + 4}" }
            draw("""root = BarChart([$quoted], [Series("Net",[$values])])""")
            val bounds = plot("Grouped bar chart, ${labels.size} ${if (labels.size == 1) "category" else "categories"}, 1 series")
            val ink = tickInk(bounds, light.primary) ?: error("$labels: no tick label painted")
            // Whole labels span at least their glyphs' ink (two labels: both, with a gap
            // between); an ellipsized or clipped one spans less. 2 px for antialiased edges.
            val needed = labels.sumOf { tickWidth(it).toDouble() }.toFloat()
            assertTrue("$labels: tick ink spans ${ink.endInclusive - ink.start + 1} px of the $needed px their glyphs need",
                ink.endInclusive - ink.start + 1 >= needed - 2f)
        }
    }

    @Test fun aSmallPositiveHeightDrawsTheMinimumPlotNeverNothing() {
        for (height in listOf("0.0001", "0.1", "120")) {
            draw("""root = BarChart(["A"], [Series("Net",[4])], "grouped", "", "", $height)""")
            val bounds = plot("Grouped bar chart, 1 category, 1 series")
            assertEquals("height $height", px(180f), bounds.height)
            assertTrue("height $height has ink", compose.pixelsOf(light.primary, bounds) > 0)
        }
    }

    @Test fun aTallPlotInAShortHostLeavesTheCategoriesAndLegendTheirRoom() {
        val hostHeight = 400f
        draw("""root = BarChart(["A","B"], [Series("Net",[4,7]),Series("Tax",[1,2])], "grouped", "", "", 2000)""",
            host = Host(height = hostHeight.dp))
        val bounds = plot("Grouped bar chart, 2 categories, 2 series")
        assertTrue("the plot keeps its minimum: $bounds", bounds.height >= px(180f))
        assertTrue("the plot has ink", compose.pixelsOf(light.primary, bounds) > 0)
        val bottom = px(hostHeight)
        for (text in listOf("A", "B", "Net: 4", "Tax: 1")) {
            val node = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
            val drawn = node.unclippedBoundsInRoot()
            assertTrue("$text is below the plot: $drawn", drawn.top >= bounds.bottom)
            assertTrue("$text is inside the host: $drawn", drawn.bottom <= bottom)
            assertTrue("$text has ink at both ends", inkAtBothEnds(node))
        }
    }

    @Test fun aPieSaysHowManySlicesItDrawsAndWhenItDrawsNone() {
        draw("""root = PieChart(["Gain","Loss"], [4,-2])""")
        val bounds = plot("Pie chart, 2 slices, 1 drawn")
        assertTrue(compose.pixelsOf(light.primary, bounds) > 0)
        clickText("Gain: 4")
        assertTrue(compose.framesUntil { compose.onAllNodes(hasText("Pie chart, 1 slice, none drawn")).fetchSemanticsNodes().isNotEmpty() })
        assertTrue("no blank canvas is announced", compose.onAllNodes(hasContentDescription("Pie chart", substring = true))
            .fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Loss: -2").assertExists()

        draw("""root = PieChart(["A"], [0])""")
        assertTrue(compose.framesUntil { compose.onAllNodes(hasText("Pie chart, 1 slice, none drawn")).fetchSemanticsNodes().isNotEmpty() })
    }

    @Test fun aChartWithNothingToPlotSaysSoInsteadOfVanishing() {
        for ((source, text) in listOf(
            """root = BarChart(["A","B"], [])""" to "Grouped bar chart, 2 categories, no series to draw",
            """root = LineChart([], [Series("Net",[1])])""" to "Natural line chart, no categories to draw",
            """root = PieChart([], [])""" to "Pie chart, no slices to draw",
        )) {
            draw(source)
            assertTrue(text, compose.framesUntil { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() })
            val node = compose.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
            assertTrue("$text has ink", inkAtBothEnds(node))
            // With categories and no series, the categories stay selectable.
            if ("2 categories" in text) compose.onNodeWithText("A").assertExists()
        }
    }

    @Test fun anUnboundedHostWithAnUnmeasuredWindowStillDrawsAcrossTheScreen() {
        draw("""root = BarChart(["A","B"], [Series("Net",[4,7])])""", host = Host(zeroWindow = true, scrolls = true))
        val bounds = plot("Grouped bar chart, 2 categories, 1 series")
        val screen = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp
        assertEquals("the screen's width stands in for the window's", px(screen.toFloat()), bounds.width)
        assertEquals(px(180f), bounds.height)
        assertTrue(compose.pixelsOf(light.primary, bounds) > 0)
        compose.onNodeWithText("Net: 4").assertExists()
    }

    /** The [color] pixels of [area] by column: how many in each, and the topmost row. */
    private class Columns(val counts: IntArray, val tops: IntArray, val left: Int)

    private fun columnsOf(color: Color, area: Rect): Columns {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val want = color.toArgb()
        val x0 = area.left.toInt().coerceAtLeast(0)
        val x1 = area.right.toInt().coerceAtMost(bitmap.width)
        val counts = IntArray(x1 - x0)
        val tops = IntArray(x1 - x0) { Int.MAX_VALUE }
        for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in x0 until x1) {
                val c = bitmap.getPixel(x, y)
                if (kotlin.math.abs(((c shr 16) and 255) - ((want shr 16) and 255)) <= 8 &&
                    kotlin.math.abs(((c shr 8) and 255) - ((want shr 8) and 255)) <= 8 &&
                    kotlin.math.abs((c and 255) - (want and 255)) <= 8) {
                    counts[x - x0]++
                    if (y < tops[x - x0]) tops[x - x0] = y
                }
            }
        }
        return Columns(counts, tops, x0)
    }

    /** Each bar as (centre x, height in px): the runs of columns holding the bar colour. */
    private fun bars(plot: Rect): List<Pair<Float, Int>> {
        val columns = columnsOf(light.primary, plot)
        val runs = mutableListOf<Pair<Float, Int>>()
        var start = -1
        for (x in 0..columns.counts.size) {
            val inked = x < columns.counts.size && columns.counts[x] > 0
            if (inked && start < 0) start = x
            if (!inked && start >= 0) {
                runs.add((columns.left + (start + x - 1) / 2f) to (start until x).maxOf { columns.counts[it] })
                start = -1
            }
        }
        return runs
    }

    private fun readValues(values: List<String>) {
        for ((category, value) in listOf("A", "B", "C").zip(values)) {
            clickText(category)
            compose.onNodeWithText("Net: $value").assertExists()
        }
    }

    // Upstream (react-ui 0.18.1, measured in headless Chrome) validates a literal and drops
    // the non-number, so the next value moves up: A=1, B=9, C=0 with C's label kept. Data
    // from state or a query isn't validated: it keeps its place and the non-number is 0.
    private val literalSeries = """[Series("Net",[1,"bad",9])]"""
    private val stateSeries = """${'$'}v = [1,"bad",9]
root = %s(["A","B","C"], [Series("Net", ${'$'}v)]%s)"""

    @Test fun barsPinUpstreamsLiteralAndStateValues() {
        val description = "Grouped bar chart, 3 categories, 1 series"
        val gaps = mutableListOf<Float>()
        for ((source, values) in listOf(
            """root = BarChart(["A","B","C"], $literalSeries)""" to listOf("1", "9", "0"),
            stateSeries.format("BarChart", "") to listOf("1", "0", "9"),
        )) {
            draw(source)
            val bounds = plot(description)
            val drawn = bars(bounds)
            assertEquals("$values: two bars have ink, the zero has none: $drawn", 2, drawn.size)
            val (short, tall) = drawn
            assertTrue("$values: the 1 is a ninth of the 9: $drawn", tall.second in short.second * 7..short.second * 11)
            val gap = tall.first - short.first
            gaps.add(gap)
            // The zero's slot has no bar ink above the baseline.
            val slot = if (values[2] == "0") gap else gap / 2
            val zeroAt = if (values[2] == "0") tall.first + slot else short.first + slot
            val zero = columnsOf(light.primary, Rect(zeroAt - slot / 3, bounds.top, zeroAt + slot / 3, bounds.bottom))
            assertEquals("$values: no ink above the baseline at the zero", 0, zero.counts.sum())
            compose.onNodeWithText("C").assertExists()
            readValues(values)
        }
        // Literal: the 9 is next to the 1. State: the zero sits between them.
        val ratio = gaps[1] / gaps[0]
        assertTrue("the state's bars are twice as far apart: $gaps", ratio in 1.8f..2.2f)
    }

    @Test fun linesPinUpstreamsLiteralAndStateValues() {
        val description = "Linear line chart, 3 categories, 1 series"
        for ((source, values) in listOf(
            """root = LineChart(["A","B","C"], $literalSeries, "linear")""" to listOf("1", "9", "0"),
            stateSeries.format("LineChart", ", \"linear\"") to listOf("1", "0", "9"),
        )) {
            draw(source)
            val bounds = plot(description)
            val columns = columnsOf(light.primary, bounds)
            val inked = columns.counts.indices.filter { columns.counts[it] > 0 }
            assertTrue("$values: the line has ink", inked.size > 2)
            val first = inked.first() + 2
            val last = inked.last() - 2
            val middle = (inked.first() + inked.last()) / 2
            val y = values.map { it.toInt() }.zip(listOf(first, middle, last)).associate { (v, x) -> x to (v to columns.tops[x]) }
            val baseline = inked.maxOf { columns.tops[it] }
            val stroke = px(4f)
            for ((x, point) in y) {
                val (value, top) = point
                if (value == 0) assertTrue("$values: the zero is at the baseline, not above it ($top vs $baseline)",
                    top >= baseline - stroke)
            }
            val (nine, one) = y.values.first { it.first == 9 }.second to y.values.first { it.first == 1 }.second
            assertTrue("$values: the 9 is above the 1 ($nine, $one)", nine < one)
            assertTrue("$values: the 1 is above the baseline ($one, $baseline)", one < baseline)
            readValues(values)
        }
    }

    @Test fun piesPinUpstreamsLiteralAndStateValues() {
        val scheme = light
        for ((source, legend) in listOf(
            """root = PieChart(["A","B","C"], [1,"bad",9])""" to listOf("B: 9", "A: 1", "C: 0"),
            """${'$'}v = [1,"bad",9]
root = PieChart(["A","B","C"], ${'$'}v)""" to listOf("C: 9", "A: 1", "B: 0"),
        )) {
            draw(source)
            val bounds = plot("Pie chart, 3 slices, 2 drawn")
            for (entry in legend) compose.onNodeWithText(entry).assertExists()
            // Sorted by value, slices take primary, secondary and tertiary in turn.
            val nine = compose.pixelsOf(scheme.primary, bounds)
            val one = compose.pixelsOf(scheme.secondary, bounds)
            assertTrue("$legend: the 9 and the 1 have arcs ($nine, $one)", nine > 0 && one > 0)
            assertTrue("$legend: the 1 is a ninth of the 9 ($nine, $one)", nine.toFloat() / one in 6f..12f)
            assertEquals("$legend: the zero has no arc", 0, compose.pixelsOf(scheme.tertiary, bounds))
            val order = legend.map { compose.onNodeWithText(it).fetchSemanticsNode().unclippedBoundsInRoot().top }
            assertEquals("$legend: the legend reads in that order", order.sorted(), order)
        }
    }

    // #262 round 4 lays a chart in a non-wrapping row out at maxWidth = 0 when a sibling
    // takes the width (a long text, a full-width Card, an earlier chart): a layout the
    // library doesn't own gets no minimum. Round 5 lets baseComponent return
    // (draw, kind, minWidth); a chart plugs in its own content's minimum there (README).
    @org.junit.Ignore("depends on #262 round 5: baseComponent's own-content minimum")
    @Test fun aChartInARowBesideWhatTakesTheWidthStillDrawsAPlot() {
        val text = "A long paragraph beside the chart ".repeat(20).trim()
        val chart = """BarChart(["A"], [Series("Net",[4])])"""
        for (tree in listOf(
            """root = Stack([TextContent("$text"), $chart], "row")""",
            """root = Stack([Card([TextContent("$text")]), $chart], "row")""",
            """root = Card([$chart, $chart], "card", "row")""",
        )) {
            draw(tree)
            val matcher = hasContentDescription("Grouped bar chart, 1 category, 1 series")
            assertTrue(tree, compose.framesUntil { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() })
            for (node in compose.onAllNodes(matcher).fetchSemanticsNodes()) {
                val bounds = node.unclippedBoundsInRoot()
                assertTrue("$tree: the plot has a width: $bounds", bounds.width > 0f)
                assertEquals(px(180f), bounds.height)
                assertTrue("$tree: the plot has ink", compose.pixelsOf(light.primary, bounds) > 0)
            }
        }
    }
}
