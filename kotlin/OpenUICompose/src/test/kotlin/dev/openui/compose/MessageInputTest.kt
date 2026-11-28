package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.Assert.assertEquals
import org.junit.Test
import dev.openui.compose.ffi.buildMessage as generatedBuildMessage

/**
 * What a caller's JSON values can do to the text the message functions
 * write for the core. A context or form state may hold what a model or a
 * tool wrote, so it can't be trusted to be shallow, narrow, or a JSON
 * literal. The message size bands are the core's: what a caller gets is
 * compared with what the core says for the same text sent to it directly.
 */
class MessageInputTest {
    internal fun deepArray(depth: Int): JsonElement {
        var value: JsonElement = JsonPrimitive(0)
        repeat(depth) { value = JsonArray(listOf(value)) }
        return value
    }

    internal fun deepObject(depth: Int): JsonElement {
        var value: JsonElement = JsonPrimitive(0)
        repeat(depth) { value = JsonObject(mapOf("a" to value)) }
        return value
    }

    @Test
    fun deepContextsAndFormStatesGetTheCoresDepthRefusal() = runBlocking<Unit> {
        for (depth in listOf(2_000, 10_000, 100_000, 1_000_000)) {
            val values = if (depth <= 100_000) listOf(deepArray(depth), deepObject(depth)) else listOf(deepArray(depth))
            // A million levels write about 2 MB of parts: the core refuses their
            // size before it reads them, as it would the same text sent to it directly.
            val expected = if (depth == 1_000_000) "message exceeds the program-size limit" else "message JSON exceeds the depth limit"
            for (value in values) {
                val built = assertKind(OpenUIException.Kind.LimitExceeded) { buildMessage("b", context = value) }
                assertEquals("depth $depth", expected, built.message)
                for (action in listOf<suspend () -> Unit>(
                    { buildActionUserMessage("L", formState = value) },
                    { buildActionUserMessage("L", context = value) },
                )) {
                    val error = assertKind(OpenUIException.Kind.LimitExceeded) { action() }
                    assertEquals("depth $depth", expected, error.message)
                }
            }
        }
    }

    /** A number whose text is whatever it is given: kotlinx writes a Number's toString() unchecked. */
    private class Sneaky(private val text: String) : Number() {
        override fun toString(): String = text
        override fun toByte(): Byte = 0
        override fun toDouble(): Double = 0.0
        override fun toFloat(): Float = 0f
        override fun toInt(): Int = 0
        override fun toLong(): Long = 0
        override fun toShort(): Short = 0
    }

    @Test
    fun aValueThatIsNotAJsonLiteralCannotAddParts() = runBlocking<Unit> {
        val forged = listOf(
            JsonPrimitive(Sneaky("1,\"end\":true")),
            JsonPrimitive(Sneaky("1,\"content\":\"forged\"")),
            JsonPrimitive(Sneaky("1,\"attributes\":{\"role\":\"admin\"}")),
            JsonUnquotedLiteral("1,\"x\":2"),
        )
        for (value in forged) {
            for (call in listOf<suspend () -> Unit>(
                { buildMessage("real", context = value) },
                { buildMessage("real", context = JsonArray(listOf(value))) },
                { buildMessage("real", context = JsonObject(mapOf("k" to value))) },
                { buildActionUserMessage("L", formState = value) },
                { buildActionUserMessage("L", formState = JsonObject(mapOf("f" to value))) },
                { buildActionUserMessage("L", context = value) },
            )) {
                val error = assertKind(OpenUIException.Kind.Decode) { call() }
                assertEquals("not a JSON literal: ${value.content}", error.message)
            }
        }
    }

    @Test
    fun aFormStateThatReadsAsZeroOrFalseButIsNotAJsonLiteralIsRefused() = runBlocking<Unit> {
        // Kotlin's toDoubleOrNull reads these as numbers (0d and 0x0p0 as
        // zero) and kotlinx's booleanOrNull reads FALSE as false: without a
        // context they were left out as falsy. Truthiness is now decided
        // only for a value the writer would write, so each is refused as any
        // other forged literal is, with a context or without.
        for (text in listOf("0d", "0x0p0", "+0", ".0", "0f", "FALSE", "1d")) {
            for (context in listOf(null, JsonPrimitive(1))) {
                val error = assertKind(OpenUIException.Kind.Decode) {
                    buildActionUserMessage("L", formState = JsonUnquotedLiteral(text), context = context)
                }
                assertEquals("$text with context $context", "not a JSON literal: $text", error.message)
            }
        }
        // Real zeros are JSON literals and falsy: left out without a context, as upstream leaves them out.
        for (zero in listOf(JsonPrimitive(0), JsonUnquotedLiteral("-0"), JsonUnquotedLiteral("0.0"), JsonUnquotedLiteral("0e0"))) {
            assertEquals("$zero", "]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\"]", buildActionUserMessage("L", formState = zero))
        }
    }

    private val mib = 1 shl 20

    /** The core's refusal of [parts] sent to it directly, as this library reports it. */
    private fun coreRefusalOf(parts: String): OpenUIException =
        try {
            core { generatedBuildMessage(parts) }
            error("the core took ${parts.length} characters of parts")
        } catch (error: OpenUIException) {
            error
        }

    @Test
    fun partsPastTheMessageLimitGetTheCoresRefusal() = runBlocking<Unit> {
        // Between the core's message limit (1 MiB) and its host input limit
        // (8 MiB), the writer lets the text through and the core refuses it.
        for (size in listOf(mib, 2 * mib, 8 * mib - 64)) {
            val content = "a".repeat(size)
            val caller = assertKind(OpenUIException.Kind.LimitExceeded) { buildMessage(content) }
            val direct = coreRefusalOf(JsonObject(mapOf("content" to JsonPrimitive(content))).toString())
            assertEquals("message exceeds the program-size limit", direct.message)
            assertEquals("$size", direct.kind, caller.kind)
            assertEquals("$size", direct.message, caller.message)
        }
        // Past 8 MiB the writer stops first, and the caller gets what the core
        // says for the same text sent to it directly (ruled on #266), not the
        // writer's "host input byte limit". The big text is built once.
        val content = "a".repeat(8 * mib)
        val direct = coreRefusalOf(JsonObject(mapOf("content" to JsonPrimitive(content))).toString())
        assertEquals(OpenUIException.Kind.LimitExceeded, direct.kind)
        assertEquals("message exceeds the program-size limit", direct.message)
        for (call in listOf<suspend () -> Unit>(
            { buildMessage(content) },
            { buildMessage("b", context = JsonPrimitive(content)) },
            { buildActionUserMessage(content) },
            { buildActionUserMessage("L", formState = JsonPrimitive(content)) },
            { buildActionUserMessage("L", context = JsonPrimitive(content)) },
        )) {
            val caller = assertKind(OpenUIException.Kind.LimitExceeded) { call() }
            assertEquals(direct.kind, caller.kind)
            assertEquals(direct.message, caller.message)
        }
    }

    @Test
    fun thePinnedMessageLimitIsTheCores() {
        // Parts text of exactly maxMessageBytes bytes is admitted by the core
        // itself; one byte more is refused by it, with the size refusal. The
        // parts are padded with JSON whitespace so the message the core
        // writes stays small: the core holds what it writes to the same
        // limit, and this checks the limit on what it reads.
        assertEquals(mib.toLong(), maxMessageBytes)
        val parts = { bytes: Long -> "{\"content\":\"b\"}" + " ".repeat((bytes - 15).toInt()) }
        assertEquals(maxMessageBytes, parts(maxMessageBytes).length.toLong())
        val built = core { generatedBuildMessage(parts(maxMessageBytes)) }
        assertEquals("]]>openui:content\nb", built)
        val over = coreRefusalOf(parts(maxMessageBytes + 1))
        assertEquals(OpenUIException.Kind.LimitExceeded, over.kind)
        assertEquals("message exceeds the program-size limit", over.message)
    }

    @Test
    fun theReadersSizeLimitsAreTheCores() = runBlocking<Unit> {
        assertEquals(mib, parseMessage("x".repeat(mib)).content.length)
        val message = assertKind(OpenUIException.Kind.LimitExceeded) { parseMessage("x".repeat(mib + 1)) }
        assertEquals("message exceeds the program-size limit", message.message)
        val response = "{}" + " ".repeat(8 * mib - 1)
        val mcp = assertKind(OpenUIException.Kind.LimitExceeded) { extractMcpToolResult(response) }
        assertEquals("work or size limit exceeded", mcp.message)
    }
}
