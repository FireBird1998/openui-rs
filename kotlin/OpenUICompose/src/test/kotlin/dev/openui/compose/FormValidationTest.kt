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

    private class Case(val rules: String, val value: String, val error: String?)

    /** Upstream's rules, each kept or broken: OpenUINative's cases, with upstream's message. */
    private val cases = listOf(
        Case("{required: true}", "\"\"", "This field is required"),
        Case("{required: true}", "\"x\"", null),
        Case("{required: false}", "\"\"", null),
        Case("{email: true}", "\"a@b\"", "Please enter a valid email"),
        Case("{email: true}", "\"a@b.co\"", null),
        Case("{email: true}", "\"\"", null),
        Case("{url: true}", "\"example.com\"", "Please enter a valid URL"),
        Case("{url: true}", "\"https://example.com/a\"", null),
        Case("{numeric: true}", "\"12abc\"", null),
        Case("{numeric: true}", "\"abc\"", "Must be a number"),
        Case("{min: 5}", "\"4\"", "Must be at least 5"),
        Case("{min: 5}", "5", null),
        Case("{max: 5}", "\"6\"", "Must be no more than 5"),
        Case("{minLength: 3}", "\"ab\"", "Must be at least 3 characters"),
        Case("{maxLength: 3}", "\"abcd\"", "Must be no more than 3 characters"),
        Case("{maxLength: 3}", "\"abc\"", null),
        Case("{pattern: \"^[a-z]+\$\"}", "\"abc1\"", "Invalid format"),
        Case("{pattern: \"^[a-z]+\$\"}", "\"abc\"", null),
        Case("[\"required\", \"minLength:3\"]", "\"ab\"", null),
        Case("[\"required\", \"minLength:3\"]", "\"abc\"", null),
        Case("{pattern: \"^\\\\d+\$\"}", "\"١٢\"", "Invalid format"),
        Case("{pattern: \"^\\\\d+\$\"}", "\"12\"", null),
        Case("{pattern: \"^[\\\\d]+\$\"}", "\"١٢\"", "Invalid format"),
        Case("{pattern: \"^a\$\"}", "\"a\\n\"", "Invalid format"),
        Case("{email: true}", "\"a@b.co\\n\"", "Please enter a valid email"),
        Case("{url: true}", "\"http://user@\"", "Please enter a valid URL"),
        Case("{url: true}", "\"http://host:99999\"", "Please enter a valid URL"),
        Case("{url: true}", "\"\\u00a0http://host\"", "Please enter a valid URL"),
        Case("{url: true}", "\" http://user@host:65535 \"", null),
        Case("[\"required\"]", "\"\"", null),
        Case("{pattern: \"^\\\\D+\$\"}", "\"١٢\"", null),
        Case("{pattern: \"^\\\\D+\$\"}", "\"12\"", "Invalid format"),
        Case("{pattern: \"^[\\\\D]+\$\"}", "\"١٢\"", null),
        Case("{pattern: \"^\\\\$\$\"}", "\"$\"", null),
        Case("{pattern: \"^[$]$\"}", "\"$\"", null),
        Case("{pattern: \"[\"}", "\"abc\"", null),
        // JavaScript's word characters are ASCII.
        Case("{pattern: \"^\\\\w+\$\"}", "\"é\"", "Invalid format"),
        Case("{url: true}", "\"http:\\r\\n//host\"", null),
        Case("{url: true}", "\"http://host:65536\"", "Please enter a valid URL"),
        Case("{unknown: true}", "\"\"", null),
    )

    @Test
    fun eachRuleIsKeptOrBrokenAsUpstreamDecides() {
        val wrong = mutableListOf<String>()
        for (case in cases) {
            val events = mutableListOf<HostEvent>()
            using("\$v = ${case.value}\nroot = Form(\"f\", [FormControl(\"V\", Input(\"v\", \$v, ${case.rules}))], Buttons([Button(\"Go\", @ToAssistant(\"go\"))]))", events) { live ->
                val errors = live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors
                val ran = events.size == 1
                if (errors["v"] != case.error || ran != (case.error == null)) {
                    wrong += "${case.rules} with ${case.value}: ${errors["v"]}, ran $ran; upstream's ${case.error}"
                }
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** JavaScript patterns java.util.regex reads differently, each as JavaScript reads it. */
    @Test
    fun aPatternMeansWhatItMeansInJavaScript() {
        val patterns = listOf(
            // Annex B: a brace that isn't a quantifier, an identity escape, `]` alone.
            Triple("^a{\$", "a{", null), Triple("^a{,2}\$", "a{,2}", null), Triple("^\\\\q\$", "q", null),
            Triple("^]\$", "]", null), Triple("^[a&&b]\$", "&", null), Triple("^\\\\v\$", "\u000B", null),
            // `.` matches U+0085 in JavaScript; `$` is the very end without the multiline flag.
            Triple("^.\$", "\u0085", null), Triple("^.\$", "\n", "Invalid format"), Triple("a\$", "a\n", "Invalid format"),
            // `[^]` matches anything, `[]` nothing.
            Triple("^[^]\$", "\n", null), Triple("[]", "a", "Invalid format"),
            // ECMAScript's whitespace: NBSP and BOM yes, NEL no.
            Triple("^\\\\s\$", "\u00A0", null), Triple("^\\\\s\$", "\uFEFF", null), Triple("^\\\\s\$", "\u0085", "Invalid format"),
            // What JavaScript refuses never checks anything: possessive, atomic, bare flags, a trailing backslash.
            Triple("^a++\$", "b", null), Triple("(?>a)", "b", null), Triple("(?i)a", "b", null), Triple("a\\\\", "b", null),
            // A scoped flag group both read.
            Triple("^(?i:a)\$", "A", null), Triple("\\\\bb", "ab", "Invalid format"),
        )
        val wrong = mutableListOf<String>()
        for ((pattern, value, error) in patterns) {
            using("root = Input(\"v\", null, {pattern: \"$pattern\"})") { live ->
                val got = validationError(str(value), live.root!!.prop("rules"))
                if (got != error) wrong += "/$pattern/ on ${js(str(value))}: $got, JavaScript's $error"
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun aRulesArgumentIsANumberAsJavaScriptReadsIt() {
        val wrong = mutableListOf<String>()
        for ((rules, value, error) in listOf(
            Triple("{min: \"0x10\"}", "15", "Must be at least 16"),
            Triple("{min: \" 2 \"}", "1", "Must be at least 2"),
            Triple("{min: \"\"}", "-1", "Must be at least 0"),
            Triple("{min: \"1e3\"}", "999", "Must be at least 1000"),
            Triple("{min: \"0x1p3\"}", "1", "Must be at least NaN"), // not a JavaScript number: no number is at least NaN
            Triple("{max: 0.1}", "1", "Must be no more than 0.1"),
            Triple("{max: 1e21}", "1e22", "Must be no more than 1e+21"),
            Triple("{max: 0.0000001}", "1", "Must be no more than 1e-7"),
            Triple("{max: [5]}", "6", "Must be no more than 5"),
            Triple("{minLength: null}", "\"\"", null),
            Triple("{minLength: \"x\"}", "\"ab\"", "Must be at least NaN characters"),
            Triple("{min: 5}", "\"6 apples\"", null),
            Triple("{min: 5}", "\"apples\"", null),
            Triple("{numeric: true}", "\" \"", "Must be a number"),
            Triple("{numeric: true}", "\"Infinity\"", null),
        )) {
            using("\$v = $value\nroot = Input(\"v\", \$v, $rules)") { live ->
                val got = validationError(live.value("\$v"), live.root!!.prop("rules"))
                if (got != error) wrong += "$rules with $value: $got, upstream's $error"
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun aUrlIsWhatWhatwgsParserTakes() {
        val wrong = mutableListOf<String>()
        for ((url, valid) in listOf(
            "mailto:ann@example.com" to true, "custom+scheme:anything" to true, "1http://x" to false,
            "http://[::1]:8080/" to true, "http://[::zz]/" to false, "http://0x7f.1/" to true,
            "http://256.256.256.256/" to false, "http://1.2.3.4.5/" to false, "http://4294967295/" to true,
            "http://4294967296/" to false, "http://exa mple.com/" to false, "http://a%20b/" to false,
            "http://xn--nxasmq6b/" to true, "https://\uD800.com/" to false,
            "ws://host:0/" to true, "ftp://host:/" to true,
        )) {
            using("root = Input(\"v\", null, {url: true})") { live ->
                val got = validationError(str(url), live.root!!.prop("rules"))
                if ((got == null) != valid) wrong += "$url: $got, WHATWG's ${if (valid) "valid" else "invalid"}"
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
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

    @Test
    fun everyTabsFieldsAreChecked() = using("""
        root = Form("f", [Tabs([TabItem("one", "One", [Input("a", null, {required: true})]), TabItem("two", "Two", [Input("b", null, {minLength: 2})])])], Buttons([Button("Go", @ToAssistant("go"))]))
    """.trimIndent()) { live ->
        live.enter(str("x"), live.at("/fields/0/items/1/content/0"), form = "f")
        assertEquals(
            mapOf("a" to "This field is required", "b" to "Must be at least 2 characters"),
            live.click(live.at("/buttons/buttons/0"), form = "f").fieldErrors,
        )
    }
}
