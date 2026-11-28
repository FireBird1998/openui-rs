package dev.openui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Pauses and resumes [live]'s queries with the screen: this drawing is on
 * screen while it is in composition and its lifecycle is started. Queries
 * pause when the last drawing of the program leaves the screen (its
 * activity goes to the background or is recreated, or it leaves
 * composition) and resume when one comes back, as OpenUINative's views do
 * on appearing and disappearing. A rotation leaves and comes back.
 */
@Composable
internal fun QueriesFollowTheScreen(live: LiveProgram) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(live, owner) {
        var onScreen = false
        fun set(visible: Boolean) {
            if (visible == onScreen) return
            onScreen = visible
            live.drawingVisible(visible)
        }
        // Adding the observer replays the events up to the current state,
        // so a drawing composed while started comes on screen at once.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> set(true)
                Lifecycle.Event.ON_STOP -> set(false)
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
