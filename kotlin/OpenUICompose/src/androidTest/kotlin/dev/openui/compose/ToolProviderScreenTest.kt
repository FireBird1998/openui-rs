package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/** A tool provider whose calls wait until the test answers them; it ignores cancellation, as a network call might. */
class DeviceTools : ToolProvider {
    class Call(val name: String, private val job: Job) {
        val answer = CompletableDeferred<JsonElement>()
        val cancelled: Boolean get() = job.isCancelled
    }

    val made: MutableList<Call> = Collections.synchronizedList(mutableListOf())
    val waiting: List<Call> get() = synchronized(made) { made.filter { !it.answer.isCompleted && !it.cancelled } }

    override suspend fun call(toolName: String, arguments: JsonElement?): JsonElement {
        val call = Call(toolName, currentCoroutineContext().job)
        made += call
        return withContext(NonCancellable) { call.answer.await() }
    }
}

private const val PROGRAM = "q = Query(\"read\", {}, \"none\")\nroot = TextContent(\"Got \" + q)"

/** The main dispatcher, as an app's view model scope uses it. */
private val main = AndroidUiDispatcher.Main

/** Makes a call on the main dispatcher and waits for it, then for the screen. */
private fun ComposeTestRule.onMain(call: suspend () -> Unit) {
    runBlocking { CoroutineScope(main).launch { call() }.join() }
    waitForIdle()
}

/** Runs a shell command on the device, as the instrumentation. */
private fun shell(command: String) {
    InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).close()
}

/**
 * Clicks the root's `action` prop with the live program's own `run`, so
 * the driver takes the mutation's call in the run's query turn.
 */
private suspend fun LiveProgram.click() {
    run("action", root!!, "go")
}

/**
 * Waits (bounded, without waiting for idle) until the activity that
 * replaced [old] after a configuration change the system started is
 * resumed: the scenario then reports the new activity.
 */
private fun AndroidComposeTestRule<ActivityScenarioRule<LiveProgramActivity>, LiveProgramActivity>.recreatedFrom(old: LiveProgramActivity, why: String) {
    eventually("the activity recreated for $why and resumed") {
        activityRule.scenario.state == Lifecycle.State.RESUMED && activity !== old
    }
}

/** Waits until the calls made before it, the lifecycle's included, have had their turn. */
private fun ComposeTestRule.settle(live: LiveProgram) = onMain {
    try {
        live.turn { Turn(null, Unit) }
    } catch (_: OpenUIException) {
    }
}

/**
 * A bounded wait for something the main dispatcher and the worker do in
 * turn (a provider call starting): a failsafe for a stuck test, not a
 * measurement; nothing here checks how long anything took.
 */
private fun ComposeTestRule.eventually(what: String, condition: () -> Boolean) {
    waitUntil(what, 60_000) { condition() }
}

/**
 * The tool provider driver on the drawn screen: queries pause and resume with
 * the screen's lifecycle (background and foreground, the activity being
 * recreated as on rotation, the drawing leaving composition), and finishing
 * the activity disposes the live program, cancelling the call in flight and
 * leaving nothing running. Calls are made from the main dispatcher, as an app
 * makes them; checks are on the semantics tree and the live program.
 */
@RunWith(AndroidJUnit4::class)
class ToolProviderScreenTest {
    @get:Rule
    val screen = createAndroidComposeRule<LiveProgramActivity>()

    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(main + scopeJob)
    private val tools = DeviceTools()

    @After
    fun tearDown() {
        scopeJob.cancel()
    }

    private fun attached(): LiveProgram {
        val live = screen.activity.model.live
        screen.onMain {
            live.show(PROGRAM)
            live.attachToolProvider(scope, provider = tools)
        }
        screen.eventually("the first call") { tools.waiting.size == 1 }
        return live
    }

    @Test
    fun theBackgroundPausesQueriesAndTheForegroundResumesThem() {
        val live = attached()
        val first = tools.waiting.single()
        assertFalse(live.queriesPaused)

        screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        screen.settle(live)
        assertTrue("stopped: paused", live.queriesPaused)
        assertTrue("the call in flight was cancelled", first.cancelled)
        first.answer.complete(JsonPrimitive("late"))
        screen.settle(live)
        assertEquals("the late answer changed nothing", "Got none",
            (live.root?.prop("text") as? PropValue.Scalar)?.json?.content)

        screen.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        screen.settle(live)
        assertFalse("started again: resumed", live.queriesPaused)
        screen.eventually("the call made again") { tools.waiting.size == 1 }
        assertEquals(2, tools.made.size)
        tools.waiting.single().answer.complete(JsonPrimitive("fresh"))
        screen.eventually("the fresh result drawn") { live.queries.loading.isEmpty() }
        screen.waitForIdle()
        screen.onNodeWithText("Got fresh").assertIsDisplayed()
        screen.onNodeWithText("Got late").assertDoesNotExist()
    }

    /**
     * A rotation (the activity recreated for a configuration change) is not
     * leaving the screen (ruled on the review of #81): the query's call in
     * flight goes on, nothing is cancelled or made again, and its answer is
     * drawn by the new activity.
     */
    @Test
    fun recreatingTheActivityCancelsAndReissuesNothing() {
        val live = attached()
        val first = tools.waiting.single()
        val before = screen.activity

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        screen.settle(live)
        assertTrue("the activity was recreated", before !== screen.activity)
        assertFalse("nothing paused", live.queriesPaused)
        assertFalse("the call in flight goes on", first.cancelled)
        assertEquals("nothing made again", 1, tools.made.size)
        assertTrue(live.hasToolProvider)
        first.answer.complete(JsonPrimitive("after rotation"))
        screen.eventually("the result") { live.queries.loading.isEmpty() }
        screen.waitForIdle()
        screen.onNodeWithText("Got after rotation").assertIsDisplayed()
    }

    /** A mutation in flight across a rotation runs its whole plan once, with no QueriesPaused. */
    @Test
    fun aMutationInFlightAcrossARotationRunsItsWholePlanOnce() {
        val live = screen.activity.model.live
        val outcomes = Collections.synchronizedList(mutableListOf<ActionOutcome>())
        screen.onMain {
            live.show("\$n = 0\nm = Mutation(\"save\")\nroot = Button(\"Go\", Action([@Run(m), @Set(\$n, 1), @ToAssistant(\"done\")]))")
            live.attachToolProvider(scope, onAction = { outcomes += it }, provider = tools)
            live.click()
        }
        screen.eventually("the mutation's call") { tools.waiting.size == 1 }
        val save = tools.waiting.single()

        screen.activityRule.scenario.recreate()
        screen.waitForIdle()
        screen.settle(live)
        assertFalse("the mutation goes on", save.cancelled)
        assertTrue("no QueriesPaused", outcomes.isEmpty())
        save.answer.complete(JsonPrimitive(true))
        screen.eventually("the rest of the plan") { outcomes.isNotEmpty() }
        screen.settle(live)
        assertEquals(JsonPrimitive(1), live.value("\$n"))
        val outcome = outcomes.single()
        assertEquals(null, outcome.failure)
        assertEquals(listOf("continue_conversation"), outcome.events.map { (it["type"] as JsonPrimitive).content })
        assertEquals(1, tools.made.size)
    }

    /**
     * Dark mode recreates the activity for a configuration change too
     * (`isChangingConfigurations`): nothing pauses, and the call in flight
     * goes on.
     *
     * `cmd uimode night` returns before the system recreates the activity,
     * so the test waits (bounded) for the new activity to be resumed before
     * it lets the Compose rule wait for idle. Waiting for idle while the old
     * activity's window is being removed can hang for good: the rule posts a
     * frame callback to a Compose root it still has registered, and a view
     * whose window is gone keeps that callback queued and never runs it, so
     * the rule's loop never ends (the first gate hung there, in `finally`).
     */
    @Test
    fun switchingToDarkModeCancelsAndReissuesNothing() {
        val live = attached()
        val first = tools.waiting.single()
        val before = screen.activity
        try {
            shell("cmd uimode night yes")
            screen.recreatedFrom(before, "dark mode")
            screen.settle(live)
            assertFalse("nothing paused", live.queriesPaused)
            assertFalse("the call in flight goes on", first.cancelled)
            assertEquals("nothing made again", 1, tools.made.size)
        } finally {
            val dark = screen.activity
            shell("cmd uimode night no")
            screen.recreatedFrom(dark, "light mode")
        }
        screen.settle(live)
        assertFalse(first.cancelled)
        first.answer.complete(JsonPrimitive("after dark mode"))
        screen.eventually("the result") { live.queries.loading.isEmpty() }
        screen.waitForIdle()
        screen.onNodeWithText("Got after dark mode").assertIsDisplayed()
    }

    @Test
    fun finishingTheActivityDisposesTheLiveProgramAndCancelsTheCall() {
        val model = screen.activity.model
        val live = attached()
        val first = tools.waiting.single()
        screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        assertTrue("the view model was cleared", model.cleared)
        assertTrue("the call in flight was cancelled", first.cancelled)
        first.answer.complete(JsonPrimitive("late"))
        screen.eventually("nothing left running in the app's scope") { scopeJob.children.none() }
        assertEquals(listOf("q"), live.queries.loading)
        assertEquals(1, tools.made.size)
    }
}

/** Queries pause when the last drawing leaves composition and resume when one comes back. */
@RunWith(AndroidJUnit4::class)
class ToolProviderCompositionTest {
    @get:Rule
    val compose = createComposeRule()

    private val library = createLibrary(listOf(
        defineComponent("TextContent", "A paragraph of text.", listOf(PropDefinition("text", PropType.string))),
    ))

    @Test
    fun leavingCompositionPausesAndComingBackResumes() {
        val live = LiveProgram(library)
        val scopeJob = SupervisorJob()
        val tools = DeviceTools()
        var shown by mutableStateOf(true)
        var twice by mutableStateOf(false)
        try {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Surface {
                        if (shown) ElementView(live)
                        if (twice) ElementView(live)
                    }
                }
            }
            compose.onMain {
                live.show(PROGRAM)
                live.attachToolProvider(CoroutineScope(main + scopeJob), provider = tools)
            }
            compose.eventually("the first call") { tools.waiting.size == 1 }

            // A second drawing leaving does not pause: one is still on screen.
            twice = true
            compose.waitForIdle()
            twice = false
            compose.waitForIdle()
            compose.settle(live)
            assertFalse(live.queriesPaused)
            assertFalse(tools.made.single().cancelled)

            shown = false
            compose.waitForIdle()
            compose.settle(live)
            assertTrue("the last drawing left: paused", live.queriesPaused)
            assertTrue(tools.made.single().cancelled)

            shown = true
            compose.waitForIdle()
            compose.settle(live)
            assertFalse("a drawing came back: resumed", live.queriesPaused)
            compose.eventually("the call made again") { tools.waiting.size == 1 }
            tools.waiting.single().answer.complete(JsonPrimitive("back"))
            compose.eventually("the result") { live.queries.loading.isEmpty() }
            compose.waitForIdle()
            compose.onNodeWithText("Got back").assertIsDisplayed()

            // The app's own pause holds while the drawing comes and goes.
            compose.onMain { live.pauseQueries() }
            shown = false
            compose.waitForIdle()
            shown = true
            compose.waitForIdle()
            compose.settle(live)
            assertTrue("the app's pause holds", live.queriesPaused)
            compose.onMain { live.resumeQueries() }
            assertFalse(live.queriesPaused)
        } finally {
            live.dispose()
            scopeJob.cancel()
        }
    }
}
