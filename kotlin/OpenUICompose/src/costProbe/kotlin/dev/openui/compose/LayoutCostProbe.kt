package dev.openui.compose

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A measure, not a check (#262's A/B; it fails only when the core cuts its
 * tree), outside the device suite: it is compiled into the device tests only
 * with `-Popenui.costProbe=true` (build.gradle.kts), so it runs only when
 * asked, on a quiet machine. The time one layout
 * pass, the measure and the placement of a freshly composed tree, takes,
 * timed inside the pass (not from the test's start), median of 21 passes
 * after one warm-up, logged under the tag LayoutCost. It checks nothing.
 */
@RunWith(AndroidJUnit4::class)
class LayoutCostProbe {
    @get:Rule
    val compose = createComposeRule()

    private fun program(depth: Int, level: (Int, String) -> String): String {
        var inner = "TextContent(\"deepest\")"
        for (i in 0 until depth) inner = level(i, inner)
        return "root = $inner"
    }

    private fun cost(name: String, source: String, drawing: ElementDrawing = ElementDrawing(), runs: Int = 21) {
        val live = LiveProgram(createLibrary(layoutComponents()))
        runBlocking { live.show(source) }
        check(!live.depthLimited && !live.sizeLimited) { "$name was cut" }
        val times = ArrayList<Long>()
        var run by mutableIntStateOf(0)
        var spent = 0L
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                CompositionLocalProvider(LocalElementDrawing provides drawing) {
                    Surface {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            key(run) {
                                Box(Modifier.layout { measurable, constraints ->
                                    val start = System.nanoTime()
                                    val placeable = measurable.measure(constraints)
                                    spent = System.nanoTime() - start
                                    layout(placeable.width, placeable.height) {
                                        val s = System.nanoTime()
                                        placeable.place(0, 0)
                                        spent += System.nanoTime() - s
                                    }
                                }) { ElementView(live) }
                            }
                        }
                    }
                }
            }
        }
        repeat(runs + 1) { i ->
            run = i
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (i > 0) times.add(spent)
        }
        times.sort()
        Log.i("LayoutCost", "$name: median ${times[times.size / 2] / 1000} us, min ${times.first() / 1000} us, max ${times.last() / 1000} us over ${times.size}")
        live.dispose()
    }

    private val card = { _: Int, inner: String -> "Card([$inner])" }
    private val mixed = { i: Int, inner: String ->
        if (i % 2 == 0) "Stack([Tag(\"t\"), Card([$inner], \"sunk\")], \"row\")"
        else "Card([CardHeader(\"h\"), $inner, Callout(\"info\", \"c\", \"d\")], \"card\", \"row\", \"s\", \"center\", \"between\", true)"
    }

    @Test fun cards10() = cost("cards 10", program(10, card))
    @Test fun cards40() = cost("cards 40", program(40, card))
    @Test fun cards127() = cost("cards 127", program(127, card))
    @Test fun mixed10() = cost("mixed 10", program(10, mixed))
    @Test fun mixed40() = cost("mixed 40", program(40, mixed))
    @Test fun mixedMax() {
        val live = LiveProgram(createLibrary(layoutComponents()))
        var depth = 1
        while (true) {
            runBlocking { live.show(program(depth + 1, mixed)) }
            if (live.depthLimited) break
            depth++
        }
        live.dispose()
        cost("mixed $depth (core max)", program(depth, mixed))
    }
    @Test fun wrapped127() = cost("cards 127 wrapped", program(127, card), ElementDrawing(wrapper = { _, content -> Box { content() } }))
    @Test fun wrapped40() = cost("cards 40 wrapped", program(40, card), ElementDrawing(wrapper = { _, content -> Box { content() } }))

}
