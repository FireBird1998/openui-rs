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
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberAxisLabelComponent
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberBottom
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLine
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.compose.common.ProvideVicoTheme
import com.patrykandpatrick.vico.compose.common.component.rememberLineComponent
import com.patrykandpatrick.vico.compose.common.fill
import com.patrykandpatrick.vico.compose.m3.common.rememberM3VicoTheme
import com.patrykandpatrick.vico.core.cartesian.CartesianDrawingContext
import com.patrykandpatrick.vico.core.cartesian.CartesianMeasuringContext
import com.patrykandpatrick.vico.core.cartesian.Scroll
import com.patrykandpatrick.vico.core.cartesian.Zoom
import com.patrykandpatrick.vico.core.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModel
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.ColumnCartesianLayerModel
import com.patrykandpatrick.vico.core.cartesian.data.LineCartesianLayerModel
import com.patrykandpatrick.vico.core.cartesian.layer.ColumnCartesianLayer
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.core.cartesian.layer.MutableCartesianLayerDimensions
import com.patrykandpatrick.vico.core.common.MeasuringContext
import com.patrykandpatrick.vico.core.common.component.TextComponent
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
        // Say what is drawn: with no series there is no plot, only the categories.
        if (visible.isEmpty()) append("no series to draw") else {
            append(visible.size)
            append(" series")
        }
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
        val width = windowWidth()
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
        val axisLabel = rememberAxisLabelComponent(textSize = 12.sp)
        val ticks = remember(this, axisLabel) { TickLabels(labels.size, ::categoryName, axisLabel) }
        val layer = if (bar) {
            val strokes = colors.map { rememberLineComponent(fill(it), columnWidth.dp) }
            val provider = remember(strokes, this) { ColumnCartesianLayer.ColumnProvider.series(styles(strokes)) }
            remember(provider, variant, ticks) {
                FixedWidthColumns(provider, if (variant == "stacked") ColumnCartesianLayer.MergeMode.Stacked else grouped, ticks)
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
            remember(lines, this, ticks) { SequentialLines(individualLines, IndexedLines(styles(lines)), ticks) }
        }
        val x = remember(ticks) {
            CartesianValueFormatter { context, v, _ ->
                val index = v.toInt()
                // Vico also formats candidate ticks during measurement and requires a
                // nonempty result. Leave an out-of-domain tick visually blank.
                if (index !in labels.indices) " " else ticks.text(context, index)
            }
        }
        val y = remember(scale) { CartesianValueFormatter { _, v, _ -> chartNumber(v * scale) } }
        // Never shorter than OpenUINative's 180-point minimum, so a small or rounding height
        // never draws an empty plot; never taller than the window. ChartColumn then gives the
        // category strip and legend their room first.
        val wanted = (height ?: defaultPlotHeight).coerceAtMost(windowHeight().value.toDouble())
        val plotHeight = wanted.coerceAtLeast(defaultPlotHeight).toFloat().dp
        val scroll = rememberVicoScrollState()
        // Zooming out past the content's own width would narrow the ticks below their labels.
        val zoom = rememberVicoZoomState(initialZoom = remember { Zoom.max(Zoom.fixed(), Zoom.Content) },
            minZoom = remember { Zoom.max(Zoom.fixed(), Zoom.Content) })
        LaunchedEffect(scroll, selected) { scroll.scroll(Scroll.Absolute.x(selected.toDouble(), bias = 0.5f)) }
        CartesianChartHost(
            scrollState = scroll,
            zoomState = zoom,
            chart = rememberCartesianChart(layer, getXStep = { 1.0 },
                // Vico lets a first or last tick label take twice its distance to the edge of
                // the scalable content: half a slot of scalable padding at each end gives it a
                // whole slot. Its own extreme-label padding is unscalable, which narrows that
                // and ellipsized a wide single tick on a 320-pixel screen.
                bottomAxis = HorizontalAxis.rememberBottom(label = axisLabel, valueFormatter = x,
                    itemPlacer = remember { HorizontalAxis.ItemPlacer.aligned(addExtremeLabelPadding = false) }),
                startAxis = VerticalAxis.rememberStart(valueFormatter = y)),
            model = data,
            modifier = Modifier.layoutId(PlotSlot).fillMaxWidth().height(plotHeight).semantics {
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
    val series: List<LineCartesianLayerModel>, val styles: IndexedLines, val ticks: TickLabels,
) : LineCartesianLayer(lineProvider = styles) {
    override fun updateDimensions(
        context: CartesianMeasuringContext, dimensions: MutableCartesianLayerDimensions, model: LineCartesianLayerModel,
    ) {
        super.updateDimensions(context, dimensions, model)
        val slot = ticks.slot(context)
        dimensions.ensureValuesAtLeast(slot, slot / 2, slot / 2, 0f, 0f)
    }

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

private class FixedWidthColumns(
    provider: ColumnCartesianLayer.ColumnProvider, mode: ColumnCartesianLayer.MergeMode, val ticks: TickLabels,
) : ColumnCartesianLayer(columnProvider = provider, mergeMode = { mode }) {
    override fun updateDimensions(
        context: CartesianMeasuringContext, dimensions: MutableCartesianLayerDimensions, model: ColumnCartesianLayerModel,
    ) {
        super.updateDimensions(context, dimensions, model)
        val slot = ticks.slot(context)
        dimensions.ensureValuesAtLeast(slot, slot / 2, slot / 2, 0f, 0f)
    }

    override fun CartesianMeasuringContext.getCumulatedThickness(count: Int): Float = count * columnWidth.pixels

    override fun CartesianMeasuringContext.getColumnCollectionWidth(
        entryCollectionSize: Int, mergeMode: ColumnCartesianLayer.MergeMode,
    ): Float = if (mergeMode == ColumnCartesianLayer.MergeMode.Stacked) columnWidth.pixels
        else getCumulatedThickness(entryCollectionSize) + (entryCollectionSize - 1) * groupGap.pixels
}

/**
 * The category axis's tick texts, chosen by their width as Vico measures them with the
 * axis's own label. A category shows its name when that fits across the plot; otherwise
 * its one-based position (the category selector keeps the whole name). Every tick slot is
 * at least as wide as the widest shown tick, so Vico never narrows or clips one; the plot
 * pans instead. Measured once per category for each text scale and plot width.
 */
internal class TickLabels(
    private val count: Int, private val name: (Int) -> String, private val label: TextComponent,
) {
    private var scale = Float.NaN
    private var across = Float.NaN
    private var shownName = BooleanArray(0)
    private var widest = 0f

    private fun measure(context: MeasuringContext) {
        val textScale = context.spToPx(1f)
        val width = context.canvasBounds.width()
        if (textScale == scale && width == across) return
        scale = textScale
        across = width
        shownName = BooleanArray(count)
        widest = 0f
        for (i in 0 until count) {
            val full = label.getWidth(context, name(i))
            // An unmeasured plot (zero wide) is no bound yet.
            shownName[i] = width <= 0f || full <= width
            widest = maxOf(widest, if (shownName[i]) full else label.getWidth(context, (i + 1).toString()))
        }
    }

    fun text(context: MeasuringContext, index: Int): String {
        measure(context)
        return if (shownName[index]) name(index) else (index + 1).toString()
    }

    /** The narrowest tick slot that holds every shown tick, with a gap between neighbours; half of it pads each end. */
    fun slot(context: MeasuringContext): Float {
        measure(context)
        return widest + context.dpToPx(tickGap)
    }
}

private const val tickGap = 8f
