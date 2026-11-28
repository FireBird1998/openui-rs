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
 * A lone surrogate (half of a UTF-16 pair on its own) in a library
 * definition. A component, prop, function, action or parameter name holding
 * one is refused by `createLibrary` with `InvalidArgument` before anything is
 * made, the rule for a live program's root and binding names (#261); every
 * kind of name the same way. The rest of the definition crosses to the core
 * with each lone surrogate escaped, the way every other caller value
 * crosses, and the core keeps the lone unit; the generated binding's untyped
 * `MalformedInputException` never escapes.
 */
class LoneSurrogateDefinitionTest {
    private val box = defineComponent("Box", "", listOf(PropDefinition("value", PropType.any)))

    private fun Library.spec(): JsonObject = readJson(promptSpec, "the prompt spec").jsonObject

    private fun JsonObject.entry(group: String, name: String): JsonObject {
        val entries = getValue(group).jsonObject
        return entries[name]?.jsonObject ?: throw AssertionError("no $group entry named ${name.map { it.code.toString(16) }}: ${entries.keys}")
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    /** Each kind of name, given [name]; [what] is how the refusal names it. */
    private fun kinds(name: String): List<Pair<String, () -> Library>> = listOf(
        "a component name" to { createLibrary(listOf(box, defineComponent(name, "", emptyList()))) },
        "a prop name of Box" to { createLibrary(listOf(defineComponent("Box", "", listOf(PropDefinition(name, PropType.any))))) },
        "a function name" to { createLibrary(listOf(box), functions = listOf(defineFunction(name, "", emptyList()) { JsonPrimitive(1) })) },
        "an action name" to { createLibrary(listOf(box), actions = listOf(defineAction(name, "", emptyList()))) },
        "a parameter name of F" to {
            createLibrary(listOf(box), functions = listOf(defineFunction("F", "", listOf(FieldDefinition(name, PropType.any)))))
        },
        "a parameter name of A" to {
            createLibrary(listOf(box), actions = listOf(defineAction("A", "", listOf(FieldDefinition(name, PropType.any)))))
        },
        // Names inside a type: an inline object's fields and a named type's name.
        "a field name in the type of prop value of Box" to {
            createLibrary(listOf(defineComponent("Box", "", listOf(PropDefinition("value", fields(name))))))
        },
        "a field name in the type of prop rows of Box" to {
            createLibrary(listOf(defineComponent("Box", "", listOf(
                PropDefinition("rows", PropType.array(PropType.nullable(PropType.union(listOf(PropType.string, fields(name)))))),
            ))))
        },
        "a field name in the type of parameter p of F" to {
            createLibrary(listOf(box), functions = listOf(defineFunction("F", "", listOf(FieldDefinition("p", fields(name))))))
        },
        "a field name in the type of parameter p of A" to {
            createLibrary(listOf(box), actions = listOf(defineAction("A", "", listOf(FieldDefinition("p", fields(name))))))
        },
        "a field name in the return type of F" to {
            createLibrary(listOf(box), functions = listOf(defineFunction("F", "", emptyList(), returns = fields(name))))
        },
        "a type name in the type of prop value of Box" to {
            createLibrary(listOf(defineComponent("Box", "", listOf(PropDefinition("value", PropType.named(name, PropType.string))))))
        },
        "a type name in the type of prop value of Box" to {
            createLibrary(listOf(defineComponent("Box", "", listOf(
                PropDefinition("value", PropType.record(PropType.objectOf(listOf(FieldDefinition("k", PropType.named(name, PropType.number)))))),
            ))))
        },
        "a type name in the return type of F" to {
            createLibrary(listOf(box), functions = listOf(defineFunction("F", "", emptyList(), returns = PropType.named(name, PropType.string))))
        },
    )

    private fun fields(name: String) = PropType.objectOf(listOf(FieldDefinition("ok", PropType.number), FieldDefinition(name, PropType.string)))

    @Test
    fun everyKindOfNameHoldingALoneSurrogateIsRefusedBeforeAnythingIsMade() {
        // A high one, a low one, and a pair the wrong way round (two lone ones).
        for ((name, at) in listOf("N\uD800" to 1, "\uDC00N" to 0, "N\uDC00\uD800" to 1)) {
            for ((what, make) in kinds(name)) {
                try {
                    make()
                    fail("$what ${name.map { it.code.toString(16) }} was accepted")
                } catch (error: OpenUIException) {
                    assertEquals(what, OpenUIException.Kind.InvalidArgument, error.kind)
                    assertEquals("$what holds a lone surrogate at UTF-16 index $at, so nothing was done", error.message)
                }
            }
        }
    }

    @Test
    fun aNameWithAWholePairIsANameLikeAnyOther() {
        val name = "N\uD83D\uDE00"
        for ((what, make) in kinds(name)) {
            val spec = make().spec()
            assertTrue(what, name in spec.toString())
        }
        val library = createLibrary(listOf(box), functions = listOf(defineFunction(name, "", emptyList()) { JsonPrimitive(7) }))
        // Registered under its name as given (the language's identifiers
        // can't call it, but the session takes it).
        LiveProgram(library).dispose()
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

    /**
     * A reference holding a lone surrogate names nothing the library can
     * declare (such names are refused), so it is not refused here: the core
     * answers as for any name it doesn't know. A slot naming a component or
     * an action is its typed `InvalidJson`; a group's members are copied
     * into the prompt spec unchecked, as upstream copies them.
     */
    @Test
    fun aReferenceHoldingOneIsTheCoresAnswerForANameItDoesntKnow() {
        for ((type, message) in listOf(
            PropType.component("X\uD800") to "library definition: components[0].props[0].type: \"X\\ud800\" is not a component of the library",
            PropType.action("X\uD800") to "library definition: components[0].props[0].type: \"X\\ud800\" is not an action a slot can name " +
                "(the built-in ones are OpenUrl and ToAssistant, and the library's own actions)",
        )) {
            try {
                createLibrary(listOf(defineComponent("Box", "", listOf(PropDefinition("p", type)))))
                fail("accepted: $message")
            } catch (error: OpenUIException) {
                assertEquals(OpenUIException.Kind.InvalidJson, error.kind)
                assertEquals(message, error.message)
            }
        }
        val spec = createLibrary(listOf(box), groups = listOf(ComponentGroup("G", listOf("X\uD800")))).spec()
        assertTrue(spec.toString(), "\"X\uD800\"" in spec.toString())
    }

    @Test
    fun aRootThatIsNoComponentIsRefusedTyped() {
        try {
            createLibrary(listOf(box), root = "Nope")
            fail("accepted")
        } catch (error: OpenUIException) {
            assertEquals(OpenUIException.Kind.InvalidJson, error.kind)
            assertTrue(error.message, error.message!!.startsWith("[createLibrary] Root component \"Nope\""))
        }
    }
}
