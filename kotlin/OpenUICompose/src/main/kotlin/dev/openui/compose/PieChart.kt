package dev.openui.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.doubleOrNull

// [position] is where the slice was given, so an unnamed one keeps its name when sorted.
private class Slice(val label: String, val value: Double, val position: Int) {
    val shown: String get() = label.ifEmpty { "Category ${position + 1}" }
}
private class Sector(val colorIndex: Int, val start: Float, val sweep: Float)

internal fun preparePie(element: Element, hidden: Set<String>): PreparedChart {
    val labels = element.items("labels")
    val values = element.items("values")
    val slices = if (labels.isNotEmpty() && values.isNotEmpty()) {
        labels.mapIndexed { i, label ->
            val primitive = (values.getOrNull(i) as? PropValue.Scalar)?.json
            Slice(chartString(label), primitive?.takeUnless { it.isString }?.doubleOrNull ?: 0.0, i)
        }
    } else {
        (if (element.prop("slices") != null) element.items("slices") else labels).withIndex().mapNotNull { (i, it) ->
            val slice = (it as? PropValue.ElementValue)?.element ?: return@mapNotNull null
            Slice(slice.prop("category").scalarText().orEmpty(),
                numberCell(slice.prop("value")), i)
        }
    }.sortedByDescending { it.value }
    val donut = element.prop("variant").scalarText() == "donut"
    val semi = element.prop("appearance").scalarText() == "semiCircular"
    val kind = if (donut) "donut" else "pie"
    val title = if (semi) "Semicircular $kind" else kind.replaceFirstChar(Char::uppercase)
    if (slices.isEmpty()) return EmptyChart("$title chart, no slices to draw")
    val visible = slices.filter { it.label !in hidden }
    // Divide before summing: two finite sectors of Double.MAX_VALUE still make two halves.
    val unbounded = visible.any { !it.value.isFinite() }
    val scale = visible.maxOfOrNull { it.value }?.takeIf { it > 0.0 } ?: 1.0
    val total = visible.sumOf { it.value.coerceAtLeast(0.0) / scale }
    var angle = if (semi) 180.0 else -90.0
    val sectors = buildList {
        for ((index, slice) in slices.withIndex()) {
            if (unbounded || slice.label in hidden || slice.value <= 0 || total == 0.0) continue
            val sweep = (slice.value / scale / total) * (if (semi) 180 else 360)
            add(Sector(index, angle.toFloat(), sweep.toFloat()))
            angle += sweep
        }
    }
    val count = if (visible.size == 1) "1 slice" else "${visible.size} slices"
    // Say what is drawn: a slice that isn't positive stays in the legend with no arc.
    val drawn = when (sectors.size) {
        visible.size -> ""
        0 -> ", none drawn"
        else -> ", ${sectors.size} drawn"
    }
    return Pie(slices, sectors, donut, semi, hidden, "$title chart, $count$drawn", unbounded,
        visible.distinctBy { it.label }.size)
}

private class Pie(
    val slices: List<Slice>, val sectors: List<Sector>, val donut: Boolean, val semi: Boolean,
    override val hidden: Set<String>, val description: String, val unbounded: Boolean, override val visibleNames: Int,
) : PreparedChart {
    @Composable
    override fun Draw(colors: List<Color>, toggle: (String) -> Unit) {
        // No arc to draw: the summary is shown in place of an empty canvas.
        if (sectors.isEmpty()) OpenUIText(description, MaterialTheme.typography.labelMedium)
        else Canvas(Modifier.fillMaxWidth().height(defaultPlotHeight.dp).semantics { contentDescription = description }) {
            val radius = minOf(size.width / 2, if (semi) size.height else size.height / 2)
            val cy = if (semi) (size.height + radius) / 2 else size.height / 2
            val thickness = radius * 0.4f
            val outer = if (donut) radius - thickness / 2 else radius
            val style = if (donut) Stroke(thickness) else Fill
            for (sector in sectors) {
                drawArc(colors[sector.colorIndex % colors.size], sector.start, sector.sweep,
                    useCenter = !donut, topLeft = Offset(center.x - outer, cy - outer),
                    size = Size(2 * outer, 2 * outer), style = style)
            }
        }
        if (unbounded) OpenUIText("Chart contains an infinite value", MaterialTheme.typography.labelMedium)
        ChartLegend(slices.size) { i ->
            val slice = slices[i]
            ChartLegendEntry("${slice.shown}: ${chartNumber(slice.value)}", colors[i % colors.size],
                slice.label !in hidden) { toggle(slice.label) }
        }
    }
}
