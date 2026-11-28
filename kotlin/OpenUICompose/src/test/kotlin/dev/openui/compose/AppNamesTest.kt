package dev.openui.compose

import dev.openui.compose.ffi.ComponentLibrary
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The names an app developer gives for the core (a live program's root,
 * a library's root, a binding prop's component and prop) holding a lone
 * surrogate are refused with a typed error, not replaced with U+FFFD (ruled
 * on #261): a replaced name is wrong output, and could match a name that
 * really holds U+FFFD. A name with a whole pair is used as given.
 */
class AppNamesTest {
    /** Input's one prop is named with [name]; Box takes anything. */
    private fun library(name: String, root: String? = null) = Library(ComponentLibrary(
        """{"${'$'}defs":{"Box":{"properties":{"value":{}}},"Input":{"properties":{"$name":{}}}}}""",
    ), root, emptyList())

    private val loneNames = listOf("Bo\uD800x", "Bo\uDC00x", "Box\uDBFF", "\uDFFFBox", "Bo\uDC00\uD800x")

    private fun refused(what: String, call: () -> Unit) {
        try {
            call()
        } catch (error: OpenUIException) {
            assertEquals("$what: ${error.message}", OpenUIException.Kind.InvalidArgument, error.kind)
            assertTrue("$what: the message says why: ${error.message}", "lone surrogate" in error.message!!)
            return
        }
        fail("$what was not refused")
    }

    @Test
    fun aLoneSurrogateInAnyNameTheAppGivesIsRefusedTyped() {
        val lib = library("value")
        for (name in loneNames) {
            refused("the root $name") { LiveProgram(lib, root = name) }
            refused("the library's root $name") { LiveProgram(library("value", root = name)) }
            refused("a binding prop's component $name") { LiveProgram(lib, bindings = listOf(BindingProp(name, "value"))) }
            refused("a binding prop's prop $name") { LiveProgram(lib, bindings = listOf(BindingProp("Input", name))) }
            refused("createLibrary's root $name") {
                createLibrary(listOf(defineComponent("Box", "A box.", emptyList())), root = name)
            }
        }
    }

    @Test
    fun aRootGivenOverridesTheLibrarysAndOnlyTheOneUsedIsChecked() = runBlocking {
        // The library's root is not the one used when the live program is given its own.
        val live = LiveProgram(library("value", root = "Bo\uD800x"), root = "Box")
        try {
            live.show("x = Box(1)")
            assertEquals("Box", live.root?.typeName)
        } finally {
            live.dispose()
        }
    }

    /** Whether the Input in `root = Input($v)` drew its prop as a binding marker. */
    private suspend fun bindsInput(lib: Library, prop: String): Boolean {
        val live = LiveProgram(lib, bindings = listOf(BindingProp("Input", prop)))
        try {
            live.show("\$v = 1\nroot = Input(\$v)")
            return live.root!!.props.single().value is PropValue.Binding
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aNameWithAWholePairIsUsedAsGiven() = runBlocking {
        // A prop whose name holds a whole pair is marked and binds.
        assertTrue("a whole pair binds", bindsInput(library("va😀lue"), "va😀lue"))
        // A prop that really holds U+FFFD: the lone-surrogate name that
        // used to be replaced, and so marked it, is refused instead.
        val replacement = library("va�lue")
        assertTrue("U+FFFD binds as itself", bindsInput(replacement, "va�lue"))
        refused("the name U+FFFD would have stood for") { runBlocking { bindsInput(replacement, "va\uD800lue") } }

        val live = LiveProgram(library("value"), root = "Bo😀x")
        try {
            live.show("root = Box(1)")
            assertEquals(JsonPrimitive(1), (live.root!!.prop("value") as PropValue.Scalar).json)
        } finally {
            live.dispose()
        }
    }

    /**
     * The prompt spec text is not a name: a lone surrogate in it becomes
     * U+FFFD, as the Swift library (whose strings can't hold one) and the
     * WebAssembly package (wasm-bindgen's string lowering) receive it. A
     * spec naming the binding prop `va\uD800lue` marks the prop that really
     * is `va\uFFFDlue`.
     */
    @Test
    fun aLoneSurrogateInThePromptSpecTextBecomesUFFFD() = runBlocking {
        val spec = "{\"components\": {\"Input\": {\"signature\": \"Input(va\uD800lue?: \$binding<any>)\"}}}"
        val live = LiveProgram(library("va\uFFFDlue"), promptSpec = spec)
        try {
            live.show("\$v = 1\nroot = Input(\$v)")
            val prop = live.root!!.props.single()
            assertEquals("va\uFFFDlue", prop.name)
            assertTrue("marked as a binding through U+FFFD", prop.value is PropValue.Binding)
        } finally {
            live.dispose()
        }
        // The same spec with the prop's real name marks nothing that isn't there.
        val plain = LiveProgram(library("value"), promptSpec = spec)
        try {
            plain.show("\$v = 1\nroot = Input(\$v)")
            assertTrue("no prop of that name: not a binding", plain.root!!.props.single().value !is PropValue.Binding)
        } finally {
            plain.dispose()
        }
    }
}
