package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The live program against upstream's record (conformance/golden/runtime):
 * for every corpus case it can run, what upstream drew for the whole
 * program, for every step of a stream, and after every binding write.
 */
class RecordedConformanceTest {
    private val runnable by lazy { cases.filter { leftOut(it) == null } }

    /** The persisted values each scenario gives every show: the harness's `{...saved, ...stateValues}`. */
    private fun persisted(case: Case, scenario: String, saved: JsonObject): JsonObject =
        JsonObject((if (scenario == "persisted") saved else emptyMap()) + case.stateValues)

    private fun report(what: String, mismatches: List<String>, checked: Int) {
        if (mismatches.isNotEmpty()) {
            fail(
                "$what: ${mismatches.size} of $checked differ from upstream's record\n" +
                    mismatches.joinToString("\n") { it.lineSequence().first() } + "\n\n" + mismatches.take(4).joinToString("\n\n"),
            )
        }
    }

    @Test
    fun aWholeProgramDrawsWhatUpstreamDrew() = runBlocking {
        assertTrue("the corpus is there (${cases.size} cases)", cases.size > 1000)
        val mismatches = mutableListOf<String>()
        var checked = 0
        for (case in runnable) {
            val one = golden(case, "oneshot") ?: continue
            for (scenario in listOf("defaults", "persisted")) {
                val live = case.live()
                try {
                    live.show(case.program, persisted = persisted(case, scenario, one["saved"].obj()))
                    val expected = one[scenario]!!.jsonObject
                    val actual = live.observation()
                    if (stringify(actual) != stringify(expected)) {
                        mismatches += "${case.name}/$scenario\n- upstream: ${stringify(expected).take(400)}\n+ kotlin:   ${stringify(actual).take(400)}"
                    }
                } catch (error: OpenUIException) {
                    mismatches += "${case.name}/$scenario: ${error.kind} ${error.message}"
                } finally {
                    live.dispose()
                }
                checked++
            }
        }
        println("whole programs: $checked draws of ${runnable.size} cases checked against upstream")
        assertTrue("most of the corpus ran", checked > 1500)
        report("whole programs", mismatches, checked)
    }

    /**
     * The corpus cases whose file is a message in the message format.
     * Upstream's harness fed the raw file to the program parser
     * (reference/runtime.ts, `input` and `run`), so they are streamed here
     * through `show(program)`, as the record was made, and must match at
     * every step. `aMessageThroughTheRawReaderDiffersOnlyInPartialWhileItsContextArrives`
     * sends one through the raw response reader.
     */
    private val messageCases = setOf(
        "docs/openui-lang-message-protocol-02", "docs/openui-lang-specification-index-05", "docs/openui-lang-whats-new-03",
    )

    /**
     * The fingerprint of what a live program draws at each step of [case]
     * streamed in chunking [k]; [seen] gets each step's observation as it is
     * drawn, so nothing is kept that a caller doesn't keep.
     */
    private suspend fun stream(
        case: Case, k: String, scenario: String, raw: Boolean,
        seen: (step: Int, JsonObject) -> Unit = { _, _ -> },
    ): List<String> {
        val saved = golden(case, "oneshot")!!["saved"].obj()
        val values = persisted(case, scenario, saved)
        val live = case.live()
        try {
            val drawn = mutableListOf<String>()
            fun record() {
                val observation = live.observation()
                seen(drawn.size + 1, observation)
                drawn += fingerprint(stringify(observation))
            }
            for (text in prefixes(case.program, plan(case, k)!!)) {
                if (raw) live.show(text, streaming = true, persisted = values) else live.show(text, persisted = values)
                record()
            }
            if (raw) live.show(case.program, streaming = false, persisted = values) else live.show(case.program, persisted = values)
            record()
            return drawn
        } finally {
            live.dispose()
        }
    }

    private fun recordedSteps(case: Case, k: String, scenario: String): List<String> {
        val stream = golden(case, "steps")!![k]!!.jsonObject
        val runs = stream[scenario]!!
        return fingerprints(if (runs.text() == "defaults") stream["defaults"]!! else runs)
    }

    @Test
    fun aStreamDrawsWhatUpstreamDrewAtEveryStep() = runBlocking {
        assertEquals("the message cases are the corpus's messages", messageCases,
            runnable.filter { it.program.startsWith("]]>openui:") }.map { it.name }.toSet())
        val mismatches = mutableListOf<String>()
        var streams = 0
        var steps = 0
        for (case in runnable) {
            val recorded = golden(case, "steps") ?: continue
            for ((k, _) in recorded) {
                // Every chunking of the runtime cases; of the rest of the corpus,
                // the 16-code-point and first random chunkings, and the one the
                // model's stream was recorded with.
                if (!case.name.startsWith("runtime/") && k !in setOf("16", "random-1", "recorded")) continue
                val sizes = plan(case, k) ?: continue
                for (scenario in listOf("defaults", "persisted")) {
                    val key = "${case.name}/$k/$scenario"
                    val expected = recordedSteps(case, k, scenario)
                    assertEquals("$key: one step per push and one for the finish", sizes.size + 1, expected.size)
                    try {
                        var firstDiffering: String? = null
                        val drawn = stream(case, k, scenario, raw = case.name !in messageCases) { step, observation ->
                            if (firstDiffering == null && fingerprint(stringify(observation)) != expected[step - 1]) {
                                firstDiffering = "step $step: " + stringify(observation).take(300)
                            }
                        }
                        val differing = expected.indices.filter { expected[it] != drawn[it] }.map { it + 1 }
                        if (differing.isNotEmpty()) {
                            mismatches += "$key: steps $differing of ${expected.size} differ\n  $firstDiffering"
                        }
                    } catch (error: OpenUIException) {
                        mismatches += "$key: ${error.kind} ${error.message}"
                    }
                    streams++
                    steps += expected.size
                }
            }
        }
        println("streams: $streams streams, $steps steps checked against upstream")
        assertTrue("the streams ran", streams > 3000)
        report("streams", mismatches, streams)
    }

    /** Cases whose binding writes read a query's defaults that call a library function, whose call is cached. */
    private val queryDefaultsKept = setOf("runtime/function-binding-query")

    @Test
    fun aBindingWriteDrawsWhatUpstreamDrew() = runBlocking {
        val mismatches = mutableListOf<String>()
        var writes = 0
        var cases = 0
        var passedOver = 0
        var countsPassedOver = 0
        val keptCalls = mutableListOf<String>()
        for (case in runnable) {
            val recorded = golden(case, "writes") ?: continue
            val saved = golden(case, "oneshot")!!["saved"].obj()
            cases++
            for (scenario in listOf("defaults", "persisted")) {
                val live = case.live()
                try {
                    live.show(case.program, persisted = persisted(case, scenario, saved))
                    live.observation() // counts each write's function calls from here
                    val initial = live.root
                    for ((i, step) in recorded[scenario]!!.jsonArray.withIndex()) {
                        val path = step.obj()["path"].list().map { it.text()!! }
                        val recordedMarker = step.obj()["marker"].obj()
                        val marker = markerAt(initial, path)
                        if (marker == null) {
                            // Upstream's harness takes any object with `__reactive: "assign"`
                            // for a marker; a drawing reads only exactly the marker's
                            // shape (as OpenUINative does), so nothing draws an input there.
                            assertTrue(
                                "${case.name}: only an object that is not exactly a marker is passed over",
                                recordedMarker.keys.toList() != listOf("__reactive", "target", "expr") ||
                                    recordedMarker["target"].text() == null,
                            )
                            passedOver++
                            continue
                        }
                        assertEquals("${case.name}: the marker the tree holds", recordedMarker, marker.json)
                        val expected = step.obj()["observation"]!!.jsonObject
                        var writeError: String? = null
                        try {
                            live.write(marker, step.obj()["value"]!!)
                        } catch (error: OpenUIException) {
                            writeError = "${error.kind}: ${error.message}"
                        }
                        val expectedError = expected["writeError"]?.obj()?.get("message").text()
                        val observed = live.observation()
                        // The live program's session reuses the cached call while
                        // its arguments are unchanged (ADR 0009's argument caching),
                        // across the write and the draw after it, where upstream's
                        // harness evaluates afresh for each (as the Rust corpus test
                        // does, with a new input per write): so here only the count
                        // of the functions' calls differs (CONFORMANCE.md: "A live
                        // session may call a library function fewer times than
                        // upstream when a value changes").
                        val keptDefaults = case.name in queryDefaultsKept
                        if (keptDefaults) {
                            // Upstream's harness: two calls of Identity for each write
                            // (the query's defaults, then the marker's expression) and one
                            // for the draw (the defaults again): three. Here the first
                            // write of a live program makes three too, and each later one
                            // two: the session reuses the cached call while its arguments
                            // are unchanged (ADR 0009's argument caching).
                            assertEquals("${case.name}: upstream's calls", listOf(2, 1), listOf(step.obj()["writeCallCounts"],
                                expected["callCounts"]).map { (it.obj()["Identity"] as JsonPrimitive).content.toInt() })
                            keptCalls += "$scenario ${i + 1}: ${observed["callCounts"].obj()["Identity"]}"
                            countsPassedOver++
                        }
                        val actual = stringify(if (keptDefaults) JsonObject(observed - "callCounts") else observed)
                        // A write here evaluates the tree in the same call, so the
                        // functions' calls are the write's (upstream's writeCallCounts)
                        // and the draw's together.
                        val wanted = stringify(JsonObject((expected - "writeError").let { o -> if (keptDefaults) o - "callCounts" else o }.let { o ->
                            val writeCounts = step.obj()["writeCallCounts"].obj()
                            if ("callCounts" !in o) o else o + ("callCounts" to JsonObject(o["callCounts"].obj().mapValues { (k, v) ->
                                JsonPrimitive((v as JsonPrimitive).content.toInt() +
                                    ((writeCounts[k] as? JsonPrimitive)?.content?.toInt() ?: 0))
                            }))
                        }))
                        if (actual != wanted || (writeError == null) != (expectedError == null) ||
                            (expectedError != null && writeError?.endsWith(expectedError) != true)
                        ) {
                            mismatches += "${case.name}/$scenario/write ${i + 1} of ${step.obj()["value"]}: " +
                                "error $writeError, upstream's $expectedError\n- upstream: ${wanted.take(300)}\n+ kotlin:   ${actual.take(300)}"
                        }
                        writes++
                    }
                } finally {
                    live.dispose()
                }
            }
        }
        println("binding writes: $writes writes in $cases cases checked against upstream; $passedOver to objects not exactly a marker passed over")
        assertTrue("the writes ran", writes > 500)
        assertEquals("the calls of each write whose counts are passed over",
            listOf("defaults", "persisted").flatMap { sc -> (1..9).map { "$sc $it: ${if (it == 1) 3 else 2}" } }, keptCalls)
        assertEquals("writes whose call counts are passed over", 18, countsPassedOver)
        report("binding writes", mismatches, writes)
    }

    /**
     * A message read as what it is: a raw response through the core's
     * reader (ADR 0015; CONFORMANCE.md, "Response bundle reader"). Settled,
     * it draws what upstream drew. While its context line arrives the
     * drawing differs in `partial` only: upstream's harness gave the whole
     * text to the program parser, which still marks the last statement as
     * arriving, where the reader has already framed the content before the
     * context marker, so its program is whole.
     */
    @Test
    fun aMessageThroughTheRawReaderDiffersOnlyInPartialWhileItsContextArrives() = runBlocking {
        val case = cases.first { it.name == "docs/openui-lang-whats-new-03" }
        val expected = recordedSteps(case, "16", "defaults")
        val upstreamSteps = mutableMapOf<Int, String>()
        val readerSteps = mutableMapOf<Int, String>()
        val asRecorded = stream(case, "16", "defaults", raw = false) { step, o -> upstreamSteps[step] = stringify(o) }
        val read = stream(case, "16", "defaults", raw = true) { step, o -> readerSteps[step] = stringify(o) }
        assertEquals("through show(program) every step matches", expected, asRecorded)
        val differing = expected.indices.filter { expected[it] != read[it] }.map { it + 1 }
        assertEquals("the steps that differ", listOf(6, 7), differing)
        assertEquals("settled, the reader draws what upstream drew", expected.last(), read.last())
        for (step in differing) {
            val upstream = upstreamSteps[step]!!
            val reader = readerSteps[step]!!
            assertTrue("upstream marks an element still arriving at step $step", "\"partial\":true" in upstream)
            assertFalse("the reader's program is whole at step $step", "\"partial\":true" in reader)
            assertEquals("and nothing else differs at step $step", upstream.replace("\"partial\":true", "\"partial\":false"), reader)
        }
    }

    @Test
    fun aResponseIsBlockedWhenUpstreamsWas() = runBlocking {
        // Upstream's renderer walked through bundles streaming, settled,
        // incomplete, invalid and retried, a bare program and a message
        // (reference/session-bundles.ts); one row per step.
        val corpus = load("session-blocked.json").obj()
        val rows = File(conformance, "golden/session-blocked.jsonl").readLines().filter { it.isNotBlank() }
        var row = 0
        var checked = 0
        var blocked = 0
        for (scenario in corpus["scenarios"].list()) {
            val steps = scenario.obj()["steps"].list()
            // The other scenarios need a tool provider (#81).
            if (scenario.obj()["name"].text() == "blocked-flag-walk") {
                val live = LiveProgram(Library(ComponentLibrary(corpus["schema"].toString()), null, emptyList()))
                try {
                    for ((i, step) in steps.withIndex()) {
                        val response = step.obj()["response"].text() ?: continue
                        live.show(response, streaming = step.obj()["streaming"] == JsonPrimitive(true))
                        val expected = Json.parseToJsonElement(rows[row + i]).obj()
                        val where = "step ${i + 1}: ${response.takeLast(40)}"
                        assertEquals(where, expected["blocked"], JsonPrimitive(live.isBlocked))
                        assertEquals(where, expected["tree"].obj()["root"], live.root?.toJson() ?: JsonNull)
                        assertEquals(where, expected["parserError"], live.parserError ?: JsonNull)
                        checked++
                        if (live.isBlocked) blocked++
                    }
                } finally {
                    live.dispose()
                }
            }
            row += steps.size
        }
        assertEquals("one recorded row per step", rows.size, row)
        assertEquals("every response of the walk", 13, checked)
        assertTrue("blocked and settled draws both", blocked in 1 until checked)
    }

    /** The marker at [path] in the core's JSON of [root] (`props` before each prop name), from the public model. */
    private fun markerAt(root: Element?, path: List<String>): BindingMarker? {
        var value: PropValue = PropValue.ElementValue(root ?: return null)
        var i = 0
        while (i < path.size) {
            value = when (value) {
                is PropValue.ElementValue -> {
                    if (path[i] != "props") return null
                    i++
                    value.element.prop(path[i])
                }
                is PropValue.ListValue -> value.items.getOrNull(path[i].toInt())
                is PropValue.Record -> value.fields.firstOrNull { it.name == path[i] }?.value
                else -> null
            } ?: return null
            i++
        }
        return (value as? PropValue.Binding)?.marker
    }
}
