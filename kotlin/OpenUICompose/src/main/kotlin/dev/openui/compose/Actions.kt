package dev.openui.compose

import dev.openui.compose.ffi.ActionOutput
import dev.openui.compose.ffi.ContinuationHandle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Something a program asks the app to do, in the shape upstream's renderer
 * hands its action handler: continue the conversation with a message
 * (`continue_conversation`), open a link (`open_url`), run a custom action
 * (its name), or run a query or mutation (`run`). A live program hands each
 * one to its `onHostEvent`, in order, after what the action changed is shown.
 *
 * A mutation's event waits for the app: the plan stops at it until
 * [LiveProgram.resume] is given the event with the outcome ([awaitsResume]).
 */
public class HostEvent internal constructor(
    /** The event as the core wrote it. */
    public val json: JsonObject,
    /** For a mutation, the plan waiting on it; see [LiveProgram.resume]. */
    internal val continuation: ContinuationHandle?,
) {
    /** `continue_conversation`, `open_url`, a custom action's name, or `run`. */
    public val type: String get() = json.stringField("type").orEmpty()

    /** The event's parameters: the link, the custom action's arguments, the query or mutation; an empty object when it has none. */
    public val params: JsonElement get() = json["params"] ?: JsonObject(emptyMap())

    /** The message for the assistant, such as the clicked button's label. */
    public val humanFriendlyMessage: String get() = json.stringField("humanFriendlyMessage").orEmpty()

    /** The form the action sat in, if any. */
    public val formName: String? get() = json.stringField("formName")

    /** The store's state the event carries, form fields included; null when it carries none. */
    public val formState: JsonElement? get() = json["formState"]

    /** Whether the plan that sent it waits for [LiveProgram.resume]. */
    public val awaitsResume: Boolean get() = continuation != null

    override fun toString(): String = "HostEvent($type, $humanFriendlyMessage)"
}

/** The step of an action plan that stopped it, and why; the steps before it took effect. */
public class ActionFailure internal constructor(
    /** The step's index in the plan, from zero; null for an older action object or no action. */
    public val step: Int?,
    /** Why, with the core's kind. */
    public val error: OpenUIException,
) {
    override fun toString(): String = "ActionFailure(step $step: ${error.kind}: ${error.message})"
}

/**
 * What running an action did. Its [events] went to the live program's
 * `onHostEvent` too, after the store's changes were shown.
 */
public class ActionResult internal constructor(
    /** The host events the action produced, in order. */
    public val events: List<HostEvent> = emptyList(),
    /** The step that stopped the plan, if one did; what came before it took effect. */
    public val failure: ActionFailure? = null,
    /** The core cut the run at a size or work limit. */
    public val sizeLimited: Boolean = false,
    /** The core cut the run at its nesting depth limit. */
    public val depthLimited: Boolean = false,
    /**
     * For [LiveProgram.click]: the enclosing form's fields that break their
     * rules, by name, with upstream's message for each. When there are any,
     * nothing ran.
     */
    public val fieldErrors: Map<String, String> = emptyMap(),
) {
    /** The plan waits for the app: its last event is a mutation's, to be given to [LiveProgram.resume]. */
    public val awaitsResume: Boolean get() = events.lastOrNull()?.awaitsResume == true

    override fun toString(): String = "ActionResult(events=$events, failure=$failure, fieldErrors=$fieldErrors)"
}

/** What a form field write did. */
public class FieldWrite internal constructor(
    /** The store changed. */
    public val changed: Boolean,
    /** The write asked for the state to be saved now, as upstream's renderer then calls its save callback. */
    public val saveRequested: Boolean,
)

internal fun JsonObject.stringField(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The host events of [output], in order; a mutation's continuation goes
 * with the last one, as OpenUINative attaches it. An event whose JSON can't
 * be read is kept as `{type: "", unreadable: text}`, as OpenUINative keeps it.
 */
internal fun hostEvents(output: ActionOutput): List<HostEvent> {
    val count = output.events.size
    return output.events.mapIndexed { i, text ->
        val json = try {
            readJson(text, "a host event") as? JsonObject
        } catch (_: OpenUIException) {
            null
        } ?: JsonObject(linkedMapOf("type" to JsonPrimitive(""), "unreadable" to JsonPrimitive(text)))
        HostEvent(json, if (i == count - 1) output.continuation else null)
    }
}

/**
 * [value] as the JSON the core wrote, rebuilt from the decoded model. It
 * nests as deep as the value does, so it keeps its place on the heap (as
 * the decoder does), not the thread's stack.
 */
internal fun PropValue.json(): JsonElement = toJson(this)

private val toJson = DeepRecursiveFunction<PropValue, JsonElement> { value ->
    when (value) {
        is PropValue.ElementValue -> {
            val e = value.element
            val fields = linkedMapOf<String, JsonElement>(
                "type" to JsonPrimitive("element"),
                "typeName" to JsonPrimitive(e.typeName),
            )
            val props = LinkedHashMap<String, JsonElement>()
            for (prop in e.props) props[prop.name] = callRecursive(prop.value)
            fields["props"] = JsonObject(props)
            fields["partial"] = JsonPrimitive(e.partial)
            fields["hasDynamicProps"] = JsonPrimitive(e.hasDynamicProps)
            e.statementId?.let { fields["statementId"] = JsonPrimitive(it) }
            JsonObject(fields)
        }
        is PropValue.ListValue -> JsonArray(value.items.map { callRecursive(it) })
        is PropValue.Record -> {
            val fields = LinkedHashMap<String, JsonElement>()
            for (field in value.fields) fields[field.name] = callRecursive(field.value)
            JsonObject(fields)
        }
        is PropValue.Expression -> value.json
        is PropValue.Binding -> value.marker.json
        is PropValue.ActionPlan -> JsonObject(mapOf("steps" to JsonArray(value.steps)))
        is PropValue.Scalar -> value.json
    }
}

/**
 * Whether [a] and [b] are the same value, in order: what was drawn from
 * one is what the other holds. Walked without recursion, as deep as the
 * values go.
 */
internal fun sameValue(a: PropValue, b: PropValue): Boolean {
    val pending = ArrayList<Any>()
    pending.add(a)
    pending.add(b)
    while (pending.isNotEmpty()) {
        val y = pending.removeAt(pending.size - 1)
        val x = pending.removeAt(pending.size - 1)
        if (x is JsonElement) {
            if (!sameJsonStep(x, y as JsonElement, pending)) return false
            continue
        }
        when (x) {
            is PropValue.ElementValue -> {
                val e = x.element
                val f = (y as? PropValue.ElementValue)?.element ?: return false
                if (e.typeName != f.typeName || e.partial != f.partial || e.hasDynamicProps != f.hasDynamicProps ||
                    e.statementId != f.statementId || e.props.size != f.props.size
                ) return false
                for (i in e.props.indices) {
                    if (e.props[i].name != f.props[i].name) return false
                    pending.add(e.props[i].value)
                    pending.add(f.props[i].value)
                }
            }
            is PropValue.ListValue -> {
                val other = y as? PropValue.ListValue ?: return false
                if (x.items.size != other.items.size) return false
                for (i in x.items.indices) {
                    pending.add(x.items[i])
                    pending.add(other.items[i])
                }
            }
            is PropValue.Record -> {
                val other = y as? PropValue.Record ?: return false
                if (x.fields.size != other.fields.size) return false
                for (i in x.fields.indices) {
                    if (x.fields[i].name != other.fields[i].name) return false
                    pending.add(x.fields[i].value)
                    pending.add(other.fields[i].value)
                }
            }
            is PropValue.Scalar -> if (y !is PropValue.Scalar || x.json != y.json) return false
            is PropValue.Expression -> {
                pending.add(x.json)
                pending.add((y as? PropValue.Expression)?.json ?: return false)
            }
            is PropValue.Binding -> {
                pending.add(x.marker.json)
                pending.add((y as? PropValue.Binding)?.marker?.json ?: return false)
            }
            is PropValue.ActionPlan -> {
                pending.add(JsonArray(x.steps))
                pending.add(JsonArray((y as? PropValue.ActionPlan)?.steps ?: return false))
            }
        }
    }
    return true
}

/** Whether two JSON values are the same, keys in order, walked without recursion. */
internal fun sameJson(a: JsonElement?, b: JsonElement?): Boolean {
    if (a == null || b == null) return a == null && b == null
    val pending = ArrayList<Any>()
    pending.add(a)
    pending.add(b)
    while (pending.isNotEmpty()) {
        val y = pending.removeAt(pending.size - 1) as JsonElement
        val x = pending.removeAt(pending.size - 1) as JsonElement
        if (!sameJsonStep(x, y, pending)) return false
    }
    return true
}

/** One step of comparing JSON: false when [x] and [y] differ here; their children are added to [pending]. */
private fun sameJsonStep(x: JsonElement, y: JsonElement, pending: ArrayList<Any>): Boolean {
    when (x) {
        is JsonPrimitive -> return y is JsonPrimitive && x == y
        is JsonArray -> {
            if (y !is JsonArray || x.size != y.size) return false
            for (i in x.indices) {
                pending.add(x[i])
                pending.add(y[i])
            }
        }
        is JsonObject -> {
            if (y !is JsonObject || x.size != y.size) return false
            val left = x.entries.iterator()
            val right = y.entries.iterator()
            while (left.hasNext()) {
                val l = left.next()
                val r = right.next()
                if (l.key != r.key) return false
                pending.add(l.value)
                pending.add(r.value)
            }
        }
    }
    return true
}

/** Upstream's primary button: a `variant` that is absent, "primary", or falsy. */
internal fun isPrimary(button: Element): Boolean = when (val variant = button.prop("variant")) {
    null -> true
    is PropValue.Scalar -> {
        val json = variant.json
        json == JsonNull || (json.isString && (json.content == "primary" || json.content.isEmpty())) ||
            (!json.isString && (json.content == "false" || json.content.toDoubleOrNull()?.let { it == 0.0 } == true))
    }
    else -> false
}

/**
 * Whether a primary button checks its form before running [action], as
 * upstream's does (OpenUINative's `validates`): for a plan, when a step
 * sends something away (a message to the assistant, a custom action, a
 * mutation); for an older action object or no action at all, always.
 */
internal fun checksForm(action: PropValue?): Boolean {
    val plan = action as? PropValue.ActionPlan ?: return true
    return plan.steps.any { step ->
        when (step.stringField("type")) {
            "continue_conversation", "custom_action" -> true
            "run" -> step["refType"] == JsonPrimitive("mutation")
            else -> false
        }
    }
}

/** A prop's text as a drawing shows it: a string, or a number or boolean as JavaScript writes it; null for anything else. */
internal fun textOf(value: PropValue?): String? {
    val json = (value as? PropValue.Scalar)?.json ?: return null
    return if (json == JsonNull) null else json.content
}
