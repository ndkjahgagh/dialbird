package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PersonalizationHealthState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaProgressEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.data.ingest.SyncStringKey
import com.dialbird.app.i18n.ComposeSyncMessageResolver
import com.dialbird.app.i18n.toComposeResource
import com.dialbird.app.localmedia.LocalMediaEditionWithDetails
import com.dialbird.app.localmedia.LocalMediaScanProgress
import com.dialbird.app.localmedia.LocalSkippedEntry
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRecoveryEvent
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.resolveOnboardingSteps
import com.dialbird.app.ui.guide.GuideProgramActionKind
import com.dialbird.app.ui.guide.GuideProgramReplayEligibility
import com.dialbird.app.ui.guide.GuideSpotlightBanner
import com.dialbird.app.ui.guide.GuideSpotlightFocusState
import com.dialbird.app.ui.guide.GuideHealthBanner
import com.dialbird.app.ui.guide.isProgramSyntheticCatchupEligible
import com.dialbird.app.ui.guide.resolveGuideProgramActionPlan
import com.dialbird.app.ui.guide.resolveGuideProgramReplayEligibility
import com.dialbird.app.ui.guide.resolveHeldGuideNotices
import com.dialbird.app.ui.localmedia.LocalMediaLibraryContent
import com.dialbird.app.ui.multiview.resolveMultiViewFocusTargetIndex
import com.dialbird.app.ui.player.CoalescedSeekController
import com.dialbird.app.ui.player.StatsForNerdsOverlay
import com.dialbird.app.ui.player.canSeekInPlayer
import com.dialbird.app.ui.recording.AutoDvrRulesCard
import com.dialbird.app.ui.settings.UserSyncSettingsCard
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.PlexOfflineAlternateDialog
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.app.vm.dvr.AutoDvrRuleExplanation
import com.dialbird.app.vm.localmedia.LocalMediaUiState
import com.dialbird.app.vm.plex.PlexOfflineAlternatePrompt
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.WorkCopyAvailability
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class Wave3ASharedUiRemediationTest {

    // -------------------------------------------------------------------------
    // U03: Cast-aware seekability + relative-delta coalesced seek controller
    // -------------------------------------------------------------------------

    @Test
    fun u03_canSeekInPlayer_followsAllowsCastSeekingWhenCastConnected() {
        // Live stream with local timeshift disabled: still seekable on Cast if Cast allows seeking.
        assertTrue(
            canSeekInPlayer(
                isLiveStream = true,
                isSeekable = false,
                liveTimeshiftSec = 0,
                isCastConnected = true,
                allowsCastSeeking = true,
            ),
        )
        // VOD locally seekable: MUST NOT allow seeking on Cast when Cast disallows seeking (e.g., live Cast receiver).
        assertFalse(
            canSeekInPlayer(
                isLiveStream = false,
                isSeekable = true,
                liveTimeshiftSec = 600,
                isCastConnected = true,
                allowsCastSeeking = false,
            ),
        )
        // Local (non-Cast) behavior remains unchanged.
        assertTrue(
            canSeekInPlayer(
                isLiveStream = false,
                isSeekable = true,
                liveTimeshiftSec = 0,
                isCastConnected = false,
                allowsCastSeeking = false,
            ),
        )
        assertFalse(
            canSeekInPlayer(
                isLiveStream = true,
                isSeekable = true,
                liveTimeshiftSec = 0,
                isCastConnected = false,
                allowsCastSeeking = true,
            ),
        )
    }

    @Test
    fun u03_coalescedSeekController_accumulatesRelativeDeltaDuringCastWithoutStaleLocalClock() {
        val controller = CoalescedSeekController()

        // Repeated FF/RW presses while casting must accumulate a signed relative delta
        // and never compute an absolute target from a stale local player position.
        val afterFirst = controller.step(
            currentPosMs = 999_000L,
            durationMs = 3_600_000L,
            deltaMs = 15_000L,
            isLiveTimeshift = false,
            isRelativeOnly = true,
        )
        assertEquals(15_000L, afterFirst)
        assertNull(controller.pendingTargetMs)
        assertTrue(controller.isRelativeOnly)
        assertTrue(controller.isActive)

        val afterSecond = controller.step(
            currentPosMs = 999_000L,
            durationMs = 3_600_000L,
            deltaMs = 15_000L,
            isLiveTimeshift = false,
            isRelativeOnly = true,
        )
        assertEquals(30_000L, afterSecond)
        assertNull(controller.pendingTargetMs)

        val afterBack = controller.step(
            currentPosMs = 999_000L,
            durationMs = 3_600_000L,
            deltaMs = -10_000L,
            isLiveTimeshift = false,
            isRelativeOnly = true,
        )
        assertEquals(20_000L, afterBack)
        assertNull(controller.pendingTargetMs)

        // Commit produces signed delta (+20s) for seekRelativeSinglePlayer(deltaMs).
        assertEquals(20_000L, controller.consumeCommitDelta())
        assertFalse(controller.isActive)
        assertNull(controller.consumeCommitDelta())

        // Connection change cancels any in-flight burst cleanly.
        controller.step(
            currentPosMs = 120_000L,
            durationMs = 3_600_000L,
            deltaMs = -30_000L,
            isLiveTimeshift = false,
            isRelativeOnly = true,
        )
        assertTrue(controller.isActive)
        controller.cancel()
        assertFalse(controller.isActive)
        assertEquals(0L, controller.accumulatedDeltaMs)
        assertNull(controller.pendingTargetMs)
    }

    // -------------------------------------------------------------------------
    // U01: Multi-View zoom focus target resolution
    // -------------------------------------------------------------------------

    @Test
    fun u01_resolveMultiViewFocusTargetIndex_pinsToValidZoomedTileAndFallsBackSafely() {
        assertEquals(2, resolveMultiViewFocusTargetIndex(tileCount = 4, focusedTileIndex = 0, zoomedTileIndex = 2))
        // After grid shrinks below previous zoomed index, fall back cleanly to coerced focused tile.
        assertEquals(1, resolveMultiViewFocusTargetIndex(tileCount = 2, focusedTileIndex = 3, zoomedTileIndex = 2))
        assertEquals(0, resolveMultiViewFocusTargetIndex(tileCount = 0, focusedTileIndex = 1, zoomedTileIndex = 0))
    }

    // -------------------------------------------------------------------------
    // T02: Per-channel catchupDisabled suppresses catch-up even with sibling capability
    // -------------------------------------------------------------------------

    @Test
    fun t02_guideSpotlightBanner_hidesCatchupWhenChannelCatchupDisabledDespiteSiblingSupport() {
        val nowSec = 1_750_000_000L
        val pastProgram = EpgProgramEntity(
            id = 101L,
            sourceId = "src-1",
            tvgIdLower = "ch.disabled",
            startEpochSec = nowSec - 7_200L,
            endEpochSec = nowSec - 3_600L,
            title = "Evening News",
        )
        val disabledChannel = ChannelEntity(
            channelId = "ch-disabled",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/101.ts",
            title = "No Catchup HD",
            tvgId = "ch.disabled",
            tvgIdLower = "ch.disabled",
            hasCatchup = true,
            catchupDays = 7,
            catchupSource = "http://example.invalid/timeshift/{start}/{duration}",
            catchupType = "xc",
            catchupDisabled = true,
        )
        val siblingChannel = ChannelEntity(
            channelId = "ch-sibling",
            sourceId = "src-1",
            streamRef = "http://example.invalid/live/102.ts",
            title = "Sibling Catchup HD",
            tvgId = "ch.sibling",
            tvgIdLower = "ch.sibling",
            hasCatchup = false,
            catchupDisabled = false,
        )
        val siblingProgram = pastProgram.copy(id = 102L, tvgIdLower = "ch.sibling", title = "Late Movie")

        // Resolver contract: catchupDisabled short-circuits synthetic & replay eligibility even when source is catch-up capable.
        assertFalse(
            isProgramSyntheticCatchupEligible(
                channel = disabledChannel,
                program = pastProgram,
                nowSec = nowSec,
                catchupCapableSourceIds = setOf("src-1"),
            ),
        )
        assertEquals(
            GuideProgramReplayEligibility.NONE,
            resolveGuideProgramReplayEligibility(
                channel = disabledChannel,
                program = pastProgram,
                nowSec = nowSec,
                allowCatchup = true,
                isSyntheticCatchupEligible = true,
            ),
        )
        val disabledPlan = resolveGuideProgramActionPlan(
            channel = disabledChannel,
            program = pastProgram,
            nowSec = nowSec,
            reminders = emptyList(),
            allowCatchup = true,
            isSyntheticCatchupEligible = true,
        )
        assertTrue(
            disabledPlan.actions.none {
                it.kind == GuideProgramActionKind.PLAY_CATCHUP ||
                    it.kind == GuideProgramActionKind.PLAY_SYNTHETIC_CATCHUP
            },
        )
        assertTrue(
            isProgramSyntheticCatchupEligible(
                channel = siblingChannel,
                program = siblingProgram,
                nowSec = nowSec,
                catchupCapableSourceIds = setOf("src-1"),
            ),
        )

        // Compose rendering contract: GuideSpotlightBanner hides catch-up buttons for catchupDisabled channel
        // while showing synthetic catch-up for sibling channel on the same source.
        val playCatchupLabel = runBlocking { getString(Res.string.guide_play_catchup_replay) }
        val syntheticCatchupLabel = runBlocking { getString(Res.string.guide_synthetic_catchup) }
        withTestDialbirdStore(sourceId = "src-1", channels = listOf(disabledChannel, siblingChannel)) { store, _ ->
            runDesktopComposeUiTest(width = 1280, height = 720) {
                val spotlightFocus = GuideSpotlightFocusState(
                    initialChannelId = disabledChannel.channelId,
                    initialProgramStart = pastProgram.startEpochSec,
                )
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            GuideSpotlightBanner(
                                onRecordProgram = null,
                                spotlightState = spotlightFocus,
                                channels = listOf(disabledChannel, siblingChannel),
                                activePreview = null,
                                previewAllowed = false,
                                guidePreviewChannelId = null,
                                autoPreviewEnabled = false,
                                reservePreviewFrame = false,
                                lazySliceSlot = { mutableStateOf(null) },
                                epgByChannelId = mapOf(
                                    disabledChannel.channelId to listOf(pastProgram),
                                    siblingChannel.channelId to listOf(siblingProgram),
                                ),
                                favoriteChannelIds = emptySet(),
                                nowSecState = mutableStateOf(nowSec),
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true,
                                isPhoneCompact = false,
                                viewModel = store,
                                onToggleFavorite = {},
                                allowCatchup = true,
                                catchupCapableSourceIds = setOf("src-1"),
                            )
                        }
                    }
                }
                waitForIdle()
                assertTrue(onAllNodesWithText(playCatchupLabel).fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText(syntheticCatchupLabel).fetchSemanticsNodes().isEmpty())

                // Switching focus to sibling channel on the same source surfaces catch-up.
                runOnIdle {
                    spotlightFocus.focusedChannelId = siblingChannel.channelId
                    spotlightFocus.focusedProgramStart = siblingProgram.startEpochSec
                }
                waitForIdle()
                onNodeWithText(syntheticCatchupLabel).assertIsDisplayed()
            }
        }
    }

    // -------------------------------------------------------------------------
    // T01: Held-guide shrink guard banner + explicit Accept reduced guide action
    // -------------------------------------------------------------------------

    @Test
    fun t01_guideHealthBanner_rendersHeldGuideFeedAndInvokesAcceptCallback() {
        val enabledSource = PlaylistSourceEntity(
            id = "src-held",
            name = "Primary IPTV",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val disabledSource = PlaylistSourceEntity(
            id = "src-disabled",
            name = "Disabled IPTV",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = false,
        )
        val mainState = MainUiState(
            sources = listOf(enabledSource, disabledSource),
            guideHealthBySource = mapOf(
                "src-held" to SourceGuideHealthEntry(
                    sourceId = "src-held",
                    sourceName = "Primary IPTV",
                    lastGuideSuccessEpochSec = 1_750_000_000L,
                    hasHeldGuideFeed = true,
                    heldGuideSummary = "180 stations dropped to 12",
                ),
                "src-disabled" to SourceGuideHealthEntry(
                    sourceId = "src-disabled",
                    sourceName = "Disabled IPTV",
                    hasHeldGuideFeed = true,
                    heldGuideSummary = "Should be ignored because source is disabled",
                ),
            ),
        )
        val notices = resolveHeldGuideNotices(mainState)
        assertEquals(1, notices.size)
        assertEquals("src-held", notices.single().sourceId)

        // Verify ComposeSyncMessageResolver maps ERR_GUIDE_SHRANK to the dedicated err_sync_guide_shrank key.
        assertEquals(Res.string.err_sync_guide_shrank, SyncStringKey.ERR_GUIDE_SHRANK.toComposeResource())
        val resolver = ComposeSyncMessageResolver { "en" }
        val expectedShrank = runBlocking { getString(Res.string.err_sync_guide_shrank) }
        val resolvedShrank = resolver.resolveString(SyncStringKey.ERR_GUIDE_SHRANK, "fallback")
        assertEquals(expectedShrank, resolvedShrank)

        val heldTitle = runBlocking { getString(Res.string.guide_health_held_title) }
        val acceptBtn = runBlocking { getString(Res.string.guide_health_accept_reduced_btn) }
        val acceptedSources = mutableListOf<String>()

        runDesktopComposeUiTest(width = 1280, height = 720) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    GuideHealthBanner(
                        health = GuideHealthSummary(
                            status = GuideHealthStatus.GUIDE_STALE,
                            latestGuideSyncEpochSec = 1_750_000_000L,
                            shouldShowBanner = true,
                            hasHeldGuideFeed = true,
                            heldGuideSummary = "180 stations dropped to 12",
                        ),
                        isSyncing = false,
                        isTvDevice = false,
                        activeTimeZone = TimeZone.getTimeZone("UTC"),
                        use24HourTime = true,
                        primaryActionFocusRequester = null,
                        onNavigateUp = { false },
                        onNavigateDown = { false },
                        onSyncAll = {},
                        onRetryGuide = {},
                        onOpenSettings = {},
                        heldGuideNotices = notices,
                        onAcceptHeldGuideFeed = { sourceId -> acceptedSources += sourceId },
                    )
                }
            }
            waitForIdle()
            onNodeWithText(heldTitle).assertIsDisplayed()
            onNodeWithText("180 stations dropped to 12", substring = true).assertIsDisplayed()
            onNodeWithText(acceptBtn).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf("src-held"), acceptedSources)
        }
    }

    // -------------------------------------------------------------------------
    // P01: Offline alternate-version confirmation dialog
    // -------------------------------------------------------------------------

    @Test
    fun p01_plexOfflineAlternateDialog_rendersDetailsLegacyWarningAndWiresConfirmDismiss() {
        val prompt = PlexOfflineAlternatePrompt(
            ratingKey = "rk-900",
            title = "Blade Runner",
            requestedPartId = 4001L,
            requestedVersionLabel = "4K HDR · Final Cut",
            downloadedDownloadId = "dl-42",
            downloadedPartId = 4002L,
            downloadedVersionLabel = "1080p · Theatrical",
            downloadedDurationMs = 7_020_000L, // 1h 57m
            downloadedLanguages = listOf("English", "French"),
            downloadedResumePositionMs = 1_800_000L, // 30m
            isLegacyAmbiguousCopy = true,
            localPath = "/offline/dl-42.mkv",
        )
        val titleText = runBlocking { getString(Res.string.plex_offline_alternate_title) }
        val legacyWarning = runBlocking { getString(Res.string.plex_offline_alternate_legacy_warning) }
        val confirmText = runBlocking { getString(Res.string.plex_offline_alternate_confirm) }
        val cancelText = runBlocking { getString(Res.string.common_cancel) }

        var confirmed = 0
        var dismissed = 0

        runDesktopComposeUiTest(width = 1280, height = 900) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            PlexOfflineAlternateDialog(
                                prompt = prompt,
                                onConfirmPlayDownloaded = { confirmed++ },
                                onDismiss = { dismissed++ },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(titleText).assertIsDisplayed()
            onNodeWithText("4K HDR · Final Cut", substring = true).assertIsDisplayed()
            onNodeWithText("Blade Runner · 1080p · Theatrical").assertIsDisplayed()
            onNodeWithText("English, French", substring = true).assertIsDisplayed()
            onNodeWithText("01:57:00", substring = true).assertIsDisplayed()
            onNodeWithText("30:00", substring = true).assertIsDisplayed()
            onNodeWithText(legacyWarning).assertIsDisplayed()

            onNodeWithText(confirmText).performClick()
            waitForIdle()
            assertEquals(1, confirmed)

            onNodeWithText(cancelText).performClick()
            waitForIdle()
            assertEquals(1, dismissed)
        }
    }

    // -------------------------------------------------------------------------
    // G01: Local Media Library screen + signed-out nav & onboarding policy
    // -------------------------------------------------------------------------

    @Test
    fun g01_localMediaLibraryContent_rendersRootsScanSkippedDisconnectedForgetAndSubtitles() {
        // Verify navigation & signed-out onboarding expose LOCAL_LIBRARY cleanly.
        val localOnlyModules = EnabledAppModules(
            iptvLive = false,
            sportsHub = false,
            dvrRecordings = false,
            iptvVod = false,
            plex = false,
            jellyfin = false,
            localMedia = true,
        )
        assertTrue(localOnlyModules.isLocalMediaOnly)
        val localOnlyState = MainUiState(enabledModules = localOnlyModules, isTvDevice = true)
        assertTrue(NavSection.LOCAL_LIBRARY in DialbirdNavPolicy.tvSectionsFor(localOnlyState))
        assertEquals(NavSection.LOCAL_LIBRARY, DialbirdNavPolicy.rootSectionFor(localOnlyState))
        assertEquals(Res.string.nav_local_library, DialbirdNavPolicy.navLabelRes(NavSection.LOCAL_LIBRARY, localOnlyModules))
        val onboardingSteps = resolveOnboardingSteps(localOnlyModules)
        assertFalse(OnboardingStepKind.PLAYLIST in onboardingSteps)
        assertFalse(OnboardingStepKind.PLEX_SIGN_IN in onboardingSteps)
        assertFalse(OnboardingStepKind.JELLYFIN_SIGN_IN in onboardingSteps)

        val grantedRoot = LocalMediaRootEntity(
            rootId = "root-usb",
            deviceId = "dev-1",
            platformAccessRef = "content://usb/movies",
            displayName = "Movies USB",
            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
            permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
        )
        val disconnectedRoot = LocalMediaRootEntity(
            rootId = "root-nas",
            deviceId = "dev-1",
            platformAccessRef = "content://nas/archive",
            displayName = "Archive Drive",
            scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
            permissionStatus = LocalMediaRootEntity.STATUS_DISCONNECTED,
        )
        val edition = LocalMediaEditionWithDetails(
            root = grantedRoot,
            edition = LocalMediaEditionEntity(
                editionId = "ed-1",
                rootId = grantedRoot.rootId,
                title = "Metropolis",
                cutLabel = "Director's Cut",
                durationMs = 8_880_000L,
                matchConfidence = LocalMediaEditionEntity.CONFIDENCE_MULTIPART,
                availabilityStatus = LocalMediaAssetEntity.AVAILABILITY_AVAILABLE,
            ),
            parts = listOf(
                LocalMediaAssetEntity(
                    assetId = "asset-cd1",
                    rootId = grantedRoot.rootId,
                    relativePath = "Metropolis/cd1.mkv",
                    fileName = "cd1.mkv",
                ),
                LocalMediaAssetEntity(
                    assetId = "asset-cd2",
                    rootId = grantedRoot.rootId,
                    relativePath = "Metropolis/cd2.mkv",
                    fileName = "cd2.mkv",
                ),
            ),
            tracks = listOf(
                LocalMediaTrackEntity(
                    trackId = "sub-fr",
                    editionId = "ed-1",
                    kind = LocalMediaTrackEntity.KIND_SUBTITLE,
                    language = "fr",
                    isForced = true,
                ),
                LocalMediaTrackEntity(
                    trackId = "sub-en",
                    editionId = "ed-1",
                    kind = LocalMediaTrackEntity.KIND_SUBTITLE,
                    language = "en",
                    isSdh = true,
                ),
            ),
            progress = LocalMediaProgressEntity(
                profileId = "default",
                editionId = "ed-1",
                partAssetId = "asset-cd1",
                confirmedPartPositionMs = 1_200_000L,
                durationMs = 8_880_000L,
                completed = false,
            ),
        )
        val scan = LocalMediaScanProgress(
            rootId = grantedRoot.rootId,
            isRunning = true,
            scannedCount = 12,
            videoCount = 4,
            subtitleCount = 2,
            skippedCount = 1,
            skippedEntries = listOf(LocalSkippedEntry("Extras/broken.mkv", "UNREADABLE_PERMISSION")),
        )
        val uiState = LocalMediaUiState(
            roots = listOf(grantedRoot, disconnectedRoot),
            editions = listOf(edition),
            activeScan = scan,
            supportsFolderPicker = true,
            supportsSingleFilePicker = true,
        )

        var canceledScan = 0
        var forgottenRootId: String? = null
        val playCalls = mutableListOf<Pair<String, Boolean>>()

        val cancelScanLabel = runBlocking { getString(Res.string.local_media_scan_cancel) }
        val showSkippedLabel = runBlocking { getString(Res.string.local_media_scan_show_skipped, 1) }
        val disconnectedBanner = runBlocking { getString(Res.string.local_media_disconnected_banner) }
        val forgetLabel = runBlocking { getString(Res.string.local_media_root_forget) }
        val forgetBody = runBlocking { getString(Res.string.local_media_forget_confirm_body, "Archive Drive") }
        val resumeLabel = runBlocking { getString(Res.string.common_resume) }
        val startOverLabel = runBlocking { getString(Res.string.player_start_over) }

        runDesktopComposeUiTest(width = 1280, height = 1600) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            LocalMediaLibraryContent(
                                localMedia = uiState,
                                canPickFolder = true,
                                canPickSingleFile = true,
                                onOpenSingleVideo = {},
                                onAddFolder = {},
                                onCancelScan = { canceledScan++ },
                                onRescanRoot = {},
                                onReconnectRoot = {},
                                onForgetRoot = { forgottenRootId = it.rootId },
                                onPlayEdition = { id, startOver -> playCalls += id to startOver },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Movies USB").assertIsDisplayed()
            onNodeWithText("Archive Drive").assertIsDisplayed()
            onNodeWithText(disconnectedBanner).assertIsDisplayed()

            // Expand skipped entries & cancel scan.
            onNodeWithText(showSkippedLabel).assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithText("Extras/broken.mkv: UNREADABLE_PERMISSION").assertIsDisplayed()
            onNodeWithText(cancelScanLabel).performClick()
            waitForIdle()
            assertEquals(1, canceledScan)

            // Edition details: cut label, multipart badge, external subtitle tags, resume & start over.
            onNodeWithText("Metropolis").assertIsDisplayed()
            onNodeWithText("Director's Cut").assertIsDisplayed()
            onNodeWithText("2 parts").assertIsDisplayed()
            onNodeWithText("fr · FORCED").assertIsDisplayed()
            onNodeWithText("en · SDH").assertIsDisplayed()
            onNodeWithText(resumeLabel).performClick()
            onNodeWithText(startOverLabel).performClick()
            waitForIdle()
            assertEquals(listOf("ed-1" to false, "ed-1" to true), playCalls)

            // Forget dialog explicitly clarifies files on disk are NOT deleted.
            onAllNodesWithText(forgetLabel)[1].performClick()
            waitForIdle()
            onNodeWithText(forgetBody).assertIsDisplayed()
            assertTrue(forgetBody.contains("not", ignoreCase = true))
            onNode(hasAnyAncestor(isDialog()) and hasText(forgetLabel)).performClick()
            waitForIdle()
            assertEquals("root-nas", forgottenRootId)
        }
    }

    // -------------------------------------------------------------------------
    // G02: Unified Continue Watching Copy Chooser dialog
    // -------------------------------------------------------------------------

    @Test
    fun g02_workCopyChooserDialog_rendersMultipleCopiesExplanationsPlayAndReversibleUngroup() {
        val plexCopy = WorkCopyOption(
            copyKey = "plex:srv-1:rk-1",
            workGroupKey = "imdb:tt0133093",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "srv-1",
            itemId = "rk-1",
            editionLabel = "4K HDR",
            title = "The Matrix",
            durationMs = 8_160_000L,
            resumePositionMs = 2_400_000L,
            available = WorkCopyAvailability.AVAILABLE,
            requiresConversion = true,
            conversionSummary = "Audio converted",
            isManualGrouped = true,
        )
        val localCopy = WorkCopyOption(
            copyKey = "local:ed-9",
            workGroupKey = "imdb:tt0133093",
            sourceKind = WorkCopySourceKind.LOCAL_FILE,
            accountScope = "local",
            itemId = "ed-9",
            editionLabel = "1080p Remux",
            title = "The Matrix",
            durationMs = 8_160_000L,
            resumePositionMs = 0L,
            available = WorkCopyAvailability.OFFLINE_ONLY,
        )
        val group = UnifiedWorkCopyGroup(
            workGroupKey = "imdb:tt0133093",
            title = "The Matrix",
            primaryCopy = plexCopy,
            copies = listOf(plexCopy, localCopy),
            highestExcludedReason = "Jellyfin copy unavailable offline",
            hasMultipleCopies = true,
            isManuallyGrouped = true,
        )

        val played = mutableListOf<Pair<String, Boolean>>()
        val ungrouped = mutableListOf<String>()
        val resetKeys = mutableListOf<String>()

        val resumeLabel = runBlocking { getString(Res.string.common_resume) }
        val separateLabel = runBlocking { getString(Res.string.work_copies_separate_btn) }
        val resetLabel = runBlocking { getString(Res.string.work_copies_reset_grouping_btn) }
        val localFileTag = runBlocking { getString(Res.string.work_copies_source_local_file) }

        runDesktopComposeUiTest(width = 1280, height = 1000) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            WorkCopyChooserDialog(
                                group = group,
                                onPlayCopy = { copy, startOver -> played += copy.copyKey to startOver },
                                onUngroupCopy = { ungrouped += it },
                                onResetGrouping = { resetKeys += it },
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("The Matrix").assertIsDisplayed()
            onNodeWithText("Jellyfin copy unavailable offline", substring = true).assertIsDisplayed()
            onNodeWithText("4K HDR").assertIsDisplayed()
            onNodeWithText("Audio converted").assertIsDisplayed()
            onNodeWithText(localFileTag).assertIsDisplayed()
            onNodeWithText("1080p Remux").assertIsDisplayed()

            onNodeWithText(resumeLabel).performClick()
            onAllNodesWithText(separateLabel)[0].performClick()
            onAllNodesWithText(resetLabel)[0].performClick()
            waitForIdle()

            assertEquals(listOf("plex:srv-1:rk-1" to false), played)
            assertEquals(listOf("plex:srv-1:rk-1"), ungrouped)
            assertEquals(listOf("plex:srv-1:rk-1"), resetKeys)
        }
    }

    // -------------------------------------------------------------------------
    // G03: Route & recovery diagnostics overlay for non-Plex playback + redacted copy
    // -------------------------------------------------------------------------

    @Test
    fun g03_statsForNerdsOverlay_rendersViewerExplanationRouteTimelineAndCopyForNonPlexPlayback() {
        val diagnostics = PlaybackDiagnosticsUiState(
            routeSummary = PlaybackRouteSummary(
                sessionId = "sess-jf-1",
                selectionRevision = 3L,
                providerKind = "Jellyfin",
                routeTier = PlaybackRouteTier.LAN_HTTP,
                requestedMethod = "DIRECT_STREAM",
                confirmedMethod = "DIRECT_STREAM",
                requestedVideoCodec = "hevc",
                confirmedVideoCodec = "hevc",
                confirmedAudioCodec = "aac",
                activeTrackSummary = "Audio: English (AAC) · Subs: French (SRT)",
                confirmedPositionMs = 600_000L,
                pendingSeekPositionMs = 720_000L,
                tunerWaitActive = true,
            ),
            viewerExplanation = "Extended edition from Jellyfin. Video unchanged. Audio converted for this device.",
            recoveryEvents = listOf(
                PlaybackRecoveryEvent(
                    sessionId = "sess-jf-1",
                    selectionRevision = 3L,
                    action = PlaybackRecoveryAction.TUNER_RELEASE_WAIT,
                    detailCode = "prev_slot_closing",
                    timestampMs = 1_000L,
                ),
                PlaybackRecoveryEvent(
                    sessionId = "sess-jf-1",
                    selectionRevision = 3L,
                    action = PlaybackRecoveryAction.STALL_RECONNECT,
                    detailCode = "eof_retry",
                    timestampMs = 2_000L,
                    repeatCount = 2,
                ),
            ),
        )
        val nonPlexPlayback = ActivePlaybackState(
            isSinglePlayerOpen = true,
            isPlexPlayback = false,
            isJellyfinPlayback = true,
            activeEngineBackend = "Media3",
        )
        val copyLabel = runBlocking { getString(Res.string.player_stats_copy_redacted) }
        val waitingTunerLabel = runBlocking { getString(Res.string.player_waiting_previous_tuner) }
        var copiedClicks = 0

        runDesktopComposeUiTest(width = 1280, height = 1000) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        StatsForNerdsOverlay(
                            diag = null,
                            sp = nonPlexPlayback,
                            pgsHdrBrightnessPercent = 100,
                            useLibassForAss = false,
                            memorySample = null,
                            playbackDiagnostics = diagnostics,
                            onCopyRedactedDetails = { copiedClicks++ },
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(diagnostics.viewerExplanation).assertIsDisplayed()
            onNodeWithText("Source: Jellyfin", substring = true).assertIsDisplayed()
            onNodeWithText("hevc", substring = true).assertIsDisplayed()
            onNodeWithText(waitingTunerLabel).assertIsDisplayed()
            onNodeWithText("TUNER_RELEASE_WAIT", substring = true).assertIsDisplayed()
            onNodeWithText("STALL_RECONNECT", substring = true).assertIsDisplayed()
            onNodeWithText(copyLabel).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, copiedClicks)
        }
    }

    // -------------------------------------------------------------------------
    // D02 / D07: Auto-DVR rule explanations rendered per rule
    // -------------------------------------------------------------------------

    @Test
    fun d02d07_autoDvrRulesCard_rendersRetimeConflictDismissedParentalAndGuideHeldBadges() {
        val rule = AutoDvrRuleEntity(
            id = "rule-1",
            label = "Champions League",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Champions League",
            enabled = true,
        )
        val explanations = listOf(
            AutoDvrRuleExplanation("rule-1", "ch-1", "Quarterfinal", 100L, 200L, "RETIME", "SHIFTED", "Moved +15m"),
            AutoDvrRuleExplanation("rule-1", "ch-2", "Semifinal", 100L, 200L, "CONFLICT", "CAPACITY_CONFLICT", "2 tuners full"),
            AutoDvrRuleExplanation("rule-1", "ch-3", "Highlight Show", 100L, 200L, "SKIP", "DISMISSED_BY_USER"),
            AutoDvrRuleExplanation("rule-1", "ch-4", "Late Replay", 100L, 200L, "SKIP", "PARENTAL_BLOCKED"),
            AutoDvrRuleExplanation("rule-1", "ch-5", "Pre-Game", 100L, 200L, "SKIP", "T01_GUIDE_HELD"),
        )
        val retimed = runBlocking { getString(Res.string.recordings_auto_dvr_exp_retimed) }
        val conflict = runBlocking { getString(Res.string.recordings_auto_dvr_exp_conflict) }
        val dismissed = runBlocking { getString(Res.string.recordings_auto_dvr_exp_dismissed) }
        val parental = runBlocking { getString(Res.string.recordings_auto_dvr_exp_parental_blocked) }
        val guideHeld = runBlocking { getString(Res.string.recordings_auto_dvr_exp_guide_held) }

        runDesktopComposeUiTest(width = 1280, height = 1000) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    AutoDvrRulesCard(
                        rules = listOf(rule),
                        channelsById = emptyMap(),
                        hasFavoriteTeams = false,
                        use24HourTime = true,
                        locale = Locale.ENGLISH,
                        onAutoRecordMyTeams = {},
                        onAddRule = {},
                        onToggleRule = { _, _ -> },
                        onDeleteRule = {},
                        ruleExplanations = explanations,
                    )
                }
            }
            waitForIdle()
            onNodeWithText(retimed).assertIsDisplayed()
            onNodeWithText(conflict).assertIsDisplayed()
            onNodeWithText(dismissed).assertIsDisplayed()
            onNodeWithText(parental).assertIsDisplayed()
            onNodeWithText(guideHeld).assertIsDisplayed()
        }
    }

    // -------------------------------------------------------------------------
    // S01 / S03 / S04 / P03: Personalization repair + Outbox conflict/blocked actions
    // -------------------------------------------------------------------------

    @Test
    fun s01s03s04_userSyncSettingsCard_rendersDamageRepairAndOutboxConflictResolution() {
        val conflictEntry = PlexOfflineProgressOutboxEntity(
            plexUserUuid = "u-1",
            serverMachineId = "srv-1",
            ratingKey = "movie-101",
            positionMs = 1_500_000L,
            durationMs = 7_200_000L,
            markedWatched = false,
            updatedAtEpochMs = 1_750_000_000_000L,
            syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
            conflictRemoteWatched = true,
        )
        val blockedEntry = PlexOfflineProgressOutboxEntity(
            plexUserUuid = "u-1",
            serverMachineId = "srv-1",
            ratingKey = "ep-202",
            positionMs = 900_000L,
            durationMs = 2_700_000L,
            updatedAtEpochMs = 1_750_000_000_000L,
            syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
            failedOperation = PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS,
            lastHttpStatus = 401,
            lastError = "Token expired",
        )
        val repairCalls = mutableListOf<Triple<Boolean, Boolean, Boolean>>()
        val useLocalKeys = mutableListOf<String>()
        val useServerKeys = mutableListOf<String>()
        val retryKeys = mutableListOf<String>()

        val keepRecoverableBtn = runBlocking { getString(Res.string.settings_personalization_keep_recoverable_btn) }
        val useLocalBtn = runBlocking { getString(Res.string.settings_outbox_use_local_btn) }
        val useServerBtn = runBlocking { getString(Res.string.settings_outbox_use_server_btn) }
        val retryBtn = runBlocking { getString(Res.string.common_retry) }

        runDesktopComposeUiTest(width = 1280, height = 1600) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            UserSyncSettingsCard(
                                syncConfig = UserSyncConfig(),
                                syncStatus = UserSyncStatus(),
                                smbDvr = SmbDvrUiState(),
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true,
                                activeLocale = Locale.ENGLISH,
                                onConfigureSmbDvr = {},
                                onSaveSyncConfig = { _, _, _ -> true },
                                onTestConnection = {},
                                onSyncNow = {},
                                syncPinOwner = null,
                                hasParentOrAdminPin = false,
                                onConfirmProfileSync = { _, _ -> UserSyncResult.NotConfigured },
                                onDismissProfileSync = {},
                                onClearSync = {},
                                personalizationHealth = PersonalizationHealthState(
                                    watchlistDamaged = true,
                                    watchlistRecoverableCount = 5,
                                    followedDamaged = true,
                                    followedRecoverableCount = 2,
                                ),
                                outboxSyncStatus = OutboxSyncStatus(
                                    pendingCount = 1,
                                    conflictCount = 1,
                                    blockedCount = 1,
                                    conflicts = listOf(conflictEntry),
                                    blocked = listOf(blockedEntry),
                                ),
                                onRepairPersonalization = { w, f, keep -> repairCalls += Triple(w, f, keep) },
                                onResolveOutboxUseLocal = { useLocalKeys += it.ratingKey },
                                onResolveOutboxUseServer = { useServerKeys += it.ratingKey },
                                onRetryBlockedOutbox = { retryKeys += it.ratingKey },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(keepRecoverableBtn).assertIsDisplayed().performClick()
            onNodeWithText("movie-101").assertIsDisplayed()
            onNodeWithText(useLocalBtn).performClick()
            onNodeWithText(useServerBtn).performClick()
            onNodeWithText("ep-202").assertIsDisplayed()
            onNodeWithText("Token expired").assertIsDisplayed()
            onNodeWithText(retryBtn).performClick()
            waitForIdle()

            assertEquals(listOf(Triple(true, true, true)), repairCalls)
            assertEquals(listOf("movie-101"), useLocalKeys)
            assertEquals(listOf("movie-101"), useServerKeys)
            assertEquals(listOf("ep-202"), retryKeys)
        }
    }
}
