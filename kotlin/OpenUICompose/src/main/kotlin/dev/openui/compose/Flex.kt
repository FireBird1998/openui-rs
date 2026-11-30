package dev.openui.compose

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutIdParentData
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MultiContentMeasurePolicy
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The tallest a layout node may be: Compose refuses a measured size past
 * 2^24 - 1 pixels in either direction ("Size(...) is out of range. Each
 * dimension must be between 0 and 16777215"). Compose keeps that bound in an
 * internal constant of its layout code, with no public name, and its public
 * `Constraints` encoding has a different, smaller maximum (it packs a
 * dimension into at most 18 bits), so this is written as the same 24-bit
 * expression; `TallTreeTest` checks it against Compose itself on the device
 * (this size lays out, one pixel more is refused), so a Compose that changes
 * the bound fails that test rather than drawing wrongly.
 */
internal const val largestLayout: Int = (1 shl 24) - 1

/**
 * The tallest this library lets one of its drawings be in an unbounded
 * height (a scrolling column, a lazy list's item). Anything taller, a long
 * text or a container whose items add up past it, is drawn in a view of the
 * window's height that scrolls itself, so no node of this library's ever
 * passes [largestLayout], and the half left over is room for whatever an app
 * or a parent puts around it. It decides how a tall drawing scrolls, not how
 * much is drawn: nothing is cut.
 */
internal const val tallestInline: Int = largestLayout / 2

/** How a flex container lays out its items, in upstream's CSS words (Stack, Card). */
internal class FlexSpec(
    val row: Boolean,
    val gap: Dp,
    /** `start`, `center`, `end`, `stretch` or `baseline`: across the main axis. */
    val align: String,
    /** `start`, `center`, `end`, `between`, `around` or `evenly`: along it. */
    val justify: String,
    val wrap: Boolean,
    val padding: Dp = 0.dp,
    /** Takes the whole width it is offered, as upstream's Card (`width: 100%`); otherwise its content's. */
    val fullWidth: Boolean = false,
)

/** A surface drawn behind a container: its colour, shape, optional border and shadow. */
internal class BoxSurface(
    val color: Color,
    val shape: Shape,
    val border: Color? = null,
    val elevated: Boolean = false,
)

/**
 * The height of the row an element sits in, when the row stretches its items
 * (upstream's default `align-items: stretch`): the container drawing that
 * element draws its surface down to it. Only that element's own container
 * reads it, so one drawn deeper inside an app's component does not. Equal
 * when it names the same element and state, so providing it again does not
 * recompose what it is provided to.
 */
internal class Stretch(val element: Element, val height: MutableIntState) {
    override fun equals(other: Any?): Boolean = other is Stretch && other.element === element && other.height === height
    override fun hashCode(): Int = System.identityHashCode(element) * 31 + System.identityHashCode(height)
}

internal val LocalStretch = staticCompositionLocalOf<Stretch?> { null }

/**
 * A container's scrolling within itself, used only when it is too tall to be
 * laid out whole ([tallestInline]); and its minimum width, kept for the rest
 * of the measure pass it was asked in ([MeasurePass]).
 */
private class SelfScroll {
    var scrolled by mutableFloatStateOf(0f)
    var range by mutableFloatStateOf(0f)
    var minPass = -1L
    var minHeight = 0
    var minWidth = 0
}

/**
 * What an item of a [FlexBox] is, told to the container through the item's
 * layout id (a parent data modifier, so no layout node is added): another
 * container ([Container]), which handles a width narrower than its content
 * itself (its content keeps its minimum width and spills out, as CSS's
 * visible overflow) but is never narrower than its own padding, as a CSS
 * `box-sizing: border-box` box is not; a Tag ([Clips]), which upstream
 * lets shrink and cuts (`overflow: hidden`); or this library's own text
 * ([Text]), given at least its minimum width, as CSS gives text its longest
 * unbreakable run (only by a container of this library's: behind an app's
 * wrapper the text is the wrapper's to size, see the README).
 *
 * Everything this library draws carries one ([BaseComponent]). An app's
 * wrapper around this library's element is the app's node, but the item is
 * still the element: its kind and minimum come from the element ([OwnMin]),
 * so it is laid out as it is unwrapped.
 *
 * Anything else without one is a layout this library doesn't own: an app's
 * component, a defined composable, an app's fallback. It
 * is never asked its intrinsic sizes, since Compose refuses them for any
 * layout that subcomposes (a `LazyRow`, a `BoxWithConstraints`: "Asking for
 * intrinsic measurements of SubcomposeLayout layouts is not supported"), so
 * its minimum width is not known. CSS has the rule for such a box: CSS
 * Flexible Box Layout Level 1, section 4.5 (Automatic Minimum Size of Flex
 * Items), gives a flex item that is a scroll container an automatic minimum
 * size of zero, and a content-based minimum only to one that is not; and the
 * minimum applies only along the main axis, so across a column `min-width:
 * auto` is zero for every item. So such an item is treated as a scroll
 * container is: its minimum width is 0, it adds 0 to its container's
 * minimum, and it is given the room its place offers (the line in a row, the
 * column's width when stretched, at most that otherwise); its own layout
 * decides what it does with less.
 */
internal sealed interface ItemKind {
    /** A container whose box is at least [floor] pixels wide: its padding on both sides. */
    data class Container(val floor: Int) : ItemKind

    data object Clips : ItemKind

    data object Text : ItemKind
}

/**
 * One measure pass of this library's containers: the outermost container
 * measuring (or asked its minimum width) starts one, and everything nested in
 * it is the same pass. Nothing a minimum width depends on changes inside a
 * pass, so each container works its minimum out once per pass ([SelfScroll]),
 * and asking for it at every level of a deep tree costs each level once, not
 * once per level above it. Compose measures on the main thread only.
 */
private object MeasurePass {
    var depth = 0
    var id = 0L

    inline fun <T> run(block: () -> T): T {
        if (depth == 0) id++
        depth++
        try {
            return block()
        } finally {
            depth--
        }
    }
}

/**
 * A flex container, as upstream draws Stack and Card with CSS flexbox, laid
 * out as ONE layout node with no layout modifier: its padding, gaps,
 * arrangement, wrapping, growing items and surface are all this node's own
 * work. Compose measures and places a tree by recursing through its layout
 * nodes on the main thread's stack, so a container that cost several nodes
 * per level (a Material `Card` is a `Surface`'s `Box` and a `Column`, with
 * layout modifiers) overflowed it at 64 nested cards, inside the depth the
 * core admits (#262).
 *
 * [count] items, each drawn by [item]; [element] names the element an item
 * draws, if any, so a row can stretch it ([LocalStretch]); [grows] says which
 * items share a row's free space (upstream's Card, `flex: 1`). [owner] is the
 * element this container draws.
 *
 * In an unbounded height, a container whose items add up past
 * [tallestInline] is the window's height and scrolls itself, as a long text
 * does, so no tree of items too tall together stops the app; nothing is cut.
 */
@Composable
internal fun FlexBox(
    count: Int,
    spec: FlexSpec,
    modifier: Modifier = Modifier,
    surface: BoxSurface? = null,
    owner: Element? = null,
    element: (Int) -> Element? = { null },
    grows: (Int) -> Boolean = { false },
    item: @Composable (Int) -> Unit,
) {
    val density = LocalDensity.current
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val stretchedTo = LocalStretch.current?.takeIf { owner != null && it.element === owner }?.height
    val heights = remember(count) { Array(count) { mutableIntStateOf(0) } }
    val scroll = remember { SelfScroll() }
    val growing = BooleanArray(count) { grows(it) }
    // Behind an app's wrapper, each item's element, whose kind and
    // min-content OwnMin works out in measure for this tree only; the
    // outermost container names the tree's root.
    val (ownMin, outermost) = currentOwnMin()
    val elements: Array<Element?>? = if (ownMin != null) Array(count) { element(it) } else null
    val rootKey: Any? = if (outermost) owner ?: elements?.firstOrNull { it != null } else null
    val gapPx = with(density) { spec.gap.roundToPx() }
    val padPx = with(density) { spec.padding.roundToPx() }
    val scrolling = rememberScrollableState { delta ->
        val old = scroll.scrolled
        scroll.scrolled = (old - delta).coerceIn(0f, scroll.range)
        old - scroll.scrolled
    }
    var chain = modifier.layoutId(ItemKind.Container(2 * padPx))
    if (surface != null) chain = chain.drawSurface(surface, stretchedTo, density.density)
    if (scroll.range > 0f) {
        chain = chain
            .semantics {
                verticalScrollAxisRange = ScrollAxisRange(value = { scroll.scrolled }, maxValue = { scroll.range })
                scrollBy { _, y ->
                    val old = scroll.scrolled
                    scroll.scrolled = (old + y).coerceIn(0f, scroll.range)
                    scroll.scrolled != old
                }
            }
            .scrollable(scrolling, Orientation.Vertical)
            // A draw modifier, not a layout one: no extra node to recurse through.
            .drawWithContent { clipRect { this@drawWithContent.drawContent() } }
    }
    Layout(
        contents = List(count) { index ->
            @Composable {
                val drawn = element(index)
                CompositionLocalProvider(LocalStretch provides drawn?.let { Stretch(it, heights[index]) }, LocalOwnMin provides ownMin) { item(index) }
            }
        },
        modifier = chain,
        measurePolicy = FlexPolicy(spec, growing, heights, gapPx, padPx, windowHeight, scroll, ownMin, elements, rootKey),
    )
}

/** Draws [surface] behind the node, down to [stretchedTo] when the row it sits in is taller than it. */
private fun Modifier.drawSurface(surface: BoxSurface, stretchedTo: MutableIntState?, density: Float): Modifier = drawBehind {
    val height = maxOf(size.height, stretchedTo?.intValue?.toFloat() ?: 0f)
    val outline = surface.shape.createOutline(Size(size.width, height), layoutDirection, this)
    if (surface.elevated) {
        // Material 3's level-1 elevation, as a shadow under the surface's own shape.
        drawIntoCanvas { canvas ->
            val paint = Paint().apply { color = surface.color }
            paint.asFrameworkPaint().setShadowLayer(2f * density, 0f, 1f * density, Color.Black.copy(alpha = 0.3f).toArgb())
            canvas.drawOutline(outline, paint)
        }
    } else {
        drawOutline(outline, surface.color)
    }
    surface.border?.let { drawOutline(outline, it, style = Stroke(width = 1f * density)) }
}

/** One measured item, with the index of the item it belongs to (an item can draw several nodes, or none). */
private class Child(val index: Int, val item: Int, val measurable: Measurable) {
    lateinit var placeable: Placeable
    var x = 0
    var y = 0
}

/**
 * CSS flexbox, as upstream's Stack and Card use it, for what their props can
 * say: a column or a row, a gap between items (and between wrapped lines),
 * `align-items`, `justify-content`, wrapping, and items that grow (`flex: 1`,
 * basis 0, counted at their padding where a wrapping row breaks its lines).
 *
 * Narrower than its content, a container keeps the width it is given and its
 * content spills out of it, drawn and not clipped, as CSS's visible overflow
 * (react-ui sets no `overflow` on Card, Stack or the Renderer's root): an item
 * is never given less than its minimum width, the longest run of its text
 * with no place to break, except where upstream lets it shrink: a Card
 * growing in a row (`flex: 1; min-width: 0`) and a container stretched across
 * a column shrink down to their own padding and their content spills, and a
 * Tag shrinks and cuts its label with an ellipsis. A container never reports more than its
 * constraints, so a Compose parent places it where it says; what holds the
 * overflow (a scroll, a clip) is the host's choice.
 */
private class FlexPolicy(
    private val spec: FlexSpec,
    private val grows: BooleanArray,
    private val heights: Array<MutableIntState>,
    private val gap: Int,
    private val pad: Int,
    private val windowHeight: Int,
    private val scroll: SelfScroll,
    private val ownMin: OwnMin?,
    private val elements: Array<Element?>?,
    private val rootKey: Any?,
) : MultiContentMeasurePolicy {
    /** Item [item]'s element as OwnMin works it out; null without a wrapper or for an item that is not an element. */
    private fun own(item: Int): Own? = elements?.getOrNull(item)?.let { ownMin?.of(it) }

    /** [node]'s kind: its own layout id, or, for a node this library doesn't own (an app's wrapper), its element's. */
    private fun kindAt(node: IntrinsicMeasurable, item: Int): ItemKind? = kindOf(node) ?: own(item)?.kind

    /** [node]'s min-content: asked of this library's own node; behind a wrapper, from its element, never asked of the wrapper. */
    private fun minAt(node: IntrinsicMeasurable, item: Int): Int =
        if (kindOf(node) != null) node.minIntrinsicWidth(Constraints.Infinity) else own(item)?.min ?: 0

    override fun MeasureScope.measure(measurables: List<List<Measurable>>, constraints: Constraints): MeasureResult {
        ownMin?.refresh(this, layoutDirection, rootKey)
        return MeasurePass.run { measureFlex(measurables, constraints) }
    }

    /**
     * The narrowest this container lays its content out without spilling:
     * its items' minimum widths side by side in a row that doesn't wrap, the
     * widest otherwise, and its padding. Worked out once per [MeasurePass].
     */
    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int =
        MeasurePass.run {
            ownMin?.refresh(this, layoutDirection, rootKey)
            if (scroll.minPass == MeasurePass.id && scroll.minHeight == height) return@run scroll.minWidth
            var widest = 0
            var sum = 0
            var count = 0
            measurables.forEachIndexed { item, nodes ->
                nodes.forEach { node ->
                    // A Tag shrinks; a layout this library doesn't own is not asked ([ItemKind]).
                    val kind = kindAt(node, item)
                    val min = if (kind == null || kind == ItemKind.Clips) 0 else minAt(node, item)
                    widest = maxOf(widest, min)
                    sum += min
                    count++
                }
            }
            val content = if (spec.row && !spec.wrap) sum + gap * (count - 1).coerceAtLeast(0) else widest
            // Reported to Compose, which may build Constraints from it
            // (`IntrinsicSize.Min`): at most what Constraints hold (Fit.kt).
            val result = fitIntrinsicWidth(content + 2 * pad, height)
            scroll.minPass = MeasurePass.id
            scroll.minHeight = height
            scroll.minWidth = result
            result
        }

    /** This policy with Compose's default intrinsic sizes (worked out by measuring), which the three below cap. */
    private val composeDefaults = object : MultiContentMeasurePolicy {
        override fun MeasureScope.measure(measurables: List<List<Measurable>>, constraints: Constraints): MeasureResult =
            with(this@FlexPolicy) { measure(measurables, constraints) }
    }

    // The other three intrinsic sizes: Compose's own, worked out by
    // measuring, then capped at what Constraints hold (Fit.kt).
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int =
        fitIntrinsicWidth(with(composeDefaults) { maxIntrinsicWidth(measurables, height) }, height)

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        fitIntrinsicHeight(with(composeDefaults) { minIntrinsicHeight(measurables, width) }, width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        fitIntrinsicHeight(with(composeDefaults) { maxIntrinsicHeight(measurables, width) }, width)

    private fun MeasureScope.measureFlex(measurables: List<List<Measurable>>, constraints: Constraints): MeasureResult {
        val children = ArrayList<Child>()
        measurables.forEachIndexed { item, nodes -> nodes.forEach { children.add(Child(children.size, item, it)) } }
        val boundedWidth = constraints.hasBoundedWidth
        val innerWidth = if (boundedWidth) (constraints.maxWidth - 2 * pad).coerceAtLeast(0) else Constraints.Infinity
        val innerHeight = if (constraints.hasBoundedHeight) (constraints.maxHeight - 2 * pad).coerceAtLeast(0) else Constraints.Infinity
        val stretchRows = spec.row && spec.align == "stretch"
        // Each item's minimum width, where it is not let shrink, asked before
        // any item is measured: an item in a row that doesn't grow (CSS's
        // `min-width: auto`), an item a column doesn't stretch (it is as wide
        // as its content, at least its minimum), and this library's text,
        // which can't spill out by itself. Never asked of a layout this
        // library doesn't own: its minimum is 0, as a CSS scroll container's
        // ([ItemKind]).
        val mins = IntArray(children.size)
        if (boundedWidth) {
            children.forEachIndexed { i, child ->
                val kind = kindAt(child.measurable, child.item)
                val needed = when {
                    kind == null || kind == ItemKind.Clips -> false
                    spec.row -> !grows[child.item]
                    kind is ItemKind.Container -> spec.align != "stretch"
                    else -> true
                }
                // A container a column stretches is still as wide as its padding.
                mins[i] = if (needed) minAt(child.measurable, child.item) else (kind as? ItemKind.Container)?.floor ?: 0
            }
        }
        // At least the item's minimum width, from [room].
        fun atLeast(i: Int, room: Int) = if (room == Constraints.Infinity) room else maxOf(room, mins[i])
        // The height each item's row is, for the items a row stretches.
        val rowOf = IntArray(children.size)
        val lineHeights = ArrayList<Int>()
        var contentWidth = 0
        var contentHeight = 0
        if (!spec.row) {
            val stretch = spec.align == "stretch" && boundedWidth
            var used = 0
            children.forEachIndexed { i, child ->
                val width = atLeast(i, innerWidth)
                // Never less than its own content height: CSS Flexible Box
                // Layout Level 1, section 4.5 gives a column's item
                // `min-height: auto` along the column's main axis, as it gives a
                // row's item `min-width: auto` along a row's. So a child is not
                // given only the height left after the ones before it (which a
                // short host that doesn't scroll squeezed to 0); a column taller
                // than it is given reports the height it is given and draws the
                // rest past its bottom, not clipped, and the host decides
                // whether that scrolls. In an unbounded height (a host that
                // scrolls) every child is unbounded, as before. In a bounded
                // one, one number bounds every child: the larger of the room
                // left and the tallest Compose's Constraints can hold at this
                // width ([tallestBound]: 262,142 px at a phone's width). This
                // library's own items (owned, [ItemKind]) are far shorter than
                // that, so they get their content height. An app's component
                // can't be asked its height (Compose refuses intrinsic sizes of
                // one that subcomposes), so that bound is its height at most:
                // never the room left (which would squeeze it), never an
                // unbounded height (which Compose refuses for a LazyColumn, a
                // vertical scroller); one taller than the bound is laid out at
                // it (README, Limits).
                val minWidth = if (stretch) width else 0
                child.placeable = child.measurable.measure(
                    if (innerHeight == Constraints.Infinity) {
                        // Fitted too: a child's minimum (a word with no place
                        // to break) can be wider than Constraints hold at all.
                        fitConstraints(minWidth, width, 0, Constraints.Infinity)
                    } else {
                        // At its width, kept: a child wider than the screen
                        // (text keeping its minimum) leaves Constraints fewer
                        // bits for the height, and the height is what gives.
                        fitConstraints(minWidth, width, 0, maxOf((innerHeight - used).coerceAtLeast(0), tallestBound(width)))
                    },
                )
                used += child.placeable.height + if (i > 0) gap else 0
            }
            contentWidth = children.maxOfOrNull { it.placeable.width } ?: 0
            contentHeight = used
            var y = 0
            children.forEach { child ->
                child.y = y
                y += child.placeable.height + gap
            }
        } else {
            // Items that don't grow first, each with the room the others left.
            var remaining = if (boundedWidth) innerWidth - gap * (children.size - 1).coerceAtLeast(0) else Constraints.Infinity
            val lineWidth = if (boundedWidth) innerWidth else Constraints.Infinity
            children.forEachIndexed { i, child ->
                if (grows[child.item]) return@forEachIndexed
                val room = when {
                    spec.wrap -> lineWidth
                    remaining == Constraints.Infinity -> Constraints.Infinity
                    else -> remaining.coerceAtLeast(0)
                }
                // Fitted, not built by hand: a child widened to its minimum
                // (2,000 W's are tens of thousands of pixels) beside the bound
                // a column gives in a host that doesn't scroll (262,142 px)
                // is a pair Constraints can't hold, and building it threw.
                // The width is kept and the height gives, as in a column.
                child.placeable = child.measurable.measure(fitConstraints(0, atLeast(i, room), 0, innerHeight))
                if (!spec.wrap && remaining != Constraints.Infinity) remaining -= child.placeable.width
            }
            // Lines: one, or as wrapping fills them. A growing Card's flex
            // basis is 0 (`flex: 1`), but CSS breaks lines by each item's
            // hypothetical main size, its basis clamped by its minimum, and a
            // border-box Card is never narrower than its padding (CSS Flexible
            // Box Layout Level 1, section 9.2 step 3 and section 9.3 step 5), so
            // it counts at its padding here.
            val lines = ArrayList<MutableList<Child>>()
            var line = ArrayList<Child>()
            var x = 0
            for (child in children) {
                val basis = if (grows[child.item]) (kindAt(child.measurable, child.item) as? ItemKind.Container)?.floor ?: 0 else child.placeable.width
                if (spec.wrap && line.isNotEmpty() && lineWidth != Constraints.Infinity && x + gap + basis > lineWidth) {
                    lines.add(line)
                    line = ArrayList()
                    x = 0
                }
                x += (if (line.isEmpty()) 0 else gap) + basis
                line.add(child)
            }
            if (line.isNotEmpty() || lines.isEmpty()) lines.add(line)
            val justify = spec.justify
            var y = 0
            lines.forEachIndexed { lineIndex, members ->
                val fixed = members.filter { !grows[it.item] }.sumOf { it.placeable.width }
                val gaps = gap * (members.size - 1).coerceAtLeast(0)
                val growers = members.filter { grows[it.item] }
                if (growers.isNotEmpty()) {
                    val free = if (lineWidth == Constraints.Infinity) -1 else (lineWidth - fixed - gaps).coerceAtLeast(0)
                    growers.forEachIndexed { k, child ->
                        child.placeable = if (free < 0) {
                            child.measurable.measure(fitConstraints(0, Constraints.Infinity, 0, innerHeight))
                        } else {
                            // Upstream's Card: `flex: 1; min-width: 0`, so its
                            // share may be narrower than its content, which
                            // spills; but not than its padding (border-box).
                            val share = free / growers.size + if (k < free % growers.size) 1 else 0
                            val width = maxOf(share, (kindAt(child.measurable, child.item) as? ItemKind.Container)?.floor ?: 0)
                            // Fitted: the floor can be wider than the share,
                            // and than Constraints hold beside the height (an
                            // app's density of 256 makes a Card's two 16 dp
                            // pads 8,192 px, beside a 262,142 px bound).
                            child.measurable.measure(fitConstraints(width, width, 0, innerHeight))
                        }
                    }
                }
                val used = members.sumOf { it.placeable.width } + gaps
                val free = if (lineWidth == Constraints.Infinity) 0 else (lineWidth - used).coerceAtLeast(0)
                val n = members.size
                var start = 0
                var extra = 0
                when (justify) {
                    "end" -> start = free
                    "center" -> start = free / 2
                    "between" -> if (n > 1) extra = free / (n - 1)
                    "around" -> { extra = free / n.coerceAtLeast(1); start = extra / 2 }
                    "evenly" -> { extra = free / (n + 1); start = extra }
                }
                // Across the line: baselines line up when asked, otherwise by align.
                val baseline = spec.align == "baseline"
                val baselines = members.map { child ->
                    if (!baseline) 0 else child.placeable[FirstBaseline].takeIf { it != AlignmentLine.Unspecified } ?: child.placeable.height
                }
                val above = baselines.maxOrNull() ?: 0
                var height = 0
                members.forEachIndexed { k, child ->
                    height = maxOf(height, if (baseline) above - baselines[k] + child.placeable.height else child.placeable.height)
                }
                var cx = start
                members.forEachIndexed { k, child ->
                    child.x = cx
                    child.y = y + when (spec.align) {
                        "center" -> (height - child.placeable.height) / 2
                        "end" -> height - child.placeable.height
                        "baseline" -> above - baselines[k]
                        else -> 0
                    }
                    cx += child.placeable.width + gap + extra
                    rowOf[child.index] = lineIndex
                }
                lineHeights.add(height)
                contentWidth = maxOf(contentWidth, if (lineWidth == Constraints.Infinity) cx - gap - extra else lineWidth)
                y += height + gap
            }
            if (!boundedWidth) contentWidth = children.maxOfOrNull { it.x + it.placeable.width } ?: 0
            contentHeight = (y - gap).coerceAtLeast(0)
        }

        val total = contentHeight + 2 * pad
        // The width it is given, at most: wider content spills out of it.
        // In an unbounded width, at most the largest layout Compose allows
        // (a row of many wide items could pass it); wider content spills.
        val width = constraints.constrainWidth(
            if (spec.fullWidth && boundedWidth) constraints.maxWidth else contentWidth + 2 * pad,
        ).coerceAtMost(largestLayout)
        if (!spec.row) {
            // Across a column, now that its width is known; an item wider
            // than the column spills out on both sides when centred, as CSS's.
            val inner = (width - 2 * pad).coerceAtLeast(0)
            children.forEach { child ->
                child.x = when (spec.align) {
                    "center" -> (inner - child.placeable.width) / 2
                    "end" -> inner - child.placeable.width
                    else -> 0
                }
            }
        }
        val tooTall = !constraints.hasBoundedHeight && total > tallestInline
        val height = if (tooTall) windowHeight.coerceIn(1, tallestInline) else constraints.constrainHeight(total)
        val range = if (tooTall) (total - height).toFloat() else 0f
        return layout(width, height) {
            // Written while placing, not while measuring: Compose may measure
            // a container only to ask its size, and that must change nothing.
            if (range != scroll.range) {
                scroll.range = range
                scroll.scrolled = scroll.scrolled.coerceIn(0f, range)
            }
            val offset = scroll.scrolled.toInt()
            children.forEachIndexed { i, child ->
                // A row that stretches its items tells each how tall its line is.
                heights.getOrNull(child.item)?.let { state ->
                    val wanted = if (stretchRows) lineHeights[rowOf[i]] else 0
                    if (state.intValue != wanted) state.intValue = wanted
                }
                child.placeable.placeRelative(pad + child.x, pad + child.y - offset)
            }
        }
    }
}

/**
 * The tallest maximum height Compose's `Constraints` can hold beside a
 * maximum width of [width], computed by Compose itself: asked for the largest
 * finite height, `fitPrioritizingWidth` keeps the width and lowers the height
 * to what fits. No number of ours is in it.
 *
 * Where its value comes from: `Constraints` packs all four bounds into one
 * 64-bit value, and the bits left for the maximum height depend on how many
 * the maximum width needs. A width under 8,191 px (13 bits, any phone) leaves
 * the height 18 bits, stored plus one so that 0 can mean unbounded, so the
 * tallest is 2^18 - 2 = 262,142 px (`MaxAllowedForMaxNonFocusBits` in
 * Compose's `Constraints.kt`); wider widths leave 16 bits (65,534), 15
 * (32,766) or 13 (8,190).
 */
internal fun tallestBound(width: Int): Int = fitConstraints(0, width, 0, Constraints.Infinity - 1).maxHeight


/** What [node] says it is, through its layout id ([ItemKind]); null for anything else. */
private fun kindOf(node: IntrinsicMeasurable): ItemKind? = (node.parentData as? LayoutIdParentData)?.layoutId as? ItemKind
