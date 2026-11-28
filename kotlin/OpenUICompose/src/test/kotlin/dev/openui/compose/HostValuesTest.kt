package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import dev.openui.compose.ffi.OpenUiException
import dev.openui.compose.ffi.ResponseState
import dev.openui.compose.ffi.RuntimeSession
import dev.openui.compose.ffi.parse
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.Collections
import java.util.concurrent.Executors

/**
 * A caller's values on their way to the core, through every entry point
 * that takes one (a state write, a binding write, persisted values), and
 * the core's deepest values on their way back, all on threads with a
 * 256 KiB stack (as small as some Android worker threads): a value from a
 * model or a tool, however deep, wide or shared, ends in the core's typed
 * refusal or is drawn, and never in a crash or a lock.
 */
class HostValuesTest {
    private val stack = 256L * 1024
    private val workThread: Thread
    private val work = Executors.newSingleThreadExecutor { r -> Thread(null, r, "small-worker", stack) }
    init {
        var thread: Thread? = null
        work.submit { thread = Thread.currentThread() }.get()
        workThread = thread!!
    }
    private val schema = """{"${'$'}defs":{"Box":{"properties":{"value":{}}},"Input":{"properties":{"value":{}}},"Text":{"properties":{"value":{}}},"Field":{"properties":{"name":{},"value":{}}}}}"""
    private val program = "\$v = 1\nroot = Box([Input(\$v), Text(\$v), Field(\"f\")])"
    private val live = LiveProgram(Library(ComponentLibrary(schema), null, emptyList()), null, null, listOf(BindingProp("Input", "value")), work.asCoroutineDispatcher())

    @After
    fun tearDown() {
        live.dispose()
        work.shutdownNow()
    }

    /** Runs [body] on a thread of its own with a 256 KiB stack, as the caller; rethrows what it threw. */
    private fun onSmallStack(body: suspend () -> Unit) {
        var thrown: Throwable? = null
        val thread = Thread(null, { try { runBlocking { body() } } catch (e: Throwable) { thrown = e } }, "small-caller", stack)
        thread.start()
        thread.join()
        thrown?.let { throw it }
    }

    private fun allocatedByWorker(): Long =
        (ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean).getThreadAllocatedBytes(workThread.id)

    /** The Text element's value prop, which reads `$v`. */
    private fun shown(): PropValue = ((live.root!!.prop("value") as PropValue.ListValue).items[1] as PropValue.ElementValue)
        .element.prop("value")!!

    private fun marker(): BindingMarker = (((live.root!!.prop("value") as PropValue.ListValue).items[0] as PropValue.ElementValue)
        .element.prop("value") as PropValue.Binding).marker

    /** The unbound Field element, whose form field is `f`. */
    private fun field(): Element = ((live.root!!.prop("value") as PropValue.ListValue).items[2] as PropValue.ElementValue).element

    /** The entry points a caller's value reaches the core through. */
    private val entries: List<Pair<String, suspend (JsonElement) -> Unit>> = listOf(
        "set" to { v -> live.set("\$v", v) },
        "write" to { v -> live.write(marker(), v) },
        "show(persisted)" to { v -> live.show(program, persisted = JsonObject(mapOf("\$v" to v))) },
        "enter" to { v -> live.enter(v, field()) },
        "setField" to { v -> live.setField(null, "f", v) },
    )

    /** The two entry points that write the form field `f`, not `$v`. */
    private val fieldEntries = setOf("enter", "setField")

    /** What [name] stored: `$v`, or the form field `f`'s value as the store holds it. */
    private fun stored(name: String): JsonElement? =
        if (name in fieldEntries) (live.state["f"] as? JsonObject)?.get("value") else live.value("\$v")

    private suspend fun outcome(call: suspend () -> Unit): String = try {
        call()
        "accepted"
    } catch (error: OpenUIException) {
        "${error.kind}: ${error.message}"
    }

    private fun nested(depth: Int, array: Boolean): JsonElement {
        var json: JsonElement = JsonPrimitive(1)
        repeat(depth) { json = if (array) JsonArray(listOf(json)) else JsonObject(mapOf("a" to json)) }
        return json
    }

    /** How deep [value] nests, walked without recursion. */
    private fun depth(value: PropValue): Int {
        var d = 0
        var at = value
        while (true) {
            at = when (at) {
                is PropValue.ListValue -> at.items.single()
                is PropValue.Record -> at.fields.single().value
                else -> return d
            }
            d++
        }
    }

    /** After any refusal the live program still shows and draws. */
    private suspend fun stillWorks() {
        live.show(program)
        assertEquals(JsonPrimitive(1), (shown() as PropValue.Scalar).json)
    }

    @Test
    fun aValueNested100000DeepEndsInTheCoresDepthRefusal() = onSmallStack {
        live.show(program)
        for (array in listOf(true, false)) {
            val deep = nested(100_000, array)
            for ((name, enter) in entries) {
                live.show(program)
                val result = outcome { enter(deep) }
                assertTrue("$name of a 100,000-deep ${if (array) "array" else "object"}: $result",
                    result.startsWith("InvalidJson: JSON nests deeper than 800 levels"))
                stillWorks()
            }
        }
    }

    @Test
    fun sharedAndVirtualValuesStopAtTheHostInputLimitWithBoundedAllocation() = onSmallStack {
        live.show(program)
        fun doubled(times: Int): JsonElement {
            var e: JsonElement = JsonPrimitive("x")
            repeat(times) { e = JsonArray(listOf(e, e)) }
            return e
        }
        val wide = JsonArray(Collections.nCopies(100_000_000, JsonPrimitive(1)))
        val values = listOf("[e, e] x 40" to doubled(40), "[e, e] x 60" to doubled(60), "100,000,000 wide" to wide)
        for ((what, value) in values) {
            for ((name, enter) in entries) {
                live.show(program)
                val before = allocatedByWorker()
                val result = outcome { enter(value) }
                val bytes = allocatedByWorker() - before
                println("$what through $name: $result, the worker allocated $bytes bytes")
                assertEquals("$what through $name", "LimitExceeded: host input byte limit", result)
                // An 8 MiB text is 16 MiB of UTF-16 with its builder's copies;
                // the value itself, written out, would be terabytes.
                assertTrue("$what through $name allocated $bytes bytes", bytes < 128L * 1024 * 1024)
                stillWorks()
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun aForgedLiteralIsRefusedTypedAndNothingIsStored() = runBlocking {
        live.show(program)
        val forgedNumber = object : Number() {
            override fun toString() = "1,\"\$x\":2"
            override fun toByte(): Byte = 1
            override fun toDouble(): Double = 1.0
            override fun toFloat(): Float = 1f
            override fun toInt(): Int = 1
            override fun toLong(): Long = 1
            override fun toShort(): Short = 1
        }
        for (forged in listOf(JsonPrimitive(forgedNumber), JsonUnquotedLiteral("not a number"))) {
            for ((name, enter) in entries) {
                live.show(program)
                val result = outcome { enter(JsonArray(listOf(forged))) }
                assertTrue("$name of ${forged.content}: $result", result.startsWith("Decode: not a JSON literal: "))
                assertFalse("nothing was stored under another name", "\$x" in live.state)
                assertEquals(JsonPrimitive(1), live.value("\$v"))
            }
        }
    }

    @Test
    fun nonFiniteNumbersAreNullAtTheTopAndInsideAndNullKeepsItsMeaning() = runBlocking {
        for ((name, enter) in entries) {
            // What null means through each entry point: a defined null for a
            // state write and a persisted value; through this binding (whose
            // expression is the written value) the variable becomes undefined.
            live.show(program)
            enter(JsonNull)
            val ofNull = stored(name)
            assertEquals("$name of null", if (name == "write") null else JsonNull, ofNull)
            live.set("\$v", JsonPrimitive(1))
            live.show(program)
            enter(JsonPrimitive(Double.NaN))
            assertEquals("$name of NaN is $name of null", ofNull, stored(name))
            live.set("\$v", JsonPrimitive(1))
            live.show(program)
            enter(JsonArray(listOf(JsonPrimitive(Double.NEGATIVE_INFINITY), JsonPrimitive(1))))
            assertEquals("$name of [-Infinity, 1]", JsonArray(listOf(JsonNull, JsonPrimitive(1))), stored(name))
            live.set("\$v", JsonPrimitive(1))
        }
    }

    @Test
    fun aLoneSurrogateInAValueComesBackUnchanged() = runBlocking {
        for ((name, enter) in entries) {
            live.show(program)
            val value = JsonObject(mapOf("k\uDBFF" to JsonPrimitive("lone \uD800 and a pair 😀 and \uDC00")))
            enter(value)
            assertEquals(name, value, stored(name))
        }
    }

    /**
     * Each entry point, one byte under and one byte over the core's host
     * input limit, gives exactly what the core itself gives for that text:
     * the library refuses the text over it before building or sending it,
     * with the core's own refusal.
     */
    @Test
    fun atTheHostInputLimitEachEntryPointAnswersAsTheCoreDoes() = runBlocking {
        val lib = ComponentLibrary(schema)
        val parsed = parse(program, lib, null).program
        fun direct(call: (RuntimeSession) -> Unit): String {
            val s = RuntimeSession(lib, null)
            s.markBinding("Input", "value")
            return try {
                call(s)
                "accepted"
            } catch (error: OpenUiException) {
                publicError(error).let { "${it.kind}: ${it.message}" }
            } finally {
                s.dispose()
            }
        }
        val marker = live.let { runBlocking { it.show(program) }; coreJson(marker().json) }
        for (bytes in listOf(maxJsonBytes.toInt(), maxJsonBytes.toInt() + 1)) {
            val string = JsonPrimitive("a".repeat(bytes - 2))
            val key = "{\"\$v\":"
            val inObject = JsonPrimitive("a".repeat(bytes - 2 - key.length - 1))
            val setCall: suspend () -> Unit = { live.set("\$v", string) }
            val writeCall: suspend () -> Unit = { live.show(program); live.write(marker(), string) }
            val persistedCall: suspend () -> Unit = { live.show(program, persisted = JsonObject(mapOf("\$v" to inObject))) }
            val setFieldCall: suspend () -> Unit = { live.setField(null, "f", string) }
            val enterCall: suspend () -> Unit = { live.show(program); live.enter(string, field()) }
            // The same texts, written by hand for the core, which counts them itself.
            val stringText = "\"" + "a".repeat(bytes - 2) + "\""
            val objectText = key + "\"" + "a".repeat(bytes - 2 - key.length - 1) + "\"}"
            assertEquals(bytes, stringText.length)
            assertEquals(bytes, objectText.length)
            val cases = listOf(
                Triple("set", setCall, direct { it.set("\$v", stringText) }),
                Triple("write", writeCall, direct {
                    it.replaceProgramWithResponse(parsed, null, null, false, ResponseState())
                    it.writeBinding(marker, stringText)
                }),
                Triple("show(persisted)", persistedCall,
                    direct { it.replaceProgramWithResponse(parsed, objectText, null, false, ResponseState()) }),
                Triple("setField", setFieldCall, direct { it.setField(null, null, "f", stringText, true) }),
                Triple("enter", enterCall, direct { it.setField(null, null, "f", stringText, true) }),
            )
            for ((name, call, core) in cases) {
                live.show(program)
                val result = outcome(call)
                println("$name of $bytes bytes: the core gives $core, the live program $result")
                assertEquals("$name of $bytes bytes", core, result)
            }
        }
    }

    /**
     * The core's deepest values (it reads JSON 800 levels deep, and keeps
     * state values to its own depth): what the core admits is drawn and
     * later shows work; what it refuses is its typed refusal, and the live
     * program goes on. Decoding runs on the 256 KiB worker thread.
     */
    @Test
    fun theCoresDeepestValuesAreDrawnOrRefusedByTheCoreOnASmallStack() = onSmallStack {
        val lib = ComponentLibrary(schema)
        val parsed = parse(program, lib, null).program
        var accepted = 0
        for (depth in listOf(509, 600, 767, 768, 799, 800, 801)) {
            for (array in listOf(true, false)) {
                val value = nested(depth, array)
                val text = coreJson(value)
                for ((name, enter) in entries) {
                    val s = RuntimeSession(lib, null)
                    s.markBinding("Input", "value")
                    val core = try {
                        when (name) {
                            "set" -> s.set("\$v", text)
                            "write" -> {
                                s.replaceProgramWithResponse(parsed, null, null, false, ResponseState())
                                live.show(program)
                                s.writeBinding(coreJson(marker().json), text)
                            }
                            "enter", "setField" -> s.setField(null, null, "f", text, true)
                            else -> s.replaceProgramWithResponse(parsed, "{\"\$v\":$text}", null, false, ResponseState())
                                .initialization.refused.firstOrNull()?.let { refusal ->
                                    throw refusal.error
                                }
                        }
                        "accepted"
                    } catch (error: OpenUiException) {
                        publicError(error).let { "${it.kind}: ${it.message}" }
                    } finally {
                        s.dispose()
                    }
                    live.show(program)
                    var result = outcome { enter(value) }
                    // A persisted value the store refuses is reported, not thrown.
                    live.stateRefusals.singleOrNull()?.let { result = "${it.error.kind}: ${it.error.message}" }
                    val where = "$name of a value $depth deep (${if (array) "array" else "object"})"
                    assertEquals(where, core, result)
                    println("$where: $result")
                    if (result == "accepted" && name in fieldEntries) {
                        accepted++
                        assertEquals("$where is stored whole", depth, jsonDepth(stored(name)!!))
                    } else if (result == "accepted") {
                        accepted++
                        // Drawn whole, or cut by the evaluation and said so.
                        val drawnWhole = depth(shown()) == depth
                        println("$where: drawn ${if (drawnWhole) "whole" else "cut, depthLimited=${live.depthLimited}"}")
                        assertTrue("$where is drawn whole or the cut is reported", drawnWhole || live.depthLimited)
                        // A later show keeps the value (a declared default doesn't
                        // replace one that was written) and draws it the same way.
                        if (name != "show(persisted)") {
                            live.show(program)
                            assertEquals("$where drawn again by a later show", drawnWhole, depth(shown()) == depth)
                        }
                    }
                    live.set("\$v", JsonPrimitive(1))
                    live.setField(null, "f", null)
                    stillWorks()
                }
            }
        }
        println("deep values accepted and drawn: $accepted")
        assertTrue("some deep values were accepted and drawn: $accepted", accepted >= 12)
    }

    /** How deep [value] nests, walked without recursion. */
    private fun jsonDepth(value: JsonElement): Int {
        var d = 0
        var at = value
        while (true) {
            at = when (at) {
                is JsonArray -> at.single()
                is JsonObject -> at.values.single()
                else -> return d
            }
            d++
        }
    }

    @Test
    fun theDecoderReadsTheCoresDeepestTextOnASmallStack() {
        // Decoding runs on Dispatchers.Default; this is its own proof, on a
        // 256 KiB stack, for the reader and the element decoder together.
        val text = "{\"root\":" + "[".repeat(800) + "1" + "]".repeat(800) + "}"
        var depth = -1
        val thread = Thread(null, {
            val value = propValue(readJson(text, "a deep value")) as PropValue.Record
            depth = depth(value.fields.single().value)
        }, "small-decoder", stack)
        thread.start()
        thread.join()
        assertEquals(800, depth)
    }
}
