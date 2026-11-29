package dev.openui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * #264's four-field signup form, drawn by TEST-ONLY code (#264's components
 * live on its own branch and are not merged into #262): upstream react-ui's
 * form components as its schema orders their props, a live program on them,
 * and a drawing of Form, FormControl, Input, TextArea, Select, Buttons and
 * Button that lays them out as #264's Forms.kt does (Form and FormControl
 * are this library's FlexBox columns, 16 dp and 4 dp apart) and gives each
 * node the kind #264's components declare (a container's, or a control's
 * that takes the width it is given, ItemKind.Clips), so the column it is in
 * treats it as the library's own. Writes and clicks go through the public
 * LiveProgram API.
 */

private const val formSchema = """
{"${'$'}defs": {
  "Stack": {"properties": {"children": {"type": "array"}}},
  "TextContent": {"properties": {"text": {"type": "string"}}},
  "Form": {"properties": {"name": {"type": "string"}, "buttons": {}, "fields": {"type": "array"}}},
  "FormControl": {"properties": {"label": {"type": "string"}, "input": {}, "hint": {"type": "string"}}},
  "Input": {"properties": {"name": {"type": "string"}, "placeholder": {"type": "string"}, "type": {"type": "string"}, "rules": {}, "value": {}}},
  "TextArea": {"properties": {"name": {"type": "string"}, "placeholder": {"type": "string"}, "rows": {"type": "number"}, "rules": {}, "value": {}}},
  "Select": {"properties": {"name": {"type": "string"}, "items": {"type": "array"}, "placeholder": {"type": "string"}, "rules": {}, "value": {}, "size": {"type": "string"}}},
  "SelectItem": {"properties": {"value": {"type": "string"}, "label": {"type": "string"}}},
  "Buttons": {"properties": {"buttons": {"type": "array"}}},
  "Button": {"properties": {"label": {"type": "string"}, "action": {}, "variant": {"type": "string"}}}
}}
"""

/** A live program on the form components, with their `value` props as two-way bindings, whose host events go to [events]. */
fun formProgram(events: MutableList<HostEvent> = mutableListOf()): LiveProgram = LiveProgram(
    Library(dev.openui.compose.ffi.ComponentLibrary(formSchema), null, emptyList()),
    bindings = listOf(BindingProp("Input", "value"), BindingProp("TextArea", "value"), BindingProp("Select", "value")),
    onHostEvent = { events += it },
)

/** #264's signup form (FormsDrawingTest's), four fields and a Send button. */
val signupForm = """
    ${'$'}name = ""
    root = Stack([form, greeting])
    greeting = TextContent("Hello " + ${'$'}name)
    form = Form("signup", Buttons([Button("Send", @ToAssistant("Sent"))]), [
      FormControl("Name", Input("name", "Your name", "text", {required: true, minLength: 3}, ${'$'}name), "As on your passport"),
      FormControl("Email", Input("email", "you@example.com", "email", {required: true, email: true})),
      FormControl("About", TextArea("about", "Tell us", 4)),
      FormControl("Colour", Select("colour", [SelectItem("red", "Red"), SelectItem("blue", "Blue"), SelectItem("", "Nothing")], "Pick one", {required: true}))
    ])
""".trimIndent()

/** The form's fields and button, by the label each is tagged with ("field:Name" ...). */
val signupFields = listOf("Name", "Email", "About", "Colour", "Send")

/** The live program the form drawing writes to. */
val LocalFormLive = staticCompositionLocalOf<LiveProgram?> { null }
private val LocalFormName = staticCompositionLocalOf<String?> { null }
private val LocalFieldLabel = staticCompositionLocalOf<String?> { null }

private fun Element.string(name: String): String? = (prop(name) as? PropValue.Scalar)?.json?.takeIf { it.isString }?.content
private fun Element.elements(name: String): List<Element> =
    (prop(name) as? PropValue.ListValue)?.items.orEmpty().mapNotNull { (it as? PropValue.ElementValue)?.element }
private fun Element.element(name: String): Element? = (prop(name) as? PropValue.ElementValue)?.element

/** The form components drawn as an app's components; everything else as the library draws it. */
val formDrawing = ElementDrawing(component = { element ->
    when (element.typeName) {
        "Form" -> { { TestForm(element) } }
        "FormControl" -> { { TestFormControl(element) } }
        "Input" -> { { TestTextField(element, area = false) } }
        "TextArea" -> { { TestTextField(element, area = true) } }
        "Select" -> { { TestSelect(element) } }
        "Buttons" -> { { TestButtons(element) } }
        "Button" -> { { TestButton(element) } }
        else -> null
    }
})

@Composable
private fun TestForm(element: Element) {
    val parts = element.elements("fields") + listOfNotNull(element.element("buttons"))
    CompositionLocalProvider(LocalFormName provides element.string("name")) {
        FlexBox(parts.size, FlexSpec(row = false, gap = 16.dp, align = "stretch", justify = "start", wrap = false), owner = element) {
            ElementView(parts[it])
        }
    }
}

@Composable
private fun TestFormControl(element: Element) {
    val label = element.string("label").orEmpty()
    val input = element.element("input")
    FlexBox(if (input != null) 2 else 1, FlexSpec(row = false, gap = 4.dp, align = "stretch", justify = "start", wrap = false), owner = element) {
        if (it == 0) {
            OpenUIText(label, MaterialTheme.typography.labelLarge)
        } else {
            CompositionLocalProvider(LocalFieldLabel provides label) { ElementView(input!!) }
        }
    }
}

/** What a field shows: its binding's value, else its form field's. */
private fun shown(live: LiveProgram?, element: Element, form: String?): String {
    val bound = element.prop("value") as? PropValue.Binding
    val value = if (bound != null) live?.value(bound.marker.target) else {
        val name = element.string("name")
        val entry = if (form != null) (live?.state?.get(form) as? JsonObject)?.get(name) else live?.state?.get(name)
        (entry as? JsonObject)?.get("value") ?: entry
    }
    return (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
}

@Composable
private fun TestTextField(element: Element, area: Boolean) {
    val live = LocalFormLive.current
    val form = LocalFormName.current
    val label = LocalFieldLabel.current.orEmpty()
    val drawn by rememberUpdatedState(element)
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(shown(live, element, form)) }
    val rows = ((element.prop("rows") as? PropValue.Scalar)?.json?.content?.toDoubleOrNull()?.toInt() ?: 3).coerceAtLeast(1)
    OutlinedTextField(
        value = text,
        onValueChange = { typed ->
            text = typed
            scope.launch { live?.enter(JsonPrimitive(typed), drawn, form) }
        },
        modifier = Modifier.layoutId(ItemKind.Clips).fillMaxWidth().testTag("field:$label"),
        placeholder = { Text(element.string("placeholder").orEmpty()) },
        singleLine = !area,
        minLines = if (area) rows else 1,
        maxLines = if (area) rows else 1,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TestSelect(element: Element) {
    val live = LocalFormLive.current
    val form = LocalFormName.current
    val label = LocalFieldLabel.current.orEmpty()
    val drawn by rememberUpdatedState(element)
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    val choices = element.elements("items").mapNotNull { item ->
        val value = item.string("value")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        value to (item.string("label") ?: value)
    }
    val held = shown(live, element, form)
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }, modifier = Modifier.layoutId(ItemKind.Clips)) {
        OutlinedTextField(
            value = choices.firstOrNull { it.first == held }?.second.orEmpty(),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            placeholder = { Text(element.string("placeholder").orEmpty()) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth().testTag("field:$label"),
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((value, shownLabel) in choices) {
                DropdownMenuItem(text = { Text(shownLabel) }, onClick = {
                    open = false
                    scope.launch { live?.enter(JsonPrimitive(value), drawn, form) }
                })
            }
        }
    }
}

@Composable
private fun TestButtons(element: Element) {
    val buttons = element.elements("buttons")
    FlexBox(buttons.size, FlexSpec(row = true, gap = 8.dp, align = "start", justify = "start", wrap = true), owner = element) {
        ElementView(buttons[it])
    }
}

@Composable
private fun TestButton(element: Element) {
    val live = LocalFormLive.current
    val form = LocalFormName.current
    val drawn by rememberUpdatedState(element)
    val scope = rememberCoroutineScope()
    val label = element.string("label").orEmpty()
    Button(
        onClick = { scope.launch { live?.click(drawn, form) } },
        modifier = Modifier.layoutId(ItemKind.Clips).testTag("field:$label"),
    ) { Text(label) }
}
