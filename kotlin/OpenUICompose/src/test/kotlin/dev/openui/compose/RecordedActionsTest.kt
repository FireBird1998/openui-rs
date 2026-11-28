package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Forms and actions against upstream's record: the renderer interaction
 * goldens (conformance/golden/runtime/<case>.actions.json), written by the
 * reference harness (reference/runtime.ts and action-scenarios.ts) driving
 * upstream's renderer helpers, and replayed by the Rust corpus test
 * (crates/openui-runtime/tests/support/action_scenarios.rs) through the
 * core. Here every scenario is replayed through a live program's public
 * calls, as a person and an app would make them: a click runs a plan drawn
 * in the tree, a field write is `setField`, a mutation's outcome is
 * `resume`. After each step the events, whether it failed or waits, the
 * field written, the pristine names and the redrawn tree, errors and store
 * must be upstream's.
 *
 * A scenario is followed until a step a live program has no call for, and
 * the steps from there on are counted as left out, by reason: the harness
 * keeps a plan from the first draw and runs it after the tree changed
 * (`run` of a plan no longer drawn there: a live program runs only what is
 * drawn, and refuses the rest as stale), writes a plan into state through
 * a marker no tree holds (`retain`, then `runState`), passes an action no
 * tree holds (`legacy`), hydrates a selection default (`default`, the
 * drawing's), swaps the program under the store (`program`), supplies query
 * results (`references`, #81) or disposes the store and redraws it
 * (`dispose`: a disposed live program keeps what it showed).
 */
class RecordedActionsTest {
    /** The persisted values each scenario gives the show: the harness's `{...saved, ...stateValues}`. */
    private fun persisted(case: Case, scenario: String, saved: JsonObject): JsonObject =
        JsonObject((if (scenario == "persisted") saved else emptyMap()) + case.stateValues)

    /** The value at [path] in the core's JSON of [root] (`props` before each prop name). */
    private fun at(root: Element?, path: List<String>): PropValue? {
        var value: PropValue = PropValue.ElementValue(root ?: return null)
        var i = 0
        while (i < path.size) {
            value = when (val v = value) {
                is PropValue.ElementValue -> {
                    if (path[i] != "props") return null
                    i++
                    if (i == path.size) return null
                    v.element.prop(path[i])
                }
                is PropValue.ListValue -> path[i].toIntOrNull()?.let { v.items.getOrNull(it) }
                is PropValue.Record -> v.fields.firstOrNull { it.name == path[i] }?.value
                else -> null
            } ?: return null
            i++
        }
        return value
    }

    /** Every binding marker in [root], depth first. */
    private fun markers(root: Element?): List<BindingMarker> {
        val found = mutableListOf<BindingMarker>()
        val pending = ArrayList<PropValue>()
        root?.let { pending.add(PropValue.ElementValue(it)) }
        while (pending.isNotEmpty()) {
            when (val v = pending.removeAt(pending.size - 1)) {
                is PropValue.ElementValue -> v.element.props.forEach { pending.add(it.value) }
                is PropValue.ListValue -> pending.addAll(v.items)
                is PropValue.Record -> v.fields.forEach { pending.add(it.value) }
                is PropValue.Binding -> found += v.marker
                else -> {}
            }
        }
        return found
    }

    /** The targets a plan's steps write, which the harness adds to the names it asks about. */
    private fun targets(plan: PropValue.ActionPlan): List<String> = plan.steps.flatMap { step ->
        listOfNotNull(step["target"].text()) + step["targets"].list().mapNotNull { it.text() }
    }

    private fun expand(observation: JsonObject, values: List<JsonElement>): Map<String, JsonElement> =
        observation.mapValues { (_, v) ->
            val ref = (v as? JsonObject)?.get("\$value") as? JsonPrimitive
            if (ref != null && v.size == 1) values[ref.content.toInt()] else v
        }

    @Test
    fun formsAndActionsDoWhatUpstreamsRendererDid() = runBlocking {
        val mismatches = mutableListOf<String>()
        val leftOutSteps = sortedMapOf<String, Int>()
        val leftOutCases = sortedMapOf<String, Int>()
        var cases = 0
        var pinned = 0
        var scenarios = 0
        var steps = 0
        val kinds = sortedMapOf<String, Int>()
        for (case in cases()) {
            // The shared leftOut runs library functions now (#269); this replay
            // does not observe their call counts yet, so it still leaves them out.
            val reasonLeftOut = if ("functions" in case.schema) "library functions (a later ticket)" else leftOut(case)
            val file = File(conformance, "golden/runtime/${case.name}.actions.json")
            if (!file.isFile) continue
            if (reasonLeftOut != null) {
                leftOutCases.merge(reasonLeftOut, 1, Int::plus)
                continue
            }
            val golden = load("golden/runtime/${case.name}.actions.json").obj()
            // The corpus pins the action-target cases as divergences from
            // upstream (a set or reset whose target isn't a string); the Rust
            // replay holds them to the core's pinned observation, and so does this.
            val pin = if (case.name.startsWith("runtime/action-target-")) {
                load("divergences/${case.name.replace("runtime/", "runtime-")}-runs.json").obj().also {
                    assertEquals("non-string-action-target", it["reason"].text())
                    pinned++
                }
            } else {
                null
            }
            val values = golden["values"].list()
            val saved = golden(case, "oneshot")!!["saved"].obj()
            var checkedHere = false
            for (scenario in listOf("defaults", "persisted")) {
                val expected = golden[scenario] as? JsonObject ?: continue
                val events = mutableListOf<HostEvent>()
                val live = case.live()
                live.onHostEvent = { events += it }
                try {
                    live.show(case.program, persisted = persisted(case, scenario, saved))
                    val initial = live.root
                    val handles = expected["handles"].list().map { it.obj() }
                    val plans = handles.map { h -> if (h["source"].text() == "tree") at(initial, h["path"].list().map { it.text()!! }) else null }
                    val known = sortedSetOf<String>().apply { addAll(live.state.keys) }
                    val waiting = mutableMapOf<String, HostEvent?>()
                    val stepList = expected["steps"].list()
                    scenarios++
                    var stopped: String? = null
                    for ((index, step) in stepList.withIndex()) {
                        val op = step.obj()["op"].obj()
                        val kind = op["kind"].text()!!
                        val form = op["formName"].text()
                        events.clear()
                        var failed = false
                        var suspended: Boolean? = null
                        var saveRequested = false
                        var fieldValue: JsonElement? = null
                        stopped = when (kind) {
                            "run", "none" -> {
                                var element: Element? = null
                                var prop = "\u0000none"
                                var reason: String? = null
                                if (kind == "run") {
                                    val h = op["handle"]!!.jsonPrimitive.content.toInt()
                                    val path = handles[h]["path"].list().map { it.text()!! }
                                    // What the harness kept from the first draw: a plan, or
                                    // whatever else the handle's place held (a record, which
                                    // the core refuses to run, as upstream's step fails).
                                    val first = plans[h]
                                    val now = at(live.root, path)
                                    reason = when {
                                        handles[h]["source"].text() != "tree" -> "a plan kept in state, not drawn"
                                        path.size < 2 || path[path.size - 2] != "props" -> "a plan inside a value, not an element's prop"
                                        first == null || now == null || !sameValue(first, now) -> "a plan from the first draw no longer drawn there"
                                        else -> null
                                    }
                                    if (reason == null) {
                                        element = (at(live.root, path.dropLast(2)) as? PropValue.ElementValue)?.element
                                        prop = path.last()
                                        (first as? PropValue.ActionPlan)?.let { known.addAll(targets(it)) }
                                    }
                                } else {
                                    element = live.root
                                    if (element == null) reason = "no root to click"
                                }
                                if (reason == null) {
                                    try {
                                        val result = live.run(prop, element!!, op["message"].text().orEmpty(), form)
                                        failed = result.failure != null
                                        suspended = result.awaitsResume
                                        val slot = op["slot"].text() ?: "current"
                                        if (result.awaitsResume) waiting[slot] = result.events.last()
                                    } catch (error: OpenUIException) {
                                        failed = true
                                        suspended = false
                                    }
                                }
                                reason
                            }
                            "resume" -> {
                                val slot = op["slot"].text() ?: "current"
                                val into = op["into"].text() ?: slot
                                val event = waiting[slot]
                                if (event == null) {
                                    failed = true
                                    suspended = false
                                } else {
                                    try {
                                        val result = live.resume(event, op["success"] == JsonPrimitive(true))
                                        failed = result.failure != null
                                        suspended = result.awaitsResume
                                        if (result.awaitsResume) waiting[into] = result.events.last()
                                    } catch (error: OpenUIException) {
                                        failed = true
                                        suspended = false
                                    }
                                }
                                null
                            }
                            "field" -> {
                                val name = op["name"].text()!!
                                try {
                                    saveRequested = live.setField(form, name, op["value"], op["componentType"].text(), op["save"] != JsonPrimitive(false)).saveRequested
                                } catch (error: OpenUIException) {
                                    failed = true
                                }
                                fieldValue = live.field(form, name)
                                null
                            }
                            "set" -> {
                                try {
                                    live.set(op["name"].text()!!, op["value"])
                                } catch (error: OpenUIException) {
                                    failed = true
                                }
                                null
                            }
                            "binding" -> {
                                val marker = markers(live.root).firstOrNull { it.json == op["marker"] }
                                if (marker == null) {
                                    "a marker the tree doesn't hold"
                                } else {
                                    try {
                                        live.write(marker, op["value"]!!)
                                    } catch (error: OpenUIException) {
                                        failed = true
                                    }
                                    null
                                }
                            }
                            "redraw" -> null
                            "retain", "runState" -> "a plan written into state through a marker no tree holds"
                            "legacy" -> "an action no tree holds"
                            "default" -> "a selection default the drawing hydrates"
                            "program" -> "the program swapped under the store"
                            "references" -> "supplied query results (#81)"
                            "dispose" -> "a disposed store redrawn"
                            else -> "an interaction this test doesn't know: $kind"
                        }
                        if (stopped != null) {
                            leftOutSteps.merge(stopped, stepList.size - index, Int::plus)
                            break
                        }
                        steps++
                        kinds.merge(kind, 1, Int::plus)
                        checkedHere = true
                        known.addAll(live.state.keys)
                        val actual = linkedMapOf<String, JsonElement>(
                            "events" to JsonArray(events.map { it.json }),
                            "failed" to JsonPrimitive(failed),
                        )
                        suspended?.let { actual["suspended"] = JsonPrimitive(it) }
                        if (saveRequested) actual["saveRequested"] = JsonPrimitive(true)
                        fieldValue?.let { actual["fieldValue"] = it }
                        actual["pristine"] = JsonArray(known.filter { live.isPristine(it) }.map(::JsonPrimitive))
                        actual["root"] = live.observation()["root"]!!
                        actual["errors"] = live.observation()["errors"]!!
                        actual["snapshot"] = live.state
                        val wanted = if (pin != null) {
                            val rust = pin["rust"].obj()
                            val pinnedStep = rust[scenario].obj()["steps"].list()[index].obj()
                            assertEquals("the pin's step is the record's", stringify(op), stringify(pinnedStep["op"]!!))
                            expand(pinnedStep["observation"].obj(), rust["values"].list())
                        } else {
                            expand(step.obj()["observation"].obj(), values)
                        }
                        val differing = (wanted.keys + actual.keys).filter { key ->
                            val a = actual[key]?.let(::stringify)
                            val w = wanted[key]?.let(::stringify)
                            a != w
                        }
                        if (differing.isNotEmpty()) {
                            mismatches += "${case.name}/$scenario step ${index + 1} ($kind): " + differing.joinToString("; ") { key ->
                                "$key upstream ${wanted[key]?.let(::stringify)?.take(300)}, kotlin ${actual[key]?.let(::stringify)?.take(300)}"
                            }
                        }
                    }
                } catch (error: OpenUIException) {
                    mismatches += "${case.name}/$scenario: ${error.kind} ${error.message}"
                } finally {
                    live.dispose()
                }
            }
            if (checkedHere) cases++
        }
        println("recorded actions: $pinned pinned divergences held to the core's pinned observation")
        println("recorded actions: $steps steps of $scenarios scenarios in $cases cases checked against upstream; by kind $kinds")
        println("recorded actions: steps left out by reason $leftOutSteps")
        println("recorded actions: cases left out by reason $leftOutCases")
        // Pinned, so a change in what is replayed is seen: 134 of the 202
        // recorded cases (64 need library functions or supplied query results,
        // 4 have no step a live program can make), 2,924 of their steps, and
        // the steps left out by reason.
        assertEquals("cases replayed", 134, cases)
        assertEquals("steps checked", 2924, steps)
        assertEquals("cases left out", mapOf("library functions (a later ticket)" to 58, "supplied query results (#81)" to 6), leftOutCases.toMap())
        assertEquals("steps left out", mapOf(
            "a disposed store redrawn" to 6,
            "a plan inside a value, not an element's prop" to 316,
            "a plan kept in state, not drawn" to 30,
            "a plan written into state through a marker no tree holds" to 1530,
        ), leftOutSteps.toMap())
        for (kind in listOf("run", "field", "resume", "redraw")) {
            assertTrue("$kind steps were checked: $kinds", (kinds[kind] ?: 0) > 0)
        }
        if (mismatches.isNotEmpty()) {
            fail("${mismatches.size} steps differ from upstream's record\n" + mismatches.take(30).joinToString("\n"))
        }
    }

    private fun cases(): List<Case> = dev.openui.compose.cases

    /**
     * The blocked flag walk of conformance/session-blocked.json, its clicks
     * included: upstream's renderer walked a response bundle streaming,
     * settled, incomplete and retried, a bare program and a message, and
     * clicked after each. A click on a settled drawing sends what upstream's
     * sent. A click while the drawing is blocked runs nothing: the core
     * ignores it for a blocked bundle, as upstream does, and a live program
     * refuses it (Blocked or Streaming), as OpenUINative's does, since
     * upstream's controls are disabled then. The one recorded click that
     * differs is the harness's on a bare program still streaming: it called
     * the action handler directly, past the control upstream draws disabled.
     */
    @Test
    fun aClickWhileBlockedRunsNothingAndASettledOneSendsWhatUpstreamsSent() = runBlocking {
        val corpus = load("session-blocked.json").obj()
        val scenario = corpus["scenarios"].list().first { it.obj()["name"].text() == "blocked-flag-walk" }.obj()
        val rows = File(conformance, "golden/session-blocked.jsonl").readLines().filter { it.isNotBlank() }
        val events = mutableListOf<HostEvent>()
        val live = LiveProgram(Library(dev.openui.compose.ffi.ComponentLibrary(corpus["schema"].toString()), null, emptyList()), onHostEvent = { events += it })
        var clicks = 0
        var sent = 0
        val differing = mutableListOf<Int>()
        try {
            for ((i, step) in scenario["steps"].list().withIndex()) {
                val row = kotlinx.serialization.json.Json.parseToJsonElement(rows[i]).obj()
                step.obj()["response"].text()?.let { live.show(it, streaming = step.obj()["streaming"] == JsonPrimitive(true)) }
                if (step.obj()["click"] == null) continue
                clicks++
                events.clear()
                val blocked = live.isBlocked
                val refused = try {
                    live.run("action", live.root!!, message = "")
                    null
                } catch (error: OpenUIException) {
                    error.kind
                }
                val recorded = row["events"].list()
                if (blocked) {
                    assertTrue("step ${i + 1}: refused while blocked, not $refused", refused == OpenUIException.Kind.Blocked || refused == OpenUIException.Kind.Streaming)
                    assertTrue(events.isEmpty())
                    if (recorded.isNotEmpty()) differing += i + 1
                } else {
                    assertEquals("step ${i + 1}", null, refused)
                    assertEquals("step ${i + 1}", stringify(JsonArray(recorded)), stringify(JsonArray(events.map { it.json })))
                    if (recorded.isNotEmpty()) sent++
                }
            }
        } finally {
            live.dispose()
        }
        assertEquals("every click of the walk", 10, clicks)
        assertTrue("settled clicks sent upstream's events: $sent", sent >= 4)
        assertEquals("only the bare program's streaming click differs", listOf(13), differing)
    }
}
