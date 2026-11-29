package dev.openui.compose

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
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
        screen.onNode(hasText("Beta") and isTab).performClick()
        screen.waitForIdle()
        screen.onNode(hasText("Send") and isButton).performClick()
        until { model.events.isNotEmpty() }
        assertEquals("sent", model.events.single().humanFriendlyMessage)
    }
}
