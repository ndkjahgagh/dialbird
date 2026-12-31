package com.dialbird.app.ui.player

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.LocalCastUiSlot
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.rememberChannelNumberInput
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.settings.FeedbackDialog
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.err_multiview_unavailable
import com.dialbird.shared.ui.generated.resources.err_no_backup_feed
import com.dialbird.shared.ui.generated.resources.player_gesture_brightness
import com.dialbird.shared.ui.generated.resources.player_gesture_volume
import com.dialbird.shared.ui.generated.resources.player_live_rewind_unavailable
import com.dialbird.shared.ui.generated.resources.player_seek_minus_15s
import com.dialbird.shared.ui.generated.resources.player_seek_plus_15s
import com.dialbird.shared.ui.generated.resources.player_unlock_controls
import com.dialbird.shared.ui.generated.resources.sports_feed_offline_toast
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
fun PlayerScreen(
    viewModel: DialbirdStore,
    state: MainUiState,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit = {},
) {
    val playbackPalette = rememberVideoPalette()
    CompositionLocalProvider(
        LocalDialbirdColors provides playbackPalette,
        LocalVideoOverlaySurface provides true,
    ) {
        val sp = state.singlePlayer
        val liveRewindUnavailable = stringResource(Res.string.player_live_rewind_unavailable)
        val platformUi = LocalDialbirdPlatformUi.current
        val castUi = LocalCastUiSlot.current
        val flags = remember { PlayerInteractionFlags() }
        val gestureHud = remember { PlayerGestureHudState() }
        val uiState = remember { PlayerScreenUiState() }
        val focusRequesters = remember { PlayerFocusRequesters() }
        val activeLocale = rememberActiveDialbirdLocale()
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val multiviewUnavailableToast = stringResource(Res.string.err_multiview_unavailable)
        val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
        val seekMinus15Label = stringResource(Res.string.player_seek_minus_15s)
        val seekPlus15Label = stringResource(Res.string.player_seek_plus_15s)
        val scope = rememberCoroutineScope()
        val showCastPicker = LocalShowCastPicker.current
        val canForceOrientation = LocalCanForceOrientation.current
        val isCasting = !state.isTvDevice && state.cast.isConnected

        LaunchedEffect(uiState.touchLocked) {
            if (!uiState.touchLocked) {
                uiState.unlockButtonVisible = true
                return@LaunchedEffect
            }
            uiState.unlockButtonVisible = true
            while (true) {
                val signal = awaitKeepAliveOrDelay(2_500L, uiState.touchLockKeepAlive)
                if (signal == null) {
                    uiState.unlockButtonVisible = false
                    uiState.touchLockKeepAlive.receive()
                    uiState.unlockButtonVisible = true
                }
            }
        }
        LaunchedEffect(uiState.touchLocked, uiState.unlockButtonVisible) {
            if (!uiState.touchLocked || !uiState.unlockButtonVisible) {
                flags.touchUnlockArmed = false
            }
        }
        DisposableEffect(platformUi) {
            onDispose {
                flags.okLongPressJob?.cancel()
                flags.okLongPressJob = null
                onVideoBoundsChange(null)
                if (flags.brightnessAdjustedByGesture) {
                    platformUi.restoreScreenBrightness()
                }
            }
        }

        val activeChannel = remember(state.allEnabledChannels, sp.activeChannelId) {
            sp.activeChannelId?.let { viewModel.lookupEnabledChannelById(it) }
        }
        val airingStart = if (sp.isCatchupPlayback) sp.currentProgramStartSec else 0L
        val playbackSessionKey = remember(sp.activeChannelId, sp.activeEpisodeId, sp.title, sp.isLiveStream, sp.isOfflinePlayback, airingStart) {
            "${sp.activeChannelId}|${sp.activeEpisodeId}|${sp.title}|${sp.isLiveStream}|${sp.isOfflinePlayback}|$airingStart"
        }
        val sessionState = remember(playbackSessionKey) {
            PlayerSessionUiState(
                initialAudioSyncScope = resolveInitialAudioSyncScope(
                    canUseChannelScope = activeChannel != null && sp.isLiveStream && !state.isMutationRestricted,
                    channelOffsetMs = state.channelPrefs[sp.activeChannelId]?.audioOffsetMs ?: 0,
                ),
            )
        }
        val progressState = remember(playbackSessionKey) { PlayerProgressState() }
        // UI-PB-P1-1: Hold diagnostics state in a stable object read/written ONLY by isolated leaves.
        val diagnosticsState = remember(playbackSessionKey) { PlayerDiagnosticsState() }
        var isSurfaceFocused by remember { mutableStateOf(false) }
        val spacePressArmed = remember { BooleanArray(1) }
        var visibleSkipSegmentId by remember(playbackSessionKey) { mutableStateOf<String?>(null) }
        var dismissedSkipSegmentId by remember(playbackSessionKey) { mutableStateOf<String?>(null) }
        val gestureHudRequests = remember { Channel<Triple<Boolean, Int, Float>>(Channel.CONFLATED) }
        val isMobileTouch = !state.isTvDevice && PlatformSystemInfo.sdkInt > 0
        val artworkHost = rememberPlatformArtworkHost()
        val trickplayImageLoader = remember(
            artworkHost,
            state.jellyfin.serverUrl,
            state.jellyfin.sessionRevision,
            sp.isJellyfinPlayback,
            state.plex.sessionRevision,
            sp.isPlexPlayback,
        ) {
            if (sp.isPlexPlayback) {
                artworkHost.defaultImageLoader()
            } else if (sp.isJellyfinPlayback) {
                // Only the loader bound to the signed-in server may fetch these authenticated sheets.
                artworkHost.getOrCreateJellyfinImageLoader(viewModel.jellyfinServerHttpOrigin())
            } else {
                null
            }
        }
        val trickplayCacheScope = remember(
            state.activeProfile.id,
            state.plex.activeHomeUserUuid,
            state.plex.sessionRevision,
            state.jellyfin.sessionRevision,
            playbackSessionKey,
        ) {
            "${state.activeProfile.id}|${state.plex.activeHomeUserUuid}|${state.plex.sessionRevision}|${state.jellyfin.sessionRevision}|$playbackSessionKey"
        }

        val toggleFullscreen = LocalToggleFullscreen.current
        val desktopMuteToggle = LocalDesktopMuteToggle.current
        if (uiState.feedbackOpen && !state.isInPictureInPictureMode) FeedbackDialog(state) { uiState.feedbackOpen = false }
        val recoveryVisible = sp.errorMessage != null || sp.stallDetected
        val effectiveRecoveryVisible = recoveryVisible && !uiState.touchLocked
        LaunchedEffect(effectiveRecoveryVisible) {
            if (!effectiveRecoveryVisible) uiState.showRecoveryOptions = false
        }
        val adjacentEpisodes = remember(sp.adjacentEpisodes, sp.activeEpisodeId, state.parent, state.activeProfile) {
            viewModel.getAdjacentSeriesEpisodes()
        }
        val currentAdjacentIdx = remember(adjacentEpisodes, sp.activeEpisodeId) {
            adjacentEpisodes.indexOfFirst {
                it.isCurrent || (sp.activeEpisodeId.isNotBlank() && it.episodeId == sp.activeEpisodeId)
            }
        }
        val prevAdjacentEpisode = if (currentAdjacentIdx > 0) adjacentEpisodes.getOrNull(currentAdjacentIdx - 1) else null
        val nextAdjacentEpisode = if (currentAdjacentIdx >= 0) adjacentEpisodes.getOrNull(currentAdjacentIdx + 1) else null

        val audioSyncState = resolveAudioSyncUiState(
            activeChannelId = sp.activeChannelId,
            isLiveStream = sp.isLiveStream,
            hasActiveChannel = activeChannel != null,
            isMutationRestricted = state.isMutationRestricted,
            channelPrefOffsetMs = state.channelPrefs[sp.activeChannelId]?.audioOffsetMs ?: 0,
            globalOffsetMs = state.audioSyncOffsetMs,
            selectedScope = sessionState.audioSyncScope,
        )

        // When a dialog loses its backing data the return pill has also left composition.
        // Forget just that requester so the normal fallback can focus Play/Pause.
        fun forgetFocusTarget(target: FocusRequester) {
            if (flags.lastOsdFocusTarget === target) flags.lastOsdFocusTarget = null
        }

        // UI-PB-P1-10: Dismiss Record dialog immediately if DVR or mutation restriction changes.
        LaunchedEffect(activeChannel, state.enabledModules.effectiveDvr, state.isMutationRestricted) {
            if (activeChannel == null || !state.enabledModules.effectiveDvr || state.isMutationRestricted) {
                forgetFocusTarget(focusRequesters.osdRecord)
                sessionState.showRecord = false
            }
        }
        LaunchedEffect(sp.feedOptions.size) {
            if (sp.feedOptions.size <= 1) {
                forgetFocusTarget(focusRequesters.osdBroadcasts)
                uiState.showBroadcastPicker = false
            }
        }
        LaunchedEffect(adjacentEpisodes.size) {
            if (adjacentEpisodes.size <= 1) {
                forgetFocusTarget(focusRequesters.osdEpisodes)
                uiState.showEpisodeSwitcher = false
            }
        }
        val canShowGoBack = activeChannel?.hasCatchup == true &&
            !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
        val canShowStreamVariants = sp.streamVariants.size > 1
        val canShowChapters = sp.jellyfinChapters.isNotEmpty()
        // Failover can replace the channel while one of these is open. A flag left set would keep
        // hasModalOpen true with nothing on screen, or bring the dialog back on a later channel.
        LaunchedEffect(canShowGoBack) {
            if (!canShowGoBack) {
                forgetFocusTarget(focusRequesters.osdGoBack)
                uiState.showGoBackToModal = false
            }
        }
        LaunchedEffect(canShowStreamVariants) {
            if (!canShowStreamVariants) {
                forgetFocusTarget(focusRequesters.osdVariants)
                uiState.showStreamVariants = false
            }
        }
        LaunchedEffect(canShowChapters) {
            if (!canShowChapters) {
                forgetFocusTarget(focusRequesters.osdChapters)
                uiState.showChaptersSheet = false
            }
        }
        LaunchedEffect(sp.isLiveStream) {
            if (!sp.isLiveStream) {
                forgetFocusTarget(focusRequesters.osdMiniGuide)
                forgetFocusTarget(focusRequesters.osdRecord)
                uiState.osdOpenedByZap = false
            }
        }
        val canShowRecordDialog = !state.isInPictureInPictureMode && sessionState.showRecord && activeChannel != null && state.enabledModules.effectiveDvr && !state.isMutationRestricted
        if (canShowRecordDialog) {
            val recordNowSec = remember(activeChannel.channelId) { System.currentTimeMillis() / 1000L }
            val program = EpgSelectionPolicy.selectCurrentAndNext(
                state.epgByChannelId[activeChannel.channelId].orEmpty(),
                recordNowSec,
            ).first
            RecordDialog(
                activeChannel,
                program?.title ?: activeChannel.title,
                program?.startEpochSec,
                program?.endEpochSec,
                activeTimeZone,
                viewModel,
                isEndTimeInferred = program?.isEndTimeInferred == true,
            ) { sessionState.showRecord = false }
        }
        val showChannelDiag30sModal by remember(viewModel) {
            viewModel.channelDiagnostics30sFlow
                .map { it.isRunning || it.report != null || it.error != null }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = false)
        val showCatchupDiagnosticsModal = state.catchupDiagnostics.isLoading ||
            state.catchupDiagnostics.report != null ||
            state.catchupDiagnostics.error != null ||
            state.catchupDiagnostics.channelId.isNotBlank()
        val hasDialogModalOpen = uiState.feedbackOpen || canShowRecordDialog ||
            (uiState.showBroadcastPicker && sp.feedOptions.size > 1) || uiState.trackPickerMode != null ||
            uiState.showSleepTimerModal || uiState.showTuningModal || uiState.showRecoveryOptions ||
            (uiState.showGoBackToModal && canShowGoBack) || showCatchupDiagnosticsModal ||
            showChannelDiag30sModal || uiState.showExternalWarningDialog ||
            (uiState.showEpisodeSwitcher && adjacentEpisodes.size > 1) ||
            (uiState.showStreamVariants && canShowStreamVariants) || (uiState.showChaptersSheet && canShowChapters)
        val hasModalOpen = hasDialogModalOpen || uiState.showMiniGuide || uiState.showRecentStrip
        // M242: Do not gate Up Next on !sp.isPaused — handleSlotStreamEnded pauses slot 0 before starting the countdown.
        val showUpNextCard = sp.upNextCountdownSec > 0 && !isCasting &&
            !state.isInPictureInPictureMode && !uiState.touchLocked && !hasModalOpen && !effectiveRecoveryVisible
        val priorityAction = effectiveRecoveryVisible || showUpNextCard || state.isInPictureInPictureMode
        LaunchedEffect(priorityAction, sessionState.showEdgeSubtitleSyncBar) {
            if (priorityAction) sessionState.showEdgeSubtitleSyncBar = false
        }
        val exclusiveOverlay = effectiveRecoveryVisible || sessionState.showEdgeSubtitleSyncBar
        val showTransport = !isCasting && uiState.showOsd && !uiState.touchLocked &&
            !state.isInPictureInPictureMode && !uiState.showMiniGuide && !uiState.showRecentStrip && !exclusiveOverlay
        val localOsdInteractive = showTransport && !uiState.osdOpenedByZap
        val requestExternalPlayer = {
            if (viewModel.hasAcknowledgedExternalPlayerWarning()) {
                platformUi.openCurrentStreamInExternalPlayer(viewModel)
            } else {
                uiState.showExternalWarningDialog = true
            }
        }

        fun stillSeekable(): Boolean {
            val latest = viewModel.uiState.value
            val current = latest.singlePlayer
            return current.isSinglePlayerOpen && current.activeChannelId == sp.activeChannelId &&
                current.activeEpisodeId == sp.activeEpisodeId && current.isLiveStream == sp.isLiveStream &&
                canSeekInPlayer(
                    isLiveStream = current.isLiveStream,
                    isSeekable = current.isSeekable,
                    liveTimeshiftSec = latest.liveTimeshiftSec,
                    isCastConnected = latest.cast.isConnected,
                    allowsCastSeeking = latest.cast.allowsCastSeeking,
                )
        }

        fun flushCoalescedSeek() {
            sessionState.coalescedSeekJob?.cancel()
            sessionState.coalescedSeekJob = null
            if (!sessionState.seekCoalescer.isActive || !stillSeekable()) {
                sessionState.seekCoalescer.cancel()
                sessionState.coalescedSeekTargetMs = null
                return
            }
            val commitRelative = sessionState.seekCoalescer.isRelativeOnly ||
                sessionState.seekCoalescer.isLiveTimeshift ||
                viewModel.uiState.value.cast.isConnected
            if (commitRelative) {
                val delta = sessionState.seekCoalescer.consumeCommitDelta()
                sessionState.coalescedSeekTargetMs = null
                if (delta != null) {
                    sessionState.markSubtitleSeekDiscontinuity()
                    viewModel.seekRelativeSinglePlayer(delta)
                }
            } else {
                val target = sessionState.seekCoalescer.consumeCommitTarget()
                sessionState.coalescedSeekTargetMs = null
                if (target != null) {
                    sessionState.markSubtitleSeekDiscontinuity()
                    viewModel.seekToSinglePlayer(target)
                }
            }
        }

        fun stepCoalescedSeek(deltaMs: Long, isRepeat: Boolean) {
            if (!stillSeekable()) return
            uiState.bumpOsdTimer()
            val latestState = viewModel.uiState.value
            val castConnected = latestState.cast.isConnected
            val isLiveTimeshift = !castConnected && sp.isLiveStream
            val isRelativeOnly = castConnected || isLiveTimeshift
            // The HUD poller sleeps while hidden. Refresh only the first key in each local seek burst.
            if (!sessionState.seekCoalescer.isActive && viewModel.playbackEngine.hasSlot(0)) {
                val handle = viewModel.playbackEngine.acquireSlot(0)
                if (!isRelativeOnly) {
                    progressState.positionMs = (handle.currentPositionMs()?.let(viewModel::playerTitlePosition) ?: progressState.positionMs).coerceAtLeast(0L)
                    progressState.durationMs = viewModel.playerTitleDuration(
                        handle.durationMs()?.takeIf { it > 0L } ?: progressState.durationMs,
                    )
                } else if (isLiveTimeshift) {
                    val seekableRange = handle.seekableRangeMs()?.takeIf { it.startMs >= 0L && it.endMs >= it.startMs }
                    val confirmedPos = handle.confirmedPositionMs()?.takeIf { it >= 0L }
                    progressState.liveSeekableRangeMs = seekableRange
                    progressState.confirmedPositionMs = confirmedPos
                    progressState.liveBehindMs = resolveLiveTimelineWindowMs(
                        liveTimeshiftSec = latestState.liveTimeshiftSec,
                        liveSeekableRangeMs = seekableRange ?: latestState.singlePlayer.liveSeekableRangeMs,
                        confirmedPositionMs = confirmedPos ?: latestState.singlePlayer.confirmedPositionMs,
                        fallbackLiveBehindMs = viewModel.playback.getLiveBehindOffsetMs(),
                    ).behindLiveMs
                }
            }
            val liveWindow = if (isLiveTimeshift) {
                resolveLiveTimelineWindowMs(
                    liveTimeshiftSec = latestState.liveTimeshiftSec,
                    liveSeekableRangeMs = progressState.liveSeekableRangeMs ?: latestState.singlePlayer.liveSeekableRangeMs,
                    confirmedPositionMs = progressState.confirmedPositionMs ?: latestState.singlePlayer.confirmedPositionMs,
                    fallbackLiveBehindMs = progressState.liveBehindMs,
                )
            } else {
                null
            }
            val previewTarget = sessionState.seekCoalescer.step(
                currentPosMs = if (castConnected) 0L else progressState.positionMs,
                durationMs = if (castConnected) 0L else progressState.durationMs,
                deltaMs = deltaMs,
                isLiveTimeshift = isLiveTimeshift,
                isRelativeOnly = isRelativeOnly,
                liveWindowMinDeltaMs = liveWindow?.let { -(it.windowMs - it.behindLiveMs) },
                liveWindowMaxDeltaMs = liveWindow?.behindLiveMs,
            )
            sessionState.coalescedSeekTargetMs = if (isRelativeOnly) {
                sessionState.seekCoalescer.accumulatedDeltaMs
            } else previewTarget
            sessionState.coalescedSeekJob?.cancel()
            val delayMs = if (isRepeat) 240L else 420L
            sessionState.coalescedSeekJob = scope.launch {
                delay(delayMs)
                flushCoalescedSeek()
            }
        }

        // U03: Cancel any in-flight coalesced seek burst immediately when Cast connection state changes.
        LaunchedEffect(state.cast.isConnected) {
            sessionState.coalescedSeekJob?.cancel()
            sessionState.coalescedSeekJob = null
            sessionState.seekCoalescer.cancel()
            sessionState.coalescedSeekTargetMs = null
        }

        DisposableEffect(playbackSessionKey, sp.isSeekable, state.liveTimeshiftSec, state.cast.isConnected) {
            onDispose {
                sessionState.coalescedSeekJob?.cancel()
                sessionState.coalescedSeekJob = null
                sessionState.seekCoalescer.cancel()
                sessionState.coalescedSeekTargetMs = null
            }
        }

        val hasPreviousChannel = remember(state.recentChannelIds, sp.activeChannelId) {
            state.recentChannelIds.any { it != sp.activeChannelId }
        }

        // UI-PB-P1-7: Clear consumeNextConfirmUp ONLY on modal dismiss (never on modal open) so an
        // OK long-press KeyUp cannot leak into a newly opened overlay/dialog.
        LaunchedEffect(hasModalOpen, recoveryVisible, uiState.touchLocked, state.isInPictureInPictureMode, isCasting) {
            reconcileModalInteractionFlags(
                flags = flags,
                hasModalOpen = hasModalOpen,
                shouldCancelLongPress = hasModalOpen || recoveryVisible || uiState.touchLocked || state.isInPictureInPictureMode || isCasting,
            )
        }

        LaunchedEffect(uiState.touchLocked, state.isInPictureInPictureMode) {
            if (uiState.touchLocked || state.isInPictureInPictureMode) {
                uiState.showOsd = false
                uiState.showMiniGuide = false
                uiState.showRecentStrip = false
                uiState.showBroadcastPicker = false
                uiState.showSleepTimerModal = false
                uiState.showTuningModal = false
                uiState.showRecoveryOptions = false
                uiState.showGoBackToModal = false
                if (showCatchupDiagnosticsModal) viewModel.dismissCatchupDiagnostics()
                if (showChannelDiag30sModal) viewModel.dismissChannelDiagnostics30s()
                uiState.showExternalWarningDialog = false
                uiState.showEpisodeSwitcher = false
                uiState.showStreamVariants = false
                uiState.showChaptersSheet = false
                sessionState.showEdgeSubtitleSyncBar = false
                uiState.trackPickerMode = null
                uiState.feedbackOpen = false
                sessionState.showRecord = false
            }
        }

        LaunchedEffect(isCasting) {
            if (isCasting) {
                uiState.touchLocked = false
                uiState.trackPickerMode = null
                uiState.showTuningModal = false
                uiState.showRecoveryOptions = false
                uiState.showGoBackToModal = false
                uiState.showExternalWarningDialog = false
                uiState.showEpisodeSwitcher = false
                uiState.showStreamVariants = false
                uiState.showChaptersSheet = false
                sessionState.showEdgeSubtitleSyncBar = false
                sessionState.showRecord = false
            }
        }

        LaunchedEffect(sp.activeChannelId, sp.title) {
            uiState.showOsd = true
            uiState.bumpOsdTimer()
        }

        LaunchedEffect(sessionState.autoSkipBannerSegmentType) {
            if (sessionState.autoSkipBannerSegmentType != null) {
                delay(2_800L)
                sessionState.autoSkipBannerSegmentType = null
            }
        }

        // Isolated progress poller + telemetry collector leaves (0 root recompositions at 1Hz/per-frame).
        PlayerProgressPollerLeaf(
            viewModel = viewModel,
            sp = sp,
            liveTimeshiftSec = state.liveTimeshiftSec,
            jellyfinSkipMode = state.jellyfinSkipMode,
            positiveSubtitleDelayActive = CaptionStylePresets.cueOverlayDelayMs(state.captionStyle.offsetMs) > 0L,
            showOsd = uiState.showOsd,
            isTabletopMode = uiState.isTabletopMode,
            progressState = progressState,
        onAutoSkipSegment = {
            sessionState.markSubtitleSeekDiscontinuity()
            sessionState.autoSkipBannerSegmentType = it
        },
        onSeekDiscontinuity = sessionState::observeSubtitleJump,
        )

        PlayerTelemetryCollectorLeaf(
            viewModel = viewModel,
            playbackSessionKey = playbackSessionKey,
            activeChannelId = sp.activeChannelId,
            isLiveStream = sp.isLiveStream,
            errorMessage = sp.errorMessage,
            decodedWidth = sp.decodedWidth,
            isCasting = isCasting,
            showOsd = uiState.showOsd,
            showStatsForNerds = state.showStatsForNerds && !state.isInPictureInPictureMode && !uiState.touchLocked && !hasModalOpen,
            showFormatBadges = state.showFormatBadges,
            diagnosticsState = diagnosticsState,
        )

        LaunchedEffect(uiState.showOsd) {
            if (!uiState.showOsd) {
                uiState.osdOpenedByZap = false
                uiState.moreControlsExpanded = false
                flags.lastOsdFocusTarget = null
            }
        }

        // UI-PB-P1-7 + UI-09: Never auto-hide the OSD while paused or while Cast remote controls are active.
        val osdTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(5_500)
        val dimTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(20_000)
        val hasStaticOverlay = (sp.isPaused && uiState.showOsd) || state.showCornerClock ||
            state.showStatsForNerds || diagnosticsState.isRadioStation
        LaunchedEffect(uiState.showOsd, hasModalOpen, sessionState.showEdgeSubtitleSyncBar, uiState.isTabletopMode,
            sp.isPaused, isCasting, osdTimeoutMs, dimTimeoutMs, hasStaticOverlay, playbackSessionKey) {
            uiState.dimIdleOverlays = false
            if (isCasting || hasModalOpen || sessionState.showEdgeSubtitleSyncBar || uiState.isTabletopMode) return@LaunchedEffect
            if (uiState.showOsd && !sp.isPaused) {
                while (uiState.osdKeepAlive.tryReceive().isSuccess) { }
                while (true) {
                    val signal = awaitKeepAliveOrDelay(osdTimeoutMs, uiState.osdKeepAlive)
                    if (signal == null) {
                        uiState.showOsd = false
                        break
                    }
                }
            } else if (hasStaticOverlay) {
                // Paused controls remain operable. Brighten on the first input, then
                // dim the static chrome again after the accessibility-adjusted delay.
                while (true) {
                    if (awaitKeepAliveOrDelay(dimTimeoutMs, uiState.osdKeepAlive) == null) {
                        uiState.dimIdleOverlays = true
                        uiState.osdKeepAlive.receive()
                        uiState.dimIdleOverlays = false
                    }
                }
            }
        }

        LaunchedEffect(
            isSurfaceFocused, isCasting, hasModalOpen, recoveryVisible, showUpNextCard,
            sessionState.showEdgeSubtitleSyncBar, uiState.touchLocked, state.isInPictureInPictureMode,
        ) {
            if (!isSurfaceFocused || isCasting || hasModalOpen || recoveryVisible || showUpNextCard ||
                sessionState.showEdgeSubtitleSyncBar || uiState.touchLocked || state.isInPictureInPictureMode
            ) {
                spacePressArmed[0] = false
            }
        }

        LaunchedEffect(
            localOsdInteractive, hasModalOpen, sessionState.showEdgeSubtitleSyncBar, effectiveRecoveryVisible,
            uiState.touchLocked, uiState.unlockButtonVisible, showUpNextCard, uiState.isTabletopMode,
            state.isInPictureInPictureMode, isCasting,
        ) {
            if (state.isInPictureInPictureMode || isCasting) return@LaunchedEffect
            if (!hasModalOpen && !sessionState.showEdgeSubtitleSyncBar) {
                delay(40L)
                if (uiState.touchLocked) {
                    if (uiState.unlockButtonVisible) {
                        runCatching { focusRequesters.unlock.requestFocus() }
                    } else {
                        runCatching { focusRequesters.surface.requestFocus() }
                    }
                } else if (effectiveRecoveryVisible) {
                    runCatching { focusRequesters.retry.requestFocus() }
                } else if (showUpNextCard) {
                    // The card is remounted on the video pane when folding.
                    focusRequesters.upNextPlay.requestFocusSafely()
                } else if (localOsdInteractive) {
                    val suppressFocusSteal = uiState.osdRevealedByPointer && !state.isTvDevice
                    uiState.osdRevealedByPointer = false
                    if (!suppressFocusSteal) {
                        val target = flags.lastOsdFocusTarget
                        val restored = target != null && runCatching { target.requestFocus() }.getOrDefault(false)
                        if (!restored) {
                            runCatching { focusRequesters.playPause.requestFocus() }
                        }
                    }
                    flags.lastOsdFocusTarget = null
                } else if (!sessionState.isSkipSegmentFocused) {
                    runCatching { focusRequesters.surface.requestFocus() }
                }
            }
        }

        val keypad = rememberChannelNumberInput(
            viewModel,
            state.activeProfile.id,
            !hasModalOpen && !uiState.touchLocked && sp.isLiveStream,
            sp.activeChannelId,
        )
        val channelNumberBuffer = keypad.display
        val noBackupMessage = stringResource(Res.string.err_no_backup_feed)

        LaunchedEffect(uiState.lastTapSeekLabel) {
            if (uiState.lastTapSeekLabel != null) {
                delay(900L)
                uiState.lastTapSeekLabel = null
            }
        }

        LaunchedEffect(gestureHud, gestureHudRequests) {
            for ((isBrightness, pct, level) in gestureHudRequests) {
                val res = if (isBrightness) Res.string.player_gesture_brightness else Res.string.player_gesture_volume
                gestureHud.show(getString(res, pct), level)
            }
        }

        LaunchedEffect(gestureHud) {
            while (true) {
                gestureHud.keepAlive.receive()
                while (awaitKeepAliveOrDelay(1_200L, gestureHud.keepAlive) != null) {
                    // Keep HUD visible while drag events continue arriving
                }
                gestureHud.clear()
            }
        }

        fun executeRemoteAction(action: RemoteKeyAction, defaultAction: RemoteKeyAction) {
            executePlayerRemoteAction(
                action = action,
                defaultAction = defaultAction,
                viewModel = viewModel,
                state = state,
                sp = sp,
                activeChannel = activeChannel,
                uiState = uiState,
                sessionState = sessionState,
                noBackupMessage = noBackupMessage,
                multiviewUnavailableToast = multiviewUnavailableToast,
            )
        }

        fun handleBackOrEscape() {
            handlePlayerBackOrEscape(
                viewModel = viewModel,
                state = state,
                sp = sp,
                keypad = keypad,
                uiState = uiState,
                sessionState = sessionState,
                isCasting = isCasting,
                showChannelDiag30sModal = showChannelDiag30sModal,
                showCatchupDiagnosticsModal = showCatchupDiagnosticsModal,
                visibleSkipSegmentId = visibleSkipSegmentId,
                onDismissSkipSegment = { dismissedSkipSegmentId = it },
            )
        }

        PlatformBackHandler(enabled = !state.isInPictureInPictureMode) {
            handleBackOrEscape()
        }

        val unlockControlsLabel = stringResource(Res.string.player_unlock_controls)
        val touchLockSemantics = if (uiState.touchLocked && !uiState.unlockButtonVisible) {
            Modifier.semantics {
                role = Role.Button
                contentDescription = unlockControlsLabel
                onClick(label = unlockControlsLabel) {
                    uiState.revealTouchUnlockButton()
                    true
                }
            }
        } else {
            Modifier
        }

        val notice: @Composable (Modifier) -> Unit = { modifier ->
            if (!isCasting && !state.isInPictureInPictureMode && !uiState.touchLocked && !hasModalOpen && !exclusiveOverlay) {
                PlayerPlaybackNotice(
                    state = state,
                    sp = sp,
                    uiState = uiState,
                    sessionState = sessionState,
                    progressState = progressState,
                    viewModel = viewModel,
                    focusRequesters = focusRequesters,
                    showUpNextCard = showUpNextCard,
                    localOsdInteractive = localOsdInteractive,
                    dismissedSkipSegmentId = dismissedSkipSegmentId,
                    onVisibleSkipSegmentChanged = { visibleSkipSegmentId = it },
                    modifier = modifier,
                )
            }
        }

        PlaybackFrame(
            state = state,
            slotsFlow = viewModel.playbackEngine.slots,
            isCasting = isCasting,
            onVideoBoundsChange = onVideoBoundsChange,
            onTabletopChanged = { tabletop ->
                uiState.isTabletopMode = tabletop
                if (tabletop) uiState.showOsd = true
            },
            showScrims = showTransport && !hasModalOpen,
            modifier = Modifier
                .fillMaxSize()
                .then(touchLockSemantics)
                .playerPreviewKeyEventHandler(
                    viewModel = viewModel,
                    state = state,
                    sp = sp,
                    flags = flags,
                    uiState = uiState,
                    sessionState = sessionState,
                    keypad = keypad,
                    scope = scope,
                    isCasting = isCasting,
                    hasModalOpen = hasModalOpen,
                    recoveryVisible = recoveryVisible,
                    showUpNextCard = showUpNextCard,
                    isSurfaceFocused = isSurfaceFocused,
                    spacePressArmed = spacePressArmed,
                    isRtl = isRtl,
                    liveRewindUnavailable = liveRewindUnavailable,
                    seekMinus15Label = seekMinus15Label,
                    seekPlus15Label = seekPlus15Label,
                    toggleFullscreen = toggleFullscreen,
                    desktopMuteToggle = desktopMuteToggle,
                    onExecuteRemoteAction = ::executeRemoteAction,
                    onHandleBackOrEscape = ::handleBackOrEscape,
                    onStepCoalescedSeek = ::stepCoalescedSeek,
                    onFlushCoalescedSeek = ::flushCoalescedSeek,
                )
                // Compose Desktop needs explicit directional traversal once an action owns focus.
                // Preview and child handlers retain first refusal for seeking and live channel keys.
                .desktopTvDpadFocusFallback(state.isTvDevice || showUpNextCard || exclusiveOverlay)
                .focusRequester(focusRequesters.surface)
                .onFocusChanged { isSurfaceFocused = it.isFocused }
                .focusable(
                    !state.isInPictureInPictureMode && !isCasting && (
                        (uiState.touchLocked && !uiState.unlockButtonVisible) ||
                            (!uiState.touchLocked && (!localOsdInteractive || sessionState.coalescedSeekTargetMs != null) &&
                                !hasModalOpen && !exclusiveOverlay && !showUpNextCard)
                        ),
                )
                .playerGestureSurface(
                    blockedByAction = exclusiveOverlay || showUpNextCard,
                    viewModel = viewModel,
                    state = state,
                    sp = sp,
                    flags = flags,
                    uiState = uiState,
                    sessionState = sessionState,
                    progressState = progressState,
                    gestureHudRequests = gestureHudRequests,
                    platformUi = platformUi,
                    playbackSessionKey = playbackSessionKey,
                    isCasting = isCasting,
                    isMobileTouch = isMobileTouch,
                    hasModalOpen = hasModalOpen,
                    seekMinus15Label = seekMinus15Label,
                    seekPlus15Label = seekPlus15Label,
                    toggleFullscreen = toggleFullscreen,
                ),
            videoBackdrop = {
                if (diagnosticsState.isRadioStation && activeChannel != null) {
                    PlayerRadioStationOverlay(
                        activeChannel = activeChannel,
                        currentProgramTitle = sp.currentProgramTitle,
                        subtitle = sp.subtitle,
                        isTvDevice = state.isTvDevice,
                        compact = state.isInPictureInPictureMode,
                        idle = uiState.dimIdleOverlays && !state.isInPictureInPictureMode,
                    )
                }
            },
            videoOverlays = {
                PlayerVideoOverlaysHost(
                    viewModel = viewModel,
                    state = state,
                    sp = sp,
                    activeChannel = activeChannel,
                    uiState = uiState,
                    sessionState = sessionState,
                    diagnosticsState = diagnosticsState,
                    gestureHud = gestureHud,
                    focusRequesters = focusRequesters,
                    playbackSessionKey = playbackSessionKey,
                    activeTimeZone = activeTimeZone,
                    activeLocale = activeLocale,
                    isRtl = isRtl,
                    isCasting = isCasting,
                    isMobileTouch = isMobileTouch,
                    hasModalOpen = hasModalOpen,
                    effectiveRecoveryVisible = effectiveRecoveryVisible,
                    showTransport = showTransport,
                    channelNumberBuffer = channelNumberBuffer,
                    trickplayImageLoader = trickplayImageLoader,
                    trickplayCacheScope = trickplayCacheScope,
                )
                if (uiState.isTabletopMode) {
                    // The controls occupy a different pane, so no transport
                    // height is subtracted from the video.
                    Box(Modifier.align(Alignment.BottomEnd)) {
                        notice(Modifier.padding(end = 24.dp, bottom = 28.dp))
                    }
                }
            },
        ) {
            if (state.isInPictureInPictureMode) return@PlaybackFrame
            if (uiState.touchLocked) {
                PlayerTouchLockOverlay(
                    unlockButtonVisible = uiState.unlockButtonVisible,
                    unlockFocusRequester = focusRequesters.unlock,
                    onUnlock = {
                        uiState.touchLocked = false
                        uiState.showOsd = true
                    },
                )
                return@PlaybackFrame
            }

            PlayerControlsHost(
                viewModel = viewModel,
                state = state,
                sp = sp,
                activeChannel = activeChannel,
                adjacentEpisodeCount = adjacentEpisodes.size,
                prevAdjacentEpisode = prevAdjacentEpisode,
                nextAdjacentEpisode = nextAdjacentEpisode,
                uiState = uiState,
                sessionState = sessionState,
                flags = flags,
                progressState = progressState,
                diagnosticsState = diagnosticsState,
                focusRequesters = focusRequesters,
                playbackSessionKey = playbackSessionKey,
                activeTimeZone = activeTimeZone,
                activeLocale = activeLocale,
                isRtl = isRtl,
                isCasting = isCasting,
                canForceOrientation = canForceOrientation,
                castUi = castUi,
                showCastPicker = showCastPicker,
                trickplayImageLoader = trickplayImageLoader,
                trickplayCacheScope = trickplayCacheScope,
                seekMinus15Label = seekMinus15Label,
                seekPlus15Label = seekPlus15Label,
                onStepCoalescedSeek = ::stepCoalescedSeek,
                onFlushCoalescedSeek = ::flushCoalescedSeek,
                onRotatePlayback = onRotatePlayback,
                onEnterPip = onEnterPip,
                showTransport = showTransport,
                notice = { if (!uiState.isTabletopMode) notice(it) },
            )

            PlayerModalDialogsHost(
                viewModel = viewModel,
                state = state,
                sp = sp,
                activeChannel = activeChannel,
                adjacentEpisodes = adjacentEpisodes,
                prevAdjacentEpisode = prevAdjacentEpisode,
                nextAdjacentEpisode = nextAdjacentEpisode,
                audioSyncState = audioSyncState,
                uiState = uiState,
                sessionState = sessionState,
                progressState = progressState,
                activeTimeZone = activeTimeZone,
                isRtl = isRtl,
                hasPreviousChannel = hasPreviousChannel,
                canShowGoBack = canShowGoBack,
                canShowStreamVariants = canShowStreamVariants,
                canShowChapters = canShowChapters,
                effectiveRecoveryVisible = effectiveRecoveryVisible,
                showCatchupDiagnosticsModal = showCatchupDiagnosticsModal,
                showChannelDiag30sModal = showChannelDiag30sModal,
                platformUi = platformUi,
                feedOfflineToast = feedOfflineToast,
                onRequestExternalPlayer = requestExternalPlayer,
            )
        }
    }
}
