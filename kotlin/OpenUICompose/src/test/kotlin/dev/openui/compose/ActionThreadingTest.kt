package dev.openui.compose

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * Clicks, field writes and a mutation that waits for the app, under the
 * threading rule (ADR 0020), with dispatchers the test controls, as
 * ThreadingTest does: the core's work runs on the worker, what it changed is
 * published on main, the host events are handed over on main after that,
 * and a plan waiting for the app holds no thread and no turn.
 */
class ActionThreadingTest {
    private class Queue : CoroutineDispatcher() {
        private val tasks = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add(block)
        }
        val pending: Int get() = tasks.size
        fun runOne(): Boolean = tasks.poll()?.run() != null
        fun runAll() {
            while (runOne()) Unit
        }
    }

    private val main = Queue()
    private val work = Queue()
    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
    private val workThread = Executors.newSingleThreadExecutor { Thread(it, "test-worker") }
    private val events = mutableListOf<Pair<HostEvent, String>>()
    private val live = LiveProgram(liveLibrary(), null, null, emptyList(), work)

    private val program = """
        ${'$'}n = 0
        m = Mutation("save")
        root = Stack([TextContent("n: " + ${'$'}n), Gauge(1, null, Action([@Set(${'$'}n, 1), @Run(m), @Set(${'$'}n, 2), @ToAssistant("saved")])), Input("name")])
    """.trimIndent()

    @After
    fun tearDown() {
        live.dispose()
        mainThread.shutdownNow()
        workThread.shutdownNow()
    }

    private fun onMain(call: suspend () -> Unit): Job = CoroutineScope(main).launch { call() }

    /** Runs main's queue on the main thread, as a looper would. */
    private fun runMain() = mainThread.submit { main.runAll() }.get()

    private fun runWork() = workThread.submit { assertTrue("a task was waiting for the worker", work.runOne()) }.get()

    private fun text(): String? = (live.at("/children/0").prop("text") as? PropValue.Scalar)?.json?.content

    private fun shown() {
        onMain { live.show(program) }
        runMain(); runWork(); runMain()
        live.onHostEvent = { events += it to Thread.currentThread().name }
    }

    @Test
    fun aClickRunsOnTheWorkerAndItsEventsArriveOnMainAfterThePublication() {
        shown()
        var seenWhenDelivered: String? = null
        live.onHostEvent = { events += it to Thread.currentThread().name; seenWhenDelivered = text() }
        val click = onMain { live.run("onTap", live.at("/children/1"), message = "") }
        runMain()
        assertEquals("the core's work waits on the worker", 1, work.pending)
        assertTrue("nothing is handed over before the core has run", events.isEmpty())
        runWork()
        assertTrue("nothing is handed over off main", events.isEmpty())
        assertEquals("n: 0", text())
        runMain()
        assertTrue(click.isCompleted)
        assertEquals("the mutation's event", listOf("run"), events.map { it.first.type })
        assertTrue("on main: ${events.single().second}", events.single().second.startsWith("test-main"))
        assertEquals("after what the step before it changed was shown", "n: 1", seenWhenDelivered)
    }

    @Test
    fun aPlanWaitingForTheAppHoldsNoThreadAndNoTurn() {
        shown()
        onMain { live.run("onTap", live.at("/children/1"), message = "") }
        runMain(); runWork(); runMain()
        val waiting = events.single().first
        assertTrue(waiting.awaitsResume)
        assertEquals("nothing is queued while it waits", 0 to 0, main.pending to work.pending)

        // The live program takes other calls meanwhile, in order.
        onMain { live.set("\$n", JsonPrimitive(7)) }
        runMain(); runWork(); runMain()
        assertEquals("n: 7", text())

        // The app's outcome arrives later; the plan carries on from there.
        val resume = onMain { live.resume(waiting, succeeded = true) }
        runMain()
        assertEquals(1, work.pending)
        runWork()
        assertEquals("n: 7", text())
        runMain()
        assertTrue(resume.isCompleted)
        assertEquals("n: 2", text())
        assertEquals(listOf("run", "continue_conversation"), events.map { it.first.type })
        assertTrue("on main: ${events.last().second}", events.last().second.startsWith("test-main"))
    }

    @Test
    fun disposingWhileAPlanWaitsReturnsAtOnceAndEndsIt() {
        shown()
        onMain { live.run("onTap", live.at("/children/1"), message = "") }
        runMain(); runWork(); runMain()
        val waiting = events.single().first
        live.dispose()
        var refused: OpenUIException? = null
        onMain {
            try {
                live.resume(waiting, succeeded = true)
            } catch (error: OpenUIException) {
                refused = error
            }
        }
        runMain()
        assertEquals("refused before it reaches the worker", 0, work.pending)
        assertEquals(OpenUIException.Kind.Disposed, refused?.kind)
        assertEquals("nothing more is handed over", 1, events.size)
        assertEquals("n: 1", text())
    }

    @Test
    fun aClickCancelledAfterTheCoreTookItIsStillShownAndItsEventsHandedOver() {
        shown()
        val click = onMain { live.run("onTap", live.at("/children/1"), message = "") }
        runMain()
        assertEquals(1, work.pending)
        click.cancel()
        runWork()
        runMain()
        assertTrue(click.isCancelled)
        assertEquals("what is shown is what the session did", "n: 1", text())
        assertEquals("and its events reached the app", listOf("run"), events.map { it.first.type })
    }

    @Test
    fun aFieldEnteredRunsOnTheWorkerAndIsPublishedOnMain() {
        shown()
        val input = live.at("/children/2")
        val before = live.state
        val enter = onMain { live.enter(JsonPrimitive("Ann"), input) }
        runMain()
        assertEquals(1, work.pending)
        runWork()
        assertSame("nothing is published off main", before, live.state)
        runMain()
        assertTrue(enter.isCompleted)
        assertEquals(JsonPrimitive("Ann"), live.state["name"]?.let { (it as kotlinx.serialization.json.JsonObject)["value"] })
        assertFalse(live.isCurrent(input))
        assertNull("no event for a field", events.firstOrNull())
    }
}
