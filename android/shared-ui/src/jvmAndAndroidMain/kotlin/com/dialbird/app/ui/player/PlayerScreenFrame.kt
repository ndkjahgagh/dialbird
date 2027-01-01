package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.MainUiState
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.rememberPlatformFoldingState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val ModernOsdScrim = Brush.verticalGradient(
    0f to CinemaGlassDarkPalette.overlayScrimStrong,
    .22f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.82f),
    .43f to Color.Transparent,
    .58f to Color.Transparent,
    .83f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.87f),
    1f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.98f),
)

private data class PlayerSlotVisualState(
    val channelId: String = "",
    val firstFrameRendered: Boolean = false,
    val displayAspectRatio: Float = 16f / 9f,
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
)

@Composable
internal fun PlayerProgressPollerLeaf(
    viewModel: DialbirdStore,
    sp: ActivePlaybackState,
    liveTimeshiftSec: Int,
    jellyfinSkipMode: JellyfinSkipSegmentMode,
    positiveSubtitleDelayActive: Boolean,
    showOsd: Boolean,
    isTabletopMode: Boolean,
    progressState: PlayerProgressState,
    onAutoSkipSegment: (MediaSegmentType) -> Unit,
    onSeekDiscontinuity: (Long) -> Unit,
) {
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    LaunchedEffect(sp.liveSeekableRangeMs, sp.confirmedPositionMs) {
        progressState.liveSeekableRangeMs = sp.liveSeekableRangeMs
        progressState.confirmedPositionMs = sp.confirmedPositionMs
    }
    val needsProgressPolling = (
        showOsd ||
            isTabletopMode ||
            shouldPollForSkipSegments(jellyfinSkipMode, sp.supportsSkipSegments, sp.activeMediaSegments.isNotEmpty()) ||
            positiveSubtitleDelayActive
        ) && (!sp.isLiveStream || liveTimeshiftSec > 0 || sp.isPaused)

    val pollKey = remember(
        progressState,
        playerPoolRevision,
        sp.activeChannelId,
        sp.activeEpisodeId,
        sp.isLiveStream,
        sp.isPaused,
        sp.playbackSpeed,
        liveTimeshiftSec,
        jellyfinSkipMode,
        sp.supportsSkipSegments,
        needsProgressPolling,
    ) {
        listOf(
            progressState,
            playerPoolRevision,
            sp.activeChannelId,
            sp.activeEpisodeId,
            sp.isLiveStream,
            sp.isPaused,
            sp.playbackSpeed,
            liveTimeshiftSec,
            jellyfinSkipMode,
            sp.supportsSkipSegments,
            needsProgressPolling,
        )
    }
    PlatformRepeatWhileStarted(key1 = pollKey) {
        if (!needsProgressPolling) {
            if (sp.isLiveStream && liveTimeshiftSec == 0 && !sp.isPaused) {
                progressState.liveBehindMs = 0L
            }
            return@PlatformRepeatWhileStarted
        }
        var lastPosMs = -1L
        var lastWallMs = 0L
        while (true) {
            val slotHandle = if (viewModel.playbackEngine.hasSlot(0)) viewModel.playbackEngine.acquireSlot(0) else null
            val currentPos = slotHandle?.currentPositionMs()
            if (currentPos != null) {
                val nowWallMs = PlatformSystemInfo.elapsedRealtimeMs()
                val safePos = viewModel.playerTitlePosition(currentPos.coerceAtLeast(0L))
                if (lastPosMs >= 0L && isSubtitleSeekDiscontinuity(
                        previousPosMs = lastPosMs,
                        currentPosMs = safePos,
                        elapsedWallMs = nowWallMs - lastWallMs,
                        playbackSpeed = sp.playbackSpeed,
                        isPaused = sp.isPaused,
                    )
                ) {
                    onSeekDiscontinuity(nowWallMs)
                }
                lastPosMs = safePos
                lastWallMs = nowWallMs
                progressState.positionMs = safePos
                progressState.durationMs = viewModel.playerTitleDuration(slotHandle.durationMs()?.takeIf { it > 0L } ?: 0L)
                val seekableRange = if (sp.isLiveStream) {
                    slotHandle.seekableRangeMs()?.takeIf { it.isValid }
                } else {
                    null
                }
                val confirmedPos = if (sp.isLiveStream) {
                    slotHandle.confirmedPositionMs()?.takeIf { it >= 0L }
                } else {
                    null
                }
                progressState.liveSeekableRangeMs = seekableRange
                progressState.confirmedPositionMs = confirmedPos
                val rawBehindMs = if (sp.isLiveStream && (liveTimeshiftSec > 0 || sp.isPaused)) {
                    viewModel.playback.getLiveBehindOffsetMs()
                } else {
                    0L
                }
                progressState.liveBehindMs = if (sp.isLiveStream && liveTimeshiftSec > 0) {
                    resolveLiveTimelineWindowMs(
                        liveTimeshiftSec = liveTimeshiftSec,
                        liveSeekableRangeMs = seekableRange,
                        confirmedPositionMs = confirmedPos,
                        fallbackLiveBehindMs = rawBehindMs,
                    ).behindLiveMs
                } else {
                    rawBehindMs
                }
                if (sp.supportsSkipSegments &&
                    jellyfinSkipMode == JellyfinSkipSegmentMode.AUTO_SKIP &&
                    !sp.isLiveStream
                ) {
                    val skippedSeg = viewModel.evaluateJellyfinAutoSkipAtPosition(safePos)
                    if (skippedSeg != null) {
                        onAutoSkipSegment(skippedSeg.type)
                    }
                }
            } else if (slotHandle != null && sp.isLiveStream) {
                // T04: Keep live seekable range and confirmed clock fresh even when currentPositionMs() is null.
                val seekableRange = slotHandle.seekableRangeMs()?.takeIf { it.isValid }
                val confirmedPos = slotHandle.confirmedPositionMs()?.takeIf { it >= 0L }
                progressState.liveSeekableRangeMs = seekableRange
                progressState.confirmedPositionMs = confirmedPos
                val rawBehindMs = if (liveTimeshiftSec > 0 || sp.isPaused) {
                    viewModel.playback.getLiveBehindOffsetMs()
                } else {
                    0L
                }
                progressState.liveBehindMs = if (liveTimeshiftSec > 0) {
                    resolveLiveTimelineWindowMs(
                        liveTimeshiftSec = liveTimeshiftSec,
                        liveSeekableRangeMs = seekableRange,
                        confirmedPositionMs = confirmedPos,
                        fallbackLiveBehindMs = rawBehindMs,
                    ).behindLiveMs
                } else {
                    rawBehindMs
                }
            }
            delay(500L)
        }
    }
}

private fun extractPlayerSlotVisualState(slots: Map<Int, PlayerSlotState>): PlayerSlotVisualState {
    val s = slots[0] ?: return PlayerSlotVisualState()
    return PlayerSlotVisualState(
        channelId = s.channelId,
        firstFrameRendered = s.firstFrameRendered,
        displayAspectRatio = s.displayAspectRatio,
        status = s.status,
    )
}

@Composable
private fun PlayerSlotBlackVeil(
    slotsFlow: StateFlow<Map<Int, PlayerSlotState>>,
    isCasting: Boolean,
    errorMessage: String?,
    activeChannelId: String,
    modifier: Modifier = Modifier,
) {
    // UI-PB-P1-1 + UI-07: Isolate slot-0 visual readiness and seed synchronously from slotsFlow.value
    // so promotion or recomposition never flashes a 1-frame black veil.
    val initialVisualState = remember(slotsFlow) {
        extractPlayerSlotVisualState(slotsFlow.value)
    }
    val visualState by remember(slotsFlow) {
        slotsFlow
            .map(::extractPlayerSlotVisualState)
            .distinctUntilChanged()
    }.collectAsStateMultiplatform(initial = initialVisualState)
    val showPicture = !isCasting && errorMessage == null && visualState.firstFrameRendered &&
        visualState.status != SlotPlaybackStatus.ERROR && visualState.channelId == activeChannelId
    if (!showPicture) {
        Box(modifier.background(Color.Black))
    }
}

@Composable
internal fun PlaybackFrame(
    state: MainUiState,
    slotsFlow: StateFlow<Map<Int, PlayerSlotState>>,
    isCasting: Boolean = false,
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit,
    showScrims: Boolean,
    modifier: Modifier = Modifier,
    onTabletopChanged: (Boolean) -> Unit = {},
    foldingStateOverride: PlatformFoldingState? = null,
    useFoldingOverride: Boolean = false,
    videoBackdrop: @Composable BoxScope.() -> Unit = {},
    videoOverlays: @Composable BoxScope.() -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    if (isCasting) {
        LaunchedEffect(Unit) {
            onVideoBoundsChange(null)
            onTabletopChanged(false)
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                // Consume the unhandled status, navigation, cutout and IME edges
                // once for all Cast surfaces, including the guide and recents.
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .then(modifier),
            content = content,
        )
        return
    }
    val sp = state.singlePlayer
    val platformFold = if (useFoldingOverride) foldingStateOverride else rememberPlatformFoldingState()
    val fold = platformFold?.takeIf { it.isHalfOpenedHorizontal }

    val latestAspectMode by rememberUpdatedState(sp.aspectMode)
    val latestOnVideoBoundsChange by rememberUpdatedState(onVideoBoundsChange)
    val stableBoundsCallback = remember { { bounds: VideoBoundsPx? -> latestOnVideoBoundsChange(bounds) } }
    val latestSlotsFlow by rememberUpdatedState(slotsFlow)
    val latestErrorMessage by rememberUpdatedState(sp.errorMessage)
    val latestActiveChannelId by rememberUpdatedState(sp.activeChannelId)

    // UI-PB-P1-14: Keep PlatformVideoSurface + black veil inside movableContentOf so foldable Tabletop
    // Mode transitions reparent the existing SurfaceView without tearing down or recreating the surface.
    val movableVideoSurface = remember {
        movableContentOf {
            Box(Modifier.fillMaxSize()) {
                PlatformVideoSurface(
                    slotId = 0,
                    aspectMode = latestAspectMode,
                    useTextureView = false,
                    isOverlaySurface = false,
                    onBoundsChanged = stableBoundsCallback,
                    modifier = Modifier.fillMaxSize(),
                )
                PlayerSlotBlackVeil(
                    slotsFlow = latestSlotsFlow,
                    isCasting = false,
                    errorMessage = latestErrorMessage,
                    activeChannelId = latestActiveChannelId,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val windowHeightPx = with(density) { maxHeight.roundToPx() }
        val tabletop = fold?.let {
            PlayQualityPolicies.computeTabletopSplitPx(
                windowHeightPx = windowHeightPx,
                hingeTopPx = it.boundsTop,
                hingeBottomPx = it.boundsBottom,
                isHalfOpenedHorizontal = true,
                isTvDevice = state.isTvDevice,
                isInPip = state.isInPictureInPictureMode,
            )
        }
        LaunchedEffect(tabletop != null) { onTabletopChanged(tabletop != null) }

        if (tabletop != null) {
            val videoHeightDp = with(density) { tabletop.videoHeightPx.toDp() }
            val hingeHeightDp = with(density) { tabletop.hingeHeightPx.toDp() }
            Column(Modifier.fillMaxSize().then(modifier)) {
                // UI-P0-05: Video overlays (captions, buffering, error recovery, clock, stats) stay over the top video pane.
                Box(Modifier.fillMaxWidth().height(videoHeightDp)) {
                    movableVideoSurface()
                    videoBackdrop()
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)),
                        content = videoOverlays,
                    )
                }
                if (hingeHeightDp > 0.dp) {
                    Spacer(Modifier.fillMaxWidth().height(hingeHeightDp))
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(CinemaGlassDarkPalette.overlayPanel.copy(alpha = 1f))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    content = content,
                )
            }
        } else {
            movableVideoSurface()
            videoBackdrop()
            if (showScrims) {
                Box(Modifier.matchParentSize().background(ModernOsdScrim))
            }
            val safeControls = when {
                state.isInPictureInPictureMode -> Modifier
                state.isTvDevice -> Modifier.padding(
                    horizontal = PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp,
                    vertical = PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp,
                )
                else -> Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
            }
            Box(safeControls.then(modifier)) {
                videoOverlays()
                content()
            }
        }
    }
}
