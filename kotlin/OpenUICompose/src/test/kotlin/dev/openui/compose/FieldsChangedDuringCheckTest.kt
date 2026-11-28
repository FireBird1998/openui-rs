package dev.openui.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A click checks its form's fields outside the call lock, so the fields can
 * change while the check runs. The invariant: a plan runs only if the fields
 * it was checked against are the fields in the store when it runs. A field
 * changed during the check is checked again, as often as it takes, and the
 * click gives that check's errors or runs with the new values; a new program
 * shown during the check takes the stale path. The check is held at a test
 * seam (`beforeCheck`) until the test releases it, so nothing here depends on
 * how long a match takes. The 120 s caps only keep a broken build from
 * hanging the suite.
 */
class FieldsChangedDuringCheckTest {
    private val events = mutableListOf<HostEvent>()
    private val live = liveProgram(events)
    private val checks = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
    private var checked = 0

    private val program = """
        root = Form("f", [Input("name", "Ada", {required: true}), Input("code", "x", {pattern: "^x${'$'}"})], Buttons([Button("Go", @ToAssistant("go"))]))
    """.trimIndent()

    @After
    fun tearDown() = live.dispose()

    /** Shows the form, holds every check at the seam, and starts a click. */
    private fun clickHeld(): Deferred<ActionResult> {
        runBlocking { live.show(program) }
        live.beforeCheck = {
            checked++
            val release = CompletableDeferred<Unit>()
            checks.send(release)
            release.await()
        }
        return CoroutineScope(Dispatchers.Default).async { live.click(live.at("/buttons/buttons/0"), form = "f") }
    }

    /** The next check, once it is held at the seam. */
    private fun nextCheck(): CompletableDeferred<Unit> = runBlocking { withTimeout(120_000) { checks.receive() } }

    /** After a check is released: the next check that starts, or null when the click ended instead. */
    private fun anotherCheck(click: Deferred<ActionResult>): CompletableDeferred<Unit>? = runBlocking {
        withTimeout(120_000) {
            select {
                checks.onReceive { it }
                click.onAwait { null }
            }
        }
    }

    private fun result(click: Deferred<ActionResult>): ActionResult = runBlocking { withTimeout(120_000) { click.await() } }

    private fun field(value: String) = runBlocking { live.setField("f", "name", str(value)) }

    @Test
    fun aFieldMadeInvalidDuringTheCheckIsCheckedAgainAndNothingIsSent() {
        val click = clickHeld()
        val first = nextCheck()
        field("")
        first.complete(Unit)
        val second = anotherCheck(click) ?: throw AssertionError("the changed field was not checked again")
        second.complete(Unit)
        val outcome = result(click)
        assertEquals(mapOf("name" to "This field is required"), outcome.fieldErrors)
        assertTrue("nothing was sent", events.isEmpty() && outcome.events.isEmpty())
        assertEquals(2, checked)
    }

    @Test
    fun aFieldChangedToAnotherValidValueIsSentWithTheNewValue() {
        val click = clickHeld()
        val first = nextCheck()
        field("Bob")
        first.complete(Unit)
        (anotherCheck(click) ?: throw AssertionError("not checked again")).complete(Unit)
        val outcome = result(click)
        assertTrue(outcome.fieldErrors.isEmpty())
        val sent = events.single().formState as JsonObject
        assertEquals("the value the store holds when the plan runs", "{\"f\":{\"name\":{\"value\":\"Bob\"}}}", stringify(sent))
        assertEquals(2, checked)
    }

    @Test
    fun aFieldChangedTwiceIsCheckedTwiceMore() {
        val click = clickHeld()
        val first = nextCheck()
        field("Bo")
        first.complete(Unit)
        val second = anotherCheck(click) ?: throw AssertionError("not checked a second time")
        field("Bob")
        second.complete(Unit)
        val third = anotherCheck(click) ?: throw AssertionError("not checked a third time")
        third.complete(Unit)
        assertTrue(result(click).fieldErrors.isEmpty())
        assertEquals(3, checked)
        assertEquals("{\"f\":{\"name\":{\"value\":\"Bob\"}}}", stringify(events.single().formState!!))
    }

    @Test
    fun aNewProgramShownDuringTheCheckIsTheStalePath() {
        val click = clickHeld()
        val first = nextCheck()
        runBlocking { live.show(program) }
        first.complete(Unit)
        val error = try {
            result(click)
            null
        } catch (e: OpenUIException) {
            e
        }
        assertEquals(OpenUIException.Kind.Stale, error?.kind)
        assertTrue("nothing was sent", events.isEmpty())
        assertEquals(1, checked)
    }

    @Test
    fun anUnchangedFormIsCheckedOnceAndSent() {
        val click = clickHeld()
        nextCheck().complete(Unit)
        assertTrue(result(click).fieldErrors.isEmpty())
        assertEquals(1, events.size)
        assertEquals(1, checked)
    }
}
