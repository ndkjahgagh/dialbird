package com.dialbird.app.ui

import com.dialbird.app.data.config.CaptionStylePrefs

/**
 * Pure-Kotlin UI & Play quality policies for Dialbird:
 * - Official 5% Android TV overscan safe area (48 dp x 27 dp on 960 x 540 dp canvas)
 * - Handheld-only Picture-in-Picture (Play TV multitasking policy excludes media playback PiP on TV)
 * - Strictly linear root Back navigation (TV-DB + Android 16 Predictive Back-to-Home)
 * - Foldable tabletop posture split math (video above horizontal hinge, controls below)
 * - System CaptioningManager default delegation when in-app caption prefs are uncustomized
 * - Large / Extra-Large desktop & tablet readable max content width cap
 */
data class TabletopSplitPx(
    val videoHeightPx: Int,
    val hingeHeightPx: Int,
    val controlsHeightPx: Int,
)

object PlayQualityPolicies {
    const val TV_OVERSCAN_RATIO = 0.05f
    const val LARGE_SCREEN_BREAKPOINT_DP = 1200f
    const val LARGE_SCREEN_MAX_CONTENT_WIDTH_DP = 1120f
    private const val MIN_TABLETOP_PANE_PX = 120

    fun tvOverscanHorizontalDp(maxWidthDp: Float, immersive: Boolean): Float =
        if (immersive || !maxWidthDp.isFinite() || maxWidthDp <= 0f) 0f else maxWidthDp * TV_OVERSCAN_RATIO

    fun tvOverscanVerticalDp(maxHeightDp: Float, immersive: Boolean): Float =
        if (immersive || !maxHeightDp.isFinite() || maxHeightDp <= 0f) 0f else maxHeightDp * TV_OVERSCAN_RATIO

    /** Media playback PiP is allowed on phones/tablets only, never on Android TV. */
    fun isPipAllowedForDevice(isTvDevice: Boolean, hasPipFeature: Boolean): Boolean =
        !isTvDevice && hasPipFeature

    /** Google Cast sender is strictly for handheld phones/tablets with working Google Play Services, never TV. */
    fun isCastAllowedForDevice(isTvDevice: Boolean, hasGooglePlayServices: Boolean): Boolean =
        !isTvDevice && hasGooglePlayServices

    /**
     * Root Back must remain strictly linear: dismiss active overlays/drawers or return to TV_GUIDE,
     * and never trap Back at the root destination so TV-DB and Android 16 Predictive Back-to-Home work.
     */
    fun shouldInterceptRootBack(
        hasReminderBanner: Boolean,
        tabletDrawerOpen: Boolean,
        isRootSection: Boolean,
    ): Boolean = hasReminderBanner || tabletDrawerOpen || !isRootSection

    /**
     * Computes top/hinge/bottom pixel heights for a half-opened horizontal foldable in tabletop mode.
     * Returns null on TV, in PiP, when not half-opened horizontally, or when either half is too short.
     */
    fun computeTabletopSplitPx(
        windowHeightPx: Int,
        hingeTopPx: Int,
        hingeBottomPx: Int,
        isHalfOpenedHorizontal: Boolean,
        isTvDevice: Boolean,
        isInPip: Boolean,
    ): TabletopSplitPx? {
        if (isTvDevice || isInPip || !isHalfOpenedHorizontal || windowHeightPx <= 0) return null
        val clampedTop = hingeTopPx.coerceIn(0, windowHeightPx)
        val clampedBottom = hingeBottomPx.coerceIn(clampedTop, windowHeightPx)
        val controlsHeight = windowHeightPx - clampedBottom
        if (clampedTop < MIN_TABLETOP_PANE_PX || controlsHeight < MIN_TABLETOP_PANE_PX) return null
        return TabletopSplitPx(
            videoHeightPx = clampedTop,
            hingeHeightPx = (clampedBottom - clampedTop).coerceAtLeast(0),
            controlsHeightPx = controlsHeight,
        )
    }

    /** When user hasn't customized in-app caption styling, honor Android's system CaptioningManager style (ignoring lip-sync offset). */
    fun shouldFollowSystemCaptions(prefs: CaptionStylePrefs): Boolean =
        prefs.normalized().copy(offsetMs = 0L) == CaptionStylePrefs()

    /** Caps non-TV Large/Extra-Large desktop & tablet forms/grids so controls never stretch wall-to-wall. */
    fun largeScreenContentMaxWidthDp(isTvDevice: Boolean, windowWidthDp: Float): Float? =
        if (!isTvDevice && windowWidthDp.isFinite() && windowWidthDp >= LARGE_SCREEN_BREAKPOINT_DP) {
            LARGE_SCREEN_MAX_CONTENT_WIDTH_DP
        } else {
            null
        }
}
