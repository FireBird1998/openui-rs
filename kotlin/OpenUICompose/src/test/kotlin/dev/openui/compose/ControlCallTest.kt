package dev.openui.compose

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ControlCall's own guard, with no drawing in between: on the device a
 * disabled Material button drops a second tap before it reaches the
 * ControlCall, so only calling `launch` twice shows that the ControlCall
 * itself runs one call at a time.
 */
class ControlCallTest {
    private val textContent = defineComponent(
        name = "TextContent",
        description = "A paragraph of text.",
        props = listOf(PropDefinition("text", PropType.string)),
    )

    @Test
    fun aSecondLaunchWhileTheFirstCallRunsDoesNothing() {
        val live = LiveProgram(createLibrary(listOf(textContent)))
        try {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            // Unconfined: each call runs at once, up to where it waits on the gate.
            val call = ControlCall(live, CoroutineScope(Dispatchers.Unconfined), mutableStateOf(false))
            assertTrue(call.enabled)
            call.launch { calls++; gate.await() }
            call.launch { calls++ }
            assertEquals("the second launch, while the first runs, ran nothing", 1, calls)
            assertFalse("disabled while its call runs", call.enabled)
            gate.complete(Unit)
            assertTrue("enabled once it returns", call.enabled)
            call.launch { calls++ }
            assertEquals("a launch after it returns runs", 2, calls)
        } finally {
            live.dispose()
        }
    }

    @Test
    fun withNoLiveProgramItIsEnabledAndALaunchRunsNothing() {
        var calls = 0
        val call = ControlCall(null, CoroutineScope(Dispatchers.Unconfined), mutableStateOf(false))
        assertTrue(call.enabled)
        call.launch { calls++ }
        assertEquals(0, calls)
    }
}
