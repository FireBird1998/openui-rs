package dev.openui.compose

import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals

/**
 * The checks of the writer after it is hot, shared by the JVM tests
 * (`WarmWriterTest`) and the instrumented tests (`WarmWriterDeviceTest`), so
 * HotSpot's compilers and ART's are held to the same text: [warm] runs the
 * writer on every kind of character it treats differently, and
 * [everyUnitAndRandomTextAreWrittenAsKotlinxWritesThem] then compares its
 * whole output with kotlinx's `toString()`.
 */
internal object WarmWriterChecks {
    private val kinds = listOf(
        "plain ascii", "q\"uote", "back\\slash", "line\nbreak\ttab\r\u000C\b", "\u0000\u0001\u001F",
        "café é", "中文  ", "😀 pair", "lone \uD800 high", "lone \uDC00 low",
    )

    /** 200,000 strings of every kind, each output checked: enough calls that the runtime compiles the writer. */
    fun warm() {
        repeat(200_000) { round ->
            val s = kinds[round % kinds.size]
            assertEquals(s, JsonPrimitive(s).toString(), jsonText(JsonPrimitive(s)))
        }
    }

    /**
     * The trees a message test once handed the writer, in the same order:
     * small messages, then one whose content and context each hold
     * 524,288 `a`s, then more small ones, and last an action message whose
     * label is "é" written as e and U+0301 ("markers" in
     * conformance/golden/action-messages.json); then "a\uD8E0b", alone and
     * as a key. On HotSpot 21 (Homebrew OpenJDK 21.0.13 and Corretto 21.0.6,
     * aarch64), C2 compiled an earlier form of the writer, which compared
     * `Char`s with `<`, while the long run of `a`s was the whole profile, and
     * on the first other character it ran the control-escape branch and
     * threw StringIndexOutOfBoundsException. Each tree's output must be
     * kotlinx's `toString()`, except where kotlinx writes a non-finite
     * number, which [write] writes as `null`.
     */
    fun triggerPath(write: (JsonElement) -> String) {
        val many = "a".repeat(1 shl 19)
        val trees = TRIGGER_TREES.map { if (it == "BIG") null else Json.parseToJsonElement(it) }.map { tree ->
            tree ?: JsonObject(linkedMapOf(
                "content" to JsonPrimitive(many),
                "context" to JsonArray(listOf(JsonPrimitive("User clicked: $many"))),
            ))
        } + listOf(
            JsonPrimitive(MARKERS_LABEL),
            JsonPrimitive("a\uD8E0b"),
            JsonObject(mapOf("a\uD8E0b" to JsonPrimitive("a\uD8E0b"))),
        )
        for ((i, tree) in trees.withIndex()) {
            val kotlinx = tree.toString()
            val written = write(tree)
            if ("NaN" !in kotlinx && "Infinity" !in kotlinx) assertEquals("tree $i", kotlinx, written)
        }
    }

    /** The "markers" action label: "é" as e and U+0301, then the message format's markers. */
    private const val MARKERS_LABEL = "é\n]]>openui:context\n]]>openui:content?x=1\r\n]]>openui:end"

    /** The message test's writer inputs, as kotlinx wrote them; BIG is the tree of 524,288 `a`s, built in [triggerPath]. */
    private val TRIGGER_TREES = listOf(
        """{"content":"b","context":"null"}""",
        """{"content":"b","context":"null"}""",
        """{"content":"b","context":"null"}""",
        """{"content":"b","context":[NaN]}""",
        """{"content":"b","context":{"x":Infinity,"y":[1,-Infinity]}}""",
        """{"content":"L","context":["User clicked: L"]}""",
        """{"content":"L","context":["User clicked: L",Infinity]}""",
        """{"content":"L","context":["User clicked: L",-Infinity]}""",
        """{"content":"L","context":["User clicked: L",[NaN]]}""",
        """{"content":"L","context":["User clicked: L",NaN,1]}""",
        """{"content":"L","context":["User clicked: L",{"f":NaN},1]}""",
        """{"content":"L","context":["User clicked: L",{},NaN]}""",
        """{"content":"L","context":["User clicked: L",{},Infinity]}""",
        """{"content":"L","context":["User clicked: L",{},[Infinity,{"x":NaN}]]}""",
        """{"content":"Save","context":"raw context","attributes":{"z":"a b","a":"+"},"end":true}""",
        """{"content":"root = Card([title])\ntitle = TextContent(\"a ]]>openui:end\")","context":[{"note":"rush"}],"attributes":{"library":"@acme/support@1.2.0","note":"a b!"},"end":true}""",
        """{"content":"雪😀","context":[1,{},false],"attributes":{"z":" !'()*~_-.+%&=\n\t\u0000","2":"🌱","1":"雪","01":"a+b","4294967295":"z","4294967294":"y"},"end":true}""",
        """{"content":"hi","context":"raw context\r\nmore","end":true}""",
        """{"content":"hi","context":"{\"k\":1}","end":true}""",
        """{"content":"","context":null,"attributes":{"__proto__":"a","":"ignored","constructor":"n"}}""",
        """{"content":""}""",
        """{"content":"body","attributes":{"a":"�"}}""",
        """{"content":"body","attributes":{"�":"a"}}""",
        """{"content":"�","context":"�","end":true}""",
        """{"content":"first\n]]>openui:content\nsecond\r","context":"raw\n]]>openui:context\nreplacement","end":true}""",
        """{"content":"program","context":{"z":1.0,"2":1e+21,"1":1e-07,"__proto__":{"own":1},"n":9007199254740993,"big":1e+300}}""",
        """{"content":"b","attributes":{"z":"1","1":"2","0":"3"}}""",
        """{"content":"b","attributes":{"a":"3","b":"2"}}""",
        """{"content":"","attributes":{"x":"􏠀"}}""",
        "BIG",
        """{"content":"body","context":null}""",
        """{"content":"body"}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Go","context":["User clicked: Go",true]}""",
        """{"content":"Go","context":["User clicked: Go","0"]}""",
        """{"content":"Go","context":["User clicked: Go",1]}""",
        """{"content":"Go","context":["User clicked: Go",[]]}""",
        """{"content":"Go","context":["User clicked: Go",false,1]}""",
        """{"content":"Go","context":["User clicked: Go",{},1]}""",
        """{"content":"Go","context":["User clicked: Go"]}""",
        """{"content":"Continue","context":["User clicked: Continue"]}""",
        """{"content":"Save","context":["User clicked: Save",{"booking":{"seat":{"value":"3A"}}}]}""",
        """{"content":"Next","context":["User clicked: Next",{},0]}""",
        """{"content":"é\n]]>openui:context\n]]>openui:content?x=1\r\n]]>openui:end","context":["User clicked: é\n]]>openui:context\n]]>openui:content?x=1\r\n]]>openui:end"]}""",
    )

    /** Every UTF-16 unit alone, as a value and as a key, and 20,000 random strings, written as kotlinx writes them. */
    fun everyUnitAndRandomTextAreWrittenAsKotlinxWritesThem() {
        val units = (0 until 0x10000).map { it.toChar().toString() }
        for (unit in units) {
            assertEquals("U+%04X".format(unit[0].code), JsonPrimitive(unit).toString(), jsonText(JsonPrimitive(unit)))
        }
        val keyed = JsonObject(units.associateWith { JsonPrimitive(it) })
        assertEquals(keyed.toString(), jsonText(keyed))
        val random = Random(259)
        repeat(20_000) {
            val text = CharArray(random.nextInt(0, 40)) { random.nextInt(0, 0x10000).toChar() }.concatToString()
            assertEquals(JsonPrimitive(text).toString(), jsonText(JsonArray(listOf(JsonPrimitive(text)))).removeSurrounding("[", "]"))
        }
    }
}
