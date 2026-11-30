package dev.openui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.swipe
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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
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

private typealias RangeKey = androidx.compose.ui.semantics.SemanticsPropertyKey<androidx.compose.ui.semantics.ScrollAxisRange>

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
    fun aDoubleTapWhileTheFirstClickIsCheckingSendsOnce() {
        // Disabled until its own click returns (README, a difference from
        // upstream): the second tap of a double tap lands while the first
        // tap's form check runs, and does nothing.
        val live = live()
        val gate = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        var checks = 0
        live.beforeCheck = {
            checks++
            checking.complete(Unit)
            gate.await()
        }
        compose.onMain { live.show("root = Form(\"f\", [Input(\"name\", \"Ada\", {required: true})], Buttons([Button(\"Send\", @ToAssistant(\"sent\"))]))") }
        draw(live)
        button("Send").assertIsEnabled().performTouchInput { doubleClick() }
        until { checking.isCompleted }
        button("Send").assertIsNotEnabled()
        gate.complete(Unit)
        until { events.isNotEmpty() }
        button("Send").assertIsEnabled()
        assertEquals("one tap was checked", 1, checks)
        assertEquals("one tap was sent", 1, events.size)
        assertEquals("sent", events.single().humanFriendlyMessage)
    }

    @Test
    fun aButtonDrawnWithNoLiveProgramIsEnabledAndATapDoesNothing() {
        // As OpenUINative's: enabled (`live?.acceptsInteractions ?? true`),
        // and its action returns with no live program.
        val live = live()
        compose.onMain {
            live.show("\$n = 0\nroot = Buttons([Button(\"Send\", @ToAssistant(\"go\")), Button(\"Add\", Action([@Set(\$n, \$n + 1)]), \"secondary\")])")
        }
        val element = live.root!!
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(element) } } }
        settle()
        button("Send").assertIsDisplayed().assertIsEnabled().performClick()
        button("Add").assertIsEnabled().performClick()
        settle()
        assertTrue("nothing was sent and no host event reached the app", events.isEmpty())
        assertNull("no failure is kept", live.failure)
        assertEquals("the live program's state is untouched", "0", live.value("\$n").toString())
        button("Send").assertIsEnabled()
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

    /**
     * The program of #263's browser check (react-ui 0.18.1 in headless Chrome
     * 158 and Firefox 159, issue #312), one statement a line: each TabItem's
     * content is a list of references, empty (`"[]"`) until they arrive.
     */
    private val tabsByLine = listOf(
        "root = Tabs([tabA, tabB, tabC])",
        "tabA = TabItem(\"a\", \"Alpha\", [a1])",
        "a1 = TextContent(\"First\")",
        "tabB = TabItem(\"b\", \"Beta\", [b1, b2])",
        "b1 = TextContent(\"Second\")",
        "b2 = TextContent(\"More second\")",
        "tabC = TabItem(\"c\", \"Gamma\", [c1])",
        "c1 = TextContent(\"Third\")",
    )

    private fun linesUpTo(count: Int) = tabsByLine.take(count).joinToString("\n") + "\n"

    /** Exactly one tab is selected, [label]; or with null, no tab is drawn. */
    private fun selectedIs(label: String?, context: String) {
        val tabs = compose.onAllNodes(isTab).fetchSemanticsNodes()
        val selected = tabs.filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
            .map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }
        if (label == null) {
            assertEquals("no tab is drawn $context", 0, tabs.size)
        } else {
            assertEquals("the tab selected $context", listOf(label), selected)
        }
    }

    @Test
    fun browserCaseADrawnWholeAtOnceShowsTheLastTab() {
        val live = live()
        compose.onMain { live.show(linesUpTo(tabsByLine.size)) }
        draw(live)
        selectedIs("Gamma", "drawn whole")
        compose.onNodeWithText("Third").assertIsDisplayed()
        compose.onNodeWithText("First").assertDoesNotExist()
        compose.onNodeWithText("Second").assertDoesNotExist()
    }

    @Test
    fun browserCaseBStreamedByLineATabIsSelectedOnTheLineThatAddsIt() {
        // Measured: no tabs, then Alpha from the tabA line, Beta from the
        // tabB line, Gamma from the tabC line, ending on Gamma; each selected
        // before its content arrives, with an empty panel.
        val expected = listOf(null, "Alpha", "Alpha", "Beta", "Beta", "Beta", "Gamma", "Gamma")
        val live = live()
        compose.onMain { live.show(linesUpTo(1), streaming = true) }
        draw(live)
        for (count in 1..tabsByLine.size) {
            compose.onMain { live.show(linesUpTo(count), streaming = true) }
            settle()
            selectedIs(expected[count - 1], "after line $count")
        }
        // On the line that adds a tab, its panel is empty and the last tab's content is gone.
        for ((count, gone) in listOf(4 to "First", 7 to "Second")) {
            compose.onMain { live.show(linesUpTo(count), streaming = true) }
            settle()
            compose.onNodeWithText(gone).assertDoesNotExist()
            compose.onAllNodes(hasText("Second") or hasText("Third")).assertCountEquals(0)
        }
        compose.onMain { live.show(linesUpTo(tabsByLine.size), streaming = false) }
        settle()
        selectedIs("Gamma", "once whole")
        compose.onNodeWithText("Third").assertIsDisplayed()
    }

    @Test
    fun browserCaseCAPersonsPickStaysWhileOtherTabsGrow() {
        // Measured: Beta before the pick, Alpha after the person picks it,
        // staying on Alpha while Beta and Gamma grow.
        val live = live()
        compose.onMain { live.show(linesUpTo(5), streaming = true) }
        draw(live)
        selectedIs("Beta", "before the pick")
        tab("Alpha").performClick()
        settle()
        selectedIs("Alpha", "after the pick")
        for (count in 6..tabsByLine.size) {
            compose.onMain { live.show(linesUpTo(count), streaming = true) }
            settle()
            selectedIs("Alpha", "after line $count")
        }
        compose.onMain { live.show(linesUpTo(tabsByLine.size), streaming = false) }
        settle()
        selectedIs("Alpha", "once whole")
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.onNodeWithText("More second").assertDoesNotExist()
    }

    private fun tabsAt(before: List<String>, tabs: String) = """
        root = Stack([${(before.map { "TextContent(\"$it\")" } + "t").joinToString()}])
        t = Tabs([$tabs])
    """.trimIndent()

    private val alpha = "TabItem(\"a\", \"Alpha\", [TextContent(\"A text\")])"
    private val beta = "TabItem(\"b\", \"Beta\", [TextContent(\"B text\")])"
    private val gamma = "TabItem(\"c\", \"Gamma\", [TextContent(\"C text\")])"

    @Test
    fun aNewProgramKeepsTheTabsStateAtTheSamePathAndATabsAtAnotherPathStartsAfresh() {
        // Upstream's state belongs to the Tabs' place in the React tree
        // (react-lang keys a list's items by index): a new program with the
        // Tabs at the same place keeps its pick; at another place it is a new
        // Tabs, which, drawn whole, shows its last tab.
        val live = live()
        compose.onMain { live.show(tabsAt(listOf("top"), "$alpha, $beta, $gamma")) }
        draw(live)
        selectedIs("Gamma", "drawn whole")
        tab("Alpha").performClick()
        settle()

        // The same shape, a new program: the pick stays.
        compose.onMain { live.show(tabsAt(listOf("top"), "$alpha, $beta, $gamma")) }
        settle()
        selectedIs("Alpha", "after the same program again")

        // A tab not picked is removed: the pick stays.
        compose.onMain { live.show(tabsAt(listOf("top"), "$alpha, $gamma")) }
        settle()
        selectedIs("Alpha", "after Beta is removed")
        compose.onNodeWithText("A text").assertIsDisplayed()

        // The Tabs moves (an item is put before it): a new Tabs, the last tab shown.
        compose.onMain { live.show(tabsAt(listOf("top", "inserted"), "$alpha, $beta, $gamma")) }
        settle()
        selectedIs("Gamma", "after the Tabs moved")
        compose.onNodeWithText("C text").assertIsDisplayed()
    }

    @Test
    fun aPickedTabThatIsRemovedLeavesNoTabShownUntilAPersonPicksOne() {
        // Upstream keeps the picked value; Radix shows no trigger selected and
        // no panel for a value no tab has, and nothing picks another tab.
        val live = live()
        compose.onMain { live.show(tabsAt(listOf("top"), "$alpha, $beta, $gamma")) }
        draw(live)
        tab("Alpha").performClick()
        settle()
        compose.onMain { live.show(tabsAt(listOf("top"), "$beta, $gamma")) }
        settle()
        compose.onAllNodes(isTab).assertCountEquals(2)
        tab("Beta").assertIsNotSelected()
        tab("Gamma").assertIsNotSelected()
        compose.onAllNodes(hasText("A text") or hasText("B text") or hasText("C text")).assertCountEquals(0)
        tab("Beta").performClick()
        settle()
        selectedIs("Beta", "after picking Beta")
        compose.onNodeWithText("B text").assertIsDisplayed()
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

    @Test
    fun aTablesPageStaysAtTheSamePathAndStartsAfreshAtAnother() {
        val rows = (1..15).joinToString { "\"row $it\"" }
        fun at(before: String) = "root = Stack([${before}tbl])\ntbl = Table([Col(\"N\", [$rows])])"
        val live = live()
        compose.onMain { live.show(at("")) }
        draw(live)
        compose.onNodeWithContentDescription("Next page").performClick()
        settle()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onMain { live.show(at("")) }
        settle()
        compose.onNodeWithText("2 / 2").assertIsDisplayed()
        compose.onMain { live.show(at("TextContent(\"moved\"), ")) }
        settle()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithText("row 1").assertIsDisplayed()
    }

    /** A text node's own bounds, not clipped (the table scrolls sideways and its box clips). */
    private fun unclipped(text: String) =
        compose.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()

    /** The node of the Card holding the text [text] (a Card is one traversal group for TalkBack). */
    private fun cardAround(text: String): Rect {
        var node = compose.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
        while (node.config.getOrNull(SemanticsProperties.IsTraversalGroup) != true) node = node.parent ?: error("no Card around $text")
        return node.unclippedBoundsInRoot()
    }

    private fun Rect.holds(inner: Rect) = left <= inner.left + 0.5f && top <= inner.top + 0.5f && right >= inner.right - 0.5f && bottom >= inner.bottom - 0.5f

    /** The part of [area] that is on the screen. */
    private fun onScreen(area: Rect): Rect {
        val root = compose.onRoot().fetchSemanticsNode().size
        return area.intersect(Rect(0f, 0f, root.width.toFloat(), root.height.toFloat()))
    }

    @Test
    fun aCardAndALongTextInATableCellAreDrawnWholeAtTheirOwnWidth() {
        // A cell is measured at an unbounded width (its column is as wide as
        // its widest cell), so under #262's rule nothing in it spills: a Card
        // is as wide as its content, a text up to 4,096 units stays on one
        // line, and the next column starts after them.
        val long = (1..60).joinToString(" ") { "w$it" } + " last"
        val live = live()
        compose.onMain {
            live.show("root = Table([Col(\"Cards\", [Card([TextContent(\"inside a card\")]), Card([TextContent(\"$long\")])]), Col(\"After\", [\"end 1\", \"end 2\"])])")
        }
        draw(live)
        val short = unclipped("inside a card")
        val text = unclipped(long)
        val shortCard = cardAround("inside a card")
        val longCard = cardAround(long)
        val screen = compose.onRoot().fetchSemanticsNode().size.width
        assertTrue("the short Card holds its text: $shortCard, $short", shortCard.holds(short))
        assertTrue("the long Card holds its text: $longCard, $text", longCard.holds(text))
        assertEquals("the long text is on one line, as tall as the short one", short.height, text.height, 0.5f)
        assertTrue("the long text is wider than the screen (${text.width} px > $screen px), not cut to it", text.width > screen)
        // Each Card is as wide as its own content, not stretched to its column
        // as upstream's block in a `<td>` is (README, a difference).
        assertTrue("the short Card is narrower than the long one: $shortCard, $longCard", shortCard.width < longCard.width)
        val end = unclipped("end 1")
        assertTrue("the next column starts after the Cards: $end, $longCard", end.left >= longCard.right)
        assertTrue("the short Card's text has ink", compose.inkIn(onScreen(short)) > 0)
        assertTrue("the long text's start has ink", compose.inkIn(onScreen(text)) > 0)

        // Scrolled to the end, the end of the long text is drawn too.
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(1_000_000f, 0f) }
        settle()
        val scrolled = unclipped(long)
        val tail = onScreen(Rect(scrolled.right - 40f, scrolled.top, scrolled.right, scrolled.bottom))
        assertTrue("the long text's end is on the screen: $scrolled", tail.width > 0f)
        assertTrue("the long text's end has ink: $tail", compose.inkIn(tail) > 0)
        compose.onNodeWithText("end 2").assertIsDisplayed()
    }

    @Test
    fun aTextLongerThan4096UnitsInACardInATableCellWrapsAtTheWindowsWidthInsideTheCard() {
        // Longer than a Material Text is laid out on one line: laid out off
        // the main thread (LongText), which at an unbounded width wraps at
        // the window's width, as a long text cell does; the Card holds it all.
        val long = (1..900).joinToString(" ") { "w$it" }
        assertTrue(long.length > longTextFrom)
        val live = live()
        compose.onMain { live.show("root = Table([Col(\"Cards\", [Card([TextContent(\"$long\")])]), Col(\"After\", [\"end\"])])") }
        draw(live)
        until { compose.onAllNodes(hasWholeText(long), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val text = compose.onNode(hasWholeText(long), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
        var node = compose.onNode(hasWholeText(long), useUnmergedTree = true).fetchSemanticsNode()
        while (node.config.getOrNull(SemanticsProperties.IsTraversalGroup) != true) node = node.parent ?: error("no Card")
        val card = node.unclippedBoundsInRoot()
        val window = compose.onRoot().fetchSemanticsNode().size
        assertTrue("the Card holds the text: $card, $text", card.holds(text))
        assertTrue("the text wraps at the window's width (${text.width} <= ${window.width})", text.width <= window.width + 0.5f && text.width > window.width / 2f)
        assertTrue("the text is many lines tall: $text", text.height > 10 * unclipped("Cards").height)
        assertTrue("the next column starts after the Card", unclipped("end").left >= card.right)
        assertTrue("the text's start has ink", compose.inkIn(onScreen(text)) > 0)
    }

    @Test
    fun aTabsInARowBesideAWideSiblingKeepsItsPanelAtItsMinimumAndItsStripScrollsSideways() {
        // Upstream's Tabs (react-ui 0.18.1 tabs.css): a flex column whose
        // minimum is its shown panel's; only the tab list scrolls sideways.
        // Beside a sibling that wants all the room, in a row that doesn't
        // wrap, the shown panel's longest word keeps its width, and the
        // strip, wider than the Tabs, scrolls to its last tab.
        val live = live()
        val sibling = (1..40).joinToString(" ") { "word" }
        compose.onMain {
            live.show(
                "root = Stack([Tabs([TabItem(\"a\", \"The first tab with a long label\", [TextContent(\"alpha\")]), " +
                    "TabItem(\"b\", \"The second tab with a long label\", [TextContent(\"Incomprehensibilities\")])]), " +
                    "TextContent(\"$sibling\")], \"row\")",
            )
        }
        draw(live)
        val word = compose.onNode(hasText("Incomprehensibilities"), useUnmergedTree = true).fetchSemanticsNode()
        val layout = textLayoutOf(word)
        val box = word.unclippedBoundsInRoot()
        val min = kotlin.math.ceil(layout.multiParagraph.minIntrinsicWidth)
        assertTrue("the shown panel's word keeps its minimum width: ${box.width} >= $min", box.width >= min - 0.5f)
        assertEquals("the word is on one line", 1, layout.lineCount)
        val scheme = lightColorScheme(error = errorColour)
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        assertGlyphInk("the shown panel's word", bitmap, glyphsOf(word), scheme.surface, scheme.onSurface, fontPxOf(word))
        // The strip: wider than the Tabs, it scrolls sideways to its last tab.
        val strip = scrollNodes(SemanticsProperties.HorizontalScrollAxisRange).single { node ->
            generateSequence(compose.onNode(hasText("The second tab with a long label"), useUnmergedTree = true).fetchSemanticsNode()) { it.parent }.any { it.id == node.id }
        }
        val range = strip.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue()
        assertTrue("the strip scrolls sideways: $range", range > 0f)
        compose.onMain { strip.config[SemanticsActions.ScrollBy].action?.invoke(1e6f, 0f) }
        settle()
        val stripNow = scrollNodes(SemanticsProperties.HorizontalScrollAxisRange).single { it.id == strip.id }
        assertEquals("the strip is at its end", range, stripNow.config[SemanticsProperties.HorizontalScrollAxisRange].value(), 1f)
        val tab = compose.onNode(hasText("The second tab with a long label"), useUnmergedTree = true).fetchSemanticsNode()
        val view = stripNow.boundsInRoot
        val glyphs = glyphsOf(tab)
        for (glyph in glyphs) assertTrue("the last tab's '${glyph.char}' lies in the strip: ${glyph.box} in $view", view.holds(glyph.box))
        assertGlyphInk("the last tab's label", compose.onRoot().captureToImage().asAndroidBitmap(), glyphs, scheme.surface, scheme.primary, fontPxOf(tab))
    }

    // Review round 2

    @Test
    fun aFilledButtonsLabelHasInkOfItsOwnColourAndAPlantedTransparentLabelHasNone() {
        // The check ControlsScreenTest uses for "Send": pixels of the label's
        // colour (onPrimary) inside the label text's bounds, not the surface.
        val live = live()
        compose.onMain { live.show("root = Buttons([Button(\"Send\")])") }
        var plant by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface {
                    if (plant) {
                        // A planted fault: the same Material button, its label transparent.
                        Button(onClick = {}) { Text("Send", color = Color.Transparent) }
                    } else {
                        ElementView(live)
                    }
                }
            }
        }
        settle()
        val scheme = lightColorScheme()
        fun label() = compose.onNode(hasText("Send"), useUnmergedTree = true).fetchSemanticsNode()
        fun shot() = compose.onRoot().captureToImage().asAndroidBitmap()
        assertGlyphInk("the library's label", shot(), glyphsOf(label()), scheme.primary, scheme.onPrimary, fontPxOf(label()))
        plant = true
        settle()
        val bitmap = shot()
        // Its glyph boxes hold nothing but the fill: no label of any colour,
        // and the fill behind the label, in the gaps between the glyphs too.
        assertOnlyFill("a transparent label", bitmap, glyphsOf(label()), scheme.primary)
        // The plant's fill is drawn in the button's own bounds, outside the
        // label (which a fill check must not read), and not below them.
        val button = compose.onNode(hasText("Send") and isButton).fetchSemanticsNode().unclippedBoundsInRoot()
        val text = label().unclippedBoundsInRoot()
        val inside = fillShare(bitmap, button, except = text, surface = scheme.surface, fill = scheme.primary)
        val below = fillShare(bitmap, Rect(button.left, button.bottom + 1f, button.right, button.bottom + 1f + button.height), except = null, surface = scheme.surface, fill = scheme.primary)
        logInk("planted fill: ${"%.3f".format(inside)} of the button's bounds outside its label, ${"%.3f".format(below)} below ($button, label $text); " +
            "calibration: at a cutoff of 0.5 ${"%.3f".format(fillShare(bitmap, button, text, scheme.surface, scheme.primary, 0.5))}, 0.99 ${"%.3f".format(fillShare(bitmap, button, text, scheme.surface, scheme.primary, 0.99))}")
        assertTrue("the plant's fill covers its button's bounds outside the label: $inside", inside >= FILL_COVERAGE)
        assertEquals("no fill below the button's bounds", 0.0, below, 0.0)
    }

    /**
     * The share of [area]'s pixels (those in [except] left out) that are the
     * button's fill: on the line from [surface] to [fill], at least
     * [FILL_SHARE] of the way (a fill is solid; only its rounded corners
     * blend).
     */
    private fun fillShare(bitmap: android.graphics.Bitmap, area: Rect, except: Rect?, surface: Color, fill: Color, cutoff: Double = FILL_SHARE): Double {
        var pixels = 0
        var filled = 0
        for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(bitmap.width)) {
                if (except != null && x + 1 > except.left && x < except.right && y + 1 > except.top && y < except.bottom) continue
                pixels++
                val (t, off) = alongLine(bitmap.getPixel(x, y), surface.toArgb(), fill.toArgb())
                if (t >= cutoff && t <= 1 + PAST_COLOUR && off <= LINE_TOLERANCE) filled++
            }
        }
        return if (pixels == 0) 0.0 else filled.toDouble() / pixels
    }

    @Test
    fun aButtonStaysDisabledUntilItsClickReturnsWhenANewLiveProgramArrivesMidClick() {
        val first = live()
        val second = live()
        val gate = CompletableDeferred<Unit>()
        val checking = CompletableDeferred<Unit>()
        first.beforeCheck = {
            checking.complete(Unit)
            gate.await()
        }
        val form = "root = Form(\"f\", [Input(\"name\", \"Ada\", {required: true})], Buttons([Button(\"Send\", @ToAssistant(\"sent\"))]))"
        compose.onMain { first.show(form) }
        compose.onMain { second.show(form) }
        var current by mutableStateOf(first)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                CompositionLocalProvider(LocalElementDrawing provides testFormDrawing) { Surface { ElementView(current) } }
            }
        }
        settle()
        button("Send").performClick()
        until { checking.isCompleted }
        current = second
        settle()
        button("Send").assertIsNotEnabled()
        gate.complete(Unit)
        until { events.isNotEmpty() }
        button("Send").assertIsEnabled()
        assertEquals(1, events.size)
        button("Send").performClick()
        until { events.size == 2 }
    }

    /** Draws [live] with a body text whose line height is known, in [host]: a scrolling column, the screen, or a box [width] wide; right to left with [rtl]. */
    private fun drawTable(live: LiveProgram, scrolling: Boolean = false, rtl: Boolean = false, width: Dp? = null, nested: Boolean = false) {
        val typography = Typography(bodySmall = TextStyle(fontSize = 12.sp, lineHeight = tableLineSp()))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                    Surface {
                        when {
                            // A screen and a half of other content above and below the table, in one scrolling column.
                            nested -> {
                                // The window's height, as drawn (a `wm size` override included).
                                val pad = with(LocalDensity.current) { (androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height * 1.5f).toDp() }
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    Box(Modifier.fillMaxWidth().height(pad)) { Text("ABOVE", fontSize = 40.sp) }
                                    ElementView(live)
                                    Box(Modifier.fillMaxWidth().height(pad), contentAlignment = androidx.compose.ui.Alignment.BottomStart) { Text("BELOW", fontSize = 40.sp) }
                                }
                            }
                            scrolling -> Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) }
                            width != null -> Box(Modifier.width(width)) { ElementView(live) }
                            else -> ElementView(live)
                        }
                    }
                }
            }
        }
        settle()
    }

    /**
     * A body line [tableLinePx] pixels tall at any density and font scale, so
     * a text's height in pixels takes the same number of line breaks on
     * every device: 0.4 of the tallest layout is about 67,000 lines, and
     * three such texts (about 400 KB) stay inside the core's 1 MiB program
     * limit on GitHub's 160 dpi emulator, where 30 sp lines (30 px) needed
     * 1.3 MB.
     */
    private val tableLinePx = 100f

    private fun tableLineSp() = with(InstrumentationRegistry.getInstrumentation().targetContext.resources) {
        (tableLinePx / (displayMetrics.density * configuration.fontScale)).sp
    }

    /** Lines that make a body text about [share] of the tallest layout, at [tableLinePx] a line. */
    private fun linesFor(share: Double): Int = (largestLayout * share / tableLinePx).toInt()

    /** The table's body text style without its line height: what a line's glyphs are laid out in. */
    private val tableGlyphStyle = TextStyle(fontSize = 12.sp)

    private fun tableFontPx() = with(androidx.compose.ui.unit.Density(InstrumentationRegistry.getInstrumentation().targetContext)) { 12.sp.toPx() }

    private fun screenRect(): Rect {
        val root = compose.onRoot().fetchSemanticsNode().size
        return Rect(0f, 0f, root.width.toFloat(), root.height.toFloat())
    }

    /**
     * The first line ([first]) or the last of a tall cell [text] laid out by
     * the library: [word]'s glyphs, each in its own box (from the word laid
     * out in the same style) within that line's own band ([tableLinePx]
     * tall, at the text's top or bottom). Every glyph must lie wholly in
     * [view] (the screen, or the table's viewport), and each must have ink
     * of the content colour (onSurface) on the light surface: ink from a
     * neighbouring line moved into the band does not cover the word's
     * glyphs, and ink of another colour does not count.
     */
    private fun assertLineInk(what: String, text: Rect, first: Boolean, word: String, view: Rect) {
        val top = if (first) text.top else text.bottom - tableLinePx
        val glyphs = glyphsOfWord(word, tableGlyphStyle, text.left, top, top + tableLinePx)
        val shown = view.intersect(screenRect())
        for (glyph in glyphs) assertTrue("$what: '${glyph.char}' lies in view: ${glyph.box} in $shown", shown.holds(glyph.box))
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val scheme = lightColorScheme()
        assertGlyphInk(what, bitmap, glyphs, scheme.surface, scheme.onSurface, tableFontPx())
    }

    private fun scrollNodes(key: androidx.compose.ui.semantics.SemanticsPropertyKey<androidx.compose.ui.semantics.ScrollAxisRange>) =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(key)).fetchSemanticsNodes()

    private fun largestRange(key: androidx.compose.ui.semantics.SemanticsPropertyKey<androidx.compose.ui.semantics.ScrollAxisRange>): Float =
        scrollNodes(key).maxOfOrNull { it.config[key].maxValue() } ?: 0f

    /** Three long-text cells, each about 0.4 of the tallest layout: each fits, the three rows don't. */
    private fun tallTable(): Pair<LiveProgram, List<String>> {
        val lines = linesFor(0.4)
        val texts = listOf("A", "B", "C").map { "$it start" + "\n".repeat(lines) + "$it end" }
        val source = "root = Table([Col(\"Tall\", [" + texts.joinToString { "\"" + it.replace("\n", "\\n") + "\"" } + "])])"
        val live = live()
        compose.onMain { live.show(source) }
        assertTrue("inside the core's size limit", !live.sizeLimited)
        return live to texts
    }

    @Test
    fun aTableWhoseRowsAddUpPastComposesLimitScrollsItselfThroughAllOfThemInAScrollingColumn() {
        val (live, texts) = tallTable()
        drawTable(live, scrolling = true)
        until { texts.all { compose.onAllNodes(hasWholeText(it), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } }
        assertTrue("the table scrolls through more than a layout can hold: ${largestRange(SemanticsProperties.VerticalScrollAxisRange)}",
            largestRange(SemanticsProperties.VerticalScrollAxisRange) > largestLayout / 2)
        assertLineInk("the first cell's first line", whole(texts[0]), first = true, word = "A start", view = screenRect())
        // Scrolled to its end, the last cell's last line is on the screen, with ink.
        repeat(2) {
            scrollNodes(SemanticsProperties.VerticalScrollAxisRange).forEach { node ->
                compose.onMain { node.config[SemanticsActions.ScrollBy].action?.invoke(0f, 1e9f) }
            }
            settle()
        }
        assertLineInk("the last cell's last line", whole(texts[2]), first = false, word = "C end", view = screenRect())
    }

    @Test
    fun aTableWhoseRowsAddUpPastComposesLimitDrawsOnTheScreenWithNoScrollingParent() {
        val (live, texts) = tallTable()
        drawTable(live)
        until { texts.all { compose.onAllNodes(hasWholeText(it), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } }
        compose.onNodeWithText("Tall").assertIsDisplayed()
        assertLineInk("the first cell's first line", whole(texts[0]), first = true, word = "A start", view = screenRect())
    }

    @Test
    fun aTableWhoseColumnsAddUpPastComposesLimitScrollsItselfSidewaysToItsLastColumn() {
        // 200 columns of 4,096 W (about 820 KB): each column fits, together they don't.
        val last = lastWide
        val source = "root = Table([" + (1..200).joinToString { "Col(\"c$it\", [\"${if (it == 200) last else wide}\"])" } + "])"
        val live = live()
        compose.onMain { live.show(source) }
        assertTrue("inside the core's size limit", !live.sizeLimited)
        drawTable(live)
        compose.onNodeWithText("c1").assertIsDisplayed()
        val range = largestRange(SemanticsProperties.HorizontalScrollAxisRange)
        assertTrue("it scrolls sideways through more than a layout can hold: $range", range > largestLayout / 2)
        val node = scrollNodes(SemanticsProperties.HorizontalScrollAxisRange).maxBy { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() }
        compose.onMain { node.config[SemanticsActions.ScrollBy].action?.invoke(1e9f, 0f) }
        settle()
        // Its last column's text ends on the screen, with ink.
        val text = unclipped(last)
        val shown = onScreen(Rect(text.right - 60f, text.top, text.right, text.bottom))
        assertTrue("the last cell's end is on the screen: $text", shown.width > 0f)
        assertTrue("the last cell's end has ink", compose.inkIn(shown) > 0)
    }

    // A finger's drags on a table that scrolls itself (from #263's review).
    // Each fails if the grid's `scrollable` is removed: TalkBack's ScrollBy
    // would still move it, a finger would not.

    private val wide = "W".repeat(4096)
    private val firstWide = "AAAA" + wide.drop(4)
    private val lastWide = wide.dropLast(4) + "ZZZZ"

    /** 200 columns of 4,096 W, the first starting AAAA and the last ending ZZZZ. */
    private fun wideTable(): LiveProgram {
        val source = "root = Table([" + (1..200).joinToString { "Col(\"c$it\", [\"${when (it) { 1 -> firstWide; 200 -> lastWide; else -> wide }}\"])" } + "])"
        val live = live()
        compose.onMain { live.show(source) }
        assertTrue("inside the core's size limit", !live.sizeLimited)
        return live
    }

    /** The table's own scrolling node on [key]: the one that is also the table (TalkBack's collection). */
    private fun gridNode(key: RangeKey): androidx.compose.ui.semantics.SemanticsNode =
        scrollNodes(key).filter { it.config.getOrNull(SemanticsProperties.CollectionInfo) != null }.maxBy { it.config[key].maxValue() }

    private fun grid(key: RangeKey) = compose.onNode(SemanticsMatcher("the table scrolling itself") {
        it.config.getOrNull(SemanticsProperties.CollectionInfo) != null && it.config.getOrNull(key) != null
    })

    private fun scrolled(key: RangeKey) = gridNode(key).config[key].value()

    private fun rangeOf(key: RangeKey) = gridNode(key).config[key].maxValue()

    private fun whole(text: String) = compose.onNode(hasWholeText(text), useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()

    private fun inView(area: Rect, view: Rect) = onScreen(area.intersect(view))

    private fun hasInk(area: Rect) = area.width > 0f && area.height > 0f && compose.inkIn(area) > 0

    /** One finger down at [start] (from the node's size), moved [total] px in long steps along [direction], then up. */
    private fun dragFar(node: androidx.compose.ui.test.SemanticsNodeInteraction, start: (Float, Float) -> Offset, direction: Offset, total: Float) {
        node.performTouchInput {
            down(start(width.toFloat(), height.toFloat()))
            var moved = 0f
            while (moved < total) {
                moveBy(Offset(direction.x * 400_000f, direction.y * 400_000f))
                moved += 400_000f
            }
            up()
        }
        settle()
    }

    /** One finger down at [start] (fractions of the node), moved by [byHeight] of its height in small steps, held still, then up: no fling. */
    private fun dragHeld(node: androidx.compose.ui.test.SemanticsNodeInteraction, start: Offset, byHeight: Float) {
        node.performTouchInput {
            down(Offset(width * start.x, height * start.y))
            val total = height * byHeight
            val steps = 20
            repeat(steps) {
                moveBy(Offset(0f, total / steps))
                advanceEventTime(16)
            }
            advanceEventTime(300)
            up()
        }
        settle()
    }

    /** One finger down at [startY] px (the middle of the node's width), moved [byPx] in small steps, held still, then up: no fling. */
    private fun dragHeldBy(node: androidx.compose.ui.test.SemanticsNodeInteraction, startY: Float, byPx: Float) {
        node.performTouchInput {
            down(Offset(width / 2f, startY))
            val steps = 20
            repeat(steps) {
                moveBy(Offset(0f, byPx / steps))
                advanceEventTime(16)
            }
            advanceEventTime(300)
            up()
        }
        settle()
    }

    @Test
    fun aFingerDragsATallTableToItsLastAndFirstRowInAScrollingColumn() {
        val (live, texts) = tallTable()
        drawTable(live, scrolling = true)
        until { texts.all { compose.onAllNodes(hasWholeText(it), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } }
        val key = SemanticsProperties.VerticalScrollAxisRange
        val max = rangeOf(key)
        assertTrue("it scrolls itself: $max", max > largestLayout / 2)
        val h = gridNode(key).size.height.toFloat()
        // A person's swipe up by 60% of its height moves it about as far, toward its end.
        val before = scrolled(key)
        grid(key).performTouchInput { swipe(Offset(width / 2f, height * 0.8f), Offset(width / 2f, height * 0.2f), 800) }
        settle()
        val moved = scrolled(key) - before
        assertTrue("a swipe up scrolls toward the end by about the drag: $moved of ${0.6f * h}", moved > 0.3f * h && moved < 3f * h)
        grid(key).performTouchInput { swipe(Offset(width / 2f, height * 0.2f), Offset(width / 2f, height * 0.8f), 800) }
        settle()
        assertTrue("a swipe down scrolls back: ${scrolled(key)}", scrolled(key) < before + moved * 0.5f)
        // Dragged all the way: its last row's last line is drawn with ink.
        dragFar(grid(key), { w, hh -> Offset(w / 2f, hh * 0.9f) }, Offset(0f, -1f), max + 4 * h)
        assertEquals("at its end", max, scrolled(key), 1f)
        assertLineInk("the last row's last line", whole(texts[2]), first = false, word = "C end", view = gridNode(key).boundsInRoot)
        // And all the way back: its first row's first line is drawn with ink.
        dragFar(grid(key), { w, hh -> Offset(w / 2f, hh * 0.1f) }, Offset(0f, 1f), max + 4 * h)
        assertEquals("at its start", 0f, scrolled(key), 1f)
        assertLineInk("the first row's first line", whole(texts[0]), first = true, word = "A start", view = gridNode(key).boundsInRoot)
    }

    private fun aFingerDragsAWideTableToBothEnds(rtl: Boolean) {
        val live = wideTable()
        drawTable(live, rtl = rtl)
        val key = SemanticsProperties.HorizontalScrollAxisRange
        val max = rangeOf(key)
        assertTrue("it scrolls itself sideways: $max", max > largestLayout / 2)
        val w = gridNode(key).size.width.toFloat()
        // Toward the end the finger moves left in a left-to-right table, right in a right-to-left one.
        val toEnd = if (rtl) 1f else -1f
        val before = scrolled(key)
        grid(key).performTouchInput {
            val y = height / 2f
            swipe(Offset(width * (0.5f - 0.3f * toEnd), y), Offset(width * (0.5f + 0.3f * toEnd), y), 800)
        }
        settle()
        val moved = scrolled(key) - before
        assertTrue("a swipe toward the end scrolls toward it: $moved of ${0.6f * w}", moved > 0.3f * w && moved < 3f * w)
        dragFar(grid(key), { ww, hh -> Offset(if (rtl) ww * 0.1f else ww * 0.9f, hh / 2f) }, Offset(toEnd, 0f), max + 4 * w)
        assertEquals("at its end", max, scrolled(key), 1f)
        // The last column's outer edge (right in a left-to-right table, left in a right-to-left one), drawn with ink.
        val text = whole(lastWide)
        val edge = if (rtl) Rect(text.left, text.top, text.left + 60f, text.bottom) else Rect(text.right - 60f, text.top, text.right, text.bottom)
        assertTrue("the last column's end is drawn with ink: $text", hasInk(inView(edge, gridNode(key).boundsInRoot)))
        dragFar(grid(key), { ww, hh -> Offset(if (rtl) ww * 0.9f else ww * 0.1f, hh / 2f) }, Offset(-toEnd, 0f), max + 4 * w)
        assertEquals("at its start", 0f, scrolled(key), 1f)
        val first = whole(firstWide)
        val start = if (rtl) Rect(first.right - 60f, first.top, first.right, first.bottom) else Rect(first.left, first.top, first.left + 60f, first.bottom)
        assertTrue("the first column's start is drawn with ink: $first", hasInk(inView(start, gridNode(key).boundsInRoot)))
        if (rtl) assertTrue("right to left, the first column is at the right: $first", first.right > w / 2)
    }

    @Test
    fun aFingerDragsAWideTableToItsLastAndFirstColumnLeftToRight() = aFingerDragsAWideTableToBothEnds(rtl = false)

    @Test
    fun aFingerDragsAWideTableToItsLastAndFirstColumnRightToLeft() = aFingerDragsAWideTableToBothEnds(rtl = true)

    @Test
    fun aFingerDragOnATallTableInsideAScrollingColumnScrollsTheTableThenTheColumn() {
        val (live, texts) = tallTable()
        drawTable(live, nested = true)
        until { texts.all { compose.onAllNodes(hasWholeText(it), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } }
        val key = SemanticsProperties.VerticalScrollAxisRange
        val column = { scrollNodes(key).first { it.config.getOrNull(SemanticsProperties.CollectionInfo) == null } }
        fun columnAt() = column().config[key].value()
        fun columnMax() = column().config[key].maxValue()
        val screenH = compose.onRoot().fetchSemanticsNode().size.height.toFloat()
        assertTrue("ABOVE has ink at first", hasInk(onScreen(compose.onNode(hasText("ABOVE")).fetchSemanticsNode().boundsInRoot)))
        // Drags on ABOVE scroll the column until the table's top is in the
        // screen's top fifth. Each starts on ABOVE, above the table's top: a
        // drag that starts on the table scrolls the table, not the column
        // (at 320x640 a drag from a fixed 0.85 of the screen landed on the
        // table once its top passed 0.85, and the column stopped there, a
        // test fault, not the library's). Each ends held still, so no fling
        // carries the column on, and each must move the column.
        var drags = 0
        while (gridNode(key).unclippedBoundsInRoot().top > screenH * 0.2f) {
            assertTrue("the table reaches the top of the screen in a few drags", drags++ < 10)
            val top = gridNode(key).unclippedBoundsInRoot().top
            val start = minOf(screenH * 0.85f, top - screenH * 0.05f)
            val by = minOf(top - screenH * 0.15f, start - screenH * 0.02f)
            val before = columnAt()
            dragHeldBy(compose.onRoot(), start, -by)
            assertTrue("a drag on ABOVE moves the column: ${columnAt() - before} of $by", columnAt() - before > by * 0.5f)
        }
        logInk("nested table: $drags drags on ABOVE brought the table to the top (screen $screenH px)")
        // A drag on the table scrolls the table first.
        val t0 = scrolled(key)
        dragHeld(compose.onRoot(), Offset(0.5f, 0.8f), -0.5f)
        assertTrue("the table scrolls first: ${scrolled(key) - t0}", scrolled(key) - t0 > 0f)
        // Dragged on far past the table's end: then the column scrolls to BELOW.
        dragFar(compose.onRoot(), { w, hh -> Offset(w / 2f, hh * 0.9f) }, Offset(0f, -1f), rangeOf(key) + 6 * screenH)
        assertEquals("the table at its end", rangeOf(key), scrolled(key), 1f)
        assertEquals("the column at its end", columnMax(), columnAt(), 1f)
        assertTrue("BELOW has ink", hasInk(onScreen(compose.onNode(hasText("BELOW")).fetchSemanticsNode().boundsInRoot)))
        // Drags down on BELOW bring the table's bottom back: its last line is
        // drawn. Each starts at 0.6 of the screen, below the table's bottom
        // (under half the screen while the loop runs), so on BELOW, and must
        // move the column; about four are needed at either size (the table's
        // bottom starts a screen and a half above BELOW's end).
        var tries = 0
        while (gridNode(key).unclippedBoundsInRoot().bottom < screenH * 0.5f) {
            assertTrue("the table's bottom comes back within 20 drags", tries++ < 20)
            val before = columnAt()
            dragHeld(compose.onRoot(), Offset(0.5f, 0.6f), 0.3f)
            assertTrue("a drag on BELOW moves the column: ${before - columnAt()}", before - columnAt() > screenH * 0.15f)
        }
        logInk("nested table: $tries drags on BELOW brought the table's bottom back (screen $screenH px)")
        assertLineInk("the nested table's last line", whole(texts[2]), first = false, word = "C end", view = gridNode(key).boundsInRoot)
        // A long drag down: the table back to its start, then the column to ABOVE.
        dragFar(compose.onRoot(), { w, hh -> Offset(w / 2f, hh * 0.1f) }, Offset(0f, 1f), rangeOf(key) + 6 * screenH)
        assertEquals("the table at its start", 0f, scrolled(key), 1f)
        assertEquals("the column at its start", 0f, columnAt(), 1f)
        assertTrue("ABOVE has ink again", hasInk(onScreen(compose.onNode(hasText("ABOVE")).fetchSemanticsNode().boundsInRoot)))
    }

    @Test
    fun aRightToLeftTableMirrorsItsColumnsAsABrowsersTableDoes() {
        val live = live()
        compose.onMain { live.show("root = Table([Col(\"First\", [\"one\"]), Col(\"Second\", [\"two\"])])") }
        var rtl by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
            }
        }
        settle()
        assertTrue("left to right, First is left of Second", unclipped("First").right <= unclipped("Second").left)
        assertTrue(unclipped("one").right <= unclipped("two").left)
        rtl = true
        settle()
        assertTrue("right to left, First is right of Second", unclipped("First").left >= unclipped("Second").right)
        assertTrue(unclipped("one").left >= unclipped("two").right)
        assertTrue("its cells have ink", compose.inkIn(onScreen(unclipped("one"))) > 0 && compose.inkIn(onScreen(unclipped("two"))) > 0)
    }

    /**
     * A Card and a long text in a table 160 dp wide, left to right and right
     * to left: the text is wider than the table and, scrolled sideways, both
     * its ends are on the screen with ink at some scroll; nothing is cut.
     */
    private fun narrowColumn(rtl: Boolean) {
        val long = (1..60).joinToString(" ") { "w$it" } + " last"
        val live = live()
        compose.onMain {
            live.show("root = Table([Col(\"Cards\", [Card([TextContent(\"inside a card\")]), Card([TextContent(\"$long\")])]), Col(\"After\", [\"end 1\", \"end 2\"])])")
        }
        drawTable(live, rtl = rtl, width = 160.dp)
        val scroller = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        val view = scroller.fetchSemanticsNode().boundsInRoot
        var leftEnd = false
        var rightEnd = false
        var endCell = false
        for (by in listOf(0f, 1e6f, -1e6f, 1e6f)) {
            if (by != 0f) {
                scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it(by, 0f) }
                settle()
            }
            val text = unclipped(long)
            assertTrue("the text is wider than the table: $text, $view", text.width > view.width)
            assertTrue("the Card holds its text", cardAround(long).holds(text))
            val left = Rect(text.left, text.top, text.left + 30f, text.bottom).intersect(view)
            val right = Rect(text.right - 30f, text.top, text.right, text.bottom).intersect(view)
            if (left.width > 0f && compose.inkIn(left) > 0) leftEnd = true
            if (right.width > 0f && compose.inkIn(right) > 0) rightEnd = true
            if (unclipped("end 1").intersect(view).width > 0f && compose.inkIn(unclipped("end 1").intersect(view)) > 0) endCell = true
        }
        assertTrue("the text's left end is drawn at some scroll", leftEnd)
        assertTrue("the text's right end is drawn at some scroll", rightEnd)
        assertTrue("the next column is drawn at some scroll", endCell)
    }

    @Test
    fun aCardAndALongTextInANarrowTableScrollToBothEndsLeftToRight() = narrowColumn(rtl = false)

    @Test
    fun aCardAndALongTextInANarrowTableScrollToBothEndsRightToLeft() = narrowColumn(rtl = true)
}
