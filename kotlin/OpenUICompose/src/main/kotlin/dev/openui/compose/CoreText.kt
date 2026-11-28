package dev.openui.compose

// How Kotlin text crosses the generated binding. A Kotlin String is UTF-16
// and may hold a lone surrogate, as a JavaScript string may; the generated
// binding encodes every string argument to UTF-8 with a reporting encoder,
// so such a string throws java.nio.charset.MalformedInputException before
// the core sees it (docs/runtime-binding.md). These two functions take
// text across without that exception, each the way the JavaScript binding
// takes the same text.

/**
 * The text the core reads for a message: each lone surrogate becomes the
 * core's stand-in for it, U+10F800 plus its offset from U+D800 (the
 * convention in `openui_lang::utf16_units`; CONFORMANCE.md, "Response
 * bundle reader"), so the core reads the same UTF-16 units upstream does.
 * The WebAssembly binding's message guard does the same. Text that already
 * holds a scalar in U+10F800 to U+10FFFF collides with a stand-in there,
 * as it does in every binding (CONFORMANCE.md, "Message format").
 */
internal fun String.withLoneSurrogateStandIns(): String {
    var out: StringBuilder? = null
    var start = 0
    var i = 0
    while (i < length) {
        val unit = this[i]
        if (!unit.isSurrogate()) {
            i += 1
            continue
        }
        if (unit.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            i += 2
            continue
        }
        val offset = unit.code - 0xD800
        val builder = out ?: StringBuilder(length + 16).also { out = it }
        builder.append(this, start, i)
        builder.append((0xDBFE + (offset shr 10)).toChar())
        builder.append((0xDC00 + (offset and 0x3FF)).toChar())
        i += 1
        start = i
    }
    return out?.append(this, start, length)?.toString() ?: this
}

/** Text the core wrote, each stand-in for a lone surrogate turned back into that surrogate. */
internal fun String.withLoneSurrogatesRestored(): String {
    var out: StringBuilder? = null
    var start = 0
    var i = 0
    while (i < length) {
        val high = this[i].code
        if ((high == 0xDBFE || high == 0xDBFF) && i + 1 < length && this[i + 1].isLowSurrogate()) {
            val offset = ((high - 0xDBFE) shl 10) + (this[i + 1].code - 0xDC00)
            val builder = out ?: StringBuilder(length).also { out = it }
            builder.append(this, start, i)
            builder.append((0xD800 + offset).toChar())
            i += 2
            start = i
        } else {
            i += 1
        }
    }
    return out?.append(this, start, length)?.toString() ?: this
}
