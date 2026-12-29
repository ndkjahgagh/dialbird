package com.dialbird.app

import com.dialbird.app.player.VideoAspectMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PipVideoAspectTest {
    @Test
    fun automaticEntryDefersPromotionOnlyWhenArmedAllowedAndInteractive() {
        fun defer(sdk: Int, armed: Boolean = true, eligible: Boolean = true, allowed: Boolean = true, screen: Boolean = true) =
            PipWindowController.shouldDeferForPip(
                sdk = sdk,
                automaticEntryArmed = armed,
                stillEligible = eligible,
                pipAllowedBySystem = allowed,
                interactive = screen,
            )
        for (sdk in 28..36) {
            assertEquals(sdk >= 31, defer(sdk))
            assertEquals(false, defer(sdk, armed = false))
            assertEquals(false, defer(sdk, eligible = false))
            assertEquals(false, defer(sdk, allowed = false))
            assertEquals(false, defer(sdk, screen = false))
        }
    }

    @Test
    fun actualStopAfterMissedAutoEntryStillAdoptsLiveAudioButDismissalDoesNot() {
        fun keep(pip: Boolean = false, dismissed: Boolean = false, screenOff: Boolean = false,
                 eligible: Boolean = true, tv: Boolean = false) =
            PipWindowController.shouldKeepLiveAudioAtStop(
                isTvDevice = tv,
                isInPip = pip,
                dismissedFromPip = dismissed,
                screenOff = screenOff,
                eligible = eligible,
            )
        assertEquals(true, keep())
        assertEquals(false, keep(pip = true))
        assertEquals(true, keep(pip = true, screenOff = true))
        assertEquals(false, keep(dismissed = true))
        assertEquals(false, keep(eligible = false))
        assertEquals(false, keep(tv = true))
    }

    private fun ratio(
        dar: Float,
        mode: VideoAspectMode = VideoAspectMode.FIT,
        width: Int = 1920,
        height: Int = 1080,
    ) = PipWindowController.pipAspectRatio(mode, dar, width, height, 0, 0)

    @Test
    fun preservesCinemaScopeAndClampsEachOrientationToAnInclusivePlatformLimit() {
        assertEquals(239 to 100, ratio(2.39f))
        assertEquals(239 to 100, ratio(3.5f))
        assertEquals(100 to 239, ratio(0.25f))
        assertEquals(239 to 100, ratio(3.5f, VideoAspectMode.FILL))
    }

    @Test
    fun fillUsesTheVisibleVideoBoundsAndFitUsesTheDisplayAspect() {
        assertEquals(4 to 3, PipWindowController.pipAspectRatio(VideoAspectMode.FILL, 2.39f, 1920, 1080, 800, 600))
        assertEquals(239 to 100, PipWindowController.pipAspectRatio(VideoAspectMode.FIT, 2.39f, 1920, 1080, 800, 600))
        assertEquals(16 to 9, ratio(0.5f, VideoAspectMode.RATIO_16_9))
        assertEquals(4 to 3, ratio(2.39f, VideoAspectMode.RATIO_4_3))
    }

    @Test
    fun invalidMetadataFallsBackToValidDecodedDimensionsOrTheDefault() {
        assertEquals(4 to 3, ratio(Float.NaN, width = 640, height = 480))
        assertEquals(239 to 100, ratio(0f, width = 3000, height = 1000))
        assertEquals(16 to 9, ratio(Float.POSITIVE_INFINITY, width = 10, height = 0))
    }

    @Test
    fun sourceRectHintUsesLiveVideoBoundsOnlyWhenLiveAndNonEmpty() {
        assertEquals(true, PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 1080, videoHeight = 608))
        assertEquals(false, PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 0, videoHeight = 608))
        assertEquals(false, PipWindowController.shouldUseVideoSourceRect(isRecordingActive = false, videoWidth = 1080, videoHeight = 0))
        assertEquals(false, PipWindowController.shouldUseVideoSourceRect(isRecordingActive = true, videoWidth = 1080, videoHeight = 608))
    }
}
