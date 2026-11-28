package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The message format against upstream's record: conformance/messages.json
 * with its goldens, written by lang-core's own `parseMessage` and
 * `buildMessage`, and conformance/golden/action-messages.json, written by
 * react-ui's chat helper. Every case, every streaming cut.
 */
class MessageTest {
    /** A parsed message as lang-core's reader returns it, written as the recording is. */
    private fun ParsedMessage.asRecorded(): String = jsJson(
        JsonObject(
            linkedMapOf(
                "content" to JsonPrimitive(content),
                "context" to context,
                "attributes" to JsonObject(attributes.associate { (key, value) -> key to JsonPrimitive(value) }),
                "end" to JsonPrimitive(end),
            ),
        ),
    )

    private var cutsRead = 0

    private suspend fun checkReads(raw: String, expected: JsonObject, name: String) {
        val complete = expected.getValue("complete").jsonPrimitive.content
        recordedJson(complete, "$name complete")
        assertEquals("$name complete", complete, parseMessage(raw).asRecorded())

        // Upstream cuts at every UTF-16 unit; so does a Kotlin substring,
        // a cut through a surrogate pair included.
        val cuts = expected.getValue("cuts").jsonArray
        assertEquals("$name: one recorded read per cut", raw.length + 1, cuts.size)
        for (cut in 0..raw.length) {
            val recorded = cuts[cut].jsonPrimitive.content
            recordedJson(recorded, "$name at cut $cut")
            assertEquals("$name at UTF-16 cut $cut", recorded, parseMessage(raw.substring(0, cut), streaming = true).asRecorded())
            cutsRead += 1
        }
    }

    @Test
    fun everyRecordedMessageReadsAndWritesAsUpstreamDoes() = runBlocking<Unit> {
        val cases = RecordedMessages.json("messages.json").jsonArray
        val golden = RecordedMessages.json("golden/messages.json").jsonObject
        assertEquals("every case has a golden", cases.size, golden.size)
        var read = 0
        var built = 0
        var refused = 0
        for (case in cases) {
            val name = case.jsonObject.getValue("name").jsonPrimitive.content
            val expected = golden.getValue(name).jsonObject
            val raw = case.jsonObject["raw"]
            if (raw != null) {
                checkReads(raw.jsonPrimitive.content, expected, name)
                read += 1
                continue
            }
            val parts = case.jsonObject.getValue("build").jsonObject
            val write = suspend {
                buildMessage(
                    content = parts.getValue("content").jsonPrimitive.content,
                    context = parts["context"],
                    attributes = parts["attributes"]?.jsonObject.orEmpty().map { (key, value) -> key to value.jsonPrimitive.content },
                    end = parts["end"] == JsonPrimitive(true),
                )
            }
            if (expected["threw"] != null) {
                // Upstream's URIError: the core's InvalidAttribute.
                try {
                    write()
                    fail("$name: upstream threw ${expected["threw"]}")
                } catch (error: OpenUIException) {
                    assertEquals(name, OpenUIException.Kind.InvalidAttribute, error.kind)
                }
                refused += 1
                continue
            }
            val text = write()
            assertEquals("$name written", expected.getValue("text").jsonPrimitive.content, text)
            checkReads(text, expected.getValue("read").jsonObject, name)
            built += 1
        }
        // All 44 cases ran: 33 read, 9 written and read back, 2 refused,
        // and every one of the 2,963 recorded streaming cuts was read.
        assertEquals(44, cases.size)
        assertEquals(33, read)
        assertEquals(9, built)
        assertEquals(2, refused)
        assertEquals(2963, cutsRead)
    }

    @Test
    fun everyRecordedActionMessageIsWrittenAsUpstreamDoes() = runBlocking<Unit> {
        val cases = RecordedMessages.json("golden/action-messages.json").jsonObject
        assertEquals(setOf("label", "form", "context", "markers", "emptyLabel", "emptyForm", "formAndContext"), cases.keys)
        for ((name, case) in cases) {
            val event = case.jsonObject
            val message = buildActionUserMessage(
                label = event.getValue("humanFriendlyMessage").jsonPrimitive.content,
                formState = event["formState"],
                context = event["params"]?.jsonObject?.get("context"),
            )
            assertEquals(name, event.getValue("message").jsonPrimitive.content, message)
        }
    }

    @Test
    fun aFalsyFormStateIsLeftOutAsUpstreamsPresenceCheckDoes() = runBlocking<Unit> {
        // react-ui's helper (reference/action-messages.ts) adds the form state
        // when `event.formState || actionContext !== undefined`: JavaScript
        // truthiness, which no recorded case reaches with a falsy value.
        for (falsy in listOf(JsonNull, JsonPrimitive(false), JsonPrimitive(""), JsonPrimitive(0), JsonPrimitive(-0.0))) {
            assertEquals(
                "$falsy",
                "]]>openui:content\nGo\n]]>openui:context\n[\"User clicked: Go\"]",
                buildActionUserMessage("Go", formState = falsy),
            )
        }
        for (truthy in listOf(JsonPrimitive(true), JsonPrimitive("0"), JsonPrimitive(1), JsonArray(emptyList()))) {
            assertEquals(
                "$truthy",
                "]]>openui:content\nGo\n]]>openui:context\n[\"User clicked: Go\",${jsJson(truthy)}]",
                buildActionUserMessage("Go", formState = truthy),
            )
        }
        // With a context, `formState ?? {}`: a falsy form state other than null is kept.
        assertEquals(
            "]]>openui:content\nGo\n]]>openui:context\n[\"User clicked: Go\",false,1]",
            buildActionUserMessage("Go", formState = JsonPrimitive(false), context = JsonPrimitive(1)),
        )
        // `formState ?? {}`: a JSON null form state with a context is written as an empty object.
        assertEquals(
            "]]>openui:content\nGo\n]]>openui:context\n[\"User clicked: Go\",{},1]",
            buildActionUserMessage("Go", formState = JsonNull, context = JsonPrimitive(1)),
        )
        // NaN is falsy in JavaScript: with no context it is left out, as false is.
        assertEquals(
            "]]>openui:content\nGo\n]]>openui:context\n[\"User clicked: Go\"]",
            buildActionUserMessage("Go", formState = JsonPrimitive(Double.NaN)),
        )
    }

    @Test
    fun aFalsyFormStateWithAContextIsKept() = runBlocking<Unit> {
        // `formState ?? {}`: with a context every falsy form state but null
        // is kept, written as the core writes it (a zero as 0, NaN as null),
        // and null becomes {}; without one each is left out.
        val start = "]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\""
        val kept = listOf(
            JsonPrimitive(0) to "0",
            JsonUnquotedLiteral("-0") to "0",
            JsonUnquotedLiteral("0.0") to "0",
            JsonUnquotedLiteral("0e0") to "0",
            JsonPrimitive("") to "\"\"",
            JsonPrimitive(Double.NaN) to "null",
            JsonPrimitive(false) to "false",
            JsonNull to "{}",
        )
        for ((formState, written) in kept) {
            assertEquals("$formState", "$start,$written,1]", buildActionUserMessage("L", formState = formState, context = JsonPrimitive(1)))
            assertEquals("$formState", "$start]", buildActionUserMessage("L", formState = formState))
        }
    }

    // Non-finite numbers, as upstream writes them. lang-core's buildMessage
    // (reference/lang-core/src/message.ts, lines 129-130) writes a context
    // that isn't null or undefined with JSON.stringify, which writes NaN and
    // the infinities as null, a bare one as the text `null`. react-ui's
    // helper (reference/action-messages.ts) decides the form state's
    // presence by truthiness first (NaN falsy, an infinity truthy), keeps a
    // form state other than null or undefined when there is a context
    // (`formState ?? {}`), and hands the array to buildMessage.

    private val nan = JsonPrimitive(Double.NaN)
    private val infinity = JsonPrimitive(Double.POSITIVE_INFINITY)
    private val minusInfinity = JsonPrimitive(Double.NEGATIVE_INFINITY)

    @Test
    fun aNonFiniteMessageContextIsWrittenAsJsonStringifyWritesIt() = runBlocking<Unit> {
        for (bare in listOf(nan, infinity, minusInfinity)) {
            assertEquals("$bare", "]]>openui:content\nb\n]]>openui:context\nnull", buildMessage("b", context = bare))
        }
        assertEquals("]]>openui:content\nb\n]]>openui:context\n[null]", buildMessage("b", context = JsonArray(listOf(nan))))
        assertEquals(
            "]]>openui:content\nb\n]]>openui:context\n{\"x\":null,\"y\":[1,null]}",
            buildMessage("b", context = JsonObject(mapOf("x" to infinity, "y" to JsonArray(listOf(JsonPrimitive(1), minusInfinity))))),
        )
    }

    @Test
    fun aForgedNonFiniteContextBecomesNullByTheBoundaryRule() = runBlocking<Unit> {
        // kotlinx keeps only a value's text, so an unquoted literal reading
        // NaN, Infinity or -Infinity can't be told from a real one: it is
        // written null, as JSON.stringify writes the number (JsonText.kt).
        for (text in listOf("NaN", "Infinity", "-Infinity")) {
            val forged = JsonUnquotedLiteral(text)
            assertEquals(text, "]]>openui:content\nb\n]]>openui:context\nnull", buildMessage("b", context = forged))
            assertEquals(text, "]]>openui:content\nb\n]]>openui:context\n[null]", buildMessage("b", context = JsonArray(listOf(forged))))
            assertEquals(text, "]]>openui:content\nb\n]]>openui:context\n{\"x\":null}", buildMessage("b", context = JsonObject(mapOf("x" to forged))))
            assertEquals(text, "]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\",{},null]", buildActionUserMessage("L", context = forged))
        }
    }

    @Test
    fun aNonFiniteActionFormStateOrContextIsWrittenAsUpstreamWritesIt() = runBlocking<Unit> {
        val start = "]]>openui:content\nL\n]]>openui:context\n[\"User clicked: L\""
        // Form state, no context: NaN is falsy and left out; an infinity is truthy and written null.
        assertEquals("$start]", buildActionUserMessage("L", formState = nan))
        assertEquals("$start,null]", buildActionUserMessage("L", formState = infinity))
        assertEquals("$start,null]", buildActionUserMessage("L", formState = minusInfinity))
        assertEquals("$start,[null]]", buildActionUserMessage("L", formState = JsonArray(listOf(nan))))
        // With a context, `formState ?? {}` keeps NaN, written null.
        assertEquals("$start,null,1]", buildActionUserMessage("L", formState = nan, context = JsonPrimitive(1)))
        assertEquals("$start,{\"f\":null},1]", buildActionUserMessage("L", formState = JsonObject(mapOf("f" to nan)), context = JsonPrimitive(1)))
        // The context, bare and nested.
        assertEquals("$start,{},null]", buildActionUserMessage("L", context = nan))
        assertEquals("$start,{},null]", buildActionUserMessage("L", context = infinity))
        assertEquals("$start,{},[null,{\"x\":null}]]", buildActionUserMessage("L", context = JsonArray(listOf(infinity, JsonObject(mapOf("x" to nan))))))
    }

    @Test
    fun attributesAreWrittenInJavaScriptObjectOrder() = runBlocking<Unit> {
        // Recorded: conformance/messages.json "attribute-encoding" gives its
        // attributes as z, 2, 1, 01, 4294967295, 4294967294 and upstream writes
        // 1, 2, 4294967294, z, 01, 4294967295 (checked in
        // everyRecordedMessageReadsAndWritesAsUpstreamDoes). The same rule, small:
        assertEquals("]]>openui:content?0=3&1=2&z=1\nb", buildMessage("b", attributes = listOf("z" to "1", "1" to "2", "0" to "3")))
        // A key given twice: upstream's attributes are a JavaScript object, and
        // setting a key again keeps its place and takes the new value.
        assertEquals("]]>openui:content?a=3&b=2\nb", buildMessage("b", attributes = listOf("a" to "1", "b" to "2", "a" to "3")))
    }

    // OpenUINative's MessageTests, case for case.

    @Test
    fun writesOrderedAttributesContextAndEnd() = runBlocking<Unit> {
        val raw = buildMessage("Save", context = JsonPrimitive("raw context"), attributes = listOf("z" to "a b", "a" to "+"), end = true)
        assertEquals("]]>openui:content?z=a+b&a=%2B\nSave\n]]>openui:context\nraw context\n]]>openui:end", raw)
    }

    @Test
    fun readsWinningSectionAndHoldsStreamingMarker() = runBlocking<Unit> {
        val raw = "discarded]]>openui:content?z=a+b&a=%2B\nSave\n]]>openui:context\n[0,false]\n]]>openui:end"
        val complete = parseMessage(raw)
        assertEquals("Save", complete.content)
        assertEquals(JsonArray(listOf(JsonPrimitive(0), JsonPrimitive(false))), complete.context)
        assertEquals(listOf("z" to "a b", "a" to "+"), complete.attributes)
        assertTrue(complete.end)
        val streaming = parseMessage(raw, streaming = true)
        assertFalse(streaming.end)
        assertEquals(complete.context, streaming.context)
    }

    @Test
    fun aMessageWithNoContextReadsItAsJsonNull() = runBlocking<Unit> {
        assertEquals(JsonNull, parseMessage("plain text").context)
        assertEquals("plain text", parseMessage("plain text").content)
    }

    @Test
    fun aJsonNullContextIsNotWritten() = runBlocking<Unit> {
        assertEquals("]]>openui:content\nbody", buildMessage("body", context = JsonNull))
        assertEquals("]]>openui:content\nbody", buildMessage("body"))
    }

    @Test
    fun messageRefusalsKeepTheirCoreKinds() = runBlocking<Unit> {
        // U+10F800 is the core's stand-in for a lone U+D800 (CONFORMANCE.md).
        assertKind(OpenUIException.Kind.InvalidAttribute) { buildMessage("", attributes = listOf("x" to "􏠀")) }
        val nested = "[".repeat(801) + "0" + "]".repeat(801)
        val deep = assertKind(OpenUIException.Kind.LimitExceeded) { parseMessage("]]>openui:context\n$nested") }
        assertEquals("message JSON exceeds the depth limit", deep.message)
        assertKind(OpenUIException.Kind.LimitExceeded) { buildActionUserMessage("a".repeat(1 shl 19)) }
        assertKind(OpenUIException.Kind.LimitExceeded) { parseMessage("x".repeat((1 shl 20) + 1), streaming = true) }
    }
}

internal suspend fun assertKind(kind: OpenUIException.Kind, call: suspend () -> Unit): OpenUIException {
    try {
        call()
    } catch (error: OpenUIException) {
        assertEquals(error.toString(), kind, error.kind)
        return error
    }
    fail("expected an OpenUIException of kind $kind")
    error("unreachable")
}

private fun JsonObject?.orEmpty(): Map<String, JsonElement> = this ?: emptyMap()
