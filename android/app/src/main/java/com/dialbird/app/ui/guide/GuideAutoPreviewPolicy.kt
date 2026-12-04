package com.dialbird.app.ui.guide

/** Pure eligibility and settle-delay rules for TV Guide scroll auto-preview (unit-tested on JVM). */
object GuideAutoPreviewPolicy {

    const val DWELL_DELAY_MS: Long = 750L

    /** Returns the channel ID that should begin dwell-previewing, or null if ineligible. */
    fun dwellTargetChannelId(
        focusedChannelId: String?,
        currentPreviewChannelId: String?,
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isGridMode: Boolean,
        isPhoneCompact: Boolean,
        isCastActive: Boolean,
        isSinglePlayerOpen: Boolean,
        isHostForeground: Boolean,
    ): String? {
        if (!isEligible(
                previewInGuideEnabled = previewInGuideEnabled,
                autoPreviewOnScrollEnabled = autoPreviewOnScrollEnabled,
                isGridMode = isGridMode,
                isPhoneCompact = isPhoneCompact,
                isCastActive = isCastActive,
                isSinglePlayerOpen = isSinglePlayerOpen,
                isHostForeground = isHostForeground,
            )
        ) {
            return null
        }
        val cleanFocused = focusedChannelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (cleanFocused == currentPreviewChannelId) return null
        return cleanFocused
    }

    fun isEligible(
        previewInGuideEnabled: Boolean,
        autoPreviewOnScrollEnabled: Boolean,
        isGridMode: Boolean,
        isPhoneCompact: Boolean,
        isCastActive: Boolean,
        isSinglePlayerOpen: Boolean,
        isHostForeground: Boolean = true,
    ): Boolean = !isPhoneCompact &&
        previewInGuideEnabled &&
        autoPreviewOnScrollEnabled &&
        isGridMode &&
        !isCastActive &&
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
    ): Boolean = !isPhoneCompact && previewInGuideEnabled && autoPreviewOnScrollEnabled
}
