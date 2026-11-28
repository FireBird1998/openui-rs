package dev.openui.compose

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.asCoroutineDispatcher
import java.math.BigDecimal
import java.math.BigInteger
import dev.openui.compose.ffi.buildMessage as coreBuildMessage
import java.net.IDN
import java.net.URI
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/*
 * A form field's rules, checked as upstream checks them: lang-core 1.1.0's
 * utils/validation.ts (reference/lang-core/src/utils/validation.ts), with
 * react-ui's structured rules object (`{required: true, minLength: 3}`). The
 * Rust core doesn't carry these, so this is a port, as OpenUINative's
 * Validation.swift is, and it makes the same choices where the JVM is not
 * JavaScript: `pattern` translates the JavaScript regular expression for
 * java.util.regex (below), and `url` follows the WHATWG URL parser for the
 * special schemes' authorities, numeric hosts included, without being a full
 * WHATWG parser.
 */

/**
 * The first rule [value] breaks, in upstream's words ("This field is
 * required", "Must be at least 3 characters", …); null when it keeps them
 * all. [rules] is a field's `rules` prop: a structured object such as
 * `{required: true, minLength: 3}`, as upstream's react-ui registers it
 * (a list of rule strings is ignored, as react-ui ignores it). A null
 * [value] is undefined. Rule names upstream doesn't know are skipped, as
 * upstream skips them. Internal, as OpenUINative keeps its checker: a
 * drawing reaches it through [LiveProgram.click].
 *
 * A `pattern` is written by the model and matched as JavaScript would
 * match it, which can take arbitrarily long (catastrophic backtracking); no
 * limit is set (#253), and a match once started can't be stopped. Call this
 * only on [PatternThread], never on the main thread.
 */
internal fun validationError(value: JsonElement?, rules: PropValue?): String? {
    for ((type, arg) in rulesOf(rules)) {
        check(value, type, arg)?.let { return it }
    }
    return null
}

/**
 * The one thread the library matches form patterns on (interim containment
 * until #253): made when first needed, a daemon so it never keeps the
 * process alive, and running nothing but form checks. A match that runs
 * without end holds this thread, and every other form check in the process
 * waits behind it, while the app's own threads and `Dispatchers.Default`
 * stay free.
 */
internal object PatternThread {
    const val NAME = "openui-form-patterns"
    val dispatcher by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, NAME).apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }
    /**
     * The turn on the thread, taken in order. A click waits for it here,
     * suspended and cancellable at once, rather than in the thread's queue,
     * where a cancelled click would still wait for the match ahead of it.
     */
    val turn = kotlinx.coroutines.sync.Mutex()
}

/** react-ui's `parseStructuredRules`: each key whose value isn't false or null, with its value unless it is true. */
internal fun rulesOf(rules: PropValue?): List<Pair<String, JsonElement?>> {
    val record = rules as? PropValue.Record ?: return emptyList()
    return record.fields.mapNotNull { field ->
        val json = (field.value as? PropValue.Scalar)?.json
        when {
            json == JsonNull || json == JsonPrimitive(false) -> null
            json == JsonPrimitive(true) -> field.name to null
            else -> field.name to field.value.json()
        }
    }
}

private fun check(value: JsonElement?, type: String, arg: JsonElement?): String? {
    val empty = isEmpty(value)
    return when (type) {
        "required" -> when {
            empty -> "This field is required"
            value is JsonObject && value.isNotEmpty() && value.values.all { it.isBoolean() } &&
                value.values.none { it == JsonPrimitive(true) } -> "At least one option is required"
            else -> null
        }
        "email" -> when {
            empty -> null
            value !is JsonPrimitive || !value.isString -> "Please enter a valid email"
            jsRegexMatches(emailPattern, value.content) == true -> null
            else -> "Please enter a valid email"
        }
        "url" -> when {
            empty -> null
            value is JsonPrimitive && value.isString && isUrl(value.content) -> null
            else -> "Please enter a valid URL"
        }
        "numeric" -> when {
            empty -> null
            value is JsonPrimitive && numberOf(value) != null -> null
            value is JsonPrimitive && value.isString && !jsParseFloat(value.content).isNaN() && jsTrim(value.content).isNotEmpty() -> null
            else -> "Must be a number"
        }
        "min", "max" -> {
            if (empty) return null
            // Upstream's `typeof value === "number" ? value : parseFloat(String(value))`.
            val n = (value as? JsonPrimitive)?.let(::numberOf) ?: jsParseFloat(jsString(value))
            if (n.isNaN()) return null
            val bound = jsNumber(arg)
            if (type == "min") {
                if (n >= bound) null else "Must be at least ${jsFormat(bound)}"
            } else {
                if (n <= bound) null else "Must be no more than ${jsFormat(bound)}"
            }
        }
        "minLength", "maxLength" -> {
            if (empty || value !is JsonPrimitive || !value.isString) return null
            val length = value.content.length.toDouble()
            val bound = jsNumber(arg)
            if (type == "minLength") {
                if (length >= bound) null else "Must be at least ${jsFormat(bound)} characters"
            } else {
                if (length <= bound) null else "Must be no more than ${jsFormat(bound)} characters"
            }
        }
        "pattern" -> {
            if (empty || value !is JsonPrimitive || !value.isString) return null
            val pattern = (arg as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (jsRegexMatches(pattern, value.content) == false) "Invalid format" else null
        }
        else -> null
    }
}

private fun JsonElement.isBoolean(): Boolean = this is JsonPrimitive && !isString && (content == "true" || content == "false")

private val jsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

/**
 * A JSON number's value; null for a string, a boolean, null, or a literal
 * that isn't a JSON number (one a caller forged), which then goes the way
 * of any other value that isn't a number.
 */
private fun numberOf(value: JsonPrimitive): Double? =
    if (value.isString || value == JsonNull || !jsonNumber.matches(value.content)) null else value.content.toDouble()

/**
 * Upstream's `isEmpty`: undefined, null, "", [], {}, or an object with a
 * `value` key whose value is empty (a form field's stored `{value,
 * componentType}`), unwrapped as deep as it goes without recursion.
 */
private fun isEmpty(value: JsonElement?): Boolean {
    var current = value
    while (current is JsonObject) {
        if ("value" !in current) return current.isEmpty()
        current = current["value"]
    }
    return when (current) {
        null, JsonNull -> true
        is JsonPrimitive -> current.isString && current.content.isEmpty()
        is JsonArray -> current.isEmpty()
        else -> false
    }
}

private const val emailPattern = "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$"

// The bits of JavaScript's conversions the rules lean on.

/** ECMAScript's WhiteSpace and LineTerminator, which `trim`, `\s` and `Number` use. */
private fun isJsSpace(c: Int): Boolean =
    (c in 0x09..0x0D) || c == 0x20 || c == 0xA0 || c == 0x1680 || (c in 0x2000..0x200A) ||
        c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000 || c == 0xFEFF

private const val jsSpaceClass = "\\x{0009}-\\x{000D}\\x{0020}\\x{00A0}\\x{1680}\\x{2000}-\\x{200A}\\x{2028}\\x{2029}\\x{202F}\\x{205F}\\x{3000}\\x{FEFF}"

/** `String.prototype.trim`. */
internal fun jsTrim(s: String): String {
    var start = 0
    var end = s.length
    while (start < end && isJsSpace(s[start].code)) start++
    while (end > start && isJsSpace(s[end - 1].code)) end--
    return s.substring(start, end)
}

private fun isDigit(c: Int): Boolean = c in 0x30..0x39

/** `parseFloat(s)`: the longest decimal number at the start, after whitespace; NaN when there is none. */
internal fun jsParseFloat(s: String): Double {
    var i = 0
    while (i < s.length && isJsSpace(s[i].code)) i++
    val start = i
    if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
    if (s.startsWith("Infinity", i)) return if (s[start] == '-') Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
    var mantissa = 0
    while (i < s.length && isDigit(s[i].code)) { i++; mantissa++ }
    if (i < s.length && s[i] == '.') {
        i++
        while (i < s.length && isDigit(s[i].code)) { i++; mantissa++ }
    }
    if (mantissa == 0) return Double.NaN
    var end = i
    if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
        i++
        if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
        val digits = i
        while (i < s.length && isDigit(s[i].code)) i++
        if (i > digits) end = i
    }
    return s.substring(start, end).toDouble()
}

/** `Number(x)` for a rule's argument, a JSON value. */
internal fun jsNumber(value: JsonElement?): Double = when (value) {
    null -> Double.NaN
    JsonNull -> 0.0
    is JsonPrimitive -> when {
        value.isString -> jsNumber(value.content)
        value.content == "true" -> 1.0
        value.content == "false" -> 0.0
        else -> numberOf(value) ?: jsNumber(value.content)
    }
    // Number(list) is Number(String(list)): null items join as "", so
    // Number([null]) is 0 and Number([null, null]) is NaN.
    is JsonArray -> jsNumber(jsString(value))
    is JsonObject -> Double.NaN
}

private val decimalLiteral = Regex("[+-]?(?:(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?|Infinity)")

/** `Number(s)`: the whole string, trimmed, as a numeric literal; "" is 0, anything else NaN. */
internal fun jsNumber(s: String): Double {
    val trimmed = jsTrim(s)
    if (trimmed.isEmpty()) return 0.0
    if (decimalLiteral.matches(trimmed)) {
        val sign = if (trimmed.startsWith("-")) -1.0 else 1.0
        val body = trimmed.removePrefix("+").removePrefix("-")
        return if (body == "Infinity") sign * Double.POSITIVE_INFINITY else trimmed.toDouble()
    }
    if (trimmed.length > 2 && trimmed[0] == '0') {
        val radix = when (trimmed[1]) {
            'x', 'X' -> 16
            'o', 'O' -> 8
            'b', 'B' -> 2
            else -> return Double.NaN
        }
        val digits = trimmed.substring(2)
        if (digits.any { Character.digit(it.code, radix) < 0 || it.code > 0x7F }) return Double.NaN
        return BigInteger(digits, radix).toDouble()
    }
    return Double.NaN
}

/**
 * `String(x)` of a JSON value; null (undefined) is "undefined". An array is
 * its items joined with commas, a null item empty and a nested array
 * joined the same way, walked without recursion however deep it nests.
 */
internal fun jsString(value: JsonElement?): String = when (value) {
    null -> "undefined"
    is JsonArray -> {
        val out = StringBuilder()
        // What is left to write, last first: values, and the commas between items.
        val pending = ArrayList<Any>()
        pending.add(value)
        while (pending.isNotEmpty()) {
            when (val next = pending.removeAt(pending.size - 1)) {
                Separator -> out.append(',')
                is JsonArray -> for (i in next.indices.reversed()) {
                    pending.add(next[i])
                    if (i > 0) pending.add(Separator)
                }
                JsonNull -> {}
                else -> out.append(scalarString(next as JsonElement))
            }
        }
        out.toString()
    }
    else -> scalarString(value)
}

private object Separator

private fun scalarString(value: JsonElement): String = when (value) {
    JsonNull -> "null"
    is JsonPrimitive -> when {
        value.isString -> value.content
        else -> numberOf(value)?.let(::jsFormat) ?: value.content
    }
    is JsonObject -> "[object Object]"
    is JsonArray -> jsString(value)
}

/**
 * A number as JavaScript's `String(n)` writes it, by the core: the core's
 * message writer writes a context number as `JSON.stringify` does
 * (CONFORMANCE.md, "Message format"), so the number is handed to it exactly
 * (every digit of the double, which reads back as the same double) and its
 * text read back. Not Kotlin's `Double.toString`, which on ART is not the
 * shortest text (2e23 as 1.9999999999999998E23). NaN and the infinities,
 * which JSON can't carry, and zero (both signs are "0") are written here.
 */
internal fun jsFormat(n: Double): String {
    if (n.isNaN()) return "NaN"
    if (n.isInfinite()) return if (n > 0) "Infinity" else "-Infinity"
    if (n == 0.0) return "0"
    val built = core { coreBuildMessage("{\"content\":\"\",\"context\":" + BigDecimal(n).toString() + "}") }
    return built.substring(built.lastIndexOf('\n') + 1)
}

// JavaScript regular expressions on java.util.regex.

/**
 * Whether JavaScript's `new RegExp(pattern).test(text)` (no flags) is true;
 * null when the pattern doesn't compile, which upstream treats as no error.
 * The pattern is translated where java.util.regex reads it differently:
 * `\d`, `\s`, `\w` and their negations, `\b` and `\B` as JavaScript's ASCII
 * or ECMAScript classes; `.` and `$` without the multiline flag; a class
 * that is empty, negated empty or holds `[` or `&&`; `{` and `}` that aren't
 * a quantifier; the identity escapes of letters with no meaning; Annex B's
 * `\N` where there is no group N (an octal escape, or the digit itself for
 * 8 and 9); and `\k<name>` in a pattern with no named group (the letters
 * themselves). What JavaScript refuses (bare inline flags, atomic groups,
 * possessive quantifiers) doesn't compile. Not translated, so not as
 * JavaScript: a pattern matched against UTF-16 units one by one where Java
 * reads a whole pair as one character, a backreference to a group not yet
 * matched (empty in JavaScript, a failure in Java), group names outside ASCII
 * letters and digits, and a lookbehind without a bounded length (JavaScript
 * takes it; Java and ICU refuse it, so it checks nothing).
 *
 * A match that runs out of stack (java.util.regex recurses where JavaScript
 * keeps a stack of its own, and V8 throws a RangeError there, which
 * upstream's `try` treats as no error) is no error too.
 */
internal fun jsRegexMatches(pattern: String, text: String): Boolean? {
    val translated = translateJsRegex(pattern) ?: return null
    val compiled = try {
        Pattern.compile(translated)
    } catch (_: PatternSyntaxException) {
        return null
    }
    return try {
        compiled.matcher(text).find()
    } catch (_: StackOverflowError) {
        null
    }
}

private fun isAsciiLetter(c: Int): Boolean = (c in 0x41..0x5A) || (c in 0x61..0x7A)
private fun isHex(c: Int): Boolean = isDigit(c) || (c in 0x41..0x46) || (c in 0x61..0x66)

/** The JavaScript pattern for java.util.regex; null for one JavaScript itself refuses. */
internal fun translateJsRegex(pattern: String): String? {
    val word = "[A-Za-z0-9_]"
    val (groups, named) = capturingGroups(pattern)
    val out = StringBuilder()
    var inClass = false
    var i = 0
    // Whether the last thing written can take a quantifier, and whether it was one.
    var afterQuantifier = false
    fun quantifierEnd(from: Int): Int {
        // `{n}`, `{n,}` or `{n,m}` from [from] (at `{`): the index after it, or -1.
        var j = from + 1
        val digitsStart = j
        while (j < pattern.length && isDigit(pattern[j].code)) j++
        if (j == digitsStart) return -1
        if (j < pattern.length && pattern[j] == ',') {
            j++
            while (j < pattern.length && isDigit(pattern[j].code)) j++
        }
        return if (j < pattern.length && pattern[j] == '}') j + 1 else -1
    }
    while (i < pattern.length) {
        val c = pattern[i]
        i++
        val wasQuantifier = afterQuantifier
        afterQuantifier = false
        if (c == '\\' && i < pattern.length) {
            val e = pattern[i]
            i++
            when (e) {
                'd' -> out.append("[0-9]")
                'D' -> out.append("[^0-9]")
                's' -> out.append("[").append(jsSpaceClass).append("]")
                'S' -> out.append("[^").append(jsSpaceClass).append("]")
                'w' -> out.append(word)
                'W' -> out.append("[^A-Za-z0-9_]")
                'b' -> out.append(if (inClass) "\\x{08}" else "(?:(?<=$word)(?!$word)|(?<!$word)(?=$word))")
                'B' -> out.append(if (inClass) "B" else "(?:(?<=$word)(?=$word)|(?<!$word)(?!$word))")
                'v' -> out.append("\\x{0B}")
                'f', 'n', 'r', 't' -> out.append('\\').append(e)
                'c' -> if (i < pattern.length && isAsciiLetter(pattern[i].code)) {
                    out.append("\\c").append(pattern[i])
                    i++
                } else {
                    out.append("\\\\c")
                }
                'x' -> if (i + 1 < pattern.length && isHex(pattern[i].code) && isHex(pattern[i + 1].code)) {
                    out.append("\\x").append(pattern, i, i + 2)
                    i += 2
                } else {
                    out.append('x')
                }
                'u' -> if (i + 3 < pattern.length && (i until i + 4).all { isHex(pattern[it].code) }) {
                    out.append("\\x{").append(pattern, i, i + 4).append('}')
                    i += 4
                } else {
                    out.append('u')
                }
                '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
                    // Annex B: a backreference when the pattern has that many
                    // groups (all its digits are the number), else an octal
                    // escape, or 8 and 9 themselves.
                    var end = i
                    while (end < pattern.length && isDigit(pattern[end].code)) end++
                    val number = pattern.substring(i - 1, end).toBigInteger()
                    if (!inClass && e != '0' && number <= BigInteger.valueOf(groups.toLong())) {
                        out.append("(?:\\").append(number).append(')')
                        i = end
                    } else if (e == '8' || e == '9') {
                        out.append(e)
                    } else {
                        // Up to three octal digits while the value stays within 0o377.
                        var value = e.code - 0x30
                        while (i < pattern.length && pattern[i].code in 0x30..0x37 && value * 8 + (pattern[i].code - 0x30) <= 0xFF) {
                            value = value * 8 + (pattern[i].code - 0x30)
                            i++
                        }
                        out.append("\\x{").append(value.toString(16)).append('}')
                    }
                }
                'k' -> if (named && i < pattern.length && pattern[i] == '<' && !inClass) out.append("\\k") else out.append('k')
                else -> when {
                    // A letter with no meaning in JavaScript stands for itself;
                    // in Java it may mean something (\h, \R, \Q) or not compile.
                    isAsciiLetter(e.code) -> out.append(e)
                    else -> out.append('\\').append(e)
                }
            }
        } else if (c == '\\') {
            return null // a pattern may not end in a backslash
        } else if (inClass) {
            when (c) {
                ']' -> {
                    out.append(']')
                    inClass = false
                }
                '[' -> out.append("\\[")
                '&' -> out.append("\\&")
                else -> out.append(c)
            }
        } else {
            when (c) {
                '[' -> when {
                    i < pattern.length && pattern[i] == ']' -> {
                        out.append("(?!)")
                        i++
                    }
                    i + 1 < pattern.length && pattern[i] == '^' && pattern[i + 1] == ']' -> {
                        out.append("[\\s\\S]")
                        i += 2
                    }
                    else -> {
                        out.append('[')
                        if (i < pattern.length && pattern[i] == '^') {
                            out.append('^')
                            i++
                        }
                        inClass = true
                    }
                }
                ']' -> out.append("\\]")
                '}' -> out.append("\\}")
                '{' -> {
                    val end = quantifierEnd(i - 1)
                    if (end < 0) {
                        out.append("\\{")
                    } else {
                        if (wasQuantifier) return null
                        out.append(pattern, i - 1, end)
                        i = end
                        afterQuantifier = true
                    }
                }
                '*', '+', '?' -> {
                    // A quantifier after a quantifier: `?` makes it lazy, as in
                    // both; `+` makes it possessive in Java, which JavaScript refuses.
                    if (wasQuantifier && c != '?') return null
                    out.append(c)
                    afterQuantifier = !wasQuantifier
                }
                '.' -> out.append("[^\\n\\r\\x{2028}\\x{2029}]")
                '$' -> out.append("\\z")
                '(' -> {
                    if (i < pattern.length && pattern[i] == '?') {
                        val rest = pattern.substring(i + 1)
                        val allowed = rest.startsWith(":") || rest.startsWith("=") || rest.startsWith("!") ||
                            rest.startsWith("<=") || rest.startsWith("<!") || rest.startsWith("<") ||
                            Regex("^[ims]*(-[ims]*)?:").containsMatchIn(rest) && rest[0] != ':'
                        if (!allowed) return null
                    }
                    out.append('(')
                }
                else -> out.append(c)
            }
        }
    }
    return out.toString()
}

/**
 * How many capturing groups [pattern] has, wherever they are (JavaScript
 * counts them all before reading a backreference), and whether any is named.
 */
private fun capturingGroups(pattern: String): Pair<Int, Boolean> {
    var count = 0
    var named = false
    var inClass = false
    var i = 0
    while (i < pattern.length) {
        val c = pattern[i]
        when {
            c == '\\' -> i++
            inClass -> if (c == ']') inClass = false
            c == '[' -> inClass = true
            c == '(' -> if (i + 1 < pattern.length && pattern[i + 1] == '?') {
                if (pattern.startsWith("?<", i + 1) && !pattern.startsWith("?<=", i + 1) && !pattern.startsWith("?<!", i + 1)) {
                    count++
                    named = true
                }
            } else {
                count++
            }
        }
        i++
    }
    return count to named
}

// URLs, as WHATWG's parser decides for the special schemes.

private val specialSchemes = setOf("http", "https", "ws", "wss", "ftp")

/** Whether JavaScript's `new URL(s)` succeeds, as OpenUINative's `isURL` decides it. */
internal fun isUrl(s: String): Boolean {
    // WHATWG strips ASCII tab, LF and CR throughout, and C0 controls and space at the ends.
    val text = s.filter { it != '\t' && it != '\n' && it != '\r' }
    var start = 0
    var end = text.length
    while (start < end && text[start].code <= 0x20) start++
    while (end > start && text[end - 1].code <= 0x20) end--
    val trimmed = text.substring(start, end)
    val colon = trimmed.indexOf(':')
    if (colon <= 0) return false
    val schemeText = trimmed.substring(0, colon)
    if (!isAsciiLetter(schemeText[0].code)) return false
    if (!schemeText.all { isAsciiLetter(it.code) || isDigit(it.code) || it == '+' || it == '-' || it == '.' }) return false
    val scheme = schemeText.lowercase()
    if (scheme !in specialSchemes) return true
    var restStart = colon + 1
    while (restStart < trimmed.length && (trimmed[restStart] == '/' || trimmed[restStart] == '\\')) restStart++
    var authorityEnd = restStart
    while (authorityEnd < trimmed.length && trimmed[authorityEnd] !in "/\\?#") authorityEnd++
    val authority = trimmed.substring(restStart, authorityEnd)
    val hostPort = authority.substring(authority.lastIndexOf('@') + 1)
    if (hostPort.isEmpty()) return false
    var host = hostPort
    var port: String? = null
    if (hostPort.startsWith("[")) {
        val close = hostPort.indexOf(']')
        if (close < 0) return false
        host = hostPort.substring(0, close + 1)
        val tail = hostPort.substring(close + 1)
        if (tail.isNotEmpty()) {
            if (tail[0] != ':') return false
            port = tail.substring(1)
        }
    } else {
        val portColon = hostPort.lastIndexOf(':')
        if (portColon >= 0) {
            host = hostPort.substring(0, portColon)
            port = hostPort.substring(portColon + 1)
        }
    }
    if (host.isEmpty() || host.any { it.isWhitespace() || it.code == 0 }) return false
    if (!port.isNullOrEmpty()) {
        if (!port.all { isDigit(it.code) }) return false
        val n = port.toBigInteger()
        if (n > BigInteger.valueOf(65535)) return false
    }
    if (host.startsWith("[")) {
        return try {
            URI("$scheme://$host").host != null
        } catch (_: Exception) {
            false
        }
    }
    // A special host is percent-decoded before its forbidden code points and
    // IPv4 numbers are checked.
    val decoded = percentDecoded(host) ?: return false
    if (decoded.isEmpty()) return false
    if (decoded.any { it.code <= 0x20 || it.code == 0x7F || it in "#%/:<>?@[\\]^|" }) return false
    // A lone surrogate reaches WHATWG's parser as U+FFFD, which no domain may hold.
    if (loneSurrogateAt(decoded) >= 0 || '�' in decoded) return false
    val parts = decoded.split('.').toMutableList()
    if (parts.last().isEmpty()) parts.removeAt(parts.size - 1)
    val last = parts.lastOrNull() ?: return false
    val hexNumber = last.lowercase().startsWith("0x") && last.substring(2).all { isHex(it.code) }
    val endsInNumber = hexNumber || ipv4Number(last) != null || (last.isNotEmpty() && last.all { isDigit(it.code) })
    if (endsInNumber) {
        if (parts.size > 4) return false
        val numbers = parts.map { ipv4Number(it) ?: return false }
        if (numbers.dropLast(1).any { it > 255u }) return false
        val final = numbers.last()
        return final < (1uL shl (8 * (5 - numbers.size)))
    }
    // An ACE label must decode: java.net.IDN gives one back unchanged when it doesn't.
    for (part in parts) {
        if (part.lowercase().startsWith("xn--")) {
            val unicode = try {
                IDN.toUnicode(part, IDN.ALLOW_UNASSIGNED)
            } catch (_: Exception) {
                return false
            }
            if (unicode.equals(part, ignoreCase = true)) return false
        }
    }
    return true
}

/** [host] with each `%XX` decoded, read as UTF-8; null when a `%` isn't followed by two hex digits or the bytes aren't UTF-8. */
private fun percentDecoded(host: String): String? {
    if ('%' !in host) return host
    val bytes = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < host.length) {
        val c = host[i]
        if (c == '%') {
            if (i + 2 >= host.length || !isHex(host[i + 1].code) || !isHex(host[i + 2].code)) return null
            bytes.write(host.substring(i + 1, i + 3).toInt(16))
            i += 3
        } else {
            // A whole pair is one character; a lone surrogate is written as `?`, which no host may hold.
            val next = if (c.isHighSurrogate() && i + 1 < host.length && host[i + 1].isLowSurrogate()) i + 2 else i + 1
            bytes.write(host.substring(i, next).toByteArray(Charsets.UTF_8))
            i = next
        }
    }
    val decoder = Charsets.UTF_8.newDecoder()
    return try {
        decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}

/** A WHATWG IPv4 number: decimal, octal with a leading zero, or hex with 0x; null when it isn't one or overflows. */
private fun ipv4Number(text: String): ULong? {
    if (text.isEmpty()) return null
    var digits = text
    var radix = 10
    if (digits.lowercase().startsWith("0x")) {
        digits = digits.substring(2)
        radix = 16
    } else if (digits.length >= 2 && digits[0] == '0') {
        digits = digits.substring(1)
        radix = 8
    }
    if (digits.isEmpty()) return 0u
    if (!digits.all { it.code <= 0x7F && Character.digit(it.code, radix) >= 0 }) return null
    return digits.toULongOrNull(radix)
}
