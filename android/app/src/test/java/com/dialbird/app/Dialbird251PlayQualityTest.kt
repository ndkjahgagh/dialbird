package com.dialbird.app

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.ui.PlayQualityPolicies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Dialbird251PlayQualityTest {

    @Test
    fun tvOverscanUsesOfficialFivePercentCanvasAndZeroWhenImmersive() {
        assertEquals(48f, PlayQualityPolicies.tvOverscanHorizontalDp(960f, immersive = false), 0.01f)
        assertEquals(27f, PlayQualityPolicies.tvOverscanVerticalDp(540f, immersive = false), 0.01f)
        assertEquals(0f, PlayQualityPolicies.tvOverscanHorizontalDp(960f, immersive = true), 0.01f)
        assertEquals(0f, PlayQualityPolicies.tvOverscanVerticalDp(540f, immersive = true), 0.01f)
    }

    @Test
    fun pipIsStrictlyHandheldAndDisallowedOnAndroidTv() {
        assertTrue(PlayQualityPolicies.isPipAllowedForDevice(isTvDevice = false, hasPipFeature = true))
        assertFalse(PlayQualityPolicies.isPipAllowedForDevice(isTvDevice = false, hasPipFeature = false))
        assertFalse(PlayQualityPolicies.isPipAllowedForDevice(isTvDevice = true, hasPipFeature = true))
        assertFalse(PlayQualityPolicies.isPipAllowedForDevice(isTvDevice = true, hasPipFeature = false))
    }

    @Test
    fun rootBackIsStrictlyLinearAndNeverTrapsRootDestination() {
        // At root TV_GUIDE with no overlays: must NOT intercept (enables TV-DB linear exit & Android 16 Predictive Back-to-Home)
        assertFalse(
            PlayQualityPolicies.shouldInterceptRootBack(
                hasReminderBanner = false,
                tabletDrawerOpen = false,
                isRootSection = true,
            ),
        )
        // Non-root section, reminder banner, or tablet drawer still intercept cleanly
        assertTrue(PlayQualityPolicies.shouldInterceptRootBack(hasReminderBanner = true, tabletDrawerOpen = false, isRootSection = true))
        assertTrue(PlayQualityPolicies.shouldInterceptRootBack(hasReminderBanner = false, tabletDrawerOpen = true, isRootSection = true))
        assertTrue(PlayQualityPolicies.shouldInterceptRootBack(hasReminderBanner = false, tabletDrawerOpen = false, isRootSection = false))
    }

    @Test
    fun foldableTabletopSplitPlacesVideoAboveHingeAndControlsBelow() {
        val split = PlayQualityPolicies.computeTabletopSplitPx(
            windowHeightPx = 1800,
            hingeTopPx = 880,
            hingeBottomPx = 920,
            isHalfOpenedHorizontal = true,
            isTvDevice = false,
            isInPip = false,
        )
        assertNotNull(split)
        assertEquals(880, split!!.videoHeightPx)
        assertEquals(40, split.hingeHeightPx)
        assertEquals(880, split.controlsHeightPx)

        // Disabled on TV, in PiP, when flat, or when fold leaves an unusable sliver
        assertNull(PlayQualityPolicies.computeTabletopSplitPx(1800, 880, 920, true, isTvDevice = true, isInPip = false))
        assertNull(PlayQualityPolicies.computeTabletopSplitPx(1800, 880, 920, true, isTvDevice = false, isInPip = true))
        assertNull(PlayQualityPolicies.computeTabletopSplitPx(1800, 880, 920, false, isTvDevice = false, isInPip = false))
        assertNull(PlayQualityPolicies.computeTabletopSplitPx(1800, 50, 80, true, isTvDevice = false, isInPip = false))
    }

    @Test
    fun systemCaptionsFollowDefaultAndYieldToCustomInAppStyle() {
        assertTrue(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs()))
        assertFalse(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs(textScalePercent = 150)))
        assertFalse(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs(edgeType = 2)))
        assertFalse(PlayQualityPolicies.shouldFollowSystemCaptions(CaptionStylePrefs(bgAlphaPercent = 0)))
    }

    @Test
    fun largeScreenContentWidthCapsDesktopAndLargeTabletsButNotTvOrPhones() {
        assertNull(PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = true, windowWidthDp = 1920f))
        assertNull(PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = 412f))
        assertNull(PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = 1024f))
        assertEquals(1120f, PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = 1280f)!!, 0.01f)
        assertEquals(1120f, PlayQualityPolicies.largeScreenContentMaxWidthDp(isTvDevice = false, windowWidthDp = 1600f)!!, 0.01f)
    }
}
