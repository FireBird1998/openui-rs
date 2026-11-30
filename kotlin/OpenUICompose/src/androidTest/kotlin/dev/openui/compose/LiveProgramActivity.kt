package dev.openui.compose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext

/**
 * The live program's worker dispatcher, which a test can hold: while held,
 * the work dispatched to it waits, in order, until [release]. A turn whose
 * worker part is held holds the call lock and has not run that part yet.
 * It has not necessarily entered the session: an app turn is admitted
 * before it reaches the worker, but a driver turn (a tool answer, a refresh,
 * a drawing's pause or resume) is admitted on the worker, by its claim, so a
 * held driver turn has not been admitted, and a dispose meanwhile refuses
 * it. Unheld, it is [Dispatchers.Default].
 */
class HeldWork : CoroutineDispatcher() {
    private val inner = Dispatchers.Default
    private val waiting = ArrayList<Pair<CoroutineContext, Runnable>>()
    private var held = false

    /** How many pieces of work are waiting. */
    val waitingCount: Int get() = synchronized(this) { waiting.size }

    fun hold() = synchronized(this) { held = true }

    fun release() {
        val queued = synchronized(this) {
            held = false
            waiting.toList().also { waiting.clear() }
        }
        queued.forEach { (context, block) -> inner.dispatch(context, block) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(this) {
            if (held) {
                waiting += context to block
                return
            }
        }
        inner.dispatch(context, block)
    }
}

/** Keeps a live program across configuration changes, as an app would, and disposes it when cleared. */
class LiveViewModel : ViewModel() {
    /** The live program's worker, which ToolProviderScreenTest holds to order a turn against the dispose. */
    val work = HeldWork()

    val live = LiveProgram(createLibrary(listOf(
        defineComponent("TextContent", "A paragraph of text.", listOf(PropDefinition("text", PropType.string))),
        // An element with an action, for ToolProviderScreenTest's mutation.
        defineComponent("Button", "A button.", listOf(PropDefinition("label", PropType.string), PropDefinition("action", PropType.any))),
    )), null, null, emptyList(), work)

    var cleared = false
        private set

    override fun onCleared() {
        cleared = true
        live.dispose()
    }
}

/** An activity drawing its view model's live program in the test's own theme. */
class LiveProgramActivity : ComponentActivity() {
    lateinit var model: LiveViewModel
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[LiveViewModel::class.java]
        setContentView(ComposeView(this).apply {
            setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Surface { ElementView(model.live) }
                }
            }
        })
    }
}
