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
    val i = loneSurrogateAt(name)
    if (i >= 0) {
        throw OpenUIException(
            OpenUIException.Kind.RefusedWrite,
            "the variable name holds a lone surrogate at UTF-16 index $i, so nothing was done",
        )
    }
    return name
}

/**
 * A name an app gave for the core (a live program's root, a library's root,
 * a [BindingProp]'s component or prop), as given. One holding a lone
 * surrogate is refused with [OpenUIException.Kind.InvalidArgument] rather
 * than changed: U+FFFD in its place could match a component whose name
 * really holds U+FFFD (ruled on #261). [what] names it in the message.
 */
internal fun appName(name: String, what: String): String {
    val i = loneSurrogateAt(name)
    if (i >= 0) {
        throw OpenUIException(
            OpenUIException.Kind.InvalidArgument,
            "$what holds a lone surrogate at UTF-16 index $i, so nothing was done",
        )
    }
    return name
}

/**
 * A form, field or component name a write takes to the core, as given; one
 * holding a lone surrogate is refused with [OpenUIException.Kind.RefusedWrite],
 * as [variableName] refuses one, since U+FFFD in its place would write
 * another field.
 */
internal fun writeName(name: String, what: String): String {
    val i = loneSurrogateAt(name)
    if (i >= 0) {
        throw OpenUIException(OpenUIException.Kind.RefusedWrite, "$what holds a lone surrogate at UTF-16 index $i, so nothing was done")
    }
    return name
}

/**
 * A form, field or variable name a read or a click takes to the core, as
 * given; one holding a lone surrogate is refused with
 * [OpenUIException.Kind.InvalidArgument], since U+FFFD in its place would
 * read another.
 */
internal fun readName(name: String, what: String): String = appName(name, what)

/** The UTF-16 index of [text]'s first lone surrogate (half of a pair on its own), or -1. */
internal fun loneSurrogateAt(text: String): Int {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        if (c.isSurrogate()) return i
        i++
    }
    return -1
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
