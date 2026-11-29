package dev.openui.compose

import android.app.UiAutomation
import android.view.Surface
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
 */
@RunWith(AndroidJUnit4::class)
class ControlsScreenTest {
    @get:Rule
    val screen = createAndroidComposeRule<ControlsActivity>()

    @After
    fun forget() {
        testForms.clear()
        InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    }

    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private val program = """
        root = Form("f", [Tabs([TabItem("a", "Alpha", [Input("x", "", {required: true})]), TabItem("b", "Beta", [table])])], Buttons([Button("Send", @ToAssistant("sent"))]))
        table = Table([Col("N", [${(1..15).joinToString { "\"row $it\"" }}])])
    """.trimIndent()

    private fun until(done: () -> Boolean) {
        screen.waitUntil(timeoutMillis = 60_000) { done() }
        screen.waitForIdle()
    }

    @Test
    fun aPickedTabATablesPageAndClicksSurviveRecreationAndTheBackground() {
        val first = screen.activity
        val model = first.model
        screen.onMain { model.live.show(program) }
        // Beta is shown first (upstream's rule): turn the table to its second page.
        screen.onNode(hasText("Beta") and isTab).assertIsSelected()
        screen.onNodeWithContentDescription("Next page").performClick()
        screen.waitForIdle()
        screen.onNodeWithText("row 11").assertIsDisplayed()

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        assertNotSame(first, screen.activity)
        screen.onNode(hasText("Beta") and isTab).assertIsSelected()
        screen.onNodeWithText("row 11").assertIsDisplayed()
        screen.onNodeWithText("2 / 2").assertIsDisplayed()
        drawnWithInk(screen, "after recreation", "row 11", "Beta")
        labelHasInk(screen, "after recreation", "Send")

        // Turned to landscape and back: recreated twice, still Beta on page 2.
        for ((rotation, shown) in listOf(UiAutomation.ROTATION_FREEZE_90 to Surface.ROTATION_90, UiAutomation.ROTATION_FREEZE_0 to Surface.ROTATION_0)) {
            val before = screen.activity
            InstrumentationRegistry.getInstrumentation().uiAutomation.setRotation(rotation)
            @Suppress("DEPRECATION")
            screen.waitUntil(timeoutMillis = 60_000) { screen.activity !== before && screen.activity.windowManager.defaultDisplay.rotation == shown }
            screen.waitForIdle()
            screen.onNode(hasText("Beta") and isTab).assertIsSelected()
            screen.onNodeWithText("2 / 2").assertIsDisplayed()
            drawnWithInk(screen, "after rotation $rotation", "row 11", "Beta")
            labelHasInk(screen, "after rotation $rotation", "Send")
        }

        // Pick Alpha, then recreate: it is still shown and still recorded, so its field stops the click.
        screen.onNode(hasText("Alpha") and isTab).performClick()
        screen.waitForIdle()
        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        screen.onNode(hasText("Alpha") and isTab).assertIsSelected()
        screen.onNode(hasText("Send") and isButton).assertIsEnabled().performClick()
        until { testForms["f"]?.fieldErrors?.isNotEmpty() == true }
        assertEquals(mapOf("x" to "This field is required"), testForms["f"]!!.fieldErrors)
        assertTrue(screen.activity.model.events.isEmpty())

        // Background and back: still Alpha; back on Beta the click sends.
        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        screen.waitForIdle()
        screen.onNode(hasText("Alpha") and isTab).assertIsSelected()
        drawnWithInk(screen, "back from the background", "Alpha")
        labelHasInk(screen, "back from the background", "Send")
        screen.onNode(hasText("Beta") and isTab).performClick()
        screen.waitForIdle()
        screen.onNode(hasText("Send") and isButton).performClick()
        until { model.events.isNotEmpty() }
        assertEquals("sent", model.events.single().humanFriendlyMessage)
    }
}

/**
 * How many pixels inside the unclipped bounds of the text [text] are of
 * [colour] (each channel within 24 of it): a filled button's label is drawn
 * in its content colour (`onPrimary`), so these are the label's own ink, told
 * apart from the button's surface, and a label drawn transparent has none.
 */
internal fun labelInk(rule: ComposeTestRule, text: String, colour: androidx.compose.ui.graphics.Color): Int {
    val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
    val bounds = rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
    val argb = colour.toArgb()
    fun near(a: Int, b: Int, shift: Int) = kotlin.math.abs(((a shr shift) and 255) - ((b shr shift) and 255)) <= 24
    var count = 0
    for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(bitmap.height)) {
        for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(bitmap.width)) {
            val c = bitmap.getPixel(x, y)
            if (near(c, argb, 16) && near(c, argb, 8) && near(c, argb, 0)) count++
        }
    }
    return count
}

/** The filled button labelled [text], in the light theme, has its label's own ink (`onPrimary`), not only its surface. */
internal fun labelHasInk(rule: ComposeTestRule, context: String, text: String) {
    val scheme = androidx.compose.material3.lightColorScheme()
    assertTrue("$text's label has ink of its colour $context", labelInk(rule, text, scheme.onPrimary) > 0)
}

/** [texts] are drawn, each with dark ink (the light theme's text) inside its own unclipped bounds. */
internal fun drawnWithInk(rule: ComposeTestRule, context: String, vararg texts: String) {
    val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
    for (text in texts) {
        val bounds = rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
        assertTrue("$text has a size $context: $bounds", bounds.width > 0f && bounds.height > 0f)
        var dark = 0
        for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(bitmap.width)) {
                val c = bitmap.getPixel(x, y)
                val luminance = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
                if (luminance < 0.45 * 255) dark++
            }
        }
        assertTrue("$text has ink $context", dark > 0)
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
        compose.onNode(hasText("Beta") and isTab).assertIsSelected()
        compose.onNodeWithContentDescription("Next page").performClick()
        compose.onNode(hasText("Alpha") and isTab).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Alpha") and isTab).assertIsSelected()
        first.close()

        val second = open()
        compose.onNode(hasText("Beta") and isTab).assertIsSelected()
        compose.onNode(hasText("Alpha") and isTab).assertIsNotSelected()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithText("row 1").assertIsDisplayed()
        drawnWithInk(compose, "after reopening", "row 1", "Beta")
        labelHasInk(compose, "after reopening", "Send")
        var events: List<HostEvent> = emptyList()
        second.onActivity { events = it.model.events }
        compose.onNode(hasText("Send") and isButton).assertIsEnabled().performClick()
        compose.waitUntil(timeoutMillis = 60_000) { events.isNotEmpty() }
        assertEquals("sent", events.single().humanFriendlyMessage)
        second.close()
    }
}
