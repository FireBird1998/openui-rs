package dev.openui.compose

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** The props of upstream react-ui's layout and text components (conformance/real-libraries/react-ui.json). */
private val children = PropDefinition("children", PropType.array(PropType.any))
private val flex = listOf(
    PropDefinition("direction", PropType.words(listOf("row", "column")), optional = true),
    PropDefinition("gap", PropType.words(listOf("none", "xs", "s", "m", "l", "xl", "2xl")), optional = true),
    PropDefinition("align", PropType.words(listOf("start", "center", "end", "stretch", "baseline")), optional = true),
    PropDefinition("justify", PropType.words(listOf("start", "center", "end", "between", "around", "evenly")), optional = true),
    PropDefinition("wrap", PropType.boolean, optional = true),
)

/** The base layout and text components, declared as react-ui declares them and with no composables, so the base ones draw them; and Icon, which Tag names. */
fun layoutComponents(): List<DefinedComponent> = listOf(
    defineComponent("TextContent", "Text block.", listOf(
        PropDefinition("text", PropType.string),
        PropDefinition("size", PropType.words(listOf("small", "default", "large", "small-heavy", "large-heavy")), optional = true),
    )),
    defineComponent("Stack", "Flex container.", listOf(children) + flex),
    defineComponent("Card", "Styled container.", listOf(
        children,
        PropDefinition("variant", PropType.words(listOf("card", "sunk", "clear")), optional = true),
    ) + flex),
    defineComponent("CardHeader", "Header with optional title and subtitle", listOf(
        PropDefinition("title", PropType.string, optional = true),
        PropDefinition("subtitle", PropType.string, optional = true),
    )),
    defineComponent("Callout", "Callout banner.", listOf(
        PropDefinition("variant", PropType.words(listOf("info", "warning", "error", "success", "neutral"))),
        PropDefinition("title", PropType.string),
        PropDefinition("description", PropType.string),
        PropDefinition("visible", PropType.boolean, optional = true, binding = true),
    )),
    defineComponent("TextCallout", "Text callout with variant, title, and description", listOf(
        PropDefinition("variant", PropType.words(listOf("neutral", "info", "warning", "success", "danger")), optional = true),
        PropDefinition("title", PropType.string, optional = true),
        PropDefinition("description", PropType.string, optional = true),
    )),
    defineComponent("Tag", "Styled tag/badge with optional Icon and variant", listOf(
        PropDefinition("text", PropType.string),
        PropDefinition("icon", PropType.component("Icon"), optional = true),
        PropDefinition("size", PropType.words(listOf("sm", "md", "lg")), optional = true),
        PropDefinition("variant", PropType.words(listOf("neutral", "info", "success", "warning", "danger")), optional = true),
    )),
    // Tag's icon must name a component of the library; with no composable
    // and no base component, an Icon is drawn by the fallback.
    defineComponent("Icon", "An icon by name", listOf(PropDefinition("name", PropType.string))),
)

/** A node whose text is exactly [text], however long, compared whole. */
fun hasWholeText(text: String): SemanticsMatcher = SemanticsMatcher("has the whole text (${text.length} units)") { node ->
    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
}

/**
 * Where [this] node is laid out, in the root's coordinates, NOT clipped by
 * any ancestor: a drawn-size assertion reads this, since the bounds
 * semantics reports (`boundsInRoot`) are cut by every clipping ancestor (a
 * Surface's shape, a scroll) and are empty for anything off the screen.
 */
fun SemanticsNode.unclippedBoundsInRoot(): Rect {
    val coordinates = layoutInfo.coordinates
    return coordinates.findRootCoordinates().localBoundingBoxOf(coordinates, clipBounds = false)
}

/** How many of the root's pixels in [area] are dark (ink on a light surface), from a screenshot. */
fun ComposeContentTestRule.inkIn(area: Rect): Int {
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    var dark = 0
    for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
        for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(bitmap.width)) {
            val c = bitmap.getPixel(x, y)
            val luminance = 0.299 * ((c shr 16) and 255) + 0.587 * ((c shr 8) and 255) + 0.114 * (c and 255)
            if (luminance < 0.45 * 255) dark++
        }
    }
    return dark
}

/** Makes a call on the main dispatcher, as an app makes it (ADR 0020), and waits for it on the test's thread. */
fun ComposeContentTestRule.onMain(call: suspend () -> Unit) {
    runBlocking { CoroutineScope(AndroidUiDispatcher.Main).launch { call() }.join() }
    waitForIdle()
    mainClock.advanceTimeByFrame()
}

/**
 * Draws frames until [drawn] holds, at most [frames] times, sleeping a
 * little between them while work off the main thread finishes. The count
 * only bounds the wait; nothing is concluded from how long it took.
 */
fun ComposeContentTestRule.framesUntil(frames: Int = 2400, drawn: () -> Boolean): Boolean {
    repeat(frames) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
        if (drawn()) return true
        Thread.sleep(50)
    }
    return false
}

/**
 * A heartbeat on the main looper: it runs every [intervalMs] while the main
 * thread is free, and keeps the longest gap between two beats, which is the
 * longest the main thread was held by anything in that time plus the
 * interval. It is not a measure of how long the test took. The interval is
 * longer than the 15 ms within which Espresso counts a queued message as
 * work due soon, so the test rule still finds the main looper idle.
 */
class MainHeartbeat(private val intervalMs: Long = 50) {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var last = 0L

    @Volatile var longestGapMs: Long = 0
        private set

    @Volatile var beats: Int = 0
        private set

    private val beat = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (last != 0L) longestGapMs = maxOf(longestGapMs, now - last)
            last = now
            beats++
            if (running) handler.postDelayed(this, intervalMs)
        }
    }

    fun start() {
        running = true
        handler.post(beat)
    }

    /** Stops it, once the beat already queued has run, so the last gap is counted. Does nothing when stopped. */
    fun stop() {
        if (!running) return
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            running = false
            beat.run()
            handler.removeCallbacks(beat)
            done.countDown()
        }
        done.await()
    }
}
