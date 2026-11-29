package dev.openui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.dp

/**
 * Draws a live program's evaluated tree, and redraws when it changes;
 * nothing while it has no root. When the core cut what is shown at a limit
 * ([LiveProgram.sizeLimited], [LiveProgram.depthLimited]), a notice above
 * the tree says so, in the words the Viewer uses, so a cut drawn this way is
 * never silent. The overload that takes an [Element] draws only that element
 * and no notice. While it is on screen the live program's queries run;
 * when the last drawing of it leaves the screen they pause ([queriesPaused]).
 *
 * Each element is drawn as [LocalElementDrawing] says: an app's own
 * component first, then the composable its component was defined with,
 * then this library's base components, and otherwise the fallback; see
 * [ElementDrawing].
 */
@Composable
public fun ElementView(live: LiveProgram, modifier: Modifier = Modifier) {
    QueriesFollowTheScreen(live)
    CompositionLocalProvider(LocalLibrary provides live.library, LocalLiveProgram provides live) { LiveTree(live, modifier) }
}

@Composable
private fun LiveTree(live: LiveProgram, modifier: Modifier) {
    val root = live.root
    val notices = listOfNotNull(
        "Cut at the size limit".takeIf { live.sizeLimited },
        "Cut at the depth limit".takeIf { live.depthLimited },
    )
    // One column as upstream's page is: the root as wide as it is, and a
    // tree too tall to be laid out whole scrolls itself (FlexBox).
    FlexBox(
        count = notices.size + if (root != null) 1 else 0,
        spec = FlexSpec(row = false, gap = 0.dp, align = "stretch", justify = "start", wrap = false),
        modifier = modifier,
        // The root's element, so a container knows it behind an app's wrapper (OwnMin).
        element = { if (it >= notices.size) root else null },
    ) { index ->
        if (index < notices.size) LimitNotice(notices[index]) else root?.let { ElementView(it) }
    }
}

/** A Material 3 notice that what is shown is not the whole program: this library's own, a container to the column it is in. */
@Composable
private fun LimitNotice(text: String) {
    Surface(
        Modifier.layoutId(ItemKind.Container(0)).fillMaxWidth().padding(bottom = 8.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/**
 * How an app changes the drawing, at three levels, as OpenUINative's
 * `ElementDrawing`: set it with `CompositionLocalProvider(LocalElementDrawing
 * provides ...)` around `ElementView`. Every element of the tree, a child a
 * defined composable draws with `ElementView(child)` included, is drawn
 * with the one in place where it is drawn.
 *
 * With nothing given, an element is drawn by the composable its component
 * was defined with (`defineComponent`), or as one of this library's base
 * components, unwrapped, and an element nothing can draw is a labelled box.
 */
public class ElementDrawing(
    /**
     * The app's own components, asked first for every element: what draws
     * [Element], or null to leave it to the library. Not a composable
     * itself, so it decides from the element alone.
     */
    public val component: (Element) -> (@Composable () -> Unit)? = { null },
    /**
     * Wraps every element that is drawn, by the app's component, a defined
     * composable or a base component; [content] draws it. Not called for the
     * fallback. Null draws each as it is.
     *
     * Every layout node a wrapper adds is added at every level of a nested
     * tree, and Compose lays a tree out on the main thread's stack, so a
     * heavier wrapper lowers the depth an app can draw. Measured on the
     * arm64 API 36 emulator: with no wrapper, 256 nested Cards, Stacks or the
     * two in turn draw (300 Cards and 400 Stacks run out of stack); with a
     * wrapper adding one `Box` per level, 127 Cards draw, also inside a
     * Scaffold and a LazyColumn, and 150 run out. The core admits 128 levels.
     */
    public val wrapper: (@Composable (element: Element, content: @Composable () -> Unit) -> Unit)? = null,
    /**
     * Draws an element nothing else could: an unknown component, or a base
     * component whose props it can't draw. The default is the component's
     * name in an outlined box, so nothing is dropped silently.
     */
    public val fallback: @Composable (Element) -> Unit = defaultFallback,
)

/** The default fallback, [UnknownElement]: this library's own text, which a container knows behind an app's wrapper (OwnMin). */
internal val defaultFallback: @Composable (Element) -> Unit = { UnknownElement(it, Modifier) }

/** The [ElementDrawing] that `ElementView` draws with: the default one unless an app provides its own. */
public val LocalElementDrawing: ProvidableCompositionLocal<ElementDrawing> =
    staticCompositionLocalOf { ElementDrawing() }

/**
 * Draws an element, as [LocalElementDrawing] says (see [ElementDrawing]):
 * the app's own component when it has one for it; otherwise the composable
 * its component was defined with (`defineComponent`), when drawn inside
 * `ElementView(live)` on that library, so a defined composable can draw its
 * children with `ElementView(child)`; otherwise, also for a component the
 * library declared without a composable, as one of this library's base
 * components when it knows the component and can draw its props; and
 * otherwise with the fallback. The base components are Material 3 and follow
 * the app's Material theme. An element still arriving
 * ([Element.partial]) whose props aren't all there yet is drawn with what
 * it has, not as the fallback.
 *
 * This draws the element alone. It knows nothing of the live program the
 * element came from, so it draws no notice when that program was cut at a
 * limit; a caller drawing a live program's root this way reads
 * [LiveProgram.sizeLimited] and [LiveProgram.depthLimited] and shows the cut itself.
 */
@Composable
public fun ElementView(element: Element, modifier: Modifier = Modifier) {
    val drawing = LocalElementDrawing.current
    val app = drawing.component(element)
    if (app != null) {
        Wrapped(drawing, element, modifier) { app() }
        return
    }
    val defined = LocalLibrary.current?.drawings?.get(element.typeName)
    if (defined != null) {
        Wrapped(drawing, element, modifier) { defined(element) }
        return
    }
    val base = baseComponent(element) ?: controlComponent(element)
    if (base != null) {
        val wrapper = drawing.wrapper
        when {
            wrapper == null -> base(modifier)
            modifier == Modifier -> wrapper(element) { base(Modifier) }
            else -> Box(modifier) { wrapper(element) { base(Modifier) } }
        }
        return
    }
    if (modifier == Modifier) {
        drawing.fallback(element)
    } else {
        Box(modifier) { drawing.fallback(element) }
    }
}

/**
 * [content] in the app's wrapper, if any. With a [modifier], laid out as one
 * node so it applies to all of it; with none, no node is added, since every
 * node a level adds costs main-thread stack in a deep tree (FlexBox).
 */
@Composable
private fun Wrapped(drawing: ElementDrawing, element: Element, modifier: Modifier, content: @Composable () -> Unit) {
    val wrapper = drawing.wrapper
    if (modifier == Modifier) {
        if (wrapper == null) content() else wrapper(element, content)
        return
    }
    Box(modifier) {
        if (wrapper == null) content() else wrapper(element, content)
    }
}
