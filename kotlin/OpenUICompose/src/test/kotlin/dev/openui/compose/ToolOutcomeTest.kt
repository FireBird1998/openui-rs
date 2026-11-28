package dev.openui.compose

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a tool provider can hand back, and what each becomes at the live
 * program seam: a result the core reads, or the query's error. A provider's
 * result is anyone's (deep, wide, forged, non-finite, lone surrogates, huge,
 * an exception, nothing at all), and every one of them ends the call with
 * something visible. Each result goes through the library's one JSON writer.
 */
class ToolOutcomeTest {
    private val world = DriverWorld()
    private val live get() = world.live
    private var answer: suspend () -> JsonElement = { JsonNull }

    @After
    fun tearDown() = world.close()

    /** The query's value after the provider gives [result]; or its error, as "error: <message>". */
    private fun outcome(result: suspend () -> JsonElement): Any? {
        answer = result
        if (!live.hasToolProvider) {
            world.onMain { show("q = Query(\"read\", {}, \"none\")\nroot = Box(q)") }
            world.attach { _, _ -> answer() }
        } else {
            world.onMain { retryFailedQueries() }
        }
        assertTrue("settled", live.queries.loading.isEmpty())
        assertTrue(world.errors.toString(), world.errors.isEmpty())
        val error = live.queries.errors.singleOrNull()
        return if (error != null) "error: ${error.message}" else live.queries.values["q"]
    }

    private fun failedWith(message: String) = "error: Query \"read\" failed: $message"

    @Test
    fun aValueAtTheCoresLimitIsTaken() {
        val atLimit = "x".repeat(maxJsonBytes.toInt() - 2)
        assertEquals(JsonPrimitive(atLimit), outcome { JsonPrimitive(atLimit) })
    }

    @Test
    fun oneByteMoreIsTheCoresSizeError() {
        val limit = maxJsonBytes.toInt()
        // One byte over: the writer stops, and the core refuses a result of
        // its own just over the limit with its own words.
        val sizeError = failedWith("tool result exceeds the result size limit of $limit bytes")
        assertEquals(sizeError, outcome { JsonPrimitive("x".repeat(limit - 1)) })
        // A virtual array of a hundred million items: the writer stops at the
        // limit without listing them, and the error is the same.
        val wide = object : AbstractList<JsonElement>() {
            override val size = 100_000_000
            override fun get(index: Int): JsonElement = JsonPrimitive(1)
        }
        assertEquals(sizeError, outcome { JsonArray(wide) })
    }

    @Test
    fun aDeepResultIsTheCoresDepthError() {
        var deep: JsonElement = JsonPrimitive("leaf")
        repeat(100_000) { deep = JsonArray(listOf(deep)) }
        val result = outcome { deep } as String
        assertTrue(result, result.startsWith(failedWith("tool result nests deeper than the depth limit of ")))
    }

    @Test
    fun nonFiniteNumbersAreNullAndLoneSurrogatesComeBackUnchanged() {
        assertEquals(JsonArray(listOf(JsonNull, JsonNull, JsonPrimitive(1.5))),
            outcome { JsonArray(listOf(JsonPrimitive(Double.NaN), JsonPrimitive(Double.NEGATIVE_INFINITY), JsonPrimitive(1.5))) })
        assertEquals(JsonNull, outcome { JsonPrimitive(Float.POSITIVE_INFINITY) })
        val lone = JsonObject(mapOf("k\uDBFF" to JsonPrimitive("lone \uD800, a pair 😀 and \uDC00")))
        assertEquals(lone, outcome { lone })
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun aForgedLiteralIsAFailedCallAndAddsNothing() {
        val forged = JsonObject(mapOf("a" to JsonUnquotedLiteral("1,\"x\":2")))
        assertEquals(failedWith("not a JSON literal: 1,\"x\":2"), outcome { forged })
        val number = object : Number() {
            override fun toByte() = 0.toByte()
            override fun toDouble() = 0.0
            override fun toFloat() = 0f
            override fun toInt() = 0
            override fun toLong() = 0L
            override fun toShort() = 0.toShort()
            override fun toString() = "0}"
        }
        assertEquals(failedWith("not a JSON literal: 0}"), outcome { JsonPrimitive(number) })
    }

    @Test
    fun aMapThatThrowsWhileItIsReadIsAFailedCall() {
        val throwing = object : AbstractMap<String, JsonElement>() {
            override val entries: Set<Map.Entry<String, JsonElement>> get() = throw IllegalStateException("no entries today")
        }
        assertEquals(failedWith("no entries today"), outcome { JsonObject(throwing) })
    }

    @Test
    fun exceptionsAreFailedCallsWithTheirMessages() {
        assertEquals(failedWith("plain"), outcome { throw IllegalArgumentException("plain") })
        assertEquals(failedWith("java.lang.IllegalStateException"), outcome { throw IllegalStateException() })
        assertEquals(failedWith("An operation is not implemented: later"), outcome { TODO("later") })
        // A provider that cancels its own work, while the driver didn't.
        assertEquals(failedWith("cancelled by provider"), outcome { throw CancellationException("gave up") })
        // A message past the core's host input limit: the writer's refusal stands in for it.
        assertEquals(failedWith("host input byte limit"), outcome { throw ToolProviderException.Failed("m".repeat(9 shl 20)) })
        val lone = outcome { throw ToolProviderException.ToolReported("bad \uD800 news") }
        assertEquals("error: Query \"read\" returned an error: bad \uD800 news", lone)
    }
}
