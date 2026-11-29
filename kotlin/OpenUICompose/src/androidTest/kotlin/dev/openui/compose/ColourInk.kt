package dev.openui.compose

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import kotlin.math.ceil
import kotlin.math.sqrt

/*
 * Ink of an expected colour, read from pixels.
 *
 * Text is drawn in one colour over one surface, and an antialiased pixel at
 * its edge is a blend of the two: it lies on the straight line, in RGB, from
 * the surface's colour to the text's. A pixel counts as the text's ink when
 * it lies on that line (off it by at most [LINE_TOLERANCE]) and at least
 * [INK_SHARE] of the way from the surface to the colour (and not past the
 * colour by more than [PAST_COLOUR]). Text in another colour blends along
 * another line, so it does not count however dark it is; a ball around the
 * pure colour is not used, since a small glyph at 160 dpi has few pixels at
 * its pure colour.
 *
 * The colours are the scheme's the test composes with, never written out.
 *
 * Where: each glyph's own box, from the text's layout (a node's
 * TextLayoutResult, or the same word laid out in the same style), so ink
 * from a neighbouring line or word in the box's band does not count for the
 * glyphs it misses: every glyph must have its own ink.
 */

/** How far along the line from the surface to the colour a pixel must be. */
internal const val INK_SHARE = 0.5

/**
 * How far a pixel may lie off that line, as a distance in RGB (0 to 255 a
 * channel). Measured: every counted pixel of the correct renders lay within
 * 0.8 of its line at 1080x2400/420 and at 320x640/160; 8 is ten times that.
 */
internal const val LINE_TOLERANCE = 8.0

/** How far past the colour, along the line, a pixel may lie. */
internal const val PAST_COLOUR = 0.1

/**
 * The least ink a glyph must have, as a share of its box's width times the
 * font size in pixels (an em-tall box). Measured on the correct renders, the
 * smallest share of any glyph checked was 0.101 (a "1" of "row 11", 12 px at
 * 320x640/160) and 0.104 at 1080x2400/420; the tall cells' smallest 0.136
 * and 0.167; labels and tabs 0.25 and up. Half the smallest, 0.05, leaves a
 * glyph a margin of two while one with no ink of its own (moved away,
 * hidden, another colour) has none or the odd blended pixel.
 */
internal const val GLYPH_INK_RATIO = 0.05

/** How far along the line from the surface to a fill a pixel must be to count as the fill. */
internal const val FILL_SHARE = 0.9

/**
 * The least share of a filled button's bounds, its label left out, that its
 * fill must cover. Measured: 0.858 at 1080x2400/420 and 0.849 at
 * 320x640/160 (the bounds include the touch target's margin and the pill's
 * corners); a fill moved down by its label's line height leaves about half.
 */
internal const val FILL_COVERAGE = 0.7

private const val TAG = "OpenUIInk"

/** Where [pixel] lies against the line from [from] to [to]: how far along it (0 at from, 1 at to) and how far off it. */
internal fun alongLine(pixel: Int, from: Int, to: Int): Pair<Double, Double> {
    val p = doubleArrayOf(((pixel shr 16) and 255) - ((from shr 16) and 255).toDouble(), ((pixel shr 8) and 255) - ((from shr 8) and 255).toDouble(), (pixel and 255) - (from and 255).toDouble())
    val d = doubleArrayOf(((to shr 16) and 255) - ((from shr 16) and 255).toDouble(), ((to shr 8) and 255) - ((from shr 8) and 255).toDouble(), (to and 255) - (from and 255).toDouble())
    val length = d[0] * d[0] + d[1] * d[1] + d[2] * d[2]
    val t = (p[0] * d[0] + p[1] * d[1] + p[2] * d[2]) / length
    val off = sqrt((0..2).sumOf { (p[it] - t * d[it]) * (p[it] - t * d[it]) })
    return t to off
}

/** What [colourInk] found in an area: the pixels that count, and the largest distance off the line of those far enough along it. */
internal class InkCount(val count: Int, val pixels: Int, val worstOff: Double)

/**
 * The pixels of [bitmap] in [area] that are ink of [colour] drawn on
 * [surface]: on the line between them, at least [share] of the way to
 * [colour].
 */
internal fun colourInk(bitmap: Bitmap, area: Rect, surface: Color, colour: Color, share: Double = INK_SHARE): InkCount {
    val from = surface.toArgb()
    val to = colour.toArgb()
    var count = 0
    var pixels = 0
    var worst = 0.0
    for (y in area.top.toInt().coerceAtLeast(0) until ceil(area.bottom).toInt().coerceAtMost(bitmap.height)) {
        for (x in area.left.toInt().coerceAtLeast(0) until ceil(area.right).toInt().coerceAtMost(bitmap.width)) {
            pixels++
            val (t, off) = alongLine(bitmap.getPixel(x, y), from, to)
            if (t >= share && t <= 1 + PAST_COLOUR) {
                if (off > worst && off <= 3 * LINE_TOLERANCE) worst = off
                if (off <= LINE_TOLERANCE) count++
            }
        }
    }
    return InkCount(count, pixels, worst)
}

/** A glyph: its character and its box in the root's coordinates. */
internal class Glyph(val char: Char, val box: Rect)

/** The text layout of a node drawn by a Material or basic `Text`. */
internal fun textLayoutOf(node: SemanticsNode): TextLayoutResult {
    val results = mutableListOf<TextLayoutResult>()
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
    }
    return results.firstOrNull() ?: error("no text layout for $node")
}

/** Each glyph (not white space) of a node drawn by a `Text`, from its own layout, in the root's coordinates (unclipped). */
internal fun glyphsOf(node: SemanticsNode): List<Glyph> {
    val layout = textLayoutOf(node)
    val origin = node.unclippedBoundsInRoot().topLeft
    val text = layout.layoutInput.text.text
    return text.indices.filter { !text[it].isWhitespace() }.map { Glyph(text[it], layout.getBoundingBox(it).translate(origin)) }
}

/**
 * Each glyph (not white space) of [word] laid out alone in [style], from its
 * left edge at [left], each standing in the band from [top] to [bottom]: a
 * line of a text the library lays out itself (no TextLayoutResult), whose
 * line band is known.
 */
internal fun glyphsOfWord(word: String, style: TextStyle, left: Float, top: Float, bottom: Float): List<Glyph> {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val measurer = TextMeasurer(createFontFamilyResolver(context), Density(context), LayoutDirection.Ltr)
    val layout = measurer.measure(AnnotatedString(word), style.copy(lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified))
    return word.indices.filter { !word[it].isWhitespace() }.map {
        val box = layout.getBoundingBox(it)
        Glyph(word[it], Rect(left + box.left, top, left + box.right, bottom))
    }
}

/**
 * The most ink a glyph may have, as the same share: a box filled solid with
 * the colour is a fill, not a glyph (the status bar's dark fill over a tab
 * label read as ink before the test host kept to the safe drawing area).
 * Measured glyphs reach at most 0.387 (a "B" at 320x640); this is twice that.
 */
internal const val GLYPH_INK_MAX_RATIO = 0.78

/** The ink each glyph has, and the least it must have: [GLYPH_INK_RATIO] of its width times [fontPx]. */
internal class GlyphInk(val glyph: Glyph, val ink: InkCount, val least: Int)

internal fun glyphInk(bitmap: Bitmap, glyphs: List<Glyph>, surface: Color, colour: Color, fontPx: Float): List<GlyphInk> = glyphs.map {
    GlyphInk(it, colourInk(bitmap, it.box, surface, colour), maxOf(1, ceil(GLYPH_INK_RATIO * it.box.width * fontPx).toInt()))
}

/** A line for the log and for a failure: each glyph, its ink, the least it needs, and its ink's share of an em box. */
internal fun describe(inks: List<GlyphInk>, fontPx: Float): String = inks.joinToString(" ") {
    val ratio = it.ink.count / (it.glyph.box.width * fontPx)
    "${it.glyph.char}=${it.ink.count}/${it.least}(r=${"%.3f".format(ratio)},off<=${"%.1f".format(it.ink.worstOff)},px=${it.ink.pixels},box=${it.glyph.box.left.toInt()},${it.glyph.box.top.toInt()},${it.glyph.box.right.toInt()},${it.glyph.box.bottom.toInt()})"
}

/** Every glyph of [what] has at least its least ink of [colour] on [surface]; the counts are logged (tag OpenUIInk) for the thresholds. */
internal fun assertGlyphInk(what: String, bitmap: Bitmap, glyphs: List<Glyph>, surface: Color, colour: Color, fontPx: Float) {
    assertTrue("$what has glyphs", glyphs.isNotEmpty())
    val inks = glyphInk(bitmap, glyphs, surface, colour, fontPx)
    val line = describe(inks, fontPx) + " farthest from the surface: " + farthest(bitmap, glyphs, surface)
    Log.i(TAG, "$what @${bitmap.width}x${bitmap.height} font=${"%.1f".format(fontPx)}px: $line")
    assertTrue("$what: every glyph has ink of its colour: $line", inks.all { it.ink.count >= it.least })
    assertTrue("$what: no glyph box is filled solid (a fill, not text): $line", inks.all { it.ink.count <= GLYPH_INK_MAX_RATIO * it.glyph.box.width * fontPx })
}

/** The pixel in [glyphs]' boxes farthest from [surface], as #RRGGBB: what a glyph was drawn in, for a failure's message. */
internal fun farthest(bitmap: Bitmap, glyphs: List<Glyph>, surface: Color): String {
    val s = surface.toArgb()
    var best = s
    var bestD = -1
    for (g in glyphs) for (y in g.box.top.toInt().coerceAtLeast(0) until ceil(g.box.bottom).toInt().coerceAtMost(bitmap.height)) {
        for (x in g.box.left.toInt().coerceAtLeast(0) until ceil(g.box.right).toInt().coerceAtMost(bitmap.width)) {
            val c = bitmap.getPixel(x, y)
            val d = (0..2).sumOf { kotlin.math.abs(((c shr (8 * it)) and 255) - ((s shr (8 * it)) and 255)) }
            if (d > bestD) { bestD = d; best = c }
        }
    }
    return "#%06X".format(best and 0xFFFFFF)
}

/** No glyph of [what] has any ink of [colour] on [surface] (a planted label drawn transparent). */
internal fun assertNoGlyphInk(what: String, bitmap: Bitmap, glyphs: List<Glyph>, surface: Color, colour: Color, fontPx: Float) {
    assertTrue("$what has glyphs", glyphs.isNotEmpty())
    val inks = glyphInk(bitmap, glyphs, surface, colour, fontPx)
    val line = describe(inks, fontPx)
    Log.i(TAG, "$what (none expected) @${bitmap.width}x${bitmap.height}: $line")
    assertTrue("$what: no glyph has ink of its colour: $line", inks.all { it.ink.count == 0 })
}

/** The font size of a node's text layout, in pixels. */
internal fun fontPxOf(node: SemanticsNode): Float {
    val layout = textLayoutOf(node)
    return with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
}

internal fun logInk(message: String) {
    Log.i(TAG, message)
}
