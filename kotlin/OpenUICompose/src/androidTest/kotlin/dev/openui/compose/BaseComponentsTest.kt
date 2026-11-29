package dev.openui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.compose.ui.unit.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The drawn screen seam for the base layout and text components: programs
 * evaluated by the core on the device, drawn by `ElementView` under the
 * Compose test rule, checked through the semantics tree (what text, which
 * role, what TalkBack is told, where one thing sits beside another), in a
 * light and a dark Material theme and a typography the test sets itself,
 * with the frame clock driven by the test.
 */
@RunWith(AndroidJUnit4::class)
class BaseComponentsTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    /** Sizes no default theme has, so a drawing must take each from the theme. */
    private val typography = Typography(
        bodyLarge = TextStyle(fontSize = 23.sp, lineHeight = 30.sp),
        titleMedium = TextStyle(fontSize = 27.sp, lineHeight = 34.sp),
        titleLarge = TextStyle(fontSize = 31.sp, lineHeight = 38.sp),
        labelSmall = TextStyle(fontSize = 9.sp, lineHeight = 12.sp),
    )

    private val report = """
        root = Card([header, row, warn, failed, tags])
        header = CardHeader("Weekly report", "Updated today")
        row = Stack([TextContent("Left"), TextContent("Right", "large")], "row")
        warn = Callout("warning", "Heads up", "Check the totals")
        failed = Callout("error", "Failed", "Nothing was saved")
        tags = Stack([Tag("New", null, "sm", "success"), Tag("Plain")], "row", "s", "start", "start", true)
    """.trimIndent()

    private fun live(program: String, components: List<DefinedComponent> = layoutComponents()): LiveProgram {
        val live = LiveProgram(createLibrary(components)).also(shown::add)
        runBlocking { live.show(program) }
        return live
    }

    private fun draw(live: LiveProgram, colors: ColorScheme = lightColorScheme(), drawing: ElementDrawing = ElementDrawing()) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = colors, typography = typography) {
                CompositionLocalProvider(LocalElementDrawing provides drawing) {
                    Surface { ElementView(live) }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    private fun SemanticsNodeInteraction.laidOutStyle(): TextStyle {
        val layouts = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
        assertEquals(true, action?.invoke(layouts))
        return layouts.single().layoutInput.style
    }

    private fun fontSizeOf(text: String): TextUnit = compose.onNodeWithText(text, useUnmergedTree = true).laidOutStyle().fontSize

    private fun state(description: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)

    @Test
    fun aTextCalloutWithNoTextIsDrawnEmptyAndOneStillArrivingIsNeverTheFallback() {
        // Every prop of TextCallout is optional: complete and valid, it is an
        // empty callout upstream (TextCallout.tsx), not the labelled box.
        val program = "root = Stack([TextCallout(\"info\"), TextCallout(\"danger\", \"Stopped\"), TextCallout()])"
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        draw(live)
        var drewArriving = false
        for (end in 1..program.length) {
            compose.onMain { live.show(program.substring(0, end), streaming = true) }
            live.root ?: continue
            for (name in listOf("Stack", "TextCallout")) compose.onNodeWithText(name).assertDoesNotExist()
            if (compose.onAllNodes(state("Info")).fetchSemanticsNodes().isNotEmpty()) drewArriving = true
        }
        assertTrue("a callout still arriving was drawn as one", drewArriving)
        compose.onMain { live.show(program, streaming = false) }
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        assertFalse(live.root!!.partial)
        compose.onNodeWithText("TextCallout").assertDoesNotExist()
        compose.onNode(state("Info")).assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
        compose.onNode(hasText("Stopped")).assert(state("Danger"))
    }

    /**
     * An empty title or description draws no empty line: upstream shows each
     * only when it is truthy (`title && ...`), and an empty string is not.
     * TalkBack's text for each callout and header is its texts, none empty.
     */
    @Test
    fun anEmptyTitleOrDescriptionIsLeftOutAsUpstreamLeavesItOut() {
        val live = live("""
            root = Stack([Callout("info", "", "Only the body"), TextCallout("success", "", "Body two"), TextCallout("danger", "Title only", ""), CardHeader("Header", "")])
        """.trimIndent())
        draw(live)
        fun texts(matcher: SemanticsMatcher) = compose.onNode(matcher).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertEquals(listOf("Only the body"), texts(state("Info")))
        assertEquals(listOf("Body two"), texts(state("Success")))
        assertEquals(listOf("Title only"), texts(state("Danger")))
        assertTrue(
            "no empty text is drawn anywhere",
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config[SemanticsProperties.Text] }.none { it.text.isEmpty() },
        )
    }

    /**
     * Upstream's tag is one line, never wider than it is given, its label
     * cut with an ellipsis (`max-width: 100%; overflow: hidden`, a nowrap
     * label with `text-overflow: ellipsis`, tag.css): in a narrow column a
     * long label stays one line as tall as a short one's, inside the column,
     * and TalkBack still has the whole label.
     */
    @Test
    fun aTagIsOneLineNoWiderThanItIsGivenWithTheWholeLabelForTalkBack() {
        val label = "label ".repeat(40).trim()
        val live = live("root = Stack([Tag(\"$label\"), Tag(\"short\")], \"column\", \"m\", \"start\")")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = typography) {
                Surface { Box(Modifier.width(120.dp).testTag("narrow")) { ElementView(live) } }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val column = compose.onNodeWithTag("narrow").getUnclippedBoundsInRoot()
        val long = compose.onNode(hasText(label)).getUnclippedBoundsInRoot()
        val short = compose.onNode(hasText("short")).getUnclippedBoundsInRoot()
        assertTrue("inside the column: $long in $column", long.right <= column.right)
        assertEquals("one line, as tall as a short tag", short.height.value, long.height.value, 0.5f)
    }

    @Test
    fun aCalloutsVariantIsDrawnAsUpstreamMapsIt() {
        // error draws as warning; an unknown word or none as info.
        val live = live("\$v = \"error\"\nroot = Callout(\$v, \"Status\", \"Body\")")
        draw(live)
        compose.onNode(hasText("Status")).assert(state("Warning"))
        for ((word, look) in listOf("glass" to "Info", "neutral" to null, "success" to "Success", "info" to "Info")) {
            compose.onMain { live.set("\$v", JsonPrimitive(word)) }
            val node = compose.onNode(hasText("Status"))
            if (look == null) node.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)) else node.assert(state(look))
        }
    }

    @Test
    fun aWrappingStackTurnsBetweenIntoStartAndAWrappingCardDoesNot() {
        val live = live("""
            root = Stack([s, c])
            s = Stack([TextContent("s1"), TextContent("s2")], "row", "s", "start", "between", true)
            c = Card([TextContent("c1"), TextContent("c2")], "card", "row", "s", "start", "between", true)
        """.trimIndent())
        draw(live)
        fun bounds(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val s1 = bounds("s1")
        val s2 = bounds("s2")
        // The stack's second item follows the first, a gap apart.
        assertTrue("$s1 then $s2", s2.left >= s1.right && s2.left - s1.right < 20.dp)
        val c1 = bounds("c1")
        val c2 = bounds("c2")
        // The card's is pushed to the far side.
        assertTrue("$c1 then $c2", c2.left - c1.right > 100.dp)
    }

    @Test
    fun inARowATagKeepsItsOwnWidthAndCardsShareTheRest() {
        val live = live("""
            root = Stack([r, k])
            r = Stack([Tag("Tagged"), TextContent("Beside")], "row")
            k = Stack([Card([TextContent("One")]), Tag("Mid"), Card([TextContent("Two")])], "row")
        """.trimIndent())
        draw(live)
        fun bounds(text: String) = compose.onNode(hasText(text)).getUnclippedBoundsInRoot()
        val row = compose.onRoot().getUnclippedBoundsInRoot()
        val tag = bounds("Tagged")
        assertTrue("a compact tag: $tag in $row", tag.width < row.width / 4)
        val beside = compose.onNodeWithText("Beside", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(beside.left >= tag.right)
        // Two cards share what the tag leaves, equally.
        val one = compose.onNodeWithText("One", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val two = compose.onNodeWithText("Two", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val mid = bounds("Mid")
        assertTrue("$one, $mid, $two", one.right <= mid.left && mid.right <= two.left && mid.width < row.width / 4)
    }

    /**
     * The colour of the card's surface IS what is tested here (how far down
     * it is drawn), so this reads pixels: in a row, which stretches its items
     * by default as upstream's does, a short card's surface reaches as far
     * down as the tall card beside it.
     */
    @Test
    fun aRowStretchesAShortCardsSurfaceToTheTallestItem() {
        val surface = androidx.compose.ui.graphics.Color(0xFF00C853)
        val live = live("root = Stack([Card([TextContent(\"short\")], \"sunk\"), Card([TextContent(\"tall\"), TextContent(\"tall\"), TextContent(\"tall\"), TextContent(\"end\")], \"sunk\")], \"row\")")
        draw(live, lightColorScheme(surfaceContainerHighest = surface))
        val short = compose.onNodeWithText("short", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val end = compose.onNodeWithText("end", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val density = compose.density.density
        val x = ((short.left + short.right) / 2).value * density
        // Level with the tall card's last line, well below the short card's text.
        val y = ((end.top + end.bottom) / 2).value * density
        assertTrue("well below the short text", y > short.bottom.value * density + 40)
        assertEquals(surface, pixels[x.toInt(), y.toInt()])
    }

    @Test
    fun theLayoutComponentsAreDrawnInTheLightTheme() = drawsTheReport(lightColorScheme())

    @Test
    fun theLayoutComponentsAreDrawnInTheDarkTheme() = drawsTheReport(darkColorScheme())

    private fun drawsTheReport(colors: ColorScheme) {
        assertNotEquals(lightColorScheme().onErrorContainer, darkColorScheme().onErrorContainer)
        val live = live(report)
        assertEquals("Card", live.root?.typeName)
        assertTrue(live.validationErrors.toString(), live.validationErrors.isEmpty())
        draw(live, colors)

        for (text in listOf("Weekly report", "Updated today", "Left", "Right", "New", "Plain")) {
            compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
        }
        // Nothing fell back to the labelled box.
        for (name in listOf("Card", "CardHeader", "Stack", "TextContent", "Callout", "Tag")) {
            compose.onNodeWithText(name).assertDoesNotExist()
        }

        // Each text in the theme's style for its part.
        assertEquals(typography.titleMedium.fontSize, fontSizeOf("Weekly report"))
        assertEquals(typography.bodyLarge.fontSize, fontSizeOf("Left"))
        assertEquals(typography.titleLarge.fontSize, fontSizeOf("Right"))
        assertEquals(typography.labelSmall.fontSize, fontSizeOf("New"))
        // The card header's title is a heading for TalkBack.
        compose.onNodeWithText("Weekly report", useUnmergedTree = true)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

        // A callout is one item for TalkBack, its status its state. Upstream's
        // Callout draws "error" with its warning look (Callout/index.tsx), so
        // this does too.
        compose.onNode(hasText("Heads up")).assert(hasText("Check the totals")).assert(state("Warning"))
        compose.onNode(hasText("Failed")).assert(hasText("Nothing was saved")).assert(state("Warning"))
        assertEquals(colors.onSurface, compose.onNodeWithText("Failed", useUnmergedTree = true).laidOutStyle().color)
        assertEquals(colors.onSurface, compose.onNodeWithText("Heads up", useUnmergedTree = true).laidOutStyle().color)
        compose.onNode(hasText("New")).assert(state("Success"))
        compose.onNode(hasText("Plain")).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))

        // A row puts its children side by side; the card's column puts
        // the header above the row.
        val left = compose.onNodeWithText("Left", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val right = compose.onNodeWithText("Right", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val title = compose.onNodeWithText("Weekly report", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("$left then $right", right.left >= left.right)
        assertEquals(left.top, right.top)
        assertTrue("$title above $left", title.bottom <= left.top)
    }

    @Test
    fun aColumnStacksAndEveryCardVariantDrawsItsChildren() {
        val live = live("""
            root = Stack([a, b, c, d])
            a = Card([TextContent("in a card")])
            b = Card([TextContent("in a sunk card")], "sunk")
            c = Card([TextContent("in a clear card")], "clear")
            d = Card([TextContent("in an unknown variant")], "glass")
        """.trimIndent())
        draw(live)
        val tops = listOf("in a card", "in a sunk card", "in a clear card", "in an unknown variant").map {
            compose.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot().top
        }
        assertEquals(tops.sorted(), tops)
        assertEquals(tops.size, tops.toSet().size)
    }

    @Test
    fun aRedrawFollowsTheState() {
        val live = live("\$level = \"info\"\nroot = Callout(\$level, \"Status\", \"All is \" + \$level)")
        draw(live)
        compose.onNode(hasText("Status")).assert(hasText("All is info")).assert(state("Info"))

        compose.onMain { live.set("\$level", JsonPrimitive("success")) }
        compose.onNode(hasText("Status")).assert(hasText("All is success")).assert(state("Success"))
    }

    @Test
    fun anUnknownComponentIsTheLabelledBoxAndSoIsABaseComponentWhosePropsCantBeDrawn() {
        val components = layoutComponents().filter { it.name != "TextContent" } + listOf(
            defineComponent("Mystery", "", listOf(PropDefinition("x", PropType.string))),
            // Upstream's TextContent takes a string; this one takes anything.
            defineComponent("TextContent", "", listOf(PropDefinition("text", PropType.any))),
        )
        val live = live("root = Stack([Mystery(\"x\"), TextContent([1, 2]), TextContent(\"Fine\")])", components)
        draw(live)
        compose.onNodeWithText("Mystery").assertIsDisplayed()
        compose.onNodeWithText("TextContent").assertIsDisplayed()
        compose.onNodeWithText("Fine").assertIsDisplayed()
    }

    @Test
    fun theFallbackAndTheWrapperCanBeSet() {
        val live = live("root = Stack([Mystery(\"x\"), TextContent(\"Plain\"), Tag(\"T\")])",
            layoutComponents() + defineComponent("Mystery", "", listOf(PropDefinition("x", PropType.string))))
        draw(live, drawing = ElementDrawing(
            wrapper = { element, content -> Box(Modifier.testTag("wrapped ${element.typeName}")) { content() } },
            fallback = { element -> Text("Can't draw ${element.typeName}") },
        ))
        compose.onNodeWithText("Can't draw Mystery").assertIsDisplayed()
        compose.onNodeWithText("Mystery").assertDoesNotExist()
        // The wrapper wraps what is drawn, the stack and its children, not the fallback.
        compose.onNodeWithTag("wrapped Stack").assertIsDisplayed()
        compose.onNodeWithTag("wrapped TextContent").assertIsDisplayed()
        compose.onNodeWithTag("wrapped Tag").assertIsDisplayed()
        compose.onNodeWithTag("wrapped Mystery").assertDoesNotExist()
        compose.onNodeWithTag("wrapped TextContent", useUnmergedTree = true).assert(
            SemanticsMatcher("has the text as a child") { node -> node.children.any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Plain" } == true } },
        )
    }

    @Test
    fun anAppsOwnComponentComesFirstAndNullLeavesTheElementToTheLibrary() {
        val badge = defineComponent("Badge", "", listOf(PropDefinition("label", PropType.string))) { element ->
            Text("Defined ${(element.prop("label") as? PropValue.Scalar)?.json?.content}")
        }
        val live = live("root = Stack([Tag(\"Base tag\"), Badge(\"one\"), Badge(\"two\")])", layoutComponents() + badge)
        draw(live, drawing = ElementDrawing(component = { element ->
            when {
                element.typeName == "Tag" -> ({ Text("App tag") })
                element.typeName == "Badge" && (element.prop("label") as? PropValue.Scalar)?.json?.content == "one" ->
                    ({ Text("App badge") })
                else -> null
            }
        }))
        // In place of a base component, and of a defined composable.
        compose.onNodeWithText("App tag").assertIsDisplayed()
        compose.onNodeWithText("Base tag").assertDoesNotExist()
        compose.onNodeWithText("App badge").assertIsDisplayed()
        compose.onNodeWithText("Defined one").assertDoesNotExist()
        // Null leaves the other badge to its defined composable.
        compose.onNodeWithText("Defined two").assertIsDisplayed()
    }

    @Test
    fun aTagDrawsItsIconElementAsAnyElementIsDrawn() {
        val icon = defineComponent("Icon", "", listOf(PropDefinition("name", PropType.string))) { element ->
            Text("icon:${(element.prop("name") as? PropValue.Scalar)?.json?.content}")
        }
        val live = live("root = Tag(\"Starred\", Icon(\"star\"), \"lg\", \"info\")", layoutComponents() + icon)
        draw(live)
        compose.onNode(hasText("Starred")).assert(hasText("icon:star")).assert(state("Info"))
    }

    /** The Callout elements in [root]'s tree, in order. */
    private fun callouts(root: Element?): List<Element> {
        val found = mutableListOf<Element>()
        val work = ArrayDeque<PropValue>()
        root?.let { work.addLast(PropValue.ElementValue(it)) }
        while (work.isNotEmpty()) {
            when (val value = work.removeFirst()) {
                is PropValue.ElementValue -> {
                    if (value.element.typeName == "Callout") found.add(value.element)
                    value.element.props.forEach { work.addLast(it.value) }
                }
                is PropValue.ListValue -> value.items.forEach(work::addLast)
                is PropValue.Record -> value.fields.forEach { work.addLast(it.value) }
                else -> Unit
            }
        }
        return found
    }

    @Test
    fun anElementStillArrivingIsDrawnWithWhatItHasAtEveryStep() {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        draw(live)
        var partialCallout = false
        // Every prefix of the response, in order, as a stream delivers it.
        for (end in 1..report.length) {
            compose.onMain { live.show(report.substring(0, end), streaming = true) }
            live.root ?: continue
            assertTrue(live.isStreaming)
            // A component's name drawn as text would be the fallback: a
            // part-written element of a base component is drawn as itself.
            for (name in listOf("Card", "CardHeader", "Stack", "TextContent", "Callout", "Tag")) {
                compose.onNodeWithText(name).assertDoesNotExist()
            }
            // A callout still arriving (the core makes it once its last
            // argument has begun, as upstream does) is drawn as a callout
            // with its text so far.
            val arriving = callouts(live.root).firstOrNull { it.partial }
            if (arriving != null) {
                val description = (arriving.prop("description") as? PropValue.Scalar)?.json?.content.orEmpty()
                val node = compose.onNode(hasText("Heads up")).assert(state("Warning"))
                if (description.isNotEmpty()) node.assert(hasText(description))
                partialCallout = true
            }
        }
        assertTrue("the callout was drawn while still arriving", partialCallout)
        compose.onMain { live.show(report, streaming = false) }
        assertFalse(live.root!!.partial)
        compose.onNode(hasText("Heads up")).assert(hasText("Check the totals"))
    }
}
