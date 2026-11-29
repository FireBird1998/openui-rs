package dev.openui.compose

import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModel
import com.patrykandpatrick.vico.core.cartesian.data.ColumnCartesianLayerModel
import com.patrykandpatrick.vico.core.cartesian.data.LineCartesianLayerModel
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlinx.serialization.json.JsonNull

/** A missing cell plots at zero. A ragged query or many short series need space only for their cells. */
internal class ChartSeries(val name: String) {
    val values = HashMap<Int, Double>()
    fun set(row: Int, value: Double) {
        if (value == 0.0) values.remove(row) else values[row] = value
    }
    fun at(row: Int): Double = values[row] ?: 0.0
}

private class ChartTable(val labels: List<String>, val series: List<ChartSeries>)

// Object.keys of upstream's first point: integer indices precede the other keys.
private fun columnOrder(name: String): Long {
    if (name.length !in 1..10 || (name.length > 1 && name[0] == '0')) return Long.MAX_VALUE
    val n = name.toLongOrNull() ?: return Long.MAX_VALUE
    return if (n in 0L..4294967294L && n.toString() == name) n else Long.MAX_VALUE
}

private fun readTable(element: Element): ChartTable? {
    if (element.prop("series").scalarIsNull()) return null
    val labels = element.items("labels").map(::chartString).toMutableList()
    if (labels.isEmpty()) return null
    val input = element.items("series")
    val columns = linkedMapOf<String, ChartSeries>()
    if (input.firstOrNull() is PropValue.ListValue) {
        val names = labels.drop(1)
        // Repeated column names overwrite the earlier column, including when the last cell is missing.
        val last = names.withIndex().associate { it.value to it.index }
        for (name in names) if (name != "category" && name != "__proto__") columns.getOrPut(name) { ChartSeries(name) }
        val categories = ArrayList<String>(input.size)
        for ((i, row) in input.withIndex()) {
            val cells = (row as? PropValue.ListValue)?.items.orEmpty()
            val first = cells.firstOrNull()
            var label = if (first.scalarIsNull()) "" else chartString(first!!)
            if ("category" in last) label = chartNumber(numberCell(cells.getOrNull(last.getValue("category") + 1)))
            categories.add(label)
            for (j in 1 until minOf(cells.size, labels.size)) {
                val name = names[j - 1]
                if (j - 1 == last[name]) columns[name]?.set(i, numberCell(cells[j]))
            }
        }
        return ChartTable(categories, columns.values.sortedBy { columnOrder(it.name) })
    }
    for (node in input) {
        val series = (node as? PropValue.ElementValue)?.element ?: continue
        val category = (series.prop("category") as? PropValue.Scalar)?.json?.takeIf { it.isString }?.content ?: continue
        val cells = (series.prop("values") as? PropValue.ListValue)?.items ?: continue
        if (cells.isEmpty() || category == "__proto__") continue
        val count = minOf(cells.size, labels.size)
        if (category == "category") {
            for (i in 0 until count) labels[i] = chartString(cells[i])
        } else {
            val column = columns.getOrPut(category) { ChartSeries(category) }
            for (i in 0 until count) column.set(i, numberCell(cells[i]))
        }
    }
    return ChartTable(labels, columns.values.sortedBy { columnOrder(it.name) })
}

private fun PropValue?.scalarIsNull(): Boolean = this == null || (this is PropValue.Scalar && json == JsonNull)

/** String(cell), including JavaScript's comma-joined array conversion. */
internal fun chartString(value: PropValue): String {
    if (value !is PropValue.ListValue) return (value as? PropValue.Scalar)?.json?.content ?: "[object Object]"
    return buildString {
        val stack = ArrayDeque<Iterator<PropValue>>()
        stack.addLast(value.items.iterator())
        while (stack.isNotEmpty()) {
            val items = stack.last()
            if (!items.hasNext()) {
                stack.removeLast()
                if (stack.lastOrNull()?.hasNext() == true) append(',')
                continue
            }
            when (val item = items.next()) {
                is PropValue.ListValue -> stack.addLast(item.items.iterator())
                else -> {
                    if (!item.scalarIsNull()) append(chartString(item))
                    if (items.hasNext()) append(',')
                }
            }
        }
    }
}

internal fun numberCell(value: PropValue?): Double {
    if (value.scalarIsNull()) return 0.0
    if (value is PropValue.Scalar && !value.json.isString) return when (value.json.content) {
        "true" -> 1.0
        "false" -> 0.0
        else -> value.json.content.toDoubleOrNull() ?: 0.0
    }
    val word = chartString(value!!).trim {
        Character.isSpaceChar(it) || it.code in 9..13 || it.code == 0xfeff
    }
    val radix = when {
        word.startsWith("0x", true) -> 16
        word.startsWith("0o", true) -> 8
        word.startsWith("0b", true) -> 2
        else -> 0
    }
    if (radix != 0) {
        val digits = word.substring(2)
        if (digits.isEmpty() || digits.any { it.code > 127 || Character.digit(it, radix) < 0 }) return 0.0
        return BigInteger(digits, radix).toDouble()
    }
    if (word == "Infinity" || word == "+Infinity") return Double.POSITIVE_INFINITY
    if (word == "-Infinity") return Double.NEGATIVE_INFINITY
    if (word.any { it.code !in 48..57 && it !in "+-.Ee" }) return 0.0
    return word.toDoubleOrNull() ?: 0.0
}

internal fun prepareCartesian(element: Element, hidden: Set<String>): PreparedChart {
    val bar = element.typeName == "BarChart"
    val variant = when (val word = element.prop("variant").scalarText()) {
        "stacked" -> if (bar) word else "natural"
        "step", "linear" -> if (bar) "grouped" else word
        else -> if (bar) "grouped" else "natural"
    }
    val kind = variant.replaceFirstChar(Char::uppercase) + if (bar) " bar chart" else " line chart"
    val table = readTable(element)
    if (table == null || table.labels.isEmpty()) return EmptyChart("$kind, no categories to draw")
    val visible = table.series.indices.filter { table.series[it].name !in hidden }
    val max = visible.maxOfOrNull { i -> table.series[i].values.values.maxOfOrNull(::abs) ?: 0.0 } ?: 0.0
    // Keep Vico's tick/stack arithmetic in range even for the ends of the Double domain.
    val scale = if (max.isFinite() && max > 0.0) {
        10.0.pow(floor(log10(max))).takeIf { it > 0.0 } ?: max
    } else 1.0
    val end = table.labels.lastIndex
    var individualLines = emptyList<LineCartesianLayerModel>()
    val model = when {
        visible.isEmpty() || !max.isFinite() -> null
        bar -> CartesianChartModel(ColumnCartesianLayerModel(visible.map { i ->
            val series = table.series[i]
            buildList {
                series.values.forEach { (x, y) -> add(ColumnCartesianLayerModel.Entry(x, y / scale)) }
                if (0 !in series.values) add(ColumnCartesianLayerModel.Entry(0, 0))
                if (end > 0 && end !in series.values) add(ColumnCartesianLayerModel.Entry(end, 0))
            }
        }))
        else -> {
            val entries = visible.map { i ->
                val series = table.series[i]
                // Preserve both ends of every zero run without expanding rows × series.
                val positions = hashSetOf(0, end)
                for (x in series.values.keys) {
                    positions.add(x)
                    if (x > 0) positions.add(x - 1)
                    if (x < end) positions.add(x + 1)
                }
                positions.map { x -> LineCartesianLayerModel.Entry(x, series.at(x) / scale) }
            }
            val layer = LineCartesianLayerModel(entries)
            individualLines = if (entries.size == 1) listOf(layer) else entries.map { LineCartesianLayerModel(listOf(it)) }
            CartesianChartModel(layer)
        }
    }
    return CartesianPlot(table.labels, table.series, visible, hidden, model, individualLines, scale, bar, variant,
        element.prop("xLabel").scalarText().orEmpty(), element.prop("yLabel").scalarText().orEmpty(),
        element.prop("height").scalarText()?.toDoubleOrNull()?.takeIf(Double::isFinite), !max.isFinite())
}
