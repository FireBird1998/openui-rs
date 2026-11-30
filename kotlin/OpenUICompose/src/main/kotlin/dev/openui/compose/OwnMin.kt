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
 * the font resolver, a font it measured with (one that loads late), or a long
 * text's minimum found on its worker changes. Never keyed on the drawing's
 * identity: an app that makes its drawing anew on every composition keeps
 * this one. Each element is worked out once per tree.
 *
 * A long text ([longTextFrom] units or more) is never measured here, on the
 * main thread: its own worker finds its minimum and publishes it
 * ([publishLong]); until then it is its short placeholder's, when it had one
 * (the text it was before it grew), or else 0.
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
    private var root: Any? = null
    private var density: Density? = null
    private var direction: LayoutDirection = LayoutDirection.Ltr
    private var builtTypography: Typography? = null
    private var builtResolver: FontFamily.Resolver? = null

    /** The fonts text was measured with, and the value each had resolved to then. */
    private val fonts = HashMap<Triple<FontFamily?, FontWeight, FontStyle>, State<Any>>()
    private val fontsSeen = HashMap<Triple<FontFamily?, FontWeight, FontStyle>, Any>()

    /** Long texts' minimums found on their workers, and their short placeholders, by the text's identity. */
    private val longMins = IdentityHashMap<String, Int>()
    private val placeholders = IdentityHashMap<String, String>()
    private val longVersion = mutableIntStateOf(0)
    private var builtLongVersion = -1

    /** A long text's minimum, found on its worker: measures that used the old one are measured again. */
    fun publishLong(text: String, min: Int) {
        if (longMins[text] == min) return
        longMins[text] = min
        longVersion.intValue++
        countLong()
    }

    private fun countLong() {
        OwnMinProbe.longEntries = IdentityHashMap<String, Unit>().apply {
            longMins.keys.forEach { put(it, Unit) }
            placeholders.keys.forEach { put(it, Unit) }
        }.size
    }

    /** A long text's short placeholder (the text it was before it grew), whose minimum it has until its worker answers. */
    fun notePlaceholder(text: String, placeholder: String) {
        placeholders[text] = placeholder
        countLong()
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
        if (stale) {
            if (cache.isNotEmpty()) OwnMinProbe.clears++
            cache.clear()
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
            return longMins[text] ?: placeholders[text]?.let { text(it, style) } ?: 0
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
        if (drawing.component(element) != null) return Own(null, 0)
        if (library?.drawings?.get(element.typeName) != null) return Own(null, 0)
        baseOwn(this, element)?.let { return it }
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
