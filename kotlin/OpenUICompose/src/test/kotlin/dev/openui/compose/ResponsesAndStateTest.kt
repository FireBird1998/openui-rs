package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The live program seam on the JVM: responses whole and streaming, state,
 * binding markers, atomic replacement, the blocked flag, the core's limits,
 * typed errors and disposal. What is checked is what the core produced:
 * text put together by its evaluator, values from its store.
 */
class ResponsesAndStateTest {
    /** A library from a JSON Schema, every prop taking any value: Box, Input and Text, one prop each. */
    private val schema = Library(ComponentLibrary(
        """{"${'$'}defs":{"Box":{"properties":{"value":{}}},"Input":{"properties":{"value":{}}},"Text":{"properties":{"value":{}}}}}""",
    ), null, emptyList())

    private fun live(bindings: List<BindingProp> = listOf(BindingProp("Input", "value"))) =
        LiveProgram(schema, bindings = bindings)

    private fun using(live: LiveProgram, body: suspend (LiveProgram) -> Unit) = try {
        runBlocking { body(live) }
    } finally {
        live.dispose()
    }

    private fun str(s: String) = JsonPrimitive(s)

    /** The children of the root Box, in order. */
    private fun LiveProgram.children(): List<PropValue> = (root?.prop("value") as? PropValue.ListValue)?.items.orEmpty()

    private fun LiveProgram.text(i: Int): String? =
        ((children()[i] as? PropValue.ElementValue)?.element?.prop("value") as? PropValue.Scalar)?.json?.content

    private fun LiveProgram.marker(i: Int): BindingMarker =
        ((children()[i] as PropValue.ElementValue).element.prop("value") as PropValue.Binding).marker

    private suspend fun refuses(kind: OpenUIException.Kind, call: suspend () -> Unit): OpenUIException {
        try {
            call()
        } catch (error: OpenUIException) {
            assertEquals(error.message, kind, error.kind)
            return error
        }
        fail("expected a refusal with $kind")
        throw AssertionError()
    }

    private val greeting = "\$name = \"Ada\"\nroot = Box([Input(\$name), Text(\"Hello, \" + \$name), Text(\$name + \"!\")])"

    @Test
    fun aStreamingResponseMarksWhatIsStillArrivingAndSettlesWhenWhole() = using(live()) { live ->
        val whole = "root = Box([Text(\"one\"), Text(\"two\")])"
        live.show(whole.substring(0, whole.indexOf("two") + 2), streaming = true)
        assertTrue("streaming", live.isStreaming)
        assertTrue("a streaming response is blocked (ADR 0016)", live.isBlocked)
        assertTrue("the root is still arriving", live.root!!.partial)
        assertEquals("one", live.text(0))
        val arriving = (live.children()[1] as PropValue.ElementValue).element
        assertTrue("the element still arriving is marked", arriving.partial)
        assertEquals("what has arrived of it", "tw", (arriving.prop("value") as PropValue.Scalar).json.content)

        live.show(whole, streaming = false)
        assertFalse(live.isStreaming)
        assertFalse(live.isBlocked)
        assertFalse(live.root!!.partial)
        assertEquals("two", live.text(1))
        assertTrue(live.children().all { !(it as PropValue.ElementValue).element.partial })
    }

    @Test
    fun aStateWriteUpdatesEverythingThatReadsTheVariable() = using(live()) { live ->
        live.show(greeting)
        assertEquals(str("Ada"), live.value("\$name"))
        assertEquals(listOf("Hello, Ada", "Ada!"), listOf(live.text(1), live.text(2)))
        val version = live.version
        val before = live.root!!

        live.set("\$name", str("Grace"))
        assertEquals(str("Grace"), live.value("\$name"))
        assertEquals(JsonObject(mapOf("\$name" to str("Grace"))), live.state)
        assertEquals("both readers show the new value", listOf("Hello, Grace", "Grace!"), listOf(live.text(1), live.text(2)))
        assertTrue("the store's version rose", live.version > version)
        assertFalse("an element from before the write is from an earlier evaluation", live.isCurrent(before))
        assertTrue(live.isCurrent(live.root!!))

        // A write that changes nothing evaluates nothing again.
        val current = live.root!!
        live.set("\$name", str("Grace"))
        assertSame(current, live.root)

        live.set("\$name", null)
        assertNull("null makes the variable undefined", live.value("\$name"))
        assertFalse("an undefined variable is left out of the snapshot", "\$name" in live.state)
    }

    @Test
    fun aBindingMarkerWritesThroughItsExpressionAndEveryReaderUpdates() = using(live()) { live ->
        live.show(greeting)
        val drawn = live.root!!
        val marker = live.marker(0)
        assertEquals("\$name", marker.target)

        live.write(marker, str("Grace"))
        assertEquals(str("Grace"), live.value("\$name"))
        assertEquals(listOf("Hello, Grace", "Grace!"), listOf(live.text(1), live.text(2)))

        // A second keystroke from the drawing before the redraw: the marker is
        // from an earlier evaluation but still at its place, so it writes.
        assertFalse("the marker is from an earlier evaluation", live.isCurrent(drawn))
        live.write(marker, str("Hopper"))
        assertEquals(listOf("Hello, Hopper", "Hopper!"), listOf(live.text(1), live.text(2)))

        // A new program makes every marker from before it stale.
        live.show(greeting)
        val error = refuses(OpenUIException.Kind.Stale) { live.write(marker, str("Lovelace")) }
        assertEquals("the program changed since this was drawn, so nothing was done", error.message)
        assertEquals("nothing was written", str("Hopper"), live.value("\$name"))
    }

    @Test
    fun aMarkerNoLongerAtItsPlaceIsStale() = using(live()) { live ->
        live.show("\$flag = true\n\$a = \"A\"\n\$b = \"B\"\nroot = Box([\$flag ? Input(\$a) : Input(\$b)])")
        val first = live.marker(0)
        assertEquals("\$a", first.target)
        live.set("\$flag", JsonPrimitive(false))
        assertEquals("another marker is at its place now", "\$b", live.marker(0).target)

        refuses(OpenUIException.Kind.Stale) { live.write(first, str("written")) }
        assertEquals(str("A"), live.value("\$a"))
        assertEquals(str("B"), live.value("\$b"))
    }

    @Test
    fun aWriteIsRefusedWhileTheResponseStreamsButStateWritesStillWork() = using(live()) { live ->
        live.show(greeting, streaming = true)
        assertTrue(live.isBlocked)
        val error = refuses(OpenUIException.Kind.Streaming) { live.write(live.marker(0), str("Grace")) }
        assertEquals("a response is streaming, so nothing was done", error.message)
        assertEquals(str("Ada"), live.value("\$name"))

        live.set("\$name", str("Grace"))
        assertEquals("Grace!", live.text(2))
    }

    @Test
    fun aBundleWithAnInvalidScriptsSectionIsBlockedWithItsError() = using(live()) { live ->
        live.show("]]>openui:content\n$greeting\n]]>openui:scripts {\"count\":1}\n[", streaming = false)
        assertFalse("not streaming", live.isStreaming)
        assertTrue("an invalid scripts section blocks the drawing (ADR 0016)", live.isBlocked)
        assertNotNull("the parser's diagnostic", live.parserError)
        val error = refuses(OpenUIException.Kind.Blocked) { live.write(live.marker(0), str("Grace")) }
        assertTrue(error.message!!.isNotEmpty())
    }

    @Test
    fun aRefusedReplacementLeavesTheProgramTheStoreAndTheDrawingAsTheyWere() = using(live()) { live ->
        live.show("root = Box(\"A\")")
        live.set("\$t", str("kept"))
        val root = live.root
        val version = live.version
        // A persisted value nested 801 deep: the session reads the persisted
        // values inside the replacement and refuses the whole of it (ADR 0012).
        var deep: JsonElement = JsonPrimitive(1)
        repeat(801) { deep = JsonArray(listOf(deep)) }

        val error = refuses(OpenUIException.Kind.InvalidJson) {
            live.show("root = Box(\$t)", persisted = JsonObject(mapOf("\$u" to deep)))
        }
        assertTrue(error.message!!, error.message!!.contains("800 levels"))
        assertSame("the drawing is as it was", root, live.root)
        assertEquals(version, live.version)
        assertTrue(live.isCurrent(root!!))

        // The session kept the old program: evaluating it again shows "A",
        // not the refused program's tree, which would show "kept".
        live.set("\$u", JsonPrimitive(1))
        assertEquals(str("A"), live.root!!.prop("value").let { (it as PropValue.Scalar).json })
    }

    @Test
    fun aResponsePastTheReadersLimitIsRefusedAndNothingChanges() = using(live()) { live ->
        live.show("root = Box(\"kept\")")
        val root = live.root
        val response = "root = Box(\"" + "a".repeat(1 shl 20) + "\")"
        assertTrue("past the core's 1 MiB program limit", response.length > (1 shl 20))
        refuses(OpenUIException.Kind.LimitExceeded) { live.show(response, streaming = true) }
        refuses(OpenUIException.Kind.LimitExceeded) { live.show(response, streaming = false) }
        assertSame(root, live.root)
        assertFalse(live.isStreaming)
    }

    @Test
    fun anEvaluationCutAtTheResultLimitIsReportedOnEveryPath() = using(live()) { live ->
        // Ten references to one value: a program of a few bytes whose
        // evaluated tree is ten times the value. Nothing is cut while parsing.
        val program = "root = Box([" + List(10) { "\$t" }.joinToString(",") + "])"
        val big = str("t".repeat(1 shl 20))
        live.show(program)
        assertFalse(live.sizeLimited)

        live.set("\$t", big)
        assertTrue("a state write's evaluation is cut at 8 MiB and says so", live.sizeLimited)
        assertFalse(live.depthLimited)
        live.set("\$t", str("small"))
        assertFalse("the next evaluation that fits clears it", live.sizeLimited)

        live.show(program, persisted = JsonObject(mapOf("\$t" to big)))
        assertTrue("a show with persisted values", live.sizeLimited)
        live.set("\$t", str("small"))
        live.show(program, streaming = true)
        assertFalse(live.sizeLimited)
        live.set("\$t", big)
        assertTrue("while streaming", live.sizeLimited)
        live.show(program, streaming = false)
        assertTrue("a settled response", live.sizeLimited)
    }

    @Test
    fun aStateValueTheStoreRefusesIsReportedWithTheCoresKind() = using(live()) { live ->
        live.show("root = Box(\$t)\n\$t = \"small\"")
        live.set("\$a", str("a".repeat(5 shl 20)))
        // The store holds at most 8 MiB of state in all.
        val write = refuses(OpenUIException.Kind.RefusedWrite) { live.set("\$b", str("b".repeat(5 shl 20))) }
        assertTrue(write.message!!, write.message!!.contains("8388608"))
        assertFalse("nothing was written", "\$b" in live.state)

        live.show("root = Box(\$t)\n\$t = \"small\"", persisted = JsonObject(mapOf("\$b" to str("b".repeat(5 shl 20)))))
        val refusal = live.stateRefusals.single()
        assertEquals("\$b", refusal.name)
        assertEquals(OpenUIException.Kind.RefusedWrite, refusal.error.kind)
        assertFalse("\$b" in live.state)
        assertEquals("the rest of the show went ahead", str("small"), (live.root!!.prop("value") as PropValue.Scalar).json)

        // Past the host input limit (8 MiB of JSON), the call is refused whole.
        refuses(OpenUIException.Kind.LimitExceeded) { live.set("\$c", str("c".repeat(9 shl 20))) }
    }

    @Test
    fun parseAndValidationErrorsAreReported() = using(LiveProgram(createLibrary(listOf(
        defineComponent("TextContent", "A paragraph.", listOf(PropDefinition("text", PropType.string))),
    )))) { live ->
        live.show("root = Nope(\"x\")")
        assertNull(live.root)
        assertEquals("unknown-component", live.validationErrors.single().code)
        assertEquals("Nope", live.validationErrors.single().component)

        live.show("root = TextContent(5)")
        assertEquals("type-mismatch", live.validationErrors.single().code)
        assertEquals("/text", live.validationErrors.single().path)

        live.show("root = TextContent(\"fine\")")
        assertTrue(live.validationErrors.isEmpty())

        // A root that evaluates to no component: the evaluator says so.
        live.show("root = \$choose ? TextContent(\"yes\") : 42\n\$choose = false")
        assertNull(live.root)
        assertEquals("no-root", live.errors.single().code)
        live.set("\$choose", JsonPrimitive(true))
        assertEquals("TextContent", live.root?.typeName)
        assertTrue(live.errors.isEmpty())
    }

    @Test
    fun aLoneSurrogateNeverEscapesAsAnEncodingError() = using(live()) { live ->
        // In program text it becomes U+FFFD, as the WebAssembly package's
        // conversion makes it.
        live.show("root = Box(\"a\uD800b\")")
        assertEquals(str("a�b"), (live.root!!.prop("value") as PropValue.Scalar).json)

        // A streaming chunk that ends between the two halves of a pair shows
        // the text before it, and the next chunk the whole character.
        live.show("root = Box(\"x\uD83D", streaming = true)
        assertEquals(str("x"), (live.root!!.prop("value") as PropValue.Scalar).json)
        live.show("root = Box(\"x😀\")", streaming = false)
        assertEquals(str("x😀"), (live.root!!.prop("value") as PropValue.Scalar).json)

        // In a value it crosses as a JSON escape and comes back as the lone
        // unit it is; a non-finite number is null, as JSON.stringify writes it.
        live.set("\$s", JsonArray(listOf(str("lone \uDC00"), JsonPrimitive(Double.NaN), JsonPrimitive(Double.POSITIVE_INFINITY))))
        assertEquals(JsonArray(listOf(str("lone \uDC00"), JsonNull, JsonNull)), live.value("\$s"))
    }

    @Test
    fun aVariableNameWithALoneSurrogateIsRefusedAndNothingChanges() = using(live()) { live ->
        live.show(greeting)
        live.set("\$t", str("kept"))
        val root = live.root
        val version = live.version
        val state = live.state
        val bad = listOf("\uD800" to "a lone high", "\uDC00" to "a lone low", "\uDC00\uD800" to "a reversed pair")
        for ((units, what) in bad) {
            for ((name, where) in listOf(
                "$units\$name" to "at the start",
                "\$na${units}me" to "in the middle",
                "\$name$units" to "at the end",
            )) {
                val error = refuses(OpenUIException.Kind.RefusedWrite) { live.set(name, str("changed")) }
                assertTrue("$what $where: ${error.message}", error.message!!.contains("lone surrogate"))
                assertEquals("$what $where: the version", version, live.version)
                assertEquals("$what $where: the store", state, live.state)
                assertSame("$what $where: the drawing", root, live.root)
                // Not stood in for by U+FFFD either.
                assertNull("$what $where", live.value(String(CharArray(name.length) { if (name[it].isSurrogate()) '�' else name[it] })))
            }
        }

        // A name with a valid pair is a name like any other.
        live.set("\$n😀", str("pair"))
        assertEquals(str("pair"), live.value("\$n😀"))
        assertTrue(live.version > version)

        // A persisted key may hold one; it is in the store and read by value,
        // but set can't address it.
        live.show(greeting, persisted = JsonObject(mapOf("\$p\uD800" to str("persisted"))))
        assertEquals(str("persisted"), live.value("\$p\uD800"))
        val shown = live.version
        refuses(OpenUIException.Kind.RefusedWrite) { live.set("\$p\uD800", str("changed")) }
        assertEquals(str("persisted"), live.value("\$p\uD800"))
        assertEquals(shown, live.version)
    }

    @Test
    fun aDisposedProgramRefusesEveryCallAndKeepsItsDrawing() {
        val live = live()
        runBlocking { live.show(greeting) }
        val marker = live.marker(0)
        val root = live.root
        live.dispose()
        live.dispose()
        runBlocking {
            val error = refuses(OpenUIException.Kind.Disposed) { live.show(greeting) }
            assertEquals("session disposed", error.message)
            refuses(OpenUIException.Kind.Disposed) { live.show(greeting, streaming = true) }
            refuses(OpenUIException.Kind.Disposed) { live.set("\$name", str("x")) }
            refuses(OpenUIException.Kind.Disposed) { live.write(marker, str("x")) }
        }
        assertSame("what was shown stays", root, live.root)
        assertEquals(str("Ada"), live.value("\$name"))
    }
}
