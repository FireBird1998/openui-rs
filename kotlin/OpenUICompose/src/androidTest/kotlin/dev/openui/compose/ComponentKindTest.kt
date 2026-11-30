package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutIdParentData
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.test.junit4.createComposeRule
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
 * its layout id, and its own minimum width as Compose measures it. Walks
 * [baseComponents], so a component added there (#263's, #264's) with no
 * example here, no kind, or another kind than it declares fails this.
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
            val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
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
}
