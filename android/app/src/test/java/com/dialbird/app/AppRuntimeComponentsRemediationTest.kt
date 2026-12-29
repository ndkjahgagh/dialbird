package com.dialbird.app

import androidx.work.ListenableWorker
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.ingest.SyncSummary
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.AfrMode
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.reminder.ReminderDeliveryDecision
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.testing.InMemorySharedPreferences
import com.dialbird.app.vm.core.AndroidPlexPlatform
import com.dialbird.app.vm.core.CastLiveHistoryGate
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import com.dialbird.app.vm.core.isUnmeteredNetworkCapabilities
import com.dialbird.app.vod.VodDownloadService
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * Dedicated unit tests covering previously untested `:app` runtime classes and verified P0–P3
 * remediations (`P0-13`, `APP-P1-1..12`, `APP-P2-2..6`, `APP-P3-4`, `APP-P3-6`).
 */
class AppRuntimeComponentsRemediationTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sharedPrefsCastPrefsUsesSha256WithoutHashCodeCollisionsAndFailsClosedOnBlankScope() {
        val prefs = InMemorySharedPreferences()
        val castPrefs = SharedPrefsCastPrefs(prefs)

        // Classic 32-bit String.hashCode() collision pair: "FB" and "Ea" share hashCode() == 2236
        assertEquals("FB".hashCode(), "Ea".hashCode())
        assertNotEquals(SharedPrefsCastPrefs.scopePrefKey("FB"), SharedPrefsCastPrefs.scopePrefKey("Ea"))

        assertFalse(castPrefs.isCastWarningAcknowledged(""))
        assertFalse(castPrefs.isCastWarningAcknowledged("   "))
        castPrefs.acknowledgeCastWarning("")
        assertTrue(prefs.data.isEmpty())

        castPrefs.acknowledgeCastWarning("p1\u0000dev-FB")
        assertTrue(castPrefs.isCastWarningAcknowledged("p1\u0000dev-FB"))
        assertFalse(castPrefs.isCastWarningAcknowledged("p1\u0000dev-Ea"))
        assertFalse(castPrefs.isCastWarningAcknowledged("p2\u0000dev-FB"))
    }

    @Test
    fun sharedPrefsCastPrefsForgetsAnUnreachableSessionWhenTheReferenceChanges() {
        val castPrefs = SharedPrefsCastPrefs(InMemorySharedPreferences())
        castPrefs.putLastCastRef("{}", "sid-1")
        assertNull(castPrefs.unreachableCastSessionId())

        castPrefs.markCastSessionUnreachable("sid-1")
        assertEquals("sid-1", castPrefs.unreachableCastSessionId())
        assertEquals("sid-1", castPrefs.lastCastSessionId())
        castPrefs.putLastCastRef("{}", "sid-1")
        assertNull(castPrefs.unreachableCastSessionId())

        castPrefs.markCastSessionUnreachable("sid-1")
        castPrefs.clearLastCastRef()
        assertNull(castPrefs.unreachableCastSessionId())
    }

    @Test
    fun castLiveHistoryGateCommitsZeroPositionLiveStreamAfterMonotonicDwellAndResetsOnInterruption() {
        var nowMs = 1_000L
        val target = CastTargetRef(
            type = "live",
            channelId = "ch_espn",
            sourceId = "src_1",
            loadNonce = "nonce-1",
            contentHash = "hash-1",
        )
        val gate = CastLiveHistoryGate(
            expected = target,
            clockMs = { nowMs },
            minLiveDwellMs = 5_000L,
        )

        // Playing with DMR position stuck at 0ms accumulates wall-clock dwell
        assertFalse(gate.advanced(playing = true, positionMs = 0L, remote = target, remoteHash = "hash-1"))
        nowMs += 3_000L
        assertFalse(gate.advanced(playing = true, positionMs = 0L, remote = target, remoteHash = "hash-1"))
        // Interruption (paused/buffering -> playing=false) resets dwell timer cleanly
        nowMs += 1_000L
        assertFalse(gate.advanced(playing = false, positionMs = 0L, remote = target, remoteHash = "hash-1"))
        nowMs += 1_000L
        assertFalse(gate.advanced(playing = true, positionMs = 0L, remote = target, remoteHash = "hash-1"))
        nowMs += 4_999L
        assertFalse(gate.advanced(playing = true, positionMs = 0L, remote = target, remoteHash = "hash-1"))
        nowMs += 1L
        assertTrue(gate.advanced(playing = true, positionMs = 0L, remote = target, remoteHash = "hash-1"))
    }

    @Test
    fun languageSelectionWinsWhileAndroidThirteenStillReturnsThePreviousLocale() {
        assertEquals("fr", AppLocaleContext.choosePlatformTag("ar", "fr", migrated = true, pending = "fr"))
        assertEquals("", AppLocaleContext.choosePlatformTag("ar", "", migrated = true, pending = ""))
        assertEquals("ar", AppLocaleContext.choosePlatformTag("ar", "fr", migrated = true))
        assertEquals("", AppLocaleContext.choosePlatformTag("", "fr", migrated = true))
        assertEquals("fr", AppLocaleContext.choosePlatformTag("", "fr", migrated = false))
    }

    @Test
    fun localeSupportFallsBackToStoredTagOnApi33WhenPlatformAndAppCompatListsAreEmpty() {
        // Cold background process on Android 13-16 where LocaleManager & AppCompat return null
        assertEquals(
            Locale.forLanguageTag("es"),
            AppLocaleContext.resolveEffectiveOverrideLocale(
                platformLocale = null,
                appCompatLocale = null,
                storedTag = "es",
            ),
        )
        // Platform LocaleManager takes precedence when populated
        assertEquals(
            Locale.forLanguageTag("fr"),
            AppLocaleContext.resolveEffectiveOverrideLocale(
                platformLocale = Locale.forLanguageTag("fr"),
                appCompatLocale = Locale.forLanguageTag("de"),
                storedTag = "es",
            ),
        )
        // AppCompat takes precedence over stored tag when platform is null
        assertEquals(
            Locale.forLanguageTag("pt-BR"),
            AppLocaleContext.resolveEffectiveOverrideLocale(
                platformLocale = null,
                appCompatLocale = Locale.forLanguageTag("pt-BR"),
                storedTag = "es",
            ),
        )
        assertNull(
            AppLocaleContext.resolveEffectiveOverrideLocale(
                platformLocale = null,
                appCompatLocale = null,
                storedTag = "",
            ),
        )
    }

    @Test
    fun unmeteredNetworkGateRejectsMeteredWifiHotspotAndSmbProbeRejectsLiteralProbeFilenameNotFound() {
        // APP-P1-11: Metered Wi-Fi (e.g. mobile hotspot) MUST be rejected!
        assertFalse(isUnmeteredNetworkCapabilities(hasNotMeteredCapability = false, isActiveNetworkMetered = false))
        assertFalse(isUnmeteredNetworkCapabilities(hasNotMeteredCapability = true, isActiveNetworkMetered = true))
        assertTrue(isUnmeteredNetworkCapabilities(hasNotMeteredCapability = true, isActiveNetworkMetered = false))

        // APP-P2-6: Missing media file literally named "probe" must NOT be treated as reachable when isConnectivityProbe = false
        assertFalse(
            AndroidPlexPlatform.interpretSmbProbeResult(
                res = SmbSizeResult.NotFound,
                relativePath = "Movies/probe",
                isConnectivityProbe = false,
            ),
        )
        assertTrue(
            AndroidPlexPlatform.interpretSmbProbeResult(
                res = SmbSizeResult.NotFound,
                relativePath = "Movies/probe",
                isConnectivityProbe = true,
            ),
        )
        assertTrue(
            AndroidPlexPlatform.interpretSmbProbeResult(
                res = SmbSizeResult.Found(1024L),
                relativePath = "Movies/probe",
                isConnectivityProbe = false,
            ),
        )
    }

    @Test
    fun periodicSyncWorkerPropagatesPlexOnlyFailureAndPicksAdultOwnerForAutoDvr() {
        // APP-P1-12: Plex-only failure propagates to retry / failure
        assertEquals(
            ListenableWorker.Result.retry(),
            PeriodicSyncWorker.resolveWorkerResult(
                summary = null,
                plexFailed = true,
                runAttemptCount = 0,
            ),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            PeriodicSyncWorker.resolveWorkerResult(
                summary = null,
                plexFailed = true,
                runAttemptCount = 3,
            ),
        )
        assertEquals(
            ListenableWorker.Result.retry(),
            PeriodicSyncWorker.resolveWorkerResult(
                summary = SyncSummary(
                    syncedSources = 1,
                    failedSources = 0,
                    totalVisibleChannels = 10,
                    totalReplays = 0,
                    errorMessages = emptyList(),
                ),
                plexFailed = true,
                runAttemptCount = 1,
            ),
        )
        assertEquals(
            ListenableWorker.Result.success(),
            PeriodicSyncWorker.resolveWorkerResult(
                summary = null,
                plexFailed = false,
                runAttemptCount = 0,
            ),
        )

        // APP-P1-5: Background Auto-DVR evaluates against adult/default owner even when Kids profile is active
        val defaultAdult = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", isKidsProfile = false)
        val kids = UserProfileEntity(id = "kids_1", name = "Kids", isKidsProfile = true)
        assertEquals(
            UserProfileEntity.DEFAULT_ID,
            PeriodicSyncWorker.resolveAutoDvrOwnerProfile(
                allProfiles = listOf(defaultAdult, kids),
                fallbackProfile = kids,
            )?.id,
        )
    }

    @Test
    fun reminderAlarmReceiverAvoidsDoubleDecodeAndNeverBurnsAdultReminderOnKidsProfileOrFiresDisabledSource() {
        // APP-P2-3: Single percent-decoding preserves literal % and + characters
        assertEquals(
            "rem_100%+live",
            ReminderAlarmReceiver.extractReminderIdFromRawData(
                extraId = null,
                encodedSchemeSpecificPart = "rem_100%25%2Blive",
            ),
        )

        val reminder = ReminderEntity(
            reminderId = "rem_espn",
            channelId = "ch_espn",
            title = "NBA Tipoff",
            triggerEpochSec = 1_700_000_000L,
        )
        val channel = ChannelEntity(
            channelId = "ch_espn",
            sourceId = "src_1",
            streamRef = "https://cdn.example/espn.ts",
            title = "ESPN",
            bucket = "US Sports",
        )
        val enabledSource = PlaylistSourceEntity(
            id = "src_1",
            name = "Primary",
            sourceType = "M3U_PLAYLIST",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            enabled = true,
        )
        val disabledSource = enabledSource.copy(enabled = false)
        val adultOwner = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult", isKidsProfile = false)
        val kidsActive = UserProfileEntity(id = "kids_1", name = "Kids", isKidsProfile = true, allowedGroupsJson = """["Kids"]""")

        // Disabled source must NOT fire
        assertEquals(
            ReminderDeliveryDecision.MARK_FIRED_SKIP,
            ReminderAlarmReceiver.evaluateReminderDelivery(
                reminder = reminder,
                activeProfile = adultOwner,
                ownerProfile = adultOwner,
                rawRules = ParentRules(enabled = false),
                channel = channel,
                pref = null,
                source = disabledSource,
            ),
        )

        // Transient null profile lookup must suppress WITHOUT burning the reminder
        assertEquals(
            ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING,
            ReminderAlarmReceiver.evaluateReminderDelivery(
                reminder = reminder,
                activeProfile = null,
                ownerProfile = adultOwner,
                rawRules = ParentRules(enabled = false),
                channel = channel,
                pref = null,
                source = enabledSource,
            ),
        )

        // Adult reminder firing while Kids profile is active suppresses display WITHOUT burning fired=1
        assertEquals(
            ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING,
            ReminderAlarmReceiver.evaluateReminderDelivery(
                reminder = reminder,
                activeProfile = kidsActive,
                ownerProfile = adultOwner,
                rawRules = ParentRules(enabled = false),
                channel = channel,
                pref = null,
                source = enabledSource,
            ),
        )

        // Adult reminder while Adult profile active delivers cleanly
        assertEquals(
            ReminderDeliveryDecision.DELIVER,
            ReminderAlarmReceiver.evaluateReminderDelivery(
                reminder = reminder,
                activeProfile = adultOwner,
                ownerProfile = adultOwner,
                rawRules = ParentRules(enabled = false),
                channel = channel,
                pref = null,
                source = enabledSource,
            ),
        )
    }

    @Test
    fun vodDownloadServiceTimeoutLatchAndArtworkLoaderVersionedDirsBehaveSafely() {
        // APP-P1-7: Resetting running state clears pendingStartCount and timeout latch
        VodDownloadService.setRunningForTest(true)
        VodDownloadService.setPendingStartCountForTest(3)
        assertEquals(3, VodDownloadService.pendingStartCount)
        VodDownloadService.setRunningForTest(false)
        assertEquals(0, VodDownloadService.pendingStartCount)
        assertFalse(VodDownloadService.timedOut)

        // APP-P1-6: Versioned Jellyfin cache dirs never delete the active generation directory
        val cacheRoot = tempFolder.newFolder("coil-cache")
        val legacyV1Dir = File(cacheRoot, "jellyfin_image_cache").apply { mkdirs() }
        val legacyV2Dir = File(cacheRoot, "jellyfin_image_cache_v2").apply { mkdirs() }
        // Older releases left per-launch "v3_g" directories behind; they must still be purged.
        val oldGenDir = File(cacheRoot, "jellyfin_image_cache_v3_g1_100").apply { mkdirs() }
        val activeGenDir = File(cacheRoot, "jellyfin_image_cache_v3_g2_200").apply { mkdirs() }
        val unrelatedDir = File(cacheRoot, "coil_default_cache").apply { mkdirs() }

        val retired = AndroidArtworkLoaders.collectRetiredJellyfinCacheDirs(
            cacheRoot = cacheRoot,
            retiredDir = oldGenDir,
            activeDirName = activeGenDir.name,
        )
        assertTrue("Expected legacy v1/v2 + retired generation dirs to be rotated for purge", retired.size >= 3)
        assertTrue("Active Jellyfin generation directory must remain untouched", activeGenDir.isDirectory)
        assertTrue("Unrelated cache directory must remain untouched", unrelatedDir.isDirectory)
        assertFalse("Legacy v1 cache dir should have been rotated out of place", legacyV1Dir.exists())
        assertFalse("Legacy v2 cache dir should have been rotated out of place", legacyV2Dir.exists())
    }

    @Test
    fun storageUseCountsEveryArtworkCacheDirectoryAndNothingElse() {
        val cacheRoot = tempFolder.newFolder("artwork-names")
        val stable = AndroidArtworkLoaders.stableJellyfinCacheDir(cacheRoot, "https://jellyfin.example.invalid".toHttpUrl(), "user")
        for (name in listOf("image_cache", "jellyfin_image_cache_v2", "jellyfin_image_cache_v3_g1_100", stable.name)) {
            assertTrue(name, AndroidArtworkLoaders.isArtworkCacheDirName(name))
        }
        for (name in listOf("media3_vod_cache", "dialbird_timeshift", "startup_catalog.json")) {
            assertFalse(name, AndroidArtworkLoaders.isArtworkCacheDirName(name))
        }
    }

    @Test
    fun afrDisplayControllerFixesLoopWhitelistFailClosedCadenceTieBreakAndCaseInsensitiveHz() {
        // APP-P1-1 (1): AfrSwitchAttemptGuard prevents infinite DisplayListener loop & caps retries
        var clock = 1_000L
        assertEquals(2_000, AfrDisplayController.resyncPauseMs(AfrMode.ALWAYS_MATCH, 0))
        assertEquals(3_000, AfrDisplayController.resyncPauseMs(AfrMode.ALWAYS_MATCH, 3_000))
        assertEquals(null, AfrDisplayController.resyncPauseMs(AfrMode.SEAMLESS_ONLY, 3_000))
        val guard = AfrDisplayController.AfrSwitchAttemptGuard(
            maxAttemptsPerTarget = 2,
            settleTimeoutMs = 3_000L,
            clockMs = { clock },
        )
        guard.recordApply(displayId = 0, targetModeId = 7, markPending = true)
        assertTrue(guard.shouldDeferListenerReset(displayId = 0, currentModeId = 1))
        assertTrue(guard.isRetrySuppressed(displayId = 0, targetModeId = 7))
        assertFalse(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 7,
                activeModeId = 1,
                lastAppliedDisplayModeId = 7,
                currentWindowPreferredModeId = 7,
                pendingAfrTargetModeId = 7,
            ),
        )
        // After settle timeout, 2nd attempt allowed; after 2nd attempt, retries stay suppressed
        clock += 3_500L
        assertFalse(guard.shouldDeferListenerReset(displayId = 0, currentModeId = 1))
        assertFalse(guard.isRetrySuppressed(displayId = 0, targetModeId = 7))
        guard.recordApply(displayId = 0, targetModeId = 7, markPending = true)
        clock += 3_500L
        assertTrue("Retry must remain suppressed after reaching maxAttemptsPerTarget", guard.isRetrySuppressed(displayId = 0, targetModeId = 7))
        assertFalse(
            MainActivity.shouldApplyDisplayModeChange(
                targetModeId = 7,
                activeModeId = 1,
                lastAppliedDisplayModeId = 0,
                currentWindowPreferredModeId = 7,
                retrySuppressed = true,
            ),
        )

        // APP-P1-1 (2): Non-empty whitelist MUST fail closed (never fall back to sameResFallback!)
        val m60 = MainActivity.DisplayModeSpec(1, 3840, 2160, 60f)
        val m24 = MainActivity.DisplayModeSpec(2, 3840, 2160, 23.976f)
        val impossibleWhitelist = MainActivity.parseAfrWhitelist(
            entriesRaw = setOf("1920x1080@50HZ"),
        )
        val failClosedResult = MainActivity.selectBestAfrDisplayMode(
            afrMode = AfrMode.ALWAYS_MATCH,
            videoFpsFloat = 23.976f,
            videoActive = true,
            currentMode = m60,
            baselineMode = m60,
            supportedModes = listOf(m60, m24),
            whitelist = impossibleWhitelist,
        )
        assertEquals(0, failClosedResult.targetModeId)
        assertNull(failClosedResult.selectedSpec)

        // APP-P1-1 (3): findMatchingMode picks exact 23.976Hz over 24.000Hz even if 24.000Hz is listed first
        val m24000 = MainActivity.DisplayModeSpec(10, 3840, 2160, 24.000f)
        val m23976 = MainActivity.DisplayModeSpec(11, 3840, 2160, 23.976f)
        val hotplugMatched = MainActivity.findMatchingMode(
            modes = listOf(m24000, m23976),
            target = MainActivity.DisplayModeSpec(99, 3840, 2160, 23.976f),
        )
        assertEquals(11, hotplugMatched?.modeId)

        // APP-P1-1 (3): Case-insensitive HZ suffix in both parseAfrWhitelist and allows()
        val upperHzWhitelist = MainActivity.parseAfrWhitelist(
            entriesRaw = setOf("3840x2160@60HZ"),
            refreshRatesRaw = setOf("59.94HZ", "60Hz"),
        )
        assertTrue(upperHzWhitelist.allows(m60))
        assertFalse(upperHzWhitelist.allows(m23976))
    }

    @Test
    fun voiceSearchReadinessPipPrePromoteNetworkDedupAndTrimPolicyWorkCleanly() {
        // APP-P1-2: Cold-start state with isSyncing = false & empty catalog must NOT short-circuit search
        val coldStartState = MainUiState(isSyncing = false, hasLoadedCatalog = false, visibleChannels = emptyList())
        assertFalse(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(coldStartState))
        assertTrue(DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(coldStartState.copy(hasLoadedCatalog = true)))
        assertTrue(
            DeepLinkAndSearchRouter.isCatalogReadyForVoiceSearch(
                coldStartState.copy(jellyfin = JellyfinUiState(isConfigured = true)),
            ),
        )

        // APP-P1-8: Pre-promote background audio in onUserLeaveHint/onPause on handheld only
        assertTrue(
            PipWindowController.shouldPrePromoteBackgroundAudio(
                isChangingConfigurations = false,
                isTvDevice = false,
                isInPictureInPictureMode = false,
                dismissedFromPip = false,
                alreadyPromotedAttemptId = 0L,
                shouldContinueBackgroundLiveAudio = true,
            ),
        )
        assertFalse(
            PipWindowController.shouldPrePromoteBackgroundAudio(
                isChangingConfigurations = false,
                isTvDevice = true,
                isInPictureInPictureMode = false,
                dismissedFromPip = false,
                alreadyPromotedAttemptId = 0L,
                shouldContinueBackgroundLiveAudio = true,
            ),
        )
        assertFalse(
            PipWindowController.shouldPrePromoteBackgroundAudio(
                isChangingConfigurations = false,
                isTvDevice = false,
                isInPictureInPictureMode = false,
                dismissedFromPip = false,
                alreadyPromotedAttemptId = 42L,
                shouldContinueBackgroundLiveAudio = true,
            ),
        )

        // APP-P2-2: DialbirdApplication DNS flush suppresses cold-start pair & identical Wi-Fi RSSI ticks
        val fpInitAvail = DialbirdApplication.NetworkStateFingerprint(100L, DialbirdApplication.TRANSPORT_MASK_UNKNOWN, true, false)
        val fpInitCaps = DialbirdApplication.NetworkStateFingerprint(100L, 1, true, true)
        assertFalse(DialbirdApplication.shouldFlushNegativeDnsCache(null, fpInitAvail))
        assertFalse(DialbirdApplication.shouldFlushNegativeDnsCache(fpInitAvail, fpInitCaps))
        assertFalse("Identical RSSI capabilities tick must NOT flush negative DNS cache", DialbirdApplication.shouldFlushNegativeDnsCache(fpInitCaps, fpInitCaps))
        assertTrue(
            "Network handle change MUST flush negative DNS cache",
            DialbirdApplication.shouldFlushNegativeDnsCache(fpInitCaps, fpInitCaps.copy(networkHandle = 200L)),
        )

        // APP-P2-2: MainViewModel.NetworkConnectivityTracker suppresses cold-start pair & RSSI ticks and handles onLost cleanly
        val tracker = MainViewModel.NetworkConnectivityTracker()
        assertEquals(MainViewModel.NetworkTransitionDecision.IGNORE, tracker.onAvailable(100L))
        assertEquals(MainViewModel.NetworkTransitionDecision.IGNORE, tracker.onCapabilitiesChanged(100L, 1, hasInternet = true, validated = true))
        assertEquals(MainViewModel.NetworkTransitionDecision.IGNORE, tracker.onCapabilitiesChanged(100L, 1, hasInternet = true, validated = true))
        assertEquals(MainViewModel.NetworkTransitionDecision.REFRESH_PLEX, tracker.onAvailable(200L))
        assertEquals(MainViewModel.NetworkTransitionDecision.REFRESH_PLEX, tracker.onLost(200L))
        assertEquals(MainViewModel.NetworkTransitionDecision.CANCEL_PENDING, tracker.onLost(100L))

        // APP-P3-6: Android 14+ non-deprecated trim levels behave properly
        assertTrue(DialbirdApplication.shouldTrimHalfImageCache(DialbirdApplication.TRIM_LEVEL_UI_HIDDEN))
        assertTrue(DialbirdApplication.shouldClearImageCaches(DialbirdApplication.TRIM_LEVEL_BACKGROUND))
        assertTrue(DialbirdApplication.shouldNotifyMediaBufferTrim(DialbirdApplication.TRIM_LEVEL_BACKGROUND))
    }
}
