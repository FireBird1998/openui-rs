package dev.openui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberBottom
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.common.ProvideVicoTheme
import com.patrykandpatrick.vico.compose.common.component.rememberLineComponent
import com.patrykandpatrick.vico.compose.common.fill
import com.patrykandpatrick.vico.compose.m3.common.rememberM3VicoTheme
import com.patrykandpatrick.vico.core.cartesian.CartesianDrawingContext
import com.patrykandpatrick.vico.core.cartesian.CartesianMeasuringContext
import com.patrykandpatrick.vico.core.cartesian.Scroll
import com.patrykandpatrick.vico.core.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModel
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.LineCartesianLayerModel
import com.patrykandpatrick.vico.core.cartesian.layer.ColumnCartesianLayer
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.core.common.data.ExtraStore

internal class CartesianPlot(
    val labels: List<String>,
    val series: List<ChartSeries>,
    val visible: List<Int>,
    override val hidden: Set<String>,
    val model: CartesianChartModel?,
    val individualLines: List<LineCartesianLayerModel>,
    val scale: Double,
    val bar: Boolean,
    val variant: String,
    val xTitle: String,
    val yTitle: String,
    val height: Double?,
    val unbounded: Boolean,
) : PreparedChart {
    override val visibleNames: Int get() = visible.size
    private val description = buildString {
        append(variant.replaceFirstChar(Char::uppercase))
        append(if (bar) " bar chart, " else " line chart, ")
        append(labels.size)
        append(if (labels.size == 1) " category, " else " categories, ")
        append(visible.size)
        append(" series")
    }

    private fun categoryName(index: Int): String = labels[index].ifEmpty { "Category ${index + 1}" }

    // An unnamed series reads by its position, as an unnamed category does.
    private fun seriesName(index: Int): String = series[index].name.ifEmpty { "Series ${index + 1}" }

    @Composable
    override fun Draw(colors: List<Color>, toggle: (String) -> Unit) {
        var selected by remember { mutableIntStateOf(0) }
        val typography = MaterialTheme.typography
        if (yTitle.isNotEmpty()) OpenUIText(yTitle, typography.labelMedium)
        if (model != null) {
            // A static Vico model already contains its sorted points and range. Its host has no
            // diff animation. Start a new host when replacing the model, avoiding deep comparison.
            key(this) { ProvideVicoTheme(rememberM3VicoTheme()) { Plot(model, colors, selected) } }
        } else {
            OpenUIText(if (unbounded) "Chart contains an infinite value" else description, typography.labelMedium)
        }
        if (xTitle.isNotEmpty()) OpenUIText(xTitle, typography.labelMedium)
        val window = LocalWindowInfo.current.containerSize.width
        // Before the window is measured its size reads zero; that is no bound.
        val width = if (window > 0) with(LocalDensity.current) { window.toDp() } else Dp.Infinity
        LazyRow(Modifier.fillMaxWidth()) {
            items(labels.size) { i ->
                OpenUIText(categoryName(i), typography.labelMedium, Modifier.widthIn(max = width).selectable(
                    selected = selected == i, role = Role.Tab, onClick = { selected = i },
                ).padding(horizontal = 10.dp, vertical = 8.dp))
            }
        }
        ChartLegend(series.size) { i ->
            val column = series[i]
            ChartLegendEntry("${seriesName(i)}: ${chartNumber(column.at(selected))}", colors[i % colors.size],
                column.name !in hidden) { toggle(column.name) }
        }
    }

    @Composable
    private fun Plot(data: CartesianChartModel, colors: List<Color>, selected: Int) {
        val layer = if (bar) {
            val strokes = colors.map { rememberLineComponent(fill(it), columnWidth.dp) }
            val provider = remember(strokes, this) { ColumnCartesianLayer.ColumnProvider.series(styles(strokes)) }
            remember(provider, variant) {
                FixedWidthColumns(provider, if (variant == "stacked") ColumnCartesianLayer.MergeMode.Stacked else grouped)
            }
        } else {
            val connector = remember(variant) {
                when (variant) {
                    "step" -> step
                    "natural" -> LineCartesianLayer.PointConnector.cubic()
                    else -> LineCartesianLayer.PointConnector.Sharp
                }
            }
            val lines = colors.map {
                val dot = if (labels.size == 1) LineCartesianLayer.PointProvider.single(
                    LineCartesianLayer.Point(rememberLineComponent(fill(it), 4.dp), 4f)) else null
                LineCartesianLayer.rememberLine(LineCartesianLayer.LineFill.single(fill(it)),
                    pointConnector = connector, pointProvider = dot)
            }
            remember(lines, this) { SequentialLines(individualLines, IndexedLines(styles(lines))) }
        }
        val windowWidth = LocalWindowInfo.current.containerSize.width
        val x = remember(this, windowWidth) {
            CartesianValueFormatter { _, v, _ ->
                val index = v.toInt()
                // Vico also formats candidate ticks during measurement and requires a
                // nonempty result. Leave an out-of-domain tick visually blank.
                if (index !in labels.indices) return@CartesianValueFormatter " "
                val label = categoryName(index)
                // A label longer in characters than the window is wide in pixels cannot serve
                // as an axis tick. The category strip still gives its full text and value.
                if (label.length > windowWidth) (index + 1).toString() else label
            }
        }
        val y = remember(scale) { CartesianValueFormatter { _, v, _ -> chartNumber(v * scale) } }
        val window = LocalWindowInfo.current.containerSize.height
        val viewportHeight = with(LocalDensity.current) { window.toDp() }
        // A height that isn't positive would draw nothing: the plot keeps its default.
        // An unmeasured window (zero) is no bound.
        val wanted = height?.takeIf { it > 0.0 } ?: defaultPlotHeight
        val plotHeight = (if (window > 0) wanted.coerceAtMost(viewportHeight.value.toDouble()) else wanted).toFloat().dp
        val scroll = rememberVicoScrollState()
        LaunchedEffect(scroll, selected) { scroll.scroll(Scroll.Absolute.x(selected.toDouble(), bias = 0.5f)) }
        CartesianChartHost(
            scrollState = scroll,
            chart = rememberCartesianChart(layer, getXStep = { 1.0 },
                // A tick label's width doesn't pad the plot: a long first or last category
                // would otherwise push its own bar out of the viewport. The selector has it whole.
                bottomAxis = HorizontalAxis.rememberBottom(valueFormatter = x,
                    itemPlacer = remember { HorizontalAxis.ItemPlacer.aligned(addExtremeLabelPadding = false) }),
                startAxis = VerticalAxis.rememberStart(valueFormatter = y)),
            model = data,
            modifier = Modifier.fillMaxWidth().height(plotHeight).semantics {
                contentDescription = description
                stateDescription = categoryName(selected)
            },
        )
    }

    // Constant space on the UI thread. Hiding a series must keep the other series' colours.
    private fun <T> styles(palette: List<T>): List<T> = object : AbstractList<T>() {
        override val size: Int get() = visible.size
        override fun get(index: Int): T = palette[visible[index] % palette.size]
    }

    private companion object {
        val grouped = ColumnCartesianLayer.MergeMode.Grouped(groupGap)
        val step = LineCartesianLayer.PointConnector { _, path, x1, y1, x2, y2 ->
            val middle = (x1 + x2) / 2
            path.lineTo(middle, y1)
            path.lineTo(middle, y2)
            path.lineTo(x2, y2)
        }
    }
}

// Vico 2.2.1 caches two full-plot ARGB bitmaps per series index. Let its own layer draw
// each prepared series into the same pair in succession. The host still measures all series
// together and every line gets the same axes. The accessible inspector supplies the values.
private class IndexedLines(val styles: List<LineCartesianLayer.Line>) : LineCartesianLayer.LineProvider {
    var drawing: Int? = null
    override fun getLine(seriesIndex: Int, extraStore: ExtraStore): LineCartesianLayer.Line =
        styles[drawing ?: seriesIndex]
}

private class SequentialLines(
    val series: List<LineCartesianLayerModel>, val styles: IndexedLines,
) : LineCartesianLayer(lineProvider = styles) {
    override fun drawInternal(context: CartesianDrawingContext, model: LineCartesianLayerModel) {
        try {
            for (i in series.indices) {
                styles.drawing = i
                super.drawInternal(context, series[i])
            }
        } finally {
            styles.drawing = null
        }
    }
}

// All columns have the same width. Vico's general implementation sums the widths of the
// preceding series for each series, which is quadratic for a wide grouped tool result.
private const val columnWidth = 12f
internal const val defaultPlotHeight = 180.0
private const val groupGap = 4f

private class FixedWidthColumns(provider: ColumnCartesianLayer.ColumnProvider, mode: ColumnCartesianLayer.MergeMode) :
    ColumnCartesianLayer(columnProvider = provider, mergeMode = { mode }) {
    override fun CartesianMeasuringContext.getCumulatedThickness(count: Int): Float = count * columnWidth.pixels

    override fun CartesianMeasuringContext.getColumnCollectionWidth(
        entryCollectionSize: Int, mergeMode: ColumnCartesianLayer.MergeMode,
    ): Float = if (mergeMode == ColumnCartesianLayer.MergeMode.Stacked) columnWidth.pixels
        else getCumulatedThickness(entryCollectionSize) + (entryCollectionSize - 1) * groupGap.pixels
}
