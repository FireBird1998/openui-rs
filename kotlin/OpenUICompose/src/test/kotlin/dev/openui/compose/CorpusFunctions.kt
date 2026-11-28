package dev.openui.compose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicInteger

/*
 * The library functions of the recorded corpus, written in Kotlin and run
 * by the core through a live program's host-function path, as upstream's
 * harness ran them in JavaScript: each name's recipe in
 * conformance/function-implementations.json, done as
 * reference/function-implementations.ts does it, with JavaScript's own
 * conversions (Number, String, toFixed), so the record can be compared.
 */

/**
 * A defined function for each function of a corpus library's JSON Schema,
 * with its recipe as the implementation, counting its calls in [counts]
 * (every name there from the start, in the schema's order).
 */
fun corpusFunctions(schema: JsonObject, counts: MutableMap<String, AtomicInteger>): List<DefinedFunction> {
    val recipes = load("function-implementations.json").obj()
    return schema["functions"].obj().keys.map { name ->
        val recipe = recipes[name].obj().also { check(it.isNotEmpty()) { "No corpus implementation for $name" } }
        val count = AtomicInteger().also { counts[name] = it }
        val run = recipe(recipe)
        defineFunction(name, "", emptyList()) { args -> count.incrementAndGet(); run(args) }
    }
}

private fun recipe(recipe: JsonObject): FunctionImplementation {
    val key = recipe["key"].text().orEmpty()
    val value = recipe["value"]
    return when (val op = recipe["op"].text()) {
        "args" -> { args -> args }
        "get" -> { args -> args[key] }
        "constant" -> { _ -> value }
        "undefined" -> { _ -> null }
        "throw" -> { _ -> throw Exception(jsString(value)) }
        "repeat" -> { _ -> JsonPrimitive("x".repeat(jsNumber(value).toInt())) }
        "deep" -> { _ ->
            var deep: JsonElement = JsonNull
            repeat(jsNumber(value).toInt()) { deep = JsonArray(listOf(deep)) }
            deep
        }
        "twice" -> { args -> JsonPrimitive(jsNumber(args[key]) * 2) }
        "percent" -> { args -> JsonPrimitive(toFixed1(jsNumber(args["part"]) / jsNumber(args["total"]) * 100) + "%") }
        "sum" -> { args ->
            val numbers = args["numbers"].nullish() ?: JsonArray(emptyList())
            if (numbers !is JsonArray) throw Exception("numbers must be an array")
            var sum = 0.0
            for (n in numbers) sum += jsNumber(n)
            JsonPrimitive(jsString(args["label"].nullish() ?: JsonPrimitive("")) + jsNumberText(sum))
        }
        "upper" -> { args ->
            JsonPrimitive(jsString(args["s"].nullish() ?: args["text"].nullish() ?: JsonPrimitive("")).uppercase())
        }
        "format" -> { args ->
            JsonPrimitive(jsString(args["label"].nullish() ?: JsonPrimitive("")) +
                jsString(args["value"].nullish() ?: JsonPrimitive("")))
        }
        else -> error("Unknown implementation $op")
    }
}

/** JavaScript's `??`: undefined (null here) and `null` are nullish. */
private fun JsonElement?.nullish(): JsonElement? = if (this == null || this == JsonNull) null else this

/** JavaScript's `Number(value)`; null is `undefined`. */
private fun jsNumber(value: JsonElement?): Double = when (value) {
    null -> Double.NaN
    JsonNull -> 0.0
    is JsonPrimitive -> when {
        value.isString -> stringToNumber(value.content)
        value.booleanOrNull != null -> if (value.booleanOrNull == true) 1.0 else 0.0
        else -> value.content.toDouble()
    }
    is JsonArray -> stringToNumber(jsString(value))
    is JsonObject -> Double.NaN
}

private val decimal = Regex("[+-]?(\\d+\\.?\\d*([eE][+-]?\\d+)?|\\.\\d+([eE][+-]?\\d+)?)")

/** JavaScript's StringToNumber. */
private fun stringToNumber(text: String): Double {
    val s = text.trim()
    return when {
        s.isEmpty() -> 0.0
        s == "Infinity" || s == "+Infinity" -> Double.POSITIVE_INFINITY
        s == "-Infinity" -> Double.NEGATIVE_INFINITY
        decimal.matches(s) -> s.toDouble()
        s.length > 2 && s[0] == '0' && (s[1] == 'x' || s[1] == 'X') -> radix(s.substring(2), 16)
        s.length > 2 && s[0] == '0' && (s[1] == 'o' || s[1] == 'O') -> radix(s.substring(2), 8)
        s.length > 2 && s[0] == '0' && (s[1] == 'b' || s[1] == 'B') -> radix(s.substring(2), 2)
        else -> Double.NaN
    }
}

private fun radix(digits: String, base: Int): Double =
    digits.toBigIntegerOrNull(base)?.takeIf { it.signum() >= 0 }?.toDouble() ?: Double.NaN

/** JavaScript's `String(value)`; null is `undefined`. */
private fun jsString(value: JsonElement?): String = when (value) {
    null -> "undefined"
    JsonNull -> "null"
    is JsonPrimitive -> when {
        value.isString -> value.content
        value.booleanOrNull != null -> value.content
        else -> jsNumberText(value.content.toDouble())
    }
    is JsonArray -> value.joinToString(",") { if (it == JsonNull) "" else jsString(it) }
    is JsonObject -> "[object Object]"
}

/** JavaScript's Number::toString: the shortest digits, in its layout. */
private fun jsNumberText(n: Double): String {
    if (n.isNaN()) return "NaN"
    if (n.isInfinite()) return if (n > 0) "Infinity" else "-Infinity"
    if (n == 0.0) return "0"
    val sign = if (n < 0) "-" else ""
    val shortest = BigDecimal(java.lang.Double.toString(Math.abs(n))).stripTrailingZeros()
    val digits = shortest.unscaledValue().toString()
    val k = digits.length
    val e = k - shortest.scale() // the value is 0.digits × 10^e
    val body = when {
        e in k..21 -> digits + "0".repeat(e - k)
        e in 1..21 -> digits.substring(0, e) + "." + digits.substring(e)
        e in -5..0 -> "0." + "0".repeat(-e) + digits
        else -> {
            val exponent = e - 1
            val mantissa = if (k == 1) digits else digits[0] + "." + digits.substring(1)
            mantissa + "e" + (if (exponent >= 0) "+" else "-") + Math.abs(exponent)
        }
    }
    return sign + body
}

/** JavaScript's `x.toFixed(1)`. */
private fun toFixed1(x: Double): String {
    if (x.isNaN()) return "NaN"
    if (Math.abs(x) >= 1e21) return jsNumberText(x)
    if (x < 0) return "-" + toFixed1(-x)
    return BigDecimal(x).setScale(1, RoundingMode.HALF_UP).toPlainString()
}
