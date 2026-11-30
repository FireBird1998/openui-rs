package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
private fun ComposeTestRule.onMainThenIdle(call: suspend () -> Unit) {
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
private fun ComposeTestRule.settle(live: LiveProgram) = onMainThenIdle {
    try {
        live.turn { Turn(null, Unit) }
    } catch (_: OpenUIException) {
    }
}

/**
 * After the live program is disposed: a new turn waits for the turns queued
 * before it, then is refused with [OpenUIException.Kind.Disposed] without
 * running. It does not wait for the screen, which is gone once the activity
 * is destroyed.
 */
private fun assertNewTurnRefusedAsDisposed(live: LiveProgram) {
    val ran = AtomicBoolean(false)
    var refused: OpenUIException? = null
    runBlocking {
        CoroutineScope(main).launch {
            try {
                live.turn { ran.set(true); Turn(null, Unit) }
            } catch (error: OpenUIException) {
                refused = error
            }
        }.join()
    }
    assertFalse("a new turn ran after the dispose", ran.get())
    assertEquals("a new turn is refused as disposed", OpenUIException.Kind.Disposed, refused?.kind)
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
        screen.onMainThenIdle {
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
        screen.onMainThenIdle {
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

    /**
     * Finishing the activity stops it, then destroys it. The stop pauses the
     * queries in a turn of their own on the main dispatcher, and destroying
     * it clears the view model, which disposes the live program. Which comes
     * first depends on the device (#382). One test finishes as an app does
     * and checks only what holds in either order; each order then has its
     * own test, forced with the test's own seams: a turn of the test's
     * holding the call lock, or the live program's worker held.
     */

    /**
     * Finishing the activity as an app does, straight from resumed: the
     * order of the stop's pause turn and the dispose is the device's, so
     * only what holds either way is checked, never what is loading (#382).
     * The call is cancelled, its late answer applies nothing, the provider
     * was called once, and a new turn is refused as disposed.
     */
    @Test
    fun finishingTheActivityDisposesTheLiveProgramAndCancelsTheCall() {
        val model = screen.activity.model
        val live = attached()
        val first = tools.waiting.single()
        val before = live.queries
        screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        assertTrue("the view model was cleared", model.cleared)
        assertTrue("the call in flight was cancelled", first.cancelled)
        first.answer.complete(JsonPrimitive("late"))
        screen.eventually("nothing left running in the app's scope") { scopeJob.children.none() }
        assertNewTurnRefusedAsDisposed(live)
        assertEquals("the late answer changed no value", before.values, live.queries.values)
        assertEquals("Got none", (live.root?.prop("text") as? PropValue.Scalar)?.json?.content)
        assertEquals(1, tools.made.size)
    }

    /**
     * The dispose comes before the stop's pause turn starts: the activity is
     * stopped while a turn of the test's holds the call lock, so the pause
     * turn waits for it; the activity is then destroyed, and the dispose
     * cancels the waiting turn, so it never runs. The query is still loading
     * as it was, the call is cancelled, and its late answer applies nothing
     * and publishes nothing.
     */
    @Test
    fun finishingTheActivityDisposesBeforeThePauseTurnAndCancelsTheCall() {
        val model = screen.activity.model
        val live = attached()
        val first = tools.waiting.single()
        val before = live.queries
        assertEquals(listOf("q"), before.loading)

        val entered = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val holding = CoroutineScope(main).launch {
            live.turn {
                entered.countDown()
                letGo.await()
                Turn(null, Unit)
            }
        }
        // The driver's coroutines in the app's scope: its watcher and the call.
        val driverJob = scopeJob.children.single()
        val running = driverJob.children.count()
        try {
            assertTrue("the test's turn has the call lock", entered.await(60, TimeUnit.SECONDS))
            // The stop launches the pause turn in the driver's scope on the
            // main dispatcher. Once the main thread is idle it has run up to
            // its first suspension, the call lock, which the test's turn
            // holds: one more coroutine, not finished, and nothing paused.
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            screen.waitForIdle()
            assertEquals("the pause turn was launched and is waiting", running + 1, driverJob.children.count())
            assertFalse("the pause turn has not run", live.queriesPaused)
            assertSame("nothing published while it waits", before, live.queries)
            screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
        } finally {
            letGo.countDown()
        }
        runBlocking { holding.join() }
        assertTrue("the view model was cleared", model.cleared)
        assertTrue("the call in flight was cancelled", first.cancelled)
        assertNewTurnRefusedAsDisposed(live)
        assertFalse("the pause turn never ran", live.queriesPaused)
        assertEquals(listOf("q"), live.queries.loading)
        assertSame("nothing was published after the dispose", before, live.queries)

        first.answer.complete(JsonPrimitive("late"))
        screen.eventually("nothing left running in the app's scope") { scopeJob.children.none() }
        assertNewTurnRefusedAsDisposed(live)
        assertSame("the late answer published nothing", before, live.queries)
        assertEquals(listOf("q"), live.queries.loading)
        assertEquals("Got none", (live.root?.prop("text") as? PropValue.Scalar)?.json?.content)
        assertEquals(1, tools.made.size)
    }

    /**
     * The stop's pause turn is admitted before the dispose and publishes
     * once after it (#385's rule, #268). The pause cancels the call in flight
     * from inside its own turn on the worker, after its claim; a cancellation
     * handler in the provider's call holds the turn there until the test lets
     * it go. The activity is destroyed, disposing the live program, while it
     * is held. Every publication is counted: none while held, exactly one
     * after the dispose (the queries paused, nothing loading). The provider
     * ignores its cancellation, as a network call might, and returns a late
     * answer after all that; its call's coroutine was cancelled at the pause,
     * so the answer is dropped there (the outcome is never written, no turn
     * is queued) and nothing more is published.
     */
    @Test
    fun finishingTheActivityDisposesDuringAnAdmittedPauseTurnWhichStillPublishes() {
        val model = screen.activity.model
        val live = model.live
        val inPauseTurn = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val released = AtomicReference<Boolean?>(null)
        val calls = AtomicInteger()
        val heldOn = AtomicReference<Thread?>(null)
        val answer = CompletableDeferred<JsonElement>()
        screen.onMainThenIdle {
            live.show(PROGRAM)
            live.attachToolProvider(scope) { _, _ ->
                calls.incrementAndGet()
                // A child of the call's coroutine whose cancellation handler
                // runs where the call is cancelled: the pause turn's core
                // part on the worker, once that turn was admitted.
                CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        continuation.invokeOnCancellation {
                            if (inPauseTurn.count == 1L) {
                                heldOn.set(Thread.currentThread())
                                inPauseTurn.countDown()
                                released.set(letGo.await(60, TimeUnit.SECONDS))
                            }
                        }
                    }
                }
                withContext(NonCancellable) { answer.await() }
            }
        }
        screen.eventually("the first call") { calls.get() == 1 }
        val before = live.queries
        assertEquals(listOf("q"), before.loading)

        // Counts every publication: each writes the display that queries reads.
        val displayState = HashSet<Any>()
        Snapshot.observe(readObserver = { displayState += it }) { live.queries }
        assertTrue("the display's state was found", displayState.isNotEmpty())
        val disposed = AtomicBoolean(false)
        val publishedBefore = AtomicInteger()
        val publishedAfter = AtomicInteger()
        val watching = Snapshot.registerGlobalWriteObserver { written ->
            if (written in displayState) (if (disposed.get()) publishedAfter else publishedBefore).incrementAndGet()
        }
        try {
            try {
                screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                assertTrue("the pause turn was admitted and is cancelling the call", inPauseTurn.await(60, TimeUnit.SECONDS))
                assertFalse("held on the worker, not the main thread", heldOn.get() === android.os.Looper.getMainLooper().thread)
                screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
                assertTrue("the view model was cleared", model.cleared)
                disposed.set(true)
            } finally {
                letGo.countDown()
            }
            screen.eventually("the pause turn published") { live.queriesPaused }
            val paused = live.queries
            assertNotSame("the pause turn published", before, paused)
            assertEquals(emptyList<String>(), paused.loading)
            assertEquals("the pause changed no value", before.values, paused.values)

            // The provider returns its late answer; the cancelled call drops it.
            answer.complete(JsonPrimitive("late"))
            screen.eventually("nothing left running in the app's scope") { scopeJob.children.none() }
            assertNewTurnRefusedAsDisposed(live)
            assertEquals("the test let the held pause turn go", true, released.get())
            assertEquals("nothing published while the pause turn was held", 0, publishedBefore.get())
            assertEquals("exactly one publication after the dispose", 1, publishedAfter.get())
            assertSame("the late answer published nothing", paused, live.queries)
            assertEquals("the late answer changed no value", before.values, live.queries.values)
            assertEquals("Got none", (live.root?.prop("text") as? PropValue.Scalar)?.json?.content)
            assertEquals(1, calls.get())
        } finally {
            watching.dispose()
        }
    }

    /**
     * The stop's pause turn is still waiting for the worker when the dispose
     * comes: the activity is stopped with the live program's worker held, so
     * the pause turn holds the call lock but has not been admitted (a driver
     * turn is admitted on the worker); the activity is then destroyed,
     * disposing the live program, and only then is the worker let go. The
     * cutoff refuses the pause turn: nothing is paused, the query is still
     * loading as it was, nothing is published. The call is cancelled by the
     * dispose, and its late answer applies nothing and publishes nothing.
     */
    @Test
    fun finishingTheActivityDisposesWhileThePauseTurnWaitsForTheWorkerAndRefusesIt() {
        val model = screen.activity.model
        val live = attached()
        val first = tools.waiting.single()
        val before = live.queries
        assertEquals(listOf("q"), before.loading)

        model.work.hold()
        try {
            screen.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            screen.eventually("the pause turn waiting for the worker") { model.work.waitingCount > 0 }
            assertFalse("the pause turn has not run", live.queriesPaused)
            screen.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
            assertTrue("the view model was cleared", model.cleared)
            // The pause turn has not run, so this cancellation is the dispose's.
            assertTrue("the dispose cancelled the call in flight", first.cancelled)
            assertSame("nothing published before the worker was let go", before, live.queries)
        } finally {
            model.work.release()
        }
        assertNewTurnRefusedAsDisposed(live)
        assertFalse("the pause turn was refused at the cutoff", live.queriesPaused)
        assertEquals(listOf("q"), live.queries.loading)
        assertSame("nothing was published after the dispose", before, live.queries)

        first.answer.complete(JsonPrimitive("late"))
        screen.eventually("nothing left running in the app's scope") { scopeJob.children.none() }
        assertNewTurnRefusedAsDisposed(live)
        assertSame("the late answer published nothing", before, live.queries)
        assertEquals(listOf("q"), live.queries.loading)
        assertEquals("Got none", (live.root?.prop("text") as? PropValue.Scalar)?.json?.content)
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
            compose.onMainThenIdle {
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
            compose.onMainThenIdle { live.pauseQueries() }
            shown = false
            compose.waitForIdle()
            shown = true
            compose.waitForIdle()
            compose.settle(live)
            assertTrue("the app's pause holds", live.queriesPaused)
            compose.onMainThenIdle { live.resumeQueries() }
            assertFalse(live.queriesPaused)
        } finally {
            live.dispose()
            scopeJob.cancel()
        }
    }
}
