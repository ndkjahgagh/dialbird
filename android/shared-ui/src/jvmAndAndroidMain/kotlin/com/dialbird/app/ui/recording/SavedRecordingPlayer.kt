package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalSavedRecordingPlayerFactory
import com.dialbird.app.ui.NoopSavedRecordingPlayer
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformDialogDecorEffect
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.PlatformLifecycleObserver
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedVideoSurface
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.player.CoalescedSeekController
import com.dialbird.app.ui.player.awaitKeepAliveOrDelay
import com.dialbird.app.ui.player.rememberVideoPalette
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.recordings_seek_unavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@Immutable
private data class SavedPlayerPrefs(
    val isTvDevice: Boolean,
    val commercialSkipMode: CommercialSkipMode,
    val commercialJumpSec: Int,
    val parentalUnlocked: Boolean,
)

@Immutable
private data class SavedPlayerLifecycleFlags(
    val isPlaying: Boolean = false,
    val hasError: Boolean = false,
)

@Composable
internal fun SavedPlayer(
    item: Recording,
    viewModel: DialbirdStore,
    profileId: String,
    restart: Boolean = false,
    overrideUris: List<String>? = null,
    serverSession: DispatcharrPlayback? = null,
    httpHeaders: Map<String, String> = emptyMap(),
    allowedHttpOriginBaseUrl: String? = null,
    onClose: () -> Unit,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val playerFactory = LocalSavedRecordingPlayerFactory.current
    val initialPrefs = remember(viewModel) {
        val s = viewModel.uiState.value
        SavedPlayerPrefs(
            isTvDevice = s.isTvDevice,
            commercialSkipMode = s.commercialSkipMode,
            commercialJumpSec = s.commercialJumpSec,
            parentalUnlocked = s.parent.enabled && s.parent.unlocked,
        )
    }
    val prefsFlow = remember(viewModel) {
        viewModel.uiState
            .map { s ->
                SavedPlayerPrefs(
                    isTvDevice = s.isTvDevice,
                    commercialSkipMode = s.commercialSkipMode,
                    commercialJumpSec = s.commercialJumpSec,
                    parentalUnlocked = s.parent.enabled && s.parent.unlocked,
                )
            }
            .distinctUntilChanged()
    }
    val prefs by prefsFlow.collectAsStateMultiplatform(initial = initialPrefs)
    val playbackPalette = rememberVideoPalette()
    val urisState by produceState<List<String>?>(
        initialValue = overrideUris,
        key1 = item.id,
        key2 = item.safDocumentUri,
        key3 = item.smbRelativePath to overrideUris,
    ) {
        value = overrideUris ?: withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUriStrings(item) }
    }
    val uris = urisState
    // D03: Bind dark video palette once at the SavedPlayer boundary so opening, unavailable,
    // decode-error, buffering spinner, and transport controls all stay dark even in Light mode.
    CompositionLocalProvider(
        LocalDialbirdColors provides playbackPalette,
        LocalVideoOverlaySurface provides true,
    ) {
        when {
            uris == null -> SavedPlayerOpeningOverlay(overlayTextColor = playbackPalette.overlayText)
            uris.isEmpty() -> SavedPlayerUnavailableOverlay(isTvDevice = prefs.isTvDevice, onClose = onClose)
            else -> {
                val sessionKey = item.id to serverSession
                val adMarkers = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson) }
                var activeAdBreak by remember(sessionKey) { mutableStateOf<AdBreakMarker?>(null) }
                val skippedBreakStarts = remember(sessionKey) { mutableStateListOf<Long>() }
                var adSkippedBannerVisible by remember(sessionKey) { mutableStateOf(false) }
                val initialProgress = remember(item.id, profileId, restart, overrideUris) {
                    if (restart || overrideUris != null) null else viewModel.getSavedWatchProgress("recording", item.id)
                }
                val multipartTimeline = remember(sessionKey) { MultipartTimeline(uris.size) }
                var trackedUris by remember(sessionKey) { mutableStateOf(uris) }
                val committedUris = remember(sessionKey) { ArrayList(uris) }
                val latestTrackedUris = rememberUpdatedState(trackedUris)
                val latestItem = rememberUpdatedState(item)
                val partAppendMutex = remember(sessionKey) { Mutex() }

                LaunchedEffect(adSkippedBannerVisible) {
                    if (adSkippedBannerVisible) {
                        delay(2_500L)
                        adSkippedBannerVisible = false
                    }
                }

                val isGrowingState = rememberUpdatedState(item.status == Recording.ACTIVE)
                var wasEverGrowing by remember(sessionKey) { mutableStateOf(item.status == Recording.ACTIVE) }
                if (item.status == Recording.ACTIVE && !wasEverGrowing) {
                    wasEverGrowing = true
                }

                PlatformRepeatWhileStarted(
                    key1 = item.id,
                    key2 = item.status,
                    key3 = item.sourceId,
                ) {
                    if (item.status == Recording.ACTIVE && item.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                        while (true) {
                            delay(20_000L)
                            viewModel.syncSharedNasDvrLibrary(silent = true)
                        }
                    }
                }

                var playbackSpeed by remember(sessionKey) { mutableFloatStateOf(1.0f) }
                var showSpeedPicker by remember(sessionKey) { mutableStateOf(false) }
                var topBarFocused by remember(sessionKey) { mutableStateOf(false) }
                var bottomControlsFocused by remember(sessionKey) { mutableStateOf(false) }
                var isScrubbing by remember(sessionKey) { mutableStateOf(false) }
                var completed by remember(sessionKey) { mutableStateOf(false) }
                var serverPlayed by remember(sessionKey) { mutableStateOf(false) }
                var localRestartCleared by remember(sessionKey) { mutableStateOf(!restart) }
                val bookmarkTracker = remember(sessionKey) {
                    serverSession?.let { DispatcharrBookmarkTracker(startMs = it.startMs, restart = it.restart) }
                }

                val player: PlatformSavedRecordingPlayer = remember(sessionKey, httpHeaders, allowedHttpOriginBaseUrl, playerFactory) {
                    playerFactory?.createForSplitGrowing(
                        channelId = item.channelId.ifBlank { null },
                        smbRelativePath = item.smbRelativePath.orEmpty(),
                        expectedTargetId = item.smbTargetId.orEmpty(),
                        isGrowingProvider = { isGrowingState.value },
                        // M130: Once a split recording adds an internal fallback part (index >= 1), part 0 (SMB/SAF)
                        // is final and must return EOF promptly instead of polling for up to 10 minutes.
                        isExternalPartGrowingProvider = { isGrowingState.value && latestTrackedUris.value.size == 1 },
                        httpHeaders = httpHeaders,
                        allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
                    ) ?: NoopSavedRecordingPlayer()
                }

                // Isolate high-frequency position/duration/buffering updates from the SavedPlayer root so
                // PlatformSavedVideoSurface and BoxWithConstraints never recompose on position ticks.
                val lifecycleFlagsFlow = remember(player) {
                    player.state
                        .map { SavedPlayerLifecycleFlags(isPlaying = it.isPlaying, hasError = it.hasError) }
                        .distinctUntilChanged()
                }
                val lifecycleFlags by lifecycleFlagsFlow.collectAsStateMultiplatform(
                    initial = remember(player) {
                        val s = player.state.value
                        SavedPlayerLifecycleFlags(isPlaying = s.isPlaying, hasError = s.hasError)
                    },
                )
                val isPlaying = lifecycleFlags.isPlaying
                val playbackError = lifecycleFlags.hasError

                suspend fun appendNewlyResolvedParts(): Int = partAppendMutex.withLock {
                    if (overrideUris != null) return@withLock -1
                    val refreshed = withContext(Dispatchers.IO) { viewModel.resolveRecordingPlaybackUriStrings(latestItem.value) }
                    val added = computeAppendedParts(committedUris, refreshed)
                    if (added.isNotEmpty()) {
                        val oldSize = committedUris.size
                        committedUris.addAll(added)
                        val snapshot = committedUris.toList()
                        multipartTimeline.expandTo(snapshot.size)
                        withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, snapshot) }
                        player.appendMediaItems(added)
                        trackedUris = snapshot
                        oldSize
                    } else {
                        -1
                    }
                }

                LaunchedEffect(sessionKey, uris, platformUi) {
                    partAppendMutex.withLock {
                        val added = computeAppendedParts(committedUris, uris)
                        if (added.isNotEmpty()) {
                            committedUris.addAll(added)
                            val snapshot = committedUris.toList()
                            multipartTimeline.expandTo(snapshot.size)
                            withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, snapshot) }
                            player.appendMediaItems(added)
                            trackedUris = snapshot
                        } else {
                            val snapshot = committedUris.toList()
                            multipartTimeline.expandTo(snapshot.size)
                            withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, snapshot) }
                        }
                    }
                }

                // Follow newly rotated progressive capture parts dynamically during live chase-play, and run
                // one final resolution pass when ACTIVE transitions to COMPLETE/PARTIAL so final rotated parts
                // are never missed.
                LaunchedEffect(player, item.id, item.status, overrideUris, platformUi) {
                    if (overrideUris != null) return@LaunchedEffect
                    if (item.status == Recording.ACTIVE) {
                        while (isGrowingState.value) {
                            delay(4_000L)
                            val appendedAt = appendNewlyResolvedParts()
                            if (appendedAt < 0) {
                                val snapshot = partAppendMutex.withLock { committedUris.toList() }
                                withContext(Dispatchers.IO) {
                                    com.dialbird.app.ui.prefillLocalRecordingParts(multipartTimeline, snapshot, lastPartOnly = true)
                                }
                            }
                        }
                    } else if (wasEverGrowing) {
                        val appendedAtIndex = appendNewlyResolvedParts()
                        if (appendedAtIndex < 0) {
                            val snapshot = partAppendMutex.withLock { committedUris.toList() }
                            withContext(Dispatchers.IO) { platformUi.prefillMultipartTimeline(multipartTimeline, snapshot) }
                        }
                        if (appendedAtIndex >= 0 && player.state.value.isEnded) {
                            player.seekTo(appendedAtIndex, 0L)
                            player.play()
                        }
                    }
                }

                val seekUnavailable = stringResource(Res.string.recordings_seek_unavailable)
                fun seekToCumulativeMs(targetCumMs: Long): Boolean {
                    val resolved = resolveSeekToCumulativeMs(
                        multipartTimeline = multipartTimeline,
                        snap = player.state.value,
                        trackedPartCount = latestTrackedUris.value.size,
                        targetCumMs = targetCumMs,
                    ) ?: run {
                        viewModel.showToast(seekUnavailable)
                        return false
                    }
                    bookmarkTracker?.markExplicitSeek()
                    player.seekTo(resolved.first, resolved.second)
                    return true
                }

                fun seekRelativeCumulativeMs(deltaMs: Long) {
                    val (targetPart, targetOffset) = resolveRelativeSeekCumulativeMs(
                        multipartTimeline = multipartTimeline,
                        snap = player.state.value,
                        trackedPartCount = latestTrackedUris.value.size,
                        deltaMs = deltaMs,
                    )
                    bookmarkTracker?.markExplicitSeek()
                    player.seekTo(targetPart, targetOffset)
                }

                fun skipActiveAdBreak(ad: AdBreakMarker): Boolean {
                    if (!seekToCumulativeMs(ad.endMs)) return false
                    if (ad.startMs !in skippedBreakStarts) skippedBreakStarts.add(ad.startMs)
                    activeAdBreak = null
                    adSkippedBannerVisible = true
                    return true
                }

                fun persistProgressNow() {
                    persistSavedRecordingProgress(
                        completed = completed,
                        player = player,
                        serverSession = serverSession,
                        serverPlayed = serverPlayed,
                        overrideUris = overrideUris,
                        restart = restart,
                        localRestartCleared = localRestartCleared,
                        multipartTimeline = multipartTimeline,
                        trackedPartCount = latestTrackedUris.value.size,
                        item = latestItem.value,
                        profileId = profileId,
                        viewModel = viewModel,
                    )
                }

                fun clearLocalProgress() {
                    if (overrideUris == null) {
                        viewModel.clearWatchProgress(PlaybackProgressEntity.buildKey("recording", item.id), profileId)
                    }
                }

                SavedPlayerProgressTracker(
                    player = player,
                    sessionKey = sessionKey,
                    itemId = item.id,
                    restart = restart,
                    overrideUris = overrideUris,
                    serverSession = serverSession,
                    bookmarkTracker = bookmarkTracker,
                    multipartTimeline = multipartTimeline,
                    trackedPartCountState = rememberUpdatedState(trackedUris.size),
                    committedPartCountProvider = { committedUris.size },
                    isGrowingState = isGrowingState,
                    wasEverGrowingState = rememberUpdatedState(wasEverGrowing),
                    localRestartClearedState = rememberUpdatedState(localRestartCleared),
                    adMarkers = adMarkers,
                    commercialSkipMode = prefs.commercialSkipMode,
                    skippedBreakStarts = skippedBreakStarts,
                    viewModel = viewModel,
                    onPersistProgress = ::persistProgressNow,
                    onClearLocalProgress = ::clearLocalProgress,
                    onAppendNewlyResolvedParts = ::appendNewlyResolvedParts,
                    onCompletedChanged = { completed = it },
                    onServerPlayed = { serverPlayed = true },
                    onLocalRestartCleared = { localRestartCleared = true },
                    onActiveAdBreakChanged = { activeAdBreak = it },
                    onAdSkippedBannerShown = { adSkippedBannerVisible = true },
                )

                var isDisposed by remember(player, sessionKey) { mutableStateOf(false) }
                PlatformLifecycleObserver(
                    onStop = {
                        if (!isDisposed) {
                            persistProgressNow()
                            player.pause()
                        }
                    },
                )
                DisposableEffect(player, sessionKey) {
                    isDisposed = false
                    viewModel.setSavedRecordingOpen(true)
                    val startPart = (initialProgress?.partIndex ?: 0).coerceIn(0, (uris.size - 1).coerceAtLeast(0))
                    val startPos = when {
                        serverSession != null -> serverSession.startMs
                        initialProgress == null -> 0L
                        initialProgress.partPositionMs > 0L || initialProgress.partIndex > 0 -> initialProgress.partPositionMs.coerceAtLeast(0L)
                        else -> initialProgress.positionMs.coerceAtLeast(0L)
                    }
                    player.setMediaItems(uris, startPart, startPos)
                    player.setPlaybackSpeed(playbackSpeed)
                    player.prepareAndPlay()
                    onDispose {
                        isDisposed = true
                        persistProgressNow()
                        player.release()
                        viewModel.setSavedRecordingPlaying(false)
                        viewModel.setSavedRecordingOpen(false)
                    }
                }
                LaunchedEffect(player, playbackSpeed) {
                    runCatching { player.setPlaybackSpeed(playbackSpeed) }
                }

                val scope = rememberCoroutineScope()
                val seekCoalescer = remember(sessionKey) { CoalescedSeekController() }
                var coalescedSeekTargetCumMs by remember(sessionKey) { mutableStateOf<Long?>(null) }
                var coalescedSeekJob by remember(sessionKey) { mutableStateOf<Job?>(null) }
                val tvTimelineFocusRequester = remember { FocusRequester() }
                var controlsVisible by remember(sessionKey) { mutableStateOf(true) }
                val surfaceFocusRequester = remember { FocusRequester() }
                val playPauseFocus = remember { FocusRequester() }
                val skipAdFocus = remember { FocusRequester() }
                val speedToggleFocus = remember { FocusRequester() }
                val errorBackFocus = remember { FocusRequester() }
                val osdKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
                fun bumpOsd() {
                    controlsVisible = true
                    osdKeepAlive.trySend(Unit)
                }

                fun flushCoalescedSeek() {
                    coalescedSeekJob?.cancel()
                    coalescedSeekJob = null
                    if (!seekCoalescer.isActive) {
                        coalescedSeekTargetCumMs = null
                        return
                    }
                    val wasRelativeMode = seekCoalescer.isLiveTimeshift
                    if (wasRelativeMode) {
                        val delta = seekCoalescer.consumeCommitDelta()
                        coalescedSeekTargetCumMs = null
                        if (delta != null) {
                            seekRelativeCumulativeMs(delta)
                        }
                    } else {
                        val target = seekCoalescer.consumeCommitTarget()
                        coalescedSeekTargetCumMs = null
                        if (target != null) {
                            seekToCumulativeMs(target)
                        }
                    }
                }

                fun stepCoalescedSeek(deltaMs: Long, isRepeat: Boolean) {
                    bumpOsd()
                    val snap = player.state.value
                    multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
                    val partIdx = snap.currentPartIndex.coerceIn(0, (latestTrackedUris.value.size - 1).coerceAtLeast(0))
                    val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
                    if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
                    val curCumMs = multipartTimeline.cumulativePositionMsOrNull(partIdx, snap.currentPositionMs.coerceAtLeast(0L))
                        ?: snap.currentPositionMs.coerceAtLeast(0L)
                    val totalDurMs = multipartTimeline.totalDurationMs()
                    val useRelative = totalDurMs <= 0L
                    val previewTarget = seekCoalescer.step(
                        currentPosMs = curCumMs,
                        durationMs = totalDurMs,
                        deltaMs = deltaMs,
                        isLiveTimeshift = useRelative,
                    )
                    coalescedSeekTargetCumMs = if (useRelative) null else previewTarget
                    coalescedSeekJob?.cancel()
                    val delayMs = if (isRepeat) 240L else 420L
                    coalescedSeekJob = scope.launch {
                        delay(delayMs)
                        flushCoalescedSeek()
                    }
                }

                DisposableEffect(sessionKey) {
                    onDispose {
                        coalescedSeekJob?.cancel()
                        coalescedSeekJob = null
                        seekCoalescer.cancel()
                    }
                }

                // Only suspend auto-hide for active modal/scrubbing/pause/error — never merely because
                // default TV focus sits on playPauseFocus inside the bottom controls.
                val suspendAutoHide = showSpeedPicker || isScrubbing || coalescedSeekTargetCumMs != null || !isPlaying || playbackError
                val showControls = controlsVisible || showSpeedPicker || isScrubbing || coalescedSeekTargetCumMs != null
                val osdTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(4_000)
                LaunchedEffect(controlsVisible, suspendAutoHide, osdTimeoutMs) {
                    if (controlsVisible && !suspendAutoHide) {
                        while (osdKeepAlive.tryReceive().isSuccess) { }
                        while (true) {
                            val sig = awaitKeepAliveOrDelay(osdTimeoutMs, osdKeepAlive)
                            if (sig == null) {
                                topBarFocused = false
                                bottomControlsFocused = false
                                controlsVisible = false
                                showSpeedPicker = false
                                break
                            }
                        }
                    }
                }

                fun handleSavedPlayerBack() {
                    when {
                        showSpeedPicker -> showSpeedPicker = false
                        prefs.isTvDevice && (topBarFocused || bottomControlsFocused || controlsVisible) && !playbackError -> {
                            topBarFocused = false
                            bottomControlsFocused = false
                            controlsVisible = false
                        }
                        else -> onClose()
                    }
                }
                PlatformBackHandler {
                    handleSavedPlayerBack()
                }
                PlatformDialogDecorEffect()
                PlatformDialogWindowEffect(
                    secure = prefs.parentalUnlocked,
                    keepScreenOn = isPlaying && !playbackError,
                    immersiveBars = true,
                )
                LaunchedEffect(isPlaying, playbackError) {
                    viewModel.setSavedRecordingPlaying(isPlaying && !playbackError)
                }
                RestoreFocusOnOverlayDismiss(
                    overlayOpen = showSpeedPicker,
                    restoreTarget = speedToggleFocus,
                    enabled = prefs.isTvDevice && !playbackError,
                )

                val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                BoxWithConstraints(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .onPreviewKeyEvent { ev ->
                            handleSavedPlayerPreviewKeyEvent(
                                ev = ev,
                                activeAdBreak = activeAdBreak,
                                playbackError = playbackError,
                                controlsVisible = controlsVisible,
                                osdKeepAlive = osdKeepAlive,
                                player = player,
                                onSkipActiveAdBreak = ::skipActiveAdBreak,
                                onBumpOsd = ::bumpOsd,
                                onBack = ::handleSavedPlayerBack,
                                onStepCoalescedSeek = ::stepCoalescedSeek,
                                onFlushCoalescedSeek = ::flushCoalescedSeek,
                            )
                        },
                ) {
                    val tvSafeX = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
                    val tvSafeY = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
                    if (playbackError) {
                        SavedPlayerDecodeErrorOverlay(
                            tvSafeX = tvSafeX,
                            tvSafeY = tvSafeY,
                            errorBackFocus = errorBackFocus,
                            onClose = onClose,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .focusRequester(surfaceFocusRequester)
                                .focusable(!showControls && activeAdBreak == null)
                                .pointerInput(controlsVisible, showSpeedPicker, isScrubbing) {
                                    detectTapGestures(
                                        onTap = {
                                            if (controlsVisible && !showSpeedPicker && !isScrubbing) {
                                                topBarFocused = false
                                                bottomControlsFocused = false
                                                controlsVisible = false
                                                showSpeedPicker = false
                                            } else {
                                                bumpOsd()
                                            }
                                        },
                                    )
                                }
                                .pointerInput(Unit) {
                                    if (com.dialbird.app.ui.PlatformSystemInfo.sdkInt != 0) return@pointerInput
                                    var lastPos: androidx.compose.ui.geometry.Offset? = null
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            if (event.type == PointerEventType.Move || event.type == PointerEventType.Enter) {
                                                val pos = event.changes.firstOrNull()?.position
                                                if (pos != null && pos != lastPos) {
                                                    lastPos = pos
                                                    bumpOsd()
                                                }
                                            }
                                        }
                                    }
                                },
                        ) {
                            PlatformSavedVideoSurface(
                                player = player,
                                modifier = Modifier.fillMaxSize(),
                            )
                            SavedPlayerBufferingIndicator(
                                player = player,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                        if (showControls) {
                            SavedPlayerTopBar(
                                item = item,
                                isTvDevice = prefs.isTvDevice,
                                commercialJumpSec = prefs.commercialJumpSec,
                                playbackSpeed = playbackSpeed,
                                showSpeedPicker = showSpeedPicker,
                                speedToggleFocus = speedToggleFocus,
                                tvSafeX = tvSafeX,
                                tvSafeY = tvSafeY,
                                osdKeepAlive = osdKeepAlive,
                                modifier = Modifier.align(Alignment.TopCenter),
                                onFocusChanged = { topBarFocused = it },
                                onClose = onClose,
                                onStartOver = {
                                    completed = false
                                    bookmarkTracker?.markExplicitSeek()
                                    if (serverSession != null) {
                                        viewModel.dvr.saveDispatcharrProgress(serverSession, 0L, 0L, ended = false, restart = true)
                                    }
                                    localRestartCleared = true
                                    clearLocalProgress()
                                    player.seekTo(0, 0L)
                                    player.setPlayWhenReady(true)
                                    bumpOsd()
                                },
                                onAdJump = { jumpSec ->
                                    seekRelativeCumulativeMs(jumpSec * 1_000L)
                                    bumpOsd()
                                },
                                onToggleSpeedPicker = {
                                    showSpeedPicker = !showSpeedPicker
                                    bumpOsd()
                                },
                                onSelectSpeed = { sp ->
                                    playbackSpeed = sp
                                    showSpeedPicker = false
                                    bumpOsd()
                                },
                            )

                            SavedPlayerTransportBar(
                                player = player,
                                sessionKey = sessionKey,
                                multipartTimeline = multipartTimeline,
                                trackedPartCount = trackedUris.size,
                                isTvDevice = prefs.isTvDevice,
                                isRtl = isRtl,
                                playbackPalette = playbackPalette,
                                playPauseFocus = playPauseFocus,
                                tvTimelineFocusRequester = tvTimelineFocusRequester,
                                coalescedSeekTargetCumMs = coalescedSeekTargetCumMs,
                                tvSafeX = tvSafeX,
                                tvSafeY = tvSafeY,
                                osdKeepAlive = osdKeepAlive,
                                modifier = Modifier.align(Alignment.BottomCenter),
                                onFocusChanged = { bottomControlsFocused = it },
                                onScrubbingChanged = { isScrubbing = it },
                                onSeekToCumulativeMs = ::seekToCumulativeMs,
                                onSeekRelativeCumulativeMs = ::seekRelativeCumulativeMs,
                                onCoalescedSeekStep = ::stepCoalescedSeek,
                                onCoalescedSeekFlush = ::flushCoalescedSeek,
                                onSeekToPartStart = { partIdx ->
                                    flushCoalescedSeek()
                                    bookmarkTracker?.markExplicitSeek()
                                    player.seekTo(partIdx, 0L)
                                    bumpOsd()
                                },
                                onTogglePlayPause = { currentPlayWhenReady ->
                                    player.setPlayWhenReady(!currentPlayWhenReady)
                                    bumpOsd()
                                },
                                onBumpOsd = ::bumpOsd,
                            )
                        }
                        activeAdBreak?.let { adBreak ->
                            SavedPlayerSkipAdOverlay(
                                showControls = showControls,
                                tvSafeX = tvSafeX,
                                tvSafeY = tvSafeY,
                                skipAdFocus = skipAdFocus,
                                onSkip = { skipActiveAdBreak(adBreak) },
                                modifier = Modifier.align(Alignment.BottomEnd),
                            )
                        }
                        if (adSkippedBannerVisible) {
                            SavedPlayerAdSkippedBanner(
                                tvSafeX = tvSafeX,
                                tvSafeY = tvSafeY,
                                modifier = Modifier.align(Alignment.TopCenter),
                            )
                        }
                    }

                    SavedPlayerTvFocusEffects(
                        sessionKey = sessionKey,
                        isTvDevice = prefs.isTvDevice,
                        controlsVisible = controlsVisible,
                        playbackError = playbackError,
                        topBarFocused = topBarFocused,
                        bottomControlsFocused = bottomControlsFocused,
                        activeAdBreak = activeAdBreak,
                        playPauseFocus = playPauseFocus,
                        surfaceFocusRequester = surfaceFocusRequester,
                        errorBackFocus = errorBackFocus,
                        skipAdFocus = skipAdFocus,
                    )
                }
            }
        }
    }
}
