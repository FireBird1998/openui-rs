package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutIdParentData
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Constraints
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every component this library draws carries a kind (#262 round 5), and the
 * kind and min-content OwnMin works out from its element (what a container
 * uses behind an app's wrapper) are the ones its drawn node has unwrapped:
 * its layout id, and its own minimum width as Compose measures it. And every
 * one, as a column's item in a host that doesn't scroll, ends at its own
 * content height under the bound the column gives it (the tallest Compose's
 * Constraints hold at its width, [tallestBound]), never at the room left.
 * Walks [baseComponents], #263's controls included, so a component added there with
 * no example here, no kind, or another kind than it declares fails this.
 */
@RunWith(AndroidJUnit4::class)
class ComponentKindTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()

    @After
    fun dispose() {
        shown.forEach(LiveProgram::dispose)
    }

    /** Examples of each registered component, as programs. */
    private val examples: Map<String, List<String>> = mapOf(
        "TextContent" to listOf(
            "root = TextContent(\"Alphabetical\")",
            "root = TextContent(\"A large heading\", \"large-heavy\")",
            "\$v = \"x\"\nroot = TextContent(\"Hello \" + \$v + \" Incomprehensibilities\", \"small\")",
        ),
        "Stack" to listOf(
            "root = Stack([TextContent(\"Alpha\"), TextContent(\"Bravissimo\")])",
            "root = Stack([TextContent(\"Alpha\"), \"plain\", TextContent(\"Bravissimo\")], \"row\", \"l\")",
            "root = Stack([TextContent(\"Alpha\"), TextContent(\"Bravissimo\")], \"row\", \"s\", \"start\", \"start\", true)",
            "root = Stack([Stack([TextContent(\"Alpha\"), Tag(\"t\")], \"row\"), Card([TextContent(\"Inner\")])], \"row\", \"xs\")",
        ),
        "Card" to listOf(
            "root = Card([TextContent(\"Charleston\")])",
            "root = Card([TextContent(\"Charleston\"), TextContent(\"x\")], \"sunk\", \"row\")",
            "root = Card([TextContent(\"Charleston\")], \"clear\")",
        ),
        "CardHeader" to listOf("root = CardHeader(\"A title\", \"Its subtitle runs longer\")", "root = CardHeader(\"\", \"Subtitle\")"),
        "Callout" to listOf("root = Callout(\"info\", \"Heads up\", \"Something happened\")"),
        "TextCallout" to listOf("root = TextCallout(\"warning\", \"Careful\", \"A description\")"),
        "Tag" to listOf("root = Tag(\"label\")"),
        // #263's controls.
        "Button" to listOf(
            "root = Button(\"Send\")",
            "root = Button(\"Delete everything now\", null, \"secondary\", \"destructive\", \"small\")",
            "root = Button(\"Go\", null, \"tertiary\", \"normal\", \"extra-small\")",
            "root = Button(\"Continue to the next step\", null, \"primary\", \"normal\", \"large\")",
        ),
        "Buttons" to listOf(
            "root = Buttons([Button(\"One\"), Button(\"Two longer label\")])",
            "root = Buttons([Button(\"One\"), Button(\"Two\")], \"column\")",
        ),
        "Tabs" to listOf("root = Tabs([TabItem(\"a\", \"Alpha\", [TextContent(\"alpha\")]), TabItem(\"b\", \"Beta\", [TextContent(\"beta\")])])"),
        "Table" to listOf("root = Table([Col(\"Name\", [\"one\", \"two\"]), Col(\"Count\", [1, 2])])"),
    )

    private var element by mutableStateOf<Element?>(null)

    /** What the drawn node said and what OwnMin worked out, from one measure. */
    private class Seen(val kinds: List<Any?>, val mins: List<Int>, val own: Own)

    private var seen: Seen? = null

    @Test
    fun everyRegisteredComponentCarriesTheKindItDeclaresAndItsOwnMinimum() {
        val missing = baseComponents.keys - examples.keys
        assertTrue("every registered component has an example here: $missing", missing.isEmpty())
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                val resolver = LocalFontFamilyResolver.current
                val typography = MaterialTheme.typography
                val own = remember { OwnMin(ElementDrawing(), null, resolver, typography) }
                val shownNow = element
                if (shownNow != null) {
                    Layout(content = { ElementView(shownNow) }) { measurables, constraints ->
                        own.refresh(this, layoutDirection, shownNow)
                        val worked = own.of(shownNow)
                        val kinds = measurables.map { (it.parentData as? LayoutIdParentData)?.layoutId }
                        val mins = measurables.map { if (it.parentData is LayoutIdParentData) it.minIntrinsicWidth(Constraints.Infinity) else -1 }
                        seen = Seen(kinds, mins, worked)
                        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
                        layout(constraints.maxWidth, placeables.maxOfOrNull { it.height } ?: 0) { placeables.forEach { it.place(0, 0) } }
                    }
                }
            }
        }
        for ((name, sources) in examples) for (source in sources) {
            val live = LiveProgram(createLibrary(controlComponents())).also(shown::add)
            runBlocking { live.show(source) }
            assertTrue("$source: ${live.validationErrors}", live.validationErrors.isEmpty())
            val root = assertNotNull(live.root).let { live.root!! }
            assertEquals(source, name, root.typeName)
            seen = null
            element = root
            compose.waitForIdle()
            val s = assertNotNull("$source was measured", seen).let { seen!! }
            assertEquals("$source draws one node", 1, s.kinds.size)
            val drawn = s.kinds.single()
            assertTrue("$source: its node carries a kind: $drawn", drawn is ItemKind)
            assertEquals("$source: the kind it declares is its node's", drawn, s.own.kind)
            if (drawn == ItemKind.Clips) {
                assertEquals("$source: a Tag adds no minimum", 0, s.own.min)
            } else {
                assertEquals("$source: OwnMin's min-content is its node's minimum width", s.mins.single(), s.own.min)
            }
        }
    }

    /** Whether the host of [everyRegisteredComponentEndsAtItsContentHeightUnderAColumnsBound] is 1 px tall (else unbounded). */
    private var oneLine by mutableStateOf(true)
    private var program by mutableStateOf<LiveProgram?>(null)

    /**
     * Each example as the middle item of a column, between the texts
     * "first" and "after", in a host 1 px tall that doesn't scroll: the room
     * left for it is 0, so a column that gave it the room left would squeeze
     * it. Under the bound it is given instead, it ends at its own content
     * height: "after" is as far below "first" as in a host of unbounded
     * height (where every item is measured at its content height), read from
     * unclipped bounds, and both "after" and the example itself draw ink.
     */
    @Test
    fun everyRegisteredComponentEndsAtItsContentHeightUnderAColumnsBound() {
        val missing = baseComponents.keys - examples.keys
        assertTrue("every registered component has an example here: $missing", missing.isEmpty())
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    // A Box between: a Surface passes its own minimum size on to its content.
                    Box {
                        val bounded = oneLine
                        val host = Modifier.fillMaxWidth().layout { measurable, constraints ->
                            val maxHeight = if (bounded) 1 else Constraints.Infinity
                            val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = maxHeight))
                            layout(placeable.width, minOf(placeable.height, constraints.maxHeight)) { placeable.place(0, 0) }
                        }
                        val now = program
                        Box(host) { if (now != null) key(now, bounded) { ElementView(now) } }
                    }
                }
            }
        }
        for ((name, sources) in examples) for (source in sources) {
            check(source.split("root = ").size == 2) { source }
            val column = source.replace("root = ", "inner = ") + "\nroot = Stack([TextContent(\"first\"), inner, TextContent(\"after\")])"
            val live = LiveProgram(createLibrary(controlComponents())).also(shown::add)
            runBlocking { live.show(column) }
            assertTrue("$column: ${live.validationErrors}", live.validationErrors.isEmpty())
            program = live
            fun read(bounded: Boolean): Pair<Rect, Rect> {
                oneLine = bounded
                compose.waitForIdle()
                return compose.drawnText("first").rect to compose.drawnText("after").rect
            }
            val (firstFree, afterFree) = read(bounded = false)
            val (first, after) = read(bounded = true)
            val between = Rect(0f, first.bottom, compose.onRoot().fetchSemanticsNode().size.width.toFloat(), after.top)
            val inkBetween = compose.inkIn(between)
            val inkAfter = compose.inkIn(after)
            Log.i("OpenUICompose", "ComponentKindTest bound $name: unbounded ${afterFree.top - firstFree.top}, 1 px host ${after.top - first.top}, ink between $inkBetween, after $inkAfter; $source")
            assertEquals("$source: under the bound it is its content height, as in an unbounded host", afterFree.top - firstFree.top, after.top - first.top, 0.5f)
            assertTrue("$source: the room left is less than it (else this proves nothing)", between.height > 1f)
            assertTrue("$source: it draws ink", inkBetween > 0)
            assertTrue("$source: what follows it draws ink", inkAfter > 0)
        }
    }
}
