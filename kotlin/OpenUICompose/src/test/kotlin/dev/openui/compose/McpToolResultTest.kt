package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The MCP result helper against upstream's record:
 * conformance/golden/mcp-results.jsonl, written by lang-core's own
 * `extractToolResult`, the file the Rust, Swift-binding and JavaScript
 * tests compare with.
 */
class McpToolResultTest {
    @Test
    fun everyRecordedResponseGivesUpstreamsOutcome() = runBlocking<Unit> {
        val lines = RecordedMessages.text("golden/mcp-results.jsonl").trimEnd('\n').split('\n')
        var values = 0
        var reported = 0
        var thrown = 0
        for (line in lines) {
            val row = recordedJson(line, "a recorded row").jsonObject
            val name = row.getValue("name").jsonPrimitive.content
            val input = row.getValue("input").jsonPrimitive.content
            val outcome = row.getValue("outcome").jsonObject
            if (outcome["thrown"] != null) {
                // A JavaScript TypeError from a malformed shape: the core's Evaluation, with upstream's message.
                val error = assertKind(OpenUIException.Kind.Evaluation) { extractMcpToolResult(input) }
                assertEquals(name, outcome.getValue("reason").jsonPrimitive.content, error.message)
                thrown += 1
                continue
            }
            val actual = when (val result = extractMcpToolResult(input)) {
                is McpToolOutcome.Value -> JsonObject(mapOf("value" to result.value)).also { values += 1 }
                is McpToolOutcome.ToolReported -> JsonObject(mapOf("error" to JsonPrimitive(result.text))).also { reported += 1 }
            }
            assertEquals(name, jsJson(outcome), jsJson(actual))
        }
        // All 73 recorded cases: 48 values, 15 tool-reported errors, 10 thrown.
        assertEquals(73, lines.size)
        assertEquals(48, values)
        assertEquals(15, reported)
        assertEquals(10, thrown)
    }

    // OpenUINative's MessageTests, case for case.

    @Test
    fun readsMcpValuesAndToolReportedErrors() = runBlocking<Unit> {
        assertEquals(
            McpToolOutcome.Value(JsonPrimitive(false)),
            extractMcpToolResult("""{"structuredContent":false,"content":[{"type":"text","text":"fallback"}]}"""),
        )
        assertEquals(
            McpToolOutcome.Value(JsonArray(listOf(JsonPrimitive(1)))),
            extractMcpToolResult("""{"content":[{"type":"text","text":"[1"},{"type":"text","text":"]"}]}"""),
        )
        assertEquals(McpToolOutcome.Value(JsonNull), extractMcpToolResult("{}"))
        assertEquals(
            McpToolOutcome.ToolReported("first\nsecond"),
            extractMcpToolResult("""{"isError":true,"content":[{"type":"text","text":"first"},{"type":"text","text":"second"}]}"""),
        )
    }

    @Test
    fun mcpRefusalsKeepTheirCoreKinds() = runBlocking<Unit> {
        assertKind(OpenUIException.Kind.InvalidJson) { extractMcpToolResult("{") }
        val shape = assertKind(OpenUIException.Kind.Evaluation) { extractMcpToolResult("""{"content":1}""") }
        assertEquals("content.filter is not a function", shape.message)
        assertKind(OpenUIException.Kind.LimitExceeded) { extractMcpToolResult("[".repeat(801) + "]".repeat(801)) }
    }
}
