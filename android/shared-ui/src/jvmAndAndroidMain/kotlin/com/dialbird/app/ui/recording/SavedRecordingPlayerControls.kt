package com.dialbird.app.ui.recording

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.TrackType
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.player.TvFocusableScrubBar
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs
import org.jetbrains.compose.resources.stringResource

private val RECORDING_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val SavedPlayerTopScrim = Brush.verticalGradient(
    listOf(
        CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.92f),
        CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.74f),
        Color.Transparent,
    ),
)
private val SavedPlayerBottomScrim = Brush.verticalGradient(
    listOf(
        Color.Transparent,
        CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.73f),
        CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.93f),
    ),
)

@Immutable
private data class SavedPlayerTransportButtonState(
    val playWhenReady: Boolean = false,
    val currentPartIndex: Int = 0,
    val canRestartCurrentPart: Boolean = false,
)

@Immutable
private data class SavedPlayerTimelineSnapshot(
    val currentPartIndex: Int = 0,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val partDurationsMs: List<Long> = emptyList(),
)

private fun Modifier.bumpOsdOnTouch(osdKeepAlive: Channel<Unit>): Modifier =
    pointerInput(osdKeepAlive) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press || event.type == PointerEventType.Move) {
                    osdKeepAlive.trySend(Unit)
                }
            }
        }
    }

@Composable
internal fun SavedPlayerOpeningOverlay(overlayTextColor: Color) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(color = DialbirdAccentText)
            Text(
                stringResource(Res.string.recordings_opening),
                color = overlayTextColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
internal fun SavedPlayerUnavailableOverlay(
    isTvDevice: Boolean,
    onClose: () -> Unit,
) {
    // UI-P0-10: Solid dark backdrop + safe/overscan padding + initial TV focus on Close.
    val unavailableBackFocus = remember { FocusRequester() }
    LaunchedEffect(isTvDevice) {
        if (isTvDevice) {
            delay(40L)
            runCatching { unavailableBackFocus.requestFocus() }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val safeX = if (isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 20.dp
        val safeY = if (isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 20.dp
        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = safeX, vertical = safeY)) {
            DialbirdInfoCard(
                title = stringResource(Res.string.recordings_unavailable_title),
                body = stringResource(Res.string.recordings_unavailable_body),
                actionLabel = stringResource(Res.string.common_back),
                onAction = onClose,
                actionFocusRequester = unavailableBackFocus,
            )
        }
    }
}

@Composable
internal fun SavedPlayerDecodeErrorOverlay(
    tvSafeX: Dp,
    tvSafeY: Dp,
    errorBackFocus: FocusRequester,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = maxOf(24.dp, tvSafeX), vertical = maxOf(24.dp, tvSafeY))
            .widthIn(max = 560.dp),
    ) {
        DialbirdInfoCard(
            title = stringResource(Res.string.recordings_decode_error_title),
            body = stringResource(Res.string.recordings_decode_error_body),
            actionLabel = stringResource(Res.string.common_back),
            onAction = onClose,
            actionFocusRequester = errorBackFocus,
        )
    }
}

@Composable
internal fun SavedPlayerSkipAdOverlay(
    showControls: Boolean,
    tvSafeX: Dp,
    tvSafeY: Dp,
    skipAdFocus: FocusRequester,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The enclosing column measures the transport before placing this button.
    val skipBottomOffset = if (showControls) 0.dp else 36.dp
    Box(
        modifier = modifier
            .windowInsetsPadding(if (showControls) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal) else WindowInsets.safeDrawing)
            .padding(end = 24.dp + tvSafeX, bottom = if (showControls) 0.dp else skipBottomOffset + tvSafeY),
    ) {
        DialbirdActionPill(
            label = stringResource(Res.string.recordings_skip_commercial_btn),
            selected = true,
            accentTint = DialbirdGold,
            focusRequester = skipAdFocus,
            onClick = onSkip,
        )
    }
}

@Composable
internal fun SavedPlayerAdSkippedBanner(
    tvSafeX: Dp,
    tvSafeY: Dp,
    modifier: Modifier = Modifier,
) {
    val adSkippedMsg = stringResource(Res.string.recordings_ad_skipped)
    Box(
        modifier = modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(top = maxOf(16.dp, tvSafeY), start = 24.dp + tvSafeX, end = 24.dp + tvSafeX)
            .clip(RoundedCornerShape(50))
            .background(DialbirdObsidian.copy(alpha = 0.92f))
            .border(1.dp, DialbirdGold.copy(alpha = 0.7f), RoundedCornerShape(50))
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = adSkippedMsg,
            color = DialbirdGold,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
internal fun SavedPlayerBufferingIndicator(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
) {
    val bufferingFlow = remember(player) {
        player.state
            .map { it.playWhenReady && it.isBuffering && !it.hasError }
            .distinctUntilChanged()
    }
    val shouldBuffer by bufferingFlow.collectAsStateMultiplatform(
        initial = remember(player) {
            val s = player.state.value
            s.playWhenReady && s.isBuffering && !s.hasError
        },
    )
    var showSpinner by remember(player) { mutableStateOf(false) }
    LaunchedEffect(shouldBuffer) {
        if (shouldBuffer) {
            delay(250L)
            showSpinner = true
        } else {
            showSpinner = false
        }
    }
    if (showSpinner) {
        val bufferingDesc = stringResource(Res.string.recordings_buffering)
        CircularProgressIndicator(
            color = DialbirdAccentText,
            modifier = modifier.semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = bufferingDesc
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SavedPlayerTopBar(
    item: Recording,
    player: PlatformSavedRecordingPlayer,
    onEnterPip: (() -> Unit)?,
    trackMenu: TrackType?,
    onTrackMenuChange: (TrackType?) -> Unit,
    isTvDevice: Boolean,
    commercialJumpSec: Int,
    playbackSpeed: Float,
    showSpeedPicker: Boolean,
    speedToggleFocus: FocusRequester,
    tvSafeX: Dp,
    tvSafeY: Dp,
    osdKeepAlive: Channel<Unit>,
    modifier: Modifier = Modifier,
    onFocusChanged: (Boolean) -> Unit,
    onClose: () -> Unit,
    onStartOver: () -> Unit,
    onAdJump: (Int) -> Unit,
    onToggleSpeedPicker: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
) {
    val tracks by player.tracks.collectAsStateMultiplatform()
    val audioFocus = remember { FocusRequester() }
    val subtitleFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    RestoreFocusOnOverlayDismiss(
        trackMenu == TrackType.AUDIO, audioFocus, enabled = isTvDevice, fallbackTarget = speedToggleFocus,
    )
    RestoreFocusOnOverlayDismiss(
        trackMenu == TrackType.TEXT, subtitleFocus, enabled = isTvDevice, fallbackTarget = speedToggleFocus,
    )
    val overlayFg = LocalDialbirdColors.current.overlayText
    val overlayMuted = LocalDialbirdColors.current.overlayTextMuted
    Column(
        modifier
            .fillMaxWidth()
            .background(SavedPlayerTopScrim)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .padding(start = tvSafeX, end = tvSafeX, top = tvSafeY)
            .bumpOsdOnTouch(osdKeepAlive)
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .focusGroup()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // UI-P0-10: Keep title + Close pinned on row 1, action pills scrollable on row 2 so Close never clips.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = item.title,
                    color = overlayFg,
                    fontSize = if (isTvDevice) 17.sp else 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.channelTitle.isNotBlank() && !item.channelTitle.equals(item.title, ignoreCase = true)) {
                    Text(
                        text = item.channelTitle,
                        color = overlayMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (item.status == Recording.ACTIVE) {
                    DialbirdMetadataTag(stringResource(Res.string.recordings_badge_chase_play), tint = DialbirdLiveGreen)
                }
            }
            DialbirdActionPill(stringResource(Res.string.common_close), onClick = onClose)
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(stringResource(Res.string.player_start_over), onClick = onStartOver)
            val jumpLabel = if (commercialJumpSec < 60) {
                stringResource(Res.string.recordings_ad_jump_sec, commercialJumpSec)
            } else {
                stringResource(Res.string.recordings_ad_jump_min, commercialJumpSec / 60)
            }
            DialbirdActionPill(
                label = jumpLabel,
                accentTint = DialbirdGold,
                onClick = { onAdJump(commercialJumpSec) },
            )
            DialbirdActionPill(
                label = formatSpeedLabel(playbackSpeed),
                selected = playbackSpeed != 1.0f || showSpeedPicker,
                accentTint = DialbirdGold,
                focusRequester = speedToggleFocus,
                onClick = onToggleSpeedPicker,
            )
            if (tracks.audio.size > 1) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_audio),
                    selected = trackMenu == TrackType.AUDIO,
                    focusRequester = audioFocus,
                ) { onTrackMenuChange(if (trackMenu == TrackType.AUDIO) null else TrackType.AUDIO) }
            }
            if (tracks.subtitles.isNotEmpty()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_captions),
                    selected = trackMenu == TrackType.TEXT,
                    focusRequester = subtitleFocus,
                ) { onTrackMenuChange(if (trackMenu == TrackType.TEXT) null else TrackType.TEXT) }
            }
            if (onEnterPip != null) {
                DialbirdActionPill(stringResource(Res.string.player_pip), onClick = onEnterPip)
            }
        }
        if (trackMenu != null) {
            val options = if (trackMenu == TrackType.AUDIO) tracks.audio else tracks.subtitles
            val selectedIndex = options.indexOfFirst { it.isSelected }.let {
                if (it < 0 && trackMenu == TrackType.AUDIO) 0 else it
            }
            val available = if (trackMenu == TrackType.AUDIO) options.size > 1 else options.isNotEmpty()
            LaunchedEffect(trackMenu, available, isTvDevice) {
                if (!available) {
                    onTrackMenuChange(null)
                } else if (isTvDevice) {
                    withFrameNanos { }
                    menuFocus.requestFocusSafely()
                }
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (trackMenu == TrackType.TEXT) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_captions_off_disable),
                        selected = selectedIndex < 0,
                        focusRequester = if (selectedIndex < 0) menuFocus else null,
                        selectable = true,
                    ) {
                        player.selectTrack(TrackType.TEXT, null)
                        onTrackMenuChange(null)
                    }
                }
                options.forEachIndexed { index, track ->
                    DialbirdActionPill(
                        label = track.label,
                        selected = track.isSelected,
                        selectable = true,
                        focusRequester = if (index == selectedIndex) menuFocus else null,
                    ) {
                        player.selectTrack(trackMenu, track)
                        onTrackMenuChange(null)
                    }
                }
            }
        } else if (showSpeedPicker) {
            LaunchedEffect(isTvDevice) {
                if (isTvDevice) {
                    withFrameNanos { }
                    menuFocus.requestFocusSafely()
                }
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RECORDING_SPEED_OPTIONS.forEach { sp ->
                    DialbirdActionPill(
                        label = formatSpeedLabel(sp),
                        selected = playbackSpeed == sp,
                        selectable = true,
                        focusRequester = if (playbackSpeed == sp) menuFocus else null,
                        accentTint = DialbirdGold,
                    ) {
                        onSelectSpeed(sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingPartGlyph(next: Boolean, tint: Color) {
    Canvas(Modifier.size(20.dp)) {
        fun x(fraction: Float) = size.width * if (next) fraction else 1f - fraction
        val triangle = Path().apply {
            moveTo(x(0.16f), size.height * 0.16f)
            lineTo(x(0.68f), size.height * 0.5f)
            lineTo(x(0.16f), size.height * 0.84f)
            close()
        }
        drawPath(triangle, color = tint)
        drawLine(tint, Offset(x(0.8f), size.height * 0.16f), Offset(x(0.8f), size.height * 0.84f), 2.dp.toPx())
    }
}

@Composable
internal fun SavedPlayerTransportBar(
    player: PlatformSavedRecordingPlayer,
    sessionKey: Any,
    multipartTimeline: MultipartTimeline,
    probedStarts: State<List<Long?>>,
    adMarkers: List<AdBreakMarker>,
    trackedPartCount: Int,
    isTvDevice: Boolean,
    isRtl: Boolean,
    playbackPalette: DialbirdPalette,
    playPauseFocus: FocusRequester,
    tvTimelineFocusRequester: FocusRequester,
    coalescedSeekTargetCumMs: Long?,
    tvSafeX: Dp,
    tvSafeY: Dp,
    osdKeepAlive: Channel<Unit>,
    modifier: Modifier = Modifier,
    onFocusChanged: (Boolean) -> Unit,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekToCumulativeMs: (Long) -> Boolean,
    onSeekRelativeCumulativeMs: (Long) -> Unit,
    onCoalescedSeekStep: (deltaMs: Long, isRepeat: Boolean) -> Unit,
    onCoalescedSeekFlush: () -> Unit,
    onSeekToPartStart: (Int) -> Unit,
    onTogglePlayPause: (Boolean) -> Unit,
    onBumpOsd: () -> Unit,
) {
    // AND-PERF-4: Collect only low-frequency button state here; the 4 Hz position tick lives in
    // SavedPlayerTimelineScrubSection so transport pills never recompose 4×/sec.
    val buttonsFlow = remember(player) {
        player.state
            .map { s ->
                SavedPlayerTransportButtonState(
                    playWhenReady = s.playWhenReady,
                    currentPartIndex = s.currentPartIndex,
                    canRestartCurrentPart = s.currentPositionMs > 3_000L,
                )
            }
            .distinctUntilChanged()
    }
    val buttons by buttonsFlow.collectAsStateMultiplatform(
        initial = remember(player) {
            val s = player.state.value
            SavedPlayerTransportButtonState(
                playWhenReady = s.playWhenReady,
                currentPartIndex = s.currentPartIndex,
                canRestartCurrentPart = s.currentPositionMs > 3_000L,
            )
        },
    )
    val partCount = trackedPartCount.coerceAtLeast(1)
    val currentPartIdx = buttons.currentPartIndex.coerceIn(0, partCount - 1)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(SavedPlayerBottomScrim)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = maxOf(16.dp, tvSafeX), vertical = maxOf(12.dp, tvSafeY)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = HybridTvPlaybackCapsuleWidth)
                .fillMaxWidth()
                .clip(RoundedCornerShape(HybridTvPlaybackCapsuleRadius))
                .background(playbackPalette.overlayCard)
                .border(1.dp, playbackPalette.overlayBorder, RoundedCornerShape(HybridTvPlaybackCapsuleRadius))
                .bumpOsdOnTouch(osdKeepAlive)
                .onFocusChanged { onFocusChanged(it.hasFocus) }
                .focusGroup()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SavedPlayerTimelineScrubSection(
                player = player,
                sessionKey = sessionKey,
                multipartTimeline = multipartTimeline,
                probedStarts = probedStarts,
                adMarkers = adMarkers,
                trackedPartCount = trackedPartCount,
                isTvDevice = isTvDevice,
                isRtl = isRtl,
                tvTimelineFocusRequester = tvTimelineFocusRequester,
                playPauseFocus = playPauseFocus,
                coalescedSeekTargetCumMs = coalescedSeekTargetCumMs,
                onScrubbingChanged = onScrubbingChanged,
                onSeekToCumulativeMs = onSeekToCumulativeMs,
                onCoalescedSeekStep = onCoalescedSeekStep,
                onCoalescedSeekFlush = onCoalescedSeekFlush,
                onBumpOsd = onBumpOsd,
            )
            // Media time always increases from left to right, just like the scrubber.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (trackedPartCount > 1) {
                        val prevPartNum = if (buttons.canRestartCurrentPart) currentPartIdx + 1 else currentPartIdx.coerceAtLeast(1)
                        DialbirdActionPill(
                            label = "",
                            leadingIcon = { tint -> RecordingPartGlyph(next = false, tint = tint) },
                            enabled = currentPartIdx > 0 || buttons.canRestartCurrentPart,
                            contentDescription = stringResource(Res.string.a11y_previous_part, prevPartNum, trackedPartCount),
                        ) {
                            val prevIdx = if (buttons.canRestartCurrentPart) currentPartIdx else (currentPartIdx - 1).coerceAtLeast(0)
                            onSeekToPartStart(prevIdx)
                        }
                    }
                    DialbirdActionPill(stringResource(Res.string.player_seek_minus_15s)) {
                        onSeekRelativeCumulativeMs(-15_000L)
                        onBumpOsd()
                    }
                    DialbirdActionPill(
                        label = stringResource(if (buttons.playWhenReady) Res.string.common_pause else Res.string.common_play),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = playPauseFocus,
                    ) {
                        onTogglePlayPause(buttons.playWhenReady)
                    }
                    DialbirdActionPill(stringResource(Res.string.player_seek_plus_15s)) {
                        onSeekRelativeCumulativeMs(15_000L)
                        onBumpOsd()
                    }
                    if (trackedPartCount > 1) {
                        val nextPartNum = (currentPartIdx + 2).coerceAtMost(trackedPartCount)
                        DialbirdActionPill(
                            label = "",
                            leadingIcon = { tint -> RecordingPartGlyph(next = true, tint = tint) },
                            enabled = currentPartIdx < trackedPartCount - 1,
                            contentDescription = stringResource(Res.string.a11y_next_part, nextPartNum, trackedPartCount),
                        ) {
                            val nextIdx = (currentPartIdx + 1).coerceAtMost(trackedPartCount - 1)
                            onSeekToPartStart(nextIdx)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Isolated 4 Hz timeline & scrub leaf for [SavedPlayerTransportBar] (`AND-PERF-4`, `AND-BUG-6`).
 * Reuses [TvFocusableScrubBar] on TV for D-pad scrubbing and coalesced seek preview.
 */
@Composable
private fun SavedPlayerTimelineScrubSection(
    player: PlatformSavedRecordingPlayer,
    sessionKey: Any,
    multipartTimeline: MultipartTimeline,
    probedStarts: State<List<Long?>>,
    adMarkers: List<AdBreakMarker>,
    trackedPartCount: Int,
    isTvDevice: Boolean,
    isRtl: Boolean,
    tvTimelineFocusRequester: FocusRequester,
    playPauseFocus: FocusRequester,
    coalescedSeekTargetCumMs: Long?,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekToCumulativeMs: (Long) -> Boolean,
    onCoalescedSeekStep: (deltaMs: Long, isRepeat: Boolean) -> Unit,
    onCoalescedSeekFlush: () -> Unit,
    onBumpOsd: () -> Unit,
) {
    val overlayFg = LocalDialbirdColors.current.overlayText
    val overlayMuted = LocalDialbirdColors.current.overlayTextMuted
    val timelineFlow = remember(player) {
        player.state
            .map { s ->
                SavedPlayerTimelineSnapshot(
                    currentPartIndex = s.currentPartIndex,
                    currentPositionMs = s.currentPositionMs,
                    durationMs = s.durationMs,
                    partDurationsMs = s.partDurationsMs,
                )
            }
            .distinctUntilChanged()
    }
    val timeline by timelineFlow.collectAsStateMultiplatform(
        initial = remember(player) {
            val s = player.state.value
            SavedPlayerTimelineSnapshot(
                currentPartIndex = s.currentPartIndex,
                currentPositionMs = s.currentPositionMs,
                durationMs = s.durationMs,
                partDurationsMs = s.partDurationsMs,
            )
        },
    )
    var scrubCumMs by remember(sessionKey) { mutableStateOf<Long?>(null) }
    var pendingSeekMs by remember(sessionKey) { mutableStateOf<Long?>(null) }

    val partCount = trackedPartCount.coerceAtLeast(1)
    val currentPartIdx = timeline.currentPartIndex.coerceIn(0, partCount - 1)
    var starts by remember(multipartTimeline) { mutableStateOf(multipartTimeline.partStartsMs()) }
    LaunchedEffect(multipartTimeline, probedStarts.value, timeline.partDurationsMs, timeline.durationMs, currentPartIdx) {
        multipartTimeline.syncFromPartDurations(timeline.partDurationsMs)
        if (timeline.durationMs > 0L) multipartTimeline.updatePartDuration(currentPartIdx, timeline.durationMs)
        starts = multipartTimeline.partStartsMs()
    }
    val cumPosMs = (starts.getOrNull(currentPartIdx) ?: 0L) + timeline.currentPositionMs.coerceAtLeast(0L)
    val totalDurMs = starts.lastOrNull() ?: 0L
    // Keep the released thumb at its requested position until the decoder acknowledges
    // the seek. Bound the wait so a failed or clamped seek returns to the real position.
    val reachedTarget = pendingSeekMs?.let { abs(cumPosMs - it) <= 750L } == true
    LaunchedEffect(pendingSeekMs, reachedTarget) {
        if (pendingSeekMs == null) return@LaunchedEffect
        if (!reachedTarget) delay(1_500L)
        pendingSeekMs = null
    }
    val displayCumMs = (scrubCumMs ?: coalescedSeekTargetCumMs ?: pendingSeekMs ?: cumPosMs).coerceAtLeast(0L)
    val sliderFraction = if (totalDurMs > 0L) {
        (displayCumMs.toFloat() / totalDurMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = LocaleFormatters.formatDuration(displayCumMs, isRtl = isRtl),
                color = overlayFg,
                style = TabularTextStyle,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (trackedPartCount > 1) {
                Text(
                    text = "${currentPartIdx + 1}/$trackedPartCount",
                    color = overlayMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                )
            }
            if (totalDurMs > 0L) {
                Text(
                    text = LocaleFormatters.formatDuration(totalDurMs, isRtl = isRtl),
                    color = overlayMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
            }
        }
        if (totalDurMs > 0L && (adMarkers.isNotEmpty() || partCount > 1)) {
            val breaks = remember(adMarkers, starts) { CommercialSkipMarkers.resolveForTimeline(adMarkers, starts.dropLast(1)) }
            val markerColor = DialbirdGold
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                fun x(ms: Long) = size.width * (ms.toFloat() / totalDurMs).coerceIn(0f, 1f)
                for (marker in breaks) {
                    drawLine(markerColor, Offset(x(marker.startMs), center.y), Offset(x(marker.endMs), center.y), size.height)
                }
                for (i in 1 until starts.lastIndex) {
                    val position = starts[i] ?: continue
                    drawLine(overlayFg, Offset(x(position), 0f), Offset(x(position), size.height), 2.dp.toPx())
                }
            }
        }
        if (!isTvDevice) {
            Slider(
                value = sliderFraction,
                onValueChange = { frac ->
                    if (totalDurMs > 0L) {
                        pendingSeekMs = null
                        onScrubbingChanged(true)
                        scrubCumMs = (frac.coerceIn(0f, 1f) * totalDurMs.toFloat()).toLong()
                        onBumpOsd()
                    }
                },
                onValueChangeFinished = {
                    pendingSeekMs = scrubCumMs?.takeIf(onSeekToCumulativeMs)
                    onScrubbingChanged(false)
                    scrubCumMs = null
                    onBumpOsd()
                },
                enabled = totalDurMs > 0L,
                colors = SliderDefaults.colors(
                    thumbColor = DialbirdGold,
                    activeTrackColor = DialbirdGold,
                    inactiveTrackColor = Color(0x70FFFFFF),
                    disabledThumbColor = overlayMuted,
                    disabledActiveTrackColor = overlayMuted,
                    disabledInactiveTrackColor = Color(0x99FFFFFF),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = timelineA11y },
            )
        } else {
            TvFocusableScrubBar(
                fraction = sliderFraction,
                idleFillColor = DialbirdGold,
                timelineA11y = timelineA11y,
                tvTimelineFocusRequester = tvTimelineFocusRequester,
                playPauseFocusRequester = playPauseFocus,
                onSeekLeft = { isRepeat -> onCoalescedSeekStep(-15_000L, isRepeat) },
                onSeekRight = { isRepeat -> onCoalescedSeekStep(15_000L, isRepeat) },
                onSeekKeyUp = onCoalescedSeekFlush,
                onFocusLost = onCoalescedSeekFlush,
                onSetFraction = if (totalDurMs > 0L) {
                    { targetFrac ->
                        val targetMs = (targetFrac.coerceIn(0f, 1f) * totalDurMs.toFloat()).toLong()
                        onSeekToCumulativeMs(targetMs)
                        onBumpOsd()
                    }
                } else {
                    null
                },
            )
        }
    }
}
