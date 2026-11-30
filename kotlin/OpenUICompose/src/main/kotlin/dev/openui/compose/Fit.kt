package dev.openui.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.Constraints

/*
 * The one file of this library that builds Compose `Constraints`, and the
 * caps on every intrinsic size it reports (#262). `Constraints` pack four
 * sizes into 64 bits: a width and a height that don't fit together throw
 * when built ("Can't represent a width of ... and height of ..."), whether
 * the library builds them or Compose builds them from a size the library
 * reported (`Modifier.width(IntrinsicSize.Min)` makes
 * `Constraints.fixedWidth` of the reported minimum). #262 met it with a word
 * of 2,000 W's, with a Card's floor at density 256, and with a host asking
 * the minimum width of a 356,000 px word. `ConstraintsSourceTest` fails on
 * any `Constraints` built anywhere else in the library.
 */

/**
 * Every `Constraints` this library builds from a bound and a floor or a
 * minimum, fitted: `fitPrioritizingWidth` keeps the width (up to 262,142
 * px, the most any width can be) and lowers the height to what fits beside it.
 */
internal fun fitConstraints(minWidth: Int, maxWidth: Int, minHeight: Int, maxHeight: Int): Constraints =
    Constraints.fitPrioritizingWidth(minWidth, maxWidth, minHeight, maxHeight)

/** [width], an intrinsic width this library reports, at most the widest `Constraints` hold beside [height] (262,142 px beside an unbounded one). */
internal fun fitIntrinsicWidth(width: Int, height: Int): Int =
    if (width <= 0) width else Constraints.fitPrioritizingHeight(0, width, 0, height).maxWidth

/** [height], an intrinsic height this library reports, at most the tallest `Constraints` hold beside [width] (262,142 px beside an unbounded one). */
internal fun fitIntrinsicHeight(height: Int, width: Int): Int =
    if (height <= 0) height else fitConstraints(0, width, 0, height).maxHeight

/**
 * A node's four intrinsic sizes through [fitIntrinsicWidth] and
 * [fitIntrinsicHeight]; measuring passes through unchanged. For a leaf whose
 * layout is Compose's own (a Material `Text`, a `Row`): it adds a modifier
 * node, so it is never put on a container, which would add one per level of
 * a deep tree.
 */
internal fun Modifier.fitIntrinsics(): Modifier = this then FitIntrinsicsElement

private data object FitIntrinsicsElement : ModifierNodeElement<FitIntrinsicsNode>() {
    override fun create() = FitIntrinsicsNode()
    override fun update(node: FitIntrinsicsNode) = Unit
}

private class FitIntrinsicsNode : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        fitIntrinsicWidth(measurable.minIntrinsicWidth(height), height)

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        fitIntrinsicWidth(measurable.maxIntrinsicWidth(height), height)

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        fitIntrinsicHeight(measurable.minIntrinsicHeight(width), width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int =
        fitIntrinsicHeight(measurable.maxIntrinsicHeight(width), width)
}
