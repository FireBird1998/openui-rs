package dev.openui.compose

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * The JSON text the core returns (the evaluated tree, the store's
 * snapshot, a parse result, a response bundle, a diagnostic, and to the
 * message functions a parsed message's parts and an MCP tool outcome) read
 * into kotlinx's JSON values, as `Json.parseToJsonElement` reads it, with
 * one difference: it keeps the containers still open on a stack of its own,
 * not on the thread's. The core admits values nested 800 deep, and kotlinx's
 * reader overflows a 256 KiB stack (the size of some Android worker
 * threads) at about 376 levels; this one doesn't, whatever the depth.
 *
 * Numbers keep the core's text exactly (an unquoted literal, as kotlinx's
 * own reader keeps it); `\uXXXX` escapes are read as the UTF-16 units they
 * name, a lone surrogate included, as JavaScript reads them.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun readJson(text: String, what: String): JsonElement {
    val reader = Reader(text, what)
    // An open container: an array's items, or an object's entries and the key waiting for its value.
    class Open(val items: ArrayList<JsonElement>?, val fields: LinkedHashMap<String, JsonElement>?) {
        var key: String? = null
    }
    val open = ArrayList<Open>()
    var done: JsonElement? = null
    reader.space()
    while (true) {
        var value: JsonElement? = null
        when (reader.peek()) {
            '{' -> {
                reader.next()
                reader.space()
                if (reader.peek() == '}') {
                    reader.next()
                    value = JsonObject(emptyMap())
                } else {
                    open += Open(null, LinkedHashMap())
                    open.last().key = reader.key()
                    reader.space()
                    continue
                }
            }
            '[' -> {
                reader.next()
                reader.space()
                if (reader.peek() == ']') {
                    reader.next()
                    value = JsonArray(emptyList())
                } else {
                    open += Open(ArrayList(), null)
                    continue
                }
            }
            '"' -> value = JsonPrimitive(reader.string())
            't' -> { reader.word("true"); value = JsonPrimitive(true) }
            'f' -> { reader.word("false"); value = JsonPrimitive(false) }
            'n' -> { reader.word("null"); value = JsonNull }
            else -> value = JsonUnquotedLiteral(reader.number())
        }
        // Put the value where it belongs, closing every container it ends.
        var finished: JsonElement = value!!
        while (true) {
            val top = open.lastOrNull()
            if (top == null) {
                done = finished
                break
            }
            if (top.items != null) top.items += finished else top.fields!![top.key!!] = finished
            reader.space()
            val c = reader.next()
            if (c == ',') {
                reader.space()
                if (top.fields != null) {
                    top.key = reader.key()
                    reader.space()
                }
                break
            }
            if ((top.items != null && c == ']') || (top.fields != null && c == '}')) {
                open.removeAt(open.size - 1)
                finished = if (top.items != null) JsonArray(top.items) else JsonObject(top.fields!!)
                continue
            }
            reader.fail("unexpected '$c'")
        }
        if (done != null) break
    }
    reader.space()
    if (!reader.atEnd()) reader.fail("text after the value")
    return done!!
}

private class Reader(private val text: String, private val what: String) {
    private var at = 0

    fun fail(why: String): Nothing =
        throw OpenUIException(OpenUIException.Kind.Decode, "$what isn't JSON: $why at character $at")

    fun atEnd() = at >= text.length
    fun peek(): Char = if (at < text.length) text[at] else fail("the text ended")
    fun next(): Char = peek().also { at++ }

    fun space() {
        while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\r' || text[at] == '\t')) at++
    }

    fun word(word: String) {
        if (!text.startsWith(word, at)) fail("expected $word")
        at += word.length
    }

    /** An object's key and the colon after it. */
    fun key(): String {
        if (peek() != '"') fail("expected a key")
        val key = string()
        space()
        if (next() != ':') fail("expected ':'")
        space()
        return key
    }

    fun string(): String {
        next()
        val out = StringBuilder()
        while (true) {
            val c = next()
            when {
                c == '"' -> return out.toString()
                c == '\\' -> when (val e = next()) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        if (at + 4 > text.length) fail("a short \\u escape")
                        val unit = text.substring(at, at + 4).toIntOrNull(16) ?: fail("a bad \\u escape")
                        at += 4
                        out.append(unit.toChar())
                    }
                    else -> fail("a bad escape \\$e")
                }
                else -> out.append(c)
            }
        }
    }

    /** A number's text, as JSON's grammar has it. */
    fun number(): String {
        val start = at
        if (at < text.length && text[at] == '-') at++
        fun digits() {
            val from = at
            while (at < text.length && text[at] in '0'..'9') at++
            if (at == from) fail("expected a digit")
        }
        if (at < text.length && text[at] == '0') at++ else digits()
        if (at < text.length && text[at] == '.') { at++; digits() }
        if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
            at++
            if (at < text.length && (text[at] == '+' || text[at] == '-')) at++
            digits()
        }
        return text.substring(start, at)
    }
}
