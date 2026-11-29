package dev.openui.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Library functions and actions defined in Kotlin, at the live program seam:
 * the core built for this machine calls each Kotlin implementation while it
 * evaluates, through the session's host-function path (ADR 0009). OpenUINative's
 * FunctionDefinitionTests, said in Kotlin, and the JSON boundary for what a
 * function is given and returns.
 */
class FunctionDefinitionTest {
    private val box = defineComponent("Box", "", listOf(PropDefinition("value", PropType.any)))

    private fun live(vararg functions: DefinedFunction): LiveProgram =
        LiveProgram(createLibrary(listOf(box), functions = functions.toList()))

    private val LiveProgram.value: JsonElement? get() = root?.prop("value")?.toJson()
    private val LiveProgram.messages: List<String> get() = errors.map { it.message }

    private fun <T> using(live: LiveProgram, body: suspend (LiveProgram) -> T): T =
        try {
            runBlocking { body(live) }
        } finally {
            live.dispose()
        }

    private fun failed(reason: String) = "Evaluating prop \"value\" on Box failed: $reason"

    /**
     * Runs [call] and waits for it at most two minutes, a cap far past any
     * real run, so a call that would wait for ever fails the test instead of
     * hanging the suite. It measures no time: only finishing or not counts.
     */
    private fun bounded(what: String, call: suspend () -> Unit) = runBlocking {
        val run = CoroutineScope(Dispatchers.Default).async { call() }
        if (withTimeoutOrNull(120_000) { run.await(); true } == null) {
            fail("$what never finished: a call back waited behind the call running it")
        }
    }

    @Test
    fun declarationsAppearInThePromptSpecWithTheCoresSignatures() {
        val label = defineFunction("Label", "Format a label.", listOf(
            FieldDefinition("value", PropType.number), FieldDefinition("prefix", PropType.string, optional = true),
        ), returns = PropType.string)
        val copy = defineAction("Copy", "Copy text.", listOf(
            FieldDefinition("text", PropType.string), FieldDefinition("count", PropType.number, optional = true),
        ))
        val control = defineComponent("Control", "", listOf(PropDefinition("onTap", PropType.action(copy.name))))
        val library = createLibrary(listOf(box, control), functions = listOf(label), actions = listOf(copy))
        val spec = Json.parseToJsonElement(library.promptSpec).jsonObject
        val function = spec.getValue("functions").jsonObject.getValue("Label").jsonObject
        assertEquals(JsonPrimitive("Label(value: number, prefix?: string) → string"), function["signature"])
        assertEquals(JsonPrimitive("Format a label."), function["description"])
        val action = spec.getValue("actions").jsonObject.getValue("Copy").jsonObject
        assertEquals(JsonPrimitive("Copy(text: string, count?: number)"), action["signature"])
        assertEquals(JsonPrimitive("Copy text."), action["description"])
        assertEquals(JsonPrimitive("Control(onTap: @Copy)"),
            spec.getValue("components").jsonObject.getValue("Control").jsonObject["signature"])
    }

    @Test
    fun aNameTakenAlreadyIsRefusedWithUpstreamsWords() {
        fun refused(kind: String, name: String, functions: List<String>, actions: List<String>) {
            try {
                createLibrary(listOf(box), functions = functions.map { defineFunction(it, "", emptyList()) },
                    actions = actions.map { defineAction(it, "", emptyList()) })
                fail("$kind $name was accepted")
            } catch (error: OpenUIException) {
                assertEquals(OpenUIException.Kind.InvalidJson, error.kind)
                assertEquals("[createLibrary] $kind \"$name\" collides with a built-in, component, function, or action " +
                    "of the same name. Rename it.", error.message)
            }
        }
        for (name in listOf("Sum", "Query", "Box")) {
            refused("Function", name, listOf(name), emptyList())
            refused("Action", name, emptyList(), listOf(name))
        }
        refused("Function", "Clash", listOf("Clash", "Clash"), emptyList())
        refused("Action", "Clash", listOf("Clash"), listOf("Clash"))
    }

    @Test
    fun positionalArgumentsReachTheKotlinImplementationByName() = using(live(
        defineFunction("Pair", "", listOf(FieldDefinition("z", PropType.string), FieldDefinition("a", PropType.string),
            FieldDefinition("unused", PropType.number, optional = true))) { args -> args },
    )) { live ->
        live.show("root = Box(@Pair(\"first\", \"last\"))")
        assertEquals(Json.parseToJsonElement("{\"z\":\"first\",\"a\":\"last\"}"), live.value)
        assertTrue(live.errors.isEmpty())
    }

    @Test
    fun theFunctionIsKotlinCodeCalledByTheCoreAsItEvaluates() {
        // What it returns comes from Kotlin state the core can't know: a
        // count of its calls, one per evaluation that reads it.
        val calls = AtomicInteger()
        val label = defineFunction("Label", "Number a label.", listOf(
            FieldDefinition("prefix", PropType.string), FieldDefinition("n", PropType.number),
        ), returns = PropType.string) { args ->
            JsonPrimitive("${(args["prefix"] as JsonPrimitive).content} ${(args["n"] as JsonPrimitive).content}#${calls.incrementAndGet()}")
        }
        using(live(label)) { live ->
            live.show("\$n = 3\nroot = Box(@Label(\"Day\", \$n))")
            assertEquals(JsonPrimitive("Day 3#1"), live.value)
            live.set("\$n", JsonPrimitive(4))
            assertEquals(JsonPrimitive("Day 4#2"), live.value)
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun aRejectedArgumentOrReturnAndAThrownErrorGiveNullAndTheReason() = using(live(
        defineFunction("Check", "", listOf(FieldDefinition("n", PropType.number)), returns = PropType.string) { args ->
            when (args["n"]) {
                JsonPrimitive(1) -> JsonPrimitive(false)
                JsonPrimitive(2) -> throw IllegalStateException("rejected")
                JsonPrimitive(4) -> throw IllegalStateException("half \uD800 a pair")
                JsonPrimitive(5) -> throw StackOverflowError()
                else -> throw UnsupportedOperationException()
            }
        },
    )) { live ->
        for ((value, reason) in listOf(
            "\"bad\"" to "@Check: field \"/n\" expects number but got string",
            "1" to "@Check: field \"/returns\" expects string but got boolean",
            "2" to "@Check threw: rejected",
            "3" to "@Check threw: java.lang.UnsupportedOperationException",
            "4" to "@Check threw: half \uFFFD a pair",
            "5" to "@Check threw: java.lang.StackOverflowError",
        )) {
            live.show("\$n = $value\nroot = Box(@Check(\$n))")
            assertEquals(value, JsonNull, live.value)
            assertEquals(value, listOf(failed(reason)), live.messages)
        }
    }

    @Test
    fun aDeclarationWithoutAnImplementationGivesNull() = using(live(defineFunction("Pending", "", emptyList()))) { live ->
        live.show("root = Box(@Pending())")
        assertEquals(JsonNull, live.value)
        assertTrue(live.errors.isEmpty())
    }

    @Test
    fun theSessionCountsOnlyImplementedFunctionsTowardsItsRegistrationLimit() {
        val functions = (1..256).map { n -> defineFunction("F$n", "", emptyList()) { JsonPrimitive(n) } }
        using(live(*(functions + defineFunction("Pending", "", emptyList())).toTypedArray())) { live ->
            live.show("root = Box(@F256())")
            assertEquals(JsonPrimitive(256), live.value)
        }
        try {
            live(*(functions + defineFunction("Extra", "", emptyList()) { JsonNull }).toTypedArray()).dispose()
            fail("257 implementations were registered")
        } catch (error: OpenUIException) {
            assertEquals(OpenUIException.Kind.LimitExceeded, error.kind)
            assertEquals("function registration limit", error.message)
        }
    }

    // What crosses the JSON boundary, each way.

    @Test
    fun theArgumentsArriveAsTheCoresJsonLoneSurrogatesAndNumbersAsTheyAre() {
        var given: JsonObject? = null
        using(live(defineFunction("Echo", "", listOf(FieldDefinition("v", PropType.any))) { args -> given = args; args["v"] })) { live ->
            live.show("\$v = 0\nroot = Box(@Echo(\$v))")
            val value = JsonArray(listOf(JsonPrimitive("a\uD800b"), JsonPrimitive(12.5), JsonPrimitive("😀")))
            live.set("\$v", value)
            assertEquals(value, given!!["v"])
            assertEquals(value, live.value)
            assertTrue(live.errors.isEmpty())
        }
    }

    @Test
    fun whatAFunctionReturnsCrossesByTheJsonBoundaryRule() {
        val wide = object : AbstractList<JsonElement>() {
            override val size = 100_000_000
            override fun get(index: Int): JsonElement = JsonPrimitive(1)
        }
        var deep: JsonElement = JsonNull
        repeat(100_000) { deep = JsonArray(listOf(deep)) }
        val returns: Map<String, JsonElement?> = mapOf(
            "NaN" to JsonPrimitive(Double.NaN),
            "Inside" to JsonArray(listOf(JsonPrimitive(Double.POSITIVE_INFINITY), JsonPrimitive(1))),
            "Lone" to JsonPrimitive("x\uDC00y"),
            "Forged" to JsonPrimitive(Sneaky("1,\"k\":2")),
            "Wide" to JsonArray(wide),
            "Huge" to JsonPrimitive("x".repeat(9 shl 20)),
            "Deep" to deep,
            "Undefined" to null,
        )
        val functions = returns.map { (name, value) -> defineFunction(name, "", emptyList()) { value } }
        using(live(*functions.toTypedArray())) { live ->
            suspend fun check(name: String, value: JsonElement?, reason: String?) {
                live.show("root = Box(@$name())")
                assertEquals(name, value, live.value)
                assertEquals(name, listOfNotNull(reason?.let(::failed)), live.messages)
            }
            check("NaN", JsonNull, null)
            check("Inside", Json.parseToJsonElement("[null,1]"), null)
            check("Lone", JsonPrimitive("x\uDC00y"), null)
            check("Forged", JsonNull, "@Forged threw: not a JSON literal: 1,\"k\":2")
            check("Wide", JsonNull, "@Wide threw: host function result byte limit")
            check("Huge", JsonNull, "@Huge threw: host function result byte limit")
            live.show("root = Box(@Deep())")
            assertEquals(JsonNull, live.value)
            assertTrue(live.messages.toString(), live.messages.single().startsWith(failed("@Deep threw: ")))
            // undefined, not null: the prop has no value at all.
            live.show("root = Box(@Undefined())")
            assertEquals(emptyList<Prop>(), live.root?.props)
            assertTrue(live.errors.isEmpty())
        }
    }

    @Test
    fun aValueThatFailsWhileItIsWrittenGivesNullAndItsOwnReason() {
        fun brokenList(error: Throwable) = JsonArray(object : AbstractList<JsonElement>() {
            override val size = 2
            override fun get(index: Int): JsonElement = if (index == 1) throw error else JsonPrimitive(1)
        })
        val functions = listOf(
            defineFunction("ListError", "", emptyList()) { brokenList(AssertionError("list broke")) },
            defineFunction("ListException", "", emptyList()) { brokenList(IllegalStateException("list failed")) },
            defineFunction("NumberError", "", emptyList()) { JsonPrimitive(Broken(StackOverflowError("number broke"))) },
            defineFunction("NumberException", "", emptyList()) { JsonPrimitive(Broken(IllegalArgumentException("number failed"))) },
        )
        using(live(*functions.toTypedArray())) { live ->
            for ((name, reason) in listOf("ListError" to "list broke", "ListException" to "list failed",
                "NumberError" to "number broke", "NumberException" to "number failed")) {
                live.show("root = Box(@$name())")
                assertEquals(name, JsonNull, live.value)
                assertEquals(name, listOf(failed("@$name threw: $reason")), live.messages)
            }
        }
    }

    /** A number whose text can't be read. */
    private class Broken(private val error: Throwable) : Number() {
        override fun toString(): String = throw error
        override fun toByte(): Byte = 0
        override fun toShort(): Short = 0
        override fun toInt(): Int = 0
        override fun toLong(): Long = 0
        override fun toFloat(): Float = 0f
        override fun toDouble(): Double = 0.0
    }

    /**
     * What the KDoc warns of, pinned: functions of two live programs that
     * call each other wait for each other for ever. Each function, armed,
     * waits until the other's is running too, then sets state in the other
     * live program, whose call is in progress, so each set waits behind the
     * other: neither finishes. The test then cancels the two calls from
     * inside the functions, so nothing is left waiting.
     */
    @Test
    fun functionsOfTwoLiveProgramsThatCallEachOtherWaitForEachOther() {
        lateinit var c: LiveProgram
        lateinit var d: LiveProgram
        val armed = java.util.concurrent.atomic.AtomicBoolean(false)
        val bothRunning = CountDownLatch(2)
        val inner = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.Job>()
        fun crossing(other: () -> LiveProgram) = { _: JsonObject ->
            if (armed.get()) {
                bothRunning.countDown()
                bothRunning.await()
                runBlocking {
                    inner += coroutineContext[kotlinx.coroutines.Job]!!
                    other().set("\$r", JsonPrimitive(1))
                }
            }
            JsonPrimitive("done")
        }
        c = live(defineFunction("FC", "", listOf(FieldDefinition("n", PropType.number)), implementation = crossing { d }))
        d = live(defineFunction("FD", "", listOf(FieldDefinition("n", PropType.number)), implementation = crossing { c }))
        try {
            bounded("the shows") {
                c.show("\$n = 0\n\$r = 0\nroot = Box(@FC(\$n))")
                d.show("\$n = 0\n\$r = 0\nroot = Box(@FD(\$n))")
            }
            armed.set(true)
            runBlocking {
                val scope = CoroutineScope(Dispatchers.Default)
                val sets = listOf(scope.async { c.set("\$n", JsonPrimitive(1)) }, scope.async { d.set("\$n", JsonPrimitive(2)) })
                // Both functions are running and each has called into the other.
                withTimeoutOrNull(120_000) { while (inner.size < 2) kotlinx.coroutines.delay(10) }
                assertEquals("each function called the other live program", 2, inner.size)
                assertEquals("neither call finishes while the other waits", null,
                    withTimeoutOrNull(2_000) { sets.forEach { it.await() } })
                // Unblock: cancel the two calls made from inside the functions.
                armed.set(false)
                inner.forEach { it.cancel() }
                if (withTimeoutOrNull(120_000) { sets.forEach { it.await() }; true } == null) fail("the calls stayed stuck")
            }
            assertEquals(JsonNull, c.value)
            assertTrue(c.messages.toString(), c.messages.single().startsWith(failed("@FC threw: ")))
            assertTrue(d.messages.toString(), d.messages.single().startsWith(failed("@FD threw: ")))
        } finally {
            c.dispose()
            d.dispose()
        }
    }

    private class Sneaky(private val text: String) : Number() {
        override fun toString(): String = text
        override fun toByte(): Byte = 0
        override fun toShort(): Short = 0
        override fun toInt(): Int = 0
        override fun toLong(): Long = 0
        override fun toFloat(): Float = 0f
        override fun toDouble(): Double = 0.0
    }

    // Where a function runs, and what happens when it waits or calls back.

    @Test
    fun aFunctionRunsOnTheSessionsCallbackThreadNotTheCallersOrTheWorkers() {
        val workers = Executors.newSingleThreadExecutor { Thread(it, "test-worker") }
        val workerThread = workers.submit<Thread> { Thread.currentThread() }.get()
        val seen = mutableListOf<Thread>()
        val where = defineFunction("Where", "", emptyList()) { seen += Thread.currentThread(); JsonPrimitive(seen.size) }
        val live = LiveProgram(createLibrary(listOf(box), functions = listOf(where)), null, null, emptyList(),
            workers.asCoroutineDispatcher())
        try {
            val caller = Thread.currentThread()
            runBlocking {
                live.show("\$n = 0\nroot = Box([\$n, @Where()])")
                live.set("\$n", JsonPrimitive(1))
            }
            assertEquals("one call per evaluation", 2, seen.size)
            for (thread in seen) {
                assertNotSame("not the thread that made the call", caller, thread)
                assertNotSame("not the worker dispatcher's thread, which waits for it", workerThread, thread)
                assertFalse("not a coroutine dispatcher's thread: ${thread.name}", thread.name.startsWith("DefaultDispatcher"))
            }
        } finally {
            live.dispose()
            workers.shutdownNow()
        }
    }

    @Test
    fun aFunctionThatDoesNotReturnKeepsItsCallWaitingWithNothingPutInItsPlace() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = defineFunction("Slow", "", emptyList()) { entered.countDown(); release.await(); JsonPrimitive("done") }
        val live = live(slow)
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val show = scope.async { live.show("root = Box(@Slow())") }
            entered.await()
            val set = scope.async { live.set("\$x", JsonPrimitive(1)) }
            assertFalse("the show waits for the function", show.isCompleted)
            assertFalse("a later call waits its turn", set.isCompleted)
            assertEquals("nothing is shown meanwhile", null, live.root)
            live.dispose() // returns at once: disposal never waits for the core
            release.countDown()
            show.await()
            assertEquals("the function's own value, once it returned", JsonPrimitive("done"), live.value)
            try {
                set.await()
                fail("a call after dispose ran")
            } catch (error: OpenUIException) {
                assertEquals(OpenUIException.Kind.Disposed, error.kind)
            }
        }
    }

    @Test
    fun aCallBackIntoTheLiveProgramRunningTheFunctionIsRefused() {
        lateinit var live: LiveProgram
        val refusals = mutableListOf<String>()
        val back = defineFunction("Back", "", emptyList()) {
            try {
                runBlocking { live.set("\$y", JsonPrimitive(1)) }
                JsonPrimitive("allowed")
            } catch (error: OpenUIException) {
                refusals += "${error.kind}: ${error.message}"
                JsonPrimitive("refused")
            }
        }
        val uncaught = defineFunction("Uncaught", "", emptyList()) { runBlocking { live.show("root = Box(1)") }; JsonNull }
        live = live(back, uncaught)
        try {
            bounded("a show whose function sets state") { live.show("root = Box(@Back())") }
            assertEquals(JsonPrimitive("refused"), live.value)
            assertEquals(listOf("Worker: session already in use"), refusals)
            bounded("a show whose function shows a program") { live.show("root = Box(@Uncaught())") }
            assertEquals(JsonNull, live.value)
            assertEquals(listOf(failed("@Uncaught threw: session already in use")), live.messages)
            // The live program goes on.
            bounded("a set after them") { live.set("\$y", JsonPrimitive(2)) }
            assertEquals(JsonPrimitive(2), live.value("\$y"))
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aClickOrRunBackIntoTheLiveProgramRunningTheFunctionIsRefused() {
        // #261's calls take their turns through the same guard as set (#269).
        lateinit var live: LiveProgram
        lateinit var drawn: Element
        val refusals = mutableListOf<String>()
        fun refused(call: suspend () -> Unit): JsonElement =
            try {
                runBlocking { call() }
                JsonPrimitive("allowed")
            } catch (error: OpenUIException) {
                refusals += "${error.kind}: ${error.message}"
                JsonPrimitive("refused")
            }
        val clickBack = defineFunction("ClickBack", "", emptyList()) { refused { live.click(drawn) } }
        val runBack = defineFunction("RunBack", "", emptyList()) { refused { live.run("value", drawn, "m") } }
        live = live(clickBack, runBack)
        try {
            bounded("a first show") { live.show("root = Box(1)") }
            drawn = live.root!!
            bounded("a show whose function clicks") { live.show("root = Box(@ClickBack())") }
            assertEquals(JsonPrimitive("refused"), live.value)
            bounded("a show whose function runs an action") { live.show("root = Box(@RunBack())") }
            assertEquals(JsonPrimitive("refused"), live.value)
            assertEquals(listOf("Worker: session already in use", "Worker: session already in use"), refusals)
            // The live program goes on.
            bounded("a set after them") { live.set("\$y", JsonPrimitive(2)) }
            assertEquals(JsonPrimitive(2), live.value("\$y"))
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aFunctionMayCallAnotherLiveProgramButNotBackThroughIt() {
        lateinit var a: LiveProgram
        lateinit var b: LiveProgram
        val refusals = mutableListOf<String>()
        val inB = defineFunction("InB", "", emptyList()) {
            try {
                runBlocking { a.set("\$z", JsonPrimitive(1)) }
                JsonPrimitive("allowed")
            } catch (error: OpenUIException) {
                refusals += "${error.kind}: ${error.message}"
                JsonPrimitive("refused")
            }
        }
        val inA = defineFunction("InA", "", emptyList()) {
            runBlocking { b.show("root = Box(@InB())") }
            b.value
        }
        a = live(inA)
        b = live(inB)
        try {
            bounded("A's show") { a.show("root = Box(@InA())") }
            assertEquals("A's function ran B, whose function was refused a call back into A",
                JsonPrimitive("refused"), a.value)
            assertEquals(listOf("Worker: session already in use"), refusals)
        } finally {
            a.dispose()
            b.dispose()
        }
    }
}
