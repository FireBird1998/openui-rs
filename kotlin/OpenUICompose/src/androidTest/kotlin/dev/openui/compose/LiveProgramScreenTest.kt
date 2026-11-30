package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The drawn screen seam for what needs a screen: a drawing recomposes when
 * the live program's state changes, and a live program kept in a view model
 * survives the activity being recreated, sent to the background and brought
 * back, and is disposed when the activity finishes. Every call is made from
 * the main dispatcher, as an app makes it (ADR 0020). Checked through the
 * semantics tree; the theme is the test's own, and nothing drawn animates.
 */
@RunWith(AndroidJUnit4::class)
class LiveProgramScreenTest {
    @get:Rule
    val screen = createAndroidComposeRule<LiveProgramActivity>()

    private val greeting = "\$name = \"Ada\"\nroot = TextContent(\"Hello, \" + \$name)"

    /** Makes a call on the main dispatcher and waits, on the test's thread, for it to finish. */
    private fun onMain(call: suspend () -> Unit) {
        runBlocking { CoroutineScope(AndroidUiDispatcher.Main).launch { call() }.join() }
        screen.waitForIdle()
    }

    @Test
    fun aKeptLiveProgramSurvivesTheActivityBeingRecreated() {
        val firstActivity = screen.activity
        val model = firstActivity.model
        onMain { model.live.show(greeting) }
        screen.onNodeWithText("Hello, Ada").assertIsDisplayed()

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()

        assertNotSame("the activity was recreated", firstActivity, screen.activity)
        assertSame("the view model was kept", model, screen.activity.model)
        assertFalse(model.cleared)
        // The new activity draws the same live program without showing it again.
        screen.onNodeWithText("Hello, Ada").assertIsDisplayed()
        onMain { model.live.set("\$name", JsonPrimitive("Grace")) }
        screen.onNodeWithText("Hello, Grace").assertIsDisplayed()
        screen.onNodeWithText("Hello, Ada").assertDoesNotExist()
    }

    @Test
    fun aKeptLiveProgramComesBackFromTheBackgroundWithWhatChangedMeanwhile() {
        val model = screen.activity.model
        onMain { model.live.show(greeting) }
        screen.onNodeWithText("Hello, Ada").assertIsDisplayed()

        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        // While the activity is stopped, the program's state still changes.
        onMain { model.live.set("\$name", JsonPrimitive("Hopper")) }
        assertEquals(JsonPrimitive("Hopper"), model.live.value("\$name"))
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        screen.waitForIdle()

        assertFalse(model.cleared)
        screen.onNodeWithText("Hello, Hopper").assertIsDisplayed()
    }

    @Test
    fun aLongTextIsLaidOutAgainAfterTheActivityIsRecreatedAndAfterTheBackground() {
        val model = screen.activity.model
        // Longer than Material's Text draws here, so laid out on a worker.
        val text = "word ".repeat(2_000).trim()
        assertTrue(text.length > longTextFrom)
        onMain { model.live.show("root = TextContent(\"$text\")") }
        screen.waitUntil(timeoutMillis = 60_000) { screen.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() }

        assertTrue("drawn with ink", inkOfLongText(text, "shown") > 0)

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        // A new composition, laid out again from nothing.
        screen.waitUntil(timeoutMillis = 60_000) { screen.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("drawn with ink after the activity is recreated", inkOfLongText(text, "recreated") > 0)

        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        screen.waitUntil(timeoutMillis = 60_000) { screen.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("drawn with ink after the background", inkOfLongText(text, "back from the background") > 0)
        assertFalse(model.cleared)
    }

    /**
     * The ink of the long text drawing [text], read where it is laid out
     * (unclipped bounds): it draws the lines in view once it is placed, so
     * this waits up to 60 s for ink to appear, then reads it once more.
     */
    private fun inkOfLongText(text: String, step: String): Int {
        val bounds = { screen.onNode(hasWholeText(text)).fetchSemanticsNode().unclippedBoundsInRoot() }
        runCatching { screen.waitUntil(timeoutMillis = 60_000) { screen.inkIn(bounds()) > 0 } }
        val ink = screen.inkIn(bounds())
        android.util.Log.i("OpenUICompose", "LiveProgramScreenTest long text $step: at ${bounds()} ink $ink")
        return ink
    }

    @Test
    fun finishingTheActivityDisposesTheLiveProgram() {
        val model = screen.activity.model
        onMain { model.live.show(greeting) }
        screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        assertTrue("the view model was cleared", model.cleared)
        var refused: OpenUIException? = null
        onMain {
            try {
                model.live.set("\$name", JsonPrimitive("Grace"))
            } catch (error: OpenUIException) {
                refused = error
            }
        }
        assertEquals(OpenUIException.Kind.Disposed, refused?.kind)
    }
}

/** Drawing a live program on its own, under the plain Compose test rule. */
@RunWith(AndroidJUnit4::class)
class LiveProgramDrawingTest {
    @get:Rule
    val compose = createComposeRule()

    private val library = createLibrary(listOf(
        defineComponent("TextContent", "A paragraph of text.", listOf(PropDefinition("text", PropType.string))),
    ))

    private fun onMain(call: suspend () -> Unit) {
        runBlocking { CoroutineScope(AndroidUiDispatcher.Main).launch { call() }.join() }
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun draw(live: LiveProgram) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test
    fun aStateWriteRedrawsEverythingThatReadsIt() {
        val live = LiveProgram(library)
        try {
            onMain { live.show("\$n = 1\nroot = TextContent(\"Count \" + \$n + \" of \" + \$n)") }
            draw(live)
            compose.onNodeWithText("Count 1 of 1").assertIsDisplayed()

            onMain { live.set("\$n", JsonPrimitive(2)) }
            compose.onNodeWithText("Count 2 of 2").assertIsDisplayed()
            compose.onNodeWithText("Count 1 of 1").assertDoesNotExist()
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aStreamingResponseIsRedrawnAsItGrows() {
        val live = LiveProgram(library)
        try {
            val whole = "root = TextContent(\"Arriving in pieces\")"
            onMain { live.show(whole.substring(0, whole.indexOf(" in") + 3), streaming = true) }
            draw(live)
            compose.onNodeWithText("Arriving in").assertIsDisplayed()
            assertTrue(live.root!!.partial)

            onMain { live.show(whole, streaming = false) }
            compose.onNodeWithText("Arriving in pieces").assertIsDisplayed()
            assertFalse(live.root!!.partial)
        } finally {
            live.dispose()
        }
    }

    @Test
    fun disposingWhileShowingKeepsTheDrawingAndRefusesWhatFollows() {
        val live = LiveProgram(library)
        onMain { live.show("root = TextContent(\"Drawn before\")") }
        draw(live)
        compose.onNodeWithText("Drawn before").assertIsDisplayed()

        // A show in progress, then disposal, both on the main thread: the
        // show has its turn (its work is on the worker) when dispose comes.
        var show: Job? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            show = CoroutineScope(AndroidUiDispatcher.Main).launch(start = CoroutineStart.UNDISPATCHED) {
                live.show("root = TextContent(\"Drawn during\")")
            }
            live.dispose()
        }
        runBlocking { show!!.join() }
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        assertFalse("the show in progress finished", show!!.isCancelled)
        compose.onNodeWithText("Drawn during").assertIsDisplayed()

        var refused: OpenUIException? = null
        onMain {
            try {
                live.show("root = TextContent(\"Drawn after\")")
            } catch (error: OpenUIException) {
                refused = error
            }
        }
        assertEquals(OpenUIException.Kind.Disposed, refused?.kind)
        compose.onNodeWithText("Drawn during").assertIsDisplayed()
        compose.onNodeWithText("Drawn after").assertDoesNotExist()
    }
}
