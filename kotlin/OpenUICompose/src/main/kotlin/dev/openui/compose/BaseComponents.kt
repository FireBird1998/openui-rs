package dev.openui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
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
 * The base component that draws [element], or null when this library has
 * none of its name or can't draw its props (then the fallback draws it).
 * The props are read here, before anything is drawn, as OpenUINative's
 * `NativeComponents.view` reads them.
 */
internal fun baseComponent(element: Element): (@Composable (Modifier) -> Unit)? {
    val props = PropReader(element)
    return try {
        when (element.typeName) {
            "TextContent" -> textContent(props)
            "Stack" -> stack(props, card = null)
            "Card" -> stack(props, card = props.keyword("variant", "card"))
            "CardHeader" -> cardHeader(props)
            "Callout", "TextCallout" -> callout(props)
            "Tag" -> tag(props)
            else -> null
        }
    } catch (_: Unusable) {
        null
    }
}

/**
 * Reads an element's props for a base component, as OpenUINative's
 * `PropReader`: a prop the component needs must be there and of the right
 * type, or the element is drawn by the fallback. While the element is still
 * arriving ([Element.partial]), a missing prop reads as empty, so it doesn't
 * flip between the fallback and the component mid-stream. A style prop with
 * an unknown value takes its default.
 */
private class PropReader(val element: Element) {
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

    fun optionalElement(name: String): Element? = when (val value = value(name)) {
        null -> null
        is PropValue.ElementValue -> value.element
        else -> throw Unusable
    }
}

/** Thrown while reading props a base component can't draw. */
private object Unusable : RuntimeException(null, null, false, false)

/** Text a base component shows: literal, or an expression that wasn't evaluated, shown as its source. */
private sealed interface TextPiece {
    val text: String

    data class Literal(override val text: String) : TextPiece
    data class Dynamic(override val text: String) : TextPiece
}

/**
 * [piece] in [style]. Text not evaluated is shown in italics in the
 * secondary text colour, as OpenUINative shows it.
 */
@Composable
private fun PieceText(piece: TextPiece, style: TextStyle, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    when (piece) {
        is TextPiece.Literal -> OpenUIText(piece.text, style, modifier, color)
        is TextPiece.Dynamic -> OpenUIText(
            piece.text,
            style.copy(fontStyle = FontStyle.Italic),
            modifier,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// Text and layout

private fun textContent(props: PropReader): @Composable (Modifier) -> Unit {
    val text = props.text("text")
    val size = props.keyword("size", "default")
    return { modifier ->
        val typography = MaterialTheme.typography
        val style = when (size) {
            "small" -> typography.bodyMedium
            "large" -> typography.titleLarge
            "small-heavy" -> typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
            "large-heavy" -> typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
            else -> typography.bodyLarge
        }
        PieceText(text, style, modifier.fillMaxWidth())
    }
}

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

/** Stack, and Card, which is a stack on a Material 3 card ([card] is its variant; null for a plain stack). */
private fun stack(props: PropReader, card: String?): @Composable (Modifier) -> Unit {
    val children = props.list("children")
    val row = props.keyword("direction", "column") == "row"
    val gap = gapOf(props.keyword("gap", "m"))
    val align = props.keyword("align", if (row) "start" else "stretch")
    val justify = props.keyword("justify", "start")
    val wrap = props.bool("wrap")
    return { modifier ->
        when (card) {
            null -> Flex(children, row, gap, align, justify, wrap, modifier)
            "sunk" -> Card(
                modifier.fillMaxWidth().semantics { isTraversalGroup = true },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
            ) { Flex(children, row, gap, align, justify, wrap, Modifier.padding(16.dp)) }
            "clear" -> Box(modifier.fillMaxWidth().semantics { isTraversalGroup = true }.padding(4.dp)) {
                Flex(children, row, gap, align, justify, wrap, Modifier)
            }
            else -> ElevatedCard(modifier.fillMaxWidth().semantics { isTraversalGroup = true }) {
                Flex(children, row, gap, align, justify, wrap, Modifier.padding(16.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Flex(
    children: List<PropValue>,
    row: Boolean,
    gap: Dp,
    align: String,
    justify: String,
    wrap: Boolean,
    modifier: Modifier,
) {
    if (!row) {
        Column(
            modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(gap),
            horizontalAlignment = when (align) {
                "center" -> Alignment.CenterHorizontally
                "end" -> Alignment.End
                else -> Alignment.Start
            },
        ) {
            val stretch = if (align == "stretch") Modifier.fillMaxWidth() else Modifier
            children.forEach { Item(it, stretch) }
        }
        return
    }
    val arrangement = when (justify) {
        "center" -> Arrangement.spacedBy(gap, Alignment.CenterHorizontally)
        "end" -> Arrangement.spacedBy(gap, Alignment.End)
        "between" -> Arrangement.SpaceBetween
        "around" -> Arrangement.SpaceAround
        "evenly" -> Arrangement.SpaceEvenly
        else -> Arrangement.spacedBy(gap)
    }
    if (wrap) {
        FlowRow(
            modifier.fillMaxWidth(),
            horizontalArrangement = arrangement,
            verticalArrangement = Arrangement.spacedBy(gap),
        ) { children.forEach { Item(it, Modifier) } }
        return
    }
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = arrangement,
        verticalAlignment = when (align) {
            "center" -> Alignment.CenterVertically
            "end" -> Alignment.Bottom
            else -> Alignment.Top
        },
    ) {
        children.forEach { child ->
            // At the start, children share the row as OpenUINative's do;
            // otherwise each takes its own width and the row arranges them.
            var each: Modifier = if (justify == "start") Modifier.weight(1f) else Modifier
            if (align == "baseline") each = each.alignByBaseline()
            Item(child, each)
        }
    }
}

/** A list item: an element drawn as an element, text as text, null as nothing, anything else summarised. */
@Composable
private fun Item(value: PropValue, modifier: Modifier) {
    when {
        value is PropValue.ElementValue -> ElementView(value.element, modifier)
        value is PropValue.Scalar && value.json == JsonNull -> Unit
        value is PropValue.Scalar && value.json.isString ->
            OpenUIText(value.json.content, MaterialTheme.typography.bodyLarge, modifier)
        value is PropValue.Expression ->
            PieceText(TextPiece.Dynamic(summary(value)), MaterialTheme.typography.bodyLarge, modifier)
        else -> OpenUIText(
            summary(value),
            MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            modifier,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun cardHeader(props: PropReader): @Composable (Modifier) -> Unit {
    val title = props.optionalText("title")
    val subtitle = props.optionalText("subtitle")
    return { modifier ->
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            title?.let { PieceText(it, MaterialTheme.typography.titleMedium, Modifier.semantics { heading() }) }
            subtitle?.let {
                PieceText(it, MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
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
        "error", "danger" -> Tone(colors.errorContainer, colors.onErrorContainer, colors.error)
        else -> Tone(colors.surfaceContainerHigh, colors.onSurface, colors.outlineVariant)
    }
}

/** The status a variant word names, for TalkBack; null for neutral or a word with no status. */
private fun statusOf(variant: String): String? = when (variant) {
    "info" -> "Info"
    "success" -> "Success"
    "warning" -> "Warning"
    "error" -> "Error"
    "danger" -> "Danger"
    else -> null
}

/**
 * Callout (and TextCallout): a title and a description on the status's
 * colours. Upstream draws no icon, and neither does this. TalkBack reads it
 * as one item, with the status as its state.
 */
private fun callout(props: PropReader): @Composable (Modifier) -> Unit {
    val variant = props.keyword("variant", "neutral")
    val title = props.optionalText("title")
    val description = props.optionalText("description")
    if (title == null && description == null && !props.element.partial) throw Unusable
    return { modifier ->
        val tone = toneOf(variant)
        val status = statusOf(variant)
        Surface(
            modifier.fillMaxWidth().semantics(mergeDescendants = true) {
                if (status != null) stateDescription = status
            },
            shape = MaterialTheme.shapes.medium,
            color = tone.container,
            contentColor = tone.content,
            border = BorderStroke(1.dp, tone.accent),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                title?.let { PieceText(it, MaterialTheme.typography.titleSmall) }
                description?.let { PieceText(it, MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

/**
 * Tag: a short label on the status's colours, with its icon element, if
 * any, drawn before it as any element is. TalkBack reads it as one item.
 */
private fun tag(props: PropReader): @Composable (Modifier) -> Unit {
    val text = props.text("text")
    val icon = props.optionalElement("icon")
    val size = props.keyword("size", "md")
    val variant = props.keyword("variant", "neutral")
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
            modifier
                .semantics(mergeDescendants = true) { if (status != null) stateDescription = status }
                .background(tone.container, RoundedCornerShape(50))
                .border(1.dp, tone.accent, RoundedCornerShape(50))
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon?.let { ElementView(it) }
            PieceText(text, style, color = if (variant == "neutral") LocalContentColor.current else tone.accent)
        }
    }
}

// The fallback

/** The default fallback: the component's name in an outlined box, so nothing is dropped silently. */
@Composable
internal fun UnknownElement(element: Element, modifier: Modifier) {
    OpenUIText(
        element.typeName,
        MaterialTheme.typography.labelMedium,
        modifier
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
