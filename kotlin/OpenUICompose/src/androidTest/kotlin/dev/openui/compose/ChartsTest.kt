package dev.openui.compose

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChartsTest {
    @get:Rule val compose = createComposeRule()
    private val numbers = PropType.array(PropType.number)
    private val labels = PropDefinition("labels", PropType.array(PropType.string))
    private val variant = PropDefinition("variant", PropType.string, optional = true)
    private val cartesian = listOf(labels, PropDefinition("series", PropType.array(PropType.component("Series"))), variant,
        PropDefinition("xLabel", PropType.string, optional = true),
        PropDefinition("yLabel", PropType.string, optional = true),
        PropDefinition("height", PropType.number, optional = true))
    private val live = LiveProgram(createLibrary(listOf(
        defineComponent("PieChart", "", listOf(labels, PropDefinition("values", numbers), variant,
            PropDefinition("appearance", PropType.string, optional = true))),
        defineComponent("Slice", "", listOf(PropDefinition("category", PropType.string), PropDefinition("value", PropType.number))),
        defineComponent("BarChart", "", cartesian),
        defineComponent("LineChart", "", cartesian),
        defineComponent("Series", "", listOf(PropDefinition("category", PropType.string), PropDefinition("values", numbers))),
    )))
    private val scheme = mutableStateOf(lightColorScheme(primary = Color(0xff1749ae)))

    @After fun dispose() = live.dispose()

    private fun draw(source: String, guardRowReads: Boolean = false, program: LiveProgram = live) {
        compose.mainClock.autoAdvance = false
        compose.onMain { program.show(source) }
        compose.setContent {
            MaterialTheme(colorScheme = scheme.value) {
                if (guardRowReads) {
                    val root = program.root
                    if (root != null) ElementView(remember(root) { withCheckedRows(root) })
                } else ElementView(program)
            }
        }
    }

    // Instrument the list offered to the drawn-screen seam. The element, rows and
    // individual cells still come from the core. No renderer hook or clock is involved.
    private fun withCheckedRows(root: Element): Element {
        val props = root.props.map { prop ->
            val rows = prop.value as? PropValue.ListValue
            if (prop.name != "series" || rows == null) return@map prop
            val guarded = object : AbstractList<PropValue>() {
                override val size: Int get() = rows.items.size
                override fun get(index: Int): PropValue {
                    check(Looper.myLooper() != Looper.getMainLooper()) { "Chart row $index read on main" }
                    return rows.items[index]
                }
            }
            Prop(prop.name, PropValue.ListValue(guarded))
        }
        return Element(root.typeName, props, root.partial, root.hasDynamicProps, root.statementId)
    }

    private fun clickText(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun plot(description: String) {
        val matcher = hasContentDescription(description)
        assertTrue(description, compose.framesUntil { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() })
        compose.onNode(matcher).assertIsDisplayed()
    }

    @Test fun donutUsesLabelsForItsDomainAndOnlyNumbersForItsAngles() {
        draw("""root = PieChart(["A","B","C","D"], [4,"9",null], "donut", "semiCircular")""")
        // The summary says what is drawn: only A's 4 has an arc.
        plot("Semicircular donut chart, 4 slices, 1 drawn")
        for (entry in listOf("A: 4", "B: 0", "C: 0", "D: 0")) {
            compose.onNodeWithText(entry).assertIsDisplayed()
        }
        clickText("A: 4")
        // Nothing left to draw: the summary stands in place of a blank canvas.
        assertTrue(compose.framesUntil {
            compose.onAllNodes(hasText("Semicircular donut chart, 3 slices, none drawn")).fetchSemanticsNodes().isNotEmpty()
        })
    }

    private fun textColor(label: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        val config = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().config
        assertTrue(config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
        return layouts.single().layoutInput.style.color
    }

    @Test fun sliceElementsUseTheSameLegendAndItsColoursFollowThemeChanges() {
        // The core prunes array items that don't match their schema, as upstream's
        // validation does, so Slice elements in a string-typed labels prop never
        // arrive. A library that names a slices prop gets them whole.
        val slices = LiveProgram(createLibrary(listOf(
            defineComponent("PieChart", "", listOf(PropDefinition("slices", PropType.array(PropType.component("Slice"))))),
            defineComponent("Slice", "", listOf(PropDefinition("category", PropType.string), PropDefinition("value", PropType.number))),
        )))
        try {
            draw("""root = PieChart([Slice("Small", 2), Slice("Big", 8)])""", program = slices)
            plot("Pie chart, 2 slices")
            assertEquals(scheme.value.primary, textColor("Big: 8"))
            compose.runOnIdle { scheme.value = darkColorScheme(primary = Color(0xffffb4ab)) }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(scheme.value.primary, textColor("Big: 8"))
        } finally {
            slices.dispose()
        }
    }

    @Test fun groupedBarsDescribeNegativeAndMissingValuesAndCanHideASeries() {
        draw("""root = BarChart(["Mon","Tue"], [Series("Net",[4,-2]),Series("Tax",[3])], "grouped", "Day", "USD")""")
        plot("Grouped bar chart, 2 categories, 2 series")
        compose.onNodeWithText("Day").assertIsDisplayed()
        compose.onNodeWithText("USD").assertIsDisplayed()
        compose.onNodeWithText("Net: 4").assertIsDisplayed()
        clickText("Tue")
        compose.onNodeWithText("Net: -2").assertIsDisplayed()
        clickText("Tax: 0")
        plot("Grouped bar chart, 2 categories, 1 series")
        clickText("Net: -2")
        plot("Grouped bar chart, 2 categories, 1 series")
    }

    @Test fun emptyCategoryStillDrawsAndCanBeSelectedByItsPosition() {
        // Rows arrive as a query's or tool's do, through state: the core prunes literal
        // rows from a Series-typed prop, as upstream's validation does.
        draw("""${'$'}rows = [["Mon",7],[null,9]]
root = BarChart(["day","Cost"], ${'$'}rows)""")
        plot("Grouped bar chart, 2 categories, 1 series")
        clickText("Category 2")
        compose.onNodeWithText("Cost: 9").assertIsDisplayed()
    }

    @Test fun lineDrawsTabularMcpDataAndReplacesTheStreamingFrame() {
        draw("""${'$'}rows = []
root = LineChart(["day","Cost","Tips"], ${'$'}rows, "step")""")
        // The tool driver is on a sibling branch. Feed the MCP result through
        // the public state-write seam, which still goes through core evaluation.
        compose.onMain {
            val result = extractMcpToolResult("""{"structuredContent":{"rows":[["Sat","12",true],["Sun",null,"bad"]]}}""") as McpToolOutcome.Value
            live.set("\$rows", (result.value as JsonObject).getValue("rows"))
        }
        plot("Step line chart, 2 categories, 2 series")
        compose.onNodeWithText("Cost: 12").assertIsDisplayed()
        compose.onNodeWithText("Tips: 1").assertIsDisplayed()
        clickText("Sun")
        compose.onNodeWithText("Cost: 0").assertIsDisplayed()
        compose.onNodeWithText("Tips: 0").assertIsDisplayed()

        val next = """root = LineChart(["First","Last"], [Series("Sales",[2,5])], "linear", "Days", "Sales", 180)"""
        var drewPartial = false
        for (end in 1..next.length) {
            compose.onMain { live.show(next.take(end), streaming = true) }
            compose.onNodeWithText("LineChart").assertDoesNotExist()
            if (!drewPartial && live.root?.partial == true && end >= next.indexOf("linear")) {
                assertTrue(compose.framesUntil {
                    compose.onAllNodes(hasText("Sales: 2")).fetchSemanticsNodes().isNotEmpty()
                })
                drewPartial = true
            }
        }
        assertTrue("the unfinished chart displayed its first point", drewPartial)
        compose.onMain { live.show(next, streaming = false) }
        plot("Linear line chart, 2 categories, 1 series")
        clickText("Last")
        compose.onNodeWithText("Sales: 5").assertIsDisplayed()
    }

    @Test fun lastOfManyLineSeriesIsDrawnAndCanBeToggled() {
        val series = (0 until 513).joinToString(",") { """Series("S$it", [0,$it])""" }
        draw("""root = LineChart(["Begin","End"], [$series])""")
        plot("Natural line chart, 2 categories, 513 series")
        clickText("End")
        scrollLegendTo(512)
        clickText("S512: 512")
        plot("Natural line chart, 2 categories, 512 series")
    }

    private fun scrollLegendTo(index: Int) {
        val verticalList = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(verticalList).performScrollToIndex(index)
        compose.mainClock.advanceTimeByFrame()
    }

    @Test fun maximumSizeMcpResponseDrawsThroughItsLastRow() {
        val response = largeChartResponse()
        draw("""root = BarChart(["day","Count"], ${'$'}rows, "stacked")""", guardRowReads = true)
        val heartbeat = MainHeartbeat()
        heartbeat.start()
        try {
            compose.onMain {
                val outcome = extractMcpToolResult(response) as McpToolOutcome.Value
                live.set("\$rows", (outcome.value as JsonObject).getValue("rows"))
            }
            assertFalse("the core admitted the chart", live.sizeLimited)
            plot("Stacked bar chart, 4096 categories, 1 series")
            val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
            compose.onNode(strip).performScrollToIndex(4095)
            compose.mainClock.advanceTimeByFrame()
            clickText("Day4095")
            compose.onNodeWithText("Count: 4095").assertIsDisplayed()
        } finally {
            heartbeat.stop()
        }
        android.util.Log.i("OpenUICompose", "${response.length} ASCII bytes, 4096 plotted values; " +
            "longest main-looper gap ${heartbeat.longestGapMs} ms over ${heartbeat.beats} beats")
        assertTrue("the main looper continued to run", heartbeat.beats > 1)
    }


    @Test fun lineAndBarLegendsFollowTheHostPaletteInBothThemes() {
        draw("""root = BarChart(["A"], [Series("Net", [7])])""")
        for ((type, title) in listOf("BarChart" to "Grouped bar", "LineChart" to "Natural line")) {
            compose.onMain { live.show("""root = $type(["A"], [Series("Net", [7])])""") }
            plot("$title chart, 1 category, 1 series")
            for (theme in listOf(lightColorScheme(primary = Color(0xff196b3b)),
                darkColorScheme(primary = Color(0xff99d4ff)))) {
                compose.runOnIdle { scheme.value = theme }
                compose.mainClock.advanceTimeByFrame()
                assertEquals(theme.primary, textColor("Net: 7"))
            }
        }
    }

}
