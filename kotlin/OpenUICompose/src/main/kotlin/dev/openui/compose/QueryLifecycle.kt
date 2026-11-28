package dev.openui.compose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Pauses and resumes [live]'s queries with the screen: this drawing is on
 * screen while it is in composition and its lifecycle is started. Queries
 * pause when the last drawing of the program leaves the screen (its
 * activity goes to the background or finishes, or the drawing leaves
 * composition) and resume when one comes back, as OpenUINative's views do
 * on appearing and disappearing.
 *
 * A configuration change is not leaving the screen: when the drawing's
 * activity stops or its composition ends because the activity is being
 * recreated for a new configuration (a rotation, dark mode, a new locale or
 * font scale: `Activity.isChangingConfigurations`), nothing pauses, and the
 * new activity's drawing carries on. Calls in flight, a mutation's included,
 * go on as if nothing happened. A drawing whose context is not an activity
 * (a window of a service, say) has no activity to ask, so every stop of
 * its lifecycle pauses the queries, a configuration change's included.
 */
@Composable
internal fun QueriesFollowTheScreen(live: LiveProgram) {
    val owner = LocalLifecycleOwner.current
    val activity = LocalContext.current.activity()
    DisposableEffect(live, owner, activity) {
        var onScreen = false
        fun set(visible: Boolean) {
            if (visible == onScreen) return
            onScreen = visible
            live.drawingVisible(visible, changingConfiguration = !visible && activity?.isChangingConfigurations == true)
        }
        // Adding the observer replays the events up to the current state,
        // so a drawing composed while started comes on screen at once.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> set(true)
                // A stop for a configuration change keeps the drawing on
                // screen: it is counted out when its composition ends.
                Lifecycle.Event.ON_STOP -> if (activity?.isChangingConfigurations != true) set(false)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            set(false)
        }
    }
}

/** The activity this context belongs to, if any. */
private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}
