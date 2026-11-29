package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class ChartToolResultTest {
    @Test fun maximumMcpResponseAdmitsEveryChartRowAndOneMoreByteIsRefused() = runBlocking<Unit> {
        val response = largeChartResponse()
        assertEquals(8 shl 20, response.length)
        assertKind(OpenUIException.Kind.LimitExceeded) { extractMcpToolResult("$response ") }
        val payload = (extractMcpToolResult(response) as McpToolOutcome.Value).value.jsonObject
        val rows = payload.getValue("rows")
        val definition = defineComponent("BarChart", "", listOf(
            PropDefinition("labels", PropType.array(PropType.string)),
            PropDefinition("series", PropType.array(PropType.any)),
        ))
        val live = LiveProgram(createLibrary(listOf(definition)))
        try {
            live.show("root = BarChart([\"day\", \"Count\"], \$rows)")
            live.set("\$rows", rows)
            assertFalse(live.sizeLimited)
            val shown = (live.root!!.prop("series") as PropValue.ListValue).items
            assertEquals(4096, shown.size)
            val last = (shown.last() as PropValue.ListValue).items
            assertEquals("Day4095", (last.first() as PropValue.Scalar).json.content)
            assertEquals("4095", (last.last() as PropValue.Scalar).json.content.trim())
            // Shift one byte at a time in principle, by binary search in practice, from
            // the note to the final numeric cell. The envelope always stays exactly 8 MiB.
            // The store and the evaluated tree can hit their own limits before the envelope.
            suspend fun fits(extra: Int): Boolean {
                val input = largeChartResponse(extra)
                val trial = (extractMcpToolResult(input) as McpToolOutcome.Value).value.jsonObject.getValue("rows")
                try {
                    live.set("\$rows", trial)
                } catch (e: OpenUIException) {
                    if (e.kind == OpenUIException.Kind.RefusedWrite || e.kind == OpenUIException.Kind.LimitExceeded) return false
                    throw e
                }
                if (live.sizeLimited) return false
                val displayed = (live.root!!.prop("series") as PropValue.ListValue).items
                assertEquals(4096, displayed.size)
                val cell = (displayed.last() as PropValue.ListValue).items.last() as PropValue.Scalar
                assertEquals(trial.jsonArray.last().jsonArray.last().jsonPrimitive.content, cell.json.content)
                return true
            }

            var admitted = 0
            val slack = payload.getValue("note").jsonPrimitive.content.length
            var outside = slack + 1
            if (fits(slack)) admitted = slack
            while (outside - admitted > 1) {
                val next = admitted + (outside - admitted) / 2
                if (fits(next)) admitted = next else outside = next
            }
            assertTrue(fits(admitted))
            if (admitted < slack) assertFalse(fits(admitted + 1))
            val plottedBytes = rows.toString().length + admitted
            println("Largest admitted rows for this 4096-row chart: $plottedBytes JSON bytes in an ${response.length}-byte MCP envelope")
        } finally {
            live.dispose()
        }
    }
}
