package dev.openui.compose

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import java.text.BreakIterator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.boundsInWindow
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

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
 * laying it out never holds the main thread.
 */
@Composable
internal fun OpenUIText(text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    if (text.length <= longTextFrom) {
        Text(text, modifier, color = color, style = style)
    } else {
        LongText(text, style, modifier, color)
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
 * The direction of the paragraph of [text] that starts at [from]: its first
 * strong character's, as Android and Unicode decide a paragraph's (rule
 * P2), or [rtlDefault]'s when it has none before its end.
 */
private fun paragraphRtl(text: String, from: Int, rtlDefault: Boolean): Boolean {
    var i = from
    while (i < text.length) {
        val c = text.codePointAt(i)
        if (c == '\n'.code) break
        when (Character.getDirectionality(c)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
        }
        i += Character.charCount(c)
    }
    return rtlDefault
}

/**
 * One piece of a long text laid out: its [text] (the source's units, from
 * [start]), the invisible [mark] laid out before it to give a paragraph cut
 * across pieces its own direction, the line break left out after it, where
 * it starts in the whole, and its layout. When Android could not lay the
 * piece out, [failed] is true and [layout] says so in words, in its place.
 */
internal class Piece(
    val text: String,
    val mark: String,
    val removedBreak: String,
    val top: Int,
    val layout: StaticLayout,
    val failed: Boolean,
)

/**
 * What the tests watch: each layout made, the thread it was made on and its
 * pieces; and a fault to plant in one piece's layout. Not public API.
 */
internal object LongTextProbe {
    @Volatile var laidOut: ((thread: Thread, pieces: List<Piece>) -> Unit)? = null
    @Volatile var fault: ((piece: String) -> Boolean)? = null
}

/** A long text laid out at [width], piece by piece, on a worker; and the paint it draws with. */
private class Prepared(
    val text: String,
    val width: Int,
    val typesetting: Typesetting,
    val pieces: List<Piece>,
    val height: Int,
    val paint: TextPaint,
)

/** What a layout depends on, other than the width and the colour: a new one is made when it changes. */
private data class Typesetting(
    val typeface: Typeface,
    val sizePx: Float,
    val lineHeightPx: Int,
    val letterSpacingEm: Float,
    val rtl: Boolean,
)

/**
 * Text too long to lay out on the main thread in one go. It is cut into
 * pieces ([pieceStarts]), each laid out by Android's `StaticLayout` on a
 * worker for the width the text is given, one layout at a time per text and
 * the newest wanted (one no longer wanted stops at its next piece). A piece
 * that hasn't changed since the last layout at the same width is reused, so
 * a text that grows while streaming lays out only its end again. Until the
 * first layout is ready nothing is drawn; after that the last layout is
 * shown until the next is ready, so a growing text is never blank. Only the
 * lines in view in the window are drawn; the layout is of the whole text, so
 * nothing is cut. TalkBack is given the text drawn.
 */
@Composable
private fun LongText(text: String, style: TextStyle, modifier: Modifier, color: Color) {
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
    val typeface = resolved.value as? Typeface
        ?: Typeface.create(Typeface.DEFAULT, weight.weight, fontStyle == FontStyle.Italic)
    val fontSize = style.fontSize.takeIf(TextUnit::isSpecified) ?: 14.sp
    val sizePx = with(density) { fontSize.toPx() }
    val lineHeightPx = when (style.lineHeight.type) {
        TextUnitType.Sp -> with(density) { style.lineHeight.toPx() }.toInt()
        TextUnitType.Em -> (style.lineHeight.value * sizePx).toInt()
        else -> 0
    }
    val letterSpacingEm = when (style.letterSpacing.type) {
        TextUnitType.Em -> style.letterSpacing.value
        TextUnitType.Sp -> with(density) { style.letterSpacing.toPx() } / sizePx
        else -> 0f
    }
    val typesetting = Typesetting(typeface, sizePx, lineHeightPx, letterSpacingEm, rtl)
    val window = LocalWindowInfo.current.containerSize

    // A lane of its own: a layout waits for the one before it, and one
    // superseded while it waits never starts.
    val lane = remember { Dispatchers.Default.limitedParallelism(1) }
    var prepared by remember { mutableStateOf<Prepared?>(null) }
    var width by remember { mutableIntStateOf(-1) }
    // The part of the node in view in the window, in its own coordinates.
    var inView by remember { mutableStateOf(Rect.Zero) }
    // How far the text has scrolled within the node, when it is drawn in a
    // view that scrolls itself; the most it can; and that view's height.
    var scrolled by remember { mutableFloatStateOf(0f) }
    var scrollRange by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(text, width, typesetting) {
        if (width <= 0) return@LaunchedEffect
        val wanted = width
        val before = prepared
        prepared = withContext(lane) { layoutOf(text, wanted, typesetting, before) }
    }

    val scrolling = rememberScrollableState { delta ->
        val old = scrolled
        scrolled = (old - delta).coerceIn(0f, scrollRange)
        old - scrolled
    }
    // Read here, so the semantics and the scrolling follow when they change.
    val shown = prepared
    val scrollsItself = scrollRange > 0f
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
            .clipToBounds()
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInWindow()
                inView = if (bounds.isEmpty) {
                    Rect.Zero
                } else {
                    Rect(coordinates.windowToLocal(bounds.topLeft), coordinates.windowToLocal(bounds.bottomRight))
                }
            }
            .drawBehind {
                val layout = prepared ?: return@drawBehind
                val view = inView
                if (view.isEmpty) return@drawBehind
                // Half a view more each way, so a scroll has the next lines
                // drawn before the next position is known.
                val margin = view.height / 2
                val top = view.top - margin + scrolled
                val bottom = view.bottom + margin + scrolled
                val ink = drawColor.toArgb()
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    var index = firstPieceAt(layout.pieces, top)
                    while (index < layout.pieces.size && layout.pieces[index].top < bottom) {
                        val piece = layout.pieces[index]
                        // Each piece's own paint: a piece kept from an
                        // earlier layout draws with that layout's paint.
                        piece.layout.paint.color = ink
                        native.save()
                        native.translate(0f, piece.top - scrolled)
                        // Draws only the lines the clip reaches.
                        native.clipRect(0f, top - piece.top, size.width, bottom - piece.top)
                        piece.layout.draw(native)
                        native.restore()
                        index++
                    }
                }
            },
        content = {},
        measurePolicy = MeasurePolicy { _, constraints ->
            val w = if (constraints.hasBoundedWidth) constraints.maxWidth else window.width
            // The width a layout is wanted for: a new one starts it.
            if (w != width) width = w
            val total = prepared?.height ?: 0
            val tooTall = !constraints.hasBoundedHeight && total > tallestInline
            val height = if (tooTall) window.height.coerceIn(1, tallestInline) else constraints.constrainHeight(total)
            val range = if (tooTall) (total - height).toFloat() else 0f
            if (range != scrollRange) {
                scrollRange = range
                scrolled = scrolled.coerceIn(0f, range)
            }
            layout(w, height) {}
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
 * [text] laid out at [width], piece by piece, on the calling thread (a
 * worker), reusing [before]'s layout of a piece with the same text, mark,
 * width and typesetting. A paragraph cut across pieces is laid out in its
 * own direction in every piece ([paragraphRtl]). A piece Android fails to lay
 * out is shown as a line saying so, in its place, and the rest is drawn.
 * Stops, by throwing, at the next piece once its coroutine is cancelled.
 */
private suspend fun layoutOf(text: String, width: Int, typesetting: Typesetting, before: Prepared?): Prepared {
    val thread = Thread.currentThread()
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = typesetting.sizePx
        typeface = typesetting.typeface
        letterSpacing = typesetting.letterSpacingEm
    }
    val reusable = before?.takeIf { it.width == width && it.typesetting == typesetting }?.pieces
    val starts = pieceStarts(text)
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
            if (rtl) "\u200F" else "\u200E"
        } else {
            ""
        }
        val piece = text.substring(start, end)
        val kept = reusable?.getOrNull(index)?.takeIf { it.text == piece && it.mark == mark && !it.failed }
        val laid = kept?.let { Piece(piece, mark, removed, top, it.layout, false) } ?: try {
            if (LongTextProbe.fault?.invoke(piece) == true) throw IllegalStateException("planted")
            Piece(piece, mark, removed, top, pieceLayout(mark + piece, width, typesetting, paint), false)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val words = "[${piece.length} characters here could not be laid out: ${e.javaClass.simpleName}]"
            Piece(piece, mark, removed, top, pieceLayout(words, width, typesetting, paint), true)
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
    return Prepared(text, width, typesetting, pieces, top, paint)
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
