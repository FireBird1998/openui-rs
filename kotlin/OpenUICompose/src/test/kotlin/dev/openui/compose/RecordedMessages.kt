package dev.openui.compose

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** The recorded upstream fixtures under conformance/, the ones the Swift and JavaScript tests read. */
internal object RecordedMessages {
    private val dir = File(checkNotNull(System.getProperty("openui.conformanceDir")) { "openui.conformanceDir is not set" })

    fun text(path: String): String = File(dir, path).readText(Charsets.UTF_8)

    fun json(path: String): JsonElement = Json.parseToJsonElement(text(path))
}

/**
 * JSON written as JavaScript's `JSON.stringify` writes it, which is how the
 * recorded outputs were written: a number as its text, a lone surrogate and
 * other control characters as a lowercase `\u` escape. Every comparison with
 * a recording first checks this writer gives that recording back byte for
 * byte, so a difference is in what the library returned.
 */
internal fun jsJson(value: JsonElement): String = StringBuilder().also { write(value, it) }.toString()

private fun write(value: JsonElement, out: StringBuilder) {
    when (value) {
        JsonNull -> out.append("null")
        is JsonPrimitive -> if (value.isString) quote(value.content, out) else out.append(value.content)
        is JsonArray -> {
            out.append('[')
            value.forEachIndexed { i, item -> if (i > 0) out.append(','); write(item, out) }
            out.append(']')
        }
        is JsonObject -> {
            out.append('{')
            value.entries.forEachIndexed { i, (key, item) ->
                if (i > 0) out.append(',')
                quote(key, out)
                out.append(':')
                write(item, out)
            }
            out.append('}')
        }
    }
}

private fun quote(text: String, out: StringBuilder) {
    out.append('"')
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\b' -> out.append("\\b")
            c == '\u000C' -> out.append("\\f")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c.code < 0x20 -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                out.append(c).append(text[i + 1])
                i += 1
            }
            c.isSurrogate() -> out.append("\\u").append(c.code.toString(16))
            else -> out.append(c)
        }
        i += 1
    }
    out.append('"')
}

/** A recorded JSON text, checked to be what [jsJson] writes for it. */
internal fun recordedJson(text: String, name: String): JsonElement {
    val value = Json.parseToJsonElement(text)
    assertEquals("$name: the writer gives the recording back", text, jsJson(value))
    return value
}

/** Whether [text] holds a surrogate that isn't half of a pair. */
internal fun hasLoneSurrogate(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        if (c.isSurrogate()) return true
        i += 1
    }
    return false
}

internal fun assertLoneSurrogate(text: String) = assertTrue("the input holds a lone surrogate", hasLoneSurrogate(text))
