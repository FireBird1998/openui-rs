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
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
        LongTextProbe.beforeLayout = null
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
        // pixels Compose lets one layout be, inside a scrolling column, in a
        // theme whose lines are 64 px tall on any screen (24 sp on the
        // 2.625-density phone; on a 160-density screen 24 sp lines made the
        // text shorter than a layout can be).
        val text = "first" + "\\n".repeat(500_000) + "last"
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + text + suffix) }
        assertFalse(live.sizeLimited)
        val drawnText = "first" + "\n".repeat(500_000) + "last"
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = androidx.compose.material3.Typography()
            val perSp = androidx.compose.ui.platform.LocalDensity.current.let { it.density * it.fontScale }
            MaterialTheme(colorScheme = lightColorScheme(), typography = base.copy(bodyLarge = base.bodyLarge.copy(lineHeight = (64f / perSp).sp))) {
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
        // About 50,000 units, the size this test had before round 1 cut it to 24,000.
        val first = "word ".repeat(5_000)
        val grown = first + "more ".repeat(5_000)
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

    /**
     * After every push of a stream, before the longer text is laid out, a
     * long text is on screen and it is the last one laid out or a newer one:
     * what was drawn stays drawn while the next layout is made.
     */
    @Test
    fun aLongTextGrowingWhileItStreamsStaysDrawnAfterEveryPushAndEndsWhole() {
        val written = words(100_000)
        val text = evaluated(written)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
        }
        val heartbeat = MainHeartbeat().also(heartbeats::add)
        heartbeat.start()
        fun drawnLength(): Int = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
            .flatMap { node -> node.config[SemanticsProperties.Text] }.maxOfOrNull { it.text.length } ?: 0
        // Twenty pushes, each a twentieth more; the first is drawn before the next comes.
        var drawn = 0
        for (step in 1..20) {
            val so = prefix + written.substring(0, written.length * step / 20)
            compose.onMain { live.show(so, streaming = true) }
            if (step == 1) {
                assertTrue(compose.framesUntil { drawnLength() > longTextFrom })
            } else {
                val now = drawnLength()
                assertTrue("after push $step a long text is drawn ($now units), not less than before ($drawn)", now > longTextFrom && now >= drawn)
            }
            drawn = drawnLength()
        }
        compose.onMain { live.show(prefix + written + suffix, streaming = false) }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        heartbeat.stop()
        Log.i("OpenUICompose", "LongTextTest: streamed ${text.length} units, main thread's longest gap ${heartbeat.longestGapMs} ms")
        assertLaidOutOffTheMainThread()
        assertTrue("held ${heartbeat.longestGapMs} ms", heartbeat.longestGapMs < mainThreadBackstopMs)
    }

    /**
     * A text that grows past [longTextFrom] while it streams moves from a
     * Material `Text` to a long text's layout, made on a worker: until that
     * layout is ready, the short text it was stays drawn. The worker is held
     * back so the frames in between are seen.
     */
    @Test
    fun aTextGrowingPastTheLongTextLengthStaysDrawnUntilItsLongLayoutIsReady() {
        val short = "word ".repeat(longTextFrom / 5)
        val long = short + "more ".repeat(400)
        assertTrue(short.length <= longTextFrom && long.length > longTextFrom)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) { Surface { ElementView(live) } }
        }
        compose.onMain { live.show(prefix + short + suffix) }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(short)).fetchSemanticsNodes().isNotEmpty() })
        val release = java.util.concurrent.CountDownLatch(1)
        LongTextProbe.beforeLayout = { release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            compose.onMain { live.show(prefix + long + suffix) }
            repeat(5) {
                compose.mainClock.advanceTimeByFrame()
                val nodes = compose.onAllNodes(hasWholeText(short)).fetchSemanticsNodes()
                assertTrue("frame $it while the long layout is held: the short text is still drawn", nodes.isNotEmpty())
                val bounds = nodes.first().unclippedBoundsInRoot()
                assertTrue("at a size: $bounds", bounds.width > 0f && bounds.height > 0f)
                // Its ink, where it is laid out (unclipped), not only its node.
                val ink = compose.inkIn(bounds)
                assertTrue("frame $it while the long layout is held: the short text draws its ink at $bounds: $ink", ink > 0)
            }
        } finally {
            release.countDown()
            LongTextProbe.beforeLayout = null
        }
        assertTrue(compose.framesUntil { compose.onAllNodes(hasWholeText(long)).fetchSemanticsNodes().isNotEmpty() })
        assertTrue("and then not the short one", compose.onAllNodes(hasWholeText(short)).fetchSemanticsNodes().isEmpty())
        // And the long layout draws its ink where it is laid out.
        val longBounds = { compose.onNode(hasWholeText(long)).fetchSemanticsNode().unclippedBoundsInRoot() }
        compose.framesUntil(frames = 200) { compose.inkIn(longBounds()) > 0 }
        assertTrue("the long layout draws its ink at ${longBounds()}", compose.inkIn(longBounds()) > 0)
    }

    /** How the no-width tests move the drawing to bring the text into the capture. */
    private enum class Host {
        /** By placement in the parent's canvas (the content placed at the shift). */
        Placement,
        /** By `Modifier.offset { shift }`, a layer whose recording bounds are the content's own. */
        OffsetLayer,
    }

    private var noWidthScene by mutableStateOf<(@androidx.compose.runtime.Composable () -> Unit)?>(null)
    private var noWidthHost by mutableStateOf(Host.Placement)
    private var noWidthShift by mutableStateOf(IntOffset.Zero)
    private var noWidthStarted = false

    /** Shows [content] in a scrolling column, moved by [host]; frames advance only when the test says. */
    private fun showMoved(host: Host, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        noWidthShift = IntOffset.Zero
        noWidthHost = host
        noWidthScene = content
        if (!noWidthStarted) {
            noWidthStarted = true
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Surface {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            val moved = when (noWidthHost) {
                                Host.OffsetLayer -> Modifier.offset { noWidthShift }
                                Host.Placement -> Modifier.layout { measurable, constraints ->
                                    val placeable = measurable.measure(constraints)
                                    layout(placeable.width, placeable.height) {
                                        // Draw in the parent's recording canvas. At 320 px wide,
                                        // an offset layer's recording bounds end at the text's start.
                                        placeable.placeRelative(noWidthShift.x, noWidthShift.y)
                                    }
                                }
                            }
                            val scene = noWidthScene
                            if (scene != null) androidx.compose.runtime.key(scene, noWidthHost) { Box(moved) { scene() } }
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    /** Dark pixels inside [area] of a capture of the root. */
    private fun inkThere(area: androidx.compose.ui.geometry.Rect): Int {
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        var ink = 0
        for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(pixels.width)) {
            for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(pixels.height)) {
                if (pixels[x, y].luminance() < 0.5f) ink++
            }
        }
        return ink
    }

    /** What the no-width scene laid out and drew: its text, where it was, where it was moved to, and the ink there. */
    private class NoWidth(val text: String, val bounds: androidx.compose.ui.geometry.Rect, val moved: androidx.compose.ui.geometry.Rect, val ink: Int)

    /**
     * A long text twenty Cards deep, moved by [host] so its top left is in
     * the capture: checked laid out at its minimum width, and its ink read
     * after waiting frames for it (a long text draws the lines in view,
     * which it learns once placed).
     */
    private fun noWidth(host: Host): NoWidth {
        val written = words(6_000)
        val text = evaluated(written)
        var inner = "TextContent(\"$written\")"
        repeat(20) { inner = "Card([$inner])" }
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show("root = $inner") }
        assertFalse(live.depthLimited || live.sizeLimited)
        layouts.clear()
        showMoved(host) { ElementView(live) }
        assertTrue("drawn whole", compose.framesUntil { compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() })
        compose.mainClock.advanceTimeByFrame()
        val pieces = layouts.last().second
        val widest = pieces.maxOf { it.minWidth }
        assertTrue("its minimum width is its widest word: $widest", widest > 0f)
        assertTrue("laid out at least that wide", pieces.all { it.layout.width >= widest })
        // Where it is laid out, unclipped: twenty Cards' padding puts it at or
        // past the right edge of a small screen (320 px at density 1), where
        // its clipped bounds are empty even when its layout is ready.
        val bounds = compose.onNode(hasWholeText(text)).fetchSemanticsNode().unclippedBoundsInRoot()
        assertTrue("laid out at its minimum width or more: $bounds", bounds.width >= widest && bounds.height > 0f)
        // Move the measured drawing so the text's top left is in the capture.
        noWidthShift = IntOffset(-bounds.left.toInt(), -bounds.top.toInt())
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val moved = compose.onNode(hasWholeText(text)).fetchSemanticsNode().unclippedBoundsInRoot()
        assertEquals("moved, not laid out again", bounds.width, moved.width, 0.5f)
        compose.framesUntil(frames = 200) { inkThere(moved) > 50 }
        val ink = inkThere(moved)
        val shot = compose.onRoot().captureToImage().toPixelMap()
        Log.i("OpenUICompose", "LongTextTest no width, $host: bounds $bounds, moved $moved, shot ${shot.width}x${shot.height}, ink $ink")
        return NoWidth(text, bounds, moved, ink)
    }

    /**
     * A long text given no width (twenty Cards deep, where their padding has
     * used up the screen's) is laid out at its minimum width, its widest
     * word, and drawn there, spilling out of the Card around it, rather than
     * never laid out: before #262's last round a long text laid out only at
     * a width above 0. The drawing is moved into the capture by placement.
     */
    @Test
    fun aLongTextGivenNoWidthIsLaidOutAtItsMinimumWidthAndDrawn() {
        val seen = noWidth(Host.Placement)
        assertTrue("text is painted where it is: ${seen.ink} pixels", seen.ink > 50)
    }

    /**
     * The same moved by the old host, `Modifier.offset { shift }`, beside a
     * plain Compose `Text` of the same text at the same width and place under
     * the same offset, captured the same way. At 320x640 the text starts
     * where the offset layer's bounds end; both must draw their ink there,
     * so a library fault (the plain text drawn, ours not), a blank in both,
     * or a platform change shows here. Both counts are logged.
     */
    @Test
    fun underAnOffsetLayerALongTextIsDrawnExactlyWhenAPlainTextIs() {
        val ours = noWidth(Host.OffsetLayer)
        val b = ours.bounds
        showMoved(Host.OffsetLayer) {
            // As wide as the window, as the twenty Cards are, with the text at
            // the long text's place and width, outside the layer's bounds.
            androidx.compose.ui.layout.Layout(content = { androidx.compose.material3.Text(ours.text, style = MaterialTheme.typography.bodyLarge) }) { measurables, constraints ->
                val text = measurables.single().measure(androidx.compose.ui.unit.Constraints.fixedWidth(kotlin.math.round(b.width).toInt()))
                layout(constraints.maxWidth, b.top.toInt() + text.height) { text.place(b.left.toInt(), b.top.toInt()) }
            }
        }
        val bounds = compose.onNode(hasWholeText(ours.text)).fetchSemanticsNode().unclippedBoundsInRoot()
        noWidthShift = IntOffset(-bounds.left.toInt(), -bounds.top.toInt())
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val moved = compose.onNode(hasWholeText(ours.text)).fetchSemanticsNode().unclippedBoundsInRoot()
        compose.framesUntil(frames = 200) { inkThere(moved) > 50 }
        val plain = inkThere(moved)
        Log.i("OpenUICompose", "LongTextTest offset comparison: long text at ${ours.bounds} ink ${ours.ink}; plain Text at $bounds ink $plain")
        assertEquals("the plain Text is where the long text was", ours.bounds.left, bounds.left, 0.5f)
        assertEquals("the plain Text is as wide as the long text", ours.bounds.width, bounds.width, 0.5f)
        // Both draw, not merely the same: equal blanks would hide a fault in either.
        assertTrue("under the offset layer the plain Text draws its ink: $plain", plain > 50)
        assertTrue("under the offset layer the long text draws its ink (plain Text $plain): ${ours.ink}", ours.ink > 50)
    }

    /**
     * The theme's text sizes in em and sp, which only an sp size converts to
     * pixels through the density (an em size threw "Only Sp can convert to
     * Px" from a long text before #262's last round): a long text's size,
     * letter spacing and line height are what a Material `Text` in the same
     * style draws, read from Compose's own text measurer.
     */
    @Test
    fun aLongTextInAThemeSizedInEmIsDrawnAtTheSizeAMaterialTextIs() {
        val styles = listOf(
            TextStyle(fontSize = 1.5.em),
            TextStyle(fontSize = 1.5.em, lineHeight = 2.em, letterSpacing = 0.05.em),
            TextStyle(fontSize = 1.5.em, lineHeight = 30.sp, letterSpacing = 1.sp),
            TextStyle(fontSize = 20.sp, lineHeight = 1.5.em, letterSpacing = 0.1.em),
        )
        val text = "word ".repeat(999) + "four"
        assertEquals(4_999, text.length)
        val live = LiveProgram(createLibrary(layoutComponents())).also(shown::add)
        runBlocking { live.show(prefix + text + suffix) }
        var measurer: androidx.compose.ui.text.TextMeasurer? = null
        var current by mutableStateOf(styles.first())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(), typography = Typography(bodyLarge = current)) {
                measurer = rememberTextMeasurer()
                Surface { ElementView(live) }
            }
        }
        styles.forEach { style ->
            layouts.clear()
            current = style
            assertTrue(
                "$style: laid out and drawn whole",
                compose.framesUntil { layouts.isNotEmpty() && compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().isNotEmpty() },
            )
            val layout = layouts.last().second.first().layout
            // Width of a run on one line: the font size and the letter spacing.
            val run = "MMMMMMMMMMMMMMMMMMMM"
            // Compared unrounded: Material's own line, from its layout, not
            // its size, which Compose rounds up and, with letter spacing set,
            // pads by half a pixel before rounding (so it lay 1 to 2 px above).
            val materialLine = measurer!!.measure(run, style, softWrap = false)
            val material = materialLine.getLineRight(0) - materialLine.getLineLeft(0)
            val ours = android.text.Layout.getDesiredWidth(run, layout.paint)
            assertEquals("$style: one line's width as Material's", material, ours, 0.01f)
            // Line height, where the style sets one: three lines as Material spaces them.
            if (style.lineHeight != TextUnit.Unspecified) {
                val lines = measurer!!.measure("a\na\na", style)
                val materialLine = lines.getLineTop(2) - lines.getLineTop(1)
                val ourLine = (layout.getLineTop(2) - layout.getLineTop(1)).toFloat()
                assertEquals("$style: line height as Material's", materialLine, ourLine, 1.5f)
            }
        }
    }

    /**
     * Unicode's rule P2 skips what is inside an isolate when it looks for a
     * paragraph's first strong character, and so does Android's first-strong
     * heuristic: every piece of a paragraph cut into pieces is laid out in
     * the direction that heuristic gives the whole paragraph, with an
     * isolate (LRI, RLI, FSI to its PDI, nested, or with no PDI) first.
     */
    @Test
    fun aParagraphStartingWithAnIsolateTakesItsDirectionFromWhatFollowsTheIsolate() {
        val shalom = "\u05E9\u05DC\u05D5\u05DD "
        val lri = "\u2066"
        val rli = "\u2067"
        val fsi = "\u2068"
        val pdi = "\u2069"
        val inputs = listOf(
            "RLI Hebrew PDI then Latin" to rli + shalom + pdi + " " + "hello ".repeat(1000),
            "LRI Latin PDI then Hebrew" to lri + "hello" + pdi + " " + shalom.repeat(1000),
            "FSI Hebrew PDI then Latin" to fsi + shalom + pdi + " " + "hello ".repeat(1000),
            "FSI Latin PDI then Hebrew" to fsi + "hello" + pdi + " " + shalom.repeat(1000),
            "nested isolates then Hebrew" to lri + rli + shalom + pdi + "hello" + pdi + " " + shalom.repeat(1000),
            "an isolate with no PDI" to rli + shalom + "hello ".repeat(1000),
            "a PDI with no isolate, then Hebrew" to pdi + shalom.repeat(1000) + "hello",
        )
        val laid = piecesOf(inputs.map { it.second })
        inputs.zip(laid).forEach { (input, pieces) ->
            val (name, text) = input
            assertTrue("$name is cut into pieces", pieces.size > 1)
            val expected = if (android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(text, 0, text.length)) {
                android.text.Layout.DIR_RIGHT_TO_LEFT
            } else {
                android.text.Layout.DIR_LEFT_TO_RIGHT
            }
            pieces.forEachIndexed { i, piece ->
                assertEquals("$name: piece $i in the direction Android gives the paragraph", expected, piece.layout.getParagraphDirection(0))
            }
            assertDrawnWhole(text, pieces)
        }
    }
    /**
     * A long text narrowed from 300 px to 100 px while its worker is held
     * back: until the worker publishes the 100 px layout, the 300 px one is
     * the one drawn, and it draws only inside the text's new 100 px box, not
     * across the 200 px it no longer has (where its old lines would lie over
     * whatever its parent placed there). Read from unclipped bounds and ink;
     * once the worker is released, the new layout draws inside the box.
     */
    @Test
    fun aLongTextNarrowedWhileItsWorkerIsHeldDrawsNothingOutsideItsNewBox() {
        val text = "ab ".repeat(2_000)
        assertTrue(text.length > longTextFrom)
        var widthPx by mutableStateOf(300)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                // The whole window wide: a Surface clips to its own size, so
                // one as narrow as the text would hide what spills past it.
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        val width = with(androidx.compose.ui.platform.LocalDensity.current) { widthPx.toDp() }
                        Box(Modifier.width(width)) { OpenUIText(text, MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
        }
        assertTrue("drawn at 300 px", compose.framesUntil {
            compose.onAllNodes(hasWholeText(text)).fetchSemanticsNodes().singleOrNull()?.layoutInfo?.width == 300 &&
                layouts.lastOrNull()?.second?.first()?.layout?.width == 300
        })
        val wide = compose.onNode(hasWholeText(text)).fetchSemanticsNode().unclippedBoundsInRoot()
        compose.framesUntil(frames = 200) { inkThere(androidx.compose.ui.geometry.Rect(wide.left + 101f, wide.top, wide.left + 300f, wide.top + 300f)) > 0 }
        val inkWide = inkThere(androidx.compose.ui.geometry.Rect(wide.left + 101f, wide.top, wide.left + 300f, wide.top + 300f))
        assertTrue("at 300 px its lines reach past 100 px: $inkWide", inkWide > 0)
        val release = java.util.concurrent.CountDownLatch(1)
        LongTextProbe.beforeLayout = { release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        val held = ArrayList<String>()
        try {
            widthPx = 100
            repeat(5) { frame ->
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val node = compose.onNode(hasWholeText(text)).fetchSemanticsNode()
                val rect = node.unclippedBoundsInRoot()
                assertEquals("frame $frame: the box is 100 px", 100, node.layoutInfo.width)
                assertEquals("frame $frame: the 300 px layout is still the one drawn", 300, layouts.last().second.first().layout.width)
                val outside = inkThere(androidx.compose.ui.geometry.Rect(rect.left + 101f, rect.top, rect.left + 300f, rect.top + 300f))
                val inside = inkThere(androidx.compose.ui.geometry.Rect(rect.left, rect.top, rect.left + 100f, rect.top + 300f))
                held += "$frame:in=$inside,out=$outside"
                assertEquals("frame $frame, worker held: no ink outside the 100 px box ($held)", 0, outside)
                assertTrue("frame $frame, worker held: ink inside the box ($held)", inside > 0)
            }
        } finally {
            release.countDown()
            LongTextProbe.beforeLayout = null
        }
        Log.i("OpenUICompose", "LongTextTest narrowed while held: $held")
        assertTrue("laid out at 100 px", compose.framesUntil { layouts.last().second.first().layout.width == 100 })
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val narrow = compose.onNode(hasWholeText(text)).fetchSemanticsNode().unclippedBoundsInRoot()
        assertTrue("the new layout draws inside the box", inkThere(androidx.compose.ui.geometry.Rect(narrow.left, narrow.top, narrow.left + 100f, narrow.top + 300f)) > 0)
        assertEquals("and nothing outside it", 0, inkThere(androidx.compose.ui.geometry.Rect(narrow.left + 101f, narrow.top, narrow.left + 300f, narrow.top + 300f)))
    }
}
