package dev.openui.compose

import kotlinx.serialization.json.JsonElement

/**
 * [value] in one line, as OpenUINative's `PropValue.summary` writes it: a
 * scalar as JSON, an expression not evaluated as `ƒ` and its node, a
 * binding as `⇄` and its variable, an action as its step count, an element
 * as its component's name, and lists and records with their items. Written
 * with a stack of what is left to write, not by recursing, since a value can
 * nest as deep as the core admits.
 */
internal fun summary(value: PropValue): String {
    val out = StringBuilder()
    val work = ArrayDeque<Any>()
    work.addLast(value)
    while (true) {
        when (val step = work.removeLastOrNull() ?: return out.toString()) {
            is String -> out.append(step)
            is PropValue.Scalar -> out.append(json(step.json))
            is PropValue.Expression -> out.append("ƒ ").append(json(step.json))
            is PropValue.Binding -> out.append("⇄ ").append(step.marker.target)
            is PropValue.ActionPlan -> out.append("▶ action, ${step.steps.size} step" + if (step.steps.size == 1) "" else "s")
            is PropValue.ElementValue -> out.append(step.element.typeName).append("(…)")
            is PropValue.ListValue -> {
                out.append("[")
                work.addLast("]")
                for (i in step.items.indices.reversed()) {
                    work.addLast(step.items[i])
                    if (i > 0) work.addLast(", ")
                }
            }
            is PropValue.Record -> {
                out.append("{")
                work.addLast("}")
                for (i in step.fields.indices.reversed()) {
                    work.addLast(step.fields[i].value)
                    work.addLast(step.fields[i].name + ": ")
                    if (i > 0) work.addLast(", ")
                }
            }
        }
    }
}

/** [json] as compact JSON text, by the library's writer, which doesn't recurse; `…` if it can't be written. */
private fun json(json: JsonElement): String = try {
    jsonText(json)
} catch (_: OpenUIException) {
    "…"
}
