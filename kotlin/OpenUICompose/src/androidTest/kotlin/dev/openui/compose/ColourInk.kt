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

/**
 * How far along the line from the surface to the colour a pixel must be.
 * Calibrated on the correct renders at 1080x2400/420 and 320x640/160,
 * portrait and landscape (calibration() logs it): the smallest per-glyph
 * share of an em box counted at a cutoff of 0.3 / 0.5 / 0.7 was
 * 0.124 / 0.101 / 0.101 for the table rows, 0.175 / 0.136 / 0.063 for the
 * tall cells' lines (an "r" at 12 px), and 0.29 / 0.25 / 0.15 or more for
 * labels and tabs. At 0.5 every glyph keeps twice [GLYPH_INK_RATIO]; 0.7
 * would leave the tall "r" at 1.3 times it, and 0.3 would count more of the
 * blend toward the surface (a tinted row's 4% lies at 0.04).
 */
internal const val INK_SHARE = 0.5

/**
 * How far a pixel may lie off that line, as a distance in RGB (0 to 255 a
 * channel). Measured over every check of the correct renders, both sizes,
 * portrait and landscape: the farthest a pixel at least half way along lay
 * off its line was 1.47 (a tab label in landscape at 320x640; 1.18 in
 * landscape at 1080x2400, 0.78 in portrait). 8 is 5.4 times the worst case.
 */
internal const val LINE_TOLERANCE = 8.0

/**
 * How far past the colour, along the line, a pixel may lie. Measured: the
 * farthest any counted pixel lay along its line was 1.007 (a tab label in
 * landscape at 1080x2400; 1.002 at 320x640, 1.000 everywhere else); 0.1 is
 * fourteen times that overshoot and still short of the next colour (black
 * lies at 1.74 along the surface-to-primary line).
 */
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

/**
 * How far along the line from the surface to a fill a pixel must be to count
 * as the fill. Calibrated on the planted button: its bounds outside the
 * label were covered 0.867 / 0.858 / 0.857 at cutoffs of 0.5 / 0.9 / 0.99
 * at 1080x2400 and 0.871 / 0.849 / 0.843 at 320x640, and every pixel of its
 * label's glyph boxes lay at exactly 1.000: a fill is solid, only the pill's
 * antialiased corners lie between, so the cutoff barely matters for it,
 * while a backing halfway along (mutants 33 and 35 set one at 0.49) does
 * not count.
 */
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

/**
 * The calibration of the cutoffs over [glyphs] on a correct render, for the
 * log: the smallest per-glyph share of an em box counted at a cutoff of 0.3,
 * 0.5 (the one used) and 0.7 along the line; the farthest along the line any
 * pixel within [LINE_TOLERANCE] lies (past 1 is past the colour); and the
 * farthest off the line any pixel at least half way along lies.
 */
internal fun calibration(bitmap: Bitmap, glyphs: List<Glyph>, surface: Color, colour: Color, fontPx: Float): String {
    val from = surface.toArgb()
    val to = colour.toArgb()
    val cuts = doubleArrayOf(0.3, 0.5, 0.7)
    val least = DoubleArray(cuts.size) { Double.MAX_VALUE }
    var farthestAlong = 0.0
    var farthestOff = 0.0
    for (g in glyphs) {
        val counts = IntArray(cuts.size)
        for (y in g.box.top.toInt().coerceAtLeast(0) until ceil(g.box.bottom).toInt().coerceAtMost(bitmap.height)) {
            for (x in g.box.left.toInt().coerceAtLeast(0) until ceil(g.box.right).toInt().coerceAtMost(bitmap.width)) {
                val (t, off) = alongLine(bitmap.getPixel(x, y), from, to)
                if (t >= 0.5 && off > farthestOff) farthestOff = off
                if (off <= LINE_TOLERANCE) {
                    if (t > farthestAlong) farthestAlong = t
                    cuts.forEachIndexed { i, c -> if (t >= c && t <= 1 + PAST_COLOUR) counts[i]++ }
                }
            }
        }
        cuts.indices.forEach { least[it] = minOf(least[it], counts[it] / (g.box.width * fontPx).toDouble()) }
    }
    return "calibration: least share at 0.3/0.5/0.7 = ${least.joinToString("/") { "%.3f".format(it) }}, farthest along ${"%.3f".format(farthestAlong)}, farthest off ${"%.2f".format(farthestOff)}"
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
    Log.i(TAG, "$what @${bitmap.width}x${bitmap.height} " + calibration(bitmap, glyphs, surface, colour, fontPx))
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

/**
 * Every pixel in [glyphs]' boxes is [fill] drawn on [surface] (on that line,
 * at least [FILL_SHARE] of the way, within [LINE_TOLERANCE]): a planted label
 * drawn transparent shows nothing but its button's fill behind it, in the
 * gaps between its glyphs too, and a label of any colour fails.
 */
internal fun assertOnlyFill(what: String, bitmap: Bitmap, glyphs: List<Glyph>, surface: Color, fill: Color) {
    assertTrue("$what has glyphs", glyphs.isNotEmpty())
    val from = surface.toArgb()
    val to = fill.toArgb()
    var pixels = 0
    var other = 0
    var least = Double.MAX_VALUE
    var most = 0.0
    var worstOff = 0.0
    var example = ""
    for (g in glyphs) for (y in g.box.top.toInt().coerceAtLeast(0) until ceil(g.box.bottom).toInt().coerceAtMost(bitmap.height)) {
        for (x in g.box.left.toInt().coerceAtLeast(0) until ceil(g.box.right).toInt().coerceAtMost(bitmap.width)) {
            pixels++
            val c = bitmap.getPixel(x, y)
            val (t, off) = alongLine(c, from, to)
            least = minOf(least, t); most = maxOf(most, t); worstOff = maxOf(worstOff, off)
            if (t < FILL_SHARE || t > 1 + PAST_COLOUR || off > LINE_TOLERANCE) {
                if (other == 0) example = "#%06X at $x,$y".format(c and 0xFFFFFF)
                other++
            }
        }
    }
    val line = "$other of $pixels pixels are not the fill (first $example); along the line ${"%.3f".format(least)}..${"%.3f".format(most)}, off it at most ${"%.2f".format(worstOff)}"
    Log.i(TAG, "$what (only the fill expected) @${bitmap.width}x${bitmap.height}: $line")
    assertTrue("$what: nothing but the fill in its glyph boxes: $line", pixels > 0 && other == 0)
}

/** The font size of a node's text layout, in pixels. */
internal fun fontPxOf(node: SemanticsNode): Float {
    val layout = textLayoutOf(node)
    return with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
}

internal fun logInk(message: String) {
    Log.i(TAG, message)
}
