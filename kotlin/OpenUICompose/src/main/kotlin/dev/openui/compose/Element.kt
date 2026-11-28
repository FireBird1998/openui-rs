package dev.openui.compose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull

/**
 * One component instance in the evaluated tree, with its positional
 * arguments mapped to named props. An element of a live program's tree
 * remembers which program, which evaluation and which place in the tree it
 * came from, so a write from it acts only on what was drawn (see
 * [LiveProgram.write]).
 */
public class Element internal constructor(
    public val typeName: String,
    /** The props in the order the core wrote them. */
    public val props: List<Prop>,
    /** Still arriving: the statement or one of its parts isn't complete yet. */
    public val partial: Boolean,
    public val hasDynamicProps: Boolean,
    public val statementId: String?,
    internal val origin: Origin? = null,
) {
    /** The value of the prop called [name], or null when it has none. */
    public fun prop(name: String): PropValue? = props.firstOrNull { it.name == name }?.value

    /**
     * Where the element sits in its live program's evaluated tree: the
     * props, list indices and record keys leading to it from the root, such
     * as `/children/2/header`. The root is `/`.
     */
    public val path: String? get() = origin?.path

    override fun toString(): String = "Element($typeName, $props)"
}

public data class Prop(public val name: String, public val value: PropValue)

/**
 * A prop's value, sorted into what a drawing handles differently. Decoding is
 * lossless: every JSON value the core writes becomes one of these. An
 * element, a binding marker and an action plan are recognised only in
 * exactly the shape the core writes them; anything else is a [Record].
 */
public sealed interface PropValue {
    public data class ElementValue(public val element: Element) : PropValue
    public data class ListValue(public val items: List<PropValue>) : PropValue
    /** A plain object; its fields may hold elements too. */
    public data class Record(public val fields: List<Prop>) : PropValue
    /**
     * An expression not evaluated: in an evaluated tree, only a prop whose
     * evaluation failed or was cut. The expression's node, as the core wrote it.
     */
    public data class Expression(public val json: JsonObject) : PropValue
    /** A binding prop given a state variable: where an input reads and writes. */
    public data class Binding(public val marker: BindingMarker) : PropValue
    /**
     * An action: the steps a click runs, in order, as the evaluated tree shows
     * them. Run one with [LiveProgram.run] or [LiveProgram.click].
     */
    public data class ActionPlan(public val steps: List<JsonObject>) : PropValue
    /** A string, number, boolean or null, exactly as the core wrote it. */
    public data class Scalar(public val json: JsonPrimitive) : PropValue
}

/**
 * A binding marker: the state variable a binding prop reads, and the
 * expression a written value goes through before it is stored there. Write
 * through it with [LiveProgram.write]. Two markers are equal when the core
 * wrote the same marker, wherever they came from.
 */
public class BindingMarker internal constructor(
    /** The state variable, with its `$`. */
    public val target: String,
    /** The marker as the core wrote it. */
    public val json: JsonObject,
    internal val origin: Origin? = null,
) {
    override fun equals(other: Any?): Boolean = other is BindingMarker && other.json == json
    override fun hashCode(): Int = json.hashCode()
    override fun toString(): String = "BindingMarker($target)"
}

/**
 * Where an element or marker of an evaluated tree came from: which live
 * program showed it (an identity that changes with every program shown),
 * which of its evaluations, and the steps to it from the root.
 */
internal class Origin(val program: Any, val generation: Long, val steps: List<String>) {
    fun child(key: String): Origin = Origin(program, generation, steps + key)

    val path: String get() = if (steps.isEmpty()) "/" else steps.joinToString("/", prefix = "/")
}

/** The keys of an element node, in the order the core writes them; `statementId` may follow. */
private val elementKeys = listOf("type", "typeName", "props", "partial", "hasDynamicProps")

/** The `k` values of expression nodes in the core's JSON (as OpenUINative reads them). */
private val expressionKinds = setOf(
    "Arr", "Assign", "BinOp", "Bool", "Comp", "Index", "Member", "Null", "Num", "Obj",
    "Ph", "Ref", "RuntimeRef", "StateRef", "Str", "Ternary", "UnaryOp",
)

/** The element at [json] if it is one, in exactly the core's shape (as OpenUINative reads it). */
internal fun elementOrNull(json: JsonElement, origin: Origin? = null): Element? =
    (propValue(json, origin) as? PropValue.ElementValue)?.element

/**
 * [json] decoded. Decoding nests as deep as the value does (the core admits
 * values 800 deep), so it keeps its place on the heap, not the thread's
 * stack: a `DeepRecursiveFunction`, which runs on any thread, a small
 * stack included.
 */
internal fun propValue(json: JsonElement, origin: Origin? = null): PropValue = decode(Located(json, origin))

private class Located(val json: JsonElement, val origin: Origin?)

private val decode = DeepRecursiveFunction<Located, PropValue> { at ->
    val json = at.json
    val origin = at.origin
    when (json) {
        is JsonPrimitive -> PropValue.Scalar(json)
        is JsonArray -> PropValue.ListValue(json.mapIndexed { i, item -> callRecursive(Located(item, origin?.child(i.toString()))) })
        is JsonObject -> if (isElement(json)) {
            val props = json["props"] as JsonObject
            PropValue.ElementValue(Element(
                typeName = (json["typeName"] as JsonPrimitive).content,
                props = props.map { (name, value) -> Prop(name, callRecursive(Located(value, origin?.child(name)))) },
                partial = (json["partial"] as JsonPrimitive).boolean,
                hasDynamicProps = (json["hasDynamicProps"] as JsonPrimitive).boolean,
                statementId = (json["statementId"] as? JsonPrimitive)?.content,
                origin = origin,
            ))
        } else {
            markerOrNull(json, origin)?.let(PropValue::Binding)
                ?: planStepsOrNull(json)?.let(PropValue::ActionPlan)
                ?: json.takeIf { (it["k"] as? JsonPrimitive)?.let { k -> k.isString && k.content in expressionKinds } == true }
                    ?.let(PropValue::Expression)
                ?: PropValue.Record(json.map { (name, value) -> Prop(name, callRecursive(Located(value, origin?.child(name)))) })
        }
    }
}

/** Whether [json] is an element node in exactly the core's shape; looks at its own keys only. */
private fun isElement(json: JsonObject): Boolean {
    if (json.size != 5 && json.size != 6) return false
    val keys = json.keys.toList()
    if (keys.take(5) != elementKeys || (json.size == 6 && keys[5] != "statementId")) return false
    val type = json["type"] as? JsonPrimitive
    val typeName = json["typeName"] as? JsonPrimitive
    val partial = (json["partial"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val dynamic = (json["hasDynamicProps"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val statementId = json["statementId"]?.let { it as? JsonPrimitive }
    return type?.isString == true && type.content == "element" && typeName?.isString == true &&
        json["props"] is JsonObject && partial != null && dynamic != null &&
        (json.size == 5 || statementId?.isString == true)
}

/** A binding marker is exactly `{__reactive: "assign", target, expr}` with a string target. */
private fun markerOrNull(json: JsonObject, origin: Origin?): BindingMarker? {
    if (json.keys.toList() != listOf("__reactive", "target", "expr")) return null
    val reactive = json["__reactive"] as? JsonPrimitive
    val target = json["target"] as? JsonPrimitive
    if (reactive?.isString != true || reactive.content != "assign" || target?.isString != true) return null
    return BindingMarker(target.content, json, origin)
}

/** A plan is exactly `{steps: [...]}`, every step an object whose first key is its string `type`. */
private fun planStepsOrNull(json: JsonObject): List<JsonObject>? {
    if (json.size != 1) return null
    val steps = json["steps"] as? JsonArray ?: return null
    return steps.map { step ->
        val fields = step as? JsonObject ?: return null
        val first = fields.entries.firstOrNull() ?: return null
        if (first.key != "type" || (first.value as? JsonPrimitive)?.isString != true) return null
        fields
    }
}
