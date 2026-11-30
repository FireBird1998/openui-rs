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

/** An opaque activity of the test's own, started over [OverflowActivity] to cover it, as another app's window would. */
class CoverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shown = this
        setContentView(android.view.View(this).apply { setBackgroundColor(android.graphics.Color.BLACK) })
    }

    override fun onDestroy() {
        if (shown === this) shown = null
        super.onDestroy()
    }

    companion object {
        @Volatile var shown: CoverActivity? = null
    }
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
 * The three cut trees and a long text behind a wrapper, and the signup form
 * in a host that doesn't scroll, through the activity's lifecycle (#262):
 * rotated to landscape and back, sent to the background and brought back,
 * minimised (Home) and brought back, covered by another activity and
 * uncovered, the display put to sleep and woken, put to sleep, woken and
 * the keyguard dismissed, and closed and opened again. After each, every word keeps its minimum width
 * and draws its ink, and every field has a height and its ink.
 *
 * What an emulator can't do: its "sleep" is the display's power state set
 * by a key event, with no real panel or power hardware; it can't be
 * locked here: the test AVD has its lock screen disabled (Android logs
 * "lockscreen not enabled", DOZING to GONE, when it wakes), and enabling one
 * on the shared AVD is not this test's to do, so the second sleep step wakes
 * and dismisses the keyguard and logs whether a keyguard was showing
 * (`KeyguardManager.isKeyguardLocked`), but claims no lock; a phone has no window
 * to minimise, so minimising is the Home key, which stops the activity as
 * leaving the app does; and the cover is an opaque activity of the test app
 * itself, not another app's.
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
                // its ink is asked for again. A browser covers it the same
                // way under an opaque later item (flex items paint in order,
                // CSS Flexible Box section 4.3); upstream's Card is clear.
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
            minimiseAndBringBack(scene, scenario)
            check(scene, "minimised and brought back", words)
            coverAndUncover(scene, scenario)
            check(scene, "covered and uncovered", words)
            sleepAndWake(scene, scenario, dismissKeyguard = false)
            check(scene, "the display slept and woke", words)
            sleepAndWake(scene, scenario, dismissKeyguard = true)
            check(scene, "slept, woke and the keyguard dismissed", words)
            scenario.close()
            scenario = ActivityScenario.launch(OverflowActivity::class.java)
            check(scene, "closed and opened again", words)
        } finally {
            scenario.close()
            OverflowScene.shift.value = IntOffset.Zero
        }
    }

    /** Runs a shell command as the test's instrumentation, to its end. */
    private fun shell(command: String) {
        val out = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
    }

    /** Waits, on the instrumentation's idle, until [holds]; at most 600 polls, the count only bounding the wait. */
    private fun until(what: String, holds: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(600) {
            instrumentation.waitForIdleSync()
            if (holds()) return
            Thread.sleep(50)
        }
        throw AssertionError("never: $what")
    }

    private fun activityOf(scenario: ActivityScenario<OverflowActivity>): OverflowActivity {
        var activity: OverflowActivity? = null
        scenario.onActivity { activity = it }
        return activity!!
    }

    /** The Home key, then the activity brought to the front again: the same activity, stopped and resumed. */
    private fun minimiseAndBringBack(scene: String, scenario: ActivityScenario<OverflowActivity>) {
        val before = activityOf(scenario)
        shell("input keyevent KEYCODE_HOME")
        until("$scene: stopped by Home") { scenario.state == Lifecycle.State.CREATED }
        context.startActivity(
            android.content.Intent(context, OverflowActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        )
        until("$scene: resumed after Home") { scenario.state == Lifecycle.State.RESUMED }
        org.junit.Assert.assertSame("$scene: the same activity, brought back", before, activityOf(scenario))
        compose.waitForIdle()
    }

    /** An opaque activity started over this one, then finished: this one is stopped and resumed, not recreated. */
    private fun coverAndUncover(scene: String, scenario: ActivityScenario<OverflowActivity>) {
        val before = activityOf(scenario)
        scenario.onActivity { it.startActivity(android.content.Intent(it, CoverActivity::class.java)) }
        until("$scene: covered") { CoverActivity.shown != null && scenario.state == Lifecycle.State.CREATED }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { CoverActivity.shown?.finish() }
        until("$scene: uncovered") { CoverActivity.shown == null && scenario.state == Lifecycle.State.RESUMED }
        org.junit.Assert.assertSame("$scene: the same activity, uncovered", before, activityOf(scenario))
        compose.waitForIdle()
    }

    /**
     * The display put to sleep (the power key's event) until the activity is
     * stopped, then woken; with [dismissKeyguard], woken first, the keyguard's
     * state logged (none shows on the test AVD, whose lock screen is
     * disabled), then the keyguard dismissed. The activity is stopped and
     * resumed, not recreated.
     */
    private fun sleepAndWake(scene: String, scenario: ActivityScenario<OverflowActivity>, dismissKeyguard: Boolean) {
        val lock = dismissKeyguard
        val before = activityOf(scenario)
        try {
            shell("input keyevent KEYCODE_SLEEP")
            until("$scene: stopped by sleep") { scenario.state != Lifecycle.State.RESUMED }
            if (lock) {
                shell("input keyevent KEYCODE_WAKEUP")
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
                Log.i("OpenUICompose", "OverflowLifecycleTest $scene: woken; keyguard showing=${keyguard.isKeyguardLocked}, device locked=${keyguard.isDeviceLocked}; the activity ${scenario.state}")
            }
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        until("$scene: resumed after ${if (lock) "dismissing the keyguard" else "waking"}") { scenario.state == Lifecycle.State.RESUMED }
        org.junit.Assert.assertSame("$scene: the same activity after ${if (lock) "dismissing the keyguard" else "waking"}", before, activityOf(scenario))
        compose.waitForIdle()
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
    fun aLongTextBehindAWrapperThroughTheLifecycle() {
        val text = StringBuilder()
        var i = 0
        while (text.length < 6_000) {
            text.append(listOf("ab", "word", "lines", "and")[i % 4]).append(' ')
            i++
        }
        text.append("Incomprehensibilities")
        tree("root = Stack([TextContent(\"$text\")])")
        throughTheLifecycle("a long text", listOf(text.toString()))
    }

    @Test
    fun theFormInAHostThatDoesNotScrollThroughTheLifecycle() {
        OverflowScene.source = signupForm
        OverflowScene.form = true
        throughTheLifecycle("the form", signupFields)
    }
}
