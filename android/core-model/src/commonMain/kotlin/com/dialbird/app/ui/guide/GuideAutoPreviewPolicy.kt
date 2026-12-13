package com.dialbird.app.ui.guide

/** Pure eligibility and settle-delay rules for live channel previews (unit-tested on JVM). */
object GuideAutoPreviewPolicy {

    enum class PreviewSurfaceMode {
        GUIDE_TIME_GRID,
        CHANNEL_LIST,
    }

    const val DWELL_DELAY_MS: Long = 750L

    /** Returns true when inline mini-preview UI & manual click-to-preview are permitted on [surfaceMode]. */
    fun canShowInlinePreview(
        previewInGuideEnabled: Boolean,
        surfaceMode: PreviewSurfaceMode,
        isPhoneCompact: Boolean,
        isCompactKeyboardOpen: Boolean = false,
        isReorderMode: Boolean = false,
        isCastActive: Boolean = false,
    ): Boolean {
        if (!previewInGuideEnabled || isReorderMode || isCastActive) return false
        return when (surfaceMode) {
            PreviewSurfaceMode.GUIDE_TIME_GRID -> !isPhoneCompact
            PreviewSurfaceMode.CHANNEL_LIST -> !(isPhoneCompact && isCompactKeyboardOpen)
        }
    }

    /** Returns the channel ID that should begin dwell-previewing, or null if ineligible. */
    fun dwellTargetChannelId(
        focusedChannelId: String?,
        currentPreviewChannelId: String?,
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isGridMode: Boolean = true,
        isPhoneCompact: Boolean,
        isCastActive: Boolean,
        isSinglePlayerOpen: Boolean,
        isHostForeground: Boolean = true,
        surfaceMode: PreviewSurfaceMode = if (isGridMode) PreviewSurfaceMode.GUIDE_TIME_GRID else PreviewSurfaceMode.CHANNEL_LIST,
        isCompactKeyboardOpen: Boolean = false,
        isReorderMode: Boolean = false,
    ): String? {
        if (!isEligible(
                previewInGuideEnabled = previewInGuideEnabled,
                autoPreviewOnScrollEnabled = autoPreviewOnScrollEnabled,
                isGridMode = isGridMode,
                isPhoneCompact = isPhoneCompact,
                isCastActive = isCastActive,
                isSinglePlayerOpen = isSinglePlayerOpen,
                isHostForeground = isHostForeground,
                surfaceMode = surfaceMode,
                isCompactKeyboardOpen = isCompactKeyboardOpen,
                isReorderMode = isReorderMode,
            )
        ) {
            return null
        }
        val cleanFocused = focusedChannelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cleanCurrent = currentPreviewChannelId?.trim()
        if (cleanFocused == cleanCurrent) return null
        return cleanFocused
    }

    fun isEligible(
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isGridMode: Boolean = true,
        isPhoneCompact: Boolean,
        isCastActive: Boolean,
        isSinglePlayerOpen: Boolean,
        isHostForeground: Boolean = true,
        surfaceMode: PreviewSurfaceMode = if (isGridMode) PreviewSurfaceMode.GUIDE_TIME_GRID else PreviewSurfaceMode.CHANNEL_LIST,
        isCompactKeyboardOpen: Boolean = false,
        isReorderMode: Boolean = false,
    ): Boolean = canShowInlinePreview(
        previewInGuideEnabled = previewInGuideEnabled,
        surfaceMode = surfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = isReorderMode,
        isCastActive = isCastActive,
    ) &&
        autoPreviewOnScrollEnabled &&
        !isSinglePlayerOpen &&
        isHostForeground

    /**
     * When scroll auto-preview is active on large screens, keeps the spotlight header pinned above
     * the EPG LazyColumn permanently so preview start/stop never shifts rows mid-scroll.
     */
    fun shouldPinSpotlightHeaderPermanently(
        isPhoneCompact: Boolean,
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isCastActive: Boolean = false,
    ): Boolean = shouldPinPreviewBannerPermanently(
        surfaceMode = PreviewSurfaceMode.GUIDE_TIME_GRID,
        isPhoneCompact = isPhoneCompact,
        previewInGuideEnabled = previewInGuideEnabled,
        autoPreviewOnScrollEnabled = autoPreviewOnScrollEnabled,
        isCastActive = isCastActive,
    )

    /** Keeps the preview banner pinned whenever scroll auto-preview is eligible to avoid list jumps. */
    fun shouldPinPreviewBannerPermanently(
        surfaceMode: PreviewSurfaceMode,
        isPhoneCompact: Boolean,
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isCompactKeyboardOpen: Boolean = false,
        isReorderMode: Boolean = false,
        isCastActive: Boolean = false,
    ): Boolean = canShowInlinePreview(
        previewInGuideEnabled = previewInGuideEnabled,
        surfaceMode = surfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = isReorderMode,
        isCastActive = isCastActive,
    ) && autoPreviewOnScrollEnabled
}
