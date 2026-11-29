package dev.openui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A chart revision owns its plot and legend together. A superseded job cannot publish either. */
@Composable
internal fun Chart(element: Element, modifier: Modifier) {
    val lane = remember { Dispatchers.Default.limitedParallelism(1) }
    key(element) {
        var hidden by remember { mutableStateOf(emptySet<String>()) }
        var chart by remember { mutableStateOf<PreparedChart?>(null) }
        LaunchedEffect(hidden) {
            val selection = hidden
            chart = withContext(lane) { prepareChart(element, selection) }
        }
        chart?.let { prepared ->
            // A chart inside a horizontally scrolling parent still needs a finite plot viewport.
            val width = windowWidth()
            ChartColumn(modifier.widthIn(max = width).fillMaxWidth()) {
                val palette = MaterialTheme.colorScheme.run { listOf(primary, secondary, tertiary) }
                prepared.Draw(palette) { label ->
                    // Interpret a click against the legend revision that received it.
                    val displayed = prepared.hidden
                    if (hidden === displayed) {
                        if (label in displayed) hidden = displayed - label
                        else if (prepared.visibleNames > 1) hidden = displayed + label
                    }
                }
            }
        }
    }
}

/**
 * The window's width, finite even before the window is measured (its size then reads
 * zero): the screen's width stands in. A chart's category strip is a lazy row, which
 * Compose refuses an infinite width, and a host may measure the chart with no bound.
 */
@Composable
internal fun windowWidth(): Dp {
    val window = LocalWindowInfo.current.containerSize.width
    return if (window > 0) with(LocalDensity.current) { window.toDp() } else LocalConfiguration.current.screenWidthDp.dp
}

/** The window's height, finite in the same way. */
@Composable
internal fun windowHeight(): Dp {
    val window = LocalWindowInfo.current.containerSize.height
    return if (window > 0) with(LocalDensity.current) { window.toDp() } else LocalConfiguration.current.screenHeightDp.dp
}

/** Marks the plot in a [ChartColumn]. */
internal object PlotSlot

/**
 * A column whose plot (the child marked [PlotSlot]) is measured last, with the height the
 * other children leave in a bounded host, so the category strip and the legend (the value
 * controls TalkBack reads) always get their room. The plot is never shorter than
 * [defaultPlotHeight] dp, the minimum OpenUINative's charts keep: in a host too short for
 * both, the column is taller than the host and the host decides whether to scroll.
 */
@Composable
internal fun ChartColumn(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val placeables = arrayOfNulls<Placeable>(measurables.size)
        var others = 0
        measurables.forEachIndexed { i, m ->
            if (m.layoutId != PlotSlot) placeables[i] = m.measure(loose).also { others += it.height }
        }
        val floor = defaultPlotHeight.dp.roundToPx()
        measurables.forEachIndexed { i, m ->
            if (m.layoutId == PlotSlot) {
                val room = if (constraints.hasBoundedHeight) (constraints.maxHeight - others).coerceAtLeast(floor)
                    else Constraints.Infinity
                placeables[i] = m.measure(loose.copy(maxHeight = room)).also { others += it.height }
            }
        }
        val width = placeables.maxOfOrNull { it!!.width }?.coerceIn(constraints.minWidth, constraints.maxWidth)
            ?: constraints.minWidth
        layout(width, constraints.constrainHeight(others)) {
            var y = 0
            for (p in placeables) {
                p!!.placeRelative(0, y)
                y += p.height
            }
        }
    }
}

internal interface PreparedChart {
    val hidden: Set<String>
    val visibleNames: Int

    @Composable
    fun Draw(colors: List<Color>, toggle: (String) -> Unit)
}

@Composable
internal fun ChartLegend(count: Int, row: @Composable (Int) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 192.dp)) { items(count) { row(it) } }
}

@Composable
internal fun ChartLegendEntry(text: String, color: Color, visible: Boolean, toggle: () -> Unit) {
    OpenUIText(text, MaterialTheme.typography.labelLarge,
        Modifier.fillMaxWidth().toggleable(visible, role = Role.Checkbox, onValueChange = { toggle() })
            .padding(horizontal = 8.dp, vertical = 8.dp),
        color = if (visible) color else MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun Element.items(name: String): List<PropValue> = when (val p = prop(name)) {
    null -> emptyList()
    is PropValue.ListValue -> p.items
    is PropValue.Scalar -> if (p.json == kotlinx.serialization.json.JsonNull) emptyList() else listOf(p)
    else -> listOf(p)
}

internal fun PropValue?.scalarText(): String? =
    (this as? PropValue.Scalar)?.json?.takeUnless { it == kotlinx.serialization.json.JsonNull }?.content

internal fun chartNumber(value: Double): String = when {
    value == 0.0 -> "0"
    value >= Long.MIN_VALUE.toDouble() && value < Long.MAX_VALUE.toDouble() && value.toLong().toDouble() == value ->
        value.toLong().toString()
    else -> value.toString()
}

private fun prepareChart(element: Element, hidden: Set<String>): PreparedChart =
    if (element.typeName == "PieChart") preparePie(element, hidden) else prepareCartesian(element, hidden)

/** A chart with nothing to plot says so, in text TalkBack reads, instead of vanishing. */
internal class EmptyChart(private val text: String) : PreparedChart {
    override val hidden: Set<String> get() = emptySet()
    override val visibleNames: Int get() = 0

    @Composable
    override fun Draw(colors: List<Color>, toggle: (String) -> Unit) {
        OpenUIText(text, MaterialTheme.typography.labelMedium)
    }
}
