package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/*
 * The library and helpers the forms and actions tests share: the JSON
 * Schema OpenUINative's live program tests use (LiveProgramTests.swift,
 * `liveSchema`), with a custom action, so a program here means what it
 * means there.
 */

val liveSchema = """
{"${'$'}defs": {
  "Stack": {"properties": {"children": {"type": "array"}}},
  "TextContent": {"properties": {"text": {"type": "string"}}},
  "Button": {"properties": {"label": {"type": "string"}, "action": {}, "variant": {"type": "string"}}},
  "Input": {"properties": {"name": {"type": "string"}, "value": {}, "rules": {}}},
  "TextArea": {"properties": {"name": {"type": "string"}, "value": {}, "rules": {}}},
  "Select": {"properties": {"name": {"type": "string"}, "items": {"type": "array"}, "value": {}, "rules": {}}},
  "SelectItem": {"properties": {"value": {"type": "string"}, "label": {"type": "string"}}},
  "Gauge": {"properties": {"level": {"type": "number"}, "value": {}, "onTap": {}}},
  "Panel": {"properties": {"child": {}}},
  "Tabs": {"properties": {"items": {"type": "array"}}},
  "TabItem": {"properties": {"value": {"type": "string"}, "trigger": {"type": "string"}, "content": {}}},
  "Form": {"properties": {"name": {"type": "string"}, "fields": {"type": "array"}, "buttons": {}}},
  "FormControl": {"properties": {"label": {"type": "string"}, "input": {}}},
  "Buttons": {"properties": {"buttons": {"type": "array"}}}
},
"actions": {"Go": {"params": {"type": "object", "properties": {"x": {"type": "string"}}}}}}
"""

fun liveLibrary(): Library = Library(ComponentLibrary(liveSchema), null, emptyList())

/** A live program on [liveLibrary] whose host events are added to [events]. */
fun liveProgram(events: MutableList<HostEvent> = mutableListOf(), bindings: List<BindingProp> = listOf(BindingProp("Input", "value"))) =
    LiveProgram(liveLibrary(), bindings = bindings, onHostEvent = { events += it })

/** The element at [path] (`/children/1`, `/buttons/buttons/0`) in what is shown, from the public model. */
fun LiveProgram.at(path: String): Element {
    var value: PropValue = PropValue.ElementValue(root ?: error("nothing is shown"))
    for (step in path.split('/').filter { it.isNotEmpty() }) {
        value = when (val v = value) {
            is PropValue.ElementValue -> v.element.prop(step)
            is PropValue.ListValue -> v.items.getOrNull(step.toInt())
            is PropValue.Record -> v.fields.firstOrNull { it.name == step }?.value
            else -> null
        } ?: error("nothing at $step of $path")
    }
    return (value as PropValue.ElementValue).element
}

fun str(s: String): JsonPrimitive = JsonPrimitive(s)

fun num(n: Number): JsonPrimitive = JsonPrimitive(n)

suspend fun refuses(kind: OpenUIException.Kind, call: suspend () -> Unit): OpenUIException {
    try {
        call()
    } catch (error: OpenUIException) {
        assertEquals(error.message, kind, error.kind)
        return error
    }
    fail("expected a refusal with $kind")
    throw AssertionError()
}

/** [json] as JavaScript's JSON.stringify writes it, for comparing values written out. */
fun js(json: JsonElement?): String = json?.let(::stringify) ?: "undefined"
