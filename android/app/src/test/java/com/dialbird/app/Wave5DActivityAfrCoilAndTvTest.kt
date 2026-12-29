package com.dialbird.app

import android.app.Activity
import android.provider.MediaStore
import android.view.Display
import androidx.compose.runtime.mutableStateOf
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.TvFocusRestoreScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave5DActivityAfrCoilAndTvTest {

    // -------------------------------------------------------------------------
    // 1. Coil 50% RAM Reduction & Foreground Trim Pressure
    // -------------------------------------------------------------------------

    @Test
    fun coilCachesAreHalvedAndTrimLevelsNotifyMediaBuffersOnRunningLowAndCritical() {
        val mib = 1024 * 1024
        assertEquals(8L * mib, AndroidArtworkLoaders.halvedCoilMemoryCacheBytes(16 * mib))
        assertEquals(16L * mib, AndroidArtworkLoaders.halvedCoilMemoryCacheBytes(32 * mib))
        assertEquals(24L * mib, AndroidArtworkLoaders.halvedCoilMemoryCacheBytes(48 * mib))
        assertEquals(4L * mib, AndroidArtworkLoaders.halvedCoilMemoryCacheBytes(2 * mib))

        assertEquals(4L * mib, AndroidArtworkLoaders.halvedJellyfinMemoryCacheBytes(16 * mib))
        assertEquals(8L * mib, AndroidArtworkLoaders.halvedJellyfinMemoryCacheBytes(32 * mib))
        assertEquals(2L * mib, AndroidArtworkLoaders.halvedJellyfinMemoryCacheBytes(0))

        assertTrue(DialbirdApplication.shouldTrimHalfImageCache(DialbirdApplication.TRIM_LEVEL_RUNNING_MODERATE))
        assertTrue(DialbirdApplication.shouldTrimHalfImageCache(DialbirdApplication.TRIM_LEVEL_UI_HIDDEN))
        assertFalse(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_RUNNING_MODERATE))
        assertFalse(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_RUNNING_MODERATE))

        assertTrue(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_RUNNING_LOW))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_RUNNING_LOW))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_RUNNING_CRITICAL))
        assertTrue(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_BACKGROUND))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_BACKGROUND))
        assertTrue(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_MODERATE))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_MODERATE))
        assertTrue(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_COMPLETE))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_COMPLETE))
        assertFalse(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_UI_HIDDEN))
        assertFalse(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_UI_HIDDEN))
    }

    // -------------------------------------------------------------------------
    // 2. AFR Hardening: 0.11% Tolerance, Standby/Wake, HDR Safety & Whitelist
    // -------------------------------------------------------------------------

    @Test
    fun afrToleranceMatchesZeroPointElevenPercentAndRejectsLargerDrift() {
        assertTrue(MainActivity.isWithinAfrTolerance(24.000f, 23.976f))
        assertTrue(MainActivity.isWithinAfrTolerance(60.000f, 59.940f))
        assertTrue(MainActivity.isWithinAfrTolerance(120.000f, 23.976f * 5f))
        assertFalse(MainActivity.isWithinAfrTolerance(25.000f, 23.976f))
        assertFalse(MainActivity.isWithinAfrTolerance(60.000f, 50.000f))
        assertFalse(MainActivity.isWithinAfrTolerance(30.200f, 30.000f))
    }

    @Test
    fun afrStandbyWakeAndHotplugMatchingReconcileDisplayModesEvenWhenCurrentMissingFromSupported() {
        // Standby/wake: activeModeId reverted to 1 (60Hz) while lastAppliedDisplayModeId was 3 (24Hz)
        assertTrue(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 3,
                activeModeId = 1,
                lastAppliedDisplayModeId = 3,
                currentWindowPreferredModeId = 3,
            ),
        )
        // Already at target mode and tracked cleanly: no-op
        assertFalse(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 3,
                activeModeId = 3,
                lastAppliedDisplayModeId = 3,
                currentWindowPreferredModeId = 3,
            ),
        )
        // Reset back to baseline (targetModeId = 0) when previously applied
        assertTrue(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 0,
                activeModeId = 3,
                lastAppliedDisplayModeId = 3,
                currentWindowPreferredModeId = 3,
            ),
        )
        assertFalse(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 0,
                activeModeId = 1,
                lastAppliedDisplayModeId = 0,
                currentWindowPreferredModeId = 0,
            ),
        )

        // Hotplug mode ID renumbering: match by (width, height, refreshRate)
        val postHotplugModes = listOf(
            MainActivity.DisplayModeSpec(modeId = 41, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 59.94f),
            MainActivity.DisplayModeSpec(modeId = 42, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 23.976f),
        )
        val matched = MainActivity.findMatchingMode(
            postHotplugModes,
            MainActivity.DisplayModeSpec(modeId = 9, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 24.000f),
        )
        assertEquals(42, matched?.modeId)

        // Current mode omitted from supportedModes still produces a valid selection
        val omittedCurrent = MainActivity.DisplayModeSpec(modeId = 77, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 23.976f)
        val selection = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 23.976f,
            videoActive = true,
            currentMode = omittedCurrent,
            baselineMode = omittedCurrent,
            supportedModes = listOf(
                MainActivity.DisplayModeSpec(modeId = 1, physicalWidth = 3840, physicalHeight = 2160, refreshRate = 60f),
            ),
        )
        assertEquals(77, selection.targetModeId)
    }

    @Test
    fun afrApi34PerModeHdrSafetyPrefersHdrModeAndRefusesSdrDowngrade() {
        val dv = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
        val hdr10 = Display.HdrCapabilities.HDR_TYPE_HDR10
        val mode60Dv = MainActivity.DisplayModeSpec(
            modeId = 1,
            physicalWidth = 3840,
            physicalHeight = 2160,
            refreshRate = 59.94f,
            supportedHdrTypes = setOf(dv, hdr10),
        )
        val mode24Dv = MainActivity.DisplayModeSpec(
            modeId = 2,
            physicalWidth = 3840,
            physicalHeight = 2160,
            refreshRate = 23.976f,
            supportedHdrTypes = setOf(dv, hdr10),
        )
        val mode120SdrOnly = MainActivity.DisplayModeSpec(
            modeId = 3,
            physicalWidth = 3840,
            physicalHeight = 2160,
            refreshRate = 120f,
            supportedHdrTypes = emptySet(),
        )

        // When 24Hz DV exists alongside 120Hz SDR-only, 24Hz DV wins for Dolby Vision
        val dvMatch = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 23.976f,
            videoActive = true,
            activeHdrFormat = "Dolby Vision",
            currentMode = mode60Dv,
            baselineMode = mode60Dv,
            supportedModes = listOf(mode60Dv, mode24Dv, mode120SdrOnly),
        )
        assertEquals(2, dvMatch.targetModeId)

        // When ONLY 120Hz SDR-only matches 23.976fps and current 60Hz supports DV, refuse SDR downgrade!
        val refuseDowngrade = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 23.976f,
            videoActive = true,
            activeHdrFormat = "Dolby Vision",
            currentMode = mode60Dv,
            baselineMode = mode60Dv,
            supportedModes = listOf(mode60Dv, mode120SdrOnly),
        )
        assertEquals(0, refuseDowngrade.targetModeId)
    }

    @Test
    fun afrWhitelistSeamlessFallbackAndMenuHoldBehaveCleanly() {
        val m60 = MainActivity.DisplayModeSpec(1, 3840, 2160, 60f)
        val m24 = MainActivity.DisplayModeSpec(2, 3840, 2160, 23.976f)
        val m50 = MainActivity.DisplayModeSpec(3, 3840, 2160, 50f)

        // SEAMLESS_ONLY with no seamless 24Hz mode activates Surface/ARR fallback
        val seamlessFallback = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.SEAMLESS_ONLY,
            videoFpsFloat = 23.976f,
            videoActive = true,
            currentMode = m60,
            baselineMode = m60,
            supportedModes = listOf(m60, m24, m50),
        )
        assertEquals(0, seamlessFallback.targetModeId)
        assertTrue(seamlessFallback.usedSeamlessArrFallback)

        // Whitelist restricting refresh rates blocks 23.976 when only 50Hz/60Hz are whitelisted
        val whitelist = MainActivity.parseAfrWhitelist(
            resolutionsRaw = setOf("3840x2160"),
            refreshRatesRaw = setOf("50", "60"),
        )
        val blockedByWhitelist = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 23.976f,
            videoActive = true,
            currentMode = m60,
            baselineMode = m60,
            supportedModes = listOf(m60, m24, m50),
            whitelist = whitelist,
        )
        assertEquals(0, blockedByWhitelist.targetModeId)

        // Menu-hold defers AFR transitions while Settings or modal dialogs are open
        assertTrue(
            MainActivity.shouldHoldAfrTransition(
                activeSection = NavSection.SETTINGS,
                showOnboardingOverlay = false,
                showProfilePicker = false,
                showCastCredentialWarning = false,
                lanSetupActive = false,
                hasActiveReminderBanner = false,
                hasCatchupDiagnosticsOpen = false,
                hasWindowFocus = true,
                isResumed = true,
                isInPip = false,
            ),
        )
        assertTrue(
            MainActivity.shouldHoldAfrTransition(
                activeSection = NavSection.TV_GUIDE,
                showOnboardingOverlay = false,
                showProfilePicker = false,
                showCastCredentialWarning = false,
                lanSetupActive = false,
                hasActiveReminderBanner = false,
                hasCatchupDiagnosticsOpen = false,
                hasWindowFocus = false,
                isResumed = true,
                isInPip = false,
            ),
        )
        assertFalse(
            MainActivity.shouldHoldAfrTransition(
                activeSection = NavSection.TV_GUIDE,
                showOnboardingOverlay = false,
                showProfilePicker = false,
                showCastCredentialWarning = false,
                lanSetupActive = false,
                hasActiveReminderBanner = false,
                hasCatchupDiagnosticsOpen = false,
                hasWindowFocus = true,
                isResumed = true,
                isInPip = false,
            ),
        )
        assertTrue(MainActivity.shouldHoldAfrForUiState(MainUiState(activeSection = NavSection.SETTINGS)))
        assertTrue(MainActivity.shouldHoldAfrForUiState(MainUiState(showProfilePicker = true)))
        assertFalse(MainActivity.shouldHoldAfrForUiState(MainUiState(activeSection = NavSection.TV_GUIDE)))
    }

    // -------------------------------------------------------------------------
    // 3. Google Assistant MEDIA_PLAY_FROM_SEARCH
    // -------------------------------------------------------------------------

    @Test
    fun mediaPlayFromSearchParsesExtrasAndMatchesChannelsCleanly() {
        val parsedMovie = MainActivity.parseMediaPlayFromSearchExtras(
            action = MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH,
            mediaFocus = "vnd.android.cursor.item/movie",
            queryExtra = "  Blade Runner  ",
            titleExtra = null,
            textExtra = null,
            dataUriString = null,
        )
        assertNotNull(parsedMovie)
        assertEquals("Blade Runner", parsedMovie!!.query)
        assertTrue(parsedMovie.preferVod)

        val parsedUriFallback = MainActivity.parseMediaPlayFromSearchExtras(
            action = MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH,
            mediaFocus = "vnd.android.cursor.item/unstructured",
            queryExtra = null,
            titleExtra = null,
            textExtra = null,
            dataUriString = "https://example.invalid/play?q=ESPN",
        )
        assertNotNull(parsedUriFallback)
        assertEquals("ESPN", parsedUriFallback!!.query)
        assertFalse(parsedUriFallback.preferVod)

        val channels = listOf(
            ChannelEntity(channelId = "1", sourceId = "s", streamRef = "http://a", title = "ESPN HD", callSign = "ESPN", channelNumber = 206),
            ChannelEntity(channelId = "2", sourceId = "s", streamRef = "http://b", title = "CNN International", callSign = "CNN", channelNumber = 202),
        )
        assertEquals("1", MainActivity.findBestSearchChannelMatch(channels, "ESPN")?.channelId)
        assertEquals("2", MainActivity.findBestSearchChannelMatch(channels, "channel 202")?.channelId)
        assertEquals("2", MainActivity.findBestSearchChannelMatch(channels, "International")?.channelId)
        assertNull(MainActivity.findBestSearchChannelMatch(channels, "HBO"))
    }

    // -------------------------------------------------------------------------
    // 4. Watch Next Deduplication, Position/Completion & Module Gating
    // -------------------------------------------------------------------------

    @Test
    fun watchNextSelectionDeduplicatesFiltersCompletionAndRespectsModules() {
        val items = listOf(
            // Duplicate replay entries (different keys, same target)
            PlaybackProgressEntity(itemKey = "replay:r1", itemType = "replay", itemId = "r1", title = "Game 1", channelId = null, positionMs = 120_000L, durationMs = 600_000L, updatedAtEpochMs = 1000L),
            PlaybackProgressEntity(itemKey = "replay:r1 ", itemType = "replay", itemId = "r1", title = "Game 1 Dup", channelId = null, positionMs = 120_000L, durationMs = 600_000L, updatedAtEpochMs = 900L),
            // Completed >= 95% -> excluded
            PlaybackProgressEntity(itemKey = "recording:rec_done", itemType = "recording", itemId = "rec_done", title = "Done DVR", channelId = null, positionMs = 960_000L, durationMs = 1_000_000L, updatedAtEpochMs = 2000L),
            // Short peek < 15s -> excluded
            PlaybackProgressEntity(itemKey = "recording:rec_short", itemType = "recording", itemId = "rec_short", title = "Short DVR", channelId = null, positionMs = 5_000L, durationMs = 1_000_000L, updatedAtEpochMs = 2500L),
            // Valid recording
            PlaybackProgressEntity(itemKey = "recording:rec_ok", itemType = "recording", itemId = "rec_ok", title = "Good DVR", channelId = null, positionMs = 300_000L, durationMs = 1_000_000L, updatedAtEpochMs = 3000L),
        )

        val allEnabled = TvHomeChannelPublisher.selectEligibleWatchNextItems(items)
        assertEquals(listOf("recording:rec_ok", "replay:r1"), allEnabled.map { it.itemKey })

        val dvrDisabled = TvHomeChannelPublisher.selectEligibleWatchNextItems(items, dvrEnabled = false)
        assertEquals(listOf("replay:r1"), dvrDisabled.map { it.itemKey })

        val iptvDisabled = TvHomeChannelPublisher.selectEligibleWatchNextItems(items, iptvLiveEnabled = false)
        assertTrue(iptvDisabled.isEmpty())

        // Plex Watch Next: dedupe ratingKey, keep unwatched episode (type NEXT), skip watched/0-progress movie
        val plexItems = listOf(
            PlexMediaItem(ratingKey = "10", key = "/library/metadata/10", type = "episode", title = "Ep 1", grandparentTitle = "Show", viewOffsetMs = 0L, durationMs = 1_800_000L),
            PlexMediaItem(ratingKey = "10", key = "/library/metadata/10", type = "episode", title = "Ep 1 Dup", grandparentTitle = "Show", viewOffsetMs = 0L, durationMs = 1_800_000L),
            PlexMediaItem(ratingKey = "20", key = "/library/metadata/20", type = "movie", title = "Unstarted Movie", viewOffsetMs = 0L, durationMs = 5_000_000L),
            PlexMediaItem(ratingKey = "30", key = "/library/metadata/30", type = "movie", title = "Halfway Movie", viewOffsetMs = 2_000_000L, durationMs = 5_000_000L),
            PlexMediaItem(ratingKey = "40", key = "/library/metadata/40", type = "movie", title = "Finished Movie", viewOffsetMs = 4_900_000L, durationMs = 5_000_000L),
        )
        val plexSelected = TvHomeChannelPublisher.selectEligiblePlexWatchNextItems(plexItems, ParentRules())
        assertEquals(listOf("10", "30"), plexSelected.map { it.ratingKey })
    }

    // -------------------------------------------------------------------------
    // 5. TvFocusRestoreScope Bounded LRU & Stale Eviction
    // -------------------------------------------------------------------------

    @Test
    fun tvFocusRestoreScopeEvictsStaleAndLeastRecentlyUsedEntries() {
        val savedKey = mutableStateOf<String?>(null)
        val scope = TvFocusRestoreScope(savedKeyState = savedKey, maxEntries = 3)

        val r1 = scope.rememberRequester("ch_1")
        scope.mark("ch_1")
        assertSame(r1, scope.restoreTarget())

        scope.rememberRequester("ch_2")
        scope.rememberRequester("ch_3")
        // Inserting ch_4 evicts LRU key "ch_1" and clears stale savedKey/lastFocused!
        scope.rememberRequester("ch_4")

        assertFalse(scope.containsKey("ch_1"))
        for (kept in listOf("ch_2", "ch_3", "ch_4")) assertTrue(kept, scope.containsKey(kept))
        assertNull(savedKey.value)
        assertNull(scope.restoreTarget())

        // Explicit evict clears the marked target cleanly
        scope.mark("ch_3")
        assertNotNull(scope.restoreTarget())
        scope.evict("ch_3")
        assertNull(scope.restoreTarget())

        scope.mark("ch_2")
        scope.evict("ch_2")
        assertFalse(scope.containsKey("ch_2"))
        assertNull(scope.restoreTarget())
    }

    // -------------------------------------------------------------------------
    // 6. External Player ActivityResult Parsing
    // -------------------------------------------------------------------------

    @Test
    fun externalPlayerResultParserHandlesMxPlayerVlcKodiAndCompletion() {
        val mxPaused = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "user",
            positionRaw = 450_000,
            durationRaw = 3_600_000,
        )
        assertNotNull(mxPaused)
        assertEquals(450_000L, mxPaused!!.positionMs)
        assertEquals(3_600_000L, mxPaused.durationMs)
        assertFalse(mxPaused.completed)

        val mxCompleted = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "playback_completion",
            positionRaw = null,
            durationRaw = 1_800_000L,
        )
        assertNotNull(mxCompleted)
        assertTrue(mxCompleted!!.completed)
        assertEquals(1_800_000L, mxCompleted.positionMs)

        val vlcCanceledWithExtras = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_CANCELED,
            endBy = null,
            positionRaw = 950_000L,
            durationRaw = 1_000_000L,
        )
        assertNotNull(vlcCanceledWithExtras)
        assertFalse(vlcCanceledWithExtras!!.completed) // The title-level preference decides.
        assertEquals(950_000L, vlcCanceledWithExtras.positionMs)

        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_CANCELED,
                endBy = null,
                positionRaw = null,
                durationRaw = null,
            ),
        )
    }
}
