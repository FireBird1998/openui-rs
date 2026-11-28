package dev.openui.compose

import java.lang.management.ManagementFactory
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stack and memory the message functions need for inputs a model or a
 * tool can shape. Each public function runs its internal function of the
 * same name off the calling thread; these call the internal functions on a
 * thread of their own, so the stack size and the allocation counted are
 * the work's. Allocation is the thread's own count (ThreadMXBean), not a
 * clock.
 */
class MessageResourceTest {
    private val smallStack = 256L * 1024

    /** Runs [block] on a new thread with a 256 KiB stack and gives back what it returned or threw. */
    private fun <T> onSmallStack(block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread(null, { result = runCatching(block) }, "small-stack", smallStack)
        thread.start()
        thread.join()
        return result!!.getOrThrow()
    }

    private fun <T> refusalOf(block: () -> T): OpenUIException =
        try {
            block()
            error("expected a refusal")
        } catch (error: OpenUIException) {
            error
        }

    private fun deepArray(depth: Int): JsonElement {
        var value: JsonElement = JsonPrimitive(0)
        repeat(depth) { value = JsonArray(listOf(value)) }
        return value
    }

    private fun deepObject(depth: Int): JsonElement {
        var value: JsonElement = JsonPrimitive(0)
        repeat(depth) { value = JsonObject(mapOf("a" to value)) }
        return value
    }

    /** How many containers deep [value] is, counted without recursing. */
    private fun depthOf(value: JsonElement): Int {
        var depth = 0
        var at = value
        while (true) {
            at = when (at) {
                is JsonArray -> at.singleOrNull() ?: return depth + 1
                is JsonObject -> at.values.singleOrNull() ?: return depth + 1
                else -> return depth
            }
            depth += 1
        }
    }

    @Test
    fun deepInputsGetTheCoresDepthRefusalOnASmallStack() {
        for (value in listOf(deepArray(100_000), deepObject(100_000))) {
            val refusals = onSmallStack {
                listOf(
                    refusalOf { buildMessageText("b", value, emptyList(), false) },
                    refusalOf { actionUserMessageText("L", value, null) },
                    refusalOf { actionUserMessageText("L", null, value) },
                )
            }
            for (refusal in refusals) {
                assertEquals(OpenUIException.Kind.LimitExceeded, refusal.kind)
                assertEquals("message JSON exceeds the depth limit", refusal.message)
            }
        }
    }

    @Test
    fun theDeepestValueTheCoreReturnsIsDecoded() = runBlocking<Unit> {
        // Through the public functions, on the threads they run on. kotlinx's
        // JSON reader recurses per level: on a 256 KiB stack an 800-level
        // context overflowed it once on a cold JVM and not once warmed (#266
        // report), so this checks the depth on the library's own threads.
        // parseMessage: the core reads a context of 800 levels and refuses 801.
        val context = { depth: Int -> "]]>openui:context\n" + "[".repeat(depth) + "0" + "]".repeat(depth) }
        assertEquals("message JSON exceeds the depth limit", assertKind(OpenUIException.Kind.LimitExceeded) { parseMessage(context(801)) }.message)
        assertEquals(800, depthOf(parseMessage(context(800)).context))
        // extractMcpToolResult: the core reads a response of 256 levels (its
        // default depth limit) and refuses 257; the value inside the
        // outermost object is 255 deep.
        val response = { depth: Int -> "{\"structuredContent\":" + "[".repeat(depth - 1) + "]".repeat(depth - 1) + "}" }
        assertKind(OpenUIException.Kind.LimitExceeded) { extractMcpToolResult(response(257)) }
        val outcome = extractMcpToolResult(response(256))
        assertEquals(255, depthOf((outcome as McpToolOutcome.Value).value))
    }

    @Test
    fun theCoresDeepestAnswersAreReadOnASmallStack() {
        // kotlinx's JSON reader overflowed a 256 KiB stack at about 376
        // levels; the message functions read the core's answer with
        // readJson, which keeps open containers on a stack of its own.
        // The core admits a message context 800 deep and refuses 801 itself
        // (its depth limit, before any answer is read), and an MCP response
        // 256 deep (its default depth limit).
        val context = { depth: Int -> "]]>openui:context\n" + "[".repeat(depth) + "0" + "]".repeat(depth) }
        val response = { depth: Int -> "{\"structuredContent\":" + "[".repeat(depth - 1) + "]".repeat(depth - 1) + "}" }
        val (read, refused, outcome) = onSmallStack {
            Triple(
                depthOf(parseMessageParts(context(800), false).context),
                refusalOf { parseMessageParts(context(801), false) },
                mcpToolOutcome(response(256)),
            )
        }
        assertEquals(800, read)
        assertEquals(OpenUIException.Kind.LimitExceeded, refused.kind)
        assertEquals("message JSON exceeds the depth limit", refused.message)
        assertEquals(255, depthOf((outcome as McpToolOutcome.Value).value))
        // The reader alone, far deeper than the core answers.
        val deep = 100_000
        val value = onSmallStack { readJson("[".repeat(deep) + "]".repeat(deep), "a deep value") }
        assertEquals(deep, depthOf(value))
    }

    private val allocatedBytes: () -> Long = run {
        val bean = ManagementFactory.getThreadMXBean()
        val method = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
        return@run { method.invoke(bean) as Long }
    }

    /** What the calling thread allocated while [block] ran, and the refusal it ended in. */
    private fun allocationOf(block: () -> Unit): Pair<Long, OpenUIException> {
        val before = allocatedBytes()
        val refusal = refusalOf(block)
        return allocatedBytes() - before to refusal
    }

    // The text stops at the core's host input limit, 8 MiB. On the way the
    // writer allocates the text and its growth (about 19 MB measured for a
    // wide array of numbers), and for a shared tree one frame and iterator
    // per container written (about 140 MB measured for [e, e] nested 40 or
    // 60 times, both cut at the same 8 MiB). Each ceiling is the measured
    // figure with about a fifth more.
    private val wideCeiling = 24L shl 20
    private val sharedCeiling = 160L shl 20

    @Test
    fun wideAndSharedValuesStopAtTheHostInputLimitWithinACeiling() {
        val wide = JsonArray(Collections.nCopies(100_000_000, JsonPrimitive(1)))
        fun shared(times: Int): JsonElement {
            var value: JsonElement = JsonArray(emptyList())
            repeat(times) { value = JsonArray(listOf(value, value)) }
            return value
        }
        val inputs = mapOf(
            "100,000,000 wide" to (wide to wideCeiling),
            "[e, e] 40 times" to (shared(40) to sharedCeiling),
            "[e, e] 60 times" to (shared(60) to sharedCeiling),
        )
        val allocated = mutableListOf<String>()
        for ((name, input) in inputs) {
            val (value, ceiling) = input
            for ((entry, call) in listOf<Pair<String, () -> Unit>>(
                "context" to { buildMessageText("b", value, emptyList(), false) },
                "form state" to { actionUserMessageText("L", value, null) },
                "action context" to { actionUserMessageText("L", null, value) },
            )) {
                val (bytes, refusal) = allocationOf(call)
                assertEquals("$name $entry", OpenUIException.Kind.LimitExceeded, refusal.kind)
                // The core's own refusal for text this size (ruled on #266; MessageInputTest compares it with the core).
                assertEquals("$name $entry", "message exceeds the program-size limit", refusal.message)
                if (bytes !in 1..ceiling) allocated += "$name $entry: $bytes bytes, ceiling $ceiling"
            }
        }
        assertTrue("over the ceiling: $allocated", allocated.isEmpty())
    }
}
