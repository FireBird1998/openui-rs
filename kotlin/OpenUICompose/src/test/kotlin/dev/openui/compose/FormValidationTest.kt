package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A form's fields checked by the program's rules, with upstream's messages
 * (lang-core 1.1.0, utils/validation.ts), seen where they show through the
 * live program: a primary button whose fields break their rules runs
 * nothing, sends nothing and says why. The cases are OpenUINative's
 * (FormValidationTests.swift), each a rule kept or broken, with upstream's
 * message added where upstream gives one.
 */
class FormValidationTest {
    private fun using(program: String, events: MutableList<HostEvent> = mutableListOf(), body: suspend (LiveProgram) -> Unit) {
        val live = liveProgram(events)
        try {
            runBlocking {
                live.show(program)
                body(live)
            }
        } finally {
            live.dispose()
        }
    }

    private val signup = """
        ${'$'}sent = false
        ${'$'}email = ""
        m = Mutation("t")
        root = Form("signup", [FormControl("Email", Input("email", ${'$'}email, {required: true, email: true})), FormControl("Name", Input("name", null, {minLength: 2}))], Buttons([Button("Send", Action([@Set(${'$'}sent, true), @ToAssistant("Sent")])), Button("Save", @Set(${'$'}sent, true), "secondary"), Button("Mark", @Set(${'$'}sent, true)), Button("Run", @Run(m))]))
    """.trimIndent()

    @Test
    fun aPrimaryButtonRunsNothingWhileAFieldBreaksItsRules() {
        val events = mutableListOf<HostEvent>()
        using(signup, events) { live ->
            val send = live.click(live.at("/buttons/buttons/0"), form = "signup")
            assertEquals(mapOf("email" to "This field is required"), send.fieldErrors)
            assertTrue(events.isEmpty())
            assertEquals(JsonPrimitive(false), live.value("\$sent"))
            // A mutation sends something away too.
            assertEquals(mapOf("email" to "This field is required"), live.click(live.at("/buttons/buttons/3"), form = "signup").fieldErrors)
            assertTrue(events.isEmpty())

            live.set("\$email", str("ann"))
            assertEquals(mapOf("email" to "Please enter a valid email"), live.click(live.at("/buttons/buttons/0"), form = "signup").fieldErrors)
            live.set("\$email", str("ann@example.com"))
            val sent = live.click(live.at("/buttons/buttons/0"), form = "signup")
            assertTrue(sent.fieldErrors.isEmpty())
            assertEquals(listOf("Sent"), events.map { it.humanFriendlyMessage })
            assertEquals(JsonPrimitive(true), live.value("\$sent"))
        }
    }

    @Test
    fun anUnboundFieldIsCheckedByWhatWasEnteredInIt() {
        val events = mutableListOf<HostEvent>()
        using(signup, events) { live ->
            live.set("\$email", str("ann@example.com"))
            live.enter(str("A"), live.at("/fields/1/input"), form = "signup")
            assertEquals(mapOf("name" to "Must be at least 2 characters"), live.click(live.at("/buttons/buttons/0"), form = "signup").fieldErrors)
            assertTrue(events.isEmpty())
            live.enter(str("Ann"), live.at("/fields/1/input"), form = "signup")
            assertEquals(str("Ann"), live.field("signup", "name"))
            live.click(live.at("/buttons/buttons/0"), form = "signup")
            assertEquals(1, events.size)
        }
    }

    @Test
    fun aSecondaryButtonOrAPlanThatOnlySetsStateIsNotChecked() = using(signup) { live ->
        live.click(live.at("/buttons/buttons/1"), form = "signup")
        assertEquals(JsonPrimitive(true), live.value("\$sent"))
        live.set("\$sent", JsonPrimitive(false))
        live.click(live.at("/buttons/buttons/2"), form = "signup")
        assertEquals(JsonPrimitive(true), live.value("\$sent"))
    }

    @Test
    fun aButtonOutsideAFormIsNotChecked() {
        val events = mutableListOf<HostEvent>()
        using("root = Stack([Input(\"email\", null, {required: true}), Button(\"Send\", @ToAssistant(\"Sent\"))])", events) { live ->
            assertTrue(live.click(live.at("/children/1")).fieldErrors.isEmpty())
            assertEquals(1, events.size)
        }
    }

    @Test
    fun aRunCallOfTheButtonsActionChecksNothing() {
        // `run` is the action alone; `click` is the button, which checks its form first.
        val events = mutableListOf<HostEvent>()
        using(signup, events) { live ->
            live.run("action", live.at("/buttons/buttons/0"), message = "Send", form = "signup")
            assertEquals(listOf("Sent"), events.map { it.humanFriendlyMessage })
        }
    }

    @Test
    fun eachRuleIsKeptOrBrokenAsUpstreamDecides() {
        val wrong = mutableListOf<String>()
        for (case in ValidationChecks.rules) {
            val events = mutableListOf<HostEvent>()
            // The rules in the program's own words: the JSON object's keys unquoted.
            val rules = case.rules.replace(Regex("\"([A-Za-z]+)\":"), "$1:")
            using("\$v = ${case.value}\nroot = Form(\"f\", [FormControl(\"V\", Input(\"v\", \$v, $rules))], Buttons([Button(\"Go\", @ToAssistant(\"go\"))]))", events) { live ->
                val errors = live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors
                val ran = events.size == 1
                if (errors["v"] != case.error || ran != (case.error == null)) {
                    wrong += "${case.rules} with ${case.value}: ${errors["v"]}, ran $ran; upstream's ${case.error}"
                }
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /**
     * Patterns, numbers and URLs as JavaScript reads them, and every rule
     * case again without a live program; the same list runs on ART
     * (ValidationDeviceTest).
     */
    @Test
    fun patternsNumbersAndUrlsAreJavaScripts() {
        val wrong = ValidationChecks.mismatches()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun aValueNested100000DeepIsReadWithoutRecursion() {
        val wrong = ValidationChecks.deepValues()
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** Values a model may write where a number is checked: each is upstream's String() and parseFloat, never an untyped exception. */
    @Test
    fun aBooleanOrAListWhereANumberIsCheckedIsReadAsUpstreamReadsIt() {
        val events = mutableListOf<HostEvent>()
        using("""
            ${'$'}x = true
            root = Form("f", [Input("a", true, {min: 1}), TextArea("b", [true], {max: 1}), Input("c", "5", {min: [true]}), Input("d", ${'$'}x, {min: 1})], Buttons([Button("Go", @ToAssistant("go"))]))
        """.trimIndent(), events) { live ->
            val errors = live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors
            // Only "5" against NaN breaks its rule: no number is at least NaN.
            assertEquals(mapOf("c" to "Must be at least NaN"), errors)
        }
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val forged = kotlinx.serialization.json.JsonUnquotedLiteral("abc")
        using("root = Input(\"v\", null, {min: 1})") { live ->
            assertNull("a literal that isn't a number is text: NaN, so the rule passes", validationError(forged, live.root!!.prop("rules")))
        }
    }

    /** OpenUINative's Tabs rule: only the recorded tab's fields, or every tab's when none is recorded. */
    @Test
    fun onlyTheRecordedTabsFieldsAreChecked() {
        val events = mutableListOf<HostEvent>()
        using("""
            root = Form("f", [Tabs([TabItem("a", "A", [Input("x", null, {required: true})]), TabItem("b", "B", [Input("y", null, {required: true})])])], Buttons([Button("Send", @ToAssistant("s"))]))
        """.trimIndent(), events) { live ->
            live.enter(str("filled"), live.at("/fields/0/items/0/content/0"), form = "f")
            assertEquals("nothing recorded: every tab", mapOf("y" to "This field is required"), live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors)
            assertTrue(events.isEmpty())
            live.selectTab(live.at("/fields/0"), 0)
            assertTrue("tab A on screen, its field filled", live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors.isEmpty())
            assertEquals(listOf("s"), events.map { it.humanFriendlyMessage })
            live.selectTab(live.at("/fields/0"), 1)
            assertEquals(mapOf("y" to "This field is required"), live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors)
            live.selectTab(live.at("/fields/0"), null)
            assertEquals(mapOf("y" to "This field is required"), live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors)
        }
    }

    @Test
    fun requiredChecksTheInnermostValueThroughNestedWrappers() = using("root = Input(\"wrapped\", \"\", {required: true})") { live ->
        val rules = live.root!!.prop("rules")
        val cases: List<Pair<JsonElement, Boolean>> = listOf(
            JsonNull to true, str("") to true, JsonObject(emptyMap()) to true, JsonArray(emptyList()) to true,
            str(" ") to false, num(0) to false, JsonPrimitive(false) to false,
            JsonObject(mapOf("other" to JsonNull)) to false, JsonArray(listOf(JsonNull)) to false,
        )
        for ((value, required) in cases) {
            // 10,000 wrappers, unwrapped without recursion.
            val wrapped = (0 until 10_000).fold(value) { inner, _ -> JsonObject(mapOf("value" to inner, "other" to JsonPrimitive(true))) }
            assertEquals("$value", if (required) "This field is required" else null, validationError(wrapped, rules))
        }
        assertEquals("This field is required", validationError(null, rules))
        // A group of checkboxes with none ticked.
        val boxes = JsonObject(mapOf("a" to JsonPrimitive(false), "b" to JsonPrimitive(false)))
        assertEquals("At least one option is required", validationError(boxes, rules))
        assertNull(validationError(JsonObject(mapOf("a" to JsonPrimitive(false), "b" to JsonPrimitive(true))), rules))
    }

    @Test
    fun aSelectsAndATextAreasRulesAreCheckedAndANestedFormsAreItsOwn() {
        val events = mutableListOf<HostEvent>()
        using("""
            root = Form("f", [FormControl("U", Select("u", [SelectItem("a", "A")], null, {required: true})), FormControl("Notes", TextArea("notes", {a: false, b: false}, {required: true})), Form("inner", [Input("deep", null, {required: true})], null)], Buttons([Button("Go", @ToAssistant("go"))]))
        """.trimIndent(), events) { live ->
            val errors = live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors
            assertEquals(mapOf("u" to "This field is required", "notes" to "At least one option is required"), errors)
            live.enter(str("a"), live.at("/fields/0/input"), form = "f")
            live.enter(JsonObject(mapOf("a" to JsonPrimitive(true))), live.at("/fields/1/input"), form = "f")
            assertTrue(live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors.isEmpty())
            assertEquals(1, events.size)
        }
    }
}
