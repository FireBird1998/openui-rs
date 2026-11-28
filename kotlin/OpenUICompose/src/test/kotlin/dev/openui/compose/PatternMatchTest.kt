package dev.openui.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException

/**
 * A model-written `pattern` that backtracks without end (#253): its match
 * runs on the worker dispatcher, never on the caller's thread, outside the
 * call lock, so the live program's other calls go on; and it ends when the
 * click is cancelled or the live program disposed, with that cancellation
 * or Disposed, never a validation answer.
 *
 * HotSpot memoises the plain exponential loops (`^(a+)+$` on "a…a!" ends at
 * once on the JVM), which hides the hang; a backreference defeats that, so
 * `^(a+)+\1?$` is the pattern here. On ART the plain one hangs too: the
 * repeated-click measurement for #261 ran there. The 120 s caps only keep
 * a broken build from hanging the suite; nothing here is timed.
 */
class PatternMatchTest {
    private val main = Executors.newSingleThreadExecutor { Thread(it, "test-main") }
    private val mainDispatcher = main.asCoroutineDispatcher()
    private val live = liveProgram()

    @After
    fun tearDown() {
        live.dispose()
        main.shutdownNow()
    }

    private val program = """
        ${'$'}v = "${"a".repeat(40)}!"
        root = Form("f", [Input("v", ${'$'}v, {pattern: "^(a+)+\\1?${'$'}"})], Buttons([Button("Go", @ToAssistant("go"))]))
    """.trimIndent()

    /** The names of the threads now inside java.util.regex. */
    private fun matching(): List<String> = Thread.getAllStackTraces().filter { (_, frames) ->
        frames.any { it.className.startsWith("java.util.regex.") }
    }.keys.map { it.name }

    /** Waits, a bounded number of times, until [condition] holds; fails if it never does. */
    private fun await(what: String, condition: () -> Boolean) {
        repeat(1200) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail("never: $what")
    }

    private fun clickFromMain() = CoroutineScope(mainDispatcher).async {
        live.click(live.at("/buttons/buttons/0"), form = "f")
    }

    @Test
    fun aPatternMatchRunsOffTheCallersThreadAndOutsideTheLockAndEndsWhenTheClickIsCancelled() {
        runBlocking { live.show(program) }
        val click = clickFromMain()
        await("a thread is matching") { matching().isNotEmpty() }
        val threads = matching()
        println("matching on $threads")
        assertFalse("never on the caller's thread", threads.any { it.startsWith("test-main") })
        assertTrue("on the worker dispatcher: $threads", threads.all { it.startsWith("DefaultDispatcher-worker") })

        // The lock is free: another call goes through while the match runs.
        runBlocking { withTimeout(120_000) { live.set("\$other", JsonPrimitive(1)) } }
        assertEquals(JsonPrimitive(1), live.value("\$other"))
        assertTrue("still matching", matching().isNotEmpty())

        click.cancel()
        val ended = try {
            runBlocking { withTimeout(120_000) { click.await() } }
            "a result"
        } catch (_: CancellationException) {
            "cancelled"
        }
        assertEquals("the click ends with its cancellation, not an answer", "cancelled", ended)
        await("the match has ended") { matching().isEmpty() }
    }

    @Test
    fun disposingEndsAMatchInProgressWithDisposed() {
        runBlocking { live.show(program) }
        val click = clickFromMain()
        await("a thread is matching") { matching().isNotEmpty() }
        live.dispose()
        val error = try {
            runBlocking { withTimeout(120_000) { click.await() } }
            null
        } catch (e: OpenUIException) {
            e
        }
        assertNotNull("the click was refused", error)
        assertEquals(OpenUIException.Kind.Disposed, error!!.kind)
        await("the match has ended") { matching().isEmpty() }
    }
}
