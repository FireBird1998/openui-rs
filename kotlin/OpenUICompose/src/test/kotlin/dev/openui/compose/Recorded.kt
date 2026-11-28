package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/*
 * The recorded upstream fixtures under conformance/, read the way the Rust
 * corpus test (crates/openui-runtime/tests/tree_conformance.rs) and the
 * reference harness that recorded them (reference/runtime.ts) read them.
 * Kotlin is held to upstream's record, not to Swift's.
 */

/** The repository's conformance folder; the JVM tests run in kotlin/OpenUICompose. */
val conformance: File = File("../../conformance").canonicalFile.also {
    check(File(it, "runtime.json").isFile) { "no conformance fixtures at $it" }
}

fun load(path: String): JsonElement = Json.parseToJsonElement(File(conformance, path).readText())

fun JsonElement?.obj(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
fun JsonElement?.list(): List<JsonElement> = this as? JsonArray ?: emptyList()
fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** One corpus case: a program, the library it is written against, and how upstream ran it. */
class Case(val name: String, val json: JsonObject, val schemaPath: String, val specPath: String?) {
    val program: String get() = File(conformance, json["file"].text()!!).readText()
    val schema: JsonObject by lazy { load(schemaPath).obj() }
    val root: String? get() = json["root"].text()
    val stateValues: JsonObject get() = json["stateValues"].obj()

    /**
     * A library from the case's JSON Schema, as the corpus tests load it,
     * with the corpus's implementation of each of its functions in Kotlin,
     * each counting its calls in [counts].
     */
    fun library(counts: MutableMap<String, AtomicInteger> = LinkedHashMap()): Library =
        Library(ComponentLibrary(File(conformance, schemaPath).readText()), null, emptyList(), corpusFunctions(schema, counts))

    /** The prompt spec's library object that says which props are bindings, if the schema has one. */
    fun promptSpec(): String? = specPath?.let { load(it).obj()["library"].toString() }

    /** A live program on the case's library; its observations carry the functions' call counts, as upstream's do. */
    fun live(): LiveProgram {
        val counts = LinkedHashMap<String, AtomicInteger>()
        return LiveProgram(library(counts), root = root, promptSpec = promptSpec()).also {
            if ("functions" in schema) callCounts[it] = counts
        }
    }
}

/** Every case of the six corpus manifests the Rust corpus test reads, in order. */
val cases: List<Case> by lazy {
    val bindings = load("bindings.json").obj()
    val manifests = listOf("manifest", "imported", "fuzz", "synthetic", "recorded", "runtime").map { load("$it.json").obj() }
    // One table of schemas for every manifest, as the corpus test builds it.
    val schemas = manifests.flatMap { it["schemas"].obj().entries }.associate { it.key to it.value }
    manifests.flatMap { m ->
        m["cases"].list().map { c ->
            val schema = c.obj()["schema"].text()!!
            Case(c.obj()["name"].text()!!, c.obj(), schemas[schema].text()!!, bindings[schema].text())
        }
    }
}

/** Cases the corpus test pins as known divergences from upstream (conformance/pending). */
val divergences: Set<String> by lazy {
    load("pending/runtime-divergences.json").obj().keys + load("pending/runtime.json").obj().keys
}

/**
 * Why a case is left out of a live program test, or null when it is in:
 * what it needs comes with a later ticket, or the corpus pins it as a
 * divergence.
 */
fun leftOut(case: Case): String? = when {
    case.name in divergences -> "a pinned divergence"
    "referenceValues" in case.json -> "supplied query results (#81)"
    "queryComplete" in case.json -> "query completion (#81)"
    "fuzzInput" in case.json || "fuzzSchema" in case.json -> "a generated input"
    else -> null
}

/** The element in the core's shape, rebuilt from the public model only. */
fun Element.toJson(): JsonObject = buildJsonObject {
    put("type", "element")
    put("typeName", typeName)
    put("props", JsonObject(props.associate { it.name to it.value.toJson() }))
    put("partial", partial)
    put("hasDynamicProps", hasDynamicProps)
    statementId?.let { put("statementId", it) }
}

fun PropValue.toJson(): JsonElement = when (this) {
    is PropValue.ElementValue -> element.toJson()
    is PropValue.ListValue -> JsonArray(items.map { it.toJson() })
    is PropValue.Record -> JsonObject(fields.associate { it.name to it.value.toJson() })
    is PropValue.Expression -> json
    is PropValue.Binding -> marker.json
    is PropValue.ActionPlan -> buildJsonObject { put("steps", JsonArray(steps)) }
    is PropValue.Scalar -> json
}

fun RuntimeIssue.toJson(): JsonObject = buildJsonObject {
    put("source", source)
    put("code", code)
    component?.let { put("component", it) }
    statementId?.let { put("statementId", it) }
    put("message", message)
    hint?.let { put("hint", it) }
}

/** Each corpus live program with library functions, and how often each function was called since its last observation. */
private val callCounts: MutableMap<LiveProgram, Map<String, AtomicInteger>> =
    Collections.synchronizedMap(WeakHashMap())

/**
 * What upstream's harness records of a draw: the tree, its errors and the
 * store, and for a library with functions how many times each was called
 * for it (counted afresh for each observation, as upstream's harness counts
 * each draw).
 */
fun LiveProgram.observation(): JsonObject = buildJsonObject {
    put("root", root?.toJson() ?: JsonNull)
    put("errors", buildJsonArray { errors.forEach { add(it.toJson()) } })
    put("snapshot", state)
    callCounts[this@observation]?.let { counts ->
        put("callCounts", JsonObject(counts.mapValues { JsonPrimitive(it.value.getAndSet(0)) }))
    }
}

/** JSON text as JavaScript's `JSON.stringify` writes it, which the recorded fingerprints hash. */
fun stringify(value: JsonElement): String = StringBuilder().also { stringify(it, value) }.toString()

private fun stringify(out: StringBuilder, value: JsonElement) {
    when (value) {
        is JsonNull -> out.append("null")
        is JsonPrimitive -> if (value.isString) quote(out, value.content) else out.append(value.content)
        is JsonArray -> {
            out.append('[')
            value.forEachIndexed { i, v -> if (i > 0) out.append(','); stringify(out, v) }
            out.append(']')
        }
        is JsonObject -> {
            out.append('{')
            var first = true
            for ((k, v) in value) {
                if (!first) out.append(',')
                first = false
                quote(out, k)
                out.append(':')
                stringify(out, v)
            }
            out.append('}')
        }
    }
}

private fun quote(out: StringBuilder, s: String) {
    out.append('"')
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\b' -> out.append("\\b")
            c == '\u000C' -> out.append("\\f")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate() -> { out.append(c).append(s[i + 1]); i++ }
            c.isSurrogate() -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> out.append(c)
        }
        i++
    }
    out.append('"')
}

/** The harness's fingerprint: 32-bit FNV-1a of the UTF-8 bytes, as eight hex digits. */
fun fingerprint(text: String): String {
    var h = 0x811c9dc5.toInt()
    for (b in text.encodeToByteArray()) h = (h xor (b.toInt() and 0xff)) * 0x01000193
    return Integer.toHexString(h).padStart(8, '0')
}

/** The harness's seeded generator (mulberry32), for its random chunkings. */
fun generator(seed: Int): () -> Double {
    var a = seed
    return {
        a += 0x6d2b79f5
        var t = a
        t = (t xor (t ushr 15)) * (t or 1)
        t = t xor (t + (t xor (t ushr 7)) * (t or 61))
        ((t xor (t ushr 14)).toLong() and 0xffffffffL) / 4294967296.0
    }
}

/** A run-length list of fingerprints, expanded. */
fun fingerprints(runs: JsonElement): List<String> = runs.list().flatMap { run ->
    if (run is JsonArray) List(run[1].jsonPrimitive.content.toInt()) { run[0].jsonPrimitive.content }
    else listOf(run.jsonPrimitive.content)
}

/**
 * How many code points each push of chunking [k] takes, as the harness
 * plans it; null for a plan of edits (resync), which is not a growing stream.
 */
fun plan(case: Case, k: String): List<Int>? {
    val core = File(conformance, "golden/${case.name}.steps.json")
    if (core.isFile) {
        val p = Json.parseToJsonElement(core.readText()).obj()[k].obj()
        if ("ops" in p) return null
        p["sizes"]?.let { s -> return s.jsonArray.map { it.jsonPrimitive.content.toInt() } }
    }
    if (k == "recorded") return case.json["recorded"].list().map { it.jsonPrimitive.content.toInt() }
    if (k.startsWith("resync-")) return null
    val n = case.program.codePointCount(0, case.program.length)
    val next = generator(fingerprint("${case.name}:$k").toLong(16).toInt())
    val sizes = mutableListOf<Int>()
    var pos = 0
    while (pos < n) {
        val size = minOf(if (k.startsWith("random-")) 1 + (next() * 16).toInt() else k.toInt(), n - pos)
        sizes += size
        pos += size
    }
    return sizes
}

/** The prefixes of [text] a stream planned as [sizes] (in code points) shows, in order. */
fun prefixes(text: String, sizes: List<Int>): List<String> {
    val out = ArrayList<String>(sizes.size)
    var end = 0
    for (size in sizes) {
        end = text.offsetByCodePoints(end, size)
        out += text.substring(0, end)
    }
    return out
}

/** The golden runtime observation file for a case. */
fun golden(case: Case, kind: String): JsonObject? =
    File(conformance, "golden/runtime/${case.name}.$kind.json").takeIf { it.isFile }
        ?.let { Json.parseToJsonElement(it.readText()).jsonObject }
