package dev.openui.compose

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A lone surrogate (half of a UTF-16 pair on its own) anywhere in a library
 * definition. The definition crosses to the core as JSON text with each lone
 * surrogate escaped (`\uD800`), the way every other value of a caller's
 * crosses, so the core reads it and answers in its own typed way; the
 * generated binding's untyped `MalformedInputException` never escapes. One
 * path for every kind: the core accepts a component, function, action or
 * parameter whose name holds one, and keeps it, as upstream's JavaScript
 * keeps the unit; descriptions, defaults and the rest are kept the same way.
 */
class LoneSurrogateDefinitionTest {
    private val box = defineComponent("Box", "", listOf(PropDefinition("value", PropType.any)))

    private fun Library.spec(): JsonObject = readJson(promptSpec, "the prompt spec").jsonObject

    private fun JsonObject.entry(group: String, name: String): JsonObject {
        val entries = getValue(group).jsonObject
        return entries[name]?.jsonObject ?: throw AssertionError("no $group entry named ${name.map { it.code.toString(16) }}: ${entries.keys}")
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun everyKindOfNameIsAcceptedAndKeptAsTheLoneUnit() {
        val component = createLibrary(listOf(box, defineComponent("C\uD800", "", emptyList()))).spec()
        assertEquals("C\uD800()", component.entry("components", "C\uD800").text("signature"))

        val prop = createLibrary(listOf(defineComponent("Box", "", listOf(PropDefinition("v\uDC00", PropType.any))))).spec()
        assertEquals("Box(v\uDC00: any)", prop.entry("components", "Box").text("signature"))

        for (name in listOf("F\uD800", "\uDC00F")) {
            val function = createLibrary(listOf(box), functions = listOf(defineFunction(name, "", emptyList()))).spec()
            assertEquals("$name()", function.entry("functions", name).text("signature"))
        }

        val action = createLibrary(listOf(box), actions = listOf(defineAction("A\uD800", "", emptyList()))).spec()
        assertEquals("A\uD800()", action.entry("actions", "A\uD800").text("signature"))

        val param = createLibrary(listOf(box), functions = listOf(
            defineFunction("F", "", listOf(FieldDefinition("p\uD800", PropType.any))),
        ), actions = listOf(defineAction("A", "", listOf(FieldDefinition("q\uDC00", PropType.any))))).spec()
        assertEquals("F(p\uD800: any)", param.entry("functions", "F").text("signature"))
        assertEquals("A(q\uDC00: any)", param.entry("actions", "A").text("signature"))
    }

    @Test
    fun descriptionsGroupsWordsAndTheIdAreKeptAsTheLoneUnit() {
        val spec = createLibrary(
            listOf(defineComponent("Box", "d\uD800", listOf(PropDefinition("value", PropType.words(listOf("w\uDC00")))))),
            groups = listOf(ComponentGroup("G\uD800", listOf("Box"), notes = listOf("n\uD800"))),
            functions = listOf(defineFunction("F", "f\uD800", emptyList())),
            actions = listOf(defineAction("A", "a\uDC00", emptyList())),
            id = "i\uD800",
        ).spec()
        assertEquals("d\uD800", spec.entry("components", "Box").text("description"))
        assertTrue(spec.entry("components", "Box").text("signature"), "\"w\uDC00\"" in spec.entry("components", "Box").text("signature"))
        assertEquals("f\uD800", spec.entry("functions", "F").text("description"))
        assertEquals("a\uDC00", spec.entry("actions", "A").text("description"))
        assertEquals(JsonPrimitive("i\uD800"), spec["id"])
        assertTrue(spec.toString(), "G\uD800" in spec.toString() && "n\uD800" in spec.toString())
    }

    @Test
    fun aDefaultIsKeptAsTheLoneUnit() = runBlocking {
        val library = createLibrary(listOf(defineComponent("Box", "", listOf(
            PropDefinition("value", PropType.any, default = JsonPrimitive("a\uD800")),
        ))))
        val live = LiveProgram(library)
        try {
            live.show("root = Box()")
            assertEquals(JsonPrimitive("a\uD800"), live.root?.prop("value")?.toJson())
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aRootThatIsNoComponentIsRefusedTyped() {
        try {
            createLibrary(listOf(box), root = "B\uD800")
            fail("accepted")
        } catch (error: OpenUIException) {
            assertEquals(OpenUIException.Kind.InvalidJson, error.kind)
            assertTrue(error.message, error.message!!.startsWith("[createLibrary] Root component \"B"))
        }
    }

    /**
     * The generated binding can't send a lone surrogate, so the name an
     * implementation is registered under has U+FFFD in its place, which the
     * library didn't declare: the live program refuses it with the core's
     * typed answer. (A program can't call such a function either: its text
     * reaches the core with U+FFFD there too.)
     */
    @Test
    fun anImplementedFunctionWhoseNameHoldsOneCantBeRegistered() {
        val library = createLibrary(listOf(box), functions = listOf(defineFunction("F\uD800", "", emptyList()) { JsonPrimitive(1) }))
        try {
            LiveProgram(library).dispose()
            fail("registered")
        } catch (error: OpenUIException) {
            assertEquals(OpenUIException.Kind.InvalidJson, error.kind)
            assertEquals("expected a declared library function name", error.message)
        }
    }
}
