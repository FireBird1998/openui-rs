package dev.openui.compose

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.LineHeightSpan
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.sp
import java.text.BreakIterator
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Text from at most this many UTF-16 units is drawn by Material 3's `Text`,
 * which lays it out on the main thread (about 4 to 8 ms for 4,096 units
 * forming one word, the slowest kind, on the arm64 emulator); longer text
 * by [LongText], which lays it out on a worker and draws only what is in
 * view. It chooses how text is drawn, not how much: every character is
 * drawn either way.
 */
internal const val longTextFrom: Int = 4096

/**
 * [text] in [style], in [color] (or the style's, or the content colour).
 * Text up to [longTextFrom] units is a Material 3 `Text`; longer text, which
 * a model can send up to the core's program size limit, is [LongText], so
 * laying it out never holds the main thread. [oneLine] puts a Material `Text`
 * on one line cut with an ellipsis (a Tag's label, as upstream's); a longer
 * text still wraps, since one line that long would be laid out on the main
 * thread.
 *
 * A text that grows past [longTextFrom] while it streams keeps showing its
 * last short form until its first long layout is ready, so it is never blank
 * in between.
 */
@Composable
internal fun OpenUIText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    oneLine: Boolean = false,
) {
    // The last text drawn short, read only here: not state, nothing recomposes on it.
    val lastShort = remember { arrayOfNulls<String>(1) }
    if (text.length <= longTextFrom) {
        lastShort[0] = text
        // The font it resolves to, read here: a font that loads late (async or
        // downloadable) makes a new text node, so the container it is in
        // measures it again, at its new width. Compose's text node lays itself
        // out again in the new font, but its container, which asked its
        // minimum width before the font loaded, is not told.
        val resolver = LocalFontFamilyResolver.current
        val weight = style.fontWeight ?: FontWeight.Normal
        val fontStyle = style.fontStyle ?: FontStyle.Normal
        val font = remember(resolver, style.fontFamily, weight, fontStyle) { resolver.resolve(style.fontFamily, weight, fontStyle) }
        key(font.value) { ShortText(text, style, modifier, color, oneLine) }
    } else {
        // A long text lays itself out at the width it is given, its minimum found on its worker.
        LongText(text, style, modifier.layoutId(ItemKind.Text), color, lastShort[0])
    }
}

/** A text of [longTextFrom] units or fewer: Material 3's `Text`. */
@Composable
private fun ShortText(text: String, style: TextStyle, modifier: Modifier, color: Color, oneLine: Boolean) {
    if (oneLine) {
        // Its intrinsic sizes capped at what Constraints hold (Fit.kt), right after the caller's modifier.
        Text(text, modifier.fitIntrinsics(), color = color, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    } else {
        // This library's own text (ItemKind.Text), which a container may
        // ask its minimum width; inside the caller's modifier, so a layout
        // id the caller sets still holds. Its intrinsic sizes are capped at what
        // Constraints hold (Fit.kt), right after the caller's modifier.
        Text(text, modifier.fitIntrinsics().layoutId(ItemKind.Text), color = color, style = style)
    }
}

/**
 * The most UTF-16 units one piece of a [LongText] holds. Android's text
 * layout takes time growing with the square of a paragraph's longest stretch
 * with no place to break (one word of 1,048,556 letters took 105 s to lay out
 * on the arm64 emulator, on a worker; a million letters in words, 137 ms),
 * and holds every paragraph's measurement until it is done (400,000 empty
 * lines ran a 192 MB heap out of memory). A long text is laid out in pieces
 * of at most this many units, so neither grows with the text.
 */
internal const val pieceUnits: Int = 2048

/**
 * Where [text] is cut into pieces of at most [pieceUnits] units, as the
 * start of each piece. A piece ends at the last line break within its
 * reach (a break just past its last unit counts), which is left out, `\r\n`
 * whole (pieces are drawn one under another, so the break is kept); with
 * none, after the last whitespace that ends a character (a space before a
 * combining mark doesn't); with none, at the last character boundary, so no
 * character is split (a single character longer than a piece is cut between
 * code points). Only a cut at whitespace or a character boundary starts a
 * line where wrapping might not have; no text is left out. The last piece
 * runs to the end, and is empty when the text ends with a line break, as the
 * empty last line is.
 */
internal fun pieceStarts(text: String): IntArray {
    val starts = ArrayList<Int>()
    var characters: BreakIterator? = null
    fun characters(): BreakIterator = characters ?: BreakIterator.getCharacterInstance().also {
        it.setText(text)
        characters = it
    }
    var start = 0
    while (true) {
        starts.add(start)
        if (text.length - start <= pieceUnits) break
        val reach = start + pieceUnits
        var next = -1
        // A break at reach itself leaves a full piece before it.
        for (i in reach downTo start) {
            if (text[i].code == '\n'.code) {
                next = i + 1
                break
            }
        }
        if (next < 0) {
            for (i in reach - 1 downTo start) {
                if (Character.isWhitespace(text[i].code) && characters().isBoundary(i + 1)) {
                    next = i + 1
                    break
                }
            }
        }
        if (next < 0) {
            next = characters().preceding(reach + 1)
            // One character longer than a piece (a letter with thousands of
            // combining marks): cut it between code points.
            if (next <= start) next = if (Character.isHighSurrogate(text[reach - 1])) reach - 1 else reach
        }
        start = next
    }
    return starts.toIntArray()
}

/** The line break left out after piece [index] of [text], given [starts]: none, `\n` or `\r\n`. */
private fun removedBreak(text: String, starts: IntArray, index: Int): String {
    if (index == starts.size - 1) return ""
    val next = starts[index + 1]
    if (text[next - 1].code != '\n'.code) return ""
    return if (next - 2 >= starts[index] && text[next - 2].code == '\r'.code) "\r\n" else "\n"
}

/** The end of piece [index] of [text], given [starts]: a cut at a line break leaves the break out. */
private fun pieceEnd(text: String, starts: IntArray, index: Int): Int {
    if (index == starts.size - 1) return text.length
    return starts[index + 1] - removedBreak(text, starts, index).length
}

/**
 * The direction of the paragraph of [text] that starts at [from] (up to the
 * next line break, as `StaticLayout` splits paragraphs): its first strong
 * character's, skipping what is inside an isolate (LRI, RLI or FSI up to its
 * matching PDI, or to the paragraph's end when none matches), as Unicode's
 * rule P2 says; or [rtlDefault]'s when it has none. Decided by the same
 * first-strong heuristic each piece is laid out with, so a piece laid out
 * with this direction's mark agrees with the paragraph laid out whole.
 */
internal fun paragraphRtl(text: String, from: Int, rtlDefault: Boolean): Boolean {
    var end = from
    while (end < text.length && text[end].code != '\n'.code) end++
    val heuristic = if (rtlDefault) TextDirectionHeuristics.FIRSTSTRONG_RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR
    return heuristic.isRtl(text, from, end - from)
}

/**
 * One piece of a long text laid out: its [text] (the source's units, from
 * [start]), the invisible [mark] laid out before it to give a paragraph cut
 * across pieces its own direction, the line break left out after it, where
 * it starts in the whole, its layout, and its minimum width ([minWidthOf]).
 * When Android could not lay the piece out, [failed] is true and [layout]
 * says so in words, in its place.
 */
internal class Piece(
    val text: String,
    val mark: String,
    val removedBreak: String,
    val top: Int,
    val layout: StaticLayout,
    val failed: Boolean,
    val minWidth: Float,
)

/**
 * What the tests watch: each layout made, the thread it was made on and its
 * pieces; a fault to plant in one piece's layout; and a call made on the
 * worker before each layout starts, to hold one back. Not public API.
 */
internal object LongTextProbe {
    @Volatile var laidOut: ((thread: Thread, pieces: List<Piece>) -> Unit)? = null
    @Volatile var fault: ((piece: String) -> Boolean)? = null
    @Volatile var beforeLayout: (() -> Unit)? = null
    /** Called on the worker before a long text's minimum width is worked out, to hold it back. */
    @Volatile var beforeMinimum: (() -> Unit)? = null
    /** Called on the main thread when a long text's minimum width is found, with the width it was then given. */
    @Volatile var minFound: ((min: Int, given: Int) -> Unit)? = null
}

/** A long text laid out at [width], piece by piece, on a worker; the paint it draws with; and its [minWidth]. */
private class Prepared(
    val text: String,
    val width: Int,
    val typesetting: Typesetting,
    val pieces: List<Piece>,
    val height: Int,
    val paint: TextPaint,
    val minWidth: Int,
)

/** What a layout depends on, other than the width and the colour: a new one is made when it changes. */
internal data class Typesetting(
    val typeface: Typeface,
    val sizePx: Float,
    val lineHeightPx: Int,
    val letterSpacingEm: Float,
    val rtl: Boolean,
) {
    /** The part of it a long text's minimum width depends on ([MinInputs]). */
    val minInputs: MinInputs get() = MinInputs(typeface, sizePx, letterSpacingEm)
}

/**
 * What a long text's minimum width depends on, and nothing else: the paint
 * it is measured with ([paintOf]: typeface, size in pixels, letter spacing).
 * Not the line height or the direction, which place lines but change no
 * run's width. OwnMin keys a minimum its worker found by this (#442).
 */
internal data class MinInputs(val typeface: Typeface, val sizePx: Float, val letterSpacingEm: Float)

/**
 * What a long text in [style] is laid out with, at [density], in
 * [typeface] (the style's font as resolved now, or the platform's default
 * when it has not loaded), in direction [rtl]. The long text and OwnMin
 * both work it out with this, so a minimum the worker found is used only
 * for the typesetting it was found in.
 */
internal fun typesettingOf(style: TextStyle, density: Density, typeface: Typeface, rtl: Boolean): Typesetting {
    val sizePx = fontSizePx(style.fontSize, density)
    return Typesetting(
        typeface,
        sizePx,
        lineHeightPx(style.lineHeight, sizePx, density),
        letterSpacingEm(style.letterSpacing, sizePx, density),
        rtl,
    )
}

/** The typeface a long text draws [resolved] (the resolver's answer for its font) with: the font once loaded, else the platform's default in its weight and style. */
internal fun typefaceOf(resolved: Any?, weight: FontWeight, fontStyle: FontStyle): Typeface =
    resolved as? Typeface ?: Typeface.create(Typeface.DEFAULT, weight.weight, fontStyle == FontStyle.Italic)

/**
 * A text's font size in pixels, as Compose's own text resolves it: in sp at
 * the density, in em as a multiple of the size a new text paint starts with
 * (Compose's paragraph multiplies its paint's size by it, with nothing set
 * before), and 14 sp when unspecified (Compose's default). Only an sp size
 * converts to pixels through the density; an em size passed to `toPx`
 * throws.
 */
internal fun fontSizePx(size: TextUnit, density: Density): Float = when (size.type) {
    TextUnitType.Sp -> with(density) { size.toPx() }
    TextUnitType.Em -> TextPaint().textSize * size.value
    else -> with(density) { 14.sp.toPx() }
}

/** A line height in whole pixels, rounded up as Compose's line height span rounds it: sp at the density, em of [sizePx]; 0 when unspecified. */
internal fun lineHeightPx(lineHeight: TextUnit, sizePx: Float, density: Density): Int = when (lineHeight.type) {
    TextUnitType.Sp -> ceil(with(density) { lineHeight.toPx() }).toInt()
    TextUnitType.Em -> ceil(lineHeight.value * sizePx).toInt()
    else -> 0
}

/** Letter spacing in em, as Android's paint takes it: sp converted at the density and divided by [sizePx]; 0 when unspecified. */
internal fun letterSpacingEm(spacing: TextUnit, sizePx: Float, density: Density): Float = when (spacing.type) {
    TextUnitType.Em -> spacing.value
    TextUnitType.Sp -> if (sizePx > 0f) with(density) { spacing.toPx() } / sizePx else 0f
    else -> 0f
}

/**
 * Text too long to lay out on the main thread in one go. It is cut into
 * pieces ([pieceStarts]), each laid out by Android's `StaticLayout` on a
 * worker for exactly the width the text is given. Its minimum width (its
 * widest run with no place to break, as CSS's min-content) is found on the
 * same worker first and told to its container, which gives it at least that
 * (behind an app's wrapper too, [OwnMin]); given less all the same (a
 * wrapper's own width), its lines break inside words, inside its box, never
 * past it. One layout at a time per text and the
 * newest wanted (one no longer wanted stops at its next piece). A piece that
 * hasn't changed since the last layout is reused, so a text that grows while
 * streaming lays out only its end again. Until the first layout is ready,
 * [placeholder] (the text's last short form, if it had one) is drawn as a
 * Material `Text`; after that the last layout is shown until the next is
 * ready, so a growing text is never blank. Only the lines in view in the
 * window are drawn; the layout is of the whole text, so nothing is cut.
 * TalkBack is given the text drawn, and, when it scrolls itself, its scroll
 * in the same frame.
 */
@Composable
private fun LongText(text: String, style: TextStyle, modifier: Modifier, color: Color, placeholder: String?) {
    val density = LocalDensity.current
    val resolver = LocalFontFamilyResolver.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val drawColor = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
    val weight = style.fontWeight ?: FontWeight.Normal
    val fontStyle = style.fontStyle ?: FontStyle.Normal
    // Read in composition, so a font that loads later (downloadable, or
    // resolved asynchronously) recomposes this and lays the text out again.
    val resolved = remember(resolver, style.fontFamily, weight, fontStyle) {
        resolver.resolve(style.fontFamily, weight, fontStyle)
    }
    val typesetting = typesettingOf(style, density, typefaceOf(resolved.value, weight, fontStyle), rtl)
    val window = LocalWindowInfo.current.containerSize

    // A lane of its own: a layout waits for the one before it, and one
    // superseded while it waits never starts.
    val lane = remember { Dispatchers.Default.limitedParallelism(1) }
    var prepared by remember { mutableStateOf<Prepared?>(null) }
    // The width the text is given, -1 until measured: a new one starts a layout.
    var wanted by remember { mutableIntStateOf(-1) }
    // Whether its height is unbounded (a scrolling column, a lazy list's item).
    var unbounded by remember { mutableStateOf(false) }
    // The part of the node in view in the window, in its own coordinates.
    var inView by remember { mutableStateOf(Rect.Zero) }
    // How far the text has scrolled within the node, when it is drawn in a
    // view that scrolls itself; the most it can; and that view's height.
    var scrolled by remember { mutableFloatStateOf(0f) }
    var scrollRange by remember { mutableFloatStateOf(0f) }

    // Its minimum width as its worker found it, for this text and typesetting;
    // a container asks it ([minIntrinsicWidth]) and so does OwnMin behind a
    // wrapper. Nothing measures the text on the main thread.
    var found by remember { mutableStateOf<FoundMin?>(null) }
    // The last minimum its worker found for each set of inputs the width
    // depends on, for this text: a change back to inputs seen before (font
    // A, then B laid out, then A) answers A's while the worker is held (#442).
    val known = remember { KnownMins() }
    val ownMin = LocalOwnMin.current
    // OwnMin holds this text's minimum and placeholder while it is drawn,
    // and lets them go when it is not (a new text, or gone from the screen).
    // By the text's identity, as OwnMin keys it.
    DisposableEffect(ownMin, SameText(text)) {
        ownMin?.holdLong(text, placeholder)
        onDispose { ownMin?.releaseLong(text) }
    }
    val memo = remember { PieceMemo() }

    LaunchedEffect(text, wanted, typesetting) {
        if (wanted < 0) return@LaunchedEffect
        val given = wanted
        val before = prepared
        val mins = withContext(lane) { pieceMins(text, typesetting, before, memo) }
        // Published first: a container that gave less gives it at least this
        // in its next measure, a new width, which cancels this layout.
        known.put(text, typesetting.minInputs, mins.minWidth)
        if (found?.text !== text || found?.typesetting != typesetting || found?.min != mins.minWidth) {
            found = FoundMin(text, typesetting, mins.minWidth)
        }
        ownMin?.publishLong(text, typesetting, mins.minWidth)
        LongTextProbe.minFound?.invoke(mins.minWidth, given)
        if (given < mins.minWidth) withTimeoutOrNull(widerWidthWaitMs) { awaitCancellation() }
        prepared = withContext(lane) { layoutOf(text, given, typesetting, before, mins) }
    }

    val scrolling = rememberScrollableState { delta ->
        val old = scrolled
        scrolled = (old - delta).coerceIn(0f, scrollRange)
        old - scrolled
    }
    // Read here, so the semantics and the scrolling follow when they change;
    // whether it scrolls itself is decided from the layout, as the measure
    // decides it, so TalkBack's scroll comes in the frame its text does.
    val shown = prepared
    val scrollsItself = shown != null && unbounded && shown.height > tallestInline
    Layout(
        modifier = modifier
            .semantics {
                if (shown != null) this.text = AnnotatedString(shown.text)
                if (scrollsItself) {
                    verticalScrollAxisRange = ScrollAxisRange(value = { scrolled }, maxValue = { scrollRange })
                    scrollBy { _, y ->
                        val old = scrolled
                        scrolled = (old + y).coerceIn(0f, scrollRange)
                        scrolled != old
                    }
                }
            }
            .scrollable(scrolling, Orientation.Vertical, enabled = scrollsItself)
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                inView = if (bounds.isEmpty) {
                    Rect.Zero
                } else {
                    Rect(coordinates.windowToLocal(bounds.topLeft), coordinates.windowToLocal(bounds.bottomRight))
                }
            }
            // Its own layer, so the canvas it draws on reports its own bounds
            // as the clip: `Layout.draw` draws only the lines that clip
            // reaches, and an ancestor's layer that doesn't clip (an app's
            // `Modifier.offset`) can hold this text outside its own bounds,
            // where Android draws it but every line would be skipped. A
            // display list only: `ModulateAlpha` never renders the layer
            // offscreen, so no buffer the size of the text (up to 262,142 px
            // tall in a column) is allocated, whatever its height.
            .graphicsLayer { compositingStrategy = CompositingStrategy.ModulateAlpha }
            .drawBehind {
                val layout = prepared ?: return@drawBehind
                val view = inView
                if (view.height <= 0f) return@drawBehind
                // Half a view more each way, so a scroll has the next lines
                // drawn before the next position is known.
                val margin = view.height / 2
                val top = view.top - margin + scrolled
                val bottom = view.bottom + margin + scrolled
                val ink = drawColor.toArgb()
                // The lines are as wide as the layout, which is the width the
                // node was given; but a layout made for an earlier, wider
                // width is still the one drawn while the worker makes the
                // new one (the box shrank), so the drawing is clipped to the
                // box itself: its old lines never reach past it.
                val dx = if (layout.typesetting.rtl) size.width - layout.width else 0f
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    native.save()
                    native.clipRect(0f, 0f, size.width, size.height)
                    var index = firstPieceAt(layout.pieces, top)
                    while (index < layout.pieces.size && layout.pieces[index].top < bottom) {
                        val piece = layout.pieces[index]
                        // Each piece's own paint: a piece kept from an
                        // earlier layout draws with that layout's paint.
                        piece.layout.paint.color = ink
                        native.save()
                        native.translate(dx, piece.top - scrolled)
                        // Draws only the lines the clip reaches.
                        native.clipRect(0f, top - piece.top, layout.width.toFloat(), bottom - piece.top)
                        piece.layout.draw(native)
                        native.restore()
                        index++
                    }
                    native.restore()
                }
            },
        content = {
            // Its last short form, until the first layout is ready.
            if (shown == null && placeholder != null) Text(placeholder, color = color, style = style)
        },
        measurePolicy = object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val w = if (constraints.hasBoundedWidth) constraints.maxWidth else window.width
                // The width a layout is wanted for: a new one starts it.
                if (w != wanted) wanted = w
                val isUnbounded = !constraints.hasBoundedHeight
                if (isUnbounded != unbounded) unbounded = isUnbounded
                val current = prepared
                if (current == null && measurables.isNotEmpty()) {
                    val short = measurables[0].measure(constraints)
                    return layout(short.width, short.height) { short.place(0, 0) }
                }
                // Before its first layout, with no short form to show: a
                // height worked out from its length and width alone (O(1)),
                // only so what is below it is placed near where it will be;
                // nothing is drawn until the layout is ready, and then what is
                // below may move once (README).
                val total = current?.height ?: estimatedHeight(text.length, w, typesetting)
                val tooTall = isUnbounded && total > tallestInline
                val height = if (tooTall) window.height.coerceIn(1, tallestInline) else constraints.constrainHeight(total)
                val range = if (tooTall) (total - height).toFloat() else 0f
                val width = if (constraints.hasBoundedWidth) w else maxOf(w, current?.width ?: 0)
                return layout(width, height) {
                    if (range != scrollRange) {
                        scrollRange = range
                        scrolled = scrolled.coerceIn(0f, range)
                    }
                }
            }

            // Asked by a container before it gives the text a width: the
            // layout's, never a measure (which would start a layout).
            override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
                // Its worker's answer for this text; else its last answer for
                // this text in the inputs its width depends on now (the line
                // height changed, or a font switched back); else the last
                // layout's (a text that grew keeps its last minimum until the
                // new one is found); else its short form's.
                // Each capped at what Constraints hold (Fit.kt): Compose may build them from it.
                fitIntrinsicWidth(
                    found?.takeIf { it.text === text && it.typesetting == typesetting }?.min
                        ?: known[text, typesetting.minInputs]
                        ?: prepared?.minWidth
                        ?: measurables.firstOrNull()?.minIntrinsicWidth(height) ?: 0,
                    height,
                )

            override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int =
                fitIntrinsicWidth(prepared?.width ?: measurables.firstOrNull()?.maxIntrinsicWidth(height) ?: 0, height)

            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                fitIntrinsicHeight(prepared?.height ?: measurables.firstOrNull()?.minIntrinsicHeight(width) ?: 0, width)

            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                fitIntrinsicHeight(prepared?.height ?: measurables.firstOrNull()?.maxIntrinsicHeight(width) ?: 0, width)
        },
    )
}

/** The first piece that reaches below [y]. */
private fun firstPieceAt(pieces: List<Piece>, y: Float): Int {
    var low = 0
    var high = pieces.size - 1
    var found = pieces.size
    while (low <= high) {
        val mid = (low + high) ushr 1
        val piece = pieces[mid]
        if (piece.top + piece.layout.height > y) {
            found = mid
            high = mid - 1
        } else {
            low = mid + 1
        }
    }
    return found
}

/**
 * The minimum width of [text] in [paint], as CSS's min-content: the widest
 * run between two places a line may break (ICU's line breaking, which
 * Android's own uses), without the spaces that end it, which hang. One pass
 * over the text, measuring each run once.
 */
internal fun minWidthOf(text: String, paint: TextPaint): Float {
    val breaks = android.icu.text.BreakIterator.getLineInstance(paint.textLocale)
    breaks.setText(text)
    var widest = 0f
    var start = breaks.first()
    var end = breaks.next()
    while (end != android.icu.text.BreakIterator.DONE) {
        var last = end
        while (last > start && Character.isWhitespace(text[last - 1].code)) last--
        if (last > start) widest = maxOf(widest, android.text.Layout.getDesiredWidth(text, start, last, paint))
        start = end
        end = breaks.next()
    }
    return widest
}

/** A text, equal to another only when it is the same string object: a key by identity, as OwnMin's. */
private class SameText(val text: String) {
    override fun equals(other: Any?): Boolean = other is SameText && other.text === text
    override fun hashCode(): Int = System.identityHashCode(text)
}

/** A long text's minimum width as its worker found it, for one text and typesetting. */
private class FoundMin(val text: String, val typesetting: Typesetting, val min: Int)

/**
 * The last minimum width a long text's worker found for each [MinInputs],
 * for one text (by identity): a new text starts it again. One entry per
 * distinct font, size and spacing the text was drawn in. Used on the main
 * thread only.
 */
private class KnownMins {
    private var text: String? = null
    private val mins = HashMap<MinInputs, Int>()

    fun put(text: String, inputs: MinInputs, min: Int) {
        if (this.text !== text) {
            this.text = text
            mins.clear()
        }
        mins[inputs] = min
    }

    operator fun get(text: String, inputs: MinInputs): Int? = if (this.text === text) mins[inputs] else null
}

/**
 * How long a long text given less than its minimum width waits for a wider
 * one before it lays out at the width it was given: its container, told the
 * minimum, gives it that in its next measure, which cancels the wait. Given
 * less by a layout that is not the library's (a wrapper's fixed width), it
 * lays out inside that width, breaking inside words.
 */
private const val widerWidthWaitMs = 100L

/** A long text's pieces, their texts and minimum widths, and the text's minimum width (the widest). */
private class PieceMins(val text: String, val typesetting: Typesetting, val starts: IntArray, val texts: Array<String>, val mins: FloatArray) {
    val minWidth: Int = ceil(mins.maxOrNull() ?: 0f).toInt()
}

/** The last [PieceMins] worked out for a long text, kept so a new width does not work them out again. Used on its lane only. */
private class PieceMemo {
    var last: PieceMins? = null
}

/** The paint a long text is laid out and measured with. */
private fun paintOf(typesetting: Typesetting): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = typesetting.sizePx
    typeface = typesetting.typeface
    letterSpacing = typesetting.letterSpacingEm
}

/**
 * [text]'s pieces and each piece's minimum width, on the calling thread (a
 * worker): [memo]'s when it is of the same text and typesetting, otherwise
 * [before]'s for a piece with the same text and typesetting, otherwise
 * measured ([minWidthOf]). Stops, by throwing, once its coroutine is cancelled.
 */
private suspend fun pieceMins(text: String, typesetting: Typesetting, before: Prepared?, memo: PieceMemo): PieceMins {
    memo.last?.takeIf { it.text === text && it.typesetting == typesetting }?.let { return it }
    LongTextProbe.beforeMinimum?.invoke()
    val paint = paintOf(typesetting)
    val sameType = before?.takeIf { it.typesetting == typesetting }?.pieces
    val starts = pieceStarts(text)
    val texts = Array(starts.size) { text.substring(starts[it], pieceEnd(text, starts, it)) }
    val mins = FloatArray(starts.size)
    for (index in starts.indices) {
        coroutineContext.ensureActive()
        mins[index] = sameType?.getOrNull(index)?.takeIf { it.text == texts[index] }?.minWidth ?: minWidthOf(texts[index], paint)
    }
    return PieceMins(text, typesetting, starts, texts, mins).also { memo.last = it }
}

/**
 * The height a long text of [length] units laid out at [width] is guessed
 * to be before its layout is ready: its lines at half an em a unit, at its
 * line height. O(1); the layout's own height replaces it.
 */
internal fun estimatedHeight(length: Int, width: Int, typesetting: Typesetting): Int {
    val lineHeight = if (typesetting.lineHeightPx > 0) typesetting.lineHeightPx.toLong() else ceil(typesetting.sizePx * 1.2f).toLong()
    val perLine = maxOf(1L, (width.coerceAtLeast(1) / maxOf(1f, typesetting.sizePx * 0.5f)).toLong())
    val lines = (length + perLine - 1) / perLine
    return (lines * lineHeight).coerceIn(0L, largestLayout.toLong()).toInt()
}

/**
 * [text] laid out at exactly the width it is [given] (at least 1 px): given
 * less than its minimum width, its lines break inside words, inside its box,
 * never past it. Piece by piece, on the calling thread (a worker), with the
 * pieces and minimums [mins] holds, reusing [before]'s layout of a piece with
 * the same text, mark, width and typesetting. A paragraph cut
 * across pieces is laid out in its own direction in every piece
 * ([paragraphRtl]). A piece Android fails to lay out is shown as a line
 * saying so, in its place, and the rest is drawn. Stops, by throwing, at the
 * next piece once its coroutine is cancelled.
 */
private suspend fun layoutOf(text: String, given: Int, typesetting: Typesetting, before: Prepared?, pieceMins: PieceMins): Prepared {
    LongTextProbe.beforeLayout?.invoke()
    val thread = Thread.currentThread()
    val paint = paintOf(typesetting)
    val starts = pieceMins.starts
    val texts = pieceMins.texts
    val mins = pieceMins.mins
    val minWidth = pieceMins.minWidth
    val width = maxOf(given, 1)
    val reusable = before?.takeIf { it.width == width && it.typesetting == typesetting }?.pieces
    val pieces = ArrayList<Piece>(starts.size)
    var top = 0
    var paragraphStart = 0
    var paragraphRtl: Boolean? = null
    for (index in starts.indices) {
        coroutineContext.ensureActive()
        val start = starts[index]
        val end = pieceEnd(text, starts, index)
        val removed = removedBreak(text, starts, index)
        // The piece's first paragraph is cut when it began in an earlier
        // piece or runs on into the next.
        val continues = paragraphStart < start
        val lastBreak = lastBreakIn(text, start, end)
        val runsOn = removed.isEmpty() && index < starts.size - 1 && lastBreak < 0
        val mark = if (continues || runsOn) {
            val rtl = paragraphRtl ?: paragraphRtl(text, paragraphStart, typesetting.rtl).also { paragraphRtl = it }
            if (rtl) "‏" else "‎"
        } else {
            ""
        }
        val piece = texts[index]
        val kept = reusable?.getOrNull(index)?.takeIf { it.text == piece && it.mark == mark && !it.failed }
        val laid = kept?.let { Piece(piece, mark, removed, top, it.layout, false, mins[index]) } ?: try {
            if (LongTextProbe.fault?.invoke(piece) == true) throw IllegalStateException("planted")
            Piece(piece, mark, removed, top, pieceLayout(mark + piece, width, typesetting, paint), false, mins[index])
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val words = "[${piece.length} characters here could not be laid out: ${e.javaClass.simpleName}]"
            Piece(piece, mark, removed, top, pieceLayout(words, width, typesetting, paint), true, mins[index])
        }
        pieces.add(laid)
        top += laid.layout.height
        // The paragraph the next piece starts in.
        if (removed.isNotEmpty()) {
            paragraphStart = starts.getOrElse(index + 1) { text.length }
            paragraphRtl = null
        } else if (lastBreak >= 0) {
            paragraphStart = lastBreak + 1
            paragraphRtl = null
        }
    }
    coroutineContext.ensureActive()
    LongTextProbe.laidOut?.invoke(thread, pieces)
    return Prepared(text, width, typesetting, pieces, top, paint, minWidth)
}

/** The last line break in [text] from [start] up to [end], or -1; looks no further, so each piece costs its own length. */
private fun lastBreakIn(text: String, start: Int, end: Int): Int {
    for (i in end - 1 downTo start) if (text[i].code == '\n'.code) return i
    return -1
}

private fun pieceLayout(text: String, width: Int, typesetting: Typesetting, paint: TextPaint): StaticLayout {
    val source: CharSequence = if (typesetting.lineHeightPx > 0) {
        SpannableString(text).apply {
            setSpan(LineHeightSpan.Standard(typesetting.lineHeightPx), 0, length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
    } else {
        text
    }
    return StaticLayout.Builder.obtain(source, 0, source.length, paint, width)
        .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
        .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
        .setIncludePad(false)
        .setUseLineSpacingFromFallbacks(true)
        .setTextDirection(if (typesetting.rtl) TextDirectionHeuristics.FIRSTSTRONG_RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
        .build()
}
