package dev.openui.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException

/**
 * A model-written `pattern` that backtracks for a long time (#253): its
 * match runs on the library's one form-check thread, never the caller's
 * thread or `Dispatchers.Default`, and outside the call lock. A running
 * match can't be stopped; a click still waiting for the thread ends at once
 * when cancelled or disposed, without matching, and the click whose match
 * runs ends with Disposed when its match ends.
 *
 * HotSpot memoises the plain exponential loops (`^(a+)+$` on "a…a!" ends at
 * once on the JVM), which hides the hang; a backreference defeats that, so
 * `^(a+)+\1?$` is the pattern here, with lengths whose match ends by itself
 * (about 4 s and 18 s on the worker's HotSpot), so nothing is left running
 * for later tests. The repeated-click measurement on ART, where the plain
 * pattern hangs, is reported on #261. The 120 s caps and the bounded polls
 * only keep a broken build from hanging the suite; nothing here is timed.
 */
class PatternMatchTest {
    private val main = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
    private val mainDispatcher = main.asCoroutineDispatcher()
    private val live = liveProgram()

    @After
    fun tearDown() {
        live.dispose()
        await("no match is left running") { matching().isEmpty() }
        main.shutdownNow()
    }

    private fun program(length: Int) = """
        ${'$'}v = "${"a".repeat(length)}!"
        root = Form("f", [Input("v", ${'$'}v, {pattern: "^(a+)+\\1?${'$'}"})], Buttons([Button("Go", @ToAssistant("go"))]))
    """.trimIndent()

    /** The names of the threads now inside java.util.regex. */
    private fun matching(): List<String> = Thread.getAllStackTraces().filter { (_, frames) ->
        frames.any { it.className.startsWith("java.util.regex.") }
    }.keys.map { it.name }

    /** Waits, a bounded number of times, until [condition] holds; fails if it never does. */
    private fun await(what: String, condition: () -> Boolean) {
        repeat(2400) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail("never: $what")
    }

    private fun clickFromMain() = CoroutineScope(mainDispatcher).async {
        live.click(live.at("/buttons/buttons/0"), form = "f")
    }

    /** How [click] ended: its field errors, "cancelled", or the kind it was refused with. */
    private fun outcome(click: Deferred<ActionResult>): String = try {
        runBlocking { withTimeout(120_000) { click.await() } }.fieldErrors.toString()
    } catch (e: OpenUIException) {
        e.kind.name
    } catch (_: CancellationException) {
        "cancelled"
    }

    @Test
    fun aPatternIsMatchedOnTheLibrarysOneThreadOutsideTheLock() {
        runBlocking { live.show(program(28)) }
        val click = clickFromMain()
        await("a thread is matching") { matching().isNotEmpty() }
        val threads = matching()
        println("matching on $threads")
        // A coroutine debug suffix (" @coroutine#n") may follow the thread's name.
        assertEquals("one thread matches", 1, threads.size)
        assertEquals("on the library's form-check thread", PatternThread.NAME, threads.single().substringBefore(" @coroutine"))

        // The lock is free: another call goes through while the match runs.
        runBlocking { withTimeout(120_000) { live.set("\$other", JsonPrimitive(1)) } }
        assertEquals(JsonPrimitive(1), live.value("\$other"))

        assertEquals("the match ends by itself with upstream's answer", "{v=Invalid format}", outcome(click))
    }

    @Test
    fun clicksWaitingBehindARunningMatchEndAtOnceWhenCancelledOrDisposed() {
        runBlocking { live.show(program(30)) }
        val running = clickFromMain()
        await("a thread is matching") { matching().isNotEmpty() }
        val cancelled = clickFromMain()
        val disposed = clickFromMain()

        cancelled.cancel()
        assertEquals("cancelled", outcome(cancelled))
        assertTrue("it ended while the first match still runs", matching().isNotEmpty())

        live.dispose()
        assertEquals("a waiting click checks nothing once disposed", "Disposed", outcome(disposed))
        assertTrue("it ended while the first match still runs", matching().isNotEmpty())

        // The running match can't be stopped; when it ends, its click ends Disposed, not with an answer.
        assertEquals("Disposed", outcome(running))
        await("the match has ended by itself") { matching().isEmpty() }
    }
}
