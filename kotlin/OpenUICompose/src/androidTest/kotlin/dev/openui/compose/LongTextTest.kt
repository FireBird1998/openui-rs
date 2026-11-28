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
import android.os.Looper
import org.junit.After
import org.junit.Before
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

    /** Every layout of a long text made during the test: the thread it was made on and its pieces. */
    private val layouts = java.util.concurrent.CopyOnWriteArrayList<Pair<Thread, List<Piece>>>()

    @Before
    fun watchLayouts() {
        LongTextProbe.laidOut = { thread, pieces -> layouts.add(thread to pieces) }
    }

    @After
    fun dispose() {
        // A failed test must not leave its heartbeat running into the next.
        heartbeats.forEach(MainHeartbeat::stop)
        shown.forEach(LiveProgram::dispose)
        LongTextProbe.laidOut = null
        LongTextProbe.fault = null
    }

    /** That a long text was laid out, and never on the main thread. */
    private fun assertLaidOutOffTheMainThread() {
        assertTrue("a long text was laid out", layouts.isNotEmpty())
        val main = Looper.getMainLooper().thread
        assertTrue("laid out on ${layouts.map { it.first.name }.toSet()}, never on main", layouts.none { it.first === main })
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
     * A loose backstop on the heartbeat's longest gap (the 50 ms between beats
     * included), until a figure from GitHub's x86_64 emulator exists to set a
     * tighter one from; what these tests rest on is that every layout ran off
     * the main thread ([assertLaidOutOffTheMainThread]). Before #262 the same
     * text held the main thread for 112 s; after it, real cases measured at
     * most 67 ms on the arm64 API 36 emulator under the test rule.
     */
    private val mainThreadBackstopMs = 1_000L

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
        assertLaidOutOffTheMainThread()
        assertTrue(
            "the main thread was held for ${heartbeat.longestGapMs} ms at most, under $mainThreadBackstopMs ms",
            heartbeat.longestGapMs < mainThreadBackstopMs,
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

    /** How many pixels of the screen are exactly [ink]. */
    private fun pixelsOf(ink: androidx.compose.ui.graphics.Color): Int {
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        var count = 0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) if (pixels[x, y] == ink) count++
        return count
    }

    /**
     * The colour IS what is tested here, so this test reads pixels: after a
     * text grows while streaming (its first pieces are kept from the earlier
     * layout) and the theme turns dark, every piece is drawn in the dark
     * theme's ink and none in the light theme's.
     */
    @Test
    fun aLongTextThatGrewIsDrawnWhollyInTheNewThemesInkAfterAThemeChange() {
        val first = "word ".repeat(2400)
        val grown = first + "more ".repeat(2400)
        val light = lightColorScheme()
        val darkScheme = darkColorScheme()
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) darkScheme else light) { Surface { ElementView(live) } }
        }
        compose.onMain { live.show(prefix + first, streaming = true) }
        // While streaming, the core may hold back the end of the string so far.
        assertTrue(compose.framesUntil { layouts.isNotEmpty() })
        compose.onMain { live.show(prefix + grown + suffix, streaming = false) }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(grown)).fetchSemanticsNodes().isNotEmpty() })
        assertTrue("the grown layout kept a piece of the first", layouts.last().second.first().layout === layouts.first().second.first().layout)
        assertTrue("drawn in the light ink", pixelsOf(light.onSurface) > 100)
        dark = true
        compose.mainClock.advanceTimeByFrame()
        // Still drawn in the next frame: the colour is not part of the layout.
        assertTrue(compose.onAllNodes(hasWholeText(grown)).fetchSemanticsNodes().isNotEmpty())
        assertEquals("pixels left in the light ink", 0, pixelsOf(light.onSurface))
        assertTrue("drawn in the dark ink", pixelsOf(darkScheme.onSurface) > 100)
    }

    /**
     * The text actually laid out, piece by piece, put back together: each
     * piece's laid-out text without its direction mark, then the line break
     * left out after it. Checks that every cut falls on a character boundary
     * (`\r\n` is one character, as is a letter and its combining marks, or
     * an emoji joined by ZWJ).
     */
    private fun assertDrawnWhole(source: String, pieces: List<Piece>) {
        val drawn = StringBuilder()
        val boundaries = java.text.BreakIterator.getCharacterInstance().apply { setText(source) }
        pieces.forEach { piece ->
            assertTrue("a direction mark or none: ${piece.mark.map { it.code }}", piece.mark in setOf("", "\u200E", "\u200F"))
            assertFalse(piece.failed)
            val laid = piece.layout.text.toString()
            assertTrue(laid.startsWith(piece.mark))
            assertTrue("a piece starts on a character boundary (${drawn.length})", boundaries.isBoundary(drawn.length))
            drawn.append(laid.substring(piece.mark.length))
            assertTrue("a piece ends on a character boundary (${drawn.length})", boundaries.isBoundary(drawn.length))
            drawn.append(piece.removedBreak)
        }
        assertEquals("the pieces laid out are the source, exactly", source, drawn.toString())
    }

    /** Shows each of [texts] in turn in one drawing, and returns the pieces laid out for each. */
    private fun piecesOf(texts: List<String>): List<List<Piece>> {
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
        }
        return texts.map { text ->
            val written = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
            compose.onMain { live.show(prefix + written + suffix) }
            assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
            // The layout TalkBack's text came from is the last one made.
            layouts.last().second
        }
    }

    @Test
    fun theTextLaidOutPieceByPieceIsTheSourceExactlyWithEveryCutOnACharacterBoundary() {
        val family = "\uD83D\uDC69\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val inputs = listOf(
            "words" to evaluated(words(20_000)),
            "one word" to "a".repeat(10_000),
            "lines" to "line\n".repeat(3_000),
            // \r at the last unit of the first piece's reach, \n just past it.
            "CR LF at a cut" to "a".repeat(pieceUnits - 1) + "\r\n" + "b".repeat(5_000),
            // A space then a combining mark where a cut after the space would fall.
            "a space and its combining mark at a cut" to "x".repeat(pieceUnits - 2) + " \u0301" + "y".repeat(5_000),
            "emoji joined by ZWJ" to family.repeat(2_000),
            "right to left" to "\u05E9\u05DC\u05D5\u05DD ".repeat(2_000),
        )
        val laid = piecesOf(inputs.map { it.second })
        inputs.zip(laid).forEach { (input, pieces) ->
            assertTrue("${input.first} is cut into pieces", pieces.size > 1)
            assertDrawnWhole(input.second, pieces)
        }
    }

    @Test
    fun aParagraphCutIntoPiecesTakesItsDirectionFromItsFirstStrongCharacterInEveryPiece() {
        val shalom = "\u05E9\u05DC\u05D5\u05DD "
        val rightToLeft = shalom.repeat(409) + "hello " + shalom.repeat(500)
        val leftToRight = "hello ".repeat(341) + shalom + "hello ".repeat(500)
        val (rtlPieces, ltrPieces) = piecesOf(listOf(rightToLeft, leftToRight))
        assertTrue(rtlPieces.size > 1 && ltrPieces.size > 1)
        // A piece starting with the Latin word would take left to right by itself.
        assertTrue(rtlPieces.drop(1).any { it.text.startsWith("hello") })
        rtlPieces.forEach { assertEquals("every piece right to left", android.text.Layout.DIR_RIGHT_TO_LEFT, it.layout.getParagraphDirection(0)) }
        assertTrue(ltrPieces.drop(1).any { it.text.startsWith(shalom.trim()) })
        ltrPieces.forEach { assertEquals("every piece left to right", android.text.Layout.DIR_LEFT_TO_RIGHT, it.layout.getParagraphDirection(0)) }
        assertDrawnWhole(rightToLeft, rtlPieces)
        assertDrawnWhole(leftToRight, ltrPieces)
    }

    @Test
    fun aPieceAndroidCannotLayOutIsShownAsALineSayingSoAndTheRestIsDrawn() {
        val text = "before ".repeat(600) + "\n" + "FAULT ".repeat(300) + "\n" + "after ".repeat(600)
        LongTextProbe.fault = { it.contains("FAULT") }
        val pieces = piecesOf(listOf(text)).single()
        val failed = pieces.filter { it.failed }
        assertEquals("one piece failed", 1, failed.size)
        assertTrue(failed.single().text.contains("FAULT"))
        val shown = failed.single().layout.text.toString()
        assertEquals("[${failed.single().text.length} characters here could not be laid out: IllegalStateException]", shown)
        // The others are laid out as they are, and TalkBack still has the whole text.
        assertTrue(pieces.filter { !it.failed }.all { it.layout.text.toString().removePrefix(it.mark) == it.text })
        assertTrue(compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty())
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
        assertLaidOutOffTheMainThread()
        assertTrue("held ${heartbeat.longestGapMs} ms", heartbeat.longestGapMs < mainThreadBackstopMs)
    }
}
