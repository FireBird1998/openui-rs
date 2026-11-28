package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Forms, actions and host events at the live program seam on the JVM: what
 * a person does (enter, click, run) and what the app does (set a field,
 * resume a mutation), checked by what the core's store, evaluator and
 * action runner produce.
 */
class FormsAndActionsTest {
    private fun using(events: MutableList<HostEvent> = mutableListOf(), program: String, body: suspend (LiveProgram) -> Unit) {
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

    private fun text(live: LiveProgram, path: String): String? = (live.at(path).prop("text") as? PropValue.Scalar)?.json?.content

    /** OpenUINative's `liveProgram`: state, a button that changes it and asks the assistant something, and an input bound through a transform. */
    private val hitProgram = """
        ${'$'}hp = 5
        ${'$'}total = 0
        root = Stack([hp, hit, amount, total])
        hp = TextContent("HP: " + ${'$'}hp)
        hit = Button("Hit", Action([@Set(${'$'}hp, ${'$'}hp - 1), @ToAssistant("Ouch")]))
        amount = Input("amount", ${'$'}total = ${'$'}value * 2)
        total = TextContent("Total: " + ${'$'}total)
    """.trimIndent()

    @Test
    fun aClickChangesStateAndDeliversAHostEventAfterTheChangeIsShown() {
        val events = mutableListOf<HostEvent>()
        val shownWhenDelivered = mutableListOf<String?>()
        using(events, hitProgram) { live ->
            live.onHostEvent = { events += it; shownWhenDelivered += text(live, "/children/0") }
            val result = live.click(live.at("/children/1"))
            assertEquals(num(4), live.value("\$hp"))
            assertEquals("HP: 4", text(live, "/children/0"))
            assertEquals(listOf("continue_conversation"), events.map { it.type })
            assertEquals("Ouch", events.single().humanFriendlyMessage)
            assertEquals("the event saw the change drawn", listOf("HP: 4"), shownWhenDelivered)
            assertEquals("the result holds the same events", events, result.events)
            assertNull(result.failure)
            assertFalse(result.awaitsResume)
        }
    }

    @Test
    fun enteringIntoABoundInputWritesThroughItsTransform() = using(program = hitProgram) { live ->
        live.enter(str("21"), live.at("/children/2"))
        assertEquals(num(42), live.value("\$total"))
        assertEquals("Total: 42", text(live, "/children/3"))
        // A binding can't be made undefined.
        refuses(OpenUIException.Kind.RefusedWrite) { live.enter(null, live.at("/children/2")) }
    }

    @Test
    fun enteringTheValueAlreadyHeldChangesNothing() = using(program = "\$name = \"Ada\"\nroot = Stack([Input(\"name\", \$name), Input(\"free\", \"start\")])") { live ->
        val before = live.version
        live.enter(str("Ada"), live.at("/children/0"))
        // An unbound field shows its value prop until it has a value of its own.
        live.enter(str("start"), live.at("/children/1"))
        assertEquals("nothing was written", before, live.version)
        assertNull(live.field(null, "free"))
        live.enter(str("typed"), live.at("/children/1"))
        assertTrue(live.version > before)
        assertEquals(str("typed"), live.field(null, "free"))
    }

    @Test
    fun formFieldsAreKeptByFormAndGoWithItsEvents() {
        val events = mutableListOf<HostEvent>()
        using(events, "root = Form(\"signup\", [FormControl(\"Name\", Input(\"name\"))], Buttons([Button(\"Send\", @ToAssistant(\"Sent\"))]))") { live ->
            live.enter(str("Ann"), live.at("/fields/0/input"), form = "signup")
            assertEquals(str("Ann"), live.field("signup", "name"))
            // The form state as the core reports it: the field under its form,
            // with no component type, as upstream's Input writes it.
            assertEquals(JsonObject(mapOf("signup" to JsonObject(mapOf("name" to JsonObject(mapOf("value" to str("Ann"))))))), live.state)
            live.click(live.at("/buttons/buttons/0"), form = "signup")
            val event = events.single()
            assertEquals("signup", event.formName)
            assertEquals(live.state, event.formState)
        }
    }

    @Test
    fun setFieldKeepsTheComponentTypeAndSaysWhetherASaveWasAsked() = using(program = "root = Stack([TextContent(\"x\")])") { live ->
        val saved = live.setField("f", "pick", str("a"), componentType = "Chips")
        assertTrue(saved.changed)
        assertTrue(saved.saveRequested)
        assertEquals(JsonObject(mapOf("value" to str("a"), "componentType" to str("Chips"))), live.state["f"]!!.jsonObject["pick"])
        val quiet = live.setField("f", "pick", str("b"), componentType = "Chips", save = false)
        assertTrue(quiet.changed)
        assertFalse("no save asked", quiet.saveRequested)
        assertEquals(str("b"), live.field("f", "pick"))
        // Undefined: the field holds no value, which the store's snapshot alone can't say.
        live.setField("f", "pick", null, componentType = "Chips")
        assertNull(live.field("f", "pick"))
        assertEquals(JsonObject(mapOf("componentType" to str("Chips"))), live.state["f"]!!.jsonObject["pick"])
    }

    @Test
    fun pristineFieldsAreAsTheCoreReportsThem() = using(program = "\$a = 1\n\$b = 2\nroot = Stack([Button(\"Go\", @Set(\$a, 5))])") { live ->
        assertTrue(live.isPristine("\$a"))
        assertTrue(live.isPristine("\$b"))
        live.click(live.at("/children/0"))
        assertFalse("a written variable is no longer pristine", live.isPristine("\$a"))
        assertTrue(live.isPristine("\$b"))
        live.set("\$b", num(3))
        assertFalse(live.isPristine("\$b"))
        assertFalse("an unknown name is not pristine", live.isPristine("\$none"))
    }

    @Test
    fun aButtonWithNoActionAsksToContinueWithItsLabelAndAnOlderActionIsOneEvent() {
        val events = mutableListOf<HostEvent>()
        using(events, "root = Stack([Button(\"Tell me more\"), Button(\"Docs\", {type: \"open_url\", url: \"https://example.com\"})])") { live ->
            live.click(live.at("/children/0"))
            live.click(live.at("/children/1"))
            assertEquals(listOf("continue_conversation", "open_url"), events.map { it.type })
            assertEquals("Tell me more", events[0].humanFriendlyMessage)
            assertEquals(str("https://example.com"), events[1].params.jsonObject["url"])
        }
    }

    @Test
    fun aPlanRunsEveryKindOfStepInOrder() {
        val events = mutableListOf<HostEvent>()
        using(events, """
            ${'$'}n = 1
            ${'$'}m = 7
            root = Gauge(${'$'}n, null, Action([@Set(${'$'}n, ${'$'}n + 1), @Reset(${'$'}m), @OpenUrl("https://example.com"), @Go("chosen"), @ToAssistant("Done")]))
        """.trimIndent()) { live ->
            live.set("\$m", num(9))
            val result = live.run("onTap", live.root!!, message = "")
            assertEquals(num(2), live.value("\$n"))
            assertEquals("reset to its declared value", num(7), live.value("\$m"))
            assertEquals(listOf("open_url", "Go", "continue_conversation"), events.map { it.type })
            assertEquals(str("https://example.com"), events[0].params.jsonObject["url"])
            assertEquals(str("chosen"), events[1].params.jsonObject["x"])
            assertEquals("Done", events[2].humanFriendlyMessage)
            assertEquals(events, result.events)
        }
    }

    @Test
    fun aMutationWaitsForTheAppAndCarriesOnWhenResumed() {
        val events = mutableListOf<HostEvent>()
        // The fake tool before the driver (#81): the app performs the
        // mutation named by the event and resumes the plan with its outcome.
        using(events, """
            ${'$'}n = 0
            m = Mutation("save", {n: ${'$'}n})
            root = Gauge(${'$'}n, null, Action([@Set(${'$'}n, 1), @Run(m), @Set(${'$'}n, 2), @OpenUrl("after")]))
        """.trimIndent()) { live ->
            val clicked = live.run("onTap", live.root!!, message = "")
            val mutation = events.single()
            assertEquals("run", mutation.type)
            assertEquals(str("mutation"), mutation.params.jsonObject["refType"])
            assertEquals(str("m"), mutation.params.jsonObject["statementId"])
            assertTrue(mutation.awaitsResume)
            assertTrue(clicked.awaitsResume)
            assertEquals("the plan stopped at the mutation", num(1), live.value("\$n"))

            // While it waits, the live program goes on.
            live.set("\$n", num(5))
            assertEquals(num(5), live.value("\$n"))

            val resumed = live.resume(mutation, succeeded = true)
            assertEquals(num(2), live.value("\$n"))
            assertEquals(listOf("run", "open_url"), events.map { it.type })
            assertEquals(str("after"), events[1].params.jsonObject["url"])
            assertEquals(listOf(events[1]), resumed.events)
            assertFalse(resumed.awaitsResume)

            // Resumed once only; an event that waits on nothing does nothing.
            refuses(OpenUIException.Kind.ConsumedHandle) { live.resume(mutation, succeeded = true) }
            assertTrue(live.resume(events[1], succeeded = true).events.isEmpty())
        }
    }

    @Test
    fun aFailedMutationStopsThePlan() {
        val events = mutableListOf<HostEvent>()
        using(events, """
            ${'$'}n = 0
            m = Mutation("save")
            root = Gauge(${'$'}n, null, Action([@Run(m), @Set(${'$'}n, 2), @OpenUrl("after")]))
        """.trimIndent()) { live ->
            live.run("onTap", live.root!!, message = "")
            val resumed = live.resume(events.single(), succeeded = false)
            assertEquals("nothing after the mutation ran", num(0), live.value("\$n"))
            assertTrue(resumed.events.isEmpty())
            assertEquals(1, events.size)
        }
    }

    @Test
    fun aPausedPlanEndsWithTheLiveProgramAndAnotherProgramsEventIsForeign() {
        val events = mutableListOf<HostEvent>()
        val program = "m = Mutation(\"save\")\nroot = Gauge(1, null, Action([@Run(m), @OpenUrl(\"after\")]))"
        val other = liveProgram()
        try {
            using(events, program) { live ->
                runBlocking { other.show(program) }
                live.run("onTap", live.root!!, message = "")
                refuses(OpenUIException.Kind.ForeignHandle) { other.resume(events.single(), succeeded = true) }
                live.dispose()
                refuses(OpenUIException.Kind.Disposed) { live.resume(events.single(), succeeded = true) }
                assertEquals("nothing more was delivered", 1, events.size)
            }
        } finally {
            other.dispose()
        }
    }

    @Test
    fun anElementFromAnEarlierProgramOrAChangedPlaceIsStale() = using(program = "\$n = 1\nroot = Stack([TextContent(\"n: \" + \$n), Button(\"Go\", @Set(\$n, \$n + 1))])") { live ->
        val button = live.at("/children/1")
        val text = live.at("/children/0")
        // Another evaluation of the same program: the button is drawn the
        // same, so a click from before the redraw runs; the text changed.
        live.set("\$n", num(2))
        assertFalse(live.isCurrent(button))
        live.click(button)
        assertEquals(num(3), live.value("\$n"))
        refuses(OpenUIException.Kind.Stale) { live.run("missing", text, message = "x") }
        refuses(OpenUIException.Kind.Stale) { live.enter(str("x"), text) }
        // A new program, even the same text: everything drawn before is stale.
        live.show("\$n = 1\nroot = Stack([TextContent(\"n: \" + \$n), Button(\"Go\", @Set(\$n, \$n + 1))])")
        refuses(OpenUIException.Kind.Stale) { live.click(button) }
        assertEquals(num(3), live.value("\$n"))
        // An element of another live program is stale here too.
        val other = liveProgram()
        try {
            other.show("root = Stack([TextContent(\"a\"), Button(\"Go\", @Set(\$n, 9))])")
            refuses(OpenUIException.Kind.Stale) { live.click(other.at("/children/1")) }
        } finally {
            other.dispose()
        }
        // A prop that holds something other than an action.
        refuses(OpenUIException.Kind.InvalidHandle) { live.run("label", live.at("/children/1"), message = "x") }
    }

    /** A click or run while blocked returns an ordinary result that ran nothing, and changes nothing. */
    private suspend fun assertIgnored(live: LiveProgram, call: suspend () -> ActionResult, events: List<HostEvent>) {
        val state = live.state
        val version = live.version
        val root = live.root
        val before = events.size
        val result = call()
        assertTrue("no events", result.events.isEmpty())
        assertNull("no failure", result.failure)
        assertTrue("no field errors", result.fieldErrors.isEmpty())
        assertEquals("nothing reached onHostEvent", before, events.size)
        assertSame("the store is as it was", state, live.state)
        assertEquals("the version is as it was", version, live.version)
        assertSame("the display is as it was", root, live.root)
    }

    @Test
    fun aClickOrRunWhileBlockedDoesNothingAndAnEntryIsRefused() {
        val events = mutableListOf<HostEvent>()
        val program = "\$n = 0\nroot = Stack([Input(\"name\", \$n), Button(\"Go\", Action([@Set(\$n, 1), @ToAssistant(\"went\")])), Gauge(1, null, Action([@Run(m)]))])\nm = Mutation(\"save\")"
        using(events, program) { live ->
            live.run("onTap", live.at("/children/2"), message = "")
            val waiting = events.single()
            live.show(program + "\n", streaming = true)
            assertTrue("streaming blocks", live.isBlocked)
            assertIgnored(live, { live.click(live.at("/children/1")) }, events)
            assertIgnored(live, { live.run("action", live.at("/children/1"), message = "Go") }, events)
            refuses(OpenUIException.Kind.Streaming) { live.enter(str("x"), live.at("/children/0")) }
            assertEquals("nothing ran", num(0), live.value("\$n"))
            // The app's own writes and a resume still work.
            live.set("\$n", num(4))
            live.setField(null, "free", str("f"))
            live.resume(waiting, succeeded = true)
            assertEquals(num(4), live.value("\$n"))
            assertEquals(str("f"), live.field(null, "free"))

            // A settled response bundle whose scripts section is invalid blocks too, with an error.
            live.show("]]>openui:content\n$program\n]]>openui:scripts {\"count\":1}\n[", streaming = false)
            assertTrue("an invalid scripts section blocks", live.isBlocked)
            assertNotNull(live.parserError)
            assertIgnored(live, { live.click(live.at("/children/1")) }, events)
            assertIgnored(live, { live.run("action", live.at("/children/1"), message = "Go") }, events)
            refuses(OpenUIException.Kind.Blocked) { live.enter(str("x"), live.at("/children/0")) }

            live.show(program, streaming = false)
            assertFalse(live.isBlocked)
            live.click(live.at("/children/1"))
            assertEquals(num(1), live.value("\$n"))
            assertEquals("went", events.last().humanFriendlyMessage)
        }
    }

    @Test
    fun theActionUserMessageIsBuiltAsUpstreamBuildsIt() {
        // conformance/golden/action-messages.json, written by react-ui's chat
        // helper from host events; here the events come from programs.
        val recorded = RecordedMessages.json("golden/action-messages.json").jsonObject
        val events = mutableListOf<HostEvent>()
        using(events, "root = Stack([Button(\"Send\"), Form(\"booking\", [FormControl(\"Seat\", Input(\"seat\"))], Buttons([Button(\"Save\", @ToAssistant(\"Save\"))]))])") { live ->
            live.click(live.at("/children/0"))
            live.enter(str("3A"), live.at("/children/1/fields/0/input"), form = "booking")
            live.click(live.at("/children/1/buttons/buttons/0"), form = "booking")
            println("events: " + events.map { stringify(it.json) })
            // Upstream's renderer gives a click outside a form the whole store as its
            // form state, here empty: the recorded `emptyForm` event.
            assertEquals(2, events.size)
            for ((event, case) in events.zip(listOf("emptyForm", "form"))) {
                val expected = recorded[case]!!.jsonObject
                assertEquals(case, expected["humanFriendlyMessage"]!!.jsonPrimitive.content, event.humanFriendlyMessage)
                assertEquals(case, expected["message"]!!.jsonPrimitive.content, buildActionUserMessage(event))
            }
        }
    }

    @Test
    fun aMessageAndAFormNameKeepEveryUnitAndANameWithALoneSurrogateIsRefused() {
        val events = mutableListOf<HostEvent>()
        using(events, "root = Stack([Button(\"x\"), Input(\"name\")])") { live ->
            val message = "lone \uD800 pair 😀 low \uDC00"
            live.run("action", live.at("/children/0"), message = message)
            assertEquals(message, events.single().humanFriendlyMessage)
            refuses(OpenUIException.Kind.InvalidArgument) { live.run("action", live.at("/children/0"), message = "m", form = "f\uD800") }
            refuses(OpenUIException.Kind.RefusedWrite) { live.enter(str("x"), live.at("/children/1"), form = "f\uDC00") }
            refuses(OpenUIException.Kind.RefusedWrite) { live.setField("f", "na\uD800me", str("x")) }
            refuses(OpenUIException.Kind.RefusedWrite) { live.setField("f\uD800", "name", str("x")) }
            refuses(OpenUIException.Kind.RefusedWrite) { live.setField("f", "name", str("x"), componentType = "C\uDBFF") }
            refuses(OpenUIException.Kind.InvalidArgument) { live.field("f", "na\uD800me") }
            refuses(OpenUIException.Kind.InvalidArgument) { live.isPristine("\$a\uDC00") }
            assertEquals("nothing was written", JsonObject(emptyMap()), live.state)
            // A whole pair is a name like any other.
            live.setField("f😀", "na😀me", str("x"))
            assertEquals(str("x"), live.field("f😀", "na😀me"))
        }
    }

    @Test
    fun anElementWithNoNameOrLabelIsRefusedTyped() = using(program = "root = Stack([Input(null, \"v\"), Button(null)])") { live ->
        refuses(OpenUIException.Kind.InvalidArgument) { live.enter(str("x"), live.at("/children/0")) }
        refuses(OpenUIException.Kind.InvalidArgument) { live.click(live.at("/children/1")) }
    }

    @Test
    fun aCallAfterDisposeIsRefused() = using(program = "root = Stack([Button(\"Go\"), Input(\"n\")])") { live ->
        val button = live.at("/children/0")
        live.dispose()
        refuses(OpenUIException.Kind.Disposed) { live.click(button) }
        refuses(OpenUIException.Kind.Disposed) { live.enter(str("x"), live.at("/children/1")) }
        refuses(OpenUIException.Kind.Disposed) { live.setField(null, "n", str("x")) }
        refuses(OpenUIException.Kind.Disposed) { live.field(null, "n") }
        assertNotNull("what is shown stays", live.root)
    }
}
