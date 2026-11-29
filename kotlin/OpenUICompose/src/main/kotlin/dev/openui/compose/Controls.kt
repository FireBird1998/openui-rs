package dev.openui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * What every drawn control that acts on its live program shares (Button and
 * Table's pages here; Input, TextArea and Select with #264): the live
 * program it acts on, the form it sits in, and how a person's click or entry
 * reaches the live program.
 */

/**
 * The live program `ElementView(live)` draws, for the base components that
 * act on it; null when an element is drawn on its own (`ElementView(element)`).
 * A Button is then enabled and a tap on it does nothing, as OpenUINative's
 * (`.disabled(!(live?.acceptsInteractions ?? true))`, and its action's
 * `guard let live ... else { return }`): nothing is sent, no host event
 * reaches an app, and no failure is kept, since there is no live program to
 * keep one.
 */
internal val LocalLiveProgram: ProvidableCompositionLocal<LiveProgram?> = staticCompositionLocalOf { null }

/**
 * The form a control is drawn in, as OpenUINative's `formName` and
 * `formContext`: provided by the Form drawing around its fields and buttons.
 * [name] is the form's name, which clicks and entries pass to the live
 * program; [fieldErrors] are the errors the last click that checked the form
 * found, by field name, in upstream's words, for FormControl to show (empty
 * once a check passes, as upstream's `validateForm` clears them).
 */
internal class FormDrawing(val name: String?) {
    var fieldErrors: Map<String, String> by mutableStateOf(emptyMap())
}

internal val LocalForm: ProvidableCompositionLocal<FormDrawing?> = staticCompositionLocalOf { null }

/**
 * One drawn control's calls into its live program, as OpenUINative's
 * `acceptsInteractions` and `attempt`: the control is [enabled] unless its
 * live program is blocked (streaming, or a bundle not settled: upstream
 * disables its controls then, Live.swift's `acceptsInteractions`) or the
 * control's own call is still running, so one press runs one action. With no
 * live program it is enabled and [launch] does nothing, as OpenUINative's.
 * Disabling it while its own call runs is not upstream's: upstream's form
 * check runs synchronously inside the click, so a second click can't arrive
 * before the first returns; here the check runs off the main thread, and
 * staying enabled would let a second press submit in between. Text fields
 * (Input, TextArea, #264) don't use it: every keystroke is a call, and
 * disabling the field while one runs would drop its focus and the keyboard's
 * composition, so they keep a refusal in [LiveProgram.failure] themselves. A call is made on the composition's main-thread scope, so it
 * ends with the control: one whose check is still running when the control
 * leaves the screen is cancelled and runs nothing, and one that has started
 * its turn in the core finishes it (ADR 0020). A typed refusal (stale,
 * disposed, a label that isn't text) is kept in [LiveProgram.failure], not
 * thrown into the app; anything else, an app's own exception from its host
 * event handler included, propagates as it would from the app's own call.
 */
@Stable
internal class ControlCall(
    private val live: LiveProgram?,
    private val scope: CoroutineScope,
    /**
     * Whether this control's own call is in flight. Remembered by the
     * control, outside the ControlCall (as #264's is), so a new live program
     * arriving while a click still runs makes a new ControlCall that is
     * still disabled until that click returns.
     */
    private val busy: MutableState<Boolean>,
) {
    val enabled: Boolean get() = live == null || (!live.isBlocked && !busy.value)

    /** Makes [call] with the live program, if there is one and the control is [enabled]; otherwise nothing. */
    fun launch(call: suspend (LiveProgram) -> Unit) {
        val live = live ?: return
        if (!enabled) return
        busy.value = true
        live.failure = null
        scope.launch {
            try {
                call(live)
            } catch (refused: OpenUIException) {
                live.failure = refused
            } finally {
                busy.value = false
            }
        }
    }
}

/** The [ControlCall] of the control drawn here, on the live program drawn around it. */
@Composable
internal fun rememberControlCall(): ControlCall {
    val live = LocalLiveProgram.current
    val scope = rememberCoroutineScope()
    val busy = remember { mutableStateOf(false) }
    return remember(live, scope) { ControlCall(live, scope, busy) }
}
