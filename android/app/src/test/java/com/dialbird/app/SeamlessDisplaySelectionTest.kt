package com.dialbird.app

import com.dialbird.app.player.AfrMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeamlessDisplaySelectionTest {
    private val current = MainActivity.DisplayModeSpec(1, 3840, 2160, 60f)
    private val movie = MainActivity.DisplayModeSpec(2, 3840, 2160, 24f)

    private fun choose(
        active: MainActivity.DisplayModeSpec,
        candidate: MainActivity.DisplayModeSpec,
        baseline: MainActivity.DisplayModeSpec = active,
        policy: AfrMode = AfrMode.SEAMLESS_ONLY,
    ) = MainActivity.selectBestAfrDisplayMode(
        afrMode = policy,
        videoFpsFloat = 24f,
        videoActive = true,
        currentMode = active,
        baselineMode = baseline,
        supportedModes = listOf(active, candidate),
        whitelist = MainActivity.parseAfrWhitelist(
            resolutionsRaw = setOf("3840x2160", "1920x1080"),
        ),
    )

    @Test
    fun transientModeListDuringSwitchCannotReplaceBaseline() {
        val restored = AfrDisplayController.reconcileBaselineDisplaySpec(
            baselineDisplayId = 0,
            activeDisplayId = 0,
            baselineDisplayModeId = current.modeId,
            baselineSpec = current,
            lastAppliedDisplayModeId = movie.modeId,
            preferredDisplayModeId = movie.modeId,
            pendingTargetModeId = movie.modeId,
            currentSpec = movie,
            effectiveSupported = listOf(movie),
        )
        assertEquals(current, restored.third)
        assertEquals(current.modeId, restored.second)
    }

    @Test
    fun radioReleasesFrameRateOnlyForTheCurrentAudioOnlySlot() {
        val radio = com.dialbird.app.player.api.PlayerSlotState(
            slotId = 0, channelId = "news", isRadio = true, firstFrameRendered = false,
        )
        assertEquals("news", MainActivity.afrSignal(radio).radioChannelId)
        assertEquals(null, MainActivity.afrSignal(radio.copy(firstFrameRendered = true)).radioChannelId)
        assertEquals(null, MainActivity.afrSignal(radio.copy(isRadio = false)).radioChannelId)
        assertEquals(null, MainActivity.afrSignal(null).radioChannelId)
        assertEquals("HDR10", MainActivity.afrSignal(radio.copy(hdrFormat = "HDR10")).hdrFormat)
    }

    @Test
    fun baselineCannotGrantAnAlternativeMissingFromTheActiveMode() {
        val prior = current.copy(modeId = 3, refreshRate = 50f, alternativeRefreshRates = setOf(24f))
        val result = choose(current, movie, baseline = prior)
        assertEquals(0, result.targetModeId)
        assertTrue(result.usedSeamlessArrFallback)
    }

    @Test
    fun whitelistedRefreshDoesNotPermitSeamlessResolutionChanges() {
        val active = current.copy(alternativeRefreshRates = setOf(24f))
        val smaller = movie.copy(physicalWidth = 1920, physicalHeight = 1080)
        assertEquals(0, choose(active, smaller).targetModeId)
        assertEquals(movie.modeId, choose(active, movie).targetModeId)
        assertEquals(smaller.modeId, choose(active, smaller, policy = AfrMode.ALWAYS_MATCH).targetModeId)
    }

    @Test
    fun matchingCadenceAvoidsAnUnnecessaryBlackout() {
        val fast = current.copy(refreshRate = 120f)
        assertEquals(fast.modeId, choose(fast, movie, policy = AfrMode.ALWAYS_MATCH).targetModeId)
        val seamless120 = movie.copy(modeId = 3, refreshRate = 120f)
        val active = current.copy(alternativeRefreshRates = setOf(120f))
        val result = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 24f,
            videoActive = true,
            currentMode = active,
            supportedModes = listOf(active, movie, seamless120),
        )
        assertEquals(seamless120.modeId, result.targetModeId)
    }
}
