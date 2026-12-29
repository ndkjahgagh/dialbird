package com.dialbird.app.ui.multiview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.vm.ProfileController
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

private val MultiViewPresetJson = Json { ignoreUnknownKeys = true }

/**
 * Restricted sessions only see presets whose channels are all allowed. Otherwise every preset is
 * listed: loading skips unavailable channels, and an unusable preset must remain deletable.
 */
internal fun filterVisibleMultiViewPresets(
    presets: List<MultiViewPresetEntity>,
    isRestricted: Boolean,
    activeProfile: UserProfileEntity,
    effectiveParentRules: ParentRules,
    allEnabledChannels: List<ChannelEntity>,
    sources: List<PlaylistSourceEntity>,
    channelPrefs: Map<String, ChannelPrefEntity>,
): List<MultiViewPresetEntity> {
    if (!isRestricted) return presets
    if (presets.isEmpty() || allEnabledChannels.isEmpty()) return emptyList()
    val sourcesById = sources.associateBy { it.id }
    val allowedIds = HashSet<String>(allEnabledChannels.size)
    for (ch in allEnabledChannels) {
        val pref = channelPrefs[ch.channelId]
        if (pref?.hidden != true &&
            ch.visibility != "hidden" &&
            ParentalGate.allowsChannel(ch, effectiveParentRules, pref?.customGroup) &&
            ProfileController.allowsChannel(ch, activeProfile, pref?.customGroup, sourcesById[ch.sourceId]?.sourceType)
        ) {
            allowedIds.add(ch.channelId)
        }
    }
    return presets.filter { preset ->
        val ids = runCatching {
            MultiViewPresetJson.decodeFromString<List<String>>(preset.channelIdsJson)
        }.getOrDefault(emptyList())
        ids.isNotEmpty() && ids.all { it in allowedIds }
    }
}

internal fun PlatformFoldingState.relativeHingeRect(origin: IntOffset): IntRect = IntRect(
    left = boundsLeft - origin.x,
    top = boundsTop - origin.y,
    right = boundsRight - origin.x,
    bottom = boundsBottom - origin.y,
)

@Composable
fun AdaptiveTileLayout(
    layoutKey: String,
    modifier: Modifier,
    separating: PlatformFoldingState?,
    containerOrigin: IntOffset? = null,
    primaryTileIndex: Int = 0,
    zoomedTileIndex: Int? = null,
    tvSafeArea: Boolean = false,
    content: @Composable () -> Unit,
) {
    var measuredOrigin by remember { mutableStateOf(IntOffset.Zero) }
    val effectiveOrigin = containerOrigin ?: measuredOrigin
    val positionedMod = if (separating != null && containerOrigin == null) {
        modifier.onGloballyPositioned { coordinates ->
            val point = coordinates.positionInWindow()
            val next = IntOffset(point.x.roundToInt(), point.y.roundToInt())
            if (next != measuredOrigin) measuredOrigin = next
        }
    } else {
        modifier
    }
    Layout(
        content = content,
        modifier = positionedMod,
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val hinge = separating?.relativeHingeRect(effectiveOrigin)
        val regions = computeMultiViewTileRegions(
            layout = layoutKey,
            width = width,
            height = height,
            count = children.size,
            gap = 4.dp.roundToPx(),
            hinge = hinge,
            verticalHinge = separating?.isVerticalOrientation == true,
            primaryTileIndex = primaryTileIndex,
            zoomedTileIndex = zoomedTileIndex,
            tvSafeArea = tvSafeArea,
        )
        val placeables = children.mapIndexed { idx, child ->
            val rect = regions.getOrElse(idx) { IntRect(0, 0, 0, 0) }
            child.measure(Constraints.fixed(rect.width.coerceAtLeast(0), rect.height.coerceAtLeast(0)))
        }
        layout(width, height) {
            // Use physical coordinates (`place`) so RTL never mirrors tiles across a physical hinge (U-M3).
            placeables.forEachIndexed { i, child ->
                val rect = regions.getOrElse(i) { IntRect(0, 0, 0, 0) }
                child.place(rect.left, rect.top)
            }
        }
    }
}

internal fun computeMultiViewTileRegions(
    layout: String,
    width: Int,
    height: Int,
    count: Int,
    gap: Int,
    hinge: IntRect? = null,
    verticalHinge: Boolean = false,
    primaryTileIndex: Int = 0,
    zoomedTileIndex: Int? = null,
    tvSafeArea: Boolean = false,
): List<IntRect> {
    if (count <= 0) return emptyList()
    val full = IntRect(0, 0, width, height)
    val preset = MultiViewLayoutPreset.fromLayoutId(layout)
    val pane = if (hinge != null && hinge.left < width && hinge.right > 0 && hinge.top < height && hinge.bottom > 0) {
        if (verticalHinge) {
            val left = hinge.left.coerceIn(0, width)
            val right = hinge.right.coerceIn(left, width)
            if (left >= width - right) IntRect(0, 0, left, height) else IntRect(right, 0, width, height)
        } else {
            val top = hinge.top.coerceIn(0, height)
            val bottom = hinge.bottom.coerceIn(top, height)
            if (top >= height - bottom) IntRect(0, 0, width, top) else IntRect(0, bottom, width, height)
        }
    } else full
    // Keep the hidden PiP inset rect computed consistently for callers/tests while MultiViewTile
    // unmounts its hidden surface during zoom to avoid GPU upload / media-overlay punch-through.
    if (preset != MultiViewLayoutPreset.PIP && zoomedTileIndex != null && zoomedTileIndex in 0 until count) {
        return List(count) { idx -> if (idx == zoomedTileIndex) pane else IntRect(0, 0, 0, 0) }
    }
    if (preset == MultiViewLayoutPreset.PIP) {
        if (count == 1) return listOf(pane)
        if (count > 2) return tileRegions("2x2", width, height, count, gap, hinge, verticalHinge)
        val primary = (zoomedTileIndex ?: primaryTileIndex).coerceIn(0, count - 1)
        if (pane.width <= 0 || pane.height <= 0) return List(count) { pane }
        // Gap represents 4 dp. Derive the minimum from density, then constrain both
        // dimensions by the same scale even on a short tabletop pane.
        val desired = maxOf(pane.width * 0.30f, gap * 30f)
        val fitted = minOf(desired, pane.width * 0.45f, pane.height * 0.40f * 16f / 9f)
        val pipW = fitted.roundToInt().coerceIn(1, pane.width)
        val pipH = (fitted * 9f / 16f).roundToInt().coerceIn(1, pane.height)
        val marginX = maxOf(gap * 4, if (tvSafeArea) (width + 19) / 20 else 0)
        val marginY = maxOf(gap * 4, if (tvSafeArea) (height + 19) / 20 else 0)
        val pipLeft = (pane.right - marginX - pipW).coerceAtLeast(pane.left)
        val pipTop = (pane.bottom - marginY - pipH).coerceAtLeast(pane.top)
        val pipRect = IntRect(pipLeft, pipTop, pipLeft + pipW, pipTop + pipH)
        return List(count) { idx -> if (idx == primary) pane else pipRect }
    }
    val mappedLayout = when (preset) {
        MultiViewLayoutPreset.TWO_SIDE_BY_SIDE -> "2-split"
        MultiViewLayoutPreset.GRID_2X2 -> "2x2"
        MultiViewLayoutPreset.FOCUS_1_PLUS_3 -> "1+3"
        MultiViewLayoutPreset.PIP -> "2-split"
    }
    val baseRegions = tileRegions(mappedLayout, width, height, count, gap, hinge, verticalHinge)
    if (preset == MultiViewLayoutPreset.FOCUS_1_PLUS_3 && count > 1 && primaryTileIndex in 1 until count && baseRegions.size == count) {
        val out = MutableList(count) { full }
        out[primaryTileIndex] = baseRegions[0]
        var nextSlot = 1
        for (i in 0 until count) {
            if (i != primaryTileIndex) {
                out[i] = baseRegions[nextSlot++]
            }
        }
        return out
    }
    return baseRegions
}

/** Coordinates are relative to the tile surface, including when it occupies only part of the window. */
fun tileRegions(
    layout: String, width: Int, height: Int, count: Int, gap: Int,
    hinge: IntRect? = null, verticalHinge: Boolean = false,
): List<IntRect> {
    if (count <= 0) return emptyList()
    val full = IntRect(0, 0, width, height)
    val usableHinge = hinge?.takeIf {
        if (verticalHinge) it.left > 0 && it.right < width && it.bottom > 0 && it.top < height
        else it.top > 0 && it.bottom < height && it.right > 0 && it.left < width
    }
    if (count == 1 && usableHinge == null) return listOf(full)
    val verticalSplit = if (usableHinge != null) verticalHinge else width >= height
    fun split(rect: IntRect, vertically: Boolean, parts: Int): List<IntRect> {
        val extent = if (vertically) rect.width else rect.height
        val spacing = minOf(gap, extent / parts)
        val usable = extent - spacing * (parts - 1)
        return List(parts) { index ->
            val start = usable * index / parts + spacing * index
            val end = usable * (index + 1) / parts + spacing * index
            if (vertically) IntRect(rect.left + start, rect.top, rect.left + end, rect.bottom)
            else IntRect(rect.left, rect.top + start, rect.right, rect.top + end)
        }
    }
    val extent = if (verticalSplit) width else height
    val divider = if (layout == "1+3") (extent * 0.64f).roundToInt() else extent / 2
    val start = usableHinge?.let { if (verticalSplit) it.left else it.top } ?: divider
    val end = usableHinge?.let { if (verticalSplit) it.right else it.bottom } ?: (start + gap).coerceAtMost(extent)
    val first = if (verticalSplit) IntRect(0, 0, start, height) else IntRect(0, 0, width, start)
    val second = if (verticalSplit) IntRect(end, 0, width, height) else IntRect(0, end, width, height)
    if (count == 1) return listOf(if (start >= extent - end) first else second)
    if (layout == "2-split") {
        val visible = listOf(first, second)
        return if (count <= 2) visible.take(count)
        else visible + List(count - 2) { IntRect(0, 0, 0, 0) }
    }
    if (layout == "1+3") return listOf(first) + split(second, !verticalSplit, count - 1)
    val a = split(first, !verticalSplit, 2)
    val b = split(second, !verticalSplit, 2)
    val grid = if (verticalSplit) listOf(a[0], b[0], a[1], b[1]) else a + b
    return if (count <= grid.size) grid.take(count)
    else grid + List(count - grid.size) { IntRect(0, 0, 0, 0) }
}
