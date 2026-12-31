package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PersonalizationHealthState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DispatcharrPendingBookingEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.ingest.GuideDepthMetrics
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.LogoDiagnosticsSummary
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
import com.dialbird.app.ui.settings.UserSyncSettingsCard
import com.dialbird.app.ui.settings.canKeepRecoverablePersonalization
import com.dialbird.app.ui.settings.resolveOutboxProviderBadge
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.shouldReportChannelLogoLoadFailure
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

        val fallbackEmpty = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = 60,
            liveSeekableRangeMs = SeekableRangeMs(startMs = 100_000L, endMs = 100_000L),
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
                onNodeWithText(applyPadBtn).assertIsDisplayed().performClick()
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
}
