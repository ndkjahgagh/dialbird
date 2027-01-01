package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import kotlin.math.abs
import kotlin.math.roundToLong
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.MainUiState
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.a11y_playback_timeline_slider
import com.dialbird.shared.ui.generated.resources.common_cancel
import com.dialbird.shared.ui.generated.resources.common_catchup
import com.dialbird.shared.ui.generated.resources.common_live
import com.dialbird.shared.ui.generated.resources.common_replay
import com.dialbird.shared.ui.generated.resources.jellyfin_badge_direct
import com.dialbird.shared.ui.generated.resources.jellyfin_badge_hls
import com.dialbird.shared.ui.generated.resources.player_jump_to_live
import com.dialbird.shared.ui.generated.resources.player_skip_credits
import com.dialbird.shared.ui.generated.resources.player_skip_intro
import com.dialbird.shared.ui.generated.resources.player_skip_recap
import com.dialbird.shared.ui.generated.resources.player_skip_preview
import com.dialbird.shared.ui.generated.resources.player_skip_commercial
import com.dialbird.shared.ui.generated.resources.player_skip_segment
import com.dialbird.shared.ui.generated.resources.plex_label
import com.dialbird.shared.ui.generated.resources.plex_route_offline
import com.dialbird.shared.ui.generated.resources.vod_badge_short
import com.dialbird.shared.ui.generated.resources.vod_play_now
import com.dialbird.shared.ui.generated.resources.vod_up_next_catchup_in
import com.dialbird.shared.ui.generated.resources.vod_up_next_in
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun PlayerLiveStatusTag(
    sp: ActivePlaybackState,
    progressState: PlayerProgressState,
    isRtl: Boolean,
) {
    val liveBehindSecState = remember(progressState) {
        derivedStateOf {
            val sec = progressState.liveBehindMs / 1_000L
            if (sec >= 4L) sec else 0L
        }
    }
    when {
        sp.isPlexPlayback -> DialbirdMetadataTag(
            "${stringResource(Res.string.plex_label)} · ${formatPlexPlayMethodLabel(sp.activePlexPlayMethod, sp.isOfflinePlayback)}",
            if (sp.activePlexPlayMethod.equals("TRANSCODE", ignoreCase = true)) PlayerAccent else PlayerLiveGreen,
        )
        sp.isOfflinePlayback -> DialbirdMetadataTag(stringResource(Res.string.plex_route_offline), PlayerAccent)
        sp.isJellyfinPlayback -> DialbirdMetadataTag(
            stringResource(if (sp.isJellyfinTranscoding) Res.string.jellyfin_badge_hls else Res.string.jellyfin_badge_direct),
            if (sp.isJellyfinTranscoding) PlayerAccent else PlayerLiveGreen,
        )
        sp.isIptvVodPlayback -> DialbirdMetadataTag(stringResource(Res.string.vod_badge_short), PlayerAccent)
        sp.isReplayPlayback -> DialbirdMetadataTag(stringResource(Res.string.common_replay), PlayerAccent)
        sp.isCatchupPlayback -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), PlayerLiveGreen)
        liveBehindSecState.value >= 4L -> DialbirdMetadataTag(
            LocaleFormatters.formatBehindLive(liveBehindSecState.value * 1_000L, isRtl),
            PlayerAccent,
        )
        sp.isLiveStream -> DialbirdMetadataTag(stringResource(Res.string.common_live), PlayerLiveGreen)
        else -> DialbirdMetadataTag(stringResource(Res.string.vod_badge_short), PlayerAccent)
    }
}

@Composable
internal fun PlayerJumpToLivePill(
    progressState: PlayerProgressState,
    onJumpToLive: () -> Unit,
) {
    val showJumpToLive by remember(progressState) {
        derivedStateOf { progressState.liveBehindMs >= 4_000L }
    }
    if (showJumpToLive) {
        DialbirdActionPill(
            label = stringResource(Res.string.player_jump_to_live),
            selected = true,
            accentTint = PlayerLiveGreen,
            onClick = onJumpToLive,
        )
    }
}

/**
 * Phase 2 (`M199`) + `U03`: Coalesces rapid D-pad timeline key-repeats and held FF/RW media keys into a single
 * previewed target position (or signed relative delta when live-timeshifting or casting), committing one seek
 * on KeyUp or idle timeout instead of 20 seeks/sec.
 */
internal class CoalescedSeekController {
    var pendingTargetMs: Long? = null
        private set
    var accumulatedDeltaMs: Long = 0L
        private set
    var isLiveTimeshift: Boolean = false
        private set
    var isRelativeOnly: Boolean = false
        private set

    val isActive: Boolean
        get() = pendingTargetMs != null || accumulatedDeltaMs != 0L

    fun step(
        currentPosMs: Long,
        durationMs: Long,
        deltaMs: Long,
        isLiveTimeshift: Boolean = false,
        isRelativeOnly: Boolean = isLiveTimeshift,
        liveWindowMinDeltaMs: Long? = null,
        liveWindowMaxDeltaMs: Long? = null,
    ): Long {
        this.isLiveTimeshift = isLiveTimeshift
        this.isRelativeOnly = isRelativeOnly
        val nextAccumulated = accumulatedDeltaMs + deltaMs
        accumulatedDeltaMs = if (isLiveTimeshift && liveWindowMinDeltaMs != null && liveWindowMaxDeltaMs != null) {
            nextAccumulated.coerceIn(liveWindowMinDeltaMs, liveWindowMaxDeltaMs)
        } else {
            nextAccumulated
        }
        if (isRelativeOnly || isLiveTimeshift) {
            // U03 / T04: Relative-only Cast and live timeshift bursts must never drift pendingTargetMs.
            pendingTargetMs = null
            return accumulatedDeltaMs
        }
        val base = pendingTargetMs ?: currentPosMs.coerceAtLeast(0L)
        val rawNext = base + deltaMs
        val clamped = if (durationMs > 0L) {
            rawNext.coerceIn(0L, durationMs)
        } else {
            rawNext.coerceAtLeast(0L)
        }
        pendingTargetMs = clamped
        return clamped
    }

    fun consumeCommitTarget(): Long? {
        val target = pendingTargetMs
        pendingTargetMs = null
        accumulatedDeltaMs = 0L
        isRelativeOnly = false
        return target
    }

    fun consumeCommitDelta(): Long? {
        val delta = accumulatedDeltaMs
        pendingTargetMs = null
        accumulatedDeltaMs = 0L
        isRelativeOnly = false
        return delta.takeIf { it != 0L }
    }

    fun cancel() {
        pendingTargetMs = null
        accumulatedDeltaMs = 0L
        isLiveTimeshift = false
        isRelativeOnly = false
    }
}

internal fun shouldPollForSkipSegments(
    skipMode: JellyfinSkipSegmentMode,
    supportsSkipSegments: Boolean,
    hasSegments: Boolean,
): Boolean = skipMode != JellyfinSkipSegmentMode.OFF && supportsSkipSegments && hasSegments

internal fun canSeekInPlayer(
    isLiveStream: Boolean,
    isSeekable: Boolean,
    liveTimeshiftSec: Int,
    isCastConnected: Boolean = false,
    allowsCastSeeking: Boolean = false,
): Boolean = if (isCastConnected) {
    allowsCastSeeking
} else {
    isSeekable && (!isLiveStream || liveTimeshiftSec > 0)
}

/**
 * T04: Immutable bounded live scrub window derived from the intersection of configured live timeshift
 * back-buffer and backend-reported [SeekableRangeMs], anchored to the confirmed presentation clock.
 */
internal data class LiveTimelineWindowMs(
    val minPosMs: Long,
    val maxPosMs: Long,
    val windowMs: Long,
    val behindLiveMs: Long,
    val usesNativeRange: Boolean,
)

internal fun resolveLiveTimelineWindowMs(
    liveTimeshiftSec: Int,
    liveSeekableRangeMs: SeekableRangeMs?,
    confirmedPositionMs: Long?,
    fallbackLiveBehindMs: Long,
): LiveTimelineWindowMs {
    val configuredWindowMs = (liveTimeshiftSec.coerceAtLeast(1) * 1_000L)
    val configuredBackMs = minOf(configuredWindowMs, PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS.toLong())
    if (liveSeekableRangeMs != null && liveSeekableRangeMs.isValid) {
        val effectiveMax = liveSeekableRangeMs.endMs.coerceAtLeast(0L)
        val configuredMin = (effectiveMax - configuredBackMs).coerceAtLeast(0L)
        val effectiveMin = maxOf(configuredMin, liveSeekableRangeMs.startMs).coerceAtLeast(0L)
        val effectiveWindowMs = (effectiveMax - effectiveMin).coerceAtLeast(1L)
        val behindMs = if (confirmedPositionMs != null && confirmedPositionMs >= 0L) {
            val clampedConfirmed = confirmedPositionMs.coerceIn(effectiveMin, effectiveMax)
            (effectiveMax - clampedConfirmed).coerceIn(0L, effectiveWindowMs)
        } else {
            fallbackLiveBehindMs.coerceIn(0L, effectiveWindowMs)
        }
        return LiveTimelineWindowMs(
            minPosMs = effectiveMin,
            maxPosMs = effectiveMax,
            windowMs = effectiveWindowMs,
            behindLiveMs = behindMs,
            usesNativeRange = true,
        )
    }
    val safeBehind = fallbackLiveBehindMs.coerceIn(0L, configuredWindowMs)
    return LiveTimelineWindowMs(
        minPosMs = 0L,
        maxPosMs = configuredWindowMs,
        windowMs = configuredWindowMs,
        behindLiveMs = safeBehind,
        usesNativeRange = false,
    )
}

internal fun previewBehindLiveMs(behindMs: Long, windowMs: Long, deltaMs: Long): Long =
    (behindMs - deltaMs).coerceIn(0L, windowMs)

internal fun liveSeekDeltaMs(behindMs: Long, windowMs: Long, fraction: Float): Long =
    behindMs - ((1.0 - fraction.coerceIn(0f, 1f)) * windowMs).roundToLong()

@Composable
internal fun PlayerTimelineSection(
    activeChannelId: String,
    isTvDevice: Boolean,
    isLiveStream: Boolean,
    isSeekable: Boolean,
    liveTimeshiftSec: Int,
    progressState: PlayerProgressState,
    isRtl: Boolean,
    tvTimelineFocusRequester: FocusRequester,
    playPauseFocusRequester: FocusRequester,
    seekMinus15Label: String,
    seekPlus15Label: String,
    trickplaySpecProvider: (Long) -> JellyfinTrickplayTileSpec? = { null },
    trickplayImageLoader: ImageLoader? = null,
    trickplayCacheScope: String = "",
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long, String) -> Unit,
    onInteraction: () -> Unit,
    coalescedSeekTargetMs: Long? = null,
    onCoalescedSeekStep: ((deltaMs: Long, isRepeat: Boolean) -> Unit)? = null,
    onCoalescedSeekFlush: (() -> Unit)? = null,
    isCastConnected: Boolean = false,
    allowsCastSeeking: Boolean = false,
    liveSeekableRangeMs: SeekableRangeMs? = null,
    confirmedPositionMs: Long? = null,
) {
    val haptics = LocalHapticFeedback.current
    val durationMs = progressState.durationMs
    val canSeek = canSeekInPlayer(
        isLiveStream = isLiveStream,
        isSeekable = isSeekable,
        liveTimeshiftSec = liveTimeshiftSec,
        isCastConnected = isCastConnected,
        allowsCastSeeking = allowsCastSeeking,
    )
    // U03: While Cast is connected, local player position is stale; use relative seek controls instead of local absolute scrubbing.
    val canScrubVod = canSeek && !isCastConnected && !isLiveStream && durationMs > 0L
    val canScrubLiveTimeshift = canSeek && !isCastConnected && isLiveStream
    if (canScrubVod) {
        val positionMs = progressState.positionMs
        val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)
        var scrubFraction by remember(activeChannelId) { mutableStateOf<Float?>(null) }
        var pendingSeekMs by remember(activeChannelId) { mutableStateOf<Long?>(null) }
        val reachedTarget = pendingSeekMs?.let { abs(positionMs - it) <= 750L } == true
        LaunchedEffect(pendingSeekMs, reachedTarget, coalescedSeekTargetMs != null) {
            if (pendingSeekMs == null) return@LaunchedEffect
            if (coalescedSeekTargetMs != null) {
                pendingSeekMs = null
                return@LaunchedEffect
            }
            if (!reachedTarget) delay(1_500L)
            pendingSeekMs = null
        }
        val effectiveCoalescedMs = coalescedSeekTargetMs?.coerceIn(0L, durationMs)
        val effectivePendingMs = pendingSeekMs?.coerceIn(0L, durationMs)
        val displayPosMs = when {
            scrubFraction != null -> (scrubFraction!! * durationMs.toFloat()).toLong().coerceIn(0L, durationMs)
            effectiveCoalescedMs != null -> effectiveCoalescedMs
            effectivePendingMs != null -> effectivePendingMs
            else -> positionMs
        }
        val displayFraction = when {
            scrubFraction != null -> scrubFraction!!
            else -> (displayPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (scrubFraction != null || effectiveCoalescedMs != null) {
                    val trickSpec = trickplaySpecProvider(displayPosMs)
                    Column(
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (trickSpec != null && trickplayImageLoader != null) {
                            JellyfinTrickplayTilePreview(
                                tileSpec = trickSpec,
                                imageLoader = trickplayImageLoader,
                                sessionCacheScope = trickplayCacheScope,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(PlayerScrubBadgeShape)
                                .background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.9f))
                                .border(1.dp, playerControlAccent, PlayerScrubBadgeShape)
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = LocaleFormatters.formatDuration(displayPosMs, isRtl = isRtl),
                                color = PlayerWhite,
                                style = TabularTextStyle,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                if (!isTvDevice) {
                    // UI-P0-06: Interactive Material 3 Slider for direct touch scrubbing on phones/tablets.
                    PlayerTouchSlider(
                        value = displayFraction,
                        onValueChange = { next ->
                            if (scrubFraction == null) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            pendingSeekMs = null
                            scrubFraction = next.coerceIn(0f, 1f)
                            onInteraction()
                        },
                        onValueChangeFinished = {
                            val finalFrac = scrubFraction ?: return@PlayerTouchSlider
                            val targetMs = (finalFrac * durationMs.toFloat()).toLong().coerceIn(0L, durationMs)
                            pendingSeekMs = targetMs
                            scrubFraction = null
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSeekTo(targetMs)
                        },
                        timelineA11y = timelineA11y,
                    )
                } else {
                    TvFocusableScrubBar(
                        fraction = displayFraction,
                        onInteraction = onInteraction,
                        idleFillColor = playerControlAccent,
                        timelineA11y = timelineA11y,
                        tvTimelineFocusRequester = tvTimelineFocusRequester,
                        playPauseFocusRequester = playPauseFocusRequester,
                        onSeekLeft = { isRepeat ->
                            if (onCoalescedSeekStep != null) onCoalescedSeekStep(-15_000L, isRepeat)
                            else onSeekRelative(-15_000L, seekMinus15Label)
                        },
                        onSeekRight = { isRepeat ->
                            if (onCoalescedSeekStep != null) onCoalescedSeekStep(15_000L, isRepeat)
                            else onSeekRelative(15_000L, seekPlus15Label)
                        },
                        onSeekKeyUp = { onCoalescedSeekFlush?.invoke() },
                        onFocusLost = { onCoalescedSeekFlush?.invoke() },
                        onSetFraction = { targetFrac ->
                            val targetMs = (targetFrac.coerceIn(0f, 1f) * durationMs.toFloat()).toLong()
                            onSeekTo(targetMs)
                        },
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = LocaleFormatters.formatDuration(displayPosMs, isRtl = isRtl),
                        color = PlayerTextMuted,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = LocaleFormatters.formatDuration(durationMs, isRtl = isRtl),
                        color = PlayerTextMuted,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    } else if (canScrubLiveTimeshift) {
        val effectiveSeekableRange = progressState.liveSeekableRangeMs ?: liveSeekableRangeMs
        val effectiveConfirmedPos = progressState.confirmedPositionMs ?: confirmedPositionMs
        val liveWindow = resolveLiveTimelineWindowMs(
            liveTimeshiftSec = liveTimeshiftSec,
            liveSeekableRangeMs = effectiveSeekableRange,
            confirmedPositionMs = effectiveConfirmedPos,
            fallbackLiveBehindMs = progressState.liveBehindMs,
        )
        val maxWindowMs = liveWindow.windowMs
        val baseBehindMs = liveWindow.behindLiveMs
        var scrubFraction by remember(activeChannelId, liveTimeshiftSec) { mutableStateOf<Float?>(null) }
        var dragWindowMs by remember(activeChannelId, liveTimeshiftSec) { mutableStateOf<Long?>(null) }
        var pendingBehindMs by remember(activeChannelId, liveTimeshiftSec) { mutableStateOf<Long?>(null) }
        val activeWindowMs = (dragWindowMs ?: maxWindowMs).coerceAtLeast(1L)
        val reachedTarget = pendingBehindMs?.let { abs(baseBehindMs - it) <= 1_500L } == true
        LaunchedEffect(pendingBehindMs, reachedTarget, coalescedSeekTargetMs != null) {
            if (pendingBehindMs == null) return@LaunchedEffect
            if (coalescedSeekTargetMs != null) {
                pendingBehindMs = null
                return@LaunchedEffect
            }
            if (!reachedTarget) delay(1_500L)
            pendingBehindMs = null
        }
        val liveBehindMs = scrubFraction?.let { -liveSeekDeltaMs(0L, activeWindowMs, it) }
            ?: if (coalescedSeekTargetMs != null) {
                previewBehindLiveMs(baseBehindMs, maxWindowMs, coalescedSeekTargetMs)
            } else {
                pendingBehindMs?.coerceIn(0L, maxWindowMs) ?: baseBehindMs.coerceIn(0L, maxWindowMs)
            }
        val liveEdgeFraction = (1f - liveBehindMs.toFloat() / activeWindowMs.toFloat()).coerceIn(0f, 1f)
        val commitFraction: (Float, Long) -> Unit = { target, windowForCommit ->
            val delta = liveSeekDeltaMs(baseBehindMs, windowForCommit.coerceAtLeast(1L), target)
            if (delta != 0L) onSeekRelative(delta, "")
            onInteraction()
        }
        val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)
        val windowLabel = LocaleFormatters.formatBehindLive(activeWindowMs, isRtl)
        val edgeLabel = if (liveBehindMs >= 4_000L) {
            LocaleFormatters.formatBehindLive(liveBehindMs, isRtl)
        } else {
            stringResource(Res.string.common_live)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (isTvDevice) {
                    TvFocusableScrubBar(
                        fraction = liveEdgeFraction,
                        idleFillColor = playerControlAccent,
                        timelineA11y = timelineA11y,
                        tvTimelineFocusRequester = tvTimelineFocusRequester,
                        playPauseFocusRequester = playPauseFocusRequester,
                        onSeekLeft = { isRepeat ->
                            if (onCoalescedSeekStep != null) onCoalescedSeekStep(-15_000L, isRepeat)
                            else onSeekRelative(-15_000L, seekMinus15Label)
                        },
                        onSeekRight = { isRepeat ->
                            if (onCoalescedSeekStep != null) onCoalescedSeekStep(15_000L, isRepeat)
                            else onSeekRelative(15_000L, seekPlus15Label)
                        },
                        onSeekKeyUp = { onCoalescedSeekFlush?.invoke() },
                        onFocusLost = { onCoalescedSeekFlush?.invoke() },
                        onSetFraction = { target -> commitFraction(target, maxWindowMs) },
                        onInteraction = onInteraction,
                    )
                } else {
                    PlayerTouchSlider(
                        value = scrubFraction ?: liveEdgeFraction,
                        onValueChange = { next ->
                            if (dragWindowMs == null) dragWindowMs = maxWindowMs
                            pendingBehindMs = null
                            scrubFraction = next.coerceIn(0f, 1f)
                            onInteraction()
                        },
                        onValueChangeFinished = {
                            val target = scrubFraction ?: return@PlayerTouchSlider
                            val committedWindowMs = (dragWindowMs ?: maxWindowMs).coerceAtLeast(1L)
                            pendingBehindMs = (-liveSeekDeltaMs(0L, committedWindowMs, target)).coerceIn(0L, committedWindowMs)
                            scrubFraction = null
                            dragWindowMs = null
                            commitFraction(target, committedWindowMs)
                        },
                        timelineA11y = timelineA11y,
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = windowLabel,
                        color = PlayerTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = edgeLabel,
                        color = if (liveBehindMs >= 4_000L) playerControlAccent else PlayerLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerTouchSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    timelineA11y: String,
) {
    val interaction = remember { MutableInteractionSource() }
    val colors = SliderDefaults.colors(
        thumbColor = playerControlAccent,
        activeTrackColor = playerControlAccent,
        inactiveTrackColor = Color(0x44FFFFFF),
    )
    val slider = rememberSliderState(value)
    SideEffect {
        if (slider.value != value) {
            slider.value = value
        }
    }
    Slider(
        state = slider,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = timelineA11y },
        colors = colors,
        interactionSource = interaction,
        thumb = {
            // Material sizes its gesture surface to the thumb. Extra height on the outer
            // slider alone leaves two non-interactive pixels on either side at unit density.
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                SliderDefaults.Thumb(interactionSource = interaction, colors = colors)
            }
        },
    )
}

@Composable
internal fun TvFocusableScrubBar(
    fraction: Float,
    idleFillColor: Color,
    timelineA11y: String,
    tvTimelineFocusRequester: FocusRequester,
    playPauseFocusRequester: FocusRequester,
    onSeekLeft: (isRepeat: Boolean) -> Unit,
    onSeekRight: (isRepeat: Boolean) -> Unit,
    onSeekKeyUp: () -> Unit = {},
    onFocusLost: () -> Unit = {},
    onSetFraction: ((Float) -> Unit)?,
    onInteraction: () -> Unit = {},
) {
    var timelineFocused by remember { mutableStateOf(false) }
    val focusColor = PlayerFocusRing
    val clamped by rememberUpdatedState(fraction.coerceIn(0f, 1f))
    val latestFocusLost by rememberUpdatedState(onFocusLost)
    DisposableEffect(Unit) {
        onDispose { if (timelineFocused) latestFocusLost() }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .focusRequester(tvTimelineFocusRequester)
            .focusProperties { down = playPauseFocusRequester }
            .onFocusChanged {
                val hadFocus = timelineFocused
                timelineFocused = it.hasFocus
                if (!hadFocus && it.hasFocus) onInteraction()
                if (hadFocus && !it.hasFocus) onFocusLost()
            }
            .focusable()
            .onKeyEvent { ev ->
                when (ev.type) {
                    KeyEventType.KeyDown -> when {
                        ev.isDpadLeftKey() -> {
                            onInteraction()
                            onSeekLeft(ev.dialbirdRepeatCount > 0)
                            true
                        }
                        ev.isDpadRightKey() -> {
                            onInteraction()
                            onSeekRight(ev.dialbirdRepeatCount > 0)
                            true
                        }
                        else -> false
                    }
                    KeyEventType.KeyUp -> when {
                        ev.isDpadLeftKey() || ev.isDpadRightKey() -> {
                            onSeekKeyUp()
                            true
                        }
                        else -> false
                    }
                    else -> false
                }
            }
            .semantics {
                contentDescription = timelineA11y
                progressBarRangeInfo = ProgressBarRangeInfo(clamped, 0f..1f)
                if (onSetFraction != null) {
                    setProgress { targetFrac ->
                        onSetFraction(targetFrac)
                        true
                    }
                }
            }
            .drawWithCache {
                val trackH = if (timelineFocused) 7.dp.toPx() else 4.5.dp.toPx()
                val thumbR = if (timelineFocused) 7.5.dp.toPx() else 5.dp.toPx()
                val focusSw = 2.dp.toPx()
                val focusStroke = Stroke(width = focusSw)
                val focusHalf = focusSw / 2f
                val focusCr = CornerRadius(6.dp.toPx())
                val focusOrigin = Offset(focusHalf, focusHalf)
                val focusSize = Size((size.width - focusSw).coerceAtLeast(0f), (size.height - focusSw).coerceAtLeast(0f))
                val padX = thumbR + 4.dp.toPx()
                val trackW = (size.width - padX * 2f).coerceAtLeast(1f)
                val cy = size.height / 2f
                val trackTop = cy - trackH / 2f
                val trackCr = CornerRadius(trackH / 2f, trackH / 2f)
                val thumbHalo = CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.8f)
                val trackBg = Color(0x48FFFFFF)
                onDrawBehind {
                    if (timelineFocused) {
                        drawRoundRect(focusColor, focusOrigin, focusSize, focusCr, style = focusStroke)
                    }
                    drawRoundRect(trackBg, Offset(padX, trackTop), Size(trackW, trackH), trackCr)
                    val filledW = (trackW * clamped).coerceAtLeast(0f)
                    if (filledW > 0f) {
                        drawRoundRect(idleFillColor, Offset(padX, trackTop), Size(filledW, trackH), trackCr)
                    }
                    val thumbCenter = Offset(padX + filledW, cy)
                    drawCircle(thumbHalo, radius = thumbR + 2.dp.toPx(), center = thumbCenter)
                    drawCircle(if (timelineFocused) PlayerWhite else idleFillColor, radius = thumbR, center = thumbCenter)
                }
            },
    )
}

@Composable
internal fun PlayerUpNextCountdownCard(
    visible: Boolean,
    isCatchup: Boolean,
    countdownSecFlow: StateFlow<Int>,
    nextTitle: String,
    playNowFocus: FocusRequester,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val countdownSec by countdownSecFlow.collectAsStateMultiplatform()
    val cancelFocus = remember { FocusRequester() }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 240.dp, max = 360.dp)
                .clip(PlayerHudCardShape)
                .background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.94f))
                .border(1.5.dp, PlayerLiveGreen, PlayerHudCardShape)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    if (isCatchup) Res.string.vod_up_next_catchup_in else Res.string.vod_up_next_in,
                    countdownSec,
                ),
                color = PlayerLiveGreen,
                style = TabularTextStyle,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = nextTitle,
                color = PlayerWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.vod_play_now),
                    selected = true,
                    accentTint = PlayerLiveGreen,
                    focusRequester = playNowFocus,
                    modifier = Modifier.focusProperties {
                        next = cancelFocus
                        previous = cancelFocus
                    },
                    onClick = onPlayNow,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    focusRequester = cancelFocus,
                    modifier = Modifier.focusProperties {
                        next = playNowFocus
                        previous = playNowFocus
                    },
                    onClick = onCancel,
                )
            }
        }
    }
}

@Composable
internal fun PlayerPlaybackNotice(
    state: MainUiState,
    sp: ActivePlaybackState,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    progressState: PlayerProgressState,
    viewModel: DialbirdStore,
    focusRequesters: PlayerFocusRequesters,
    showUpNextCard: Boolean,
    localOsdInteractive: Boolean,
    dismissedSkipSegmentId: String? = null,
    onVisibleSkipSegmentChanged: (String?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Mount a single owner of the corner. An outgoing animated action must
    // never remain focusable or clickable under its replacement.
    if (showUpNextCard) {
        LaunchedEffect(Unit) { onVisibleSkipSegmentChanged(null) }
        PlayerUpNextCountdownCard(
            visible = true,
            isCatchup = sp.upNextIsCatchup,
            countdownSecFlow = viewModel.upNextCountdownSecFlow,
            nextTitle = sp.nextEpisodeTitle.ifBlank { sp.title },
            playNowFocus = focusRequesters.upNextPlay,
            onPlayNow = viewModel::confirmUpNextNow,
            onCancel = viewModel::cancelUpNextCountdown,
            modifier = modifier,
        )
        return
    }

    val canShowSkipSegment = sp.isSeekable && state.jellyfinSkipMode != JellyfinSkipSegmentMode.OFF && sp.supportsSkipSegments
    val activeSkipSeg by remember(sp, canShowSkipSegment, progressState) {
        derivedStateOf {
            if (canShowSkipSegment) {
                sp.activeSkipSegment(progressState.positionMs)
            } else {
                null
            }
        }
    }
    if (activeSkipSeg == null && sessionState.autoSkipBannerSegmentType != null) {
        PlayerAutoSkipBanner(
            segmentType = sessionState.autoSkipBannerSegmentType,
            visible = true,
            modifier = modifier,
        )
    }
    PlayerSkipSegmentOverlay(
        segment = activeSkipSeg,
        showOsd = uiState.showOsd,
        isTvDevice = state.isTvDevice,
        localOsdInteractive = localOsdInteractive,
        restoreSurfaceFocus = focusRequesters.surface,
        onSkipSegment = {
            uiState.bumpOsdTimer()
            sessionState.markSubtitleSeekDiscontinuity()
            val seg = activeSkipSeg
            if (sp.isPlexPlayback && seg != null) {
                viewModel.seekToSinglePlayer(seg.endMs.coerceAtLeast(progressState.positionMs))
            } else {
                viewModel.skipActiveMediaSegment()
            }
        },
        modifier = modifier,
        dismissedSegmentId = dismissedSkipSegmentId,
        onVisibleSegmentChanged = onVisibleSkipSegmentChanged,
        onFocusChanged = { sessionState.isSkipSegmentFocused = it },
    )
}

@Composable
internal fun PlayerSkipSegmentOverlay(
    segment: JellyfinMediaSegment?,
    showOsd: Boolean,
    isTvDevice: Boolean,
    localOsdInteractive: Boolean,
    restoreSurfaceFocus: FocusRequester?,
    onSkipSegment: () -> Unit,
    modifier: Modifier = Modifier,
    dismissedSegmentId: String? = null,
    onVisibleSegmentChanged: (String?) -> Unit = {},
    onFocusChanged: (Boolean) -> Unit = {},
) {
    var autoHiddenId by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }
    var autoFocused by remember { mutableStateOf(false) }
    val skipFocus = remember { FocusRequester() }
    val latestOnFocusChanged by rememberUpdatedState(onFocusChanged)
    val latestOnVisibleSegmentChanged by rememberUpdatedState(onVisibleSegmentChanged)

    LaunchedEffect(segment?.id, showOsd) {
        if (segment != null) {
            autoHiddenId = null
        }
    }
    LaunchedEffect(segment?.id, focused, autoFocused, showOsd) {
        if (segment != null && !showOsd && (!focused || autoFocused)) {
            delay(12_000L)
            if (!showOsd && (!focused || autoFocused)) {
                autoHiddenId = segment.id
            }
        }
    }

    val visible = segment != null && segment.id != autoHiddenId && segment.id != dismissedSegmentId
    LaunchedEffect(visible, segment?.id) {
        latestOnVisibleSegmentChanged(if (visible) segment?.id else null)
        if (!visible && focused) {
            focused = false
            autoFocused = false
            latestOnFocusChanged(false)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            latestOnVisibleSegmentChanged(null)
            if (focused) {
                focused = false
                autoFocused = false
                latestOnFocusChanged(false)
            }
        }
    }

    val canAutoFocus = visible && isTvDevice && !localOsdInteractive
    var wasAutoFocusable by remember { mutableStateOf(false) }
    var wasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(visible, canAutoFocus, isTvDevice, localOsdInteractive) {
        if (canAutoFocus && !wasAutoFocusable) {
            delay(50L)
            if (runCatching { skipFocus.requestFocus() }.getOrDefault(false)) {
                autoFocused = true
            }
        } else if (!visible && wasVisible && !localOsdInteractive) {
            runCatching { restoreSurfaceFocus?.requestFocus() }
        }
        wasAutoFocusable = canAutoFocus
        wasVisible = visible
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val seg = segment ?: return@AnimatedVisibility
        val label = stringResource(
            when (seg.type) {
                MediaSegmentType.OUTRO -> Res.string.player_skip_credits
                MediaSegmentType.RECAP -> Res.string.player_skip_recap
                MediaSegmentType.PREVIEW -> Res.string.player_skip_preview
                MediaSegmentType.COMMERCIAL -> Res.string.player_skip_commercial
                MediaSegmentType.INTRO -> Res.string.player_skip_intro
                MediaSegmentType.UNKNOWN -> Res.string.player_skip_segment
            },
        )
        val confirmArmed = remember(seg.id) { BooleanArray(1) }
        DialbirdActionPill(
            label = label,
            selected = true,
            accentTint = PlayerAccent,
            modifier = Modifier.onKeyEvent { ev ->
                if (!isConfirmKey(ev.key)) return@onKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) confirmArmed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val fire = confirmArmed[0] && !ev.dialbirdIsCanceled
                        confirmArmed[0] = false
                        if (fire) onSkipSegment()
                        true
                    }
                    else -> false
                }
            },
            focusRequester = skipFocus,
            onPillFocusChanged = { nowFocused ->
                focused = nowFocused
                if (!nowFocused) {
                    autoFocused = false
                    confirmArmed[0] = false
                }
                latestOnFocusChanged(nowFocused)
            },
            onClick = onSkipSegment,
        )
    }
}
