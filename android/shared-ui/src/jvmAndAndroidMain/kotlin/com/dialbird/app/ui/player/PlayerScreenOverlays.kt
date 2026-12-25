package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.player_buffering_stream
import com.dialbird.shared.ui.generated.resources.player_channel_entry_banner
import com.dialbird.shared.ui.generated.resources.player_unlock_controls
import kotlinx.coroutines.delay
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
    progressState: PlayerProgressState,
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
    showUpNextCard: Boolean,
    localOsdInteractive: Boolean,
    channelNumberBuffer: String,
    trickplayImageLoader: ImageLoader?,
    trickplayCacheScope: String,
) {
    PlayerRadioStationOverlay(
        viewModel = viewModel,
        activeChannel = activeChannel,
        isCasting = isCasting,
        isLiveStream = sp.isLiveStream,
        errorMessage = sp.errorMessage,
        currentProgramTitle = sp.currentProgramTitle,
        subtitle = sp.subtitle,
        isTvDevice = state.isTvDevice,
    )
    val overlayDensity = LocalDensity.current
    val measuredBottomOsdDp = with(overlayDensity) { uiState.bottomOsdHeightPx.toDp() }
    val subBottomPadding = when {
        !isCasting && uiState.showOsd && !uiState.touchLocked && !state.isInPictureInPictureMode && !uiState.isTabletopMode ->
            24.dp + maxOf(88.dp, measuredBottomOsdDp + 8.dp)
        state.subUseMargins -> 6.dp
        else -> 24.dp
    }
    LiveSubtitleOverlayHost(
        viewModel = viewModel,
        captionStyle = state.captionStyle,
        isPaused = sp.isPaused,
        seekGeneration = sessionState.subtitleSeekGeneration,
        resetKey = playbackSessionKey,
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 32.dp, end = 32.dp, top = 24.dp, bottom = subBottomPadding),
    )

    if (!state.isInPictureInPictureMode) {
        val measuredTopOsdDp = with(overlayDensity) { uiState.topOsdHeightPx.toDp() }
        // Permanent Corner Clock (isolated leaf so 60s minute ticks never recompose PlayerScreen)
        if (!uiState.touchLocked && !uiState.showOsd && !hasModalOpen && state.showCornerClock) {
            PlayerCornerClock(
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                activeLocale = activeLocale,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(18.dp),
            )
        }

        // Plex-style 3.5s auto-fading Stream-Lock Format Badge Pop-up (isolated leaf)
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

        // Kodi-style non-obscuring compact top-edge Subtitle Sync bar
        AnimatedVisibility(
            visible = sessionState.showEdgeSubtitleSyncBar && !uiState.touchLocked && !hasModalOpen,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 16.dp, start = 16.dp, end = 16.dp),
        ) {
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
                Text(
                    text = "${LocaleFormatters.formatDuration(dragTargetMs, isRtl = isRtl)} ($signPrefix${stringResource(Res.string.common_seconds_short, deltaSec)})",
                    color = PlayerWhite,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Auto-Skip Segment Notification Banner
        PlayerAutoSkipBanner(
            segmentType = sessionState.autoSkipBannerSegmentType,
            visible = !uiState.touchLocked && !hasModalOpen,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = if (uiState.showOsd) 128.dp else 28.dp),
        )

        // Stats for Nerds translucent HUD (isolated leaf so 1s polling never recomposes PlayerScreen)
        if (!uiState.touchLocked && state.showStatsForNerds && !hasModalOpen) {
            val statsAlignment = if (!uiState.isTabletopMode && uiState.showOsd) Alignment.CenterStart else Alignment.TopStart
            PlayerStatsOverlayHost(
                viewModel = viewModel,
                diagnosticsState = diagnosticsState,
                sp = sp,
                pgsHdrBrightnessPercent = state.pgsHdrBrightnessPercent,
                useLibassForAss = state.useLibassForAss,
                modifier = Modifier
                    .align(statsAlignment)
                    .padding(
                        start = if (state.isTvDevice) 14.dp else 12.dp,
                        top = if (statsAlignment == Alignment.TopStart) 16.dp else 0.dp,
                    ),
            )
        }

        // Opt-in Play-Safe Live Score Alert Pill (never steals D-pad focus)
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

        PlayerUpNextCountdownCard(
            visible = showUpNextCard,
            isCatchup = sp.upNextIsCatchup,
            countdownSecFlow = viewModel.upNextCountdownSecFlow,
            nextTitle = sp.nextEpisodeTitle.ifBlank { sp.title },
            playNowFocus = focusRequesters.upNextPlay,
            onPlayNow = viewModel::confirmUpNextNow,
            onCancel = viewModel::cancelUpNextCountdown,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = if (uiState.showOsd) 128.dp else 28.dp),
        )

        PlayerSkipSegmentHost(
            sp = sp,
            jellyfinSkipMode = state.jellyfinSkipMode,
            progressState = progressState,
            viewModel = viewModel,
            touchLocked = uiState.touchLocked,
            hasModalOpen = hasModalOpen,
            isInPictureInPictureMode = state.isInPictureInPictureMode,
            effectiveRecoveryVisible = effectiveRecoveryVisible,
            showUpNextCard = showUpNextCard,
            showOsd = uiState.showOsd,
            isTvDevice = state.isTvDevice,
            localOsdInteractive = localOsdInteractive,
            restoreSurfaceFocus = focusRequesters.surface,
            onBumpOsdTimer = uiState::bumpOsdTimer,
            onSkipFocusChanged = { sessionState.isSkipSegmentFocused = it },
            onSeekPerformed = sessionState::markSubtitleSeekDiscontinuity,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = if (uiState.showOsd) 128.dp else 28.dp),
        )

        // Handheld Brightness / Volume swipe gesture HUD (isolated leaf — 0 root recompositions during 60–120fps drags)
        if (!uiState.touchLocked) {
            PlayerGestureHudOverlay(
                gestureHud = gestureHud,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp),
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
        // Error / Buffering / Stall Recovery Card (UI-P0-05: stays over video pane in Tabletop Mode)
        if (effectiveRecoveryVisible) {
            PlayerRecoveryCard(
                viewModel = viewModel,
                state = state,
                sp = sp,
                retryFocusRequester = focusRequesters.retry,
                onOpenRecoveryOptions = { uiState.showRecoveryOptions = true },
                modifier = Modifier.align(Alignment.Center),
            )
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
                    .padding(24.dp)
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

    // Top & Bottom OSD Controls
    if (!isCasting && uiState.showOsd && !uiState.showMiniGuide && !uiState.showRecentStrip) {
        DisposableEffect(Unit) {
            onDispose {
                uiState.topOsdHeightPx = 0
                uiState.bottomOsdHeightPx = 0
                uiState.controlsHeightPx = 0
            }
        }
        val isFavorite = sp.activeChannelId in state.favoriteChannelIds
        val activeEpgProgs = state.epgByChannelId[sp.activeChannelId].orEmpty()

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
            onHeightMeasured = { uiState.topOsdHeightPx = it },
            modifier = Modifier.align(Alignment.TopCenter),
        )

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
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
