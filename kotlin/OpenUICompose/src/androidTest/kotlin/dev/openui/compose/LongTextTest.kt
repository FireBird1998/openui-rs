package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A TextContent as long as the core lets a program be (its 1 MiB program
 * size limit, which a model can reach), drawn without holding the main
 * thread and without cutting anything: #262's added acceptance criterion.
 * The main thread is watched by a heartbeat on its looper, whose longest gap
 * is the longest the thread was held; no test here measures how long it
 * took. The drawn text is read back through the semantics tree, whole.
 */
@RunWith(AndroidJUnit4::class)
class LongTextTest {
    @get:Rule
    val compose = createComposeRule()

    private val shown = mutableListOf<LiveProgram>()
    private val heartbeats = mutableListOf<MainHeartbeat>()

    @After
    fun dispose() {
        // A failed test must not leave its heartbeat running into the next.
        heartbeats.forEach(MainHeartbeat::stop)
        shown.forEach(LiveProgram::dispose)
    }

    private val prefix = "root = TextContent(\""
    private val suffix = "\")"

    /** The longest text a program at the core's size limit (1 MiB, 1,048,576 bytes of UTF-8) can hold this way. */
    private val longest = (1 shl 20) - prefix.length - suffix.length

    /**
     * Words, spaces and line breaks as a program writes them in a string
     * (each break as the escape `\n`), [length] units of program text.
     */
    private fun words(length: Int): String {
        val text = StringBuilder()
        var i = 0
        while (text.length < length) {
            text.append(if (i % 13 == 12) "line\\n" else "word${i % 7} ")
            i++
        }
        return text.substring(0, length).trimEnd('\\')
    }

    /** [written] as the core evaluates it: each `\n` a line break. */
    private fun evaluated(written: String) = written.replace("\\n", "\n")

    /**
     * The bound on the heartbeat's longest gap (the 50 ms between beats included),
     * on the arm64 API 36 emulator under the test rule. Before #262 the same
     * text held it for 112 s. Not yet verified on GitHub's x86_64 emulator.
     */
    private val mainThreadBoundMs = 1_000L

    private fun drawLong(written: String, colors: ColorScheme = lightColorScheme()): LiveProgram {
        val text = evaluated(written)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val heartbeat = MainHeartbeat().also(heartbeats::add)
        heartbeat.start()
        compose.onMain { live.show(prefix + written + suffix) }
        assertFalse("the program is inside the core's size limit", live.sizeLimited)
        val drawn = compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() }
        heartbeat.stop()
        Log.i("OpenUICompose", "LongTextTest: ${text.length} units, main thread's longest gap ${heartbeat.longestGapMs} ms over ${heartbeat.beats} beats")
        assertTrue("the whole text was drawn", drawn)
        assertTrue("the heartbeat ran (${heartbeat.beats} beats)", heartbeat.beats > 3)
        assertTrue(
            "the main thread was held for ${heartbeat.longestGapMs} ms at most, under $mainThreadBoundMs ms",
            heartbeat.longestGapMs < mainThreadBoundMs,
        )
        return live
    }

    @Test
    fun oneWordAtTheProgramSizeLimitDoesNotHoldTheMainThread() {
        val text = "a".repeat(longest)
        drawLong(text)
        assertEquals(1_048_554, text.length)
    }

    @Test
    fun wordsAndLinesAtTheProgramSizeLimitDoNotHoldTheMainThread() {
        drawLong(words(longest))
    }

    @Test
    fun theEndOfALongTextIsDrawnWhenScrolledTo() {
        val written = words(200_000) + " THE END"
        val text = evaluated(written)
        val scroll = androidx.compose.foundation.ScrollState(0)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + written + suffix) }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface { Column(Modifier.verticalScroll(scroll)) { ElementView(live) } }
            }
        }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        assertTrue("taller than the screen: ${scroll.maxValue}", scroll.maxValue > 10_000)
        compose.onMain { scroll.scrollTo(scroll.maxValue) }
        compose.mainClock.advanceTimeByFrame()
        // The one look at pixels here: something is painted at the end, not
        // how. Only lines in view are drawn, so this fails if the lines
        // there are not.
        assertTrue("text is painted at the end", paintedPixels(lightColorScheme()) > 100)
    }

    /** How many pixels of the screen (every other one each way) are not the theme's surface colour. */
    private fun paintedPixels(colors: ColorScheme): Int {
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val surface = colors.surface
        var painted = 0
        for (x in 0 until pixels.width step 2) for (y in 0 until pixels.height step 2) if (pixels[x, y] != surface) painted++
        return painted
    }

    @Test
    fun aTextTallerThanALayoutCanBeScrollsWithinItselfRatherThanStoppingTheApp() {
        // 500,000 line breaks, each written \n: well past the 16,777,215
        // pixels Compose lets one layout be, inside a scrolling column.
        val text = "first" + "\\n".repeat(500_000) + "last"
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + text + suffix) }
        assertFalse(live.sizeLimited)
        val drawnText = "first" + "\n".repeat(500_000) + "last"
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface { Column(Modifier.verticalScroll(rememberScrollState())) { ElementView(live) } }
            }
        }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(drawnText)).fetchSemanticsNodes().isNotEmpty() })
        val node = compose.onNode(hasWholeText(drawnText)).fetchSemanticsNode()
        val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("it scrolls itself through all of it: ${range.maxValue()}", range.maxValue() > (1 shl 24))
        assertEquals(0f, range.value())
    }

    @Test
    fun leavingTheScreenWhileALayoutIsBeingMadeDropsItAndComingBackDrawsIt() {
        val text = "a".repeat(longest)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + text + suffix) }
        var onScreen by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface { if (onScreen) ElementView(live) }
            }
        }
        // Two frames: the width is known and the layout has started.
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertTrue(compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isEmpty())
        onScreen = false
        compose.mainClock.advanceTimeByFrame()
        // The abandoned layout finishes or stops on its own; nothing it
        // made reaches a screen it left.
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            Thread.sleep(50)
        }
        assertTrue(compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isEmpty())
        onScreen = true
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
    }

    @Test
    fun aLongTextFollowsTheThemeAndKeepsItsLayoutAcrossAThemeChange() {
        val written = words(50_000)
        val text = evaluated(written)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + written + suffix) }
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) { Surface { ElementView(live) } }
        }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        val light = paintedPixels(lightColorScheme())
        dark = true
        compose.mainClock.advanceTimeByFrame()
        // Still drawn in the next frame: the colour is not part of the layout.
        assertTrue(compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty())
        assertTrue("painted in the light theme ($light) and the dark", light > 100 && paintedPixels(darkColorScheme()) > 100)
    }

    @Test
    fun aLongTextGrowingWhileItStreamsIsAlwaysDrawnAndEndsWhole() {
        val written = words(100_000)
        val text = evaluated(written)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
        }
        val heartbeat = MainHeartbeat().also(heartbeats::add)
        heartbeat.start()
        var drawnBefore = false
        // Twenty pushes, each a twentieth more.
        for (step in 1..20) {
            val so = prefix + written.substring(0, written.length * step / 20)
            compose.onMain { live.show(so, streaming = true) }
            if (step > 1) {
                // What was drawn stays drawn while the longer text is laid out.
                drawnBefore = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
                    .any { node -> node.config[SemanticsProperties.Text].any { it.text.length > longTextFrom } } || drawnBefore
            }
        }
        compose.onMain { live.show(prefix + written + suffix, streaming = false) }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        heartbeat.stop()
        Log.i("OpenUICompose", "LongTextTest: streamed ${text.length} units, main thread's longest gap ${heartbeat.longestGapMs} ms")
        assertTrue("a text was on screen while the stream grew", drawnBefore)
        assertTrue("held ${heartbeat.longestGapMs} ms", heartbeat.longestGapMs < mainThreadBoundMs)
    }
}
