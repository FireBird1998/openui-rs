package dev.openui.compose

import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalDensity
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
            val window = LocalWindowInfo.current.containerSize.width
            // Before the window is measured its size reads zero; that is no bound.
            val width = if (window > 0) with(LocalDensity.current) { window.toDp() } else Dp.Infinity
            Column(modifier.widthIn(max = width).fillMaxWidth()) {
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

private fun prepareChart(element: Element, hidden: Set<String>): PreparedChart? =
    if (element.typeName == "PieChart") preparePie(element, hidden) else prepareCartesian(element, hidden)
