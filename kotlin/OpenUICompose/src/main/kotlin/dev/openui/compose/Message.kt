package dev.openui.compose

import dev.openui.compose.ffi.ParseLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import dev.openui.compose.ffi.buildMessage as coreBuildMessage
import dev.openui.compose.ffi.extractMcpToolResult as coreExtractMcpToolResult
import dev.openui.compose.ffi.parseMessage as coreParseMessage

// The message format and the MCP result helper: thin functions over the
// core's entry points, as OpenUINative's Message.swift is. Reading and
// writing messages, their limits and their refusals are the core's. Each
// public function runs its work off the calling thread; the work itself is
// the internal function of the same name with `Text`, `Parts` or `Outcome`
// at the end, which the JVM tests also call on a thread of their own.
//
// What a lone surrogate does at each entry point, and the recorded case
// that pins it, is tabled in TESTING.md ("The Kotlin library"). A scalar in
// U+10F800 to U+10FFFF stands for a lone surrogate in the core, so such a
// scalar in Kotlin text is read as that lone surrogate, as in every binding
// (CONFORMANCE.md, "Message format").

/** The winning content section, its marker attributes, and any following context or end marker. */
public class ParsedMessage internal constructor(
    public val content: String,
    /** The context as JSON when it is JSON, as a JSON string when it isn't, and JSON null when there is none. */
    public val context: JsonElement,
    /** The content marker's attributes, in the order the core read them. */
    public val attributes: List<Pair<String, String>>,
    public val end: Boolean,
) {
    override fun toString(): String = "ParsedMessage(content=$content, context=$context, attributes=$attributes, end=$end)"
}

/** The two outcomes of an MCP tool that answered. An unreadable response throws [OpenUIException]. */
public sealed interface McpToolOutcome {
    /** The tool's result. */
    public data class Value(public val value: JsonElement) : McpToolOutcome

    /** The tool answered with an error (`isError`): its text. */
    public data class ToolReported(public val text: String) : McpToolOutcome
}

/**
 * Writes a message with lang-core's marker lines.
 *
 * Attributes are written in JavaScript's object order, as upstream writes
 * its attributes object: keys that are array indices (`"0"`, `"1"`, ...)
 * first, in numeric order, then the others in the order given
 * (`z=1, 1=2, 0=3` is written `?0=3&1=2&z=1`). A key given twice is
 * written once, in its first place, with its last value (`a=1, b=2, a=3`
 * is written `?a=3&b=2`).
 *
 * A string context is written verbatim and a JSON null one is omitted;
 * any other is written as `JSON.stringify` writes it: a NaN or infinite
 * number as `null`, a bare one included (upstream writes the context line
 * `null` for it). A non-string value whose text isn't a JSON literal is
 * refused with [OpenUIException.Kind.Decode]. Every UTF-16 unit of the
 * content and the context is written as upstream writes it, a lone
 * surrogate included; a lone surrogate in an attribute is refused by the
 * core as [OpenUIException.Kind.InvalidAttribute] (upstream's `URIError`).
 * Parts past the core's message size limit are refused with
 * [OpenUIException.Kind.LimitExceeded], and so is a list of more attribute
 * pairs than can fit in a message, before anything is built, as
 * OpenUINative refuses it. More pairs than can fit in a message are refused
 * even when keys repeat. A list whose `size` says more than that is refused
 * before it is read, even if it would yield fewer pairs, so an iterator
 * that would throw is never reached; one whose `size` says less is read
 * only until a pair past the bound.
 */
public suspend fun buildMessage(
    content: String,
    context: JsonElement? = null,
    attributes: List<Pair<String, String>> = emptyList(),
    end: Boolean = false,
): String = withContext(Dispatchers.Default) { buildMessageText(content, context, attributes, end) }

internal fun buildMessageText(
    content: String,
    context: JsonElement?,
    attributes: List<Pair<String, String>>,
    end: Boolean,
): String = messageText(content, context, attributes, end, maxAttributes)

/**
 * The core's message limit: a pinned copy of `MAX_PROGRAM_SIZE` (1 MiB), the
 * most bytes of message parts the core's `buildMessage` admits; past it the
 * core refuses with `MessageError::ProgramSize` ([messageTooLarge]). It is
 * the core's limit, not this library's, restated as OpenUINative's
 * `messageByteLimit` restates it, since the binding doesn't expose it.
 * MessageInputTest sends parts of exactly this many bytes, and one more,
 * to the core directly and fails if the core's limit changes.
 */
internal const val maxMessageBytes: Long = 1L * 1024 * 1024

/**
 * The most attribute pairs [buildMessage] takes, as OpenUINative's guard
 * has it (`messageByteLimit / 5`): each pair takes at least five bytes in
 * the parts (`"":""`), so a list of more can't fit under the core's
 * message limit ([maxMessageBytes]) and is refused before its map is built.
 */
internal const val maxAttributes: Long = maxMessageBytes / 5

/**
 * [buildMessageText] with its attribute guard at [attributeLimit] pairs.
 * The tests pass `Long.MAX_VALUE` to run the path as it was before the
 * guard.
 */
internal fun messageText(
    content: String,
    context: JsonElement?,
    attributes: List<Pair<String, String>>,
    end: Boolean,
    attributeLimit: Long,
): String {
    // Before anything is built, as OpenUINative's guard is; the pairs are
    // counted as they are read too, so a size that understates the list
    // doesn't let more through.
    if (attributes.size > attributeLimit) throw messageTooLarge()
    // The parts, as one tree written by jsonText: no caller's value is
    // spliced into the text. An attribute map keeps a key's first place and
    // its last value, as a JavaScript object does; the core orders the keys.
    val parts = LinkedHashMap<String, JsonElement>()
    parts["content"] = JsonPrimitive(content)
    if (context != null) parts["context"] = if (isNonFinite(context)) JsonPrimitive("null") else context
    if (attributes.isNotEmpty()) {
        val map = LinkedHashMap<String, JsonElement>()
        var read = 0L
        for ((key, value) in attributes) {
            read += 1
            if (read > attributeLimit) throw messageTooLarge()
            map[key] = JsonPrimitive(value)
        }
        parts["attributes"] = JsonObject(map)
    }
    if (end) parts["end"] = JsonPrimitive(true)
    // Written first, then each lone surrogate given the core's stand-in; the
    // stand-ins in the core's answer become lone surrogates again.
    val text = try {
        jsonText(JsonObject(parts))
    } catch (error: OpenUIException) {
        // The writer stops past the core's host input limit (8 MiB) without
        // building the rest. The caller gets what the core says for that
        // text: it refuses any text past its program-size limit (1 MiB) on
        // its length alone, before reading it (ruled on #266).
        if (error.kind == OpenUIException.Kind.LimitExceeded && error.message == "host input byte limit") throw messageTooLarge()
        throw error
    }.withLoneSurrogateStandIns()
    return core { coreBuildMessage(text) }.withLoneSurrogatesRestored()
}

/**
 * The core's refusal of message parts past its program-size limit
 * (`MessageError::ProgramSize` in openui-lang, given as LimitExceeded), as
 * OpenUINative's `messageTooLarge` restates it. MessageInputTest sends text
 * past 8 MiB to the core directly and fails if the core's refusal changes.
 */
private fun messageTooLarge() = OpenUIException(OpenUIException.Kind.LimitExceeded, "message exceeds the program-size limit")

/**
 * Reads a message. While [streaming], a last line that may still become a
 * marker line is held back. Every UTF-16 unit is read as upstream reads
 * it, a lone surrogate included, as when a chunk cuts a pair. A message past
 * the core's size limit is refused with [OpenUIException.Kind.LimitExceeded].
 */
public suspend fun parseMessage(text: String, streaming: Boolean = false): ParsedMessage =
    withContext(Dispatchers.Default) { parseMessageParts(text, streaming) }

internal fun parseMessageParts(text: String, streaming: Boolean): ParsedMessage {
    val json = core { coreParseMessage(text.withLoneSurrogateStandIns(), streaming) }
    val parts = decodeObject(json, "the parsed message")
    val content = parts["content"].stringOrNull()
    val context = parts["context"]
    val attributes = parts["attributes"] as? JsonObject
    val end = (parts["end"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    if (content == null || context == null || attributes == null || end == null) {
        throw OpenUIException(OpenUIException.Kind.Decode, "Missing parsed message fields")
    }
    val pairs = attributes.map { (key, value) ->
        key to (value.stringOrNull() ?: throw OpenUIException(OpenUIException.Kind.Decode, "Invalid message attribute"))
    }
    return ParsedMessage(content, context, pairs, end)
}

/**
 * Reads an MCP `callTool` response as received on the wire, with the core's
 * default limits. A lone surrogate is kept, raw in the text or written as a
 * JSON escape (`\ud800`), as upstream's `JSON.parse` keeps it; two halves in
 * two text parts join into one pair, as upstream joins them. A scalar in
 * U+10F800 to U+10FFFF is read as a lone surrogate, as in every binding
 * (CONFORMANCE.md, "Message format").
 */
public suspend fun extractMcpToolResult(responseJson: String): McpToolOutcome =
    withContext(Dispatchers.Default) { mcpToolOutcome(responseJson) }

internal fun mcpToolOutcome(responseJson: String): McpToolOutcome {
    // Each raw lone surrogate given the core's stand-in, as for message text (ruled on #266).
    val json = core { coreExtractMcpToolResult(responseJson.withLoneSurrogateStandIns(), ParseLimits()) }
    val outcome = decodeObject(json, "the MCP tool outcome")
    val value = outcome["value"]
    val error = outcome["error"].stringOrNull()
    return when {
        value != null -> McpToolOutcome.Value(value)
        error != null -> McpToolOutcome.ToolReported(error)
        else -> throw OpenUIException(OpenUIException.Kind.Decode, "Missing MCP tool outcome")
    }
}

/**
 * Builds the stored user turn for a click or form submit, as react-ui's chat
 * helper does. A [context] given, JSON null included, takes the slot after
 * the form state; a null [context] or [formState] is one not given.
 * Without a context, a form state is added only when JavaScript would call
 * it truthy (not null, false, "", 0 or NaN). Both are written as
 * `JSON.stringify` writes them: a NaN or infinite number as `null`.
 */
public suspend fun buildActionUserMessage(
    label: String,
    formState: JsonElement? = null,
    context: JsonElement? = null,
): String = withContext(Dispatchers.Default) { actionUserMessageText(label, formState, context) }

/**
 * Builds the stored user turn for a host event, as react-ui's chat helper
 * does for a click or form submit: [buildActionUserMessage] with the event's
 * message, its form state and its `context` parameter.
 */
public suspend fun buildActionUserMessage(event: HostEvent): String =
    buildActionUserMessage(event.humanFriendlyMessage, event.formState, (event.params as? JsonObject)?.get("context"))

internal fun actionUserMessageText(label: String, formState: JsonElement?, context: JsonElement?): String {
    val parts = mutableListOf<JsonElement>(JsonPrimitive("User clicked: $label"))
    if (context != null) {
        // Upstream's `formState ?? {}`.
        parts.add(if (formState == null || formState == JsonNull) JsonObject(emptyMap()) else formState)
        parts.add(context)
    } else if (formState != null && isTruthy(formState)) {
        // Upstream's presence check is JavaScript truthiness: an empty form is truthy.
        parts.add(formState)
    }
    val built = buildMessageText(label, JsonArray(parts), emptyList(), end = false)
    // Upstream drops the first marker line when there is no label.
    return if (label.isEmpty()) built.substring(built.indexOf('\n') + 1) else built
}

/**
 * JavaScript truthiness of a JSON value: false for null, false, "", zero and
 * NaN. A non-string value is first held to the writer's literal rule (by
 * writing it, [jsonText]), so one whose text isn't a JSON literal is refused
 * with [OpenUIException.Kind.Decode] as the writer refuses it, never read as
 * a number or a boolean (Kotlin reads `0d` and `0x0p0` as zero, kotlinx
 * reads `FALSE` as false) and left out.
 */
private fun isTruthy(value: JsonElement): Boolean = when (value) {
    JsonNull -> false
    is JsonPrimitive -> when {
        value.isString -> value.content.isNotEmpty()
        else -> {
            jsonText(value)
            value.booleanOrNull ?: value.content.toDoubleOrNull().let { it == null || (it != 0.0 && !it.isNaN()) }
        }
    }
    else -> true
}

/** A bare NaN or infinity, as kotlinx writes a Double's: `JSON.stringify` writes it `null`. */
private fun isNonFinite(value: JsonElement): Boolean =
    value is JsonPrimitive && !value.isString && value.content.let { it == "NaN" || it == "Infinity" || it == "-Infinity" }

private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The core's answer read with [readJson], not kotlinx's reader: a context or
 * MCP value is what a model or tool wrote, up to the core's depth limit, and
 * kotlinx's reader overflows a 256 KiB stack at about 376 levels.
 */
private fun decodeObject(json: String, what: String): JsonObject =
    readJson(json, what) as? JsonObject ?: throw OpenUIException(OpenUIException.Kind.Decode, "$what isn't a JSON object")
