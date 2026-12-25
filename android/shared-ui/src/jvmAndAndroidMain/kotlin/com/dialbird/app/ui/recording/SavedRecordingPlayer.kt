package com.dialbird.app.ui.recording

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.LocaleFormatters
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
import com.dialbird.app.ui.SavedRecordingPlaybackState
import com.dialbird.app.ui.collectAsStateMultiplatform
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
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.theme.*
import com.dialbird.app.ui.player.CoalescedSeekController
import com.dialbird.app.ui.player.TvFocusableScrubBar
import com.dialbird.app.ui.player.awaitKeepAliveOrDelay
import com.dialbird.app.ui.player.rememberVideoPalette
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
            uris == null -> {
                Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(color = DialbirdAccentText)
                        Text(
                            stringResource(Res.string.recordings_opening),
                            color = playbackPalette.overlayText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            uris.isEmpty() -> {
                // UI-P0-10: Solid dark backdrop + safe/overscan padding + initial TV focus on Close.
                val unavailableBackFocus = remember { FocusRequester() }
                LaunchedEffect(prefs.isTvDevice) {
                    if (prefs.isTvDevice) {
                        delay(40L)
                        runCatching { unavailableBackFocus.requestFocus() }
                    }
                }
                BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    val safeX = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 20.dp
                    val safeY = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 20.dp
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
            else -> {

    val sessionKey = item.id to serverSession
    val adMarkers = remember(item.adMarkersJson) { CommercialSkipMarkers.decode(item.adMarkersJson) }
    var activeAdBreak by remember(sessionKey) { mutableStateOf<AdBreakMarker?>(null) }
    val skippedBreakStarts = remember(sessionKey) { mutableStateListOf<Long>() }
    var adSkippedBannerVisible by remember(sessionKey) { mutableStateOf(false) }
    val adSkippedMsg = stringResource(Res.string.recordings_ad_skipped)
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
        val snap = player.state.value
        multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
        val partIdx = snap.currentPartIndex.coerceIn(0, (latestTrackedUris.value.size - 1).coerceAtLeast(0))
        val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
        if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
        val (targetPart, targetOffset) = multipartTimeline.resolveRelativeJump(
            currentPartIndex = partIdx,
            currentPartPosMs = snap.currentPositionMs.coerceAtLeast(0L),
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
        val partCount = maxOf(1, latestTrackedUris.value.size)
        val partIdx = snap.currentPartIndex.coerceIn(0, partCount - 1)
        val partPos = snap.currentPositionMs.coerceAtLeast(0L)
        val partDur = snap.durationMs.takeIf { it > 0L } ?: 0L
        if (partDur > 0L) multipartTimeline.updatePartDuration(partIdx, partDur)
        val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, partPos) ?: partPos
        val isActive = latestItem.value.status == Recording.ACTIVE
        val totalDur = if (isActive) 0L else multipartTimeline.totalDurationMs()
        val isLastPart = partIdx >= partCount - 1 && !isActive
        if (partPos >= 5_000L || cumPos >= 5_000L || partIdx > 0) {
            viewModel.saveRecordingWatchProgress(
                recording = latestItem.value,
                positionMs = cumPos,
                durationMs = totalDur,
                partIndex = partIdx,
                partPositionMs = partPos,
                isLastPart = isLastPart,
                profileId = profileId,
            )
        }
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
    val hadAdBreak = remember(sessionKey) { BooleanArray(1) }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                val isDown = ev.type == KeyEventType.KeyDown
                val isUp = ev.type == KeyEventType.KeyUp
                val repeatCount = ev.dialbirdRepeatCount
                val isCanceled = ev.dialbirdIsCanceled
                val ad = activeAdBreak
                if (ad != null && !playbackError && isDown && repeatCount == 0 &&
                    (ev.isMediaFastForwardKey() || (isConfirmKey(ev.key) && !controlsVisible))
                ) {
                    if (skipActiveAdBreak(ad)) {
                        return@onPreviewKeyEvent true
                    }
                    if (isConfirmKey(ev.key) && !controlsVisible) {
                        bumpOsd()
                        return@onPreviewKeyEvent true
                    }
                }
                if (controlsVisible && !playbackError && isDown &&
                    (ev.isDpadUpKey() || ev.isDpadDownKey() || ev.isDpadLeftKey() || ev.isDpadRightKey() || isConfirmKey(ev.key))
                ) {
                    osdKeepAlive.trySend(Unit)
                }
                when {
                    ev.isEscapeKey() -> {
                        if (isUp && !isCanceled) {
                            handleSavedPlayerBack()
                        }
                        true
                    }
                    ev.isSpaceKey() || ev.isMediaPlayPauseKey() -> {
                        if (isUp && !isCanceled && !playbackError) {
                            player.setPlayWhenReady(!player.state.value.playWhenReady)
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaPlayKey() -> {
                        if (isDown && !playbackError) {
                            player.play()
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaPauseKey() -> {
                        if (isDown && !playbackError) {
                            player.pause()
                            bumpOsd()
                        }
                        true
                    }
                    ev.isMediaFastForwardKey() -> {
                        if (!playbackError) {
                            when {
                                isDown -> stepCoalescedSeek(15_000L, isRepeat = repeatCount > 0)
                                isUp && !isCanceled -> flushCoalescedSeek()
                            }
                        }
                        true
                    }
                    ev.isMediaRewindKey() -> {
                        if (!playbackError) {
                            when {
                                isDown -> stepCoalescedSeek(-15_000L, isRepeat = repeatCount > 0)
                                isUp && !isCanceled -> flushCoalescedSeek()
                            }
                        }
                        true
                    }
                    !controlsVisible && !playbackError && isDown && repeatCount == 0 &&
                        (ev.isDpadUpKey() || ev.isDpadDownKey() || ev.isDpadLeftKey() || ev.isDpadRightKey() || isConfirmKey(ev.key)) -> {
                        bumpOsd()
                        true
                    }
                    else -> false
                }
            },
    ) {
        val tvSafeX = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
        val tvSafeY = if (prefs.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
        if (playbackError) {
            Box(
                Modifier
                    .align(Alignment.Center)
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
                val skipBottomOffset = if (showControls) 168.dp else 36.dp
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(end = 24.dp + tvSafeX, bottom = skipBottomOffset + tvSafeY),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.recordings_skip_commercial_btn),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = skipAdFocus,
                    ) {
                        skipActiveAdBreak(adBreak)
                    }
                }
            }
            if (adSkippedBannerVisible) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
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
        }

        // Run TV focus handoffs inside BoxWithConstraints (a SubcomposeLayout) so target
        // FocusRequesters attached inside SavedPlayerTransportBar/TopBar are guaranteed to be
        // composed before requestFocus() runs.
        LaunchedEffect(controlsVisible, prefs.isTvDevice, playbackError) {
            if (!prefs.isTvDevice || playbackError) return@LaunchedEffect
            delay(40L)
            if (controlsVisible) {
                if (!topBarFocused && !bottomControlsFocused) {
                    repeat(4) {
                        if (runCatching { playPauseFocus.requestFocus() }.getOrDefault(false)) {
                            return@LaunchedEffect
                        }
                        withFrameNanos { }
                    }
                }
            } else if (activeAdBreak == null) {
                repeat(4) {
                    if (runCatching { surfaceFocusRequester.requestFocus() }.getOrDefault(false)) {
                        return@LaunchedEffect
                    }
                    withFrameNanos { }
                }
            }
        }
        LaunchedEffect(activeAdBreak != null, prefs.isTvDevice, controlsVisible) {
            val hasAd = activeAdBreak != null
            if (hadAdBreak[0] && !hasAd && prefs.isTvDevice && !topBarFocused && !bottomControlsFocused && !playbackError) {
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
        LaunchedEffect(playbackError, prefs.isTvDevice) {
            if (playbackError && prefs.isTvDevice) {
                delay(40L)
                runCatching { errorBackFocus.requestFocus() }
            }
        }
        LaunchedEffect(activeAdBreak?.startMs, controlsVisible) {
            if (activeAdBreak != null && !controlsVisible && prefs.isTvDevice) {
                delay(40L)
                runCatching { skipAdFocus.requestFocus() }
            }
        }
    }
            }
        }
    }
}

@Composable
private fun SavedPlayerBufferingIndicator(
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

@Composable
private fun SavedPlayerProgressTracker(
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
        while (true) {
            val snap = player.state.value
            if (snap.isPlaying) {
                multipartTimeline.syncFromPartDurations(snap.partDurationsMs)
                val partCount = trackedPartCountState.value.coerceAtLeast(1)
                val partIdx = snap.currentPartIndex.coerceIn(0, (partCount - 1).coerceAtLeast(0))
                val cumPos = multipartTimeline.cumulativePositionMsOrNull(partIdx, snap.currentPositionMs.coerceAtLeast(0L))
                if (cumPos == null) {
                    latestAdBreak.value(null)
                } else {
                    val partStartOffsets = List(partCount) { idx -> multipartTimeline.cumulativePositionMsOrNull(idx, 0L) }
                    val resolvedMarkers = CommercialSkipMarkers.resolveForTimeline(adMarkers, partStartOffsets)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedPlayerTopBar(
    item: Recording,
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
            }
            if (item.status == Recording.ACTIVE) {
                DialbirdMetadataTag(stringResource(Res.string.recordings_badge_chase_play), tint = DialbirdLiveGreen)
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
        }
        if (showSpeedPicker) {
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
private fun SavedPlayerTransportBar(
    player: PlatformSavedRecordingPlayer,
    sessionKey: Any,
    multipartTimeline: MultipartTimeline,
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
                        label = "|<",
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
                        label = ">|",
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

/**
 * Isolated 4 Hz timeline & scrub leaf for [SavedPlayerTransportBar] (`AND-PERF-4`, `AND-BUG-6`).
 * Reuses [TvFocusableScrubBar] on TV for D-pad scrubbing and coalesced seek preview.
 */
@Composable
private fun SavedPlayerTimelineScrubSection(
    player: PlatformSavedRecordingPlayer,
    sessionKey: Any,
    multipartTimeline: MultipartTimeline,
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

    val partCount = trackedPartCount.coerceAtLeast(1)
    val currentPartIdx = timeline.currentPartIndex.coerceIn(0, partCount - 1)
    val cumPosMs = multipartTimeline.cumulativePositionMsOrNull(
        currentPartIdx,
        timeline.currentPositionMs.coerceAtLeast(0L),
    ) ?: timeline.currentPositionMs.coerceAtLeast(0L)
    val totalDurMs = multipartTimeline.totalDurationMs()
    val displayCumMs = (scrubCumMs ?: coalescedSeekTargetCumMs ?: cumPosMs).coerceAtLeast(0L)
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
        if (!isTvDevice) {
            Slider(
                value = sliderFraction,
                onValueChange = { frac ->
                    if (totalDurMs > 0L) {
                        onScrubbingChanged(true)
                        scrubCumMs = (frac.coerceIn(0f, 1f) * totalDurMs.toFloat()).toLong()
                        onBumpOsd()
                    }
                },
                onValueChangeFinished = {
                    scrubCumMs?.let { onSeekToCumulativeMs(it) }
                    onScrubbingChanged(false)
                    scrubCumMs = null
                    onBumpOsd()
                },
                enabled = totalDurMs > 0L,
                colors = SliderDefaults.colors(
                    thumbColor = DialbirdGold,
                    activeTrackColor = DialbirdGold,
                    inactiveTrackColor = Color(0x48FFFFFF),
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
