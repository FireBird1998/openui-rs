package dev.openui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * A component this library draws: what draws an element of it ([draw], null
 * when its props can't be drawn, and then the fallback draws it), and what it
 * is to the container it sits in ([own]: the kind its drawn node carries and
 * its min-content), worked out from the element alone so a container knows it
 * behind an app's wrapper too ([OwnMin]). Every component this library draws
 * carries a kind (#262 round 5): a container asks its minimum width only of
 * what has one, and a column gives what has none (an app's layout) a bound.
 */
internal class BaseComponent(
    val draw: (Element) -> (@Composable (Modifier) -> Unit)?,
    val own: OwnMin.(Element) -> Own,
)

/**
 * The layout and text components: TextContent, Stack, Card, CardHeader,
 * Callout, TextCallout and Tag. Each declares its kind here: text
 * ([ItemKind.Text]), a container as wide as its padding at least
 * ([ItemKind.Container]), or a Tag, which shrinks and cuts ([ItemKind.Clips]).
 */
private val layoutFamily: Map<String, BaseComponent> = mapOf(
    "TextContent" to BaseComponent({ textContent(PropReader(it)) }, { ownText(this, PropReader(it)) }),
    "Stack" to BaseComponent({ stack(PropReader(it), it, card = null) }, { ownStack(this, PropReader(it), card = null) }),
    "Card" to BaseComponent(
        { stack(PropReader(it), it, card = PropReader(it).keyword("variant", "card")) },
        { ownStack(this, PropReader(it), card = PropReader(it).keyword("variant", "card")) },
    ),
    "CardHeader" to BaseComponent({ cardHeader(PropReader(it), it) }, { ownCardHeader(this, PropReader(it)) }),
    "Callout" to BaseComponent({ callout(PropReader(it), it) }, { ownCallout(this, PropReader(it)) }),
    "TextCallout" to BaseComponent({ callout(PropReader(it), it) }, { ownCallout(this, PropReader(it)) }),
    "Tag" to BaseComponent({ tag(PropReader(it)) }, { PropReader(it).text("text"); Own(ItemKind.Clips, 0) }),
)

/**
 * Every component this library draws, by name: each family's map. This is
 * the one place a family of components is added (#263's controls are here;
 * #264's, when it lands, adds its own), and each of its components declares
 * its kind there; `ComponentKindTest` draws every component listed here and
 * fails for one whose node carries no kind, or another kind than it declares.
 */
internal val baseComponents: Map<String, BaseComponent> = listOf(
    layoutFamily,
    controlFamily,
).fold(emptyMap<String, BaseComponent>()) { all, family -> all + family }

/**
 * The base component that draws [element], or null when this library has
 * none of its name or can't draw its props (then the fallback draws it).
 * The props are read here, before anything is drawn, as OpenUINative's
 * `NativeComponents.view` reads them.
 */
internal fun baseComponent(element: Element): (@Composable (Modifier) -> Unit)? = try {
    baseComponents[element.typeName]?.draw?.invoke(element)
} catch (_: Unusable) {
    null
}

/** [element]'s kind and min-content as its base component draws it; null when none draws it (its props can't be drawn included). */
internal fun baseOwn(scope: OwnMin, element: Element): Own? = try {
    baseComponents[element.typeName]?.own?.invoke(scope, element)
} catch (_: Unusable) {
    null
}

/**
 * Reads an element's props for a base component, as OpenUINative's
 * `PropReader`: a prop the component needs must be there and of the right
 * type, or the element is drawn by the fallback. While the element is still
 * arriving ([Element.partial]), a missing prop reads as empty, so it doesn't
 * flip between the fallback and the component mid-stream. A style prop with
 * an unknown value takes its default.
 */
internal class PropReader(val element: Element) {
    private val lenient: Boolean get() = element.partial

    /** The prop's value; null when it is absent or null. */
    fun value(name: String): PropValue? =
        element.prop(name)?.takeUnless { it is PropValue.Scalar && it.json == JsonNull }

    fun text(name: String): TextPiece = optionalText(name) ?: if (lenient) TextPiece.Literal("") else throw Unusable

    fun optionalText(name: String): TextPiece? = when (val value = value(name)) {
        null -> null
        // A string, number or boolean, as the core wrote it.
        is PropValue.Scalar -> TextPiece.Literal(value.json.content)
        is PropValue.Expression -> TextPiece.Dynamic(summary(value))
        else -> throw Unusable
    }

    /** One of a fixed set of words, or [fallback] when absent or not a string. */
    fun keyword(name: String, fallback: String): String =
        (value(name) as? PropValue.Scalar)?.json?.takeIf(JsonPrimitive::isString)?.content ?: fallback

    fun bool(name: String): Boolean =
        (value(name) as? PropValue.Scalar)?.json?.takeUnless(JsonPrimitive::isString)?.content == "true"

    /** A list prop; a list not evaluated (an expression) can't be drawn. */
    fun list(name: String): List<PropValue> = when (val value = value(name)) {
        null -> if (lenient) emptyList() else throw Unusable
        is PropValue.ListValue -> value.items
        else -> throw Unusable
    }

    /** A list prop that is empty when absent or null (upstream's `?? []`); anything but a list can't be drawn. */
    fun listOrEmpty(name: String): List<PropValue> = when (val value = value(name)) {
        null -> emptyList()
        is PropValue.ListValue -> value.items
        else -> throw Unusable
    }

    fun optionalElement(name: String): Element? = when (val value = value(name)) {
        null -> null
        is PropValue.ElementValue -> value.element
        else -> throw Unusable
    }
}

/** Thrown while reading props a base component can't draw. */
internal object Unusable : RuntimeException(null, null, false, false)

/** Text a base component shows: literal, or an expression that wasn't evaluated, shown as its source. */
internal sealed interface TextPiece {
    val text: String

    data class Literal(override val text: String) : TextPiece
    data class Dynamic(override val text: String) : TextPiece
}

/**
 * [piece] in [style]. Text not evaluated is shown in italics in the
 * secondary text colour, as OpenUINative shows it, or in [dynamicColor]
 * where that would not read (a filled button's label: Color.Unspecified,
 * the content colour).
 */
@Composable
internal fun PieceText(
    piece: TextPiece,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    oneLine: Boolean = false,
    dynamicColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    when (piece) {
        is TextPiece.Literal -> OpenUIText(piece.text, style, modifier, color, oneLine)
        is TextPiece.Dynamic -> OpenUIText(
            piece.text,
            style.copy(fontStyle = FontStyle.Italic),
            modifier,
            dynamicColor,
            oneLine,
        )
    }
}

/**
 * The text, unless it is literally empty: upstream shows a title or
 * description only when it is truthy (`title && ...`, Callout.tsx,
 * TextCallout.tsx; `subtitle && ...`, CardHeader.tsx), and an empty string
 * is not, so it draws no empty line.
 */
private fun TextPiece?.unlessEmpty(): TextPiece? = this?.takeUnless { it is TextPiece.Literal && it.text.isEmpty() }

// Text and layout

/** TextContent's style for its `size` word. */
private fun textStyleOf(size: String, typography: Typography): TextStyle = when (size) {
    "small" -> typography.bodyMedium
    "large" -> typography.titleLarge
    "small-heavy" -> typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
    "large-heavy" -> typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
    else -> typography.bodyLarge
}

private fun textContent(props: PropReader): @Composable (Modifier) -> Unit {
    val text = props.text("text")
    val size = props.keyword("size", "default")
    return { modifier ->
        // As wide as its text; a column that stretches its items (the
        // default) makes it as wide as the column, as upstream's block does.
        PieceText(text, textStyleOf(size, MaterialTheme.typography), modifier)
    }
}

/** [piece]'s min-content in [style], as [PieceText] draws it. */
private fun OwnMin.pieceMin(piece: TextPiece, style: TextStyle): Int = when (piece) {
    is TextPiece.Literal -> text(piece.text, style)
    is TextPiece.Dynamic -> text(piece.text, style.copy(fontStyle = FontStyle.Italic))
}

private fun ownText(scope: OwnMin, props: PropReader): Own =
    Own(ItemKind.Text, scope.pieceMin(props.text("text"), textStyleOf(props.keyword("size", "default"), scope.typography)))

/** The space a `gap` word stands for, as OpenUINative spaces it. */
private fun gapOf(word: String): Dp = when (word) {
    "none" -> 0.dp
    "xs" -> 4.dp
    "s" -> 8.dp
    "l" -> 16.dp
    "xl" -> 24.dp
    "2xl" -> 32.dp
    else -> 12.dp
}

/**
 * Stack, and Card, which is a stack on a Material 3 card surface ([card] is
 * its variant; null for a plain stack), laid out as upstream's CSS flexbox
 * lays them out ([FlexBox]): `align` defaults to stretch (Card's own
 * default, and CSS's for Stack), a Stack that wraps turns justify `between`
 * into `start` (upstream Stack/index.tsx), and in a row a Card grows to share
 * the free space (`flex: 1`) while anything else keeps its own width. A
 * Card is always the full width it is given.
 */
private fun stackSpec(props: PropReader, card: String?): FlexSpec {
    val row = props.keyword("direction", "column") == "row"
    val gap = gapOf(props.keyword("gap", "m"))
    val align = props.keyword("align", "stretch")
    val wrap = props.bool("wrap")
    val justify = props.keyword("justify", "start").let { if (card == null && wrap && it == "between") "start" else it }
    val padding = when (card) {
        null -> 0.dp
        "clear" -> 4.dp
        else -> 16.dp
    }
    return FlexSpec(row, gap, align, justify, wrap, padding, fullWidth = card != null)
}

private fun stack(props: PropReader, element: Element, card: String?): @Composable (Modifier) -> Unit {
    val children = props.list("children")
    val spec = stackSpec(props, card)
    val row = spec.row
    fun child(index: Int): Element? = (children[index] as? PropValue.ElementValue)?.element
    return { modifier ->
        val colors = MaterialTheme.colorScheme
        val surface = when (card) {
            null, "clear" -> null
            // Material 3's filled card.
            "sunk" -> BoxSurface(colors.surfaceContainerHighest, MaterialTheme.shapes.medium)
            // Material 3's elevated card.
            else -> BoxSurface(colors.surfaceContainerLow, MaterialTheme.shapes.medium, elevated = true)
        }
        val content = @Composable {
            FlexBox(
                count = children.size,
                spec = spec,
                modifier = if (card != null) modifier.semantics { isTraversalGroup = true } else modifier,
                surface = surface,
                owner = element,
                element = ::child,
                grows = { row && child(it)?.typeName == "Card" },
            ) { Item(children[it]) }
        }
        if (surface != null) CompositionLocalProvider(LocalContentColor provides colors.onSurface, content) else content()
    }
}

/**
 * A Stack's or Card's min-content, as its container measures it
 * ([FlexBox]'s minimum width): its items' minimums side by side with the
 * gaps in a row that doesn't wrap, the widest otherwise, and its padding.
 */
private fun ownStack(scope: OwnMin, props: PropReader, card: String?): Own {
    val spec = stackSpec(props, card)
    var sum = 0
    var widest = 0
    var count = 0
    for (item in props.list("children")) {
        val min = scope.itemMin(item) ?: continue
        sum += min
        widest = maxOf(widest, min)
        count++
    }
    val gap = scope.px(spec.gap)
    val pad = scope.px(spec.padding)
    val content = if (spec.row && !spec.wrap) sum + gap * (count - 1).coerceAtLeast(0) else widest
    return Own(ItemKind.Container(2 * pad), content + 2 * pad)
}

/** A list item: an element drawn as an element, text as text, null as nothing, anything else summarised. */
@Composable
internal fun Item(value: PropValue) {
    when {
        value is PropValue.ElementValue -> ElementView(value.element)
        value is PropValue.Scalar && value.json == JsonNull -> Unit
        value is PropValue.Scalar && value.json.isString ->
            OpenUIText(value.json.content, MaterialTheme.typography.bodyLarge)
        value is PropValue.Expression ->
            PieceText(TextPiece.Dynamic(summary(value)), MaterialTheme.typography.bodyLarge)
        else -> OpenUIText(
            summary(value),
            MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            Modifier,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun cardHeader(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    val texts = listOfNotNull(props.optionalText("title").unlessEmpty()?.let { it to true }, props.optionalText("subtitle").unlessEmpty()?.let { it to false })
    return { modifier ->
        FlexBox(texts.size, FlexSpec(row = false, gap = 2.dp, align = "stretch", justify = "start", wrap = false), modifier, owner = element) { index ->
            val (text, title) = texts[index]
            if (title) {
                PieceText(text, MaterialTheme.typography.titleMedium, Modifier.semantics { heading() })
            } else {
                PieceText(text, MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun ownCardHeader(scope: OwnMin, props: PropReader): Own {
    val title = props.optionalText("title").unlessEmpty()?.let { scope.pieceMin(it, scope.typography.titleMedium) } ?: 0
    val subtitle = props.optionalText("subtitle").unlessEmpty()?.let { scope.pieceMin(it, scope.typography.bodyMedium) } ?: 0
    return Own(ItemKind.Container(0), maxOf(title, subtitle))
}

// Callouts and tags

/**
 * A status's colours. Material 3's colour scheme has one status role,
 * error; for info, success and warning, which upstream also shows, this
 * uses fixed hues with a light and a dark form, picked by the theme's
 * surface. Neutral is the theme's own surface and outline.
 */
private class Tone(val container: Color, val content: Color, val accent: Color)

@Composable
private fun toneOf(variant: String): Tone {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    fun fixed(light: Long, lightAccent: Long, darkContainer: Long, darkAccent: Long) =
        if (dark) Tone(Color(darkContainer), colors.onSurface, Color(darkAccent))
        else Tone(Color(light), colors.onSurface, Color(lightAccent))
    return when (variant) {
        "info" -> fixed(0xFFDCE8FF, 0xFF1F5AA6, 0xFF1B2A44, 0xFF9EC2FF)
        "success" -> fixed(0xFFDDF3E0, 0xFF1B6E2E, 0xFF1E3A24, 0xFF8BD69A)
        "warning" -> fixed(0xFFFFEFD5, 0xFF8A5100, 0xFF3D2E12, 0xFFFFC266)
        "danger" -> Tone(colors.errorContainer, colors.onErrorContainer, colors.error)
        else -> Tone(colors.surfaceContainerHigh, colors.onSurface, colors.outlineVariant)
    }
}

/** The status a look names, for TalkBack; null for neutral. */
private fun statusOf(look: String): String? = when (look) {
    "info" -> "Info"
    "success" -> "Success"
    "warning" -> "Warning"
    "danger" -> "Danger"
    else -> null
}

/**
 * The look a callout's variant word draws, as upstream maps it. Callout
 * (genui-lib Callout/index.tsx): info, warning, success and neutral as
 * named, error as warning, and anything else, absent included, as info.
 * TextCallout passes its word through, neutral when absent; a word with no
 * look of its own is drawn neutral, as upstream's base style is.
 */
private fun calloutLook(typeName: String, variant: String?): String = if (typeName == "Callout") {
    when (variant) {
        "info", "warning", "success", "neutral" -> variant
        "error" -> "warning"
        else -> "info"
    }
} else {
    when (variant) {
        "info", "warning", "success", "danger" -> variant
        else -> "neutral"
    }
}

/**
 * Callout (and TextCallout): a title and a description on the look's
 * colours, the full width it is given. Upstream draws no icon, and neither
 * does this; with neither text, it is drawn empty, as upstream draws it.
 * TalkBack reads it as one item, with the status as its state.
 */
private val calloutPadding = 12.dp

private fun callout(props: PropReader, element: Element): @Composable (Modifier) -> Unit {
    val look = calloutLook(element.typeName, (props.value("variant") as? PropValue.Scalar)?.json?.takeIf(JsonPrimitive::isString)?.content)
    val texts = listOfNotNull(props.optionalText("title").unlessEmpty()?.let { it to true }, props.optionalText("description").unlessEmpty()?.let { it to false })
    return { modifier ->
        val tone = toneOf(look)
        val status = statusOf(look)
        CompositionLocalProvider(LocalContentColor provides tone.content) {
            FlexBox(
                count = texts.size,
                spec = FlexSpec(row = false, gap = 2.dp, align = "stretch", justify = "start", wrap = false, padding = calloutPadding, fullWidth = true),
                modifier = modifier.semantics(mergeDescendants = true) { if (status != null) stateDescription = status },
                surface = BoxSurface(tone.container, MaterialTheme.shapes.medium, border = tone.accent),
                owner = element,
            ) { index ->
                val (text, title) = texts[index]
                PieceText(text, if (title) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun ownCallout(scope: OwnMin, props: PropReader): Own {
    val pad = scope.px(calloutPadding)
    val title = props.optionalText("title").unlessEmpty()?.let { scope.pieceMin(it, scope.typography.titleSmall) } ?: 0
    val description = props.optionalText("description").unlessEmpty()?.let { scope.pieceMin(it, scope.typography.bodyMedium) } ?: 0
    return Own(ItemKind.Container(2 * pad), maxOf(title, description) + 2 * pad)
}

/**
 * Tag: a short label on the status's colours, with its icon element, if
 * any, drawn before it as any element is. TalkBack reads it as one item,
 * the whole label. In a row it is as wide as its label, as upstream's; in a
 * column that stretches its items, as wide as the column, as upstream's flex
 * box is. Never wider than it is given: upstream's tag is `max-width: 100%;
 * overflow: hidden` with its label on one line cut with an ellipsis
 * (tag.css), so a row may shrink it, and its label is cut the same way.
 */
private fun tag(props: PropReader): @Composable (Modifier) -> Unit {
    val text = props.text("text")
    val icon = props.optionalElement("icon")
    val size = props.keyword("size", "md")
    val variant = props.keyword("variant", "neutral").let { if (it in setOf("info", "success", "warning", "danger")) it else "neutral" }
    return { modifier ->
        val tone = toneOf(variant)
        val status = statusOf(variant)
        val typography = MaterialTheme.typography
        val style = when (size) {
            "sm" -> typography.labelSmall
            "lg" -> typography.labelLarge
            else -> typography.labelMedium
        }
        Row(
            // Its intrinsic sizes capped at what Constraints hold (Fit.kt), outside its padding.
            modifier
                .fitIntrinsics()
                .layoutId(ItemKind.Clips)
                .semantics(mergeDescendants = true) { if (status != null) stateDescription = status }
                .background(tone.container, RoundedCornerShape(50))
                .border(1.dp, tone.accent, RoundedCornerShape(50))
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon?.let { ElementView(it) }
            PieceText(
                text,
                style,
                Modifier.weight(1f, fill = false),
                color = if (variant == "neutral") LocalContentColor.current else tone.accent,
                oneLine = true,
            )
        }
    }
}

// The fallback

/** The default fallback's padding beside its name. */
internal val unknownPadding = 8.dp

/** The default fallback: the component's name in an outlined box, so nothing is dropped silently. */
@Composable
internal fun UnknownElement(element: Element, modifier: Modifier) {
    OpenUIText(
        element.typeName,
        MaterialTheme.typography.labelMedium,
        modifier
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
            .padding(horizontal = unknownPadding, vertical = 4.dp),
        MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
