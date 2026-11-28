package dev.openui.compose

import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tool provider driver (#81) at the live program seam, on an ordinary
 * JVM with the core built for this machine, a fake provider whose calls wait
 * for the test, and dispatchers and a clock the test moves (DriverWorld).
 * These check the driver's wiring, concurrency, cancellation, timer and
 * pause. When a query runs, reruns or refreshes is the core's to decide and
 * is tested in Rust; it isn't re-tested here.
 */
class ToolProviderTest {
    private val world = DriverWorld()
    private val live get() = world.live

    @After
    fun tearDown() = world.close()

    private fun str(text: String) = JsonPrimitive(text)

    private fun show(program: String) {
        world.onMain { show(program) }?.let { throw it }
    }

    @Test
    fun performsWantedCallsAndRedrawsWithTheirResults() {
        show("\$n = 1\nq = Query(\"read\", {n: \$n}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        val before = live.root
        world.attach(tools)

        val first = tools.waiting.single()
        assertEquals("read", first.name)
        assertEquals(JsonObject(mapOf("n" to JsonPrimitive(1))), first.arguments)
        assertTrue("attaching drew again", before !== live.root)
        assertEquals("Got none", world.drawn)
        assertEquals(listOf("q"), live.queries.loading)
        assertEquals(str("none"), live.queries.values["q"])
        assertTrue(live.hasToolProvider)

        tools.answer("read", str("one"))
        world.idle()
        assertEquals("Got one", world.drawn)
        assertTrue(live.queries.loading.isEmpty())
        assertEquals(str("one"), live.queries.values["q"])

        // A state write registers new arguments: the driver takes the call.
        world.onMain { set("\$n", JsonPrimitive(2)) }
        assertEquals(JsonObject(mapOf("n" to JsonPrimitive(2))), tools.waiting.single().arguments)
        assertEquals(listOf("q"), live.queries.refetching)
        assertEquals("Got one", world.drawn)
        tools.answer("read", str("two"))
        world.idle()
        assertEquals("Got two", world.drawn)
        assertEquals(2, tools.made.size)
        assertTrue(world.errors.isEmpty())
    }

    @Test
    fun runsCallsConcurrentlyAndReportsEachOutcomeWithItsCode() {
        show(
            """
            a = Query("a", {}, "-")
            b = Query("b", {}, "-")
            c = Query("c", {}, "-")
            d = Query("d", {}, "-")
            e = Query("e", {}, "-")
            root = Text(a + "," + b + "," + c + "," + d + "," + e)
            """.trimIndent(),
        )
        val tools = FakeTools()
        world.attach(tools)
        // All five are in flight before any is answered.
        assertEquals(listOf("a", "b", "c", "d", "e"), tools.waiting.map { it.name })

        tools.answer("e", str("E"))
        world.idle()
        assertEquals("-,-,-,-,E", world.drawn)
        assertEquals(4, live.queries.loading.size)

        tools.fail("d", IllegalStateException("Boom happened"))
        tools.fail("c", ToolProviderException.Failed("offline"))
        tools.fail("b", ToolProviderException.ToolReported("down"))
        tools.fail("a", ToolProviderException.ToolNotFound(listOf("x", "y")))
        world.idle()
        assertTrue(live.queries.loading.isEmpty())
        assertEquals("-,-,-,-,E", world.drawn)
        val errors = live.queries.errors.associateBy { it.statementId }
        assertEquals("tool-not-found", errors["a"]?.code)
        assertEquals("Available tools: x, y", errors["a"]?.hint)
        assertEquals("mcp-error", errors["b"]?.code)
        assertEquals("Query \"b\" returned an error: down", errors["b"]?.message)
        assertEquals("tool-error", errors["c"]?.code)
        assertEquals("Query \"c\" failed: offline", errors["c"]?.message)
        assertEquals("Query \"d\" failed: Boom happened", errors["d"]?.message)
        assertEquals("query", errors["d"]?.source)
        assertEquals(str("d"), errors["d"]?.toolName)
    }

    @Test
    fun retriesFailedQueries() {
        show("q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        tools.fail("read", ToolProviderException.Failed("offline"))
        world.idle()
        assertEquals(1, live.queries.errors.size)

        world.onMain { retryFailedQueries() }
        assertEquals(2, tools.made.size)
        tools.answer("read", str("back"))
        world.idle()
        assertEquals("Got back", world.drawn)
        assertTrue(live.queries.errors.isEmpty())
    }

    @Test
    fun callsNothingWhileTheResponseStreams() {
        val program = "q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)"
        world.onMain { show(program, streaming = true) }
        val tools = FakeTools()
        world.attach(tools)
        assertTrue(tools.made.isEmpty())
        assertTrue(live.queries.loading.isEmpty())

        world.onMain { show(program, streaming = false) }
        tools.answer("read", str("live"))
        world.idle()
        assertEquals("Got live", world.drawn)
    }

    @Test
    fun refreshesAtTheDeadlineTheCoreStatesAndRearmsFromTheWake() {
        show("q = Query(\"read\", {}, \"none\", 5)\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        tools.answer("read", str("v1"))
        world.idle()
        assertEquals("Got v1", world.drawn)
        assertEquals("one timer, at the core's deadline", listOf(5000L), world.main.sleeping)

        world.advanceBy(4999)
        assertEquals(1, tools.made.size)
        world.advanceBy(1)
        assertEquals("refreshed at the deadline", 2, tools.made.size)
        // While the refresh is in flight no timer runs; after it, the core
        // states the next deadline from when it was told the time.
        world.advanceBy(2300)
        tools.answer("read", str("v2"))
        world.idle()
        assertEquals("Got v2", world.drawn)
        val next = world.main.sleeping.single()
        assertTrue("the next deadline is ahead: $next", next > world.main.now)
        world.advanceBy(next - world.main.now)
        assertEquals("refreshed again at the core's next deadline", 3, tools.made.size)
    }

    @Test
    fun appliesNoTimeout() {
        show("q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        world.advanceBy(10L * 3_600_000)
        assertEquals(1, tools.waiting.size)
        assertTrue(tools.cancelled.isEmpty())
        assertTrue(world.main.sleeping.isEmpty())
        assertEquals(listOf("q"), live.queries.loading)
        tools.answer("read", str("still wanted"))
        world.idle()
        assertEquals("Got still wanted", world.drawn)
    }

    @Test
    fun pausingCancelsWorkIgnoresLateOutcomesAndResumeFetchesAgain() {
        show("tick = Query(\"tick\", {}, \"-\", 5)\nslow = Query(\"slow\", {}, \"-\")\nroot = Text(tick + \",\" + slow)")
        val tools = FakeTools(ignoresCancellation = true)
        world.attach(tools)
        tools.answer("tick", str("T"))
        world.idle()
        assertEquals("T,-", world.drawn)
        assertEquals(listOf(5000L), world.main.sleeping)
        val slow = tools.named("slow")

        world.onMain { pauseQueries() }
        assertTrue(live.queriesPaused)
        assertEquals("the call in flight was cancelled", listOf(slow.id), tools.cancelled)
        assertTrue("the timer was cancelled", world.main.sleeping.isEmpty())
        val shown = live.root
        slow.answer.complete(str("late"))
        world.advanceBy(6000)
        assertTrue("the provider returned", slow.returned)
        assertTrue("a late outcome changes nothing", shown === live.root)
        assertEquals("T,-", world.drawn)
        assertEquals("no refresh while paused", 2, tools.made.size)

        world.onMain { resumeQueries() }
        assertFalse(live.queriesPaused)
        assertEquals("slow", tools.waiting.single().name)
        assertEquals("the timer resumed at the current time", listOf(world.main.now + 5000), world.main.sleeping)
        tools.answer("slow", str("S"))
        world.idle()
        assertEquals("T,S", world.drawn)
        assertTrue(world.errors.isEmpty())
    }

    /**
     * A rotation: the only drawing leaves and a new one comes, both before
     * main runs anything. Each change is applied as it was made, in order,
     * so the queries pause (the call in flight cancelled) and then resume
     * (the call made again), whatever the timing; the emulator's recreation
     * test once saw the pause skipped when the second change was read first.
     */
    @Test
    fun aDrawingThatLeavesAndComesBackAtOncePausesThenResumes() {
        show("q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        live.drawingVisible(true)
        val first = tools.waiting.single()

        live.drawingVisible(false)
        live.drawingVisible(true)
        world.idle()
        assertTrue("the leaving drawing paused the queries", first.cancelled)
        assertFalse("the new drawing resumed them", live.queriesPaused)
        assertEquals(2, tools.made.size)
        tools.answer("read", str("after"))
        world.idle()
        assertEquals("Got after", world.drawn)
    }

    @Test
    fun pausingBeforeTheCallRunsNeverInvokesTheProvider() {
        show("q = Query(\"read\")\nroot = Text(q)")
        val tools = FakeTools()
        // Attach and pause in one go on main: the call is handed out but has
        // not run when the pause retires it.
        world.onMain {
            attachToolProvider(world.scope, timeSource = world.main.time, provider = tools)
            pauseQueries()
        }
        assertTrue(tools.made.isEmpty())
        assertEquals(0, world.scopeJob.children.single().children.count())
    }

    @Test
    fun aMutationsPlanCarriesOnAfterTheProviderAnswers() {
        show(
            "\$saved = false\nm = Mutation(\"save\", {n: 1})\n" +
                "root = Button(\"Save\", Action([@Run(m), @Set(\$saved, true), @ToAssistant(\"saved\")]))",
        )
        val tools = FakeTools()
        world.attach(tools)
        val clicked = world.click()
        assertNull(clicked.failure)
        assertTrue("nothing waits for the app: the driver performs the mutation", clicked.events.isEmpty())
        val save = tools.named("save")
        assertEquals(JsonObject(mapOf("n" to JsonPrimitive(1))), save.arguments)
        assertEquals(str("loading"), live.queries.values["m"]?.jsonObject?.get("status"))

        save.answer.complete(JsonObject(mapOf("ok" to JsonPrimitive(true))))
        world.idle()
        assertEquals(JsonPrimitive(true), live.value("\$saved"))
        val outcome = world.actions.single()
        assertNull(outcome.failure)
        assertEquals(listOf("continue_conversation"), outcome.events.map { (it["type"] as JsonPrimitive).content })
        assertEquals(str("success"), live.queries.values["m"]?.jsonObject?.get("status"))
    }

    @Test
    fun aMutationInFlightWhenQueriesPauseIsReportedOnceAsQueriesPaused() {
        show("\$n = 0\nm = Mutation(\"save\")\nroot = Button(\"Go\", Action([@Run(m), @Set(\$n, 1), @ToAssistant(\"done\")]))")
        val tools = FakeTools(ignoresCancellation = true)
        world.attach(tools)
        world.click()
        val save = tools.named("save")

        world.onMain { pauseQueries() }
        val dropped = world.actions.single()
        assertEquals(OpenUIException.Kind.QueriesPaused, dropped.failure?.kind)
        assertEquals("the mutation's step", 0, dropped.failedStep)
        assertTrue(dropped.events.isEmpty())

        // The provider answers late; nothing of the plan runs, after resume too.
        save.answer.complete(JsonPrimitive(true))
        world.idle()
        world.onMain { resumeQueries() }
        assertEquals(1, world.actions.size)
        assertEquals(JsonPrimitive(0), live.value("\$n"))
        assertEquals(1, tools.made.size)
        assertTrue(world.errors.isEmpty())
    }

    @Test
    fun aMutationClickedWhileQueriesArePausedFailsAsQueriesPausedWithoutACall() {
        show("m = Mutation(\"save\")\nroot = Button(\"Go\", Action([@Run(m), @ToAssistant(\"done\")]))")
        val tools = FakeTools()
        world.attach(tools)
        world.onMain { pauseQueries() }
        val clicked = world.click()
        assertEquals(OpenUIException.Kind.QueriesPaused, clicked.failure?.error?.kind)
        assertEquals(0, clicked.failure?.step)
        world.onMain { resumeQueries() }
        assertTrue(tools.made.isEmpty())
        assertTrue(world.actions.isEmpty())
    }

    @Test
    fun detachingCancelsTheCallAndAReattachedProviderFetchesAfresh() {
        show("q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools(ignoresCancellation = true)
        world.attach(tools)
        val call = tools.waiting.single()
        world.onMain { detachToolProvider() }
        assertFalse(live.hasToolProvider)
        assertEquals(listOf(call.id), tools.cancelled)
        assertEquals("Got none", world.drawn)
        assertTrue(live.queries.loading.isEmpty())

        val replacement = FakeTools()
        world.attach(replacement)
        call.answer.complete(str("late"))
        world.idle()
        assertEquals("Got none", world.drawn)
        assertEquals(listOf("q"), live.queries.loading)
        replacement.answer("read", str("new"))
        world.idle()
        assertEquals("Got new", world.drawn)
    }

    @Test
    fun aSecondProviderIsRefused() {
        world.attach(FakeTools())
        val refused = world.onMain { attachToolProvider(world.scope, provider = FakeTools()) }
        assertEquals(OpenUIException.Kind.RefusedWrite, (refused as OpenUIException).kind)
    }

    /**
     * Disposal cancels every outstanding call and the timer; a provider that
     * ignores its cancellation and answers anyway changes nothing, no plan
     * goes on, and the driver leaves no coroutine behind in the app's scope.
     */
    @Test
    fun disposingCancelsOutstandingCallsAndNothingIsAppliedAfterward() {
        show(
            "\$saved = false\ntick = Query(\"tick\", {}, \"-\", 5)\nslow = Query(\"slow\", {}, \"-\")\nm = Mutation(\"save\")\n" +
                "root = Button(tick + slow, Action([@Run(m), @Set(\$saved, true), @ToAssistant(\"late\")]))",
        )
        val tools = FakeTools(ignoresCancellation = true)
        world.attach(tools)
        world.click()
        tools.answer("tick", str("T"))
        world.idle()
        assertEquals(listOf(5000L), world.main.sleeping)
        val driver: Job = world.scopeJob.children.single()
        assertEquals("the slow query, the mutation and the timer", 3, driver.children.count())
        val shown = live.root
        val state = live.state

        live.dispose()
        assertEquals(listOf("slow", "save"), tools.made.filter { it.cancelled }.map { it.name })
        assertTrue(world.main.sleeping.isEmpty())
        tools.made.forEach { it.answer.complete(str("late")) }
        world.idle()
        world.advanceBy(60_000)
        assertTrue("the providers answered anyway", tools.made.all { it.returned })
        assertTrue("nothing published after disposal", shown === live.root)
        assertTrue(state === live.state)
        assertTrue(world.actions.isEmpty())
        assertTrue(world.errors.isEmpty())
        assertEquals("no refresh after disposal", 3, tools.made.size)
        assertTrue("nothing left running in the app's scope", world.scopeJob.children.none())
    }

    @Test
    fun anErrorWithNoCallerReachesOnErrorAndADisposedProgramIsQuiet() {
        // A result the core refuses as too deep is the query's error, not onError's.
        show("q = Query(\"read\", {}, \"none\")\nroot = Text(\"Got \" + q)")
        val tools = FakeTools()
        world.attach(tools)
        var deep: kotlinx.serialization.json.JsonElement = str("leaf")
        repeat(300) { deep = JsonArray(listOf(deep)) }
        tools.answer("read", deep)
        world.idle()
        assertEquals("tool-error", live.queries.errors.single().code)
        assertTrue(live.queries.errors.single().message, live.queries.errors.single().message.contains("depth limit"))
        assertTrue(world.errors.isEmpty())
        assertEquals("Got none", world.drawn)
    }

    @Test
    fun aMinimumIntervalThatIsNotWholeMillisecondsIsRefused() {
        val refused = world.onMain {
            attachToolProvider(world.scope, minimumRefreshInterval = kotlin.time.Duration.parse("1.5ms"), provider = FakeTools())
        }
        assertTrue(refused is IllegalArgumentException)
        assertFalse(live.hasToolProvider)
    }

    @Test
    fun aNullResultIsNull() {
        show("q = Query(\"read\", {}, \"none\")\nroot = Box(q)")
        val tools = FakeTools()
        world.attach(tools)
        tools.answer("read", JsonNull)
        world.idle()
        assertEquals(JsonNull, live.queries.values["q"])
    }
}
