package dev.openui.compose

import kotlinx.serialization.json.JsonElement

/*
 * What an app's text and values become on their way to the core. The core
 * reads UTF-8, and the generated binding refuses a Kotlin string holding a
 * lone surrogate with a MalformedInputException before the core sees it
 * (docs/runtime-binding.md). Kotlin strings, like JavaScript's, can hold
 * one, so this library decides what happens instead of letting that escape.
 */

/**
 * A response's text as the core reads it: a lone surrogate becomes U+FFFD,
 * as the WebAssembly package's string conversion makes it (ADR 0015). While
 * the response is still streaming, a high surrogate at the very end is left
 * out, since its other half may be the next chunk's first character.
 */
internal fun responseText(text: String, streaming: Boolean): String {
    var end = text.length
    if (streaming && end > 0 && text[end - 1].isHighSurrogate()) end--
    var clean = true
    var i = 0
    while (i < end) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < end && text[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        if (c.isSurrogate()) {
            clean = false
            break
        }
        i++
    }
    if (clean) return if (end == text.length) text else text.substring(0, end)
    val out = StringBuilder(end)
    i = 0
    while (i < end) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < end && text[i + 1].isLowSurrogate()) {
            out.append(c).append(text[i + 1])
            i += 2
            continue
        }
        out.append(if (c.isSurrogate()) '�' else c)
        i++
    }
    return out.toString()
}

/**
 * A state variable's name as the caller gave it, for the core. A name
 * holding a lone surrogate is refused with [OpenUIException.Kind.RefusedWrite]
 * rather than changed: U+FFFD in its place would address another variable.
 */
internal fun variableName(name: String): String {
    var i = 0
    while (i < name.length) {
        val c = name[i]
        if (c.isHighSurrogate() && i + 1 < name.length && name[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        if (c.isSurrogate()) {
            throw OpenUIException(
                OpenUIException.Kind.RefusedWrite,
                "the variable name holds a lone surrogate at UTF-16 index $i, so nothing was done",
            )
        }
        i++
    }
    return name
}

/**
 * A caller's value as the JSON text the core reads: the library's one
 * writer, [jsonText] (no recursion, stopped at the core's host input limit,
 * forged literals refused, non-finite numbers `null`), and then each lone
 * surrogate it wrote raw inside a string turned into a `\uXXXX` escape, which
 * the core's JSON reader keeps as the lone unit it is (as JavaScript does),
 * so the value comes back unchanged and the binding never meets a string it
 * can't encode. Everything else [jsonText] writes is ASCII or a whole pair,
 * so only strings change. [jsonText] counts a lone surrogate as the three
 * bytes of U+FFFD and its escape is six, so a text within the limit by
 * fewer than three bytes per lone surrogate can still pass it here; the
 * core then refuses it with the same error, as it counts what arrives.
 */
internal fun coreJson(value: JsonElement): String = escapeLoneSurrogates(jsonText(value))

private fun escapeLoneSurrogates(text: String): String {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) i += 2
        else if (c.isSurrogate()) break
        else i++
    }
    if (i == text.length) return text
    val out = StringBuilder(text.length + 16).append(text, 0, i)
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            out.append(c).append(text[i + 1])
            i += 2
            continue
        }
        if (c.isSurrogate()) out.append("\\u").append(c.code.toString(16).padStart(4, '0')) else out.append(c)
        i++
    }
    return out.toString()
}
