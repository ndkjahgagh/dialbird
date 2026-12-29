package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import com.dialbird.app.ui.captionForegroundForOutput
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.player.TextCue
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformSubtitleOverlay
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_close
import com.dialbird.shared.ui.generated.resources.common_ms_plus_short
import com.dialbird.shared.ui.generated.resources.common_ms_short
import com.dialbird.shared.ui.generated.resources.player_subtitle_sync_label
import com.dialbird.shared.ui.generated.resources.player_subtitle_sync_reset
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

private const val MAX_DELAYED_CUE_QUEUE_SIZE = 2048
private const val SUBTITLE_SEEK_DISCONTINUITY_THRESHOLD_MS = 2_500L
private val EDGE_SUBTITLE_SYNC_DELTAS_MS = listOf(-250L, -50L, 0L, 50L, 250L)

/**
 * Detects a playback position discontinuity (> [thresholdMs] backwards or forwards relative to expected
 * elapsed playback time) so external/engine seeks flush queued delayed subtitle cues immediately.
 */
internal fun isSubtitleSeekDiscontinuity(
    previousPosMs: Long,
    currentPosMs: Long,
    elapsedWallMs: Long,
    playbackSpeed: Float,
    isPaused: Boolean,
    thresholdMs: Long = SUBTITLE_SEEK_DISCONTINUITY_THRESHOLD_MS,
): Boolean {
    if (previousPosMs < 0L || currentPosMs < 0L) return false
    val clampedWallMs = elapsedWallMs.coerceAtLeast(0L)
    val clampedSpeed = playbackSpeed.coerceIn(0.25f, 4.0f)
    val expectedPosMs = if (isPaused) {
        previousPosMs
    } else {
        previousPosMs + (clampedWallMs * clampedSpeed).toLong()
    }
    return abs(currentPosMs - expectedPosMs) > thresholdMs
}

private data class DelayedCueEntry(
    var dueAtMs: Long,
    val cues: List<TextCue>,
)

@Stable
private class SubtitleDelayQueueState(
    initialCues: List<TextCue>,
    initialDelayMs: Long,
    initialPaused: Boolean,
    initialSeekGen: Int,
    initialNowMs: Long,
) {
    val queue = ArrayDeque<DelayedCueEntry>()
    val wakeup = Channel<Unit>(Channel.CONFLATED)
    var displayedCues by mutableStateOf(if (initialDelayMs > 0L) emptyList() else initialCues)
    var appliedPaused: Boolean = initialPaused
    var pausedAtMs: Long? = if (initialPaused) initialNowMs else null
    var appliedDelayMs: Long = initialDelayMs
    var appliedSeekGen: Int = initialSeekGen
    private var refreshOnResume: List<TextCue>? = null

    fun syncSeekGeneration(seekGeneration: Int) {
        if (seekGeneration != appliedSeekGen) {
            appliedSeekGen = seekGeneration
            refreshOnResume = null
            queue.clear()
            displayedCues = emptyList()
            wakeup.trySend(Unit)
        }
    }

    fun syncPauseState(paused: Boolean, nowMs: Long) {
        if (paused && !appliedPaused) {
            appliedPaused = true
            pausedAtMs = nowMs
            wakeup.trySend(Unit)
        } else if (!paused && appliedPaused) {
            appliedPaused = false
            refreshOnResume?.let { displayedCues = it }
            refreshOnResume = null
            val started = pausedAtMs
            pausedAtMs = null
            if (started != null) {
                val pauseDurationMs = (nowMs - started).coerceAtLeast(0L)
                if (pauseDurationMs > 0L) {
                    for (entry in queue) {
                        entry.dueAtMs += pauseDurationMs
                    }
                }
            }
            wakeup.trySend(Unit)
        }
    }

    fun syncDelayMs(nextDelayMs: Long, paused: Boolean, currentFlowCues: List<TextCue>) {
        if (nextDelayMs == appliedDelayMs) return
        val previousDelayMs = appliedDelayMs
        appliedDelayMs = nextDelayMs
        refreshOnResume = if (paused && nextDelayMs <= 0L) currentFlowCues else null
        if (nextDelayMs <= 0L) {
            queue.clear()
            if (!paused) {
                displayedCues = currentFlowCues
            }
        } else if (previousDelayMs > 0L) {
            val deltaMs = nextDelayMs - previousDelayMs
            if (deltaMs != 0L) {
                for (entry in queue) {
                    entry.dueAtMs += deltaMs
                }
            }
        }
        // Preserve currently displayed cues while paused when adjusting delayMs.
        wakeup.trySend(Unit)
    }

    fun enqueueIncoming(incoming: List<TextCue>, nowMs: Long, delayMs: Long, paused: Boolean, seekGeneration: Int) {
        syncSeekGeneration(seekGeneration)
        syncPauseState(paused, nowMs)
        syncDelayMs(delayMs, paused, incoming)
        if (delayMs <= 0L) {
            queue.clear()
            if (paused && refreshOnResume != null) refreshOnResume = incoming else displayedCues = incoming
            return
        }
        val baseMs = if (appliedPaused) (pausedAtMs ?: nowMs) else nowMs
        // Collapse bursts into a single update while preserving each interval's original deadline.
        val last = queue.lastOrNull()
        if (last != null && baseMs + delayMs - last.dueAtMs in 0L..15L) {
            queue.removeLast()
            queue.addLast(last.copy(cues = incoming))
            wakeup.trySend(Unit)
            return
        }
        while (queue.size >= MAX_DELAYED_CUE_QUEUE_SIZE) {
            queue.removeFirst()
        }
        queue.addLast(DelayedCueEntry(dueAtMs = baseMs + delayMs, cues = incoming))
        wakeup.trySend(Unit)
    }

    fun close() {
        queue.clear()
        wakeup.close()
    }
}

@Composable
internal fun LiveSubtitleOverlayHost(
    viewModel: DialbirdStore,
    captionStyle: CaptionStylePrefs,
    isPaused: Boolean = false,
    seekGeneration: Int = 0,
    resetKey: Any? = null,
    modifier: Modifier = Modifier,
    clockMs: () -> Long = PlatformSystemInfo::elapsedRealtimeMs,
) {
    // Isolate HDR detection to this leaf so PlayerScreen never collects playbackEngine.slots.
    val isHdr by remember(viewModel) {
        viewModel.playbackEngine.slots
            .map { slots ->
                val hdr = slots[0]?.hdrFormat?.ifBlank { "SDR" } ?: "SDR"
                !hdr.equals("SDR", ignoreCase = true)
            }
            .distinctUntilChanged()
    }.collectAsStateMultiplatform(initial = false)

    LiveSubtitleOverlayContent(
        cuesFlow = viewModel.subtitleCues,
        captionStyle = captionStyle,
        isHdr = isHdr,
        isPaused = isPaused,
        seekGeneration = seekGeneration,
        resetKey = resetKey,
        modifier = modifier,
        clockMs = clockMs,
    )
}

@Composable
internal fun LiveSubtitleOverlayContent(
    cuesFlow: StateFlow<List<TextCue>>,
    captionStyle: CaptionStylePrefs,
    isHdr: Boolean = false,
    isPaused: Boolean = false,
    seekGeneration: Int = 0,
    resetKey: Any? = null,
    modifier: Modifier = Modifier,
    clockMs: () -> Long = PlatformSystemInfo::elapsedRealtimeMs,
) {
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val followSystem = remember(normalizedStyle) { PlayQualityPolicies.shouldFollowSystemCaptions(normalizedStyle) }
    val effectiveStyle = remember(normalizedStyle, isHdr) {
        if (!isHdr) normalizedStyle else normalizedStyle.copy(
            textColorArgb = captionForegroundForOutput(normalizedStyle.textColorArgb, isHdr),
        )
    }
    // UI-P1-11 + UI-PB-P1-8: Positive offsets delay cue presentation here with pause suspension
    // and seek discontinuity flushing; negative offsets are applied early inside IptvPlayerPool.
    val delayMs = CaptionStylePresets.cueOverlayDelayMs(normalizedStyle.offsetMs)
    val latestDelayMs = rememberUpdatedState(delayMs)
    val latestIsPaused = rememberUpdatedState(isPaused)
    val latestSeekGen = rememberUpdatedState(seekGeneration)
    val latestClockMs = rememberUpdatedState(clockMs)

    val delayState = remember(resetKey) {
        SubtitleDelayQueueState(
            initialCues = cuesFlow.value,
            initialDelayMs = delayMs,
            initialPaused = isPaused,
            initialSeekGen = seekGeneration,
            initialNowMs = clockMs(),
        )
    }
    DisposableEffect(delayState) {
        onDispose { delayState.close() }
    }

    LaunchedEffect(delayState, seekGeneration) {
        delayState.syncSeekGeneration(seekGeneration)
    }

    LaunchedEffect(delayState, isPaused) {
        delayState.syncPauseState(isPaused, latestClockMs.value())
    }

    LaunchedEffect(delayState, delayMs) {
        delayState.syncDelayMs(delayMs, latestIsPaused.value, cuesFlow.value)
    }

    LaunchedEffect(cuesFlow, delayState) {
        var sawFirstEmission = false
        cuesFlow.collect { incoming ->
            val isInitialEmpty = !sawFirstEmission && incoming.isEmpty()
            sawFirstEmission = true
            if (isInitialEmpty) return@collect
            delayState.enqueueIncoming(
                incoming = incoming,
                nowMs = latestClockMs.value(),
                delayMs = latestDelayMs.value,
                paused = latestIsPaused.value,
                seekGeneration = latestSeekGen.value,
            )
        }
    }

    LaunchedEffect(delayState) {
        while (true) {
            delayState.syncSeekGeneration(latestSeekGen.value)
            delayState.syncPauseState(latestIsPaused.value, latestClockMs.value())
            delayState.syncDelayMs(latestDelayMs.value, latestIsPaused.value, cuesFlow.value)
            if (delayState.appliedPaused || delayState.queue.isEmpty()) {
                val recv = delayState.wakeup.receiveCatching()
                if (recv.isClosed) break
                continue
            }
            val head = delayState.queue.first()
            val waitMs = head.dueAtMs - latestClockMs.value()
            if (waitMs <= 0L) {
                delayState.queue.removeFirst()
                delayState.displayedCues = head.cues
            } else {
                val recv = awaitWakeupOrDelay(waitMs, delayState.wakeup)
                if (recv?.isClosed == true) break
            }
        }
    }

    PlatformSubtitleOverlay(
        cues = delayState.displayedCues,
        captionStyle = effectiveStyle,
        systemCaptionStyleEnabled = followSystem,
        isHdr = isHdr,
        modifier = modifier,
    )
}

@Composable
internal fun formatSignedMsLabel(offsetMs: Int): String =
    if (offsetMs > 0) {
        stringResource(Res.string.common_ms_plus_short, offsetMs)
    } else {
        stringResource(Res.string.common_ms_short, offsetMs)
    }

@Composable
internal fun formatSignedMsLabel(offsetMs: Long): String = formatSignedMsLabel(offsetMs.toInt())

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleSyncControls(
    offsetMs: Long,
    onAdjustOffset: (Long) -> Unit,
    stepDeltasMs: List<Long> = CaptionStylePresets.OFFSET_STEP_DELTAS_MS,
    resetAccentTint: Color = com.dialbird.app.ui.theme.DialbirdLiveGreen,
    resetFocusRequester: FocusRequester? = null,
    onOpenEdgeSyncBar: (() -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        stepDeltasMs.forEach { delta ->
            if (delta == 0L) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_subtitle_sync_reset),
                    selected = offsetMs == 0L,
                    accentTint = resetAccentTint,
                    focusRequester = resetFocusRequester,
                    onClick = { onAdjustOffset(0L) },
                )
            } else {
                val lbl = formatSignedMsLabel(delta)
                DialbirdActionPill(label = lbl) {
                    val next = (offsetMs + delta).coerceIn(
                        CaptionStylePresets.MIN_OFFSET_MS,
                        CaptionStylePresets.MAX_OFFSET_MS,
                    )
                    onAdjustOffset(next)
                }
            }
        }
        if (onOpenEdgeSyncBar != null) {
            DialbirdActionPill(
                label = stringResource(Res.string.player_subtitle_sync_label),
                accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                onClick = onOpenEdgeSyncBar,
            )
        }
        trailingContent?.invoke()
    }
}

@Composable
internal fun EdgeSubtitleSyncBar(
    offsetMs: Long,
    onAdjustOffset: (Long) -> Unit,
    onDismiss: () -> Unit,
    resetFocusRequester: FocusRequester = remember { FocusRequester() },
    autoFocusOnShow: Boolean = true,
) {
    LaunchedEffect(autoFocusOnShow, resetFocusRequester) {
        if (autoFocusOnShow) {
            resetFocusRequester.requestFocusSafely()
        }
    }
    Column(
        modifier = Modifier
            .clip(PlayerHudCardShape)
            .background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.94f))
            .focusGroup()
            .pointerInput(Unit) { detectTapGestures(onTap = { }) }
            .border(1.dp, PlayerAccent, PlayerHudCardShape)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "${stringResource(Res.string.player_subtitle_sync_label)}: ${formatSignedMsLabel(offsetMs)}",
            color = PlayerWhite,
            style = TabularTextStyle,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
        SubtitleSyncControls(
            offsetMs = offsetMs,
            onAdjustOffset = onAdjustOffset,
            stepDeltasMs = EDGE_SUBTITLE_SYNC_DELTAS_MS,
            resetAccentTint = PlayerLiveGreen,
            resetFocusRequester = resetFocusRequester,
            trailingContent = {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_close),
                    accentTint = PlayerRose,
                    onClick = onDismiss,
                )
            },
        )
    }
}

/**
 * Races [wakeup] against `delay(waitMs)` rather than `withTimeoutOrNull` so Compose Desktop
 * virtual test clocks (`FlushCoroutineDispatcher`, which implements `scheduleResumeAfterDelay`
 * but delegates `invokeOnTimeout` to real wall time) advance cue delays deterministically.
 */
private suspend fun awaitWakeupOrDelay(waitMs: Long, wakeup: Channel<Unit>): ChannelResult<Unit>? = coroutineScope {
    val timer = launch { delay(waitMs) }
    try {
        select<ChannelResult<Unit>?> {
            wakeup.onReceiveCatching { res -> res }
            timer.onJoin { null }
        }
    } finally {
        timer.cancel()
    }
}
