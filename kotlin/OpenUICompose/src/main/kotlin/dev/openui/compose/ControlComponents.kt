package dev.openui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.material3.Typography
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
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
 * Button, Buttons, Tabs and Table, registered with the layout components in
 * [baseComponents] (#262's one place a family is added), each with its kind
 * and min-content, so a container knows them behind an app's wrapper too
 * ([OwnMin]) and `ComponentKindTest` walks them. Props are read with
 * BaseComponents' [PropReader], so a control reads them exactly as a layout
 * component does. The kinds follow upstream's stylesheet
 * (@openuidev/react-ui 0.18.1, the stylesheets in dist/styles):
 *
 * - A Button is this library's own leaf ([ItemKind.Text]). Upstream's
 *   `.openui-button-base` (button.css) sets no `white-space`,
 *   `text-overflow` or `min-width`, so its label wraps between words and its
 *   min-content is the label's longest unbreakable run plus its padding. A
 *   Material 3 button also keeps Material's least width
 *   (`ButtonDefaults.MinWidth`, 58 dp) inside itself, which only a label
 *   narrower than 58 dp less its padding meets; the min-content says so.
 * - Buttons is a flex container ([ItemKind.Container]): `.openui-buttons`
 *   (buttons.css) is `display: flex`, a row that wraps or a column.
 * - Tabs is a container ([ItemKind.Container]) whose minimum is its shown
 *   panel's: `.openui-tabs` (tabs.css) is a flex column of the tab list and
 *   the content, `.openui-tabs-content` padded by `--openui-space-l`, and
 *   only `.openui-tabs-list` is a scroll container (`overflow-x: auto`), so
 *   only the tab strip clips and scrolls sideways and adds no minimum
 *   ([scrollsSideways]). Upstream's TabsRenderer (src/genui-lib/Tabs) mounts
 *   only the shown tab's content (Radix unmounts the rest), so the minimum is
 *   the shown panel's; worked out from the element alone ([OwnMin]), it is
 *   the panel shown when the Tabs is drawn whole (the last tab).
 * - A Table is given the room its place offers and adds no minimum
 *   ([ItemKind.Clips]): upstream draws it in `ScrollableTable`, whose
 *   `.openui-table-container` and `.openui-scrollable-table-scroll-container`
 *   (table.css) are `overflow: auto`, scroll containers, whose minimum width
 *   CSS makes 0 (Flexible Box Layout Level 1, section 4.5).
 */
internal val controlFamily: Map<String, BaseComponent> = mapOf(
    "Button" to BaseComponent({ button(PropReader(it), it) }, { ownButton(this, PropReader(it)) }),
    "Buttons" to BaseComponent({ buttons(PropReader(it), it) }, { ownButtons(this, PropReader(it)) }),
    "Tabs" to BaseComponent({ tabs(PropReader(it), it) }, { ownTabs(this, PropReader(it)) }),
    "Table" to BaseComponent({ table(PropReader(it), it) }, { table(PropReader(it), it); Own(ItemKind.Clips, 0) }),
)

/** A Tabs' panel padding (upstream's `--openui-space-l` around `.openui-tabs-content`). */
private val tabsPanelPadding = 16.dp

/**
 * A node that scrolls sideways (a Tabs' strip) adds no minimum width to its
 * parent, as CSS gives a scroll container none: its min-content width is
 * reported as 0. Its other intrinsic sizes, and its measure, are its own.
 */
private fun Modifier.scrollsSideways(): Modifier = this then ScrollsSidewaysElement

private object ScrollsSidewaysElement : ModifierNodeElement<ScrollsSidewaysNode>() {
    override fun create() = ScrollsSidewaysNode()
    override fun update(node: ScrollsSidewaysNode) = Unit
    override fun hashCode(): Int = 0
    override fun equals(other: Any?): Boolean = other === this
}

private class ScrollsSidewaysNode : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int = 0
}

// Buttons

/** How a Button's size is drawn: its least height, its text and its padding. */
private class ButtonSize(val height: Dp, val horizontal: Dp, val styleOf: (Typography) -> TextStyle) {
    val style: @Composable () -> TextStyle = { styleOf(MaterialTheme.typography) }
}

private fun buttonSize(word: String): ButtonSize = when (word) {
    "extra-small" -> ButtonSize(28.dp, 8.dp) { it.labelSmall }
    "small" -> ButtonSize(32.dp, 12.dp) { it.labelMedium }
    "large" -> ButtonSize(48.dp, 32.dp) { it.labelLarge }
    else -> ButtonSize(ButtonDefaults.MinHeight, 24.dp) { it.labelLarge }
}

/**
 * A Button's min-content, as its node measures it: its label's (in its
 * size's style), its padding on both sides, and at least Material's least
 * button width (`ButtonDefaults.MinWidth`, which every Material button
 * keeps).
 */
private fun ownButton(scope: OwnMin, props: PropReader): Own {
    val label = props.text("label")
    val size = buttonSize(props.keyword("size", "medium"))
    val style = size.styleOf(scope.typography)
    val text = when (label) {
        is TextPiece.Literal -> scope.text(label.text, style)
        is TextPiece.Dynamic -> scope.text(label.text, style.copy(fontStyle = FontStyle.Italic))
    }
    return Own(ItemKind.Text, maxOf(scope.px(ButtonDefaults.MinWidth), text + 2 * scope.px(size.horizontal)))
}

/**
 * A Tabs' min-content, as its node measures it: its shown panel's (the panel
 * a Tabs drawn whole shows, its last tab's: its widest item and its padding);
 * the strip adds none ([scrollsSideways]).
 */
private fun ownTabs(scope: OwnMin, props: PropReader): Own {
    val pad = scope.px(tabsPanelPadding)
    val shown = tabEntries(props).lastOrNull() ?: return Own(ItemKind.Container(0), 0)
    var widest = 0
    for (item in shown.content) widest = maxOf(widest, scope.itemMin(item) ?: 0)
    return Own(ItemKind.Container(2 * pad), widest + 2 * pad)
}

/** Buttons' min-content, as its [FlexBox] measures it: its widest button's (a row wraps, a column stacks). */
private fun ownButtons(scope: OwnMin, props: PropReader): Own {
    var widest = 0
    for (item in props.listOrEmpty("buttons")) widest = maxOf(widest, scope.itemMin(item) ?: 0)
    return Own(ItemKind.Container(0), widest)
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
        val sized = modifier.layoutId(ItemKind.Text).heightIn(min = size.height)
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
    val entries = tabEntries(props)
    return { modifier -> key(element.path) { TabsDrawing(element, entries, modifier) } }
}

/** A Tabs' entries: its TabItems that have a value, as upstream shows them; throws [Unusable] when an item isn't a TabItem. */
private fun tabEntries(props: PropReader): List<TabEntry> {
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
    return entries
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
        // A container as wide as its shown panel's padding at least; the strip scrolls sideways and adds no minimum.
        Column(modifier.layoutId(ItemKind.Container(with(androidx.compose.ui.platform.LocalDensity.current) { 2 * tabsPanelPadding.roundToPx() })), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            PrimaryScrollableTabRow(
                modifier = Modifier.scrollsSideways(),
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
                    spec = FlexSpec(row = false, gap = 16.dp, align = "stretch", justify = "start", wrap = false, padding = tabsPanelPadding, fullWidth = true),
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
    return { modifier -> key(element.path) { TableDrawing(columns, rowCount, modifier.layoutId(ItemKind.Clips)) } }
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
 * A table's scrolling within itself, used only along a side on which the
 * whole table is too big to be laid out ([tallestInline]): rows whose
 * heights add up past it in an unbounded height, or columns whose widths add
 * up past it. Compose refuses a layout past 2^24 - 1 pixels in either
 * direction, so such a table is the window's size on that side and scrolls
 * through all of it, as a tall container does (FlexBox); nothing is cut.
 */
private class GridScroll {
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)
    var rangeX by mutableFloatStateOf(0f)
    var rangeY by mutableFloatStateOf(0f)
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
    val window = LocalWindowInfo.current.containerSize
    val windowWidth = window.width
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scroll = remember { GridScroll() }
    // A drag's delta moves the content; the offset grows toward the end
    // (leftward content in a left-to-right table, rightward in a right-to-left one).
    val scrollX = rememberScrollableState { delta ->
        val old = scroll.x
        scroll.x = (old + if (rtl) delta else -delta).coerceIn(0f, scroll.rangeX)
        if (rtl) scroll.x - old else old - scroll.x
    }
    val scrollY = rememberScrollableState { delta ->
        val old = scroll.y
        scroll.y = (old - delta).coerceIn(0f, scroll.rangeY)
        old - scroll.y
    }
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
        var chain: Modifier = Modifier.semantics { collectionInfo = CollectionInfo(rows + 1, columns.size) }
        if (scroll.rangeX > 0f || scroll.rangeY > 0f) {
            chain = chain
                .semantics {
                    if (scroll.rangeX > 0f) horizontalScrollAxisRange = ScrollAxisRange(value = { scroll.x }, maxValue = { scroll.rangeX })
                    if (scroll.rangeY > 0f) verticalScrollAxisRange = ScrollAxisRange(value = { scroll.y }, maxValue = { scroll.rangeY })
                    scrollBy { x, y ->
                        val oldX = scroll.x
                        val oldY = scroll.y
                        scroll.x = (oldX + x).coerceIn(0f, scroll.rangeX)
                        scroll.y = (oldY + y).coerceIn(0f, scroll.rangeY)
                        scroll.x != oldX || scroll.y != oldY
                    }
                }
                .scrollable(scrollX, Orientation.Horizontal, enabled = scroll.rangeX > 0f)
                .scrollable(scrollY, Orientation.Vertical, enabled = scroll.rangeY > 0f)
                .drawWithContent { clipRect { this@drawWithContent.drawContent() } }
        }
        Layout(
            contents = cells,
            modifier = chain
                .drawBehind {
                    val tops = lines.tops
                    val stroke = density.density
                    val offset = scroll.y
                    for (i in 1 until tops.size - 1) {
                        val top = tops[i] - offset
                        if (top > size.height || tops[i + 1] - offset < 0f) continue
                        // Every other body row tinted, as upstream's `nth-child(even)`.
                        if (i % 2 == 0) drawRect(tint, Offset(0f, top), Size(size.width, (tops[i + 1] - tops[i]).toFloat()))
                        drawRect(line, Offset(0f, top), Size(size.width, stroke))
                    }
                },
        ) { measurables, constraints ->
            val count = columns.size
            val placeables = measurables.mapIndexed { i, group ->
                val cell = group.single()
                cell.measure(fitConstraints(0, if (long[i]) windowWidth.coerceAtLeast(1) else Constraints.Infinity, 0, Constraints.Infinity))
            }
            val widths = IntArray(count)
            val heights = IntArray(rows + 1)
            placeables.forEachIndexed { i, p ->
                widths[i % count] = maxOf(widths[i % count], p.width)
                heights[i / count] = maxOf(heights[i / count], p.height)
            }
            // Summed as Longs: columns or rows past Compose's bound would overflow an Int sum.
            val natural = widths.fold(0L) { sum, w -> sum + w }
            val tooWide = natural > tallestInline
            val width = if (tooWide) {
                // The width it is shown in (the box's, as upstream's `width: 100%`), and it scrolls itself.
                (if (constraints.minWidth > 0) constraints.minWidth else windowWidth).coerceIn(1, tallestInline)
            } else {
                maxOf(natural.toInt(), constraints.minWidth)
            }
            if (!tooWide && width > natural && natural > 0) {
                val extra = width - natural.toInt()
                var given = 0
                for (c in 0 until count) {
                    val share = if (c == count - 1) extra - given else (extra.toLong() * widths[c] / natural).toInt()
                    widths[c] += share
                    given += share
                }
            }
            val total = heights.fold(0L) { sum, h -> sum + h }
            val tooTall = !constraints.hasBoundedHeight && total > tallestInline
            val height = when {
                tooTall -> window.height.coerceIn(1, tallestInline)
                else -> constraints.constrainHeight(total.coerceAtMost(largestLayout.toLong()).toInt())
            }
            // Row tops as Longs would be exact past 2^31; each row is at most
            // tallestInline and a page holds eleven, so Ints hold them.
            val tops = IntArray(rows + 2)
            for (r in 0..rows) tops[r + 1] = tops[r] + heights[r]
            val rangeX = if (tooWide) (natural - width).toFloat() else 0f
            val rangeY = if (tooTall) (total - height).toFloat() else 0f
            layout(width, height) {
                // Written while placing, not while measuring, as FlexBox does.
                lines.tops = tops
                lines.width = width
                if (rangeX != scroll.rangeX) {
                    scroll.rangeX = rangeX
                    scroll.x = scroll.x.coerceIn(0f, rangeX)
                }
                if (rangeY != scroll.rangeY) {
                    scroll.rangeY = rangeY
                    scroll.y = scroll.y.coerceIn(0f, rangeY)
                }
                val offsetX = scroll.x.toLong()
                val offsetY = scroll.y.toInt()
                var x = 0L
                placeables.forEachIndexed { i, p ->
                    val c = i % count
                    if (c == 0) x = 0L
                    // Relative: a right-to-left table puts its first column on
                    // the right, as a browser's table in a `dir="rtl"` page does.
                    val at = x - offsetX
                    // A cell wholly outside the view is placed just outside it, so
                    // no position past what an Int holds is asked of Compose.
                    val shownX = at.coerceIn(-p.width.toLong() - 1, width.toLong() + 1).toInt()
                    p.placeRelative(shownX, tops[i / count] - offsetY)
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
