package dev.openui.compose

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.JsonObject
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A chart kept in a view model, through what happens to an activity: turned
 * to landscape and back, sent to the background and brought back, and closed
 * and opened again. Each time the chart draws the same data again: the same
 * description and legend, a plot across the new width at the same height,
 * with ink. What the viewer chose (a category, a hidden series) is drawing
 * state, not program state, and starts again as it does when the element is
 * replaced.
 */
@RunWith(AndroidJUnit4::class)
class ChartLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val source = """root = BarChart(["Mon","Tue","Wed"], [Series("Net",[4,-2,6]),Series("Tax",[3,1,2])], "grouped", "Day", "USD")"""
    private val description = "Grouped bar chart, 3 categories, 2 series"

    private fun onMain(call: suspend () -> Unit) {
        runBlocking { CoroutineScope(AndroidUiDispatcher.Main).launch { call() }.join() }
        compose.waitForIdle()
    }

    private fun <T> ActivityScenario<ChartActivity>.read(get: (ChartActivity) -> T): T {
        var value: T? = null
        onActivity { value = get(it) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** The plot once it is drawn, its bounds unclipped, checked against the window and for ink. */
    private fun drawnPlot(): Rect {
        compose.waitUntil(timeoutMillis = 60_000) {
            compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().isNotEmpty()
        }
        val bounds = compose.onNode(hasContentDescription(description)).fetchSemanticsNode().unclippedBoundsInRoot()
        val height = with(compose.density) { 180f * density }
        assertEquals("the plot keeps its height", Math.round(height).toFloat(), bounds.height)
        assertEquals("the plot fills the window's width",
            compose.onRoot().fetchSemanticsNode().unclippedBoundsInRoot().width, bounds.width)
        assertTrue("the plot has ink", compose.pixelsOf(chartPrimary, bounds) > 0)
        return bounds
    }

    /** The chart's data as TalkBack reads it, category by category. */
    private fun checkData() {
        val expected = listOf("Mon" to listOf("Net: 4", "Tax: 3"), "Tue" to listOf("Net: -2", "Tax: 1"),
            "Wed" to listOf("Net: 6", "Tax: 2"))
        for ((category, entries) in expected) {
            compose.onNodeWithText(category).performClick()
            compose.waitForIdle()
            for (entry in entries) compose.onNodeWithText(entry).assertExists()
        }
        compose.onNodeWithText("Mon").performClick()
        compose.waitForIdle()
    }

    @Test fun turningToLandscapeAndBackDrawsTheSameChartAcrossEachWidth() {
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            onMain { model.live.show(source) }
            val portrait = drawnPlot()
            checkData()
            val first = scenario.read { it }
            try {
                for (orientation in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)) {
                    scenario.onActivity { it.requestedOrientation = orientation }
                    val want = if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                        Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    compose.waitUntil(timeoutMillis = 60_000) {
                        scenario.read { it.resources.configuration.orientation } == want
                    }
                    compose.waitForIdle()
                    assertSame("the view model was kept", model, scenario.read { it.model })
                    assertFalse(model.cleared)
                    val turned = drawnPlot()
                    if (want == Configuration.ORIENTATION_LANDSCAPE) {
                        assertNotEquals("landscape is a different width", portrait.width, turned.width)
                    } else {
                        assertEquals(portrait.width, turned.width)
                    }
                    checkData()
                }
                assertNotSame("the activity was recreated", first, scenario.read { it })
            } finally {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            }
        }
    }

    @Test fun theBackgroundAndBackDrawsTheSameChart() {
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            onMain { model.live.show(source) }
            val before = drawnPlot()
            compose.onNodeWithText("Tax: 3").performClick()
            compose.waitUntil(timeoutMillis = 60_000) {
                compose.onAllNodes(hasContentDescription("Grouped bar chart, 3 categories, 1 series"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            // Not recreated: the composition and what the viewer chose stay.
            compose.onNode(hasContentDescription("Grouped bar chart, 3 categories, 1 series")).assertExists()
            compose.onNodeWithText("Tax: 3").performClick()
            assertEquals(before, drawnPlot())
            checkData()
            assertFalse(model.cleared)
        }
    }

    @Test fun closingAndOpeningAgainDrawsTheSameChartFromANewProgram() {
        var firstModel: ChartViewModel? = null
        var first: Rect? = null
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            firstModel = model
            onMain { model.live.show(source) }
            first = drawnPlot()
            checkData()
        }
        assertTrue("closing cleared the view model", firstModel!!.cleared)
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            assertNotSame(firstModel, model)
            onMain { model.live.show(source) }
            assertEquals(first, drawnPlot())
            checkData()
        }
    }

    /** Runs a shell command as the test's instrumentation, to its end. */
    private fun shell(command: String) {
        val out = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
    }

    private fun awake() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
    }

    @Test fun theDisplaySleepingAndWakingDrawsTheSameChart() {
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            onMain { model.live.show(source) }
            val before = drawnPlot()
            try {
                shell("input keyevent KEYCODE_SLEEP")
                compose.waitUntil(timeoutMillis = 60_000) { scenario.state != Lifecycle.State.RESUMED }
                // Asleep, the program's state still changes; the chart shows it on waking.
                onMain { model.live.show(source) }
            } finally {
                awake()
            }
            compose.waitUntil(timeoutMillis = 60_000) { scenario.state == Lifecycle.State.RESUMED }
            compose.waitForIdle()
            assertEquals(before, drawnPlot())
            checkData()
            assertFalse(model.cleared)
        }
    }

    @Test fun lockingAndUnlockingDrawsTheSameChartWithWhatTheViewerChose() {
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            onMain { model.live.show(source) }
            val before = drawnPlot()
            compose.onNodeWithText("Wed").performClick()
            compose.waitForIdle()
            try {
                // Off, then on under the keyguard, then the keyguard dismissed: the
                // activity was stopped, not recreated, so the choice of Wed stays.
                shell("input keyevent KEYCODE_SLEEP")
                compose.waitUntil(timeoutMillis = 60_000) { scenario.state != Lifecycle.State.RESUMED }
                shell("input keyevent KEYCODE_WAKEUP")
            } finally {
                awake()
            }
            compose.waitUntil(timeoutMillis = 60_000) { scenario.state == Lifecycle.State.RESUMED }
            compose.waitForIdle()
            compose.onNodeWithText("Net: 6").assertExists()
            compose.onNodeWithText("Tax: 2").assertExists()
            assertEquals(before, drawnPlot())
            checkData()
        }
    }

    @Test fun aLifecycleChangeWhileTheChartIsPreparedDrawsItWhole() {
        val rows = runBlocking { extractMcpToolResult(largeChartResponse()) } as McpToolOutcome.Value
        val large = "Stacked bar chart, 4096 categories, 1 series"
        ActivityScenario.launch(ChartActivity::class.java).use { scenario ->
            val model = scenario.read { it.model }
            onMain { model.live.show("\$rows = []\nroot = BarChart([\"day\",\"Count\"], \$rows, \"stacked\")") }
            // Four thousand rows of 1,792-character cells take the worker a while to prepare:
            // the background, the foreground and a recreation all happen meanwhile.
            onMain { model.live.set("\$rows", (rows.value as JsonObject).getValue("rows")) }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.recreate()
            compose.waitUntil(timeoutMillis = 120_000) {
                compose.onAllNodes(hasContentDescription(large)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Count: 0").assertExists()
            val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
            compose.onNode(strip).performScrollToIndex(4095)
            compose.waitForIdle()
            compose.onNodeWithText("Day4095").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Count: 4095").assertExists()
            // Selecting the last category scrolls the plot to its bar, the tallest; the
            // first categories' bars are under a pixel next to it.
            compose.waitUntil(timeoutMillis = 60_000) {
                val bounds = compose.onNode(hasContentDescription(large)).fetchSemanticsNode().unclippedBoundsInRoot()
                compose.pixelsOf(chartPrimary, bounds) > 0
            }
            assertFalse(model.cleared)
        }
    }
}
