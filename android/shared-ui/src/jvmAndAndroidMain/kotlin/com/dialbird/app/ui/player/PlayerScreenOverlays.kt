package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.CastUiDelegate
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.player_buffering_stream
import com.dialbird.shared.ui.generated.resources.player_channel_entry_banner
import com.dialbird.shared.ui.generated.resources.player_stats_copied_toast
import com.dialbird.shared.ui.generated.resources.player_unlock_controls
import com.dialbird.shared.ui.generated.resources.player_waiting_previous_tuner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

@Composable
internal fun BoxScope.PlayerVideoOverlaysHost(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    activeChannel: ChannelEntity?,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    diagnosticsState: PlayerDiagnosticsState,
    gestureHud: PlayerGestureHudState,
    focusRequesters: PlayerFocusRequesters,
    playbackSessionKey: String,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    isRtl: Boolean,
    isCasting: Boolean,
    isMobileTouch: Boolean,
    hasModalOpen: Boolean,
    effectiveRecoveryVisible: Boolean,
    showTransport: Boolean,
    channelNumberBuffer: String,
    trickplayImageLoader: ImageLoader?,
    trickplayCacheScope: String,
) {
    val overlayDensity = LocalDensity.current
    val measuredBottomOsdDp = with(overlayDensity) { uiState.bottomOsdHeightPx.toDp() }
    val subtitlePadding = when {
        state.isInPictureInPictureMode -> 4.dp
        state.isTvDevice || !isMobileTouch -> 8.dp
        else -> 24.dp
    }
    val subBottomPadding = when {
        state.isInPictureInPictureMode -> subtitlePadding
        showTransport && !uiState.isTabletopMode ->
            subtitlePadding + maxOf(88.dp, measuredBottomOsdDp + 8.dp)
        state.subUseMargins -> 6.dp
        else -> subtitlePadding
    }
    LiveSubtitleOverlayHost(
        viewModel = viewModel,
        captionStyle = state.captionStyle,
        isPaused = sp.isPaused,
        seekGeneration = sessionState.subtitleSeekGeneration,
        resetKey = playbackSessionKey,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = if (isMobileTouch && !state.isInPictureInPictureMode) 32.dp else subtitlePadding)
            .padding(top = subtitlePadding, bottom = subBottomPadding),
    )

    if (!state.isInPictureInPictureMode) {
        // These actions own focus and the video pane until dismissed. Do not
        // keep an outgoing animated button alive above the restored controls.
        if (effectiveRecoveryVisible) {
            PlayerRecoveryCard(
                viewModel = viewModel,
                state = state,
                sp = sp,
                retryFocusRequester = focusRequesters.retry,
                onOpenRecoveryOptions = { uiState.showRecoveryOptions = true },
                modifier = Modifier.align(Alignment.Center),
            )
            return
        }
        if (sessionState.showEdgeSubtitleSyncBar && !uiState.touchLocked && !hasModalOpen) {
            Box(Modifier.align(Alignment.TopCenter).padding(16.dp)) {
                EdgeSubtitleSyncBar(
                    offsetMs = state.captionStyle.offsetMs,
                    onAdjustOffset = { nextOffsetMs ->
                        viewModel.setVodCaptionOffsetMs(nextOffsetMs)
                        uiState.bumpOsdTimer()
                    },
                    onDismiss = { sessionState.showEdgeSubtitleSyncBar = false },
                    resetFocusRequester = focusRequesters.edgeSubtitleSync,
                    autoFocusOnShow = !isMobileTouch,
                )
            }
            return
        }

        val measuredTopOsdDp = with(overlayDensity) { uiState.topOsdHeightPx.toDp() }
        // Permanent Corner Clock (isolated leaf so 60s minute ticks never recompose PlayerScreen)
        if (!uiState.touchLocked && !uiState.showOsd && !hasModalOpen && state.showCornerClock && channelNumberBuffer.isEmpty()) {
            PlayerCornerClock(
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                activeLocale = activeLocale,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .alpha(if (uiState.dimIdleOverlays) 0.40f else 1f)
                    .padding(18.dp),
            )
        }

        // A normal timeout still fades. A replacement owns the corner on its first frame.
        if (state.activeScoreAlert == null && channelNumberBuffer.isEmpty()) {
            PlayerStreamLockPopupHost(
                diagnosticsState = diagnosticsState,
                showFormatBadges = state.showFormatBadges,
                showStatsForNerds = state.showStatsForNerds,
                touchLocked = uiState.touchLocked,
                hasModalOpen = hasModalOpen,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(
                        top = when {
                            uiState.showOsd && !uiState.isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
                            !uiState.touchLocked && !uiState.showOsd && !hasModalOpen && state.showCornerClock -> 58.dp
                            else -> 18.dp
                        },
                        end = 18.dp,
                    ),
            )
        }

        // Horizontal drag seek preview with Trickplay sprite thumbnail (mobile touch)
        val dragTargetMs = sessionState.horizontalSeekPreviewMs
        if (dragTargetMs != null && !uiState.touchLocked && !hasModalOpen) {
            val trickSpec = if (sp.isJellyfinPlayback && sp.jellyfinTrickplay != null) {
                viewModel.buildActiveJellyfinTrickplayTileSpec(dragTargetMs)
            } else if (sp.isPlexPlayback) {
                viewModel.buildActivePlexSeekPreview(dragTargetMs)
            } else {
                null
            }
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayPanel)
                    .border(1.dp, PlayerAccent, PlayerHudCardShape)
                    .padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (trickSpec != null && trickplayImageLoader != null) {
                    JellyfinTrickplayTilePreview(
                        tileSpec = trickSpec,
                        imageLoader = trickplayImageLoader,
                        sessionCacheScope = trickplayCacheScope,
                    )
                }
                val signPrefix = if (sessionState.horizontalSeekDeltaMs >= 0L) "+" else "-"
                val deltaSec = abs(sessionState.horizontalSeekDeltaMs / 1000L).toInt()
                val delta = LocaleFormatters.isolateLtr(signPrefix + stringResource(Res.string.common_seconds_short, deltaSec), isRtl)
                Text(
                    text = "${LocaleFormatters.formatDuration(dragTargetMs, isRtl = isRtl)} ($delta)",
                    color = PlayerWhite,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Stats for Nerds translucent HUD (isolated leaf so 1s polling never recomposes PlayerScreen)
        if (!uiState.touchLocked && state.showStatsForNerds && !hasModalOpen) {
            val reserveBars = showTransport && !uiState.isTabletopMode
            val platformUi = LocalDialbirdPlatformUi.current
            val copiedToast = stringResource(Res.string.player_stats_copied_toast)
            PlayerStatsOverlayHost(
                diagnosticsState = diagnosticsState,
                sp = sp,
                pgsHdrBrightnessPercent = state.pgsHdrBrightnessPercent,
                useLibassForAss = state.useLibassForAss,
                playbackDiagnosticsFlow = viewModel.playbackDiagnosticsFlow,
                onCopyRedactedDetails = {
                    val redacted = viewModel.buildRedactedPlaybackDetailsText()
                    if (platformUi.copyToClipboard("Dialbird playback diagnostics", redacted, sensitive = false)) {
                        viewModel.showToast(copiedToast)
                    } else {
                        platformUi.copyPlaybackDetails(viewModel)
                    }
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .alpha(if (uiState.dimIdleOverlays) 0.40f else 1f)
                    .padding(
                        start = if (state.isTvDevice) 14.dp else 12.dp,
                        top = if (reserveBars) measuredTopOsdDp + 4.dp else 16.dp,
                        bottom = if (reserveBars) measuredBottomOsdDp + 4.dp else 0.dp,
                    ),
            )
        }

        if (channelNumberBuffer.isEmpty()) {
            PlayerScoreAlertPill(
                state = state,
                touchLocked = uiState.touchLocked,
                showOsd = uiState.showOsd,
                isTabletopMode = uiState.isTabletopMode,
                hasModalOpen = hasModalOpen,
                channelNumberBuffer = channelNumberBuffer,
                topOsdHeightPx = uiState.topOsdHeightPx,
                bottomOsdHeightPx = uiState.bottomOsdHeightPx,
                controlsHeightPx = uiState.controlsHeightPx,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }

        // Handheld Brightness / Volume swipe gesture HUD (isolated leaf — 0 root recompositions during 60–120fps drags)
        if (!uiState.touchLocked) {
            PlayerGestureHudOverlay(
                gestureHud = gestureHud,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = if (showTransport && !uiState.isTabletopMode) measuredTopOsdDp + 8.dp else 24.dp),
            )
        }

        // Spin-delay (250 ms) prevents jarring 1-frame buffering flashes on fast channel zaps.
        var showBufferingPill by remember(playbackSessionKey) { mutableStateOf(false) }
        LaunchedEffect(playbackSessionKey, sp.isBuffering, sp.isPaused) {
            if (sp.isBuffering && !sp.isPaused) {
                delay(250L)
                showBufferingPill = true
            } else {
                showBufferingPill = false
            }
        }
        // T03: Subtle indicator while waiting for the previous Jellyfin live tuner session to release.
        if (state.waitingForPreviousTuner && !isCasting) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayScrim)
                    .border(1.dp, PlayerAccent.copy(alpha = 0.6f), PlayerHudCardShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerBufferingArc(tint = PlayerAccent)
                Text(
                    text = stringResource(Res.string.player_waiting_previous_tuner),
                    color = PlayerAccent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        } else if (showBufferingPill && sp.isBuffering && !sp.isPaused) {
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayScrim)
                    .border(1.dp, PlayerBorderSubtle, PlayerHudCardShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerBufferingArc(tint = PlayerAccent)
                Text(stringResource(Res.string.player_buffering_stream), color = PlayerAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        } else if (uiState.lastTapSeekLabel != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayPanel)
                    .border(1.dp, PlayerAccent, PlayerHudCardShape)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text(uiState.lastTapSeekLabel.orEmpty(), color = PlayerWhite, style = TabularTextStyle, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Numeric channel entry banner on top right
        if (channelNumberBuffer.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = if (showTransport && !uiState.isTabletopMode) measuredTopOsdDp + 8.dp else 24.dp, end = 24.dp)
                    .clip(PlayerHudCardShape)
                    .background(CinemaGlassDarkPalette.overlayPanel)
                    .border(2.dp, PlayerAccent, PlayerHudCardShape)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(stringResource(Res.string.player_channel_entry_banner, channelNumberBuffer), color = PlayerAccent, style = TabularTextStyle, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
internal fun BoxScope.PlayerTouchLockOverlay(
    unlockButtonVisible: Boolean,
    unlockFocusRequester: FocusRequester,
    onUnlock: () -> Unit,
) {
    if (unlockButtonVisible) {
        Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            DialbirdActionPill(
                label = stringResource(Res.string.player_unlock_controls),
                focusRequester = unlockFocusRequester,
                onClick = onUnlock,
            )
        }
    }
}

/**
 * Measure the notice and transport together. On short screens the notice
 * scrolls before it can consume the entire transport. The header uses only
 * the remaining space.
 */
@Composable
internal fun PlayerTransportStack(
    showTransport: Boolean,
    notice: @Composable (Modifier) -> Unit,
    header: @Composable () -> Unit,
    transport: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val noticeMaxHeight = if (showTransport) maxHeight * 0.6f else maxHeight
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                if (showTransport) header()
            }
            Box(Modifier.fillMaxWidth().heightIn(max = noticeMaxHeight), contentAlignment = Alignment.BottomEnd) {
                notice(Modifier.padding(end = 24.dp, bottom = if (showTransport) 4.dp else 28.dp))
            }
            if (showTransport) transport()
        }
    }
}

@Composable
internal fun BoxScope.PlayerControlsHost(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    activeChannel: ChannelEntity?,
    adjacentEpisodeCount: Int,
    prevAdjacentEpisode: ActiveSeriesEpisodeOption?,
    nextAdjacentEpisode: ActiveSeriesEpisodeOption?,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    flags: PlayerInteractionFlags,
    progressState: PlayerProgressState,
    diagnosticsState: PlayerDiagnosticsState,
    focusRequesters: PlayerFocusRequesters,
    playbackSessionKey: String,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    isRtl: Boolean,
    isCasting: Boolean,
    canForceOrientation: Boolean,
    castUi: CastUiDelegate?,
    showCastPicker: (() -> Unit)?,
    trickplayImageLoader: ImageLoader?,
    trickplayCacheScope: String,
    seekMinus15Label: String,
    seekPlus15Label: String,
    onStepCoalescedSeek: (deltaMs: Long, isRepeat: Boolean) -> Unit,
    onFlushCoalescedSeek: () -> Unit,
    onRotatePlayback: () -> Unit,
    onEnterPip: () -> Unit,
    showTransport: Boolean,
    notice: @Composable (Modifier) -> Unit,
) {
    // The TV guide drawer shares channel data and filters with the handheld mini-guide.
    if (uiState.showMiniGuide) {
        PlayerMiniGuide(
            viewModel = viewModel,
            previewOwner = state.activeProfile.id to state.effectiveParentRules,
            visibleChannels = state.visibleChannels,
            unhealthyChannelIds = state.unhealthyChannelIds,
            showUnhealthyFeeds = state.showUnhealthyFeeds,
            useSideDrawer = state.isTvDevice,
            favoriteIds = state.favoriteChannelIds,
            buckets = state.buckets,
            activeChannelId = sp.activeChannelId,
            epgByChannelId = state.epgByChannelId,
            epgSummaryEpochSec = state.epgSummaryEpochSec,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            onSelectChannel = { ch ->
                uiState.showMiniGuide = false
                if (ch.channelId != sp.activeChannelId) viewModel.openChannelInSinglePlayer(ch)
            },
            onDismiss = { uiState.showMiniGuide = false },
        )
    }

    // Recent History Quick Strip (U-H2 + UI-PB-P2-1: off-thread channel lookup)
    if (uiState.showRecentStrip) {
        PlayerRecentChannelsStrip(
            recentChannelIds = state.recentChannelIds,
            visibleChannels = state.visibleChannels,
            activeChannelId = sp.activeChannelId,
            epgByChannelId = state.epgByChannelId,
            epgSummaryEpochSec = state.epgSummaryEpochSec,
            onSelectChannel = { ch ->
                uiState.showRecentStrip = false
                viewModel.openChannelInSinglePlayer(ch)
            },
            onDismiss = { uiState.showRecentStrip = false },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    // Cast Remote Surface (Handheld only, when connected to Chromecast)
    if (isCasting && !uiState.showMiniGuide && !uiState.showRecentStrip && castUi != null) {
        castUi.RemotePlayerOverlay(
            store = viewModel,
            channelTitle = sp.title,
            channelSubtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
            logoUrl = activeChannel?.logoUrl.orEmpty(),
            isLive = sp.isLiveStream,
            hasFeedOptions = sp.feedOptions.size > 1,
            feedOptionsCount = sp.feedOptions.size,
            onOpenRoutePicker = { showCastPicker?.invoke() },
            onOpenMiniGuide = { uiState.showMiniGuide = true },
            onOpenRecents = { uiState.showRecentStrip = true },
            onOpenBroadcastPicker = { uiState.showBroadcastPicker = true },
            onOpenSleepTimer = { uiState.showSleepTimerModal = true },
            onCloseToMiniController = { viewModel.closeSinglePlayer() },
        )
    }

    if (isCasting || uiState.showMiniGuide || uiState.showRecentStrip) return

    if (showTransport) {
        DisposableEffect(Unit) {
            onDispose {
                uiState.topOsdHeightPx = 0
                uiState.bottomOsdHeightPx = 0
                uiState.controlsHeightPx = 0
            }
        }
    }
    val isFavorite = sp.activeChannelId in state.favoriteChannelIds
    val activeEpgProgs = state.epgByChannelId[sp.activeChannelId].orEmpty()
    PlayerTransportStack(
        showTransport = showTransport,
        notice = notice,
        header = {
            PlayerTopOsdHeader(
                viewModel = viewModel,
                state = state,
                sp = sp,
                activeChannel = activeChannel,
                activeEpgProgs = activeEpgProgs,
                progressState = progressState,
                diagnosticsState = diagnosticsState,
                activeTimeZone = activeTimeZone,
                activeLocale = activeLocale,
                isRtl = isRtl,
                castUi = castUi,
                showCastPicker = showCastPicker,
                onBumpOsdTimer = uiState::bumpOsdTimer,
                onHeightMeasured = { if (uiState.topOsdHeightPx != it) uiState.topOsdHeightPx = it },
                modifier = Modifier.alpha(if (uiState.dimIdleOverlays) 0.45f else 1f),
            )
        },
    ) {
        val unavailableSubtitleNote by remember(viewModel) {
            viewModel.playbackDiagnosticsFlow
                .map { it.routeSummary?.unavailableSubtitleNote.orEmpty() }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = "")
        PlayerBottomOsdBar(
            viewModel = viewModel,
            state = state,
            sp = sp,
            playbackSessionKey = playbackSessionKey,
            activeChannel = activeChannel,
            activeEpgProgs = activeEpgProgs,
            isFavorite = isFavorite,
            prevAdjacentEpisode = prevAdjacentEpisode,
            nextAdjacentEpisode = nextAdjacentEpisode,
            adjacentEpisodeCount = adjacentEpisodeCount,
            progressState = progressState,
            isRtl = isRtl,
            canForceOrientation = canForceOrientation,
            seekMinus15Label = seekMinus15Label,
            seekPlus15Label = seekPlus15Label,
            trickplayImageLoader = trickplayImageLoader,
            trickplayCacheScope = trickplayCacheScope,
            tvTimelineFocusRequester = focusRequesters.tvTimeline,
            playPauseFocusRequester = focusRequesters.playPause,
            osdMiniGuideFocus = focusRequesters.osdMiniGuide,
            osdRecordFocus = focusRequesters.osdRecord,
            osdBroadcastsFocus = focusRequesters.osdBroadcasts,
            osdAudioFocus = focusRequesters.osdAudio,
            osdCaptionsFocus = focusRequesters.osdCaptions,
            osdOptionsFocus = focusRequesters.osdOptions,
            osdGoBackFocus = focusRequesters.osdGoBack,
            osdEpisodesFocus = focusRequesters.osdEpisodes,
            osdVariantsFocus = focusRequesters.osdVariants,
            osdChaptersFocus = focusRequesters.osdChapters,
            onBumpOsdTimer = uiState::bumpOsdTimer,
            onRememberFocusTarget = { flags.lastOsdFocusTarget = it },
            unavailableSubtitleNote = unavailableSubtitleNote,
            modifier = Modifier.alpha(if (uiState.dimIdleOverlays) 0.45f else 1f),
            moreControlsExpanded = uiState.moreControlsExpanded,
            onToggleMore = { uiState.moreControlsExpanded = !uiState.moreControlsExpanded },
            onSeekTo = { targetMs ->
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.seekToSinglePlayer(targetMs)
                uiState.bumpOsdTimer()
            },
            onSeekRelative = { deltaMs, label ->
                uiState.bumpOsdTimer()
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.seekRelativeSinglePlayer(deltaMs)
                if (label != null) {
                    uiState.lastTapSeekLabel = label
                }
            },
            coalescedSeekTargetMs = sessionState.coalescedSeekTargetMs,
            onCoalescedSeekStep = onStepCoalescedSeek,
            onCoalescedSeekFlush = onFlushCoalescedSeek,
            onJumpToLive = {
                uiState.bumpOsdTimer()
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.jumpToLiveEdgeSinglePlayer()
            },
            onStartOver = {
                uiState.bumpOsdTimer()
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.startOverCurrentProgram()
            },
            onOpenGoBackTo = { uiState.showGoBackToModal = true },
            onOpenMiniGuide = { uiState.showMiniGuide = true },
            onOpenRecordDialog = { sessionState.showRecord = true },
            onOpenBroadcastPicker = { uiState.showBroadcastPicker = true },
            onOpenEpisodeSwitcher = { uiState.showEpisodeSwitcher = true },
            onOpenStreamVariants = { uiState.showStreamVariants = true },
            onOpenChapters = { uiState.showChaptersSheet = true },
            onOpenAudioTracks = {
                viewModel.refreshTrackOptions(0)
                uiState.trackPickerMode = TrackPickerMode.AUDIO
            },
            onOpenCaptionsTracks = {
                viewModel.refreshTrackOptions(0)
                uiState.trackPickerMode = TrackPickerMode.CAPTIONS
            },
            onOpenOptions = { uiState.showTuningModal = true },
            onRotatePlayback = onRotatePlayback,
            onLockControls = {
                uiState.touchLocked = true
                uiState.showOsd = false
            },
            onEnterPip = onEnterPip,
            onBoundsMeasured = { bottomPx, parentPx ->
                uiState.bottomOsdHeightPx = bottomPx
                uiState.controlsHeightPx = parentPx
            },
        )
    }
}
