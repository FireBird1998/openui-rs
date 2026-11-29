package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The drawn screen seam for Button, Buttons, Tabs and Table (#263): programs
 * evaluated by the core on the device, drawn by `ElementView` under the
 * Compose test rule and checked through the semantics tree (role, text,
 * enabled, selected, what TalkBack is told) and through what a click does
 * to the live program (its host events, its state, a form's errors). The
 * theme is the test's own, light and then dark in the same drawing, and the
 * frame clock is the test's, so no animation runs on its own.
 */
@RunWith(AndroidJUnit4::class)
class ControlComponentsTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()
    private val events = java.util.Collections.synchronizedList(mutableListOf<HostEvent>())
    private var dark by mutableStateOf(false)
    private var drawn by mutableStateOf(true)

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
        testForms.clear()
    }

    private val errorColour = Color(0xFF1B8A3C)

    private fun live(): LiveProgram =
        LiveProgram(createLibrary(controlComponents()), onHostEvent = { events += it }).also(shown::add)

    private fun draw(live: LiveProgram) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val colors = if (dark) darkColorScheme(error = errorColour) else lightColorScheme(error = errorColour)
            MaterialTheme(colorScheme = colors) {
                CompositionLocalProvider(LocalElementDrawing provides testFormDrawing) {
                    Surface { if (drawn) ElementView(live) }
                }
            }
        }
        settle()
    }

    /** Draws frames until what was changed is drawn and no animation is left (a Material ripple or tab indicator). */
    private fun settle() {
        repeat(3) {
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
    }

    /** Draws frames until [done] holds; the count only bounds the wait. */
    private fun until(done: () -> Boolean) {
        assertTrue("it happened", compose.framesUntil(drawn = done))
        settle()
    }

    /** [text] is displayed; otherwise fails with the drawn tree, for diagnosis. */
    private fun shows(text: String, context: String, substring: Boolean = false) {
        try {
            compose.onNodeWithText(text, substring = substring).assertIsDisplayed()
        } catch (failed: AssertionError) {
            throw AssertionError("$text not displayed after $context:\n" + compose.onRoot(useUnmergedTree = true).printToString(), failed)
        }
    }

    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun button(label: String) = compose.onNode(hasText(label) and isButton)

    private fun tab(label: String) = compose.onNode(hasText(label) and isTab)

    /** Runs [check] in the light theme, then again in the dark one. */
    private fun inBothThemes(check: () -> Unit) {
        dark = false
        settle()
        check()
        dark = true
        settle()
        check()
        dark = false
        settle()
    }

    // Button and Buttons

    @Test
    fun everyVariantIsAnEnabledButtonAndAClickReachesTheLiveProgram() {
        val live = live()
        compose.onMain {
            live.show("""
                ${'$'}n = 0
                root = Stack([TextContent("n: " + ${'$'}n), row])
                row = Buttons([Button("Add", Action([@Set(${'$'}n, ${'$'}n + 1)]), "secondary"), Button("Ask", @ToAssistant("Tell me more")), Button("Plain", null, "tertiary", "normal", "small"), Button("Ghost", null, "ghost"), Button("Delete", null, "primary", "destructive", "large"), Button("Tiny", null, "secondary", "destructive", "extra-small")])
            """.trimIndent())
        }
        draw(live)
        inBothThemes {
            for (label in listOf("Add", "Ask", "Plain", "Ghost", "Delete", "Tiny")) button(label).assertIsDisplayed().assertIsEnabled()
        }

        button("Add").performClick()
        until { live.value("\$n")?.toString() == "1" }
        compose.onNodeWithText("n: 1").assertIsDisplayed()
        button("Add").performClick()
        until { live.value("\$n")?.toString() == "2" }
        compose.onNodeWithText("n: 2").assertIsDisplayed()
        assertTrue("a state-only action sends nothing", events.isEmpty())

        button("Ask").performClick()
        until { events.isNotEmpty() }
        assertEquals("continue_conversation", events.single().type)
        assertEquals("Tell me more", events.single().humanFriendlyMessage)
        assertNull(live.failure)
    }

    @Test
    fun aDestructivePrimaryButtonIsDrawnInTheThemesErrorColour() {
        // A colour is the thing tested: destructive is told only by colour.
        val live = live()
        compose.onMain { live.show("root = Buttons([Button(\"Delete\", null, \"primary\", \"destructive\")])") }
        draw(live)
        inBothThemes {
            val image = button("Delete").captureToImage().toPixelMap()
            // The middle of the top edge: inside the shape, clear of the label.
            assertEquals(errorColour, image[image.width / 2, 3])
        }
    }

    @Test
    fun aButtonIsDisabledWhileTheResponseStreamsAndAClickThenDoesNothing() {
        val live = live()
        val whole = "root = Stack([Buttons([Button(\"Send\", @ToAssistant(\"go\"))]), TextContent(\"still arriving\")])"
        compose.onMain { live.show(whole.dropLast(3), streaming = true) }
        draw(live)
        assertTrue(live.isBlocked)
        inBothThemes { button("Send").assertIsDisplayed().assertIsNotEnabled() }
        button("Send").performClick()
        settle()
        assertTrue("a disabled button sends nothing", events.isEmpty())
        assertNull("nor shows a refusal", live.failure)

        compose.onMain { live.show(whole, streaming = false) }
        settle()
        button("Send").assertIsEnabled().performClick()
        until { events.isNotEmpty() }
        assertEquals("go", events.single().humanFriendlyMessage)
    }

    @Test
    fun aBundleWithAnInvalidScriptsSectionKeepsTheButtonDisabled() {
        val live = live()
        // Blocked though it isn't streaming (ADR 0016), as ResponsesAndStateTest shows it.
        compose.onMain {
            live.show("]]>openui:content\nroot = Buttons([Button(\"Send\")])\n]]>openui:scripts {\"count\":1}\n[", streaming = false)
        }
        draw(live)
        assertTrue("the bundle blocks the drawing", live.isBlocked && !live.isStreaming)
        button("Send").assertIsDisplayed().assertIsNotEnabled()
        button("Send").performClick()
        settle()
        assertTrue(events.isEmpty())
        assertNull(live.failure)
    }

    @Test
    fun aButtonIsDisabledWhileItsOwnClickIsCheckingItsForm() {
        val live = live()
        val gate = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        live.beforeCheck = {
            checking.complete(Unit)
            gate.await()
        }
        compose.onMain { live.show("root = Form(\"f\", [Input(\"name\", \"Ada\", {required: true})], Buttons([Button(\"Send\", @ToAssistant(\"sent\"))]))") }
        draw(live)
        button("Send").assertIsEnabled().performClick()
        until { checking.isCompleted }
        button("Send").assertIsNotEnabled()
        gate.complete(Unit)
        until { events.isNotEmpty() }
        button("Send").assertIsEnabled()
        assertEquals("f", events.single().formName)
        assertEquals(emptyMap<String, String>(), testForms["f"]!!.fieldErrors)
    }

    @Test
    fun aPrimaryButtonsCheckGivesItsFormsErrorsAndSendsNothing() {
        val live = live()
        compose.onMain {
            live.show("root = Form(\"f\", [Input(\"email\", \"\", {required: true})], Buttons([Button(\"Send\", @ToAssistant(\"sent\")), Button(\"Draft\", @ToAssistant(\"draft\"), \"secondary\")]))")
        }
        draw(live)
        button("Send").performClick()
        until { testForms["f"]!!.fieldErrors.isNotEmpty() }
        assertEquals(mapOf("email" to "This field is required"), testForms["f"]!!.fieldErrors)
        assertTrue("nothing was sent", events.isEmpty())

        // A secondary button checks nothing, as upstream's.
        button("Draft").performClick()
        until { events.isNotEmpty() }
        assertEquals("draft", events.single().humanFriendlyMessage)
    }

    @Test
    fun aButtonsColumnAndRowDrawEveryButtonInOrder() {
        val live = live()
        compose.onMain { live.show("root = Stack([Buttons([Button(\"One\"), Button(\"Two\")], \"column\"), Buttons([Button(\"Three\"), Button(\"Four\")])])") }
        draw(live)
        val one = button("One").fetchSemanticsNode().boundsInRoot
        val two = button("Two").fetchSemanticsNode().boundsInRoot
        val three = button("Three").fetchSemanticsNode().boundsInRoot
        val four = button("Four").fetchSemanticsNode().boundsInRoot
        assertTrue("a column puts Two under One", two.top >= one.bottom)
        assertTrue("a row puts Four beside Three", four.left >= three.right && four.top < three.bottom)
    }

    @Test
    fun aClickAfterDisposalIsKeptAsTheLiveProgramsFailure() {
        val live = live()
        compose.onMain { live.show("root = Buttons([Button(\"Send\")])") }
        draw(live)
        live.dispose()
        button("Send").assertIsDisplayed().performClick()
        until { live.failure != null }
        assertEquals(OpenUIException.Kind.Disposed, live.failure?.kind)
        assertTrue(events.isEmpty())
    }

    @Test
    fun aClickFromADrawingANewProgramReplacedIsStaleAndRunsNothing() {
        val live = live()
        compose.onMain { live.show("root = Buttons([Button(\"Send\")])") }
        draw(live)
        val drawnButton = live.root!!.let { (it.prop("buttons") as PropValue.ListValue).items[0] as PropValue.ElementValue }.element
        compose.onMain { live.show("root = Buttons([Button(\"Send\")])") }
        settle()
        var refused: OpenUIException? = null
        compose.onMain {
            try {
                live.click(drawnButton)
            } catch (e: OpenUIException) {
                refused = e
            }
        }
        assertEquals(OpenUIException.Kind.Stale, refused?.kind)
        // The button on screen is the new program's, and works.
        button("Send").performClick()
        until { events.isNotEmpty() }
    }

    @Test
    fun aButtonLeavingTheScreenDuringItsCheckRunsNothing() {
        val live = live()
        val gate = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        live.beforeCheck = {
            checking.complete(Unit)
            gate.await()
        }
        compose.onMain { live.show("root = Form(\"f\", [Input(\"name\", \"Ada\", {required: true})], Buttons([Button(\"Send\", @ToAssistant(\"sent\"))]))") }
        draw(live)
        button("Send").performClick()
        until { checking.isCompleted }
        drawn = false
        settle()
        // The click was cancelled with its button, so opening the gate sends nothing.
        gate.complete(Unit)
        settle()
        assertTrue("the click ended with its button and sent nothing", events.isEmpty())
        assertNull(live.failure)
        // Drawn again, the button works.
        live.beforeCheck = null
        drawn = true
        settle()
        button("Send").performClick()
        until { events.isNotEmpty() }
    }

    @Test
    fun aButtonWhoseLabelIsNotTextIsTheFallback() {
        val live = live()
        compose.onMain { live.show("\$l = [\"a\", \"b\"]\nroot = Stack([Button(\$l)])") }
        draw(live)
        shows("Button", "fallback")
        compose.onAllNodes(isButton).assertCountEquals(0)
    }

    // Tabs

    private val twoTabs = """
        ${'$'}x = 0
        root = Tabs([TabItem("a", "Alpha", [TextContent("First content")]), TabItem("b", "Beta", [TextContent("Second content")])])
    """.trimIndent()

    @Test
    fun tabsDrawnWholeShowTheLastTabAsUpstreamsAndSwitchWhenPicked() {
        val live = live()
        compose.onMain { live.show(twoTabs) }
        draw(live)
        inBothThemes {
            tab("Alpha").assertIsDisplayed().assertIsNotSelected()
            tab("Beta").assertIsDisplayed().assertIsSelected()
            compose.onNodeWithText("Second content").assertIsDisplayed()
            compose.onNodeWithText("First content").assertDoesNotExist()
        }
        tab("Alpha").performClick()
        settle()
        tab("Alpha").assertIsSelected()
        compose.onNodeWithText("First content").assertIsDisplayed()
        compose.onNodeWithText("Second content").assertDoesNotExist()

        // A redraw (a state change) keeps the picked tab.
        compose.onMain { live.set("\$x", kotlinx.serialization.json.JsonPrimitive(1)) }
        settle()
        tab("Alpha").assertIsSelected()
    }

    @Test
    fun whileStreamingTheTabBeingWrittenIsShownUntilAPersonPicksOne() {
        val live = live()
        val whole = """root = Tabs([TabItem("a", "Alpha", [TextContent("First"), TextContent("More first")]), TabItem("b", "Beta", [TextContent("Second")]), TabItem("c", "Gamma", [TextContent("Third")])])"""
        val inFirst = whole.substring(0, whole.indexOf("TextContent(\"More first\")"))
        compose.onMain { live.show(inFirst, streaming = true) }
        draw(live)
        tab("Alpha").assertIsSelected()
        compose.onNodeWithText("First").assertIsDisplayed()

        val inSecond = whole.substring(0, whole.indexOf("\"Second\")") + 4)
        compose.onMain { live.show(inSecond, streaming = true) }
        settle()
        tab("Beta").assertIsSelected()
        shows("Sec", inSecond)

        // The person picks Alpha; what arrives later doesn't move it.
        tab("Alpha").performClick()
        settle()
        compose.onMain { live.show(whole, streaming = false) }
        settle()
        tab("Alpha").assertIsSelected()
        tab("Gamma").assertIsNotSelected()
        compose.onNodeWithText("More first").assertIsDisplayed()
    }

    @Test
    fun aFormChecksOnlyTheFieldsOfTheTabShown() {
        val live = live()
        compose.onMain {
            live.show("""root = Form("f", [Tabs([TabItem("a", "Alpha", [Input("x", "", {required: true})]), TabItem("b", "Beta", [TextContent("Nothing to fill")])])], Buttons([Button("Send", @ToAssistant("sent"))]))""")
        }
        draw(live)
        // Beta is shown (upstream's rule), and its tab has no field: the click sends.
        tab("Beta").assertIsSelected()
        button("Send").performClick()
        until { events.isNotEmpty() }
        events.clear()

        // Alpha shown: its required field stops the click.
        tab("Alpha").performClick()
        settle()
        button("Send").performClick()
        until { testForms["f"]!!.fieldErrors.isNotEmpty() }
        assertEquals(mapOf("x" to "This field is required"), testForms["f"]!!.fieldErrors)
        assertTrue(events.isEmpty())

        // Back on Beta, the click sends again and clears the errors.
        tab("Beta").performClick()
        settle()
        button("Send").performClick()
        until { events.isNotEmpty() }
        assertEquals(emptyMap<String, String>(), testForms["f"]!!.fieldErrors)

        // Off the screen, nothing is recorded: every tab's fields are checked.
        val drawnButton = ((live.root!!.prop("buttons") as PropValue.ElementValue).element.prop("buttons") as PropValue.ListValue)
            .items[0].let { (it as PropValue.ElementValue).element }
        drawn = false
        settle()
        var result: ActionResult? = null
        compose.onMain { result = live.click(drawnButton, "f") }
        assertEquals(mapOf("x" to "This field is required"), result!!.fieldErrors)
    }

    @Test
    fun tabsWithNoItemsDrawNothingAndAnItemThatIsNotATabItemIsTheFallback() {
        val live = live()
        compose.onMain { live.show("root = Stack([Tabs([]), TextContent(\"after\"), Tabs([TextContent(\"odd\")])])") }
        draw(live)
        compose.onAllNodes(isTab).assertCountEquals(0)
        compose.onNodeWithText("after").assertIsDisplayed()
        compose.onNodeWithText("Tabs").assertIsDisplayed()
    }

    // Table

    private fun tableOf(rows: Int) = """
        root = Table([Col("Name", names), Col("Count", counts, "number"), Col("State", states)])
        names = [${(1..rows).joinToString { "\"name $it\"" }}]
        counts = [${(1..rows).joinToString { "$it" }}]
        states = [${(1..rows).joinToString { if (it == 2) "null" else "Tag(\"ok $it\", null, \"sm\", \"success\")" }}]
    """.trimIndent()

    @Test
    fun aTableDrawsItsHeadersAndRowsAndTellsTalkBackItIsATable() {
        val live = live()
        compose.onMain { live.show(tableOf(3)) }
        draw(live)
        inBothThemes {
            for (text in listOf("Name", "Count", "State", "name 1", "name 3", "1", "3", "ok 1", "ok 3")) {
                compose.onNodeWithText(text).assertIsDisplayed()
            }
            compose.onNodeWithText("ok 2").assertDoesNotExist()
        }
        compose.onNode(SemanticsMatcher("a table of 4 rows and 3 columns") {
            it.config.getOrNull(SemanticsProperties.CollectionInfo)?.let { info -> info.rowCount == 4 && info.columnCount == 3 } == true
        }).assertExists()
        compose.onNodeWithText("Count").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("name 3").assert(SemanticsMatcher("the cell of row 3, column 0") {
            it.config.getOrNull(SemanticsProperties.CollectionItemInfo)?.let { info -> info.rowIndex == 3 && info.columnIndex == 0 } == true
        })
        // Pages appear only past ten rows.
        compose.onNodeWithContentDescription("Next page").assertDoesNotExist()
    }

    @Test
    fun aLongTableShowsTenRowsAPageAndTurnsItsPages() {
        val live = live()
        compose.onMain { live.show(tableOf(23)) }
        draw(live)
        compose.onNodeWithText("name 10").assertIsDisplayed()
        compose.onNodeWithText("name 11").assertDoesNotExist()
        compose.onNodeWithText("1 / 3").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous page").assertIsNotEnabled()

        compose.onNodeWithContentDescription("Next page").assertIsEnabled().performClick()
        settle()
        compose.onNodeWithText("name 11").assertIsDisplayed()
        compose.onNodeWithText("name 20").assertIsDisplayed()
        compose.onNodeWithText("name 10").assertDoesNotExist()
        compose.onNodeWithText("2 / 3").assertIsDisplayed()

        compose.onNodeWithContentDescription("Next page").performClick()
        settle()
        compose.onNodeWithText("name 23").assertIsDisplayed()
        compose.onNodeWithText("3 / 3").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next page").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous page").assertIsEnabled()
    }

    @Test
    fun aStreamingTablePartlyArrivedDrawsWhatHasArrived() {
        val live = live()
        val whole = "root = Table([Col(\"Name\", [\"Ada\", \"Grace\"]), Col(\"Lang\", [\"Analytical\", \"COBOL\"])])"
        val prefixes = (whole.indexOf("Col") until whole.length step 3).map { whole.substring(0, it) }
        compose.onMain { live.show(prefixes.first(), streaming = true) }
        draw(live)
        for (prefix in prefixes) {
            compose.onMain { live.show(prefix, streaming = true) }
            settle()
            if (prefix.contains("\"Grace\"")) compose.onNodeWithText("Grace").assertIsDisplayed()
            compose.onNodeWithText("Table").assertDoesNotExist()
        }
        // Midway: the first column whole, the second's header and part of its data.
        val midway = whole.substring(0, whole.indexOf("\"COBOL\""))
        compose.onMain { live.show(midway, streaming = true) }
        settle()
        compose.onNodeWithText("Ada").assertIsDisplayed()
        shows("Lang", midway)
        compose.onNodeWithText("Analytical").assertIsDisplayed()
        compose.onNodeWithText("COBOL").assertDoesNotExist()

        compose.onMain { live.show(whole, streaming = false) }
        settle()
        compose.onNodeWithText("COBOL").assertIsDisplayed()
    }

    @Test
    fun aTableWiderThanTheScreenScrollsSidewaysAndNothingIsCut() {
        val live = live()
        val wide = "x".repeat(400)
        compose.onMain { live.show("root = Table([Col(\"A\", [\"$wide\"]), Col(\"Last\", [\"end\"])])") }
        draw(live)
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)).assertExists()
        compose.onNode(hasText(wide)).assertExists()
        compose.onNode(hasText("end")).assertExists()
        // On one line, as wide as its text: wider than the screen, not cut to it.
        val cell = compose.onNode(hasText(wide)).fetchSemanticsNode().size.width
        val screen = compose.onRoot().fetchSemanticsNode().size.width
        assertTrue("the cell ($cell px) is wider than the screen ($screen px)", cell > screen)
    }
}
