package dev.openui.compose

import android.app.UiAutomation
import android.view.Surface
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The lifecycle of drawn controls whose live program an activity's view
 * model keeps: a picked tab, a table's page and a button's click survive
 * the activity being recreated (as on rotation) and a trip to the
 * background, and the tab shown is recorded again for the form's check.
 * The controls also work drawn in landscape from the start.
 */
@RunWith(AndroidJUnit4::class)
class ControlsScreenTest {
    @get:Rule
    val screen = createAndroidComposeRule<ControlsActivity>()

    @After
    fun forget() {
        testForms.clear()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    }

    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val column by lazy { ControlsColumn(screen) }

    private val program = """
        root = Form("f", [Tabs([TabItem("a", "Alpha", [Input("x", "", {required: true})]), TabItem("b", "Beta", [table])])], Buttons([Button("Send", @ToAssistant("sent"))]))
        table = Table([Col("N", [${(1..15).joinToString { "\"row $it\"" }}])])
    """.trimIndent()

    private fun until(done: () -> Boolean) {
        screen.waitUntil(timeoutMillis = 60_000) { done() }
        screen.waitForIdle()
    }

    /** Turns the device to [rotation] and waits for the activity it recreates. */
    private fun rotate(rotation: Int, shown: Int) {
        val before = screen.activity
        InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(rotation)
        @Suppress("DEPRECATION")
        screen.waitUntil(timeoutMillis = 60_000) { screen.activity !== before && screen.activity.windowManager.defaultDisplay.rotation == shown }
        screen.waitForIdle()
    }

    @Test
    fun aPickedTabATablesPageAndClicksSurviveRecreationAndTheBackground() {
        val first = screen.activity
        val model = first.model
        screen.onMain { model.live.show(program) }
        // The viewport starts at the column's top, the tabs in it; Beta is
        // shown first (upstream's rule): turn the table to its second page.
        assertEquals("the column starts at its top", 0f, column.offset, 0.5f)
        screen.onNode(hasText("Beta") and isTab).assertIsSelected()
        assertTrue("Beta is in view at the start", column.holds(column.bounds("Beta")))
        column.tap(hasContentDescription("Next page"))
        // Hold the tabs, row 11 and the pager in view together where the
        // viewport can (the pager only when all three fit).
        val held = column.holdTogether("before recreation", listOf("Beta", "row 11"), optional = listOf("2 / 2"))
        screen.onNodeWithText("row 11").assertIsDisplayed()
        column.assertInkInPlace("before recreation", tabInk("Beta"), rowInk("row 11"))
        val offset = column.offset

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        assertNotSame(first, screen.activity)
        screen.onNode(hasText("Beta") and isTab).assertIsSelected()
        // The viewport is restored where it was: the same offset, the same
        // texts in view, without the test scrolling.
        assertEquals("the column's offset is restored", offset, column.offset, 1f)
        for (text in held) assertTrue("$text is in view where it was after recreation", column.holds(column.bounds(text)))
        screen.onNodeWithText("row 11").assertIsDisplayed()
        column.assertInkInPlace("after recreation", tabInk("Beta"), rowInk("row 11"))
        column.shown("2 / 2", "after recreation")
        column.showWithInk("after recreation", labelInk("Send"))

        // Turned to landscape and back: recreated twice, still Beta on page 2.
        for ((rotation, shown) in listOf(UiAutomation.ROTATION_FREEZE_90 to Surface.ROTATION_90, UiAutomation.ROTATION_FREEZE_0 to Surface.ROTATION_0)) {
            rotate(rotation, shown)
            screen.onNode(hasText("Beta") and isTab).assertIsSelected()
            column.showWithInk("after rotation $rotation", tabInk("Beta"), rowInk("row 11"))
            column.shown("2 / 2", "after rotation $rotation")
            column.showWithInk("after rotation $rotation", labelInk("Send"))
        }

        // Pick Alpha, then recreate: it is still shown and still recorded, so its field stops the click.
        column.tap(hasText("Alpha") and isTab)
        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        screen.onNode(hasText("Alpha") and isTab).assertIsSelected()
        column.tap(hasText("Send") and isButton, enabled = true)
        until { testForms["f"]?.fieldErrors?.isNotEmpty() == true }
        assertEquals(mapOf("x" to "This field is required"), testForms["f"]!!.fieldErrors)
        assertTrue(screen.activity.model.events.isEmpty())

        // Background and back: still Alpha, drawn where it was; back on Beta the click sends.
        column.holdTogether("before the background", listOf("Alpha", "Send"))
        val beforeBackground = column.offset
        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        screen.waitForIdle()
        screen.onNode(hasText("Alpha") and isTab).assertIsSelected()
        assertEquals("the column's offset is kept across the background", beforeBackground, column.offset, 1f)
        column.assertInkInPlace("back from the background", tabInk("Alpha"), labelInk("Send"))
        column.tap(hasText("Beta") and isTab)
        column.tap(hasText("Send") and isButton)
        until { model.events.isNotEmpty() }
        assertEquals("sent", model.events.single().humanFriendlyMessage)
    }

    @Test
    fun theControlsWorkDrawnInLandscape() {
        rotate(UiAutomation.ROTATION_FREEZE_90, Surface.ROTATION_90)
        val model = screen.activity.model
        screen.onMain { model.live.show(program) }
        assertEquals("the column starts at its top", 0f, column.offset, 0.5f)
        screen.onNode(hasText("Beta") and isTab).assertIsSelected()
        assertTrue("Beta is in view at the start", column.holds(column.bounds("Beta")))
        column.tap(hasContentDescription("Next page"))
        column.showWithInk("in landscape", tabInk("Beta"), rowInk("row 11"))
        column.shown("2 / 2", "in landscape")
        column.showWithInk("in landscape", labelInk("Send"))
        // Alpha's required field stops the click; on Beta it sends.
        column.tap(hasText("Alpha") and isTab)
        screen.onNode(hasText("Alpha") and isTab).assertIsSelected()
        column.showWithInk("in landscape on Alpha", tabInk("Alpha"))
        column.tap(hasText("Send") and isButton, enabled = true)
        until { testForms["f"]?.fieldErrors?.isNotEmpty() == true }
        assertEquals(mapOf("x" to "This field is required"), testForms["f"]!!.fieldErrors)
        assertTrue(model.events.isEmpty())
        column.tap(hasText("Beta") and isTab)
        column.tap(hasText("Send") and isButton)
        until { model.events.isNotEmpty() }
        assertEquals("sent", model.events.single().humanFriendlyMessage)
    }
}

/** A text and the colours its ink is drawn in: [colour] on [surface], both from [controlsScheme]. */
internal class Ink(val text: String, val surface: Color, val colour: Color)

/** A table cell's text: the content colour on the surface (a tinted row's 4% of onSurface lies on the same line). */
internal fun rowInk(text: String) = Ink(text, controlsScheme.surface, controlsScheme.onSurface)

/**
 * A tab's label: the library's Material primary scrollable tab row draws it
 * in primary on the surface (measured: the farthest pixel from the surface
 * in its glyphs is #6750A4, primary itself).
 */
internal fun tabInk(text: String) = Ink(text, controlsScheme.surface, controlsScheme.primary)

/** A filled button's label: its content colour (onPrimary) on its container (primary). */
internal fun labelInk(text: String) = Ink(text, controlsScheme.primary, controlsScheme.onPrimary)

/**
 * [ControlsActivity]'s scrolling column, scrolled by its own node (never an
 * inner scroller such as a table's or the tab row's, which Compose's
 * `performScrollTo` can pick), and what lies in its viewport.
 */
internal class ControlsColumn(private val rule: ComposeTestRule) {
    private fun node() = rule.onNodeWithTag(controlsColumnTag).fetchSemanticsNode()

    /** How far the column is scrolled, in pixels. */
    val offset: Float get() = node().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** How far it can scroll: 0 when the screen holds all of it. */
    val range: Float get() = node().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    /** The part of the root the column shows. */
    val viewport: Rect get() = node().boundsInRoot

    fun text(text: String) = rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()

    /** The unclipped bounds of the text node [text]. */
    fun bounds(text: String): Rect = text(text).unclippedBoundsInRoot()

    /** Whether [area] lies wholly in the viewport (to half a pixel). */
    fun holds(area: Rect): Boolean = with(viewport) {
        area.width > 0f && area.height > 0f && area.top >= top - 0.5f && area.bottom <= bottom + 0.5f && area.left >= left - 0.5f && area.right <= right + 0.5f
    }

    private fun union(areas: List<Rect>) = Rect(areas.minOf { it.left }, areas.minOf { it.top }, areas.maxOf { it.right }, areas.maxOf { it.bottom })

    /** Scrolls the column itself so that [area] lies in its viewport. */
    fun scrollToShow(area: Rect) {
        val view = viewport
        assertTrue("$area fits the viewport $view", area.height <= view.height + 0.5f)
        val dy = when {
            area.top < view.top -> area.top - view.top
            area.bottom > view.bottom -> area.bottom - view.bottom
            else -> 0f
        }
        if (dy != 0f) {
            rule.onNodeWithTag(controlsColumnTag).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, dy) }
            rule.waitForIdle()
        }
    }

    /** Scrolls to the node [matcher] finds (merged), checks it is wholly in view, and clicks it. */
    fun tap(matcher: SemanticsMatcher, enabled: Boolean = false) {
        val node = rule.onNode(matcher)
        scrollToShow(node.fetchSemanticsNode().unclippedBoundsInRoot())
        assertTrue("$matcher is in view to be tapped", holds(node.fetchSemanticsNode().unclippedBoundsInRoot()))
        if (enabled) node.assertIsEnabled()
        node.performClick()
        rule.waitForIdle()
    }

    /**
     * Scrolls the column once so that [texts], and [optional] too when all
     * fit, lie in its viewport together; fails when [texts] alone don't fit.
     * Returns the texts held.
     */
    fun holdTogether(context: String, texts: List<String>, optional: List<String> = emptyList()): List<String> {
        val all = texts + optional
        val held = if (union(all.map(::bounds)).height <= viewport.height) all else texts
        if (held != all) logInk("$context: ${optional.joinToString()} not held with ${texts.joinToString()}: together ${union(all.map(::bounds)).height} px, viewport ${viewport.height} px")
        scrollToShow(union(held.map(::bounds)))
        for (text in held) assertTrue("$text is in view $context: ${bounds(text)} in $viewport", holds(bounds(text)))
        return held
    }

    /**
     * One capture of the screen as it is, not scrolled: each target lies
     * wholly in the viewport and every glyph of it has ink of its colour.
     */
    fun assertInkInPlace(context: String, vararg targets: Ink) {
        val nodes = targets.map { text(it.text) }
        targets.forEachIndexed { i, target ->
            val box = nodes[i].unclippedBoundsInRoot()
            assertTrue("${target.text} has a size $context: $box", box.width > 0f && box.height > 0f)
            assertTrue("${target.text} lies in the viewport $context: $box in $viewport", holds(box))
        }
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        targets.forEachIndexed { i, target ->
            assertGlyphInk("${target.text} $context", bitmap, glyphsOf(nodes[i]), target.surface, target.colour, fontPxOf(nodes[i]))
        }
    }

    /**
     * [targets] drawn with ink, seen together: in place when the column has
     * nothing to scroll (the screen holds it all, as 1080x2400 in portrait
     * does); otherwise the column is scrolled once to hold them all. One at
     * a time only when together they are taller than the viewport, which no
     * scroll can show at once (logged with both heights).
     */
    fun showWithInk(context: String, vararg targets: Ink) {
        if (range == 0f) return assertInkInPlace("$context (in place)", *targets)
        val together = union(targets.map { bounds(it.text) })
        if (together.height <= viewport.height) {
            logInk("$context: the column scrolls (range $range px), so it is scrolled to show ${targets.joinToString { it.text }} together")
            scrollToShow(together)
            return assertInkInPlace("$context (scrolled together)", *targets)
        }
        logInk("$context: ${targets.joinToString { it.text }} together are ${together.height} px, the viewport ${viewport.height} px: shown one at a time")
        for (target in targets) {
            scrollToShow(bounds(target.text))
            assertInkInPlace("$context (alone: together taller than the viewport)", target)
        }
    }

    /** The text [text] is displayed, wholly in view: in place when the column has nothing to scroll, else scrolled to (logged). */
    fun shown(text: String, context: String) {
        val node = rule.onNodeWithText(text)
        if (range != 0f) {
            logInk("$context: the column scrolls (range $range px), so it is scrolled to show $text")
            scrollToShow(node.fetchSemanticsNode().unclippedBoundsInRoot())
        }
        assertTrue("$text is in view $context", holds(node.fetchSemanticsNode().unclippedBoundsInRoot()))
        node.assertIsDisplayed()
    }
}

/**
 * Closing the activity and opening it again: a new activity has a new view
 * model, so a new live program, and the Tabs, Table and Buttons it draws start
 * afresh (the last tab, the first page), drawn whole, and work.
 */
@RunWith(AndroidJUnit4::class)
class ControlsReopenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @After
    fun forget() {
        testForms.clear()
    }

    private val program = """
        root = Stack([Tabs([TabItem("a", "Alpha", [TextContent("alpha text")]), TabItem("b", "Beta", [table])]), Buttons([Button("Send", @ToAssistant("sent"))])])
        table = Table([Col("N", [${(1..15).joinToString { "\"row $it\"" }}])])
    """.trimIndent()

    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private fun open(): ActivityScenario<ControlsActivity> {
        val scenario = ActivityScenario.launch(ControlsActivity::class.java)
        var model: ControlsViewModel? = null
        scenario.onActivity { model = it.model }
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { model!!.live.show(program) }
        compose.waitForIdle()
        return scenario
    }

    @Test
    fun aClosedAndReopenedActivityDrawsTheControlsAfresh() {
        val first = open()
        val column = ControlsColumn(compose)
        compose.onNode(hasText("Beta") and isTab).assertIsSelected()
        column.tap(hasContentDescription("Next page"))
        column.tap(hasText("Alpha") and isTab)
        compose.onNode(hasText("Alpha") and isTab).assertIsSelected()
        first.close()

        val second = open()
        compose.onNode(hasText("Beta") and isTab).assertIsSelected()
        compose.onNode(hasText("Alpha") and isTab).assertIsNotSelected()
        // A new activity's column starts at its top, the tabs and the first
        // row in view together, not scrolled.
        assertEquals("the column starts at its top", 0f, column.offset, 0.5f)
        compose.onNodeWithText("row 1").assertIsDisplayed()
        column.assertInkInPlace("after reopening", tabInk("Beta"), rowInk("row 1"))
        column.shown("1 / 2", "after reopening")
        column.showWithInk("after reopening", labelInk("Send"))
        var events: List<HostEvent> = emptyList()
        second.onActivity { events = it.model.events }
        column.tap(hasText("Send") and isButton, enabled = true)
        compose.waitUntil(timeoutMillis = 60_000) { events.isNotEmpty() }
        assertEquals("sent", events.single().humanFriendlyMessage)
        second.close()
    }
}
