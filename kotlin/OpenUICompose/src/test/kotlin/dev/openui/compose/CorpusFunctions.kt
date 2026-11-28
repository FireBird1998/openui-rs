package dev.openui.compose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigDecimal
import java.math.MathContext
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
internal fun jsNumber(value: JsonElement?): Double = when (value) {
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

/**
 * JavaScript's StrWhiteSpaceChar: WhiteSpace (tab, vertical tab, form feed,
 * the BOM and every Zs space) and LineTerminator. Kotlin's `trim` also takes
 * U+001C to U+001F and the other Unicode whitespace, which JavaScript doesn't.
 */
private fun isJsSpace(c: Char): Boolean = when (c.code) {
    0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF -> true
    in 0x2000..0x200A -> true
    else -> false
}

/** JavaScript's StringToNumber. */
private fun stringToNumber(text: String): Double {
    val s = text.trim(::isJsSpace)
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

/** Digits of [base] in ASCII only, as JavaScript reads them; Kotlin's parser takes any Unicode digit. */
private fun radix(digits: String, base: Int): Double {
    val ascii = digits.all { c ->
        val d = when (c.code) {
            in 0x30..0x39 -> c.code - 0x30
            in 0x41..0x5A -> c.code - 0x41 + 10
            in 0x61..0x7A -> c.code - 0x61 + 10
            else -> base
        }
        d < base
    }
    return if (ascii) java.math.BigInteger(digits, base).toDouble() else Double.NaN
}

/** JavaScript's `String(value)`; null is `undefined`. */
internal fun jsString(value: JsonElement?): String = when (value) {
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

/**
 * JavaScript's Number::toString: the fewest significant digits that read
 * back as the same double (the nearest such decimal), in JavaScript's
 * layout. Java's `Double.toString` keeps at least two digits for some
 * values (`4.9E-324` where JavaScript writes `5e-324`), so the digits are
 * found here: the exact value rounded to 1, 2, … 17 digits until one
 * round-trips.
 */
internal fun jsNumberText(n: Double): String {
    if (n.isNaN()) return "NaN"
    if (n.isInfinite()) return if (n > 0) "Infinity" else "-Infinity"
    if (n == 0.0) return "0"
    val sign = if (n < 0) "-" else ""
    val exact = BigDecimal(Math.abs(n))
    val shortest = (1..17).asSequence().map { exact.round(MathContext(it, RoundingMode.HALF_EVEN)) }
        .first { it.toDouble() == Math.abs(n) }.stripTrailingZeros()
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
