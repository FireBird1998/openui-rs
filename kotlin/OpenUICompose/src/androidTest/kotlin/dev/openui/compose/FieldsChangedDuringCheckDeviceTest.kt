package dev.openui.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The confirm's case on ART with a real hostile pattern: a field emptied
 * (by `setField`, and by `enter` as a person would) while another field's
 * slow match runs is checked again, so the click gives its error and sends
 * nothing. `^(?:(a+)+$|.*!)` on 28 a's and "!" backtracks for seconds on
 * ART before `.*!` matches. The caps only keep
 * a broken build from hanging the suite; nothing is timed.
 */
@RunWith(AndroidJUnit4::class)
class FieldsChangedDuringCheckDeviceTest {
    private val schema = "{\"\$defs\":{\"Input\":{\"properties\":{\"name\":{},\"value\":{},\"rules\":{}}},\"Button\":{\"properties\":{\"label\":{},\"action\":{},\"variant\":{}}},\"Form\":{\"properties\":{\"name\":{},\"fields\":{},\"buttons\":{}}},\"Buttons\":{\"properties\":{\"buttons\":{}}}}}"

    private fun matching(): Boolean = Thread.getAllStackTraces().any { (thread, frames) ->
        thread.name.startsWith(PatternThread.NAME) &&
            frames.any { it.className.startsWith("java.util.regex.") || it.className.contains("icu", ignoreCase = true) }
    }

    /**
     * Clicks Go on Main, waits until the form-check thread is inside a real
     * match, then runs [edit] on Main; the click must give the emptied
     * field's error and send nothing.
     */
    private fun raceDuringAHostileMatch(edit: suspend (LiveProgram) -> Unit) {
        val events = mutableListOf<HostEvent>()
        val live = LiveProgram(Library(dev.openui.compose.ffi.ComponentLibrary(schema), null, emptyList()), onHostEvent = { events += it })
        try {
            runBlocking(Dispatchers.Main) {
                live.show("root = Form(\"f\", [Input(\"name\", \"Ada\", {required: true}), Input(\"code\", \"${"a".repeat(28)}!\", {pattern: \"^(?:(a+)+\$|.*!)\"})], Buttons([Button(\"Go\", @ToAssistant(\"go\"))]))")
            }
            val button = ((live.root!!.prop("buttons") as PropValue.ElementValue).element.prop("buttons") as PropValue.ListValue).items[0]
                .let { (it as PropValue.ElementValue).element }
            val click = CoroutineScope(Dispatchers.Main).async { live.click(button, form = "f") }
            var polls = 0
            while (!matching()) {
                if (++polls > 1200) fail("the match never started")
                Thread.sleep(50)
            }
            runBlocking(Dispatchers.Main) { edit(live) }
            val outcome = runBlocking { withTimeout(300_000) { click.await() } }
            assertEquals(mapOf("name" to "This field is required"), outcome.fieldErrors)
            assertTrue("nothing was sent", events.isEmpty())
        } finally {
            live.dispose()
        }
    }

    @Test
    fun aFieldSetEmptyDuringAHostileMatchIsCheckedAgainAndNothingIsSent() =
        raceDuringAHostileMatch { it.setField("f", "name", JsonPrimitive("")) }

    @Test
    fun aFieldEnteredEmptyDuringAHostileMatchIsCheckedAgainAndNothingIsSent() = raceDuringAHostileMatch { live ->
        val name = (live.root!!.prop("fields") as PropValue.ListValue).items[0].let { (it as PropValue.ElementValue).element }
        live.enter(JsonPrimitive(""), name, form = "f")
    }
}
