package dev.openui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonNull

/*
 * Button, Buttons, Tabs and Table: the base components a person acts on
 * (#263), drawn from Material 3 as upstream's react-ui genui-lib draws them
 * (react-ui 0.18.1, see the README). Their props are read as BaseComponents'
 * are: a prop the component can't draw makes the element the fallback's,
 * and an element still arriving draws with what it has.
 */

/**
 * The control component that draws [element], or null when it is none of
 * these or its props can't be drawn. Props are read with BaseComponents'
 * [PropReader], so a control reads them exactly as a layout component does.
 */
internal fun controlComponent(element: Element): (@Composable (Modifier) -> Unit)? {
    val props = PropReader(element)
    return try {
        when (element.typeName) {
            "Button" -> button(props, element)
            "Buttons" -> buttons(props, element)
            "Tabs" -> tabs(props, element)
            "Table" -> table(props, element)
            else -> null
        }
    } catch (_: Unusable) {
        null
    }
}

// Buttons

/** How a Button's size is drawn: its least height, its text and its padding. */
private class ButtonSize(val height: Dp, val horizontal: Dp, val style: @Composable () -> TextStyle)

private fun buttonSize(word: String): ButtonSize = when (word) {
    "extra-small" -> ButtonSize(28.dp, 8.dp) { MaterialTheme.typography.labelSmall }
    "small" -> ButtonSize(32.dp, 12.dp) { MaterialTheme.typography.labelMedium }
    "large" -> ButtonSize(48.dp, 32.dp) { MaterialTheme.typography.labelLarge }
    else -> ButtonSize(ButtonDefaults.MinHeight, 24.dp) { MaterialTheme.typography.labelLarge }
}

/**
 * Button: upstream's variant (`primary`, `secondary`, `tertiary`, and
 * `ghost` as tertiary; anything else primary) as Material 3's filled,
 * outlined and text button, in the error colours when its `type` is
 * `destructive`. A click runs [LiveProgram.click], with the form it is drawn
 * in, so a primary button checks that form's fields first, as upstream's
 * does; the errors go to the form drawing for its fields to show. It is
 * disabled while the live program [LiveProgram.isBlocked] (upstream's
 * `disabled={isStreaming}`) and while its own click runs ([ControlCall]).
 * Drawn with no live program it is enabled and a tap does nothing.
 */
private fun button(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    val label = props.text("label")
    val variant = when (props.keyword("variant", "primary")) {
        "secondary" -> "secondary"
        "tertiary", "ghost" -> "tertiary"
        else -> "primary"
    }
    val destructive = props.keyword("type", "normal") == "destructive"
    val size = buttonSize(props.keyword("size", "medium"))
    // Whether a click checks the form, as LiveProgram.click decides it.
    val checks = isPrimary(element) && checksForm(element.prop("action"))
    return { modifier ->
        val call = rememberControlCall()
        val form = LocalForm.current
        val colors = MaterialTheme.colorScheme
        val onClick = {
            call.launch { live ->
                val result = live.click(element, form?.name)
                if (form != null && checks) form.fieldErrors = result.fieldErrors
            }
        }
        val padding = PaddingValues(horizontal = size.horizontal, vertical = 4.dp)
        val sized = modifier.heightIn(min = size.height)
        // Text not evaluated keeps the button's content colour, which reads on its surface.
        val content: @Composable () -> Unit = { PieceText(label, size.style(), dynamicColor = Color.Unspecified) }
        when (variant) {
            "secondary" -> OutlinedButton(
                onClick = onClick,
                modifier = sized,
                enabled = call.enabled,
                colors = if (destructive) ButtonDefaults.outlinedButtonColors(contentColor = colors.error) else ButtonDefaults.outlinedButtonColors(),
                border = if (destructive && call.enabled) BorderStroke(1.dp, colors.error) else ButtonDefaults.outlinedButtonBorder(call.enabled),
                contentPadding = padding,
            ) { content() }
            "tertiary" -> TextButton(
                onClick = onClick,
                modifier = sized,
                enabled = call.enabled,
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = colors.error) else ButtonDefaults.textButtonColors(),
                contentPadding = padding,
            ) { content() }
            else -> Button(
                onClick = onClick,
                modifier = sized,
                enabled = call.enabled,
                colors = if (destructive) {
                    ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                } else {
                    ButtonDefaults.buttonColors()
                },
                contentPadding = padding,
            ) { content() }
        }
    }
}

/**
 * Buttons: its buttons in a row that wraps (`direction` "row", the
 * default) or a column, 12 dp apart, the full width it is given, as
 * upstream's `openui-buttons` lays them out.
 */
private fun buttons(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    val items = props.listOrEmpty("buttons")
    val row = props.keyword("direction", "row") != "column"
    val spec = FlexSpec(row = row, gap = 12.dp, align = "stretch", justify = "start", wrap = row, fullWidth = true)
    fun child(index: Int): Element? = (items[index] as? PropValue.ElementValue)?.element
    return { modifier ->
        FlexBox(items.size, spec, modifier, owner = element, element = ::child) { Item(items[it]) }
    }
}

// Tabs

/** A tab shown: its TabItem's index among the Tabs' TabItems, its value, trigger, content and the content's size. */
private class TabEntry(val index: Int, val value: String, val trigger: TextPiece, val content: List<PropValue>, val size: Long)

/**
 * A measure of a value's size that grows as a streaming value grows: the
 * nodes it holds and the length of their texts. Upstream compares
 * `JSON.stringify(content).length`; only whether it grew is used. Iterative,
 * as the content may nest as deep as the core admits.
 */
private fun sizeOf(value: PropValue?): Long {
    if (value == null) return 0
    var size = 0L
    val pending = ArrayDeque<PropValue>()
    pending.addLast(value)
    while (true) {
        val next = pending.removeLastOrNull() ?: return size
        size += 1
        when (next) {
            is PropValue.ElementValue -> {
                size += next.element.typeName.length
                next.element.props.forEach { size += it.name.length; pending.addLast(it.value) }
            }
            is PropValue.ListValue -> next.items.forEach(pending::addLast)
            is PropValue.Record -> next.fields.forEach { size += it.name.length; pending.addLast(it.value) }
            is PropValue.Scalar -> size += next.json.content.length
            else -> size += summary(next).length
        }
    }
}

/**
 * Tabs, as upstream's `TabsRenderer`: a Material 3 scrollable tab row of the
 * TabItems that have a value, and under it the content of the tab shown, a
 * column 16 dp apart with 16 dp around it. Which tab is shown is upstream's
 * rule: until the person picks one, the last tab whose content grew since the
 * last drawing (so, while streaming, the tab being written, and when drawn
 * whole at once, the last tab); after that, the one picked. Its selection
 * survives the activity being recreated.
 *
 * What it remembers (the pick, and the sizes it compares) belongs to its
 * place in the tree, its [Element.path], as upstream's React state belongs to
 * the Tabs' place (react-lang keys a list's items by index): a new program
 * with a Tabs at the same path keeps them, a tab removed included (a picked
 * tab that is removed leaves no tab shown, as Radix shows none for a value
 * no tab has); a Tabs at another path starts afresh, so drawn whole it
 * shows its last tab.
 *
 * Whenever it is drawn, it records the tab shown with the live program
 * ([LiveProgram.selectTab]), so a form's check walks only the fields a person
 * can see, as upstream's (an inactive tab is unmounted); with no tab shown it
 * records that none is, and when it leaves the screen it records nothing.
 */
private fun tabs(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    // Counted as LiveProgram's check counts them: TabItems, nulls left out;
    // any other item, and the Tabs can't be drawn.
    val tabItems = props.listOrEmpty("items")
        .filterNot { it is PropValue.Scalar && it.json == JsonNull }
        .map { (it as? PropValue.ElementValue)?.element?.takeIf { e -> e.typeName == "TabItem" } ?: throw Unusable }
    val entries = tabItems.mapIndexedNotNull { index, item ->
        val itemProps = PropReader(item)
        // Upstream shows only the items with a value.
        val value = itemProps.value("value") ?: return@mapIndexedNotNull null
        val content = item.prop("content")
        TabEntry(
            index = index,
            value = textOf(value) ?: summary(value),
            trigger = itemProps.optionalText("trigger") ?: TextPiece.Literal(""),
            content = when (content) {
                null -> emptyList()
                is PropValue.ListValue -> content.items
                is PropValue.Scalar -> if (content.json == JsonNull) emptyList() else listOf(content)
                else -> listOf(content)
            },
            size = sizeOf(content),
        )
    }
    return { modifier -> key(element.path) { TabsDrawing(element, entries, modifier) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabsDrawing(element: Element, entries: List<TabEntry>, modifier: Modifier) {
    val live = LocalLiveProgram.current
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var picked by rememberSaveable { mutableStateOf(false) }
    // Upstream's `prevContentSizes`: what each tab's content measured when last drawn.
    val seen = remember { HashMap<String, Long>() }
    val grown = if (picked) null else entries.lastOrNull { it.size > (seen[it.value] ?: 0L) }?.value
    val shownValue = grown ?: selected ?: entries.firstOrNull()?.value
    val shown = entries.firstOrNull { it.value == shownValue }
    val shownPosition = if (shown == null) -1 else entries.indexOf(shown)
    SideEffect {
        if (!picked) {
            seen.clear()
            entries.forEach { seen[it.value] = it.size }
        }
        if (shownValue != null && selected != shownValue) selected = shownValue
        // -1: no tab is shown, so none of its fields is checked.
        live?.selectTab(element, shown?.index ?: -1)
    }
    DisposableEffect(live, element.path) {
        onDispose { live?.selectTab(element, null) }
    }
    if (entries.isNotEmpty()) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PrimaryScrollableTabRow(
                selectedTabIndex = shownPosition.coerceAtLeast(0),
                edgePadding = 0.dp,
                indicator = {
                    if (shownPosition >= 0) {
                        TabRowDefaults.PrimaryIndicator(Modifier.tabIndicatorOffset(shownPosition, matchContentSize = true), width = Dp.Unspecified)
                    }
                },
            ) {
                entries.forEach { entry ->
                    Tab(
                        selected = entry === shown,
                        onClick = {
                            picked = true
                            selected = entry.value
                        },
                        text = {
                            PieceText(entry.trigger, MaterialTheme.typography.titleSmall)
                        },
                    )
                }
            }
            if (shown != null) {
                val content = shown.content
                FlexBox(
                    count = content.size,
                    spec = FlexSpec(row = false, gap = 16.dp, align = "stretch", justify = "start", wrap = false, padding = 16.dp, fullWidth = true),
                    owner = element,
                    element = { (content[it] as? PropValue.ElementValue)?.element },
                ) { Item(content[it]) }
            }
        }
    }
}

// Table

private class TableColumn(val label: TextPiece, val cells: List<PropValue>)

/** Upstream's `DEFAULT_PAGE_SIZE`: a table shows ten rows at a time, with buttons to turn the page. */
private const val pageSize = 10

/**
 * Table, as upstream's: column-oriented, each Col holding its label and its
 * data, one value per row (a value that isn't a list is one row), ten rows
 * a page with "Previous page" and "Next page" buttons and the page number
 * when there are more. Headers in `bodySmall` in `onSurfaceVariant`, cells
 * in `bodySmall`, every other row tinted, inside an outlined box that
 * scrolls sideways when the table is wider than it; a cell's text stays on
 * one line (upstream's `white-space: nowrap`). TalkBack is told it is a
 * table, and each cell's row and column. Its page belongs to its place in the
 * tree ([Element.path]), as a Tabs' pick does.
 */
private fun table(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    val columns = props.listOrEmpty("columns").mapNotNull { (it as? PropValue.ElementValue)?.element }.map { col ->
        val colProps = PropReader(col)
        TableColumn(
            label = colProps.optionalText("label") ?: TextPiece.Literal(""),
            cells = when (val data = colProps.value("data")) {
                null -> emptyList()
                is PropValue.ListValue -> data.items
                else -> listOf(data)
            },
        )
    }
    val rowCount = columns.maxOfOrNull { it.cells.size } ?: 0
    return { modifier -> key(element.path) { TableDrawing(columns, rowCount, modifier) } }
}

@Composable
private fun TableDrawing(columns: List<TableColumn>, rowCount: Int, modifier: Modifier) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    if (columns.isNotEmpty()) {
        val pages = (rowCount + pageSize - 1) / pageSize
        val current = page.coerceAtMost(maxOf(0, pages - 1))
        val start = current * pageSize
        val end = minOf(start + pageSize, rowCount)
        Column(modifier) {
            TableGrid(columns, start, end)
            if (pages > 1) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PageButton("Previous page", "‹", enabled = current > 0) { page = maxOf(0, current - 1) }
                    Text(
                        "${current + 1} / $pages",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PageButton("Next page", "›", enabled = current < pages - 1) { page = minOf(pages - 1, current + 1) }
                }
            }
        }
    }
}

@Composable
private fun PageButton(description: String, mark: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, Modifier.semantics { contentDescription = description }, enabled = enabled) {
        Text(mark, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge)
    }
}

/** Where the rows of a drawn table lie, for drawing their tints and lines; set when it is laid out. */
private class RowLines {
    var tops by mutableStateOf(IntArray(0))
    var width by mutableIntStateOf(0)
}

/**
 * The header and rows [start] to [end] of [columns], as one layout: each
 * column as wide as its widest cell, each row as tall as its tallest, and
 * the columns widened in proportion to fill the width it is given.
 */
@Composable
private fun TableGrid(columns: List<TableColumn>, start: Int, end: Int) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val lines = remember { RowLines() }
    val density = LocalDensity.current
    // A text longer than a Material Text is laid out on one line is laid out
    // by LongText, which wraps; it is given the window's width to wrap in.
    val windowWidth = LocalWindowInfo.current.containerSize.width
    val rows = end - start
    val cellPadding = 12.dp
    val cells = ArrayList<@Composable () -> Unit>()
    val long = ArrayList<Boolean>()
    columns.forEachIndexed { c, column ->
        cells += {
            Box(Modifier.padding(cellPadding).semantics(mergeDescendants = true) {
                heading()
                collectionItemInfo = CollectionItemInfo(0, 1, c, 1)
            }) {
                PieceText(column.label, MaterialTheme.typography.bodySmall.copy(color = colors.onSurfaceVariant))
            }
        }
        long += column.label.text.length > longTextFrom
    }
    for (r in start until end) {
        columns.forEachIndexed { c, column ->
            val value = column.cells.getOrNull(r)
            cells += {
                Box(Modifier.padding(cellPadding).semantics(mergeDescendants = true) {
                    collectionItemInfo = CollectionItemInfo(r - start + 1, 1, c, 1)
                }) { TableCell(value) }
            }
            long += (value as? PropValue.Scalar)?.json?.content?.let { it.length > longTextFrom } == true
        }
    }
    val tint = colors.onSurface.copy(alpha = 0.04f)
    val line = colors.outlineVariant
    Box(
        Modifier
            .fillMaxWidth()
            .border(1.dp, line, shape)
            .clip(shape)
            .horizontalScroll(rememberScrollState()),
    ) {
        Layout(
            contents = cells,
            modifier = Modifier
                .semantics { collectionInfo = CollectionInfo(rows + 1, columns.size) }
                .drawBehind {
                    val tops = lines.tops
                    val stroke = density.density
                    for (i in 1 until tops.size - 1) {
                        // Every other body row tinted, as upstream's `nth-child(even)`.
                        if (i % 2 == 0) drawRect(tint, Offset(0f, tops[i].toFloat()), Size(size.width, (tops[i + 1] - tops[i]).toFloat()))
                        drawRect(line, Offset(0f, tops[i].toFloat()), Size(size.width, stroke))
                    }
                },
        ) { measurables, constraints ->
            val count = columns.size
            val placeables = measurables.mapIndexed { i, group ->
                val cell = group.single()
                cell.measure(if (long[i]) Constraints(maxWidth = windowWidth.coerceAtLeast(1)) else Constraints())
            }
            val widths = IntArray(count)
            val heights = IntArray(rows + 1)
            placeables.forEachIndexed { i, p ->
                widths[i % count] = maxOf(widths[i % count], p.width)
                heights[i / count] = maxOf(heights[i / count], p.height)
            }
            val natural = widths.sum()
            val width = maxOf(natural, constraints.minWidth)
            if (width > natural && natural > 0) {
                val extra = width - natural
                var given = 0
                for (c in 0 until count) {
                    val share = if (c == count - 1) extra - given else (extra.toLong() * widths[c] / natural).toInt()
                    widths[c] += share
                    given += share
                }
            }
            val tops = IntArray(rows + 2)
            for (r in 0..rows) tops[r + 1] = tops[r] + heights[r]
            lines.tops = tops
            lines.width = width
            layout(width, tops[rows + 1]) {
                var x = 0
                placeables.forEachIndexed { i, p ->
                    val c = i % count
                    if (c == 0) x = 0
                    p.place(x, tops[i / count])
                    x += widths[c]
                }
            }
        }
    }
}

/** A cell, as upstream's: an element drawn, a list's items drawn in turn, text (or a number or boolean) on one line, null as nothing. */
@Composable
private fun TableCell(value: PropValue?) {
    val style = MaterialTheme.typography.bodySmall
    when (value) {
        null -> Unit
        is PropValue.ElementValue -> ElementView(value.element)
        is PropValue.ListValue -> Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            value.items.forEach { Item(it) }
        }
        is PropValue.Scalar -> when {
            value.json == JsonNull -> Unit
            value.json.content.length <= longTextFrom -> Text(value.json.content, softWrap = false, style = style)
            else -> OpenUIText(value.json.content, style)
        }
        is PropValue.Expression -> PieceText(TextPiece.Dynamic(summary(value)), style)
        else -> Text(summary(value), softWrap = false, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
