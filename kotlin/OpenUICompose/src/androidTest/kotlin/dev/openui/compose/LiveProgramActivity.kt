package dev.openui.compose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

/** Keeps a live program across configuration changes, as an app would, and disposes it when cleared. */
class LiveViewModel : ViewModel() {
    val live = LiveProgram(createLibrary(listOf(
        defineComponent("TextContent", "A paragraph of text.", listOf(PropDefinition("text", PropType.string))),
        // An element with an action, for ToolProviderScreenTest's mutation.
        defineComponent("Button", "A button.", listOf(PropDefinition("label", PropType.string), PropDefinition("action", PropType.any))),
    )))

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
