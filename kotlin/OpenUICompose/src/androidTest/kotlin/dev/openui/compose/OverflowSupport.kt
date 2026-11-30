package dev.openui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp

/*
 * What #262's overflow tests share: the trees the round-5 review cut, the
 * app wrappers that cut them, and how a text is read back: its box (the
 * width its parent gave it), where it is laid out (unclipped bounds) and its
 * ink on the screenshot.
 */

/**
 * Tree 1: two growing Cards in a row; the first holds a row of three words
 * wider together than the Card, which spill out of it toward the second
 * Card (the known hidden-ink case: the spill lies under the next Card's
 * opaque surface until #317 removes the default Card's surface; CSS paints
 * flex items atomically in order-modified document order, CSS Flexible Box
 * Layout Level 1 section 4.3, so a later opaque item covers it there too, and
 * upstream shows it only because its default Card is transparent).
 */
const val tree1 = "root = Stack([Card([Stack([TextContent(\"Alphabetical\"), TextContent(\"Bravissimo\"), TextContent(\"Charleston\")], \"row\")]), Card([TextContent(\"x\")])], \"row\")"
val tree1Row = listOf("Alphabetical", "Bravissimo", "Charleston")
val tree1Texts = tree1Row + "x"

/** Tree 2: a row of four words eight Cards deep, wider together than the room the Cards' padding leaves. */
val tree2: String = run {
    var inner = "Stack([TextContent(\"Alpha\"), TextContent(\"Bravo\"), TextContent(\"Charlie\"), TextContent(\"Delta\")], \"row\")"
    repeat(8) { inner = "Card([$inner])" }
    "root = $inner"
}
val tree2Row = listOf("Alpha", "Bravo", "Charlie", "Delta")

/** Tree 3: one word [depth] Cards deep. */
fun tree3(depth: Int): String {
    var inner = "TextContent(\"deepest\")"
    repeat(depth) { inner = "Card([$inner])" }
    return "root = $inner"
}

/** An app's wrapper, by name, as the round-5 review drew them. */
val boxWrapper = ElementDrawing(wrapper = { _, content -> Box { content() } })
val withConstraintsWrapper = ElementDrawing(wrapper = { _, content -> BoxWithConstraints { content() } })

/** A LazyRow around each text (a LazyRow around every element nests horizontal scrollers, which Compose refuses either way). */
val lazyRowAroundTexts = ElementDrawing(wrapper = { element, content ->
    if (element.typeName == "TextContent") LazyRow { item { content() } } else content()
})

/** A fixed 50 dp width around each text: the wrapper's own size, which squeezes the text inside it. */
val fixedWidthAroundTexts = ElementDrawing(wrapper = { element, content ->
    if (element.typeName == "TextContent") Box(Modifier.width(50.dp)) { content() } else content()
})

/** A drawn text: the width its parent gave its node, where it is laid out (unclipped, in the root's coordinates) and its ink. */
class DrawnText(val name: String, val box: Int, val rect: Rect, val ink: Int) {
    override fun toString() = "$name:box=$box,l=${rect.left.toInt()},w=${rect.width.toInt()},h=${rect.height.toInt()},ink=$ink"
}

/** Every node drawing exactly [name], read back. */
fun ComposeTestRule.drawnTexts(name: String): List<DrawnText> =
    onAllNodesWithText(name, useUnmergedTree = true).fetchSemanticsNodes().map { node ->
        val rect = node.unclippedBoundsInRoot()
        DrawnText(name, node.layoutInfo.width, rect, inkIn(rect))
    }

/** The one node drawing [name]. */
fun ComposeTestRule.drawnText(name: String): DrawnText {
    val all = drawnTexts(name)
    check(all.size == 1) { "one node draws $name, not ${all.size}" }
    return all.single()
}

/** Whether two laid-out rects share any area. */
fun Rect.overlaps(other: Rect): Boolean =
    left < other.right && other.left < right && top < other.bottom && other.top < bottom &&
        width > 0f && height > 0f && other.width > 0f && other.height > 0f

/**
 * How many times a position read frame after frame changed: every change
 * counts, so a return to an earlier position (A, B, A) is two moves, which
 * counting distinct positions would call one.
 */
fun <T> movesIn(positions: List<T>): Int = positions.zipWithNext().count { (a, b) -> a != b }
