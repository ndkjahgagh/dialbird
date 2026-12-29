package com.dialbird.app.ui.guide

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

// Two text lines, the live progress track and the card's inner spacing.
internal fun guideTvRowMinimumHeight(scale: Float, tallScript: Boolean, compact: Boolean): Float {
    val lines = (if (tallScript) 18f else 16f) + 14f
    return (lines * scale.coerceAtLeast(1f) + if (compact) 14f else 18f).coerceAtLeast(48f)
}

// Only the time header measures the ScrollState. A recycled row must never
// change the range, cancel a fling or register a second accessibility slider.
// Apply pan strictly inside the graphics layer block so dragging/flinging never
// re-runs measure, placement, or row display-list recording.
internal fun Modifier.followTimeline(pan: ScrollState, gridWidth: Dp): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val viewport = constraints.maxWidth
        val width = gridWidth.roundToPx().coerceAtLeast(viewport)
        val child = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
        val maxPan = (width - viewport).coerceAtLeast(0)
        val dirSign = if (layoutDirection == LayoutDirection.Rtl) 1f else -1f
        layout(viewport, child.height) {
            child.placeRelativeWithLayer(0, 0) {
                translationX = dirSign * pan.value.coerceIn(0, maxPan).toFloat()
            }
        }
    }

internal fun Modifier.dragTimeline(pan: ScrollState, isRtl: Boolean): Modifier =
    scrollable(state = pan, orientation = Orientation.Horizontal, reverseDirection = !isRtl)

internal fun timelineLabelShift(panPx: Int, startPx: Int, availablePx: Int): Int =
    (panPx - startPx).coerceIn(0, availablePx.coerceAtLeast(0))

// Shift just the label, never the focus bounds, progress rail or hit region.
// Exact right-edge wrapping runs only at rest; during pan/fling/scroll, measure
// stays constant and only a graphics-layer translationX updates per frame so
// neither the cell nor its parent row re-records its display list.
internal fun Modifier.visibleTimelineLabel(
    pan: ScrollState,
    gridWidth: Dp,
    startFraction: Double,
): Modifier = layout { measurable, constraints ->
    val start = (gridWidth.roundToPx() * startFraction).roundToInt()
    val moving = pan.isScrollInProgress
    val viewport = pan.viewportSize
    val margin = 20.dp.roundToPx()
    val offset = if (moving) 0 else pan.value
    val shift = timelineLabelShift(offset, start, constraints.maxWidth)
    val visibleWidth = when {
        viewport <= 0 -> constraints.maxWidth
        moving -> (viewport - margin).coerceAtLeast(0)
        else -> (viewport - (start - offset).coerceAtLeast(0) - margin).coerceAtLeast(0)
    }
    val width = minOf(constraints.maxWidth - shift, visibleWidth)
    // At a clipped edge, two lines of just a few letters split even short words.
    // Give the 13sp title a single ellipsized line below three em. Use the actual
    // scaled font size so wider cells regain both lines as soon as the pan settles.
    val clipped = !moving && width > 0 && width < constraints.maxWidth
    val height = if (clipped && width < 3 * 13.sp.toPx()) {
        21.sp.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
    } else {
        constraints.maxHeight
    }
    val child = measurable.measure(constraints.copy(minWidth = 0, maxWidth = width, maxHeight = height))
    val maxShift = (constraints.maxWidth - child.width).coerceAtLeast(0)
    val dirSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    layout(constraints.maxWidth, child.height) {
        child.placeRelativeWithLayer(0, 0) {
            val x = if (moving) timelineLabelShift(pan.value, start, maxShift) else shift
            translationX = dirSign * x.toFloat()
        }
    }
}
