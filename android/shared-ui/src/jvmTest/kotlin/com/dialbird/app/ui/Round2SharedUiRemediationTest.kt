package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.vm.offlineSubtitleWarning
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PersonalizationHealthState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.GuideDepthMetrics
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.LogoDiagnosticsSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.TuneTimingBreakdown
import com.dialbird.app.ui.guide.GuideHealthBanner
import com.dialbird.app.ui.guide.resolveGuideDepthDisplay
import com.dialbird.app.ui.guide.resolveLogoDiagnosticsDisplay
import com.dialbird.app.ui.player.CoalescedSeekController
import com.dialbird.app.ui.player.ConversionEvidenceDisplayKind
import com.dialbird.app.ui.player.PlayerBottomOsdBar
import com.dialbird.app.ui.player.PlayerProgressState
import com.dialbird.app.ui.player.PlayerTimelineSection
import com.dialbird.app.ui.player.StatsForNerdsOverlay
import com.dialbird.app.ui.player.TuneTimingStageKey
import com.dialbird.app.ui.player.resolveConversionEvidenceSummary
import com.dialbird.app.ui.player.resolveLiveTimelineWindowMs
import com.dialbird.app.ui.player.resolveTuneTimingStages
import com.dialbird.app.ui.recording.INFERRED_END_SUGGESTED_POST_PADDING_MIN
import com.dialbird.app.ui.recording.PendingDispatcharrBookingCard
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.recording.resolvePendingDispatcharrBookingUiPolicy
import com.dialbird.app.ui.recording.resolveSuggestedPostPaddingMin
import com.dialbird.app.ui.settings.OutboxProviderBadge
import com.dialbird.app.ui.settings.ProviderDiagnosticsPanel
import com.dialbird.app.ui.settings.UserSyncSettingsCard
import com.dialbird.app.ui.settings.canKeepRecoverablePersonalization
import com.dialbird.app.ui.settings.resolveOutboxProviderBadge
import com.dialbird.app.ui.settings.resolvePersonalizationRepairUiPolicy
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalChannelLogoLoadFailureReporter
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.shouldReportChannelLogoLoadFailure
import com.dialbird.app.ui.vod.VodDownloadsBody
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.OfflineSubtitleSidecar
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.WorkCopyAvailability
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class Round2SharedUiRemediationTest {

    // -------------------------------------------------------------------------
    // T04: Bounded live timeline window, confirmed clock anchoring & remote steps
    // -------------------------------------------------------------------------

    @Test
    fun t04_resolveLiveTimelineWindowMs_intersectsConfiguredBackBufferWithNativeRangeAndConfirmedClock() {
        // 90-100s native range with 120s preference must expose only the 10s actually seekable.
        val narrow = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 120,
            liveSeekableRangeMs = SeekableRangeMs(startMs = 90_000L, endMs = 100_000L),
            confirmedPositionMs = 95_000L,
            fallbackLiveBehindMs = 45_000L,
        )
        assertTrue(narrow.usesNativeRange)
        assertEquals(90_000L, narrow.minPosMs)
        assertEquals(100_000L, narrow.maxPosMs)
        assertEquals(10_000L, narrow.windowMs)
        assertEquals(5_000L, narrow.behindLiveMs)

        // 30s preference with 5m native range must clamp window to the 30s configured back-buffer.
        val configuredCapped = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 30,
            liveSeekableRangeMs = SeekableRangeMs(startMs = 0L, endMs = 300_000L),
            confirmedPositionMs = 285_000L,
            fallbackLiveBehindMs = 0L,
        )
        assertTrue(configuredCapped.usesNativeRange)
        assertEquals(270_000L, configuredCapped.minPosMs)
        assertEquals(300_000L, configuredCapped.maxPosMs)
        assertEquals(30_000L, configuredCapped.windowMs)
        assertEquals(15_000L, configuredCapped.behindLiveMs)

        // Discontinuity: confirmed position older than new seekable range clamps cleanly inside bounds.
        val discontinuity = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 120,
            liveSeekableRangeMs = SeekableRangeMs(startMs = 200_000L, endMs = 210_000L),
            confirmedPositionMs = 50_000L,
            fallbackLiveBehindMs = 0L,
        )
        assertEquals(10_000L, discontinuity.windowMs)
        assertEquals(10_000L, discontinuity.behindLiveMs)

        // Safe fallback when backend seekable range is null or invalid.
        val fallbackNull = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 60,
            liveSeekableRangeMs = null,
            confirmedPositionMs = null,
            fallbackLiveBehindMs = 15_000L,
        )
        assertFalse(fallbackNull.usesNativeRange)
        assertEquals(60_000L, fallbackNull.windowMs)
        assertEquals(15_000L, fallbackNull.behindLiveMs)

        val zeroWidthRange = SeekableRangeMs(startMs = 100_000L, endMs = 100_000L)
        assertFalse(zeroWidthRange.isValid)
        val fallbackEmpty = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 60,
            liveSeekableRangeMs = zeroWidthRange,
            confirmedPositionMs = 100_000L,
            fallbackLiveBehindMs = 0L,
        )
        assertFalse(fallbackEmpty.usesNativeRange)
        assertEquals(60_000L, fallbackEmpty.windowMs)
    }

    @Test
    fun t04_coalescedSeekController_boundsRepeatedLiveStepsToActiveWindow() {
        val controller = CoalescedSeekController()
        // At live edge (behindLiveMs = 0) with only a 10s seekable window: minDelta = -10s, maxDelta = 0s.
        val first = controller.step(
            currentPosMs = 100_000L,
            durationMs = 0L,
            deltaMs = -15_000L,
            isLiveTimeshift = true,
            isRelativeOnly = true,
            liveWindowMinDeltaMs = -10_000L,
            liveWindowMaxDeltaMs = 0L,
        )
        assertEquals(-10_000L, first)
        assertNull(controller.pendingTargetMs)

        // Repeated rewind step stays clamped at -10s instead of drifting to -30s.
        val second = controller.step(
            currentPosMs = 100_000L,
            durationMs = 0L,
            deltaMs = -15_000L,
            isLiveTimeshift = true,
            isRelativeOnly = true,
            liveWindowMinDeltaMs = -10_000L,
            liveWindowMaxDeltaMs = 0L,
        )
        assertEquals(-10_000L, second)
        assertNull(controller.pendingTargetMs)

        // Single forward step moves back immediately to the live edge.
        val forward = controller.step(
            currentPosMs = 100_000L,
            durationMs = 0L,
            deltaMs = 15_000L,
            isLiveTimeshift = true,
            isRelativeOnly = true,
            liveWindowMinDeltaMs = -10_000L,
            liveWindowMaxDeltaMs = 0L,
        )
        assertEquals(0L, forward)
        assertNull(controller.pendingTargetMs)
    }

    @Test
    fun t04_playerTimelineSection_rendersBounded10sWindowInsteadOf120sPreference() {
        val sliderA11y = runBlocking { getString(Res.string.a11y_playback_timeline_slider) }
        val expected10sLabel = LocaleFormatters.formatBehindLive(10_000L, isRtl = false)
        val unexpected120sLabel = LocaleFormatters.formatBehindLive(120_000L, isRtl = false)
        val expected5sBehindLabel = LocaleFormatters.formatBehindLive(5_000L, isRtl = false)
        val progress = PlayerProgressState().apply { liveBehindMs = 45_000L }
        val seeks = mutableListOf<Long>()

        runDesktopComposeUiTest(width = 640, height = 240) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(480.dp, 180.dp)) {
                        PlayerTimelineSection(
                            activeChannelId = "ch-live-t04",
                            isTvDevice = true,
                            isLiveStream = true,
                            isSeekable = true,
                            liveTimeshiftSec = 120,
                            progressState = progress,
                            isRtl = false,
                            tvTimelineFocusRequester = FocusRequester(),
                            playPauseFocusRequester = FocusRequester(),
                            seekMinus15Label = "-15s",
                            seekPlus15Label = "+15s",
                            onSeekTo = { error("Live scrub must seek relatively") },
                            onSeekRelative = { delta, _ -> seeks += delta },
                            onInteraction = {},
                            liveSeekableRangeMs = SeekableRangeMs(startMs = 90_000L, endMs = 100_000L),
                            confirmedPositionMs = 95_000L,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(expected10sLabel).assertIsDisplayed()
            onNodeWithText(expected5sBehindLabel).assertIsDisplayed()
            assertTrue(onAllNodesWithText(unexpected120sLabel).fetchSemanticsNodes().isEmpty())

            val timeline = onNodeWithContentDescription(sliderA11y)
            val fraction = timeline.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
            assertEquals(0.5f, fraction, 0.001f)

            // Seeking to the start of the scrub bar must request -5s (to 90s), not -115s.
            timeline.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0f)) }
            waitForIdle()
            assertEquals(listOf(-5_000L), seeks)
        }
    }

    // -------------------------------------------------------------------------
    // S01: Disable "Keep recoverable items" when no readable base snapshot exists
    // -------------------------------------------------------------------------

    @Test
    fun s01_userSyncSettingsCard_disablesKeepRecoverableWhenNoReadableBaseExists() {
        val unreadableBase = PersonalizationHealthState(
            watchlistDamaged = true,
            watchlistRecoverableCount = 0,
            followedDamaged = false,
            followedRecoverableCount = 0,
            canKeepRecoverableWatchlist = false,
            canKeepRecoverableFollowed = false,
        )
        assertFalse(canKeepRecoverablePersonalization(unreadableBase))

        val recoverableBase = PersonalizationHealthState(
            watchlistDamaged = true,
            watchlistRecoverableCount = 3,
            canKeepRecoverableWatchlist = true,
        )
        assertTrue(canKeepRecoverablePersonalization(recoverableBase))

        val keepBtn = runBlocking { getString(Res.string.settings_personalization_keep_recoverable_btn) }
        val resetBtn = runBlocking { getString(Res.string.settings_personalization_reset_list_btn) }
        val noBaseHint = runBlocking { getString(Res.string.settings_personalization_no_recoverable_base_hint) }
        val repairCalls = mutableListOf<Triple<Boolean, Boolean, Boolean>>()

        runDesktopComposeUiTest(width = 1280, height = 1400) {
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
                                personalizationHealth = unreadableBase,
                                onRepairPersonalization = { w, f, keep -> repairCalls += Triple(w, f, keep) },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(noBaseHint).assertIsDisplayed()
            onNodeWithText(keepBtn).assertIsDisplayed().assertIsNotEnabled()
            onNodeWithText(resetBtn).assertIsDisplayed().assertIsEnabled()
            assertTrue(repairCalls.isEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // S04: Scoped Plex + Jellyfin outbox conflicts/blocked UI with provider badges
    // -------------------------------------------------------------------------

    @Test
    fun s04_userSyncSettingsCard_labelsPlexAndJellyfinOutboxEntriesWithProviderBadgesAndRoutesActions() {
        val plexConflict = PlexOfflineProgressOutboxEntity(
            plexUserUuid = "u-plex",
            serverMachineId = "plex-srv-1",
            ratingKey = "plex-movie-1",
            positionMs = 600_000L,
            durationMs = 3_600_000L,
            updatedAtEpochMs = 1_750_000_000_000L,
            syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
            conflictRemotePositionMs = 1_200_000L,
        )
        val jellyfinConflict = PlexOfflineProgressOutboxEntity(
            plexUserUuid = "u-jf",
            serverMachineId = "jellyfin:jf-srv-9",
            ratingKey = "jf-episode-7",
            positionMs = 300_000L,
            durationMs = 2_400_000L,
            updatedAtEpochMs = 1_750_000_000_000L,
            syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT,
            conflictRemoteWatched = true,
        )
        val jellyfinBlocked = PlexOfflineProgressOutboxEntity(
            plexUserUuid = "u-jf",
            serverMachineId = "jellyfin:jf-srv-9",
            ratingKey = "jf-movie-99",
            positionMs = 900_000L,
            durationMs = 5_400_000L,
            updatedAtEpochMs = 1_750_000_000_000L,
            syncState = PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED,
            failedOperation = PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS,
            lastHttpStatus = 403,
            lastError = "Jellyfin session expired",
        )
        assertEquals(OutboxProviderBadge.PLEX, resolveOutboxProviderBadge(plexConflict))
        assertEquals(OutboxProviderBadge.JELLYFIN, resolveOutboxProviderBadge(jellyfinConflict))
        assertEquals(OutboxProviderBadge.JELLYFIN, resolveOutboxProviderBadge(jellyfinBlocked))

        val plexLabel = runBlocking { getString(Res.string.plex_label) }
        val jellyfinLabel = runBlocking { getString(Res.string.jellyfin_label) }
        val useLocalBtn = runBlocking { getString(Res.string.settings_outbox_use_local_btn) }
        val useServerBtn = runBlocking { getString(Res.string.settings_outbox_use_server_btn) }
        val retryBtn = runBlocking { getString(Res.string.common_retry) }

        val localResolved = mutableListOf<String>()
        val serverResolved = mutableListOf<String>()
        val retried = mutableListOf<String>()

        runDesktopComposeUiTest(width = 1280, height = 1800) {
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
                                outboxSyncStatus = OutboxSyncStatus(
                                    pendingCount = 0,
                                    conflictCount = 2,
                                    blockedCount = 1,
                                    conflicts = listOf(plexConflict, jellyfinConflict),
                                    blocked = listOf(jellyfinBlocked),
                                ),
                                onResolveOutboxUseLocal = { localResolved += "${it.serverMachineId}/${it.ratingKey}" },
                                onResolveOutboxUseServer = { serverResolved += "${it.serverMachineId}/${it.ratingKey}" },
                                onRetryBlockedOutbox = { retried += "${it.serverMachineId}/${it.ratingKey}" },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(plexLabel).assertIsDisplayed()
            assertEquals(2, onAllNodesWithText(jellyfinLabel).fetchSemanticsNodes().size)
            onNodeWithText("plex-movie-1").assertIsDisplayed()
            onNodeWithText("jf-episode-7").assertIsDisplayed()
            onNodeWithText("jf-movie-99").assertIsDisplayed()

            onAllNodesWithText(useLocalBtn)[0].performClick()
            onAllNodesWithText(useServerBtn)[1].performClick()
            onNodeWithText(retryBtn).performClick()
            waitForIdle()

            assertEquals(listOf("plex-srv-1/plex-movie-1"), localResolved)
            assertEquals(listOf("jellyfin:jf-srv-9/jf-episode-7"), serverResolved)
            assertEquals(listOf("jellyfin:jf-srv-9/jf-movie-99"), retried)
        }
    }

    // -------------------------------------------------------------------------
    // D01: STATUS_QUARANTINED pending booking hides Retry/Recheck & offers Dismiss
    // -------------------------------------------------------------------------

    @Test
    fun d01_pendingDispatcharrBookingCard_quarantinedHidesRetryAndRecheckAndAllowsDismiss() {
        val quarantinedBooking = DispatcharrPendingBookingEntity(
            requestId = "req-quar-1",
            sourceId = "src-dsp-1",
            channelId = 42,
            programTitle = "Late Championship Final",
            rawStartEpochSec = 1_750_000_000L,
            rawEndEpochSec = 1_750_003_600L,
            paddedStartEpochSec = 1_749_999_880L,
            paddedEndEpochSec = 1_750_003_900L,
            submittedAtEpochMs = 1_749_990_000_000L,
            status = DispatcharrPendingBookingEntity.STATUS_QUARANTINED,
            lastError = "Source edited to a different server",
            destinationBindingKey = "binding-server-a",
        )
        val quarantinedPolicy = resolvePendingDispatcharrBookingUiPolicy(quarantinedBooking)
        assertTrue(quarantinedPolicy.isQuarantined)
        assertFalse(quarantinedPolicy.allowRetry)
        assertFalse(quarantinedPolicy.allowRecheck)
        assertEquals(Res.string.recordings_dispatcharr_status_quarantined, quarantinedPolicy.statusLabelRes)

        val checkingPolicy = resolvePendingDispatcharrBookingUiPolicy(
            quarantinedBooking.copy(status = DispatcharrPendingBookingEntity.STATUS_CHECKING),
        )
        assertFalse(checkingPolicy.isQuarantined)
        assertTrue(checkingPolicy.allowRetry)
        assertTrue(checkingPolicy.allowRecheck)

        val quarantinedBadge = runBlocking { getString(Res.string.recordings_dispatcharr_status_quarantined) }
        val quarantinedBody = runBlocking { getString(Res.string.recordings_dispatcharr_quarantined_body) }
        val retryBtn = runBlocking { getString(Res.string.common_retry) }
        val recheckBtn = runBlocking { getString(Res.string.recordings_dispatcharr_recheck_btn) }
        val dismissBtn = runBlocking { getString(Res.string.common_dismiss) }

        val dismissedIds = mutableListOf<String>()
        val retriedIds = mutableListOf<String>()

        runDesktopComposeUiTest(width = 960, height = 600) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    PendingDispatcharrBookingCard(
                        booking = quarantinedBooking,
                        zone = TimeZone.getTimeZone("UTC"),
                        use24HourTime = true,
                        activeLocale = Locale.ENGLISH,
                        mutationRestricted = false,
                        onRecheck = { error("Recheck must not be exposed on quarantined booking") },
                        onRetry = { retriedIds += it },
                        onDismiss = { dismissedIds += it },
                    )
                }
            }
            waitForIdle()
            onNodeWithText("Late Championship Final").assertIsDisplayed()
            onNodeWithText(quarantinedBadge).assertIsDisplayed()
            onNodeWithText(quarantinedBody).assertIsDisplayed()
            onNodeWithText("Source edited to a different server").assertIsDisplayed()
            assertTrue(onAllNodesWithText(retryBtn).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText(recheckBtn).fetchSemanticsNodes().isEmpty())

            onNodeWithText(dismissBtn).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf("req-quar-1"), dismissedIds)
            assertTrue(retriedIds.isEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // G02: Manual Link two unrelated copies in Copy Chooser
    // -------------------------------------------------------------------------

    @Test
    fun g02_workCopyChooserDialog_supportsManualLinkingAnotherCopy() {
        val plexCopy = WorkCopyOption(
            copyKey = "plex:srv-1:rk-1",
            workGroupKey = "isolated:plex:srv-1:rk-1",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "srv-1",
            itemId = "rk-1",
            editionLabel = "4K HDR",
            title = "Arrival",
            durationMs = 6_960_000L,
            available = WorkCopyAvailability.AVAILABLE,
        )
        val jellyfinCopy = WorkCopyOption(
            copyKey = "jellyfin:srv-2:jf-9",
            workGroupKey = "jellyfin:srv-2:jf-9",
            sourceKind = WorkCopySourceKind.JELLYFIN,
            accountScope = "srv-2",
            itemId = "jf-9",
            editionLabel = "1080p",
            title = "Arrival (Extended)",
            durationMs = 6_960_000L,
            available = WorkCopyAvailability.AVAILABLE,
        )
        val plexGroup = UnifiedWorkCopyGroup(
            workGroupKey = "isolated:plex:srv-1:rk-1",
            title = "Arrival",
            primaryCopy = plexCopy,
            copies = listOf(plexCopy),
            hasMultipleCopies = false,
        )
        val jellyfinGroup = UnifiedWorkCopyGroup(
            workGroupKey = "jellyfin:srv-2:jf-9",
            title = "Arrival (Extended)",
            primaryCopy = jellyfinCopy,
            copies = listOf(jellyfinCopy),
            hasMultipleCopies = false,
        )

        val candidates = resolveLinkableCopyCandidates(plexGroup, listOf(plexGroup, jellyfinGroup))
        assertEquals(listOf(jellyfinCopy), candidates)
        assertEquals("manual:plex:srv-1:rk-1", resolveManualLinkTargetGroupId(plexGroup))
        val (expectedKeys, expectedGroupId) = buildManualLinkCopyKeys(plexGroup, jellyfinCopy)
        assertEquals(listOf("plex:srv-1:rk-1", "jellyfin:srv-2:jf-9"), expectedKeys)
        assertEquals("manual:plex:srv-1:rk-1", expectedGroupId)

        val linkAnotherBtn = runBlocking { getString(Res.string.work_copies_link_another_btn) }
        val linkPickerTitle = runBlocking { getString(Res.string.work_copies_link_picker_title) }
        val linkConfirmBtn = runBlocking { getString(Res.string.work_copies_link_confirm_btn) }
        val linkedCalls = mutableListOf<Pair<List<String>, String>>()

        runDesktopComposeUiTest(width = 1280, height = 1100) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            WorkCopyChooserDialog(
                                group = plexGroup,
                                allWorkCopyGroups = listOf(plexGroup, jellyfinGroup),
                                onPlayCopy = { _, _ -> },
                                onLinkCopies = { keys, targetId -> linkedCalls += keys to targetId },
                                onUngroupCopy = {},
                                onResetGrouping = {},
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(linkAnotherBtn).assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithText(linkPickerTitle).assertIsDisplayed()
            onNodeWithText("Arrival (Extended)").assertIsDisplayed()
            onNodeWithText(linkConfirmBtn).assertIsDisplayed().performClick()
            waitForIdle()

            assertEquals(listOf(expectedKeys to expectedGroupId), linkedCalls)
        }
    }

    // -------------------------------------------------------------------------
    // G03 + TuneTiming: ConversionEvidence.UNKNOWN never claims conversion + tune stages
    // -------------------------------------------------------------------------

    @Test
    fun g03_statsForNerdsOverlay_neverClaimsVideoConvertedWhenEvidenceUnknownAndDisplaysTuneTiming() {
        val opaqueRoute = PlaybackRouteSummary(
            sessionId = "sess-opaque",
            selectionRevision = 2L,
            providerKind = "Jellyfin",
            routeTier = PlaybackRouteTier.LAN_HTTP,
            requestedMethod = "TRANSCODE",
            confirmedMethod = "TRANSCODE",
            serverDeclaredMethod = "Opaque HLS",
            conversionEvidence = ConversionEvidence.UNKNOWN,
            tuneTiming = TuneTimingBreakdown(
                requestStartMs = 1_000L,
                responseHeadersMs = 1_120L,
                firstPacketMs = 4_440L,
                firstKeyframeMs = 4_560L,
                firstDecodedFrameMs = 4_820L,
                firstRenderedFrameMs = 4_855L,
            ),
        )
        val summary = resolveConversionEvidenceSummary(opaqueRoute)
        assertNotNull(summary)
        assertEquals(ConversionEvidenceDisplayKind.UNKNOWN_REQUESTED, summary!!.kind)

        val stages = resolveTuneTimingStages(opaqueRoute.tuneTiming)
        assertEquals(
            listOf(
                TuneTimingStageKey.HEADERS to 120L,
                TuneTimingStageKey.FIRST_PACKET to 3_440L,
                TuneTimingStageKey.KEYFRAME to 3_560L,
                TuneTimingStageKey.DECODED to 3_820L,
                TuneTimingStageKey.RENDERED to 3_855L,
            ),
            stages.map { it.stageKey to it.latencyMs },
        )
        assertTrue(resolveTuneTimingStages(null).isEmpty())
        assertTrue(resolveTuneTimingStages(TuneTimingBreakdown(requestStartMs = 0L, responseHeadersMs = 500L)).isEmpty())

        val unverifiedRequested = runBlocking { getString(Res.string.player_stats_evidence_unverified_requested) }
        val serverDeclaredLine = runBlocking { getString(Res.string.player_stats_server_declared_line, "Opaque HLS") }

        runDesktopComposeUiTest(width = 1280, height = 1000) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        StatsForNerdsOverlay(
                            diag = null,
                            sp = ActivePlaybackState(isSinglePlayerOpen = true, activeEngineBackend = "libmpv"),
                            pgsHdrBrightnessPercent = 100,
                            useLibassForAss = true,
                            memorySample = null,
                            playbackDiagnostics = PlaybackDiagnosticsUiState(
                                routeSummary = opaqueRoute,
                                viewerExplanation = "Jellyfin via local network. Conversion requested.",
                            ),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(unverifiedRequested, substring = true).assertIsDisplayed()
            onNodeWithText(serverDeclaredLine).assertIsDisplayed()
            onNodeWithText("Headers 120ms", substring = true).assertIsDisplayed()
            onNodeWithText("First packet 3440ms", substring = true).assertIsDisplayed()
            onNodeWithText("Rendered 3855ms", substring = true).assertIsDisplayed()
            assertTrue(onAllNodesWithText("Video converted", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText("Server-declared video conversion", substring = true).fetchSemanticsNodes().isEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // Live Dispatcharr: Ch 181 inferred-end warning + suggested padding, GuideDepth & Logo diagnostics
    // -------------------------------------------------------------------------

    @Test
    fun liveDispatcharr_ch181_recordDialog_warnsOnInferredEndAndSuggestsPostPadding() {
        assertEquals(
            INFERRED_END_SUGGESTED_POST_PADDING_MIN,
            resolveSuggestedPostPaddingMin(defaultPostPaddingMin = 5, fromGuide = true, isEndTimeInferred = true),
        )
        assertEquals(
            90,
            resolveSuggestedPostPaddingMin(defaultPostPaddingMin = 90, fromGuide = true, isEndTimeInferred = true),
        )
        assertEquals(
            5,
            resolveSuggestedPostPaddingMin(defaultPostPaddingMin = 5, fromGuide = true, isEndTimeInferred = false),
        )

        val ch181 = ChannelEntity(
            channelId = "ch-181",
            sourceId = "src-dsp",
            streamRef = "http://example.invalid/live/181.ts",
            title = "Channel 181 HD",
            tvgId = "ch181",
            tvgIdLower = "ch181",
        )
        val nowSec = (System.currentTimeMillis() / 1000L) + 3_600L
        val warningText = runBlocking { getString(Res.string.recordings_inferred_end_warning) }
        val applyPadBtn = runBlocking {
            getString(Res.string.recordings_inferred_end_apply_padding_btn, INFERRED_END_SUGGESTED_POST_PADDING_MIN)
        }

        withTestDialbirdStore(sourceId = "src-dsp", channels = listOf(ch181)) { store, _ ->
            runDesktopComposeUiTest(width = 1280, height = 1200) {
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            ProvidePlatformBackHost {
                                RecordDialog(
                                    channel = ch181,
                                    programTitle = "Late Feature",
                                    startSec = nowSec,
                                    endSec = nowSec + 3_600L,
                                    zone = TimeZone.getTimeZone("UTC"),
                                    viewModel = store,
                                    isEndTimeInferred = true,
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
            waitForIdle()
            onNodeWithText(warningText).assertIsDisplayed()
            assertFalse(warningText.contains("(1h)"))
            // Auto-initialized to +60m from default 5m, so the recommendation button starts disabled as already applied.
            onNodeWithText(applyPadBtn).assertIsDisplayed().assertIsNotEnabled()
            val postPaddingLabel = runBlocking { getString(Res.string.recordings_post_padding_label) }
            val plus5Label = runBlocking { getString(Res.string.common_minutes_plus_label, 5) }
            val plus60Label = runBlocking { getString(Res.string.common_minutes_plus_label, INFERRED_END_SUGGESTED_POST_PADDING_MIN) }
            val plus5Desc = "$postPaddingLabel: $plus5Label"
            val plus60Desc = "$postPaddingLabel: $plus60Label"
            onNodeWithContentDescription(plus60Desc).assertIsSelected()
            onNodeWithContentDescription(plus5Desc).performClick()
            waitForIdle()
            onNodeWithContentDescription(plus5Desc).assertIsSelected()
            onNodeWithText(applyPadBtn).assertIsEnabled().performClick()
            waitForIdle()
            onNodeWithContentDescription(plus60Desc).assertIsSelected()
            onNodeWithText(applyPadBtn).assertIsNotEnabled()
            }
        }

        // Default 90m must remain 90m (never downgraded to 60m) with the +60m suggestion disabled.
        withTestDialbirdStore(
            sourceId = "src-dsp",
            channels = listOf(ch181),
            configurePrefs = { prefs -> prefs.edit(commit = true) { putInt("dvr_post_padding_min", 90) } },
        ) { store, _ ->
            runDesktopComposeUiTest(width = 1280, height = 1200) {
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            ProvidePlatformBackHost {
                                RecordDialog(
                                    channel = ch181,
                                    programTitle = "Long Feature",
                                    startSec = nowSec,
                                    endSec = nowSec + 3_600L,
                                    zone = TimeZone.getTimeZone("UTC"),
                                    viewModel = store,
                                    isEndTimeInferred = true,
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onNodeWithText(warningText).assertIsDisplayed()
                onNodeWithText(applyPadBtn).assertIsDisplayed().assertIsNotEnabled()
                val postLabel = runBlocking { getString(Res.string.recordings_post_padding_label) }
                fun option(minutes: Int): String {
                    val label = runBlocking { getString(Res.string.common_minutes_plus_label, minutes) }
                    return "$postLabel: $label"
                }
                onNodeWithContentDescription(option(90)).assertIsDisplayed().assertIsSelected()
                onNodeWithContentDescription(option(5)).performClick()
                waitForIdle()
                onNodeWithContentDescription(option(5)).assertIsSelected()
                onNodeWithContentDescription(option(90)).performClick()
                waitForIdle()
                onNodeWithContentDescription(option(90)).assertIsSelected()
                onNodeWithText(applyPadBtn).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun liveDispatcharr_guideDepthAndLogoDiagnostics_separatesMetricsAndLogoFailureReporting() {
        assertNull(resolveGuideDepthDisplay(GuideDepthMetrics()))
        val depthDisplay = resolveGuideDepthDisplay(
            GuideDepthMetrics(
                onNowCount = 293,
                hasImmediateNextCount = 276,
                continuous24hCount = 276,
                singleBlockStationCount = 17,
                inferredEndCount = 1,
            ),
        )
        assertNotNull(depthDisplay)
        assertEquals(293, depthDisplay!!.onNowCount)
        assertEquals(276, depthDisplay.hasImmediateNextCount)
        assertEquals(276, depthDisplay.continuous24hCount)
        assertEquals(17, depthDisplay.singleBlockStationCount)
        assertEquals(1, depthDisplay.inferredEndCount)
        assertTrue(depthDisplay.hasCaveats)

        assertNull(resolveLogoDiagnosticsDisplay(LogoDiagnosticsSummary(totalVisibleChannels = 293)))
        val logoDisplay = resolveLogoDiagnosticsDisplay(
            LogoDiagnosticsSummary(totalVisibleChannels = 293, missingLogoUrlCount = 112, logoLoadFailureCount = 3),
        )
        assertNotNull(logoDisplay)
        assertEquals(112, logoDisplay!!.missingLogoUrlCount)
        assertEquals(3, logoDisplay.logoLoadFailureCount)

        // Blank logo URLs must never report as runtime artwork load failures.
        assertFalse(shouldReportChannelLogoLoadFailure("", isErrorState = true))
        assertFalse(shouldReportChannelLogoLoadFailure("   ", isErrorState = true))
        assertFalse(shouldReportChannelLogoLoadFailure("http://example.invalid/logo.png", isErrorState = false))
        assertTrue(shouldReportChannelLogoLoadFailure("http://example.invalid/logo.png", isErrorState = true))

        val depthSummaryText = runBlocking { getString(Res.string.guide_health_depth_summary, 293, 276, 276) }
        val depthCaveatsText = runBlocking { getString(Res.string.guide_health_depth_caveats, 17, 1) }
        val logoDiagText = runBlocking { getString(Res.string.guide_health_logo_diagnostics, 112, 3) }

        runDesktopComposeUiTest(width = 1280, height = 720) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    GuideHealthBanner(
                        health = GuideHealthSummary(
                            status = GuideHealthStatus.GUIDE_STALE,
                            latestGuideSyncEpochSec = 1_750_000_000L,
                            shouldShowBanner = true,
                            depthMetrics = GuideDepthMetrics(
                                onNowCount = 293,
                                hasImmediateNextCount = 276,
                                continuous24hCount = 276,
                                singleBlockStationCount = 17,
                                inferredEndCount = 1,
                            ),
                            logoDiagnostics = LogoDiagnosticsSummary(
                                totalVisibleChannels = 293,
                                missingLogoUrlCount = 112,
                                logoLoadFailureCount = 3,
                            ),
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
                    )
                }
            }
            waitForIdle()
            onNodeWithText(depthSummaryText).assertIsDisplayed()
            onNodeWithText(depthCaveatsText).assertIsDisplayed()
            onNodeWithText(logoDiagText).assertIsDisplayed()
        }
    }

    // -------------------------------------------------------------------------
    // Wave 4a regressions: S01 partial-damage, P04 HUD/Downloads, G02 compact/source-kind,
    // G03 mixed/null evidence, Arabic RTL, D01 non-quarantined/restricted, ProviderDiagnosticsPanel
    // -------------------------------------------------------------------------

    @Test
    fun s01_userSyncSettingsCard_partialDamageUsesPerStoreControlsAndProtectsUnreadableStore() {
        val partial = PersonalizationHealthState(
            watchlistDamaged = true,
            watchlistRecoverableCount = 0,
            followedDamaged = true,
            followedRecoverableCount = 4,
            canKeepRecoverableWatchlist = false,
            canKeepRecoverableFollowed = true,
            followedRecoveryTruncated = true,
        )
        assertFalse(canKeepRecoverablePersonalization(partial))
        val policy = resolvePersonalizationRepairUiPolicy(partial)
        assertTrue(policy.hasPartialMixedRecoverability)
        assertFalse(policy.canKeepWatchlist)
        assertTrue(policy.canKeepFollowed)

        val partialHint = runBlocking { getString(Res.string.settings_personalization_partial_no_base_hint) }
        val truncatedWarning = runBlocking { getString(Res.string.settings_personalization_recovery_truncated_warning) }
        val keepWatchBtn = runBlocking { getString(Res.string.settings_personalization_keep_watchlist_btn) }
        val resetWatchBtn = runBlocking { getString(Res.string.settings_personalization_reset_watchlist_btn) }
        val keepFollowBtn = runBlocking { getString(Res.string.settings_personalization_keep_followed_btn) }
        val resetFollowBtn = runBlocking { getString(Res.string.settings_personalization_reset_followed_btn) }
        val repairCalls = mutableListOf<Triple<Boolean, Boolean, Boolean>>()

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
                                personalizationHealth = partial,
                                onRepairPersonalization = { w, f, keep -> repairCalls += Triple(w, f, keep) },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(partialHint).assertIsDisplayed()
            onNodeWithText(truncatedWarning).assertIsDisplayed()
            onNodeWithText(keepWatchBtn).assertIsDisplayed().assertIsNotEnabled()
            onNodeWithText(keepFollowBtn).assertIsDisplayed().assertIsEnabled().performClick()
            onNodeWithText(resetFollowBtn).assertIsDisplayed().assertIsEnabled()
            waitForIdle()
            assertEquals(listOf(Triple(false, true, true)), repairCalls)

            onNodeWithText(resetWatchBtn).assertIsDisplayed().performClick()
            waitForIdle()
            // DialbirdConfirmDialog reuses resetWatchBtn as both the dialog title text and confirm button,
            // so filter to clickable nodes to hit the destructive confirm pill (index 1, after the card button).
            val clickableResetNodes = onAllNodes(hasText(resetWatchBtn) and hasClickAction())
            assertEquals(2, clickableResetNodes.fetchSemanticsNodes().size)
            clickableResetNodes[1].performClick()
            waitForIdle()
            assertEquals(listOf(Triple(false, true, true), Triple(true, false, false)), repairCalls)
        }
    }

    @Test
    fun p04_vodDownloadsBodyAndPlayerOsd_surfaceMandatorySubtitleWarnings() {
        val missingForcedSub = OfflineSubtitleSidecar(
            streamId = 7L,
            language = "French",
            languageCode = "fr",
            displayTitle = "French Forced",
            codec = "srt",
            isForced = true,
            isMandatory = true,
            acquisitionState = OfflineSubtitleSidecar.STATE_MISSING,
            unavailableReason = "http_404",
        )
        val completedMissingSub = VodDownloadEntity(
            downloadId = "dl-p04-1",
            sourceId = "jellyfin",
            itemKind = "jellyfin_movie",
            itemId = "jf-1",
            title = "Offline Feature",
            streamRef = "http://example.invalid/movie.mkv",
            localPath = "/tmp/movie.mkv",
            bytesDownloaded = 1024L,
            totalBytes = 1024L,
            status = VodDownloadEntity.STATUS_COMPLETED,
            subtitleSidecarsJson = OfflineSidecarCodec.encode(listOf(missingForcedSub)),
        )
        val english = ComposeResourceStrings { "en" }
        val expectedSubWarning = checkNotNull(VodDownloadManager.missingMandatorySubtitleWarning(completedMissingSub))
        assertEquals(expectedSubWarning, english.offlineSubtitleWarning(completedMissingSub))
        val spanish = ComposeResourceStrings { "es" }
        val twoTracks = completedMissingSub.copy(
            subtitleSidecarsJson = OfflineSidecarCodec.encode(listOf(
                missingForcedSub.copy(unavailableReason = "unsupported_subtitle_codec"),
                missingForcedSub.copy(
                    streamId = 8, displayTitle = "", language = "", isForced = false,
                    isUserSelected = true, unavailableReason = "unsafe_or_cross_origin_delivery_url",
                ),
                missingForcedSub.copy(streamId = 9, isMandatory = false, isForced = false, displayTitle = "Optional"),
            )),
        )
        val translated = checkNotNull(spanish.offlineSubtitleWarning(twoTracks))
        assertTrue(translated, translated.contains("(2)"))
        assertTrue(translated, translated.contains("French Forced (forzada)"))
        assertTrue(translated, translated.contains("formato de subtítulos no compatible"))
        assertTrue(translated, translated.contains("Pista 8 (seleccionada)"))
        assertFalse(translated, translated.contains("Optional"))
        assertFalse(translated, translated.contains("server download URL blocked"))
        assertNull(spanish.offlineSubtitleWarning(completedMissingSub.copy(subtitleSidecarsJson = "[]")))
        val badgeText = runBlocking { getString(Res.string.vod_download_missing_subtitles_badge) }
        val osdPrefix = runBlocking { getString(Res.string.player_osd_missing_subtitles_warning) }

        runDesktopComposeUiTest(width = 960, height = 640) {
            setContent {
                val ctx = LocalPlatformContext.current
                val loader = androidx.compose.runtime.remember(ctx) { coil3.ImageLoader.Builder(ctx).build() }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(880.dp, 540.dp)) {
                            VodDownloadsBody(
                                downloads = listOf(completedMissingSub),
                                subtitleWarning = english::offlineSubtitleWarning,
                                imageLoader = loader,
                                onPause = {},
                                onResume = {},
                                onPlayOffline = {},
                                onDelete = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText(badgeText).assertIsDisplayed()
            onNodeWithText(expectedSubWarning).assertIsDisplayed()
        }

        val ch = ChannelEntity(
            channelId = "ch-osd-p04",
            sourceId = "src-osd",
            streamRef = "http://example.invalid/offline.mkv",
            title = "Offline Feature",
            tvgId = "ch-osd",
            tvgIdLower = "ch-osd",
        )
        withTestDialbirdStore(sourceId = "src-osd", channels = listOf(ch)) { store, _ ->
            runDesktopComposeUiTest(width = 1280, height = 720) {
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            PlayerBottomOsdBar(
                                viewModel = store,
                                state = store.uiState.value,
                                sp = ActivePlaybackState(isSinglePlayerOpen = true, isLiveStream = false),
                                playbackSessionKey = "sess-p04",
                                activeChannel = ch,
                                activeEpgProgs = emptyList(),
                                isFavorite = false,
                                prevAdjacentEpisode = null,
                                nextAdjacentEpisode = null,
                                adjacentEpisodeCount = 0,
                                progressState = PlayerProgressState(),
                                isRtl = false,
                                canForceOrientation = false,
                                seekMinus15Label = "-15s",
                                seekPlus15Label = "+15s",
                                trickplayImageLoader = null,
                                trickplayCacheScope = "",
                                tvTimelineFocusRequester = FocusRequester(),
                                playPauseFocusRequester = FocusRequester(),
                                osdMiniGuideFocus = FocusRequester(),
                                osdRecordFocus = FocusRequester(),
                                osdBroadcastsFocus = FocusRequester(),
                                osdAudioFocus = FocusRequester(),
                                osdCaptionsFocus = FocusRequester(),
                                osdOptionsFocus = FocusRequester(),
                                osdGoBackFocus = FocusRequester(),
                                osdEpisodesFocus = FocusRequester(),
                                osdVariantsFocus = FocusRequester(),
                                osdChaptersFocus = FocusRequester(),
                                onBumpOsdTimer = {},
                                onRememberFocusTarget = {},
                                moreControlsExpanded = false,
                                onToggleMore = {},
                                onSeekTo = {},
                                onSeekRelative = { _, _ -> },
                                onJumpToLive = {},
                                onStartOver = {},
                                onOpenGoBackTo = {},
                                onOpenMiniGuide = {},
                                onOpenRecordDialog = {},
                                onOpenBroadcastPicker = {},
                                onOpenEpisodeSwitcher = {},
                                onOpenStreamVariants = {},
                                onOpenChapters = {},
                                onOpenAudioTracks = {},
                                onOpenCaptionsTracks = {},
                                onOpenOptions = {},
                                onRotatePlayback = {},
                                onLockControls = {},
                                onEnterPip = {},
                                onBoundsMeasured = { _, _ -> },
                                unavailableSubtitleNote = expectedSubWarning,
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText(osdPrefix).assertIsDisplayed()
                onNodeWithText(expectedSubWarning).assertIsDisplayed()
            }
        }
    }

    @Test
    fun g02_workCopyChooserDialog_compactHeightSingleLazyColumnAndSourceKindMatch() {
        val jfCopy42 = WorkCopyOption(
            copyKey = "jellyfin:srv-jf:42",
            workGroupKey = "jellyfin:srv-jf:42",
            sourceKind = WorkCopySourceKind.JELLYFIN,
            accountScope = "srv-jf",
            itemId = "42",
            editionLabel = "1080p",
            title = "Unrelated Jellyfin 42",
            available = WorkCopyAvailability.AVAILABLE,
        )
        val plexCopy42 = WorkCopyOption(
            copyKey = "plex:srv-p:42",
            workGroupKey = "isolated:plex:srv-p:42",
            sourceKind = WorkCopySourceKind.PLEX,
            accountScope = "srv-p",
            itemId = "42",
            editionLabel = "4K",
            title = "Plex Movie 42",
            available = WorkCopyAvailability.AVAILABLE,
        )
        val jfGroup = UnifiedWorkCopyGroup(
            workGroupKey = "jellyfin:srv-jf:42",
            title = "Unrelated Jellyfin 42",
            primaryCopy = jfCopy42,
            copies = listOf(jfCopy42),
            hasMultipleCopies = false,
        )
        val plexGroup = UnifiedWorkCopyGroup(
            workGroupKey = "isolated:plex:srv-p:42",
            title = "Plex Movie 42",
            primaryCopy = plexCopy42,
            copies = listOf(plexCopy42),
            hasMultipleCopies = false,
        )
        assertNull(findMatchingWorkCopyGroup(listOf(jfGroup), plexRatingKey = "42"))
        assertEquals(plexGroup, findMatchingWorkCopyGroup(listOf(jfGroup, plexGroup), plexRatingKey = "42"))

        val copies = (1..3).map { idx ->
            WorkCopyOption(
                copyKey = "plex:srv-p:c$idx",
                workGroupKey = "manual:main",
                sourceKind = WorkCopySourceKind.PLEX,
                accountScope = "srv-p",
                itemId = "c$idx",
                editionLabel = "Edition $idx",
                title = "Main Feature",
                available = WorkCopyAvailability.AVAILABLE,
            )
        }
        val mainGroup = UnifiedWorkCopyGroup(
            workGroupKey = "manual:main",
            title = "Main Feature",
            primaryCopy = copies.first(),
            copies = copies,
            hasMultipleCopies = true,
            isManuallyGrouped = true,
        )
        val linkAnotherBtn = runBlocking { getString(Res.string.work_copies_link_another_btn) }
        val linkConfirmBtn = runBlocking { getString(Res.string.work_copies_link_confirm_btn) }
        val linkedCalls = mutableListOf<Pair<List<String>, String>>()

        runDesktopComposeUiTest(width = 640, height = 360) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            WorkCopyChooserDialog(
                                group = mainGroup,
                                allWorkCopyGroups = listOf(mainGroup, jfGroup),
                                onPlayCopy = { _, _ -> },
                                onLinkCopies = { keys, targetId -> linkedCalls += keys to targetId },
                                onUngroupCopy = {},
                                onResetGrouping = {},
                                onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText(linkAnotherBtn))
            onNodeWithText(linkAnotherBtn).assertIsDisplayed().performClick()
            waitForIdle()
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText(linkConfirmBtn))
            onNodeWithText(linkConfirmBtn).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, linkedCalls.size)
            assertEquals("manual:main", linkedCalls.single().second)
            assertTrue("jellyfin:srv-jf:42" in linkedCalls.single().first)
        }
    }

    @Test
    fun g03_statsForNerdsOverlay_directPlayUnknownTranscodeAndNullFallbackAndArabicRtl() {
        val directPlayReqUnknownTranscode = PlaybackRouteSummary(
            sessionId = "sess-dp",
            providerKind = "Jellyfin",
            routeTier = PlaybackRouteTier.LAN_HTTP,
            requestedMethod = "DIRECT_PLAY",
            confirmedMethod = "TRANSCODE",
            conversionEvidence = ConversionEvidence.UNKNOWN,
        )
        assertEquals(
            ConversionEvidenceDisplayKind.UNKNOWN_UNVERIFIED,
            resolveConversionEvidenceSummary(directPlayReqUnknownTranscode)!!.kind,
        )
        val nullEvidenceWithCodec = PlaybackRouteSummary(
            sessionId = "sess-null",
            providerKind = "Jellyfin",
            routeTier = PlaybackRouteTier.LAN_HTTP,
            requestedMethod = "TRANSCODE",
            confirmedMethod = "TRANSCODE",
            serverDeclaredMethod = "Opaque HLS",
            observedVideoCodec = "h264",
            conversionEvidence = null,
        )
        assertEquals(
            ConversionEvidenceDisplayKind.SERVER_DECLARED_TRANSCODE,
            resolveConversionEvidenceSummary(nullEvidenceWithCodec)!!.kind,
        )

        val unverifiedUnknown = runBlocking { getString(Res.string.player_stats_evidence_unknown) }
        val unverifiedRequested = runBlocking { getString(Res.string.player_stats_evidence_unverified_requested) }

        runDesktopComposeUiTest(width = 1024, height = 800) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale("ar")) {
                        StatsForNerdsOverlay(
                            diag = null,
                            sp = ActivePlaybackState(
                                isSinglePlayerOpen = true,
                                activeEngineBackend = "libmpv",
                                tuneTiming = TuneTimingBreakdown(
                                    requestStartMs = 1_000L,
                                    responseHeadersMs = 1_120L,
                                    firstPacketMs = 1_450L,
                                    firstRenderedFrameMs = 1_900L,
                                ),
                            ),
                            pgsHdrBrightnessPercent = 100,
                            useLibassForAss = true,
                            memorySample = null,
                            playbackDiagnostics = PlaybackDiagnosticsUiState(routeSummary = directPlayReqUnknownTranscode),
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText(unverifiedUnknown, substring = true).assertIsDisplayed()
            assertTrue(onAllNodesWithText(unverifiedRequested, substring = true).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText("Conversion requested", substring = true, ignoreCase = true).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun d01_pendingDispatcharrBookingCard_nonQuarantinedAndRestrictedAndLiveRegion() {
        val base = DispatcharrPendingBookingEntity(
            requestId = "req-d01",
            sourceId = "src-dsp-1",
            channelId = 42,
            programTitle = "Evening Match",
            rawStartEpochSec = 1_750_000_000L,
            rawEndEpochSec = 1_750_003_600L,
            paddedStartEpochSec = 1_749_999_880L,
            paddedEndEpochSec = 1_750_003_900L,
            submittedAtEpochMs = 1_749_990_000_000L,
            status = DispatcharrPendingBookingEntity.STATUS_AMBIGUOUS,
            lastError = "Timeout checking server",
            destinationBindingKey = "binding-server-a",
        )
        val retryBtn = runBlocking { getString(Res.string.common_retry) }
        val recheckBtn = runBlocking { getString(Res.string.recordings_dispatcharr_recheck_btn) }
        val dismissBtn = runBlocking { getString(Res.string.common_dismiss) }
        val quarantinedBody = runBlocking { getString(Res.string.recordings_dispatcharr_quarantined_body) }

        runDesktopComposeUiTest(width = 960, height = 600) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    PendingDispatcharrBookingCard(
                        booking = base,
                        zone = TimeZone.getTimeZone("UTC"),
                        use24HourTime = true,
                        activeLocale = Locale.ENGLISH,
                        mutationRestricted = false,
                        onRecheck = {},
                        onRetry = {},
                        onDismiss = {},
                    )
                }
            }
            waitForIdle()
            onNodeWithText(recheckBtn).assertIsDisplayed()
            onNodeWithText(retryBtn).assertIsDisplayed()
            onNodeWithText(dismissBtn).assertIsDisplayed()
        }

        runDesktopComposeUiTest(width = 960, height = 600) {
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    PendingDispatcharrBookingCard(
                        booking = base.copy(status = DispatcharrPendingBookingEntity.STATUS_QUARANTINED),
                        zone = TimeZone.getTimeZone("UTC"),
                        use24HourTime = true,
                        activeLocale = Locale.ENGLISH,
                        mutationRestricted = true,
                        onRecheck = {},
                        onRetry = {},
                        onDismiss = {},
                    )
                }
            }
            waitForIdle()
            val bodyNode = onNodeWithText(quarantinedBody).assertIsDisplayed().fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, bodyNode.config[SemanticsProperties.LiveRegion])
            assertTrue(onAllNodesWithText(retryBtn).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText(recheckBtn).fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText(dismissBtn).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun liveDispatcharr_providerDiagnosticsPanelAndLogoFailureDedup() {
        val ch = ChannelEntity(
            channelId = "ch-diag-1",
            sourceId = "src-diag",
            streamRef = "http://example.invalid/live/1.ts",
            title = "Channel 1",
            tvgId = "ch1",
            tvgIdLower = "ch1",
        )
        val panelTitle = runBlocking { getString(Res.string.provider_health_title) }
        val depthSummary = runBlocking { getString(Res.string.guide_health_depth_summary, 20, 18, 15) }
        val zeroLogoText = runBlocking { getString(Res.string.guide_health_logo_diagnostics, 0, 0) }

        withTestDialbirdStore(sourceId = "src-diag", channels = listOf(ch)) { store, _ ->
            val stateWithDiag = store.uiState.value.copy(
                guideHealthBySource = mapOf(
                    "src-diag" to SourceGuideHealthEntry(
                        sourceId = "src-diag",
                        sourceName = "Main IPTV",
                        depthMetrics = GuideDepthMetrics(onNowCount = 20, hasImmediateNextCount = 18, continuous24hCount = 15),
                        logoDiagnostics = LogoDiagnosticsSummary(totalVisibleChannels = 20, missingLogoUrlCount = 0, logoLoadFailureCount = 0),
                    ),
                ),
            )
            runDesktopComposeUiTest(width = 1280, height = 900) {
                setContent {
                    val reporter = { cid: String, sid: String -> store.onChannelLogoLoadFailed(cid, sid) }
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalChannelLogoLoadFailureReporter provides reporter,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            reporter("ch-diag-1", "src-diag")
                            reporter("ch-diag-1", "src-diag")
                            ProviderDiagnosticsPanel(state = stateWithDiag, viewModel = store)
                        }
                    }
                }
                waitForIdle()
                assertEquals(1, store.sessionLogoLoadFailureCount("src-diag"))
                onNodeWithText(panelTitle).assertIsDisplayed().performClick()
                waitForIdle()
                onNodeWithText(depthSummary).assertIsDisplayed()
                onNodeWithText(zeroLogoText).assertIsDisplayed()
            }
        }
    }
}
