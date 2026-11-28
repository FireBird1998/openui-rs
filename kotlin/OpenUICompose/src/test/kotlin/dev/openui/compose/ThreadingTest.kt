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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * The threading rule (ADR 0020), proved with dispatchers the test controls:
 * nothing runs until the test runs it, so what runs where, and in which
 * order, is decided by the test and not by timing. "Main" is a queue the test
 * runs on its own thread, as Android's main looper runs a queue; the worker
 * is a queue the test runs on a thread of its own.
 */
class ThreadingTest {
    /** A dispatcher whose tasks wait until the test runs them, on whichever thread runs them. */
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
    private val workThread = Executors.newSingleThreadExecutor { Thread(it, "test-worker") }
    private val library = createLibrary(listOf(
        defineComponent("TextContent", "A paragraph of text.", listOf(PropDefinition("text", PropType.string))),
    ))
    private val live = LiveProgram(library, null, null, emptyList(), work)

    @After
    fun tearDown() {
        live.dispose()
        workThread.shutdownNow()
    }

    private fun onMain(call: suspend () -> Unit): Job = CoroutineScope(main).launch { call() }

    /** Bytes the current thread has allocated on the heap so far (HotSpot's count, not a clock). */
    private fun allocated(): Long =
        (ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean).currentThreadAllocatedBytes

    /** Runs the worker's next task on the worker thread; the bytes it allocated. */
    private fun runWork(): Long = workThread.submit<Long> {
        val before = allocated()
        assertTrue("a task was waiting for the worker", work.runOne())
        allocated() - before
    }.get()

    private fun text(): String? = (live.root?.prop("text") as? PropValue.Scalar)?.json?.content

    @Test
    fun evaluatingAndDecodingALargeTreeRunsOffTheMainThread() {
        // An evaluated tree of about 900 KB, inside the core's 1 MiB program limit.
        val words = "x".repeat(900_000)
        val show = onMain { live.show("root = TextContent(\"$words\")") }
        main.runAll()

        // The show is waiting for the worker, and the main queue is free.
        assertEquals("the core's work waits on the worker", 1, work.pending)
        assertEquals(0, main.pending)
        assertNull("nothing is published yet", live.root)
        var beats = 0
        repeat(3) { onMain { beats++ } }
        main.runAll()
        assertEquals("the main queue keeps running while the core works", 3, beats)

        // The worker parses, evaluates and decodes; still nothing is published.
        val workBytes = runWork()
        assertNull("nothing is published off the main thread", live.root)
        assertEquals("one task is left for main: publishing", 1, main.pending)

        val before = allocated()
        main.runAll()
        val mainBytes = allocated() - before
        assertTrue(show.isCompleted)
        assertEquals(words, text())
        // Decoding a 900 KB tree allocates megabytes (its text alone is 1.8 MB
        // of UTF-16); publishing it allocates almost nothing. Counted in bytes
        // allocated on each thread, not in time.
        println("show: the worker allocated $workBytes bytes, main $mainBytes")
        assertTrue("main only published: $mainBytes bytes", mainBytes < 100_000)
        assertTrue("the worker decoded the tree: $workBytes bytes", workBytes > 4_000_000)
    }

    @Test
    fun aStateWriteIsEvaluatedOffTheMainThreadToo() {
        onMain { live.show("\$t = \"a\"\nroot = TextContent(\$t)") }
        main.runAll(); runWork(); main.runAll()
        assertEquals("a", text())

        val words = "y".repeat(900_000)
        val set = onMain { live.set("\$t", JsonPrimitive(words)) }
        main.runAll()
        assertEquals(1, work.pending)
        assertEquals("a", text())
        val workBytes = runWork()
        val before = allocated()
        main.runAll()
        val mainBytes = allocated() - before
        assertTrue(set.isCompleted)
        assertEquals(words, text())
        println("set: the worker allocated $workBytes bytes, main $mainBytes")
        assertTrue("main only published: $mainBytes bytes", mainBytes < 100_000)
        assertTrue("the worker evaluated and decoded: $workBytes bytes", workBytes > 4_000_000)
    }

    @Test
    fun callsRunOneAtATimeInTheOrderTheyWereMade() {
        val first = onMain { live.show("\$t = \"first\"\nroot = TextContent(\$t)") }
        val second = onMain { live.set("\$t", JsonPrimitive("second")) }
        main.runAll()
        assertEquals("only the first call reaches the worker", 1, work.pending)
        runWork()
        main.runAll()
        assertTrue(first.isCompleted)
        assertEquals("first", text())
        assertEquals("then the second", 1, work.pending)
        runWork()
        main.runAll()
        assertTrue(second.isCompleted)
        assertEquals("second", text())
    }

    @Test
    fun aShowCancelledAfterTheCoreTookItIsStillShown() {
        onMain { live.show("root = TextContent(\"old\")") }
        main.runAll(); runWork(); main.runAll()

        val show = onMain { live.show("\$t = \"new\"\nroot = TextContent(\$t)") }
        main.runAll()
        assertEquals("the core has the show", 1, work.pending)
        show.cancel()
        runWork()
        main.runAll()
        assertTrue(show.isCancelled)
        assertEquals("what is shown is what the session took", "new", text())

        // And the session holds that program: evaluating it again reads $t.
        onMain { live.set("\$t", JsonPrimitive("later")) }
        main.runAll(); runWork(); main.runAll()
        assertEquals("later", text())
    }

    @Test
    fun aShowCancelledBeforeItsTurnChangesNothing() {
        val first = onMain { live.show("root = TextContent(\"first\")") }
        val second = onMain { live.show("root = TextContent(\"second\")") }
        main.runAll()
        second.cancel()
        runWork()
        main.runAll()
        assertTrue(first.isCompleted)
        assertTrue(second.isCancelled)
        assertEquals("the cancelled show never reached the core", 0, work.pending)
        assertEquals("first", text())
    }

    @Test
    fun disposingDuringACallDoesNotWaitAndTheCallFinishes() {
        onMain { live.show("root = TextContent(\"before\")") }
        main.runAll(); runWork(); main.runAll()

        val show = onMain { live.show("root = TextContent(\"during\")") }
        main.runAll()
        assertEquals(1, work.pending)
        // The call has started: disposing returns at once, on this thread,
        // with the worker idle; the call finishes and then releases the session.
        live.dispose()
        runWork()
        main.runAll()
        assertTrue(show.isCompleted)
        assertFalse(show.isCancelled)
        assertEquals("during", text())

        var refused: OpenUIException? = null
        onMain {
            try {
                live.set("\$t", JsonPrimitive(1))
            } catch (error: OpenUIException) {
                refused = error
            }
        }
        main.runAll()
        assertEquals("a later call is refused before it reaches the worker", 0, work.pending)
        assertEquals(OpenUIException.Kind.Disposed, refused?.kind)
        assertEquals("during", text())
    }
}
