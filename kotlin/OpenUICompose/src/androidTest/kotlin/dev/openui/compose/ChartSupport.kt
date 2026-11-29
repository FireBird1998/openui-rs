package dev.openui.compose

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlin.math.abs

/** The chart components as react-ui declares them, with Series and Slice, and no composables: the base ones draw them. */
fun chartComponents(): List<DefinedComponent> {
    val numbers = PropType.array(PropType.number)
    val labels = PropDefinition("labels", PropType.array(PropType.string))
    val variant = PropDefinition("variant", PropType.string, optional = true)
    val cartesian = listOf(labels, PropDefinition("series", PropType.array(PropType.component("Series"))), variant,
        PropDefinition("xLabel", PropType.string, optional = true),
        PropDefinition("yLabel", PropType.string, optional = true),
        PropDefinition("height", PropType.number, optional = true))
    return listOf(
        defineComponent("PieChart", "", listOf(labels, PropDefinition("values", numbers), variant,
            PropDefinition("appearance", PropType.string, optional = true))),
        defineComponent("Slice", "", listOf(PropDefinition("category", PropType.string), PropDefinition("value", PropType.number))),
        defineComponent("BarChart", "", cartesian),
        defineComponent("LineChart", "", cartesian),
        defineComponent("Series", "", listOf(PropDefinition("category", PropType.string), PropDefinition("values", numbers))),
    )
}

/** The chart colour the lifecycle tests look for in the plot. */
val chartPrimary = Color(0xff1749ae)

/** A chart program kept in a view model across configuration changes, disposed when cleared. */
class ChartViewModel : ViewModel() {
    val live = LiveProgram(createLibrary(chartComponents()))

    var cleared = false
        private set

    override fun onCleared() {
        cleared = true
        live.dispose()
    }
}

/** An activity drawing its view model's chart program in a light theme with [chartPrimary]. */
class ChartActivity : ComponentActivity() {
    lateinit var model: ChartViewModel
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[ChartViewModel::class.java]
        setContentView(ComposeView(this).apply {
            setContent {
                MaterialTheme(colorScheme = lightColorScheme(primary = chartPrimary)) {
                    Surface { ElementView(model.live) }
                }
            }
        })
    }
}

/** How many of the root's pixels in [area] are [color], within a small tolerance for each channel. */
fun ComposeTestRule.pixelsOf(color: Color, area: Rect): Int {
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    val want = color.toArgb()
    var count = 0
    for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
        for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(bitmap.width)) {
            val c = bitmap.getPixel(x, y)
            if (abs(((c shr 16) and 255) - ((want shr 16) and 255)) <= 8 &&
                abs(((c shr 8) and 255) - ((want shr 8) and 255)) <= 8 &&
                abs((c and 255) - (want and 255)) <= 8) count++
        }
    }
    return count
}

/** The mean x of the [color] pixels in [area], or null when there are none. */
fun ComposeTestRule.centreOf(color: Color, area: Rect): Float? {
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    val want = color.toArgb()
    var sum = 0.0
    var count = 0
    for (y in area.top.toInt().coerceAtLeast(0) until area.bottom.toInt().coerceAtMost(bitmap.height)) {
        for (x in area.left.toInt().coerceAtLeast(0) until area.right.toInt().coerceAtMost(bitmap.width)) {
            val c = bitmap.getPixel(x, y)
            if (abs(((c shr 16) and 255) - ((want shr 16) and 255)) <= 8 &&
                abs(((c shr 8) and 255) - ((want shr 8) and 255)) <= 8 &&
                abs((c and 255) - (want and 255)) <= 8) {
                sum += x
                count++
            }
        }
    }
    return if (count == 0) null else (sum / count).toFloat()
}

/** The text layout a text node drew. */
fun SemanticsNode.textLayout(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    check(config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)) { "no text layout" }
    return layouts.single()
}
