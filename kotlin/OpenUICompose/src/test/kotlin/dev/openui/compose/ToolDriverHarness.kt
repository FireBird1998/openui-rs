package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/*
 * What the tool provider driver's JVM tests run on: dispatchers and a clock
 * the test controls, so what runs, in which order, and what time it is, is
 * decided by the test and never by timing. Nothing here reads a real clock.
 */

/**
 * A dispatcher whose tasks wait until the test runs them, on the test's
 * thread, with a virtual clock: `delay` in a coroutine on it waits for
 * [advanceBy], and [time] is a time source that reads the same clock.
 */
@OptIn(InternalCoroutinesApi::class)
class TestQueue : CoroutineDispatcher(), Delay {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    private class Timed(val at: Long, val order: Long, val continuation: CancellableContinuation<Unit>)

    private val timed = PriorityQueue<Timed>(compareBy<Timed>({ it.at }, { it.order }))
    private var order = 0L

    /** The virtual time, in milliseconds since the test began. */
    var now: Long = 0
        private set

    val time: TestTimeSource = TestTimeSource()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.add(block)
    }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        val entry = Timed(now + timeMillis, order++, continuation)
        timed.add(entry)
        continuation.invokeOnCancellation { timed.remove(entry) }
    }

    /** Deadlines of the `delay`s waiting now, in order. */
    val sleeping: List<Long> get() = timed.filter { it.continuation.isActive }.map { it.at }.sorted()

    fun runOne(): Boolean = tasks.poll()?.run() != null

    /** Tasks waiting to run. */
    val pending: Int get() = tasks.size

    /** Moves the clock forward by [ms], waking each `delay` at its own time; [run] runs what each wake starts. */
    fun advanceBy(ms: Long, run: () -> Unit) {
        val target = now + ms
        while (true) {
            val next = timed.peek() ?: break
            if (next.at > target) break
            timed.poll()
            move(next.at)
            next.continuation.resume(Unit)
            run()
        }
        move(target)
        run()
    }

    private fun move(to: Long) {
        if (to > now) {
            time += (to - now).milliseconds
            now = to
        }
    }
}

/** A tool provider whose calls wait until the test answers them. */
class FakeTools(private val ignoresCancellation: Boolean = false) : ToolProvider {
    class Call(val id: Int, val name: String, val arguments: JsonElement?, private val job: Job) {
        val answer = CompletableDeferred<JsonElement>()
        /** The driver cancelled the coroutine running this call. */
        val cancelled: Boolean get() = job.isCancelled
        var returned = false
    }

    val made = mutableListOf<Call>()
    val waiting: List<Call> get() = made.filter { !it.answer.isCompleted && !it.cancelled }
    val cancelled: List<Int> get() = made.filter { it.cancelled }.map { it.id }

    override suspend fun call(toolName: String, arguments: JsonElement?): JsonElement {
        val call = Call(made.size + 1, toolName, arguments, currentCoroutineContext().job)
        made += call
        // Like a network request that completes anyway, a call can ignore
        // its cancellation and still return when answered.
        val value = if (ignoresCancellation) withContext(NonCancellable) { call.answer.await() } else call.answer.await()
        call.returned = true
        return value
    }

    fun named(name: String): Call = waiting.single { it.name == name }
    fun answer(name: String, value: JsonElement) = named(name).answer.complete(value)
    fun fail(name: String, error: Throwable) = named(name).answer.completeExceptionally(error)
}

/**
 * A live program on test-controlled "main" and worker queues, both run on
 * the test's thread, with a tool provider scope on main.
 */
class DriverWorld internal constructor(library: Library) {
    constructor(schema: String = SCHEMA) : this(Library(ComponentLibrary(schema), null, emptyList()))

    val main = TestQueue()
    val work = TestQueue()
    val scopeJob = SupervisorJob()
    val scope = CoroutineScope(main + scopeJob)
    val live = LiveProgram(library, null, null, emptyList(), work)
    val actions = mutableListOf<ActionOutcome>()
    val errors = mutableListOf<OpenUIException>()

    /** Runs main and the worker until neither has anything to do. */
    fun idle() {
        while (main.runOne() || work.runOne()) Unit
    }

    /** Runs main alone until the worker has a task waiting; false if main ran dry first. */
    fun runMainUntilWorkWaits(): Boolean {
        while (work.pending == 0) if (!main.runOne()) return false
        return true
    }

    /** Starts [call] on main and runs everything until idle; what it threw, if anything. */
    fun onMain(call: suspend LiveProgram.() -> Unit): Throwable? {
        var thrown: Throwable? = null
        val job: Job = CoroutineScope(main).launch {
            try {
                live.call()
            } catch (error: Throwable) {
                thrown = error
            }
        }
        idle()
        check(job.isCompleted) { "the call is still waiting" }
        return thrown
    }

    fun attach(provider: ToolProvider) = attach(1000.milliseconds, provider)

    fun attach(minimum: kotlin.time.Duration, provider: ToolProvider) {
        val world = this
        onMain {
            attachToolProvider(scope, minimum, main.time, { world.actions += it }, { world.errors += it }, provider)
        }?.let { throw it }
    }

    fun advanceBy(ms: Long) = main.advanceBy(ms) { idle() }

    /** The live program's text: the root's first prop, as a string. */
    val drawn: String? get() = (live.root?.props?.firstOrNull()?.value as? PropValue.Scalar)?.json?.content

    /**
     * Clicks the root's `action` prop with the live program's own [run]:
     * the session runs the plan, and a mutation's `@Run` goes to the
     * driver, which takes the update in the run's query turn.
     */
    internal fun click(message: String = "go"): ActionResult {
        var output: ActionResult? = null
        onMain {
            output = run("action", root!!, message)
        }?.let { throw it }
        return output!!
    }

    fun close() {
        live.dispose()
        scopeJob.cancel()
    }

    companion object {
        const val SCHEMA = """{"${'$'}defs":{"Text":{"properties":{"text":{}}},"Box":{"properties":{"value":{}}},""" +
            """"Button":{"properties":{"label":{},"action":{}}}}}"""
    }
}
