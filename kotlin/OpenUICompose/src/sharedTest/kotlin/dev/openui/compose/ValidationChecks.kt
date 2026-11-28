package dev.openui.compose

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * A form's rules as upstream's lang-core checks them, case by case, shared
 * by the JVM test (FormValidationTest) and the instrumented one
 * (ValidationDeviceTest), so the port is held to the same answers on
 * HotSpot and on ART, whose regular expressions (ICU) and number text
 * differ. Each case is a rules object (JSON), a value (JSON; null for
 * undefined) and upstream's message, null where the value keeps the rules.
 * The pattern, number and URL answers are JavaScript's: V8's, recorded
 * for the #261 review (`new RegExp(p).test(t)`, `String(Number(s))`,
 * `new URL(u)`), or OpenUINative's cases.
 */
object ValidationChecks {
    class Case(val rules: String, val value: String?, val error: String?)

    /** OpenUINative's forty rule cases (FormValidationTests.swift), with upstream's messages. */
    val rules = listOf(
        Case("""{"required": true}""", "\"\"", "This field is required"),
        Case("""{"required": true}""", "\"x\"", null),
        Case("""{"required": false}""", "\"\"", null),
        Case("""{"email": true}""", "\"a@b\"", "Please enter a valid email"),
        Case("""{"email": true}""", "\"a@b.co\"", null),
        Case("""{"email": true}""", "\"\"", null),
        Case("""{"url": true}""", "\"example.com\"", "Please enter a valid URL"),
        Case("""{"url": true}""", "\"https://example.com/a\"", null),
        Case("""{"numeric": true}""", "\"12abc\"", null),
        Case("""{"numeric": true}""", "\"abc\"", "Must be a number"),
        Case("""{"min": 5}""", "\"4\"", "Must be at least 5"),
        Case("""{"min": 5}""", "5", null),
        Case("""{"max": 5}""", "\"6\"", "Must be no more than 5"),
        Case("""{"minLength": 3}""", "\"ab\"", "Must be at least 3 characters"),
        Case("""{"maxLength": 3}""", "\"abcd\"", "Must be no more than 3 characters"),
        Case("""{"maxLength": 3}""", "\"abc\"", null),
        Case("""{"pattern": "^[a-z]+$"}""", "\"abc1\"", "Invalid format"),
        Case("""{"pattern": "^[a-z]+$"}""", "\"abc\"", null),
        Case("""["required", "minLength:3"]""", "\"ab\"", null),
        Case("""["required", "minLength:3"]""", "\"abc\"", null),
        Case("""{"pattern": "^\\d+$"}""", "\"١٢\"", "Invalid format"),
        Case("""{"pattern": "^\\d+$"}""", "\"12\"", null),
        Case("""{"pattern": "^[\\d]+$"}""", "\"١٢\"", "Invalid format"),
        Case("""{"pattern": "^a$"}""", "\"a\\n\"", "Invalid format"),
        Case("""{"email": true}""", "\"a@b.co\\n\"", "Please enter a valid email"),
        Case("""{"url": true}""", "\"http://user@\"", "Please enter a valid URL"),
        Case("""{"url": true}""", "\"http://host:99999\"", "Please enter a valid URL"),
        Case("""{"url": true}""", "\"\\u00a0http://host\"", "Please enter a valid URL"),
        Case("""{"url": true}""", "\" http://user@host:65535 \"", null),
        Case("""["required"]""", "\"\"", null),
        Case("""{"pattern": "^\\D+$"}""", "\"١٢\"", null),
        Case("""{"pattern": "^\\D+$"}""", "\"12\"", "Invalid format"),
        Case("""{"pattern": "^[\\D]+$"}""", "\"١٢\"", null),
        Case("""{"pattern": "^\\$$"}""", "\"$\"", null),
        Case("""{"pattern": "^[$]$"}""", "\"$\"", null),
        Case("""{"pattern": "["}""", "\"abc\"", null),
        // JavaScript's word characters are ASCII.
        Case("""{"pattern": "^\\w+$"}""", "\"é\"", "Invalid format"),
        Case("""{"url": true}""", "\"http:\\r\\n//host\"", null),
        Case("""{"url": true}""", "\"http://host:65536\"", "Please enter a valid URL"),
        Case("""{"unknown": true}""", "\"\"", null),
    )

    /** A rule's argument is a number as `Number()` reads it, and a bound is written as `String(n)` writes it. */
    val numbers = listOf(
        Case("""{"min": "0x10"}""", "15", "Must be at least 16"),
        Case("""{"min": " 2 "}""", "1", "Must be at least 2"),
        Case("""{"min": ""}""", "-1", "Must be at least 0"),
        Case("""{"min": "1e3"}""", "999", "Must be at least 1000"),
        Case("""{"min": "0x1p3"}""", "1", "Must be at least NaN"),
        Case("""{"max": 0.1}""", "1", "Must be no more than 0.1"),
        Case("""{"max": 1e21}""", "1e22", "Must be no more than 1e+21"),
        Case("""{"max": 0.0000001}""", "1", "Must be no more than 1e-7"),
        Case("""{"max": 0.000001}""", "1", "Must be no more than 0.000001"),
        Case("""{"max": 2e23}""", "1e24", "Must be no more than 2e+23"),
        Case("""{"min": 1e300}""", "5e-324", "Must be at least 1e+300"),
        Case("""{"max": 5e-324}""", "1", "Must be no more than 5e-324"),
        Case("""{"max": 1.7976931348623157e308}""", "\"Infinity\"", "Must be no more than 1.7976931348623157e+308"),
        Case("""{"max": 123456789012345680000}""", "1e30", "Must be no more than 123456789012345680000"),
        Case("""{"max": 0.3333333333333333}""", "1", "Must be no more than 0.3333333333333333"),
        Case("""{"max": [5]}""", "6", "Must be no more than 5"),
        Case("""{"minLength": null}""", "\"\"", null),
        Case("""{"minLength": "x"}""", "\"ab\"", "Must be at least NaN characters"),
        Case("""{"min": 5}""", "\"6 apples\"", null),
        Case("""{"min": 5}""", "\"apples\"", null),
        Case("""{"numeric": true}""", "\" \"", "Must be a number"),
        Case("""{"numeric": true}""", "\"Infinity\"", null),
        // A boolean or a list is a number only through String() and parseFloat: NaN, so the rule passes.
        Case("""{"min": 1}""", "true", null),
        Case("""{"max": 1}""", "[true]", null),
        Case("""{"min": [true]}""", "\"5\"", "Must be at least NaN"),
        Case("""{"max": 1}""", "[[0], [3]]", null),
        Case("""{"max": 1}""", "[[7]]", "Must be no more than 1"),
        Case("""{"numeric": true}""", "true", "Must be a number"),
        // Number(list) is Number(String(list)), whose null items join as "" (V8, node 22.23.5,
        // and upstream's validation.ts run on it): Number([null]) and Number([[null]]) are 0,
        // Number([null, null]) and Number([1, [null]]) are NaN.
        Case("""{"min": [null]}""", "-1", "Must be at least 0"),
        Case("""{"min": [null]}""", "5", null),
        Case("""{"minLength": [null]}""", "\"x\"", null),
        Case("""{"maxLength": [null]}""", "\"x\"", "Must be no more than 0 characters"),
        Case("""{"maxLength": [null]}""", "\"\"", null),
        Case("""{"min": [[null]]}""", "-1", "Must be at least 0"),
        Case("""{"min": [null, null]}""", "5", "Must be at least NaN"),
        Case("""{"min": [1, [null]]}""", "5", "Must be at least NaN"),
    )

    /** `new RegExp(pattern).test(value)`, as V8 answered it; null where V8 refused the pattern. */
    val patterns: List<Triple<String, String, Boolean?>> = listOf(
        // Annex B: a brace that isn't a quantifier, an identity escape, `]` alone.
        Triple("^a{$", "a{", true), Triple("^a{,2}$", "a{,2}", true), Triple("^\\q$", "q", true),
        Triple("^]$", "]", true), Triple("^[a&&b]$", "&", true), Triple("^\\v$", "\u000B", true),
        Triple("^.$", "\u0085", true), Triple("^.$", "\n", false), Triple("a$", "a\n", false),
        Triple("^[^]$", "\n", true), Triple("[]", "a", false),
        Triple("^\\s$", "\u00A0", true), Triple("^\\s$", "\uFEFF", true), Triple("^\\s$", "\u0085", false),
        Triple("^a++$", "b", null), Triple("(?>a)", "b", null), Triple("(?i)a", "b", null), Triple("a\\", "b", null),
        Triple("^(?i:a)$", "A", true), Triple("\\bb", "ab", false),
        // Annex B's \N with no group N: an octal escape, or 8 and 9 themselves (#261 review, V8).
        Triple("a\\2", "a\u0002", true), Triple("a\\2", "a", false), Triple("(a)\\2", "a\u0002", true),
        Triple("^\\1a$", "a", false), Triple("\\8", "8", true), Triple("\\12", "\n", true),
        Triple("[\\1]", "\u0001", true), Triple("[\\8]", "8", true), Triple("\\01", "\u0001", true),
        Triple("^(a)\\1$", "aa", true), Triple("^(a)(b)\\2$", "abb", true),
        // \k<name> in a pattern with no named group is the letters themselves.
        Triple("\\k<a>", "k<a>", true), Triple("\\k<a>", "zz", false), Triple("^(?<a>x)\\k<a>$", "xx", true),
    )

    /** `new URL(u)`: whether it parses. */
    val urls = listOf(
        "mailto:ann@example.com" to true, "custom+scheme:anything" to true, "1http://x" to false,
        "http://[::1]:8080/" to true, "http://[::zz]/" to false, "http://0x7f.1/" to true,
        "http://256.256.256.256/" to false, "http://1.2.3.4.5/" to false, "http://4294967295/" to true,
        "http://4294967296/" to false, "http://exa mple.com/" to false, "http://a%20b/" to false,
        "http://xn--nxasmq6b/" to true, "https://\uD800.com/" to false,
        "ws://host:0/" to true, "ftp://host:/" to true,
    )

    private fun rulesOf(json: String): PropValue = propValue(Json.parseToJsonElement(json))

    private fun valueOf(json: String?): JsonElement? = json?.let { Json.parseToJsonElement(it) }

    /** Every case whose answer isn't upstream's, said so it can be read. */
    fun mismatches(): List<String> {
        val wrong = mutableListOf<String>()
        for (case in rules + numbers) {
            val got = validationError(valueOf(case.value), rulesOf(case.rules))
            if (got != case.error) wrong += "${case.rules} with ${case.value}: $got, upstream's ${case.error}"
        }
        for ((pattern, value, matches) in patterns) {
            val rules = propValue(kotlinx.serialization.json.JsonObject(mapOf("pattern" to JsonPrimitive(pattern))))
            val expected = if (matches == false) "Invalid format" else null
            val got = validationError(JsonPrimitive(value), rules)
            if (got != expected) wrong += "/$pattern/ on ${JsonPrimitive(value)}: $got, JavaScript's $expected"
        }
        for ((url, valid) in urls) {
            val got = validationError(JsonPrimitive(url), rulesOf("""{"url": true}"""))
            if ((got == null) != valid) wrong += "$url: $got, WHATWG's ${if (valid) "valid" else "invalid"}"
        }
        return wrong
    }

    /** A value nested 100,000 deep, through every rule that reads it as a number or text: no stack overflow, upstream's answer. */
    fun deepValues(): List<String> {
        var deep: JsonElement = JsonPrimitive(7)
        repeat(100_000) { deep = JsonArray(listOf(deep)) }
        val wrong = mutableListOf<String>()
        for ((rules, expected) in listOf(
            """{"min": 1}""" to null, """{"max": 1}""" to "Must be no more than 1", """{"required": true}""" to null,
            """{"numeric": true}""" to "Must be a number", """{"minLength": 1}""" to null,
        )) {
            val got = validationError(deep, rulesOf(rules))
            if (got != expected) wrong += "$rules with a value 100,000 deep: $got, upstream's $expected"
        }
        // And as a rule's argument: Number([[...[7]...]]) is 7.
        val got = validationError(JsonPrimitive(1), propValue(kotlinx.serialization.json.JsonObject(mapOf("min" to deep))))
        if (got != "Must be at least 7") wrong += "a min nested 100,000 deep: $got, upstream's Must be at least 7"
        return wrong
    }
}
