package dev.openui.compose

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Something that failed while evaluating the tree, in upstream's words: a
 * prop whose expression failed (it keeps its unevaluated value), or a
 * program with no root. The fields are the core's, in its order.
 */
public data class RuntimeIssue(
    /** Where it was found; `runtime` for the evaluator. */
    public val source: String,
    /** Such as `runtime-error` or `no-root`. */
    public val code: String,
    public val component: String?,
    public val statementId: String?,
    /** Upstream's wording, naming the prop. */
    public val message: String,
    public val hint: String?,
)

/**
 * Something the parser found wrong with the program against its library: an
 * unknown component, a prop of the wrong type, a required prop left out. The
 * program is still shown as far as it can be; upstream reports these the
 * same way.
 */
public data class ValidationIssue(
    public val code: String,
    public val component: String,
    /** Where in the component, such as `/text`. */
    public val path: String,
    public val message: String,
    public val statementId: String?,
)

/**
 * A state variable whose value the store refused while a program was shown:
 * a declared starting value or a persisted value past the store's limits, for
 * instance. The rest of the store took its values; this one kept what it had.
 */
public class StateRefusal internal constructor(
    /** The state variable, with its `$`. */
    public val name: String,
    /** Why, with the core's kind. */
    public val error: OpenUIException,
) {
    override fun toString(): String = "StateRefusal($name, ${error.kind}: ${error.message})"
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun runtimeIssue(json: JsonElement): RuntimeIssue? {
    val issue = json as? JsonObject ?: return null
    return RuntimeIssue(
        source = issue.text("source").orEmpty(),
        code = issue.text("code").orEmpty(),
        component = issue.text("component"),
        statementId = issue.text("statementId"),
        message = issue.text("message").orEmpty(),
        hint = issue.text("hint"),
    )
}

internal fun validationIssue(json: JsonElement): ValidationIssue? {
    val issue = json as? JsonObject ?: return null
    return ValidationIssue(
        code = issue.text("code").orEmpty(),
        component = issue.text("component").orEmpty(),
        path = issue.text("path").orEmpty(),
        message = issue.text("message").orEmpty(),
        statementId = issue.text("statementId"),
    )
}
