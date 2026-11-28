package dev.openui.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The tool provider driver held to upstream's record: the scenario of
 * `reference/tool-provider-scenarios.ts` (`transcript`), which upstream's
 * renderer ran with lang-core's query manager to make
 * `conformance/golden/tool-provider.jsonl`, replayed through a live
 * program with the Kotlin driver. Each row's tree, query snapshot and calls
 * must be upstream's. The JavaScript driver replays the same file
 * (`crates/openui-wasm/js/queries.test.ts`).
 *
 * Upstream swaps providers between rows; here one provider changes what it
 * does, as an app's would. An MCP client's response goes through the
 * library's MCP helper, as upstream's renderer passes it through
 * `extractToolResult`.
 */
class RecordedToolProviderTest {
    private val world = DriverWorld("""{"${'$'}defs":{"Box":{"properties":{"value":{}}}}}""")

    @After
    fun tearDown() = world.close()

    @Test
    fun theDriverMatchesUpstreamsRecordThroughProviderChangesAndRetry() {
        val expected = File(conformance, "golden/tool-provider.jsonl").readLines().filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it) as JsonObject }
        val program = "\$n=1\nq=Query(\"read\",{n:\$n},\"waiting\")\nroot=Box(q)"
        val calls = mutableListOf<Pair<String, JsonElement?>>()
        var current: (String, JsonElement?) -> JsonElement = { _, _ -> JsonNull }
        val rows = mutableListOf<JsonObject>()

        fun observe(label: String) {
            val root = world.live.root!!
            val queries = world.live.queries
            val snapshot = LinkedHashMap<String, JsonElement>()
            snapshot["__openui_loading"] = JsonArray(queries.loading.map(::JsonPrimitive))
            snapshot["__openui_refetching"] = JsonArray(queries.refetching.map(::JsonPrimitive))
            snapshot["__openui_errors"] = JsonArray(queries.errors.map { it.json })
            snapshot.putAll(queries.values)
            rows += JsonObject(mapOf(
                "label" to JsonPrimitive(label),
                "typeName" to JsonPrimitive(root.typeName),
                "value" to json(root.prop("value")),
                "errors" to JsonArray(world.live.errors.map { JsonPrimitive(it.toString()) }),
                "snapshot" to JsonObject(snapshot),
                "calls" to JsonArray(calls.map { (name, args) -> JsonArray(listOf(JsonPrimitive(name), args ?: JsonNull)) }),
            ))
            calls.clear()
        }

        // Each call waits until the test lets it answer, as upstream's
        // provider promise settles only after the row before is observed.
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        fun settled(label: String) {
            gates.forEach { it.complete(Unit) }
            gates.clear()
            world.idle()
            observe(label)
        }
        current = { name, args ->
            calls += name to args
            JsonPrimitive("first")
        }
        world.attach { name, args ->
            val gate = CompletableDeferred<Unit>()
            gates += gate
            val answer = current(name, args)
            gate.await()
            answer
        }
        world.onMain { show(program, streaming = true) }
        observe("streaming")
        world.onMain { show(program, streaming = false) }
        observe("settled")
        settled("map success")

        fun mcp(response: String): JsonElement = when (val outcome = mcpToolOutcome(response)) {
            is McpToolOutcome.Value -> outcome.value
            is McpToolOutcome.ToolReported -> throw ToolProviderException.ToolReported(outcome.text)
        }
        current = { name, args ->
            calls += name to args
            mcp("""{"structuredContent":{"result":2},"content":[{"type":"text","text":"ignored"}]}""")
        }
        observe("swapped")
        world.onMain { set("\$n", JsonPrimitive(2)) }
        observe("refetch")
        settled("MCP success")

        val providers = listOf<Pair<String, (String, JsonElement?) -> JsonElement>>(
            "MCP error" to { _, _ -> mcp("""{"isError":true,"content":[{"type":"text","text":"bad"}]}""") },
            "missing" to { _, _ -> throw ToolProviderException.ToolNotFound(listOf("zebra", "read", "apple")) },
            "rejection" to { _, _ -> throw Exception("offline") },
            "thrown string" to { _, _ -> throw ToolProviderException.Failed("denied") },
            "undefined result" to { _, _ -> JsonNull },
        )
        for ((label, provider) in providers) {
            current = provider
            world.onMain { retryFailedQueries() }
            settled(label)
        }

        assertEquals(expected.size, rows.size)
        for ((row, recorded) in rows.zip(expected)) {
            val label = (recorded["label"] as JsonPrimitive).content
            assertEquals(label, row["label"].toString().trim('"'))
            val tree = recorded["tree"] as JsonObject
            val recordedRoot = tree["root"] as JsonObject
            assertEquals(label, recordedRoot["typeName"], row["typeName"])
            assertEquals(label, (recordedRoot["props"] as JsonObject)["value"].toString(), row["value"].toString())
            assertEquals(label, (tree["errors"] as JsonArray).size, (row["errors"] as JsonArray).size)
            // Key order included: the snapshot's text is compared.
            assertEquals(label, recorded["snapshot"].toString(), row["snapshot"].toString())
            val recordedCalls = (recorded["calls"] as JsonArray).map { call ->
                val (kind, _, request) = call as JsonArray
                if ((kind as JsonPrimitive).content == "MCP") {
                    val r = request as JsonObject
                    JsonArray(listOf(r["name"]!!, r["arguments"]!!))
                } else {
                    JsonArray(listOf(JsonPrimitive("read"), request))
                }
            }
            assertEquals(label, JsonArray(recordedCalls).toString(), row["calls"].toString())
        }
    }

    /** A drawn prop's value as JSON, for comparing with the recorded tree. */
    private fun json(value: PropValue?): JsonElement = when (value) {
        null -> JsonNull
        is PropValue.Scalar -> value.json
        is PropValue.Record -> JsonObject(value.fields.associate { it.name to json(it.value) })
        is PropValue.ListValue -> JsonArray(value.items.map(::json))
        else -> error("not expected in this record: $value")
    }
}
