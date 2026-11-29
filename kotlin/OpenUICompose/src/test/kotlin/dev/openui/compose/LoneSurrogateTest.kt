package dev.openui.compose

import dev.openui.compose.ffi.ParseLimits
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import dev.openui.compose.ffi.buildMessage as generatedBuildMessage
import dev.openui.compose.ffi.extractMcpToolResult as generatedExtractMcpToolResult
import dev.openui.compose.ffi.parseMessage as generatedParseMessage

/**
 * Lone surrogates, reversed pairs and NUL through every message entry
 * point (#81, from #103 item 4). A Kotlin String can hold a lone surrogate,
 * as a JavaScript string can; the generated binding refuses one with an
 * untyped MalformedInputException. Through this library nothing untyped
 * escapes and nothing is dropped: message text keeps every UTF-16 unit, as
 * upstream and the JavaScript binding do, and so does an MCP response, as
 * upstream's `JSON.parse` does.
 */
class LoneSurrogateTest {
    private val loneHigh = "\uD800"
    private val loneLow = "\uDFFF"
    private val reversedPair = "\uDE00\uD83D"
    private val cutPair = "\uD83D"
    private val nul = "\u0000"
    private val lone = listOf(loneHigh, loneLow, reversedPair, cutPair)

    private fun assertRefusedUntyped(what: String, call: () -> Unit) {
        try {
            call()
            fail("$what: the generated binding took a lone surrogate")
        } catch (error: CharacterCodingException) {
            // java.nio.charset.MalformedInputException, before the core is reached.
        }
    }

    @Test
    fun theGeneratedEntryPointsRefuseALoneSurrogateUntyped() {
        // The precondition: without this library's crossing, each of them throws.
        for (unit in lone) {
            val text = "a${unit}b"
            assertLoneSurrogate(text)
            assertRefusedUntyped("parseMessage") { generatedParseMessage(text, false) }
            assertRefusedUntyped("buildMessage") { generatedBuildMessage("{\"content\":\"$text\"}") }
            assertRefusedUntyped("extractMcpToolResult") { generatedExtractMcpToolResult("\"$text\"", ParseLimits()) }
        }
        assertFalse(hasLoneSurrogate("a${nul}b"))
        generatedParseMessage("a${nul}b", false)
    }

    @Test
    fun parseMessageKeepsEveryUnitOfContentAndContext() = runBlocking<Unit> {
        for (unit in lone + nul + "😀") {
            val content = "a${unit}b"
            for (streaming in listOf(false, true)) {
                val contextText = "[\"x${unit}y\"]"
                val raw = "]]>openui:content\n$content\n]]>openui:context\n$contextText\n]]>openui:end"
                val read = parseMessage(raw, streaming)
                assertEquals(content, read.content)
                // The core read the marker lines: Kotlin alone would not split the parts.
                // JSON.parse takes a raw lone surrogate in a string, but not a raw NUL:
                // that context is not JSON, so it is read as its text.
                val context = if (unit == nul) JsonPrimitive(contextText) else JsonArray(listOf(JsonPrimitive("x${unit}y")))
                assertEquals(context, read.context)
                assertEquals(!streaming, read.end)
            }
            // A text ending on the unit, as a chunk cut through a pair does.
            assertEquals("a$unit", parseMessage("]]>openui:content\na$unit", streaming = true).content)
        }
    }

    @Test
    fun buildMessageWritesEveryUnitOfContentAndContextAsUpstreamDoes() = runBlocking<Unit> {
        for (unit in lone + nul) {
            val content = "a${unit}b"
            val context = JsonArray(listOf(JsonPrimitive("x${unit}y")))
            val written = buildMessage(content, context = context, attributes = listOf("k" to "v"), end = true)
            // Upstream writes content verbatim, and the context as JSON.stringify does: a lone unit as its escape.
            val escaped = jsJson(context)
            assertTrue(escaped, escaped.contains("\\u") && !hasLoneSurrogate(escaped))
            assertEquals("]]>openui:content?k=v\n$content\n]]>openui:context\n$escaped\n]]>openui:end", written)
            val read = parseMessage(written)
            assertEquals(content, read.content)
            assertEquals(context, read.context)
            assertEquals(listOf("k" to "v"), read.attributes)
            assertTrue(read.end)
        }
    }

    @Test
    fun aLoneSurrogateInAnAttributeIsRefusedTyped() = runBlocking<Unit> {
        for (unit in lone) {
            assertLoneSurrogate("v$unit")
            // Upstream's encodeURIComponent throws URIError; the core refuses with InvalidAttribute.
            val value = assertKind(OpenUIException.Kind.InvalidAttribute) { buildMessage("body", attributes = listOf("k" to "v$unit")) }
            assertEquals("cannot URI-encode message attribute containing a lone surrogate or reserved scalar", value.message)
            assertKind(OpenUIException.Kind.InvalidAttribute) { buildMessage("body", attributes = listOf("k$unit" to "v")) }
        }
        // NUL is encoded, and read back.
        val written = buildMessage("body", attributes = listOf("k$nul" to "v$nul"))
        assertEquals("]]>openui:content?k%00=v%00\nbody", written)
        assertEquals(listOf("k$nul" to "v$nul"), parseMessage(written).attributes)
    }

    @Test
    fun buildActionUserMessageKeepsEveryUnitOfItsLabelAndContext() = runBlocking<Unit> {
        for (unit in lone + nul) {
            val label = "Save${unit}"
            val written = buildActionUserMessage(label, context = JsonPrimitive("c$unit"))
            val read = parseMessage(written)
            assertEquals(label, read.content)
            val parts = read.context.jsonArray
            assertEquals("User clicked: $label", parts[0].jsonPrimitive.content)
            assertEquals(JsonPrimitive("c$unit"), parts[2])
        }
    }

    @Test
    fun contextKeysKeepEveryUnitBothWays() = runBlocking<Unit> {
        for (unit in lone + nul) {
            val key = "k$unit"
            // Read: a key in the message's context JSON (raw, as JSON.parse takes it).
            if (unit != nul) {
                val read = parseMessage("]]>openui:context\n{\"$key\":1}")
                assertEquals(JsonObject(mapOf(key to JsonPrimitive(1))), read.context)
            }
            // Write: a context key, written as JSON.stringify writes it, and read back.
            val context = JsonObject(mapOf(key to JsonArray(listOf(JsonObject(mapOf(key to JsonPrimitive("v$unit")))))))
            val written = buildMessage("b", context = context)
            assertEquals("]]>openui:content\nb\n]]>openui:context\n${jsJson(context)}", written)
            assertEquals(context, parseMessage(written).context)
        }
    }

    @Test
    fun anActionFormStateKeepsEveryUnitOfItsKeysAndValues() = runBlocking<Unit> {
        for (unit in lone + nul) {
            val formState = JsonObject(mapOf("f$unit" to JsonObject(mapOf("value" to JsonPrimitive("v$unit")))))
            for (context in listOf(null, JsonPrimitive("c$unit"))) {
                val written = buildActionUserMessage("Save", formState = formState, context = context)
                val parts = parseMessage(written).context.jsonArray
                assertEquals("User clicked: Save", parts[0].jsonPrimitive.content)
                assertEquals(formState, parts[1])
                if (context != null) assertEquals(context, parts[2])
            }
        }
    }

    /**
     * A raw lone surrogate in an MCP response is kept, as upstream's
     * `JSON.parse` keeps it (ruled on #266). Upstream's generator,
     * reference/mcp-results.ts, records the escaped forms:
     * line 66, `add('lone surrogate in text', content(text('\ud800')))`,
     * gives the value "\ud800"; line 67, `add('lone surrogate in error',
     * error(text('\udfff')))`, the error "\udfff"; and line 71,
     * `add('surrogate pair joined inside JSON text', content(text('"\ud83d'),
     * text('\ude00"')))`, the value "😀". `JSON.stringify` writes each
     * lone unit there as its escape, and `JSON.parse` reads the raw unit as
     * the same string, so upstream's value for the raw response is the
     * recorded one. Since #297 it also records one raw case, line 69,
     * `raw lone surrogate in response text`, which McpToolResultTest checks.
     */
    @Test
    fun anMcpResponsesRawLoneSurrogateIsKeptAsUpstreamKeepsIt() = runBlocking<Unit> {
        // Lines 66 and 67, raw.
        assertEquals(McpToolOutcome.Value(JsonPrimitive("\uD800")), extractMcpToolResult("{\"content\":[{\"type\":\"text\",\"text\":\"\uD800\"}]}"))
        assertEquals(
            McpToolOutcome.ToolReported("\uDFFF"),
            extractMcpToolResult("{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"\uDFFF\"}]}"),
        )
        // Lines 68 and 69, raw: two halves in two parts join into one pair, as text and inside JSON text.
        assertEquals(
            McpToolOutcome.Value(JsonPrimitive("😀")),
            extractMcpToolResult("{\"content\":[{\"type\":\"text\",\"text\":\"\uD83D\"},{\"type\":\"text\",\"text\":\"\uDE00\"}]}"),
        )
        assertEquals(
            McpToolOutcome.Value(JsonPrimitive("😀")),
            extractMcpToolResult("{\"content\":[{\"type\":\"text\",\"text\":\"\\\"\uD83D\"},{\"type\":\"text\",\"text\":\"\uDE00\\\"\"}]}"),
        )
        for (unit in lone) {
            val text = "a${unit}b"
            assertLoneSurrogate(text)
            assertEquals(
                McpToolOutcome.Value(JsonPrimitive(text)),
                extractMcpToolResult("{\"content\":[{\"type\":\"text\",\"text\":\"$text\"}]}"),
            )
            assertEquals(
                McpToolOutcome.ToolReported(text),
                extractMcpToolResult("{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"$text\"}]}"),
            )
            assertEquals(McpToolOutcome.Value(JsonPrimitive(text)), extractMcpToolResult("{\"structuredContent\":\"$text\"}"))
            assertEquals(
                McpToolOutcome.Value(JsonObject(mapOf("k$unit" to JsonPrimitive(1)))),
                extractMcpToolResult("{\"structuredContent\":{\"k$unit\":1}}"),
            )
        }
        // Written as a JSON escape, a lone surrogate is kept, as upstream keeps it.
        assertEquals(
            McpToolOutcome.Value(JsonPrimitive("a\uD800b")),
            extractMcpToolResult("""{"content":[{"type":"text","text":"a\ud800b"}]}"""),
        )
        // NUL: escaped it is kept; raw inside a JSON string it is not JSON, and the core says so.
        assertEquals(
            McpToolOutcome.Value(JsonPrimitive("a${nul}b")),
            extractMcpToolResult("""{"content":[{"type":"text","text":"a\u0000b"}]}"""),
        )
        assertKind(OpenUIException.Kind.InvalidJson) { extractMcpToolResult("{\"structuredContent\":\"a${nul}b\"}") }
    }

    /**
     * A real scalar in U+10F800 to U+10FFFF is the core's stand-in for a
     * lone surrogate, so at every message entry point it comes back as that
     * lone surrogate, and in an attribute it is refused as one is. This is
     * the documented cross-binding behaviour: CONFORMANCE.md, "Message
     * format", the paragraphs on the core's reserved U+10F800–U+10FFFF
     * scalars. U+10F7FF, just below the range, is kept.
     */
    @Test
    fun aReservedScalarComesBackAsItsLoneSurrogate() = runBlocking<Unit> {
        val cases = listOf(0x10F800 to "\uD800", 0x10FBFF to "\uDBFF", 0x10FC00 to "\uDC00", 0x10FFFF to "\uDFFF")
        for ((scalar, unit) in cases) {
            val text = "a" + String(Character.toChars(scalar)) + "b"
            val lone = "a${unit}b"
            val escaped = "a\\u" + "%04x".format(unit[0].code) + "b"
            val name = "U+%X".format(scalar)
            assertEquals(name, "]]>openui:content\n$lone", buildMessage(text))
            // A string context is written verbatim; a JSON one by the core, which escapes the lone unit.
            assertEquals(name, "]]>openui:content\nc\n]]>openui:context\n$lone", buildMessage("c", context = JsonPrimitive(text)))
            assertEquals(name, "]]>openui:content\nc\n]]>openui:context\n[\"$escaped\"]", buildMessage("c", context = JsonArray(listOf(JsonPrimitive(text)))))
            assertEquals(name, "]]>openui:content\nc\n]]>openui:context\n{\"$escaped\":1}", buildMessage("c", context = JsonObject(mapOf(text to JsonPrimitive(1)))))
            assertEquals(name, "]]>openui:content\n$lone\n]]>openui:context\n[\"User clicked: $escaped\"]", buildActionUserMessage(text))
            assertEquals(name, "]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\",{},\"$escaped\"]", buildActionUserMessage("L", context = JsonPrimitive(text)))
            assertEquals(name, lone, parseMessage(text).content)
            assertEquals(name, JsonArray(listOf(JsonPrimitive(lone))), parseMessage("]]>openui:context\n[\"$text\"]").context)
            assertEquals(name, McpToolOutcome.Value(JsonPrimitive(lone)), extractMcpToolResult("{\"content\":[{\"type\":\"text\",\"text\":\"$text\"}]}"))
            assertEquals(name, McpToolOutcome.Value(JsonPrimitive(lone)), extractMcpToolResult("{\"structuredContent\":\"$text\"}"))
            for (attributes in listOf(listOf(text to "v"), listOf("k" to text))) {
                val error = assertKind(OpenUIException.Kind.InvalidAttribute) { buildMessage("c", attributes = attributes) }
                assertEquals(name, "cannot URI-encode message attribute containing a lone surrogate or reserved scalar", error.message)
            }
        }
        val below = "a" + String(Character.toChars(0x10F7FF)) + "b"
        assertEquals("]]>openui:content\n$below", buildMessage(below))
        assertEquals("]]>openui:content\nc\n]]>openui:context\n[\"$below\"]", buildMessage("c", context = JsonArray(listOf(JsonPrimitive(below)))))
        assertEquals("]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\",{},\"$below\"]", buildActionUserMessage("L", context = JsonPrimitive(below)))
        assertEquals("]]>openui:content?a%F4%8F%9F%BFb=v\nc", buildMessage("c", attributes = listOf(below to "v")))
        assertEquals(below, parseMessage(below).content)
        assertEquals(McpToolOutcome.Value(JsonPrimitive(below)), extractMcpToolResult("{\"structuredContent\":\"$below\"}"))
    }
}
