package dev.openui.compose

import dev.openui.compose.ffi.RuntimeSession
import dev.openui.compose.ffi.parse
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

/**
 * The tool provider driver at its edges (#81, the review's first round): a
 * refused attach, a dead or later-cancelled app scope, the app's pause
 * against the drawings', a configuration change, a late outcome the
 * driver's own guard stops, and virtual machine errors from a provider.
 * Same seam and harness as ToolProviderTest.
 */
class ToolDriverEdgesTest {
    private val world = DriverWorld()
    private val live get() = world.live
    private val query = "q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)"

    @After
    fun tearDown() = world.close()

    private fun str(text: String) = JsonPrimitive(text)

    private fun show(program: String) {
        world.onMain { show(program) }?.let { throw it }
    }

    // 1 and 6: a refused attach leaves nothing behind; the interval's range.

    @Test
    fun aMinimumIntervalOutsideTheCoresRangeIsAnInvalidArgumentAndLeavesNothingInTheScope() {
        show(query)
        val refusedValues = listOf(
            0.milliseconds, (-5).milliseconds, Duration.parse("1.5ms"), Duration.INFINITE, 30.days,
            (Int.MAX_VALUE.toLong() + 1).milliseconds,
        )
        for (interval in refusedValues) {
            val refused = world.onMain { attachToolProvider(world.scope, interval, world.main.time, provider = FakeTools()) }
            assertTrue("$interval left nothing in the app's scope", world.scopeJob.children.none())
            assertFalse(live.hasToolProvider)
            assertEquals("$interval", OpenUIException.Kind.InvalidArgument, (refused as? OpenUIException)?.kind)
        }
        // The ends of the range are taken.
        for (interval in listOf(1.milliseconds, Int.MAX_VALUE.toLong().milliseconds)) {
            world.attach(interval, FakeTools())
            assertTrue(live.hasToolProvider)
            world.onMain { detachToolProvider() }
        }
    }

    @Test
    fun aCoroutineScopeAroundARefusedAttachCompletes() {
        show(query)
        var refused: OpenUIException? = null
        val outer = CoroutineScope(world.main).launch {
            coroutineScope {
                try {
                    live.attachToolProvider(this, Duration.ZERO, world.main.time, provider = FakeTools())
                } catch (error: OpenUIException) {
                    refused = error
                }
            }
        }
        world.idle()
        assertTrue("the coroutineScope finished: nothing of the driver is left in it", outer.isCompleted)
        assertEquals(OpenUIException.Kind.InvalidArgument, refused?.kind)
    }

    @Test
    fun theDefaultMinimumIsTheCoresOwnDefault() {
        // A query asking for 1 ms is raised to the minimum: the Kotlin
        // default gives the deadline the core gives with its own default.
        val program = "q = Query(\"read\", {}, \"none\", 0.001)\nroot = Text(\"Got \" + q)"
        show(program)
        val tools = FakeTools()
        world.onMain { attachToolProvider(world.scope, timeSource = world.main.time, provider = tools) }
        tools.answer("read", str("a"))
        world.idle()
        val kotlinDeadline = world.main.sleeping.single()

        val core = RuntimeSession(live.library.inner, null)
        try {
            val parsed = parse(program, live.library.inner, null)
            parsed.program.use { core.replaceProgram(it, null, null, false) }
            core.attachToolProvider() // the core's default minimum
            core.evaluate().evaluation.close()
            val call = core.takeQueryUpdate().calls.single()
            core.finishToolCall(call, "{\"value\":\"a\"}")
            val coreDeadline = core.takeQueryUpdate().nextRefreshDueMs
            assertEquals(coreDeadline?.toLong(), kotlinDeadline)
            assertEquals(1000L, kotlinDeadline)
        } finally {
            core.dispose()
        }
    }

    // 5: a dead scope, and one cancelled later.

    @Test
    fun attachingToACancelledScopeIsRefused() {
        show(query)
        val tools = FakeTools()
        val deadJob = Job().also { it.cancel() }
        val refused = world.onMain { attachToolProvider(CoroutineScope(world.main + deadJob), timeSource = world.main.time, provider = tools) }
        assertEquals(OpenUIException.Kind.InvalidArgument, (refused as? OpenUIException)?.kind)
        assertFalse(live.hasToolProvider)
        assertTrue(tools.made.isEmpty())
    }

    @Test
    fun aScopeCancelledLaterDetachesTheProviderAndSaysSo() {
        show(query)
        val tools = FakeTools(ignoresCancellation = true)
        world.attach(tools)
        val call = tools.made.single()
        assertEquals(listOf("q"), live.queries.loading)

        world.scopeJob.cancel()
        world.idle()
        assertTrue(call.cancelled)
        assertFalse("detached", live.hasToolProvider)
        assertTrue("drawn as without a provider: nothing loading", live.queries.loading.isEmpty())
        assertEquals("Got none", world.drawn)
        assertEquals(listOf(OpenUIException.Kind.InvalidArgument), world.errors.map { it.kind })

        // The late answer has nowhere to go, and a new scope attaches afresh.
        val shown = live.root
        call.answer.complete(str("late"))
        world.idle()
        assertTrue(shown === live.root)
        val fresh = SupervisorJob()
        val again = FakeTools()
        world.onMain { attachToolProvider(CoroutineScope(world.main + fresh), timeSource = world.main.time, provider = again) }
        again.answer("read", str("new"))
        world.idle()
        assertEquals("Got new", world.drawn)
        fresh.cancel()
        world.idle()
    }

    // 3: the app's pause is its own; the drawings never undo it.

    @Test
    fun anAppPauseMadeWhileADrawingLeavesAndComesBackHolds() {
        // Input A: the drawing leaves and comes back, both changes queued,
        // and the app pauses from a coroutine already running on main.
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        live.drawingVisible(true)
        world.idle()
        live.drawingVisible(false)
        live.drawingVisible(true)
        CoroutineScope(world.main).launch(start = CoroutineStart.UNDISPATCHED) { live.pauseQueries() }
        world.idle()
        world.advanceBy(60_000)
        assertTrue("the app's pause holds", live.queriesPaused)
        assertTrue(tools.waiting.isEmpty())
    }

    @Test
    fun anAppResumeMadeWhileADrawingLeavesAndComesBackHolds() {
        // Input B: paused by the app; the drawing leaves and comes back, both
        // changes queued; the app resumes from a running main coroutine.
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        live.drawingVisible(true)
        world.idle()
        world.onMain { pauseQueries() }
        live.drawingVisible(false)
        live.drawingVisible(true)
        CoroutineScope(world.main).launch(start = CoroutineStart.UNDISPATCHED) { live.resumeQueries() }
        world.idle()
        world.advanceBy(60_000)
        assertFalse("the app's resume holds", live.queriesPaused)
        assertEquals("read", tools.waiting.single().name)
    }

    @Test
    fun theAppsPauseHoldsWhileTheDrawingsAreAwayAndBack() {
        show(query)
        world.attach(FakeTools())
        live.drawingVisible(true)
        world.idle()
        world.onMain { pauseQueries() }
        live.drawingVisible(false)
        world.idle()
        world.onMain { resumeQueries() }
        assertTrue("still paused: the drawing is away", live.queriesPaused)
        live.drawingVisible(true)
        world.idle()
        assertFalse(live.queriesPaused)
    }

    // 2: a configuration change is not leaving the screen.

    @Test
    fun aConfigurationChangeDuringAMutationRunsItsWholePlanOnce() {
        show("\$n = 0\nm = Mutation(\"save\")\nroot = Button(\"Go\", Action([@Run(m), @Set(\$n, 1), @ToAssistant(\"done\")]))")
        val tools = FakeTools()
        world.attach(tools)
        live.drawingVisible(true)
        world.idle()
        world.click()
        val save = tools.named("save")

        // The old activity's drawing is counted out for a configuration
        // change, and the new one's comes.
        live.drawingVisible(false, changingConfiguration = true)
        live.drawingVisible(true)
        world.idle()
        assertFalse(save.cancelled)
        assertFalse(live.queriesPaused)
        save.answer.complete(JsonPrimitive(true))
        world.idle()
        assertEquals(JsonPrimitive(1), live.value("\$n"))
        val outcome = world.actions.single()
        assertNull("no QueriesPaused", outcome.failure)
        assertEquals(listOf("continue_conversation"), outcome.events.map { (it["type"] as JsonPrimitive).content })
        assertEquals(1, tools.made.size)
    }

    @Test
    fun aConfigurationChangeDuringQueriesCancelsAndReissuesNothing() {
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        live.drawingVisible(true)
        world.idle()
        live.drawingVisible(false, changingConfiguration = true)
        world.idle()
        live.drawingVisible(true)
        world.idle()
        assertFalse(tools.made.single().cancelled)
        assertEquals(1, tools.made.size)
        // And leaving for real still pauses.
        live.drawingVisible(false)
        world.idle()
        assertTrue(live.queriesPaused)
        assertTrue(tools.made.single().cancelled)
    }

    // 4: the guard that ignores a late outcome, on a path not cancelled.

    @Test
    fun aDeliveryAlreadyInItsTurnWhenTheProgramIsDisposedAppliesNothing() {
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        val shown = live.root
        tools.answer("read", str("late"))
        // The provider's answer is written on the worker, then the delivery
        // takes its turn and waits for the worker: it is past every point
        // where cancellation could stop it.
        assertTrue(world.runMainUntilWorkWaits())
        assertTrue(world.work.runOne())
        assertTrue(world.runMainUntilWorkWaits())
        live.dispose()
        world.idle()
        assertTrue("nothing published after disposal", shown === live.root)
        assertEquals("Got none", world.drawn)
        assertTrue(world.actions.isEmpty())
        assertTrue(world.errors.toString(), world.errors.isEmpty())
        assertTrue(world.scopeJob.children.none())
    }

    // 7: virtual machine errors from a provider.

    @Test
    fun aStackOverflowFromAProviderIsAFailedCallAndGoesNoFurther() {
        show(query)
        val seen = mutableListOf<Throwable>()
        val appJob = SupervisorJob()
        val scope = CoroutineScope(world.main + appJob + CoroutineExceptionHandler { _, e -> seen += e })
        world.onMain {
            attachToolProvider(scope, timeSource = world.main.time) { _, _ ->
                fun deeper(n: Int): Int = deeper(n + 1) + 1
                JsonPrimitive(deeper(0))
            }
        }
        world.idle()
        val error = live.queries.errors.single()
        assertEquals("tool-error", error.code)
        assertEquals("Query \"read\" failed: java.lang.StackOverflowError", error.message)
        assertTrue(live.queries.loading.isEmpty())
        assertTrue("nothing reached the scope's handler: $seen", seen.isEmpty())
        assertTrue(appJob.isActive)
        appJob.cancel()
        world.idle()
    }

    // The confirm of #81 (a3, a1, a1b): state main must see at once is taken
    // on the calling thread, never only inside a queued turn.

    @Test
    fun disposingWhileAttachWaitsForItsTurnNeverCallsTheProviderAndLeavesNothingInTheScope() {
        show(query)
        val tools = FakeTools()
        var thrown: Throwable? = null
        CoroutineScope(world.main).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                live.attachToolProvider(world.scope, timeSource = world.main.time, provider = tools)
            } catch (error: Throwable) {
                thrown = error
            }
        }
        assertEquals("attach's turn is queued on the worker", 1, world.work.pending)
        live.dispose()
        world.idle()
        world.advanceBy(60_000)
        assertEquals("the provider is never called after dispose", 0, tools.made.size)
        assertTrue("nothing is left in the app's scope", world.scopeJob.children.none())
        assertEquals(OpenUIException.Kind.Disposed, (thrown as? OpenUIException)?.kind)
    }

    @Test
    fun aDrawingsReturnMadeJustBeforeADetachHoldsForTheNextProvider() {
        show(query)
        world.attach(FakeTools())
        live.drawingVisible(true)
        world.idle()
        live.drawingVisible(false)
        world.idle()
        assertTrue("away: paused", live.queriesPaused)
        // The drawing comes back, and the app detaches before that change has its turn.
        live.drawingVisible(true)
        CoroutineScope(world.main).launch(start = CoroutineStart.UNDISPATCHED) { live.detachToolProvider() }
        world.idle()
        val again = FakeTools()
        world.attach(again)
        assertFalse("the drawing is on screen", live.queriesPaused)
        assertEquals("the next provider is called", 1, again.made.size)
    }

    @Test
    fun aDrawingsLeaveMadeJustBeforeADetachHoldsForTheNextProvider() {
        show(query)
        world.attach(FakeTools())
        live.drawingVisible(true)
        world.idle()
        // The drawing leaves, and the app detaches before that change has its turn.
        live.drawingVisible(false)
        CoroutineScope(world.main).launch(start = CoroutineStart.UNDISPATCHED) { live.detachToolProvider() }
        world.idle()
        val again = FakeTools()
        world.attach(again)
        assertTrue("every drawing is away", live.queriesPaused)
        assertEquals("the next provider is not called while away", 0, again.made.size)
    }

    @Test
    fun anOutOfMemoryErrorEndsTheCallAsFailedThenGoesOnToTheScope() {
        show(query)
        val seen = mutableListOf<Throwable>()
        val appJob = SupervisorJob()
        val scope = CoroutineScope(world.main + appJob + CoroutineExceptionHandler { _, e -> seen += e })
        world.onMain {
            attachToolProvider(scope, timeSource = world.main.time) { _, _ -> throw OutOfMemoryError("pretend") }
        }
        world.idle()
        assertEquals("Query \"read\" failed: pretend", live.queries.errors.single().message)
        assertTrue("nothing stays loading", live.queries.loading.isEmpty())
        assertEquals(listOf("OutOfMemoryError"), seen.map { it.javaClass.simpleName })
        appJob.cancel()
        world.idle()
    }
}
