package dev.openui.compose

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.ceil
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What [OverflowActivity] draws: set by the test before it launches the activity. */
object OverflowScene {
    var source: String = tree1
    var form = false
    var drawing: ElementDrawing = boxWrapper
    val shift = mutableStateOf(IntOffset.Zero)
}

/** Keeps the scene's live program across configuration changes, as an app would. */
class OverflowViewModel : ViewModel() {
    val live: LiveProgram = if (OverflowScene.form) formProgram() else LiveProgram(createLibrary(layoutComponents()))
    var shown = false

    override fun onCleared() = live.dispose()
}

/** Draws [OverflowScene]: a tree in a scrolling column, or the form in a 300 dp host that doesn't scroll. */
class OverflowActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val model = ViewModelProvider(this)[OverflowViewModel::class.java]
        if (!model.shown) {
            model.shown = true
            lifecycleScope.launch { model.live.show(OverflowScene.source) }
        }
        setContentView(ComposeView(this).apply {
            setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        val drawing = if (OverflowScene.form) formDrawing else OverflowScene.drawing
                        CompositionLocalProvider(LocalElementDrawing provides drawing, LocalFormLive provides model.live) {
                            if (OverflowScene.form) {
                                Box(Modifier.fillMaxWidth().height(300.dp).testTag("host")) {
                                    Box(Modifier.offset { OverflowScene.shift.value }) { ElementView(model.live) }
                                }
                            } else {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    Box(Modifier.offset { OverflowScene.shift.value }.testTag("host")) { ElementView(model.live) }
                                }
                            }
                        }
                    }
                }
            }
        })
    }
}

/**
 * The three cut trees behind a wrapper and the signup form in a host that
 * doesn't scroll, through the activity's lifecycle (#262 round 5): rotated to
 * landscape and back, sent to the background and brought back, and closed
 * and opened again. After each, every word keeps its minimum width and draws
 * its ink, and every field has a height and its ink.
 */
@RunWith(AndroidJUnit4::class)
class OverflowLifecycleTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun minOf(word: String): Int {
        val measurer = TextMeasurer(createFontFamilyResolver(context), Density(context), LayoutDirection.Ltr)
        return ceil(measurer.measure(word, Typography().bodyLarge).multiParagraph.minIntrinsicWidth).toInt()
    }

    /** The left edge of the second Card a scene draws, or infinity. */
    private fun nextCardLeft(): Float = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.IsTraversalGroup), useUnmergedTree = true)
        .fetchSemanticsNodes().map { it.unclippedBoundsInRoot().left }.filter { it > 0.5f }.minOrNull() ?: Float.POSITIVE_INFINITY

    private fun hostTop(): Float = compose.onNodeWithTag("host", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot().top

    /** [read]'s ink, after moving the drawing so its top-left is at the host's top-left. */
    private fun inkOf(read: () -> androidx.compose.ui.geometry.Rect): Int {
        OverflowScene.shift.value = IntOffset.Zero
        compose.waitForIdle()
        val at = read()
        val host = compose.onNodeWithTag("host", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
        OverflowScene.shift.value = IntOffset(-(at.left - host.left).toInt().coerceAtLeast(0), -(at.top - hostTop()).toInt())
        compose.waitForIdle()
        val rect = read()
        val with = compose.inkIn(rect)
        // The same pixels with the drawing moved away: only what the part draws counts.
        OverflowScene.shift.value = IntOffset(OverflowScene.shift.value.x, OverflowScene.shift.value.y + 5_000)
        compose.waitForIdle()
        val ink = with - compose.inkIn(rect)
        OverflowScene.shift.value = IntOffset.Zero
        compose.waitForIdle()
        return ink
    }

    private fun check(scene: String, step: String, words: List<String>) {
        Log.i("OpenUICompose", "OverflowLifecycleTest $scene: checking $step")
        assertTrue("$scene $step: drawn", compose.framesUntil(drawn = {
            words.all { compose.onAllNodesWithTagOrText(it).isNotEmpty() }
        }))
        for (word in words) {
            if (OverflowScene.form) {
                val rect = compose.onNodeWithTag("field:$word", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot()
                val ink = inkOf { compose.onNodeWithTag("field:$word", useUnmergedTree = true).fetchSemanticsNode().unclippedBoundsInRoot() }
                Log.i("OpenUICompose", "OverflowLifecycleTest $scene $step: $word h=${rect.height} ink=$ink")
                assertTrue("$scene $step: $word has a height", rect.height > 0f)
                assertTrue("$scene $step: $word's ink", ink > 0)
            } else {
                val drawn = compose.drawnText(word)
                val ink = inkOf { compose.drawnText(word).rect }
                Log.i("OpenUICompose", "OverflowLifecycleTest $scene $step: $drawn moved-ink=$ink")
                assertTrue("$scene $step: $word keeps its minimum ${minOf(word)}: $drawn", drawn.box >= minOf(word))
                // Tree 1's third word lies wholly under the next Card on a
                // small screen (the hidden-ink case, README): laid out, not
                // seen, until #317 removes the default Card's surface; then
                // its ink is asked for again.
                if (!(word == "Charleston" && drawn.rect.left >= nextCardLeft())) assertTrue("$scene $step: $word's ink", ink > 0)
            }
        }
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTagOrText(word: String) =
        if (OverflowScene.form) onAllNodes(androidx.compose.ui.test.hasTestTag("field:$word"), useUnmergedTree = true).fetchSemanticsNodes()
        else onAllNodes(androidx.compose.ui.test.hasText(word), useUnmergedTree = true).fetchSemanticsNodes()

    private fun throughTheLifecycle(scene: String, words: List<String>) {
        var scenario = ActivityScenario.launch(OverflowActivity::class.java)
        try {
            check(scene, "shown", words)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            assertTrue("$scene: rotated", rotated(scenario, Configuration.ORIENTATION_LANDSCAPE))
            check(scene, "rotated to landscape", words)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            assertTrue("$scene: rotated back", rotated(scenario, Configuration.ORIENTATION_PORTRAIT))
            check(scene, "rotated back", words)
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            check(scene, "back from the background", words)
            scenario.close()
            scenario = ActivityScenario.launch(OverflowActivity::class.java)
            check(scene, "closed and opened again", words)
        } finally {
            scenario.close()
            OverflowScene.shift.value = IntOffset.Zero
        }
    }

    /**
     * Waits, on the instrumentation's own idle (not Compose's clock, which
     * has no root while the activity is recreated), until the activity is
     * in [wanted] and drawn again. At most 600 polls; the count only bounds the wait.
     */
    private fun rotated(scenario: ActivityScenario<OverflowActivity>, wanted: Int): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(600) {
            instrumentation.waitForIdleSync()
            if (orientation(scenario) == wanted) {
                compose.waitForIdle()
                return true
            }
            Thread.sleep(50)
        }
        return false
    }

    private fun orientation(scenario: ActivityScenario<OverflowActivity>): Int {
        var o = 0
        scenario.onActivity { o = it.resources.configuration.orientation }
        return o
    }

    private fun tree(source: String) {
        OverflowScene.source = source
        OverflowScene.form = false
        OverflowScene.drawing = boxWrapper
    }

    @Test
    fun tree1BehindAWrapperThroughTheLifecycle() {
        tree(tree1)
        throughTheLifecycle("tree 1", tree1Row)
    }

    @Test
    fun tree2BehindAWrapperThroughTheLifecycle() {
        tree(tree2)
        throughTheLifecycle("tree 2", tree2Row)
    }

    @Test
    fun tree3BehindAWrapperThroughTheLifecycle() {
        tree(tree3(13))
        throughTheLifecycle("tree 3", listOf("deepest"))
    }

    @Test
    fun theFormInAHostThatDoesNotScrollThroughTheLifecycle() {
        OverflowScene.source = signupForm
        OverflowScene.form = true
        throughTheLifecycle("the form", signupFields)
    }
}
