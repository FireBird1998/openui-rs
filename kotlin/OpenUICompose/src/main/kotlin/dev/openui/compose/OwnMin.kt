package dev.openui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.ParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import java.util.IdentityHashMap
import kotlin.math.ceil

/** What an item is to the container it is in, from this library's own element: its kind ([ItemKind]; null for a layout this library doesn't own) and its min-content, in pixels. */
internal class Own(val kind: ItemKind?, val min: Int)

/** What the tests read of [OwnMin]: how many elements were worked out, how often a cache was cleared, how many were made. Not public API. */
internal object OwnMinProbe {
    @Volatile @JvmField var computed = 0
    @Volatile @JvmField var clears = 0
    @Volatile @JvmField var instances = 0
    /** How many elements the last cache used held. */
    @Volatile @JvmField var cacheSize = 0
    /** How many long texts the last OwnMin used holds a minimum or a placeholder for. */
    @Volatile @JvmField var longEntries = 0
}

/**
 * The min-content of this library's own elements, for an item behind an
 * app's wrapper (#262 round 5). CSS Flexible Box Layout Level 1, section 4.5
 * gives a flex item that is not a scroll container `min-width: auto`, its
 * content-based minimum, which is its min-content (CSS Box Sizing Level 3,
 * section 5). Behind a wrapper the content is still this library's element,
 * so its kind and min-content are worked out from the evaluated element and
 * Compose's own text intrinsics (`ParagraphIntrinsics.minIntrinsicWidth`,
 * rounded up, the value Compose's text node reports), exactly as a container
 * measures it unwrapped; the wrapper, a layout this library doesn't own, is
 * never asked (Compose refuses intrinsic sizes of a layout that subcomposes).
 *
 * Worked out in measure, parent first, before any child is measured (one
 * measure, no lookahead), and kept only for ONE tree and ONE set of the
 * inputs text is measured with: [refresh], called first by every measure
 * that uses it, clears it when the root element, the density (font scale
 * included), the layout direction, the typography (letter spacing included),
 * the font resolver, a font it measured with (one that loads late), a long
 * text's minimum found on its worker, or an answer of the drawing's own (an
 * app's component, a defined composable, an app's fallback) changes. Never
 * keyed on the drawing's identity: an app that makes its drawing anew on
 * every composition keeps this one, since each new drawing's answers are
 * asked again and compared, and only a changed answer clears it. Each
 * element is worked out once per tree.
 *
 * A long text ([longTextFrom] units or more) is never measured here, on the
 * main thread: its own worker finds its minimum and publishes it
 * ([publishLong]) with the typesetting it was found in. It is kept by the
 * inputs that width depends on ([MinInputs]: the font, the size in pixels,
 * the letter spacing; not the line height or direction) and used whenever
 * the text is measured with those inputs, the last one found for them, so a
 * change to anything else, or back to inputs seen before, answers it while
 * the worker is held (#442). For inputs with none found yet it is its short
 * placeholder's, when it had one (the text it was before it grew), or else
 * 0. All are held only while the long text is drawn ([holdLong]).
 */
internal class OwnMin(
    var drawing: ElementDrawing,
    var library: Library?,
    var resolver: FontFamily.Resolver,
    var typography: Typography,
) {
    init {
        OwnMinProbe.instances++
    }

    private val cache = IdentityHashMap<Element, Own>()

    /**
     * What the drawing answered for each element worked out, as [answers]
     * gives it: compared again whenever the drawing or the library is a new
     * object, and the cache cleared if any answer changed.
     */
    private val answered = IdentityHashMap<Element, Int>()
    private var checkedDrawing: ElementDrawing? = null
    private var checkedLibrary: Library? = null
    private var root: Any? = null
    private var density: Density? = null
    private var direction: LayoutDirection = LayoutDirection.Ltr
    private var builtTypography: Typography? = null
    private var builtResolver: FontFamily.Resolver? = null

    /** The fonts text was measured with, and the value each had resolved to then. */
    private val fonts = HashMap<Triple<FontFamily?, FontWeight, FontStyle>, State<Any>>()
    private val fontsSeen = HashMap<Triple<FontFamily?, FontWeight, FontStyle>, Any>()

    /**
     * A long text drawn now: how many of its drawings there are, its short
     * placeholder, and the last minimum its worker found for each set of
     * inputs its width depends on ([MinInputs]) while it is drawn, so a
     * change back to inputs seen before (font A, then B, then A) answers
     * the minimum known for them while the worker is held (#442). One entry
     * per distinct font, size and spacing it was drawn in; all go with it.
     */
    private class LongEntry(val placeholder: String?) {
        var users = 0
        val mins = HashMap<MinInputs, Int>()
    }

    /** The long texts drawn now, by the text's identity. */
    private val longs = IdentityHashMap<String, LongEntry>()
    private val longVersion = mutableIntStateOf(0)
    private var builtLongVersion = -1

    /** A long text is drawn, with its short [placeholder] (the text it was before it grew), whose minimum it has until its worker answers. */
    fun holdLong(text: String, placeholder: String?) {
        longs.getOrPut(text) { LongEntry(placeholder) }.users++
        OwnMinProbe.longEntries = longs.size
    }

    /** A drawing of a long text is gone: when it was the last, its minimum and placeholder go too. */
    fun releaseLong(text: String) {
        val entry = longs[text] ?: return
        if (--entry.users <= 0) longs.remove(text)
        OwnMinProbe.longEntries = longs.size
    }

    /** A long text's minimum, found on its worker in [typesetting]: kept for its [MinInputs]; when that changes what is known, measures that used it are measured again. */
    fun publishLong(text: String, typesetting: Typesetting, min: Int) {
        val entry = longs[text] ?: return
        if (entry.mins.put(typesetting.minInputs, min) == min) return
        longVersion.intValue++
    }

    /**
     * What the drawing answers for [element], the answers [compute] goes by:
     * whether an app's component draws it, whether a defined composable
     * does, and, for an element no base component draws, whether the
     * fallback is the default one. Each answer in its own bit, and a bit for
     * each question asked, so one not asked never counts as a change.
     */
    private fun answers(element: Element, base: Boolean): Int {
        if (drawing.component(element) != null) return 0b001_001
        if (library?.drawings?.get(element.typeName) != null) return 0b011_010
        if (base) return 0b011_000
        return if (drawing.fallback === defaultFallback) 0b111_100 else 0b111_000
    }

    /**
     * Called first by every measure that uses this. It reads the fonts
     * measured with and the long texts' version as snapshot state, so a font
     * that loads late, or a long text's minimum arriving, measures again what
     * used them, parent first, and the outermost clears this. [root] is the
     * tree's root, given only by the outermost container.
     */
    fun refresh(scope: Density, direction: LayoutDirection, root: Any?) {
        val density = Density(scope.density, scope.fontScale)
        var stale = density != this.density || direction != this.direction ||
            typography != builtTypography || resolver !== builtResolver
        if (root != null && root !== this.root) {
            stale = true
            this.root = root
        }
        for ((key, state) in fonts) if (state.value !== fontsSeen[key]) stale = true
        if (longVersion.intValue != builtLongVersion) stale = true
        if (drawing !== checkedDrawing || library !== checkedLibrary) {
            // A new drawing or library object: the same answers keep the
            // cache (an app may make its drawing anew every composition);
            // a changed one (an override switched) clears it.
            if (!stale) for ((element, was) in answered) {
                val asked = was ushr 3
                if (answers(element, was == 0b011_000) and asked != was and asked) {
                    stale = true
                    break
                }
            }
            checkedDrawing = drawing
            checkedLibrary = library
        }
        if (stale) {
            if (cache.isNotEmpty()) OwnMinProbe.clears++
            cache.clear()
            answered.clear()
            fonts.clear()
            fontsSeen.clear()
            this.density = density
            this.direction = direction
            builtTypography = typography
            builtResolver = resolver
            builtLongVersion = longVersion.intValue
        }
    }

    /** The kind and min-content of [element], worked out once per tree. */
    fun of(element: Element): Own {
        cache[element]?.let { return it }
        val own = compute(element)
        cache[element] = own
        OwnMinProbe.computed++
        OwnMinProbe.cacheSize = cache.size
        return own
    }

    /** A length in whole pixels, as Compose rounds a dp. */
    fun px(dp: Dp): Int = with(density!!) { dp.roundToPx() }

    /** The min-content of [text] in [style], as Compose's text node reports it. */
    fun text(text: String, style: TextStyle): Int {
        if (text.length > longTextFrom) {
            val entry = longs[text] ?: return 0
            // The font as the long text resolves it (its raw family, as it
            // draws), watched like a short text's, so a late load clears this.
            val weight = style.fontWeight ?: FontWeight.Normal
            val fontStyle = style.fontStyle ?: FontStyle.Normal
            val key = Triple(style.fontFamily, weight, fontStyle)
            val state = fonts.getOrPut(key) { resolver.resolve(key.first, key.second, key.third) }
            fontsSeen[key] = state.value
            val now = typesettingOf(style, density!!, typefaceOf(state.value, weight, fontStyle), direction == LayoutDirection.Rtl)
            // Its worker's last minimum for the inputs its width depends on
            // now: never one found in another font, size or spacing, and
            // kept through a change to anything else (the line height).
            entry.mins[now.minInputs]?.let { return it }
            return entry.placeholder?.let { text(it, style) } ?: 0
        }
        val resolved = resolveDefaults(style, direction)
        val key = Triple(resolved.fontFamily, resolved.fontWeight ?: FontWeight.Normal, resolved.fontStyle ?: FontStyle.Normal)
        val state = fonts.getOrPut(key) { resolver.resolve(key.first, key.second, key.third) }
        fontsSeen[key] = state.value
        val intrinsics = ParagraphIntrinsics(
            text = text,
            style = resolved,
            spanStyles = emptyList(),
            placeholders = emptyList(),
            density = density!!,
            fontFamilyResolver = resolver,
        )
        return ceil(intrinsics.minIntrinsicWidth).toInt()
    }

    /** The min-content one item of a container's list adds: an element's, as [of] says (0 when not the library's, or a Tag); text's, as [Item] draws it. */
    fun itemMin(value: PropValue): Int? = when {
        value is PropValue.ElementValue -> of(value.element).let { if (it.kind == null || it.kind == ItemKind.Clips) 0 else it.min }
        value is PropValue.Scalar && value.json == kotlinx.serialization.json.JsonNull -> null
        value is PropValue.Scalar && value.json.isString -> text(value.json.content, typography.bodyLarge)
        value is PropValue.Expression -> text(summary(value), typography.bodyLarge.copy(fontStyle = FontStyle.Italic))
        else -> text(summary(value), typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
    }

    private fun compute(element: Element): Own {
        // An app's own component or a defined composable: a layout this library doesn't own.
        if (drawing.component(element) != null || library?.drawings?.get(element.typeName) != null) {
            answered[element] = answers(element, base = false)
            return Own(null, 0)
        }
        baseOwn(this, element)?.let {
            answered[element] = answers(element, base = true)
            return it
        }
        answered[element] = answers(element, base = false)
        // Drawn by the fallback: the default one is this library's text; an app's is its own.
        return if (drawing.fallback === defaultFallback) {
            Own(ItemKind.Text, text(element.typeName, typography.labelMedium) + 2 * px(unknownPadding))
        } else {
            Own(null, 0)
        }
    }
}

/** The [OwnMin] the containers of a drawing with an app's wrapper share; null without one. */
internal val LocalOwnMin = staticCompositionLocalOf<OwnMin?> { null }

/**
 * The [OwnMin] in place, or, at the outermost container of a drawing that
 * has an app's wrapper, one remembered there; null when there is no wrapper
 * (nothing to work out: every item is its own node). Second: whether this is
 * the outermost. Its drawing, library, resolver and typography are updated on
 * every composition, never keyed: a new drawing object does not make a new one.
 */
@Composable
internal fun currentOwnMin(): Pair<OwnMin?, Boolean> {
    val drawing = LocalElementDrawing.current
    val parent = LocalOwnMin.current
    if (parent != null) return parent to false
    if (drawing.wrapper == null) return null to false
    val library = LocalLibrary.current
    val resolver = LocalFontFamilyResolver.current
    val typography = MaterialTheme.typography
    val own = remember { OwnMin(drawing, library, resolver, typography) }
    own.drawing = drawing
    own.library = library
    own.resolver = resolver
    own.typography = typography
    return own to true
}
