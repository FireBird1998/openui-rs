package dev.openui.compose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

/** Upstream react-ui's Button, Buttons, Tabs, TabItem, Table and Col (conformance/real-libraries/react-ui.json), with no composables, so the base ones draw them. */
fun controlComponents(): List<DefinedComponent> = listOf(
    defineComponent("Button", "Clickable button", listOf(
        PropDefinition("label", PropType.string),
        PropDefinition("action", PropType.action(), optional = true),
        PropDefinition("variant", PropType.words(listOf("primary", "secondary", "tertiary")), optional = true),
        PropDefinition("type", PropType.words(listOf("normal", "destructive")), optional = true),
        PropDefinition("size", PropType.words(listOf("extra-small", "small", "medium", "large")), optional = true),
    )),
    defineComponent("Buttons", "Group of Button components.", listOf(
        PropDefinition("buttons", PropType.array(PropType.component("Button"))),
        PropDefinition("direction", PropType.words(listOf("row", "column")), optional = true),
    )),
    defineComponent("TabItem", "value is unique id, trigger is tab label, content is array of components", listOf(
        PropDefinition("value", PropType.string),
        PropDefinition("trigger", PropType.string),
        PropDefinition("content", PropType.array(PropType.any)),
    )),
    defineComponent("Tabs", "Tabbed container", listOf(
        PropDefinition("items", PropType.array(PropType.component("TabItem"))),
    )),
    defineComponent("Col", "Column definition", listOf(
        PropDefinition("label", PropType.string),
        PropDefinition("data", PropType.any),
        PropDefinition("type", PropType.words(listOf("string", "number", "action")), optional = true),
    )),
    defineComponent("Table", "Data table", listOf(
        PropDefinition("columns", PropType.array(PropType.component("Col"))),
    )),
    // A form and a field with rules, for the clicks that check a form. The
    // Form is drawn by [ControlsTestForm] (Form's own drawing comes with #264); the
    // Input by the fallback: its value is the store's, which the check reads.
    defineComponent("Form", "A form", listOf(
        PropDefinition("name", PropType.string),
        PropDefinition("fields", PropType.array(PropType.any)),
        PropDefinition("buttons", PropType.any, optional = true),
    )),
    defineComponent("Input", "A field", listOf(
        PropDefinition("name", PropType.string),
        PropDefinition("value", PropType.any, optional = true),
        PropDefinition("rules", PropType.any, optional = true),
    )),
) + layoutComponents()

/** The last form drawing [ControlsTestForm] made, by name, so a test can read the errors a click gave it. */
internal val testForms = java.util.concurrent.ConcurrentHashMap<String, FormDrawing>()

/** Draws a Form as a column of its fields and then its buttons, providing the form drawing a Button reads (the contract #264's Form keeps). */
@Composable
internal fun ControlsTestForm(element: Element) {
    val name = (element.prop("name") as? PropValue.Scalar)?.json?.content
    val form = remember(name) { FormDrawing(name).also { if (name != null) testForms[name] = it } }
    CompositionLocalProvider(LocalForm provides form) {
        Column {
            (element.prop("fields") as? PropValue.ListValue)?.items?.forEach { (it as? PropValue.ElementValue)?.let { e -> ElementView(e.element) } }
            (element.prop("buttons") as? PropValue.ElementValue)?.let { ElementView(it.element) }
        }
    }
}

val testFormDrawing = ElementDrawing(component = { e -> if (e.typeName == "Form") ({ ControlsTestForm(e) }) else null })

/** Keeps a live program on the control components across configuration changes, as an app would. */
class ControlsViewModel : ViewModel() {
    val events = java.util.Collections.synchronizedList(mutableListOf<HostEvent>())
    val live = LiveProgram(createLibrary(controlComponents()), onHostEvent = { events += it })

    override fun onCleared() {
        live.dispose()
    }
}

/**
 * The column's scroll, its offset saved across recreation. The first frames
 * of a recreated activity lay the column out in a taller viewport before the
 * window settles (its cutout and bars), and Compose's ScrollState clamps a
 * restored offset to the range it then has: measured, 874 px came back as
 * 737 at 1080x2400 in landscape and 116 as 56 at 320x640, while the
 * library's content was the same height before and after (1691 px, 640 px),
 * the same whether the insets were applied by Compose or by a View. So, as an
 * app would, the host puts its saved offset back once the column's range has
 * held still for two frames, then follows the offset again.
 */
@Composable
internal fun keptScrollState(): ScrollState {
    var kept by rememberSaveable { mutableIntStateOf(0) }
    val scroll = remember { ScrollState(kept) }
    LaunchedEffect(scroll) {
        var last = -1
        var still = 0
        for (frame in 0 until 60) {
            withFrameNanos { }
            val range = scroll.maxValue
            if (range != Int.MAX_VALUE && range == last) still++ else still = 0
            last = range
            if (still >= 2) break
        }
        if (scroll.value != kept) scroll.scrollTo(kept)
        snapshotFlow { scroll.value }.collect { kept = it }
    }
    return scroll
}

/** The colour scheme [ControlsActivity] composes with, which the tests read their expected colours from. */
val controlsScheme = lightColorScheme()

/** The test tag of [ControlsActivity]'s scrolling column, which the tests scroll by its own node. */
const val controlsColumnTag = "controls-column"

/** An activity drawing its view model's live program, forms drawn by [ControlsTestForm]. */
class ControlsActivity : ComponentActivity() {
    lateinit var model: ControlsViewModel
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[ControlsViewModel::class.java]
        // The window is drawn edge to edge (API 35 and later): the drawing is
        // kept inside the system bars and cutout by a frame padded with the
        // window's insets, as an app keeps its content in view (drawn under
        // the status bar, the tabs' "ink" was the bar's).
        val drawing = ComposeView(this).apply {
            setContent {
                MaterialTheme(colorScheme = controlsScheme) {
                    CompositionLocalProvider(LocalElementDrawing provides testFormDrawing) {
                        // In a scrolling column, as an app shows a response: on a small
                        // screen (GitHub's 320x640) the table's pager lies below the fold.
                        Surface { Column(Modifier.testTag(controlsColumnTag).verticalScroll(keptScrollState())) { ElementView(model.live) } }
                    }
                }
            }
        }
        setContentView(android.widget.FrameLayout(this).apply {
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                android.view.WindowInsets.CONSUMED
            }
            addView(drawing, android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
        })
    }
}
