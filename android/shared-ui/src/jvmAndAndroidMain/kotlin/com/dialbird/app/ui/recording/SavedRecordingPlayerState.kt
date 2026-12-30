package com.dialbird.app.ui.recording

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.SavedRecordingPlaybackState
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isEscapeKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaPauseKey
import com.dialbird.app.ui.isMediaPlayKey
import com.dialbird.app.ui.isMediaPlayPauseKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isSpaceKey
import com.dialbird.app.vm.DispatcharrPlayback
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun formatSpeedLabel(speed: Float): String =
    com.dialbird.app.ui.player.formatPlaybackSpeed(speed)

/**
 * Guards Dispatcharr server resume bookmarks against being overwritten when an initial seek fails
 * (e.g., player starts at 0:00 instead of [startMs]). Playback only counts as advancing once the
 * clock advances from near [startMs] (`>= startMs - 5_000L`), after an explicit seek, or when
 * [restart] was requested.
 */
internal class DispatcharrBookmarkTracker(
    private val startMs: Long,
    private val restart: Boolean,
) {
    private var previousMs: Long = if (restart) 0L else startMs.coerceAtLeast(0L)
    private var explicitSeekOccurred: Boolean = false
    private var awaitingPostSeekBaseline: Boolean = false
    var hasAdvanced: Boolean = false
        private set

    fun markExplicitSeek() {
        explicitSeekOccurred = true
        awaitingPostSeekBaseline = true
    }

    /** Returns true once on the tick that first proves valid clock advancement. */
    fun onTick(
        positionMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        hasError: Boolean,
    ): Boolean {
        if (hasAdvanced || hasError || !isPlaying || isBuffering) return false
        val safePos = positionMs.coerceAtLeast(0L)
        val minExpectedMs = if (restart || explicitSeekOccurred) {
            0L
        } else {
            (startMs - INITIAL_SEEK_TOLERANCE_MS).coerceAtLeast(0L)
        }
        if (safePos < minExpectedMs) {
            // Do not lower previousMs when initial seek failed or hasn't landed near startMs.
            return false
        }
        if (awaitingPostSeekBaseline) {
            previousMs = safePos
            awaitingPostSeekBaseline = false
            return false
        }
        if (safePos > previousMs) {
            previousMs = safePos
            hasAdvanced = true
            return true
        }
        previousMs = safePos
        return false
    }

    companion object {
        const val INITIAL_SEEK_TOLERANCE_MS = 5_000L
    }
}

internal fun resolveSeekToCumulativeMs(
    multipartTimeline: MultipartTimeline,
    snap: SavedRecordingPlaybackState,
    trackedPartCount: Int,
    targetCumMs: Long,
): Pair<Int, Long>? {
    multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
    val partIdx = snap.currentPartIndex.coerceIn(0, (trackedPartCount - 1).coerceAtLeast(0))
    val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
    if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
    return multipartTimeline.resolvePartAndOffset(targetCumMs)
}

internal fun resolveRelativeSeekCumulativeMs(
    multipartTimeline: MultipartTimeline,
    snap: SavedRecordingPlaybackState,
    trackedPartCount: Int,
    deltaMs: Long,
): Pair<Int, Long> {
    multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
    val partIdx = snap.currentPartIndex.coerceIn(0, (trackedPartCount - 1).coerceAtLeast(0))
    val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
    if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
    return multipartTimeline.resolveRelativeJump(
        currentPartIndex = partIdx,
        currentPartPosMs = snap.currentPositionMs.coerceAtLeast(0L),
        deltaMs = deltaMs,
    )
}

internal fun persistSavedRecordingProgress(
    completed: Boolean,
    player: PlatformSavedRecordingPlayer,
    serverSession: DispatcharrPlayback?,
    serverPlayed: Boolean,
    overrideUris: List<String>?,
    restart: Boolean,
    localRestartCleared: Boolean,
    multipartTimeline: MultipartTimeline,
    trackedPartCount: Int,
    item: Recording,
    profileId: String,
    viewModel: DialbirdStore,
) {
    if (completed) return
    val snap = player.state.value
    if (serverSession != null) {
        if (serverPlayed && !snap.hasError && !snap.isBuffering) {
            viewModel.dvr.saveDispatcharrProgress(serverSession, snap.currentPositionMs, snap.durationMs, snap.isEnded)
        }
        return
    }
    if (overrideUris != null) return
    // When opened via "Start over", keep the prior local bookmark untouched until playback actually advances.
    if (restart && !localRestartCleared) return
    multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
    val partCount = maxOf(1, trackedPartCount)
    val partIdx = snap.currentPartIndex.coerceIn(0, partCount - 1)
    val partPos = snap.currentPositionMs.coerceAtLeast(0L)
    val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
    if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
    val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, partPos) ?: partPos
    val isActive = item.status == Recording.ACTIVE
    val totalDur = if (isActive) 0L else multipartTimeline.totalDurationMs()
    val isLastPart = partIdx >= partCount - 1 && !isActive
    if (partPos >= 5_000L || cumPos >= 5_000L || partIdx > 0) {
        viewModel.saveRecordingWatchProgress(
            recording = item,
            positionMs = cumPos,
            durationMs = totalDur,
            partIndex = partIdx,
            partPositionMs = partPos,
            isLastPart = isLastPart,
            profileId = profileId,
        )
    }
}

/**
 * M117: Anchors chase-play part discovery on the last committed URI rather than list size so
 * a transient NAS lead part appearing or disappearing never duplicates, skips, or shifts parts.
 */
internal fun computeAppendedParts(
    committed: List<String>,
    refreshed: List<String>,
): List<String> {
    if (refreshed.isEmpty()) return emptyList()
    val last = committed.lastOrNull() ?: return refreshed.distinct()
    val anchor = refreshed.lastIndexOf(last)
    if (anchor < 0 || anchor + 1 >= refreshed.size) return emptyList()
    val seen = HashSet(committed)
    val added = ArrayList<String>(refreshed.size - anchor - 1)
    for (i in anchor + 1 until refreshed.size) {
        val candidate = refreshed[i]
        if (seen.add(candidate)) added.add(candidate)
    }
    return added
}

internal fun handleSavedPlayerPreviewKeyEvent(
    ev: KeyEvent,
    activeAdBreak: AdBreakMarker?,
    playbackError: Boolean,
    controlsVisible: Boolean,
    osdKeepAlive: Channel<Unit>,
    player: PlatformSavedRecordingPlayer,
    onSkipActiveAdBreak: (AdBreakMarker) -> Boolean,
    onBumpOsd: () -> Unit,
    onBack: () -> Unit,
    onStepCoalescedSeek: (deltaMs: Long, isRepeat: Boolean) -> Unit,
    onFlushCoalescedSeek: () -> Unit,
    desktopSeekKeys: Boolean = false,
    showSpeedPicker: Boolean = false,
    hasTrackMenu: Boolean = false,
    coalescedSeekActive: Boolean = false,
    isSurfaceFocused: Boolean = false,
    spacePressArmed: BooleanArray? = null,
): Boolean {
    val isDown = ev.type == KeyEventType.KeyDown
    val isUp = ev.type == KeyEventType.KeyUp
    val repeatCount = ev.dialbirdRepeatCount
    val isCanceled = ev.dialbirdIsCanceled
    val allowDesktopSeek = desktopSeekKeys && !showSpeedPicker && !hasTrackMenu &&
        (!controlsVisible || coalescedSeekActive)
    if (activeAdBreak != null && !playbackError && isDown && repeatCount == 0 &&
        (ev.isMediaFastForwardKey() || (isConfirmKey(ev.key) && !controlsVisible))
    ) {
        if (onSkipActiveAdBreak(activeAdBreak)) {
            return true
        }
        if (isConfirmKey(ev.key) && !controlsVisible) {
            onBumpOsd()
            return true
        }
    }
    if (controlsVisible && !playbackError && isDown &&
        (ev.isDpadUpKey() || ev.isDpadDownKey() || ev.isDpadLeftKey() || ev.isDpadRightKey() || isConfirmKey(ev.key))
    ) {
        osdKeepAlive.trySend(Unit)
    }
    return when {
        ev.isEscapeKey() -> {
            if (isUp && !isCanceled) {
                onBack()
            }
            true
        }
        ev.isSpaceKey() -> {
            // UI-10: Only intercept Spacebar when the video surface holds focus; yield to focused controls/menus.
            val canToggleBySpace = isSurfaceFocused && !controlsVisible && !showSpeedPicker &&
                !hasTrackMenu && activeAdBreak == null && !playbackError
            if (!canToggleBySpace) {
                spacePressArmed?.set(0, false)
                false
            } else {
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (repeatCount == 0) spacePressArmed?.set(0, true)
                    }
                    KeyEventType.KeyUp -> {
                        val armed = spacePressArmed?.get(0) ?: true
                        spacePressArmed?.set(0, false)
                        if (armed && !isCanceled) {
                            player.setPlayWhenReady(!player.state.value.playWhenReady)
                            onBumpOsd()
                        }
                    }
                }
                true
            }
        }
        ev.isMediaPlayPauseKey() -> {
            if (isUp && !isCanceled && !playbackError) {
                player.setPlayWhenReady(!player.state.value.playWhenReady)
                onBumpOsd()
            }
            true
        }
        ev.isMediaPlayKey() -> {
            if (isDown && !playbackError) {
                player.play()
                onBumpOsd()
            }
            true
        }
        ev.isMediaPauseKey() -> {
            if (isDown && !playbackError) {
                player.pause()
                onBumpOsd()
            }
            true
        }
        ev.isMediaFastForwardKey() || (allowDesktopSeek && ev.isDpadRightKey()) -> {
            if (!playbackError) {
                when {
                    isDown -> onStepCoalescedSeek(15_000L, repeatCount > 0)
                    isUp && !isCanceled -> onFlushCoalescedSeek()
                }
            }
            true
        }
        ev.isMediaRewindKey() || (allowDesktopSeek && ev.isDpadLeftKey()) -> {
            if (!playbackError) {
                when {
                    isDown -> onStepCoalescedSeek(-15_000L, repeatCount > 0)
                    isUp && !isCanceled -> onFlushCoalescedSeek()
                }
            }
            true
        }
        !controlsVisible && !playbackError && isDown && repeatCount == 0 &&
            (ev.isDpadUpKey() || ev.isDpadDownKey() || ev.isDpadLeftKey() || ev.isDpadRightKey() || isConfirmKey(ev.key)) -> {
            onBumpOsd()
            true
        }
        else -> false
    }
}

@Composable
internal fun SavedPlayerProgressTracker(
    player: PlatformSavedRecordingPlayer,
    sessionKey: Any,
    itemId: String,
    restart: Boolean,
    overrideUris: List<String>?,
    serverSession: DispatcharrPlayback?,
    bookmarkTracker: DispatcharrBookmarkTracker?,
    multipartTimeline: MultipartTimeline,
    trackedPartCountState: State<Int>,
    committedPartCountProvider: () -> Int,
    isGrowingState: State<Boolean>,
    wasEverGrowingState: State<Boolean>,
    localRestartClearedState: State<Boolean>,
    adMarkers: List<AdBreakMarker>,
    commercialSkipMode: CommercialSkipMode,
    skippedBreakStarts: MutableList<Long>,
    viewModel: DialbirdStore,
    onPersistProgress: () -> Unit,
    onClearLocalProgress: () -> Unit,
    onAppendNewlyResolvedParts: suspend () -> Int,
    onCompletedChanged: (Boolean) -> Unit,
    onServerPlayed: () -> Unit,
    onLocalRestartCleared: () -> Unit,
    onActiveAdBreakChanged: (AdBreakMarker?) -> Unit,
    onAdSkippedBannerShown: () -> Unit,
) {
    val latestPersist = rememberUpdatedState(onPersistProgress)
    val latestClearLocal = rememberUpdatedState(onClearLocalProgress)
    val latestAppendParts = rememberUpdatedState(onAppendNewlyResolvedParts)
    val latestCompleted = rememberUpdatedState(onCompletedChanged)
    val latestServerPlayed = rememberUpdatedState(onServerPlayed)
    val latestLocalRestartCleared = rememberUpdatedState(onLocalRestartCleared)
    val latestAdBreak = rememberUpdatedState(onActiveAdBreakChanged)
    val latestAdSkippedBanner = rememberUpdatedState(onAdSkippedBannerShown)

    // Keep MultipartTimeline synchronized with part durations without recomposing SavedPlayer.
    LaunchedEffect(player, multipartTimeline) {
        player.state
            .map { it.partDurationsMs }
            .distinctUntilChanged()
            .collect { durations ->
                multipartTimeline.syncFromPartDurations(durations)
            }
    }

    // Track play -> pause transitions to flush progress immediately without recomposing SavedPlayer.
    LaunchedEffect(player, sessionKey) {
        var wasPlaying = false
        player.state
            .map { it.isPlaying }
            .distinctUntilChanged()
            .collect { playingNow ->
                if (playingNow) {
                    latestCompleted.value(false)
                } else if (wasPlaying) {
                    latestPersist.value()
                }
                wasPlaying = playingNow
            }
    }

    // Completion & ACTIVE -> COMPLETE final-part race handling: before marking completed or
    // clearing local progress, perform one final URI resolution pass and continue playback if a
    // final rotated TS part appeared.
    LaunchedEffect(player, sessionKey, serverSession, overrideUris) {
        combine(
            player.state.map { it.isEnded }.distinctUntilChanged(),
            snapshotFlow { isGrowingState.value }.distinctUntilChanged(),
        ) { ended, growing -> ended to growing }
            .distinctUntilChanged()
            .collect { (ended, growing) ->
                if (!ended) return@collect
                if (serverSession != null) {
                    latestPersist.value()
                } else if (!growing) {
                    val appendedAtIndex = if (wasEverGrowingState.value && overrideUris == null) {
                        latestAppendParts.value()
                    } else {
                        -1
                    }
                    val snapAfter = player.state.value
                    if (appendedAtIndex < 0 && !snapAfter.isEnded) {
                        return@collect
                    }
                    val nextUnplayedPart = when {
                        appendedAtIndex >= 0 -> appendedAtIndex
                        else -> {
                            val curIdx = snapAfter.currentPartIndex.coerceAtLeast(0)
                            val count = maxOf(trackedPartCountState.value, committedPartCountProvider())
                            if (curIdx + 1 < count) curIdx + 1 else -1
                        }
                    }
                    if (nextUnplayedPart >= 0) {
                        player.seekTo(nextUnplayedPart, 0L)
                        player.play()
                    } else {
                        latestCompleted.value(true)
                        latestClearLocal.value()
                    }
                }
            }
    }

    // READY may precede any real playback. Never replace a Dispatcharr bookmark until playback
    // genuinely advances from near session.startMs (or after explicit seek / restart).
    LaunchedEffect(player, serverSession, bookmarkTracker) {
        val session = serverSession ?: return@LaunchedEffect
        val tracker = bookmarkTracker ?: return@LaunchedEffect
        while (!tracker.hasAdvanced) {
            delay(250L)
            val snap = player.state.value
            if (tracker.onTick(snap.currentPositionMs, snap.isPlaying, snap.isBuffering, snap.hasError)) {
                if (session.restart) {
                    viewModel.dvr.saveDispatcharrProgress(session, 0L, 0L, ended = false, restart = true)
                }
                latestServerPlayed.value()
            }
        }
    }

    // Local "Start over" clears the existing watch bookmark only once playback actually starts
    // and advances, so an unreachable NAS or decode error preserves the resume position.
    LaunchedEffect(player, sessionKey, restart, serverSession, overrideUris) {
        if (serverSession != null || overrideUris != null || !restart) return@LaunchedEffect
        var previous = 0L
        while (!localRestartClearedState.value) {
            delay(250L)
            val snap = player.state.value
            if (snap.hasError || !snap.isPlaying || snap.isBuffering) continue
            val pos = snap.currentPositionMs.coerceAtLeast(0L)
            if (pos > previous || snap.currentPartIndex > 0) {
                latestClearLocal.value()
                latestLocalRestartCleared.value()
                break
            }
            previous = pos
        }
    }

    // Periodic progress persistence every 5s while actively playing.
    LaunchedEffect(player, itemId) {
        while (true) {
            delay(5_000L)
            if (player.state.value.isPlaying) {
                latestPersist.value()
            }
        }
    }

    // Commercial break marker watcher.
    LaunchedEffect(player, adMarkers, commercialSkipMode) {
        if (adMarkers.isEmpty() || commercialSkipMode == CommercialSkipMode.OFF) {
            latestAdBreak.value(null)
            return@LaunchedEffect
        }
        var offsets = multipartTimeline.partStartsMs()
        var resolvedMarkers = CommercialSkipMarkers.resolveForTimeline(adMarkers, offsets.dropLast(1))
        while (true) {
            val snap = player.state.value
            if (snap.isPlaying || commercialSkipMode == CommercialSkipMode.PROMPT) {
                multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
                val partCount = trackedPartCountState.value.coerceAtLeast(1)
                val partIdx = snap.currentPartIndex.coerceIn(0, (partCount - 1).coerceAtLeast(0))
                val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, snap.currentPositionMs.coerceAtLeast(0L))
                if (cumPos == null) {
                    latestAdBreak.value(null)
                } else {
                    val currentOffsets = multipartTimeline.partStartsMs()
                    if (currentOffsets !== offsets) {
                        offsets = currentOffsets
                        resolvedMarkers = CommercialSkipMarkers.resolveForTimeline(adMarkers, offsets.dropLast(1))
                    }
                    val match = CommercialSkipMarkers.findActiveBreak(resolvedMarkers, cumPos)
                    if (match != null && commercialSkipMode == CommercialSkipMode.AUTO_SKIP && match.startMs !in skippedBreakStarts) {
                        val target = multipartTimeline.resolvePartAndOffset(match.endMs)
                        if (target != null) {
                            skippedBreakStarts.add(match.startMs)
                            player.seekTo(target.first, target.second)
                            latestAdSkippedBanner.value()
                        }
                        latestAdBreak.value(null)
                    } else {
                        latestAdBreak.value(if (commercialSkipMode == CommercialSkipMode.PROMPT) match else null)
                    }
                }
            }
            delay(500L)
        }
    }
}

/**
 * TV focus handoffs invoked inside `BoxWithConstraints` (a SubcomposeLayout) so target
 * [FocusRequester]s attached inside `SavedPlayerTransportBar`/`SavedPlayerTopBar` are guaranteed
 * to be composed before `requestFocus()` runs.
 */
@Composable
internal fun SavedPlayerTvFocusEffects(
    sessionKey: Any,
    isTvDevice: Boolean,
    controlsVisible: Boolean,
    playbackError: Boolean,
    topBarFocused: Boolean,
    bottomControlsFocused: Boolean,
    activeAdBreak: AdBreakMarker?,
    playPauseFocus: FocusRequester,
    surfaceFocusRequester: FocusRequester,
    errorBackFocus: FocusRequester,
    skipAdFocus: FocusRequester,
) {
    val hadAdBreak = remember(sessionKey) { BooleanArray(1) }
    val latestTopBarFocused = rememberUpdatedState(topBarFocused)
    val latestBottomControlsFocused = rememberUpdatedState(bottomControlsFocused)
    val latestActiveAdBreak = rememberUpdatedState(activeAdBreak)
    val latestPlaybackError = rememberUpdatedState(playbackError)
    val latestIsTvDevice = rememberUpdatedState(isTvDevice)

    LaunchedEffect(controlsVisible, isTvDevice, playbackError) {
        if (playbackError) return@LaunchedEffect
        delay(40L)
        if (controlsVisible) {
            if (isTvDevice && !latestTopBarFocused.value && !latestBottomControlsFocused.value) {
                repeat(4) {
                    if (runCatching { playPauseFocus.requestFocus() }.getOrDefault(false)) {
                        return@LaunchedEffect
                    }
                    withFrameNanos { }
                }
            }
        } else if (latestActiveAdBreak.value == null) {
            repeat(4) {
                if (runCatching { surfaceFocusRequester.requestFocus() }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
                withFrameNanos { }
            }
        }
    }
    LaunchedEffect(activeAdBreak != null, isTvDevice, controlsVisible) {
        val hasAd = activeAdBreak != null
        if (hadAdBreak[0] && !hasAd && isTvDevice &&
            !latestTopBarFocused.value && !latestBottomControlsFocused.value && !latestPlaybackError.value
        ) {
            delay(40L)
            val target = if (controlsVisible) playPauseFocus else surfaceFocusRequester
            repeat(4) {
                if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                    hadAdBreak[0] = false
                    return@LaunchedEffect
                }
                withFrameNanos { }
            }
        }
        hadAdBreak[0] = hasAd
    }
    LaunchedEffect(playbackError, isTvDevice) {
        if (playbackError && isTvDevice) {
            delay(40L)
            runCatching { errorBackFocus.requestFocus() }
        }
    }
    LaunchedEffect(activeAdBreak?.startMs, controlsVisible) {
        if (activeAdBreak != null && !controlsVisible && latestIsTvDevice.value) {
            delay(40L)
            runCatching { skipAdFocus.requestFocus() }
        }
    }
}
