package dev.openui.compose

import dev.openui.compose.ffi.OpenUiException
import dev.openui.compose.ffi.RuntimeSession
import dev.openui.compose.ffi.parse
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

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
    fun aDeliveryQueuedOnTheWorkerWhenTheProgramIsDisposedAppliesNothing() {
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        val shown = live.root
        tools.answer("read", str("late"))
        // The provider's answer is written on the worker, then the delivery
        // takes the call mutex and waits for worker-side admission. It is
        // past every point where coroutine cancellation could stop it.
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

    /** The delivery samples this clock immediately before it can finish the receipt. */
    private class DeliveryClock : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
        var onRead: (() -> Unit)? = null

        override fun read(): Long {
            val callback = onRead
            onRead = null
            callback?.invoke()
            return 0
        }
    }

    @Test
    fun disposalDuringTheDeliveryClockSampleLeavesTheAnswerUnapplied() {
        show(query)
        val tools = FakeTools()
        val clock = DeliveryClock()
        world.onMain { attachToolProvider(world.scope, timeSource = clock, provider = tools) }?.let { throw it }
        val shown = live.root
        val queries = live.queries
        var disposed = false
        clock.onRead = {
            live.dispose()
            disposed = true
        }

        tools.answer("read", str("late"))
        world.idle()

        assertTrue("dispose returned before the clock sample completed", disposed)
        assertEquals("Got none", world.drawn)
        assertSame(shown, live.root)
        assertEquals(queries, live.queries)
        assertTrue(world.scopeJob.children.none())
    }

    @Test
    fun anAppTurnStartedByDriverCancellationIsRefused() {
        show(query)
        val app = TestQueue()
        var cancelled = false
        var refused: OpenUIException? = null
        world.onMain {
            attachToolProvider(world.scope, timeSource = world.main.time) { _, _ ->
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation {
                        cancelled = true
                        CoroutineScope(app).launch {
                            try {
                                live.show("root = Text(\"after\")")
                            } catch (error: OpenUIException) {
                                refused = error
                            }
                        }
                        app.runOne()
                    }
                }
            }
        }?.let { throw it }
        val shown = live.root

        live.dispose()
        world.idle()
        while (app.runOne()) Unit

        assertTrue("the driver cancelled the tool call inside dispose", cancelled)
        assertEquals("the app call started during disposal must be refused", OpenUIException.Kind.Disposed, refused?.kind)
        assertSame(shown, live.root)
        assertEquals("Got none", world.drawn)
    }

    @Test
    fun aDisposedFromAnotherProgramThrownByOnActionReachesOnError() {
        show("m = Mutation(\"save\")\nroot = Button(\"Go\", Action([@Run(m), @ToAssistant(\"done\")]))")
        val other = LiveProgram(live.library)
        other.dispose()
        val refused = world.onMain { other.set("\$unused", str("value")) } as OpenUIException
        assertEquals(OpenUIException.Kind.Disposed, refused.kind)
        val tools = FakeTools()
        world.onMain {
            attachToolProvider(world.scope, timeSource = world.main.time,
                onAction = { throw refused }, onError = { world.errors += it }, provider = tools)
        }?.let { throw it }
        world.click()
        tools.answer("save", JsonPrimitive(true))
        world.idle()

        assertEquals(listOf(refused), world.errors)
    }

    // Dispose's rule (#385): a turn admitted before dispose's cutoff finishes
    // and may publish once after dispose returns; nothing is admitted after
    // the cutoff. This test pins the first half for a tool answer; the next
    // one bounds it to a single publication with
    // a second delivery waiting at the call lock.

    @Test
    fun aDeliveryAlreadyApplyingItsAnswerStillPublishesAfterDisposal() {
        val text = defineComponent("Text", "", listOf(PropDefinition("text", PropType.string)))
        val disposeDuringRedraw = AtomicReference<(() -> Unit)?>(null)
        val draw = defineFunction("UseAnswer", "", listOf(FieldDefinition("answer", PropType.string)),
            returns = PropType.string) { args ->
            args.getValue("answer").also { answer ->
                if (answer == str("delivered")) disposeDuringRedraw.get()?.invoke()
            }
        }
        val delivery = DriverWorld(createLibrary(listOf(text), functions = listOf(draw)))
        try {
            delivery.onMain {
                show("q = Query(\"read\", {}, \"none\")\nroot = Text(@UseAnswer(q))")
            }?.let { throw it }
            val tools = FakeTools()
            delivery.attach(tools)
            assertEquals("none", delivery.drawn)
            val displaysDuringDispose = CopyOnWriteArrayList<String?>()
            disposeDuringRedraw.set {
                delivery.live.dispose()
                displaysDuringDispose += delivery.drawn
            }
            tools.answer("read", str("delivered"))
            delivery.idle()

            assertEquals(listOf("none"), displaysDuringDispose)
            assertEquals("delivered", delivery.drawn)
            assertTrue(delivery.errors.isEmpty())
            assertTrue(delivery.scopeJob.children.none())
        } finally {
            delivery.close()
        }
    }

    /**
     * The bound: one publication after dispose. When dispose runs, a first
     * answer holds its admitted turn on the worker, and a second answer (its
     * outcome already written) and an app call are both waiting at
     * calls.lock(). Dispose cancels the second delivery's wait there and the
     * app call is refused at lifetime.enter(); only the first turn publishes.
     */
    @Test
    fun aDeliveryWaitingAtTheCallLockWhenDisposeRunsIsRefusedAndOnlyTheAdmittedTurnPublishes() {
        val text = defineComponent("Text", "", listOf(PropDefinition("text", PropType.string)))
        val disposeDuringRedraw = AtomicReference<(() -> Unit)?>(null)
        val draw = defineFunction("UseAnswer", "", listOf(FieldDefinition("answer", PropType.string)),
            returns = PropType.string) { args ->
            args.getValue("answer").also { answer ->
                if (answer == str("first")) disposeDuringRedraw.getAndSet(null)?.invoke()
            }
        }
        val world2 = DriverWorld(createLibrary(listOf(text), functions = listOf(draw)))
        try {
            world2.onMain {
                show("a = Query(\"ra\", {}, \"none\")\nb = Query(\"rb\", {}, \"none\")\n" +
                    "root = Text(@UseAnswer(a) + \"/\" + b)")
            }?.let { throw it }
            val tools = FakeTools()
            world2.attach(tools)
            assertEquals("none/none", world2.drawn)
            var disposed = false
            disposeDuringRedraw.set {
                world2.live.dispose()
                disposed = true
            }
            tools.answer("ra", str("first"))
            tools.answer("rb", str("second"))
            // Both providers return on main and queue their outcomes' writing
            // on the worker; the worker writes both.
            while (world2.main.runOne()) Unit
            assertEquals(2, world2.work.pending)
            assertTrue(world2.work.runOne())
            assertTrue(world2.work.runOne())
            // Main runs both deliveries to the call lock: the first takes it and
            // queues its turn on the worker, the second waits there. An app
            // call then waits there too.
            var refused: OpenUIException? = null
            CoroutineScope(world2.main).launch {
                try {
                    world2.live.show("root = Text(\"app\")")
                } catch (error: OpenUIException) {
                    refused = error
                }
            }
            while (world2.main.runOne()) Unit
            assertEquals("only the first delivery's turn is on the worker", 1, world2.work.pending)
            val second = tools.made.single { it.name == "rb" }
            assertTrue("the second provider returned", second.returned)
            assertFalse("the second delivery is still waiting", second.cancelled)

            // The first turn's redraw disposes. Count what is published after.
            var last = world2.live.root
            var publishedAfter = 0
            while (world2.work.runOne() || world2.main.runOne()) {
                if (world2.live.root !== last) {
                    last = world2.live.root
                    if (disposed) publishedAfter++
                }
            }

            assertTrue("dispose ran inside the first answer's turn", disposed)
            assertTrue("dispose cancelled the second delivery's wait", second.cancelled)
            assertEquals("only the turn admitted at the cutoff publishes", 1, publishedAfter)
            assertEquals("first/none", world2.drawn)
            assertEquals(OpenUIException.Kind.Disposed, refused?.kind)
            assertTrue(world2.errors.isEmpty())
            assertTrue(world2.scopeJob.children.none())
        } finally {
            world2.close()
        }
    }

    @Test
    fun disposalClosesTheBindingTransport() {
        show(query)
        live.dispose()

        assertThrows(OpenUiException.Disposed::class.java) { live.session.version() }
    }

    @Test
    fun aBindingDisposedRefusalAbandonsTheDriverTurnQuietly() {
        show(query)
        val tools = FakeTools()
        world.attach(tools)
        val shown = live.root
        live.session.dispose()

        tools.answer("read", str("late"))
        world.idle()

        assertSame(shown, live.root)
        assertTrue(world.errors.isEmpty())
    }

    @Test
    fun aQueuedDrawingTurnIsRefusedByAStoppedDriverWhileTheLifetimeIsOpen() {
        show(query)
        world.attach(FakeTools())
        live.drawingVisible(true)
        live.drawingVisible(false)
        assertTrue("the drawing turn is waiting for the worker", world.runMainUntilWorkWaits())
        val shown = live.root

        checkNotNull(live.driver).stop()
        world.idle()

        assertFalse(live.queriesPaused)
        assertSame(shown, live.root)
        assertTrue(world.errors.isEmpty())
    }

    @Test
    fun aRefreshWokenBeforeDisposalDoesNotRunWhileStillQueued() {
        show("q = Query(\"read\", {}, \"none\", 5)\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        tools.answer("read", str("first"))
        world.idle()
        val shown = live.root
        val queries = live.queries
        world.main.advanceBy(5_000) {}
        assertTrue("the timer is waiting for the worker", world.runMainUntilWorkWaits())

        live.dispose()
        world.idle()

        assertSame(shown, live.root)
        assertEquals(queries, live.queries)
        assertEquals(1, tools.made.size)
        assertTrue(world.errors.isEmpty())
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
