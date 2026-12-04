package com.dialbird.app.player

/**
 * Conservative device memory classification and resource budgeting.
 *
 * Uses `min(totalRamTier, heapClassTier)` so budget TV boxes that ship with 2-3 GB physical RAM
 * but a 128 MB ART heap cap (e.g. older Fire/Android TV sticks) never exceed safe memory limits.
 */
enum class DeviceMemoryTier {
    LOW,
    STANDARD,
    HIGH,
}

data class MultiViewTileVideoCap(
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Int,
    val maxBitrateBps: Int,
)

data class MultiViewBudget(
    val sourceConnectionSum: Int,
    val deviceDecoderCap: Int,
    val maxConcurrentTiles: Int,
    val isMultiViewSupported: Boolean,
    val allowedLayouts: List<String>,
    val accountBySource: Map<String, String> = emptyMap(),
) {
    fun maxTilesForLayout(layout: String): Int =
        minOf(maxConcurrentTiles, if (layout == "2-split") 2 else 4)
}
