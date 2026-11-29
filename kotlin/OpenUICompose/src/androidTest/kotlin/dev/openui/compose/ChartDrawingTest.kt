package dev.openui.compose

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
    private var started = false

    /** Shows [source] in the given surroundings; the content is set once, and changed through state after. */
    private fun draw(
        source: String,
        scheme: ColorScheme = light,
        direction: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float? = null,
    ) {
        compose.mainClock.autoAdvance = false
        compose.onMain { live.show(source) }
        compose.runOnIdle {
            this.scheme.value = scheme
            this.direction.value = direction
            this.fontScale.value = fontScale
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
                    MaterialTheme(colorScheme = this.scheme.value) { Surface { ElementView(live) } }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    /** The plot described by [description], once it is drawn, laid out unclipped. */
    private fun plot(description: String): Rect {
        val matcher = hasContentDescription(description)
        assertTrue(description, compose.framesUntil { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() })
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
            assertFalse("$text is not cut", layout.hasVisualOverflow)
            assertEquals("$text is laid out at font scale 2", 2f, layout.layoutInput.density.fontScale)
            assertTrue("$text has room for its lines", node.unclippedBoundsInRoot().height >= layout.size.height)
        }
    }

    @Test fun aLongCategoryAndSeriesNameAreWholeAndWrapInsideTheWindow() {
        val category = "Quarterly revenue for the northern sales region ".repeat(8).trim()
        val name = "Recurring subscription revenue after refunds ".repeat(6).trim()
        draw("""root = BarChart(["$category","Short"], [Series("$name",[4,7])])""")
        val bounds = plot("Grouped bar chart, 2 categories, 1 series")
        assertTrue(compose.pixelsOf(light.primary, bounds) > 0)
        for (text in listOf(category, "$name: 4")) {
            val node = compose.onNode(hasWholeText(text), useUnmergedTree = true).fetchSemanticsNode()
            val layout = node.textLayout()
            assertFalse("the long text is not cut", layout.hasVisualOverflow)
            assertTrue("the long text wraps", layout.lineCount > 1)
            val drawn = node.unclippedBoundsInRoot()
            assertTrue("the long text is inside the window", drawn.width <= rootWidth())
            assertTrue("the long text has room for its lines", drawn.height >= layout.size.height)
        }
    }

    @Test fun unnamedCategoriesSeriesAndSlicesReadByTheirPosition() {
        draw("""root = BarChart(["day",""], [["Mon",3],["",5]])""")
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

    @Test fun aChartBesideALongTextInARowStillDrawsAPlot() {
        val text = "A long paragraph beside the chart ".repeat(20).trim()
        draw("""root = Stack([TextContent("$text"), BarChart(["A"], [Series("Net",[4])])], "row")""")
        val bounds = plot("Grouped bar chart, 1 category, 1 series")
        assertTrue("the plot has a width", bounds.width > 0f)
        assertEquals(px(180f), bounds.height)
        assertTrue("the plot has ink", compose.pixelsOf(light.primary, bounds) > 0)
    }
}
