package dev.openui.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.openui.compose.ffi.ActionOutput
import dev.openui.compose.ffi.OpenUiException
import dev.openui.compose.ffi.QueryEffects
import dev.openui.compose.ffi.WantedToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Performs one tool call for a live program's queries and mutations: the
 * evaluated tool name and arguments in, the tool's result out. [arguments]
 * is null when the program gave none (undefined). Throw a
 * [ToolProviderException] to choose the failure; any other exception is a
 * failed call with the exception's message. The function is called in the
 * coroutine scope given to [attachToolProvider], once per call, and many
 * calls can be in flight at once: like any suspending function it should not
 * block its thread. Nothing times it out: a call that never returns leaves
 * its query loading. An app that wants a timeout applies it here (ADR 0013).
 */
public fun interface ToolProvider {
    public suspend fun call(toolName: String, arguments: JsonElement?): JsonElement
}

/**
 * The three ways a tool call fails, as upstream's tool provider reports
 * them. Each becomes the query's (or mutation's) error with upstream's code.
 */
public sealed class ToolProviderException(message: String) : Exception(message) {
    /**
     * No tool has this name. Code `tool-not-found`; the available names, in
     * order, become the error's hint.
     */
    public class ToolNotFound(public val availableTools: List<String>) :
        ToolProviderException("tool not found; available: " + availableTools.joinToString())

    /** The tool ran and reported an error, as an MCP tool's `isError` response does. Code `mcp-error`. */
    public class ToolReported(public val text: String) : ToolProviderException(text)

    /** The call itself failed. Code `tool-error`; this is also what any other exception becomes. */
    public class Failed(public val text: String) : ToolProviderException(text)
}

/**
 * What a live program's queries are doing, from the evaluation on screen
 * while a tool provider is attached. Empty without one.
 */
public class QueryStatus internal constructor(
    /** Statement values from the query snapshot, including defaults and mutation status. */
    public val values: JsonObject = JsonObject(emptyMap()),
    /** Statement ids of the queries waiting for a result, in upstream's order. */
    public val loading: List<String> = emptyList(),
    /** Of those, the ones that have shown a fetched result before. */
    public val refetching: List<String> = emptyList(),
    /** The queries' and mutations' errors, in upstream's order. */
    public val errors: List<QueryIssue> = emptyList(),
    /** The query evaluation's diagnostic, as the core gave it. */
    public val evaluationError: String? = null,
) {
    override fun toString(): String =
        "QueryStatus(${values.size} values, loading=$loading, refetching=$refetching, ${errors.size} errors)"
}

/** A query's or mutation's error, with upstream's fields. */
public class QueryIssue internal constructor(
    /** `query` or `mutation`. */
    public val source: String,
    /** `tool-not-found`, `mcp-error` or `tool-error`. */
    public val code: String,
    public val message: String,
    public val statementId: String?,
    /** The tool name as the program gave it (not always a string). */
    public val toolName: JsonElement?,
    public val hint: String?,
    /** The error as the core gave it. */
    public val json: JsonObject,
) {
    override fun toString(): String = "QueryIssue($source $code: $message)"
}

/**
 * What an action plan did after a mutation the tool provider performed for
 * it: the host events of the rest of its steps, or why it stopped. Plans
 * dropped because queries paused while their mutation was in flight arrive
 * here with a [failure] of kind [OpenUIException.Kind.QueriesPaused] at the
 * mutation's step (ADR 0013, "A step that cannot run").
 */
public class ActionOutcome internal constructor(
    /** The host events the plan produced, in order, as the core wrote them. */
    public val events: List<JsonObject>,
    /** The zero-based step that stopped the plan, when one did and the core named it. */
    public val failedStep: Int?,
    /** Why the plan stopped; null when it ran to its end. */
    public val failure: OpenUIException?,
    /** Work or result size cut the plan. */
    public val sizeLimited: Boolean,
    /** Nesting cut the plan. */
    public val depthLimited: Boolean,
)

/**
 * A tool provider performs the program's queries and mutations: the core
 * decides when to call which tool (ADR 0013), and this live program calls
 * [provider], reports each outcome and redraws. A settled program registers
 * its queries; [LiveProgram.queries] says what is loading and what failed. A
 * mutation's `@Run` waits for its call, and the plan carries on after it;
 * what it does then reaches [onAction].
 *
 * Calls run in [scope], each in a coroutine of its own, so a slow tool does
 * not hold up a fast one. Their outcomes are delivered one at a time with
 * the live program's other calls (ADR 0020): the outcome's JSON is written
 * and the core's work done off the calling thread, and what changed is
 * published on [scope]'s dispatcher, which should be the thread that owns
 * the live program (a view model's scope). A query's refresh interval is
 * kept by a timer in [scope] that sleeps with `delay` and reads the time
 * from [timeSource]: a test passes a scope whose dispatcher it controls and
 * a time source that agrees with it. The core raises any shorter interval
 * to [minimumRefreshInterval], a whole number of milliseconds from 1 ms to
 * about 24 days.
 *
 * Nothing times a call out. Calls in flight are cancelled, and their
 * outcomes ignored, when the live program is disposed, when queries pause
 * and on [detachToolProvider]. Errors with no caller to throw to (an
 * outcome the core refused to take, a timer's) reach [onError]. Refused with
 * [OpenUIException.Kind.RefusedWrite] while a provider is attached, and with
 * [OpenUIException.Kind.Disposed] after disposal.
 */
public suspend fun LiveProgram.attachToolProvider(
    scope: CoroutineScope,
    minimumRefreshInterval: Duration = 1.seconds,
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    onAction: (ActionOutcome) -> Unit = {},
    onError: (OpenUIException) -> Unit = {},
    provider: ToolProvider,
) {
    val minimum = minimumRefreshInterval.inWholeMilliseconds
    require(minimum >= 0 && minimum.milliseconds == minimumRefreshInterval) {
        "the minimum refresh interval must be a whole number of milliseconds"
    }
    turn { current ->
        if (driver != null) throw OpenUIException(OpenUIException.Kind.RefusedWrite, "a tool provider is already attached")
        val attached = QueryDriver(this, scope, work, timeSource, provider, onAction, onError)
        session.attachToolProviderAt(attached.now().toULong(), minimum.toULong())
        driver = attached
        try {
            val paused = queryPause.wanted
            if (paused) attached.pause()
            val redrawn = if (current.program != null) evaluated(current) else null
            attached.synced(current, redrawn, alreadyDrawn = true).also { turn ->
                turn.then { queryPause.paused = paused }
            }
        } catch (error: Throwable) {
            driver = null
            attached.stop()
            try {
                session.detachToolProvider()
            } catch (_: OpenUiException) {
            }
            throw error
        }
    }
}

/**
 * Cancels the calls in flight, ignoring their outcomes, and detaches the
 * tool provider: the session forgets the queries' results and the program
 * is drawn again as it is without one. Does nothing without one.
 */
public suspend fun LiveProgram.detachToolProvider() {
    turn { current ->
        val attached = driver ?: return@turn Turn(null, Unit)
        session.detachToolProvider()
        attached.stop()
        driver = null
        Turn(if (current.program != null) evaluated(current) else null, Unit)
    }
}

/** Whether a tool provider is attached. */
public val LiveProgram.hasToolProvider: Boolean get() = driver != null

/**
 * Runs again every query that has an error, as upstream's Retry button does
 * (with no errors, every query). Does nothing without a tool provider.
 */
public suspend fun LiveProgram.retryFailedQueries() {
    turn { current ->
        queryTurn(current) {
            if (driver != null) session.retryFailedQueries()
            Turn(null, Unit)
        }
    }
}

/**
 * Whether queries are paused, by [pauseQueries] or because every
 * `ElementView(live)` drawing this program has left the screen (left
 * composition, or its lifecycle is stopped). While paused no refresh fires,
 * calls in flight are cancelled and results already loaded stay. Compose
 * state, read on the owning thread.
 */
public val LiveProgram.queriesPaused: Boolean get() = queryPause.paused

/**
 * Pauses the queries until [resumeQueries], as when the app goes to the
 * background. A drawing coming back on screen does not resume them. A plan
 * whose mutation is in flight is ended, and reaches the tool provider's
 * `onAction` with a [OpenUIException.Kind.QueriesPaused] failure.
 */
public suspend fun LiveProgram.pauseQueries() {
    applyQueryPause(queryPause.setByApp(true))
}

/**
 * Undoes [pauseQueries]. Queries resume unless every drawing of this
 * program is off screen; they fetch what they still need and refresh.
 */
public suspend fun LiveProgram.resumeQueries() {
    applyQueryPause(queryPause.setByApp(false))
}

/**
 * Pauses or resumes the queries as [wanted] says: what the app and the
 * drawings wanted when the change was made. One call; changes are applied in
 * the order they were made, each as it was, so a drawing that leaves and
 * comes back (a rotation) always pauses and then resumes, however soon it
 * comes back.
 */
internal suspend fun LiveProgram.applyQueryPause(wanted: Boolean) {
    turn { current ->
        val attached = driver
        if (attached == null || attached.paused == wanted) {
            Turn(null, Unit).also { it.then { queryPause.paused = wanted } }
        } else {
            if (wanted) attached.pause() else attached.resume()
            attached.synced(current, null).also { it.then { queryPause.paused = wanted } }
        }
    }
}

/**
 * The drawings' share in pausing: a drawing that comes on screen or leaves
 * it. Queries pause when the last drawing leaves, and resume when one comes
 * back, unless the app paused them. Called on the owning thread.
 */
internal fun LiveProgram.drawingVisible(visible: Boolean) {
    if (!queryPause.drawing(visible)) return
    val wanted = queryPause.wanted
    val attached = driver
    if (attached == null) {
        queryPause.paused = wanted
        return
    }
    attached.launch { applyQueryPause(wanted) }
}

/**
 * Why queries are paused: the app said so, or every drawing is off screen.
 * The counts change on the owning thread; a turn reads [wanted] on the worker.
 */
internal class QueryPause {
    private var byApp = false
    private var visible = 0
    private var hiddenByDrawings = false

    /** Whether queries are paused now, as last applied: Compose state. */
    var paused: Boolean by mutableStateOf(false)

    val wanted: Boolean @Synchronized get() = byApp || hiddenByDrawings

    /** The app paused or resumed; what is wanted now. */
    @Synchronized fun setByApp(value: Boolean): Boolean {
        byApp = value
        return wanted
    }

    /** A drawing came on screen or left it; true when that changes [wanted]'s drawing part. */
    @Synchronized fun drawing(isVisible: Boolean): Boolean {
        if (isVisible) {
            visible += 1
            if (!hiddenByDrawings) return false
            hiddenByDrawings = false
            return true
        }
        visible = maxOf(0, visible - 1)
        if (visible > 0 || hiddenByDrawings) return false
        hiddenByDrawings = true
        return true
    }
}

/**
 * What one call of a live program produced: the display to publish (none
 * for null), what the call returns, the host events to hand to the live
 * program's `onHostEvent` after the publication, an error to throw after
 * them, what to do on the caller's dispatcher while the call still has its
 * turn (start tool calls, arm the refresh timer), and what to report after
 * the turn ends (to the tool provider's callbacks, so app code never runs
 * while the turn is held).
 */
internal class Turn<out T>(
    val display: LiveProgram.Display?,
    val value: T,
    val events: List<HostEvent> = emptyList(),
    val thrown: Throwable? = null,
) {
    private val dispatches = ArrayList<() -> Unit>(0)
    private val reports = ArrayList<() -> Unit>(0)

    fun then(action: () -> Unit) {
        dispatches += action
    }

    fun afterwards(action: () -> Unit) {
        reports += action
    }

    fun dispatch() = dispatches.forEach { it() }

    fun report() = reports.forEach { it() }

    /** This turn's display, error, dispatches and reports, returning [value] and handing over [events]. */
    fun <R> carrying(value: R, events: List<HostEvent>): Turn<R> =
        Turn(display, value, events, thrown).also { it.dispatches += dispatches; it.reports += reports }
}

/**
 * A call of the live program that reaches the core (every one of
 * LiveProgram's calls, a click's two turns included, and Retry), with the
 * queries kept up to date around it: the query clock is advanced first (the
 * call can register a new refresh interval), and the session's query update
 * is taken after it, even when the call is refused, because the session
 * hands each wanted call out once.
 */
internal fun <T> LiveProgram.queryTurn(current: LiveProgram.Display, operation: (LiveProgram.Display) -> Turn<T>): Turn<T> {
    val attached = driver ?: return operation(current)
    var thrown: Throwable? = null
    var produced: Turn<T>? = null
    try {
        core {
            attached.advanceClock()
            produced = operation(current)
        }
    } catch (error: OpenUIException) {
        thrown = error
    }
    val done = produced
    val synced = attached.synced(current, done?.display, thrown = thrown ?: done?.thrown)
    // A refused call returns nothing: its error is thrown after the turn.
    @Suppress("UNCHECKED_CAST")
    return if (done != null) synced.carrying(done.value, done.events) else synced.carrying(null as T, emptyList())
}

/**
 * The thin loop between a live program's session and an app's tool
 * provider (ADR 0013). It holds no scheduling rules: it performs the calls
 * the session wants, reports each outcome, arms one timer for the deadline
 * the session reports and tells the session the time when it fires. Every
 * use of the session is a turn of the live program (ADR 0020). Its calls and
 * timer are coroutines under one job of its own in the app's scope, so
 * stopping cancels all of them at once and leaves nothing behind.
 */
internal class QueryDriver(
    private val live: LiveProgram,
    scope: CoroutineScope,
    private val work: CoroutineDispatcher,
    timeSource: TimeSource.WithComparableMarks,
    private val provider: ToolProvider,
    private val onAction: (ActionOutcome) -> Unit,
    private val onError: (OpenUIException) -> Unit,
) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val scope = CoroutineScope(scope.coroutineContext + job)
    private val origin = timeSource.markNow()

    /** A call the session wants: its handle, and what it asks for, read on the worker. */
    private class Pending(val handle: WantedToolCall, val name: String, val arguments: String?)

    private class Timer(val deadline: ULong) {
        var job: Job? = null
    }

    // Guarded by `this`: the calls in flight and the timer change on the
    // worker (inside a turn) and on the caller's dispatcher (dispatching).
    private val calls = HashMap<Pending, Job>()
    private var timer: Timer? = null
    private var stopped = false

    /** The last time told to the session, in milliseconds since attaching. */
    @Volatile private var lastTime = 0L

    @Volatile var paused: Boolean = false
        private set

    /** Milliseconds since attaching, never going back. */
    fun now(): Long = maxOf(lastTime, origin.elapsedNow().inWholeMilliseconds)

    /** Runs [block] in the driver's own scope, reporting what it throws. */
    fun launch(block: suspend () -> Unit) {
        scope.launch { reporting(block) }
    }

    /** Tells the session the time, if it moved: a draw, write or completion can install a refresh interval between timer wakes. In a turn. */
    fun advanceClock() {
        val time = now()
        if (time <= lastTime) return
        live.session.advanceQueryClock(time.toULong())
        lastTime = time
    }

    /** In a turn. */
    fun pause() {
        live.session.pauseQueries()
        paused = true
        retireAll()
    }

    /** In a turn. */
    fun resume() {
        val time = now()
        live.session.resumeQueriesAt(time.toULong())
        lastTime = time
        paused = false
    }

    /** Disposal or detaching: cancels every call and the timer, at once and for good. Any thread. */
    fun stop() {
        synchronized(this) {
            stopped = true
            retireAll()
        }
        job.cancel()
    }

    /** Cancels the calls in flight and the timer; their outcomes and wakes are ignored. */
    private fun retireAll() {
        val retired = synchronized(this) {
            val retired = calls.toList()
            calls.clear()
            timer?.job?.cancel()
            timer = null
            retired
        }
        for ((call, running) in retired) {
            running.cancel()
            call.handle.close()
        }
    }

    /**
     * After a call that reached the core: takes the session's query update,
     * evaluates the tree again if the queries changed and the call did not
     * already draw after them, and returns the turn that publishes it, then
     * hands out the wanted calls and the refresh deadline and reports the
     * action plans that went on or ended. In a turn, on the worker.
     */
    fun synced(
        current: LiveProgram.Display,
        produced: LiveProgram.Display?,
        thrown: Throwable? = null,
        alreadyDrawn: Boolean = produced != null && produced.generation != current.generation,
        errors: MutableList<OpenUIException> = ArrayList(0),
    ): Turn<Unit> {
        var effects: QueryEffects = try {
            core { live.session.takeQueryUpdate() }
        } catch (error: OpenUIException) {
            errors += error
            return Turn(produced, Unit, thrown = thrown).also { turn -> turn.afterwards { errors.forEach(onError) } }
        }
        val base = produced ?: current
        var redrawn: LiveProgram.Display? = null
        // A draw evaluates the queries before drawing, so a change taken
        // after one is already on screen.
        if (effects.changed && !alreadyDrawn && base.program != null) {
            try {
                core {
                    redrawn = live.evaluated(base)
                    val more = live.session.takeQueryUpdate()
                    effects = effects.copy(
                        calls = effects.calls + more.calls,
                        actions = effects.actions + more.actions,
                        readerRoundsLimited = effects.readerRoundsLimited || more.readerRoundsLimited,
                        evaluationError = more.evaluationError,
                        nextRefreshDueMs = more.nextRefreshDueMs,
                    )
                }
            } catch (error: OpenUIException) {
                errors += error
            }
        }
        if (effects.readerRoundsLimited) {
            errors += OpenUIException(OpenUIException.Kind.LimitExceeded, "Query readers were still changing at the reader round limit.")
        }
        // Calls taken are handed out even when redrawing failed: the session
        // hands each out once.
        val wanted = effects.calls.map { Pending(it, it.toolName(), it.argumentsJson()) }
        val deadline = effects.nextRefreshDueMs
        val outcomes = effects.actions.mapNotNull { output ->
            try {
                actionOutcome(output)
            } catch (error: OpenUIException) {
                errors += error
                null
            }
        }
        return Turn(redrawn ?: produced, Unit, thrown = thrown).also { turn ->
            turn.then { dispatch(wanted, deadline) }
            turn.afterwards {
                outcomes.forEach(onAction)
                errors.forEach(onError)
            }
        }
    }

    /** Starts the wanted calls and arms the timer. On the caller's dispatcher, in the turn that took them. */
    private fun dispatch(wanted: List<Pending>, deadline: ULong?) {
        synchronized(this) {
            if (stopped) {
                wanted.forEach { it.handle.close() }
                return
            }
            for (call in wanted) {
                val running = scope.launch(start = CoroutineStart.LAZY) { perform(call) }
                calls[call] = running
                running.start()
            }
            arm(deadline)
        }
    }

    /** Runs the provider for [call] and delivers its outcome, unless the call was retired meanwhile. */
    private suspend fun perform(call: Pending) {
        val outcome = outcome(call)
        reporting { live.turn { current -> delivered(current, call, outcome) } }
    }

    /** Runs [block], reporting a refusal to [onError]; a disposed live program just ends it. */
    private suspend fun reporting(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: OpenUIException) {
            if (error.kind != OpenUIException.Kind.Disposed) onError(error)
        }
    }

    /** The outcome reached the core's turn: finish the call, unless it was retired or the driver stopped. In a turn. */
    private fun delivered(current: LiveProgram.Display, call: Pending, outcome: String): Turn<Unit> {
        // Only a call still in the set is delivered: a pause, detach or
        // dispose retires calls in a turn of its own, before this one.
        val deliverable = synchronized(this) { calls.remove(call) != null && !stopped }
        if (!deliverable) return Turn(null, Unit)
        val errors = ArrayList<OpenUIException>(0)
        try {
            core {
                // The clock moves first, but its failure must not skip the
                // delivery: a receipt that is never finished stays live.
                try {
                    advanceClock()
                } catch (error: OpenUiException) {
                    errors += publicError(error)
                }
                // The provider's final answer: the session settles an outcome
                // it refuses (over its limits or invalid JSON) as the call's
                // tool error, so the query shows an error, not loading for ever.
                live.session.finishToolCall(call.handle, outcome)
            }
        } catch (error: OpenUIException) {
            errors += error
        } finally {
            call.handle.close()
        }
        return synced(current, null, errors = errors)
    }

    /** One timer for the deadline the session reports; a new deadline replaces it. Under the lock. */
    private fun arm(deadline: ULong?) {
        if (deadline == timer?.deadline) return
        timer?.job?.cancel()
        timer = null
        deadline ?: return
        val armed = Timer(deadline)
        val running = scope.launch(start = CoroutineStart.LAZY) {
            val due = deadline.toLong().coerceAtLeast(0)
            while (true) {
                val wait = due - now()
                if (wait <= 0) break
                delay(wait)
            }
            reporting { live.turn { current -> fired(current, armed) } }
        }
        armed.job = running
        timer = armed
        running.start()
    }

    /** The timer woke: tell the session the time, unless it was replaced or the driver stopped. In a turn. */
    private fun fired(current: LiveProgram.Display, armed: Timer): Turn<Unit> {
        synchronized(this) {
            if (timer !== armed || stopped) return Turn(null, Unit)
            timer = null
        }
        val errors = ArrayList<OpenUIException>(0)
        try {
            core { advanceClock() }
        } catch (error: OpenUIException) {
            errors += error
        }
        return synced(current, null, errors = errors)
    }

    /**
     * Runs the provider and turns what it returns or throws into the
     * session's outcome JSON. The arguments are read and the outcome written
     * on the worker, never on the calling thread; the provider runs in the
     * driver's scope. A retired call's cancellation ends this.
     */
    private suspend fun outcome(call: Pending): String {
        val arguments = try {
            withContext(work) { call.arguments?.let { readJson(it, "the tool call's arguments") } }
        } catch (error: OpenUIException) {
            return withContext(work) { failed(error.message.orEmpty()) }
        }
        val value = try {
            provider.call(call.name, arguments)
        } catch (error: CancellationException) {
            // Cancelled by the driver: end here. A provider can also cancel
            // its own work, which is a failed call.
            currentCoroutineContext().ensureActive()
            return withContext(work) { failed("cancelled by provider") }
        } catch (error: ToolProviderException) {
            return withContext(work) { reported(error) }
        } catch (error: VirtualMachineError) {
            throw error
        } catch (error: Throwable) {
            return withContext(work) { failed(describe(error)) }
        }
        return withContext(work) { valueOutcome(value) }
    }

    private fun actionOutcome(output: ActionOutput): ActionOutcome {
        output.continuation?.close()
        return ActionOutcome(
            events = output.events.map { text ->
                readJson(text, "a host event") as? JsonObject
                    ?: throw OpenUIException(OpenUIException.Kind.Decode, "a host event isn't a JSON object")
            },
            failedStep = output.failure?.step?.toInt(),
            failure = output.failure?.let { publicError(it.error) },
            sizeLimited = output.sizeLimited,
            depthLimited = output.depthLimited,
        )
    }
}

/**
 * A provider's result as the outcome JSON the core reads, written by the
 * library's one writer ([coreJson]: no recursion, non-finite numbers
 * `null`, lone surrogates kept as escapes). What it refuses becomes a failed
 * call with its reason, as the JavaScript driver's result rule does
 * (ADR 0014): a non-string value whose text isn't a JSON literal (`Decode`),
 * or an exception from a caller's map or list while it is read. Past the
 * core's host input limit the writer stops early, so the core is handed a
 * valid result just over its limit in place of the rest, and refuses it
 * with its own result size error, as it refuses the whole one.
 */
internal fun valueOutcome(value: JsonElement): String =
    try {
        "{\"value\":" + coreJson(value) + "}"
    } catch (error: OpenUIException) {
        if (error.kind == OpenUIException.Kind.LimitExceeded) overLimitResult() else failed(error.message.orEmpty())
    } catch (error: VirtualMachineError) {
        throw error
    } catch (error: Throwable) {
        failed(describe(error))
    }

/** A valid result one byte past the core's host input limit (a string of that many bytes with its quotes). */
private fun overLimitResult(): String {
    val size = maxJsonBytes.toInt() - 1
    val out = StringBuilder(size + 16).append("{\"value\":\"")
    repeat(size) { out.append('0') }
    return out.append("\"}").toString()
}

/** The outcome for a [ToolProviderException]. */
internal fun reported(error: ToolProviderException): String = when (error) {
    is ToolProviderException.ToolNotFound -> try {
        coreJson(JsonObject(mapOf("availableTools" to JsonArray(error.availableTools.map(::JsonPrimitive)))))
    } catch (refused: OpenUIException) {
        failed(refused.message.orEmpty())
    }
    is ToolProviderException.ToolReported -> tagged("error", error.text)
    is ToolProviderException.Failed -> failed(error.text)
}

/** A failed call's outcome with [message]. */
internal fun failed(message: String): String = tagged("failed", message)

/**
 * `{"<tag>": message}`. A message past the core's host input limit (an
 * exception's message is anyone's) is replaced by the writer's refusal, so
 * the call still fails, with a reason.
 */
private fun tagged(tag: String, message: String): String =
    try {
        coreJson(JsonObject(mapOf(tag to JsonPrimitive(message))))
    } catch (refused: OpenUIException) {
        coreJson(JsonObject(mapOf(tag to JsonPrimitive(refused.message.orEmpty()))))
    }

/** An exception's message, or its class's name when it has none; never throws. */
private fun describe(error: Throwable): String =
    try {
        error.message ?: error.javaClass.name
    } catch (_: Exception) {
        error.javaClass.name
    }

/** The query status in an evaluation's query snapshot; empty without one. */
internal fun queryStatus(snapshot: String?, evaluationError: OpenUiException?): QueryStatus {
    val error = evaluationError?.let { publicError(it).message }
    val json = snapshot?.let { readJson(it, "the query snapshot") as? JsonObject }
        ?: return QueryStatus(evaluationError = error)
    fun names(key: String) = (json[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.orEmpty()
    return QueryStatus(
        values = JsonObject(json.filterKeys { it !in snapshotMetadata }),
        loading = names("__openui_loading"),
        refetching = names("__openui_refetching"),
        errors = (json["__openui_errors"] as? JsonArray)?.mapNotNull { item ->
            (item as? JsonObject)?.let { issue ->
                QueryIssue(
                    source = text(issue, "source").orEmpty(),
                    code = text(issue, "code").orEmpty(),
                    message = text(issue, "message").orEmpty(),
                    statementId = text(issue, "statementId"),
                    toolName = issue["toolName"],
                    hint = text(issue, "hint"),
                    json = issue,
                )
            }
        }.orEmpty(),
        evaluationError = error,
    )
}

private val snapshotMetadata = setOf("__openui_loading", "__openui_refetching", "__openui_errors")

private fun text(json: JsonObject, key: String): String? = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
