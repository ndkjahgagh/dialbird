package com.dialbird.app.ui.player

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_auth
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_decoder
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_http_403
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_http_456
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_network
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_not_found
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_rate_limit
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_server
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_transport
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.jetbrains.compose.resources.StringResource

// Cinema Glass dark-only video overlay tokens (remain dark even when the app uses Light mode).
internal val PlayerWhite = CinemaGlassDarkPalette.overlayText
internal val PlayerInk = CinemaGlassDarkPalette.onAccent
internal val PlayerTextMuted = CinemaGlassDarkPalette.overlayTextMuted
internal val PlayerTextSubtle = CinemaGlassDarkPalette.textSubtle
internal val PlayerAccent = CinemaGlassDarkPalette.accent
internal val PlayerFocusRing = CinemaGlassDarkPalette.focusRing
internal val PlayerLiveGreen = CinemaGlassDarkPalette.liveGreen
internal val PlayerRose = CinemaGlassDarkPalette.error
internal val PlayerBorderSubtle = CinemaGlassDarkPalette.overlayBorder
internal val PlayerSheetBackdrop = CinemaGlassDarkPalette.overlayCard

// The video overlay stays dark (Cinema Glass Dark) even when the surrounding library uses Light mode.
@Composable
internal fun rememberVideoPalette(): DialbirdPalette = CinemaGlassDarkPalette

internal val playerControlAccent: Color
    @Composable get() = CinemaGlassDarkPalette.accent

internal val PlayerOsdFadeLeft = Brush.horizontalGradient(listOf(CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.87f), Color.Transparent))
internal val PlayerOsdFadeRight = Brush.horizontalGradient(listOf(Color.Transparent, CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.87f)))
internal val PlayerClockPillShape = RoundedCornerShape(8.dp)
internal val PlayerHudCardShape = RoundedCornerShape(10.dp)
internal val PlayerRecoveryCardShape = RoundedCornerShape(14.dp)
internal val PlayerScrubBadgeShape = RoundedCornerShape(6.dp)
internal val PlayerDrawerShape = RoundedCornerShape(16.dp)
internal val PlayerCapsuleShape = RoundedCornerShape(HybridTvPlaybackCapsuleRadius)
internal val PlayerRecentSheetShape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
internal val PlayerDividerHairline = CinemaGlassDarkPalette.overlayDivider

@Stable
internal class PlayerProgressState {
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var liveBehindMs by mutableLongStateOf(0L)
    var liveSeekableRangeMs by mutableStateOf<SeekableRangeMs?>(null)
    var confirmedPositionMs by mutableStateOf<Long?>(null)
}

internal enum class TrackPickerMode {
    AUDIO,
    CAPTIONS,
}

internal class PlayerInteractionFlags {
    var brightnessAdjustedByGesture: Boolean = false
    var consumeNextConfirmUp: Boolean = false
    var touchUnlockArmed: Boolean = false
    var okLongPressJob: Job? = null
    var okPressArmed: Boolean = false
    var okLongPressFired: Boolean = false
    var lastOsdFocusTarget: FocusRequester? = null
    var wasModalOpen: Boolean = false
}

/**
 * UI-PB-P1-7: Clears `consumeNextConfirmUp` ONLY on modal dismiss (never on modal open), so an
 * OK long-press KeyUp release cannot leak into a newly opened dialog or overlay.
 */
internal fun reconcileModalInteractionFlags(
    flags: PlayerInteractionFlags,
    hasModalOpen: Boolean,
    shouldCancelLongPress: Boolean,
) {
    if (shouldCancelLongPress) {
        flags.okLongPressJob?.cancel()
        flags.okLongPressJob = null
        flags.okPressArmed = false
        flags.okLongPressFired = false
    }
    if (flags.wasModalOpen && !hasModalOpen) {
        flags.consumeNextConfirmUp = false
    }
    flags.wasModalOpen = hasModalOpen
}

@Stable
internal class PlayerGestureHudState {
    var label: String? by mutableStateOf(null)
    var fraction: Float by mutableFloatStateOf(0f)
    val keepAlive = Channel<Unit>(Channel.CONFLATED)

    fun show(text: String, level: Float) {
        fraction = level
        label = text
        keepAlive.trySend(Unit)
    }

    fun clear() {
        label = null
    }
}

@Stable
internal class PlayerScreenUiState {
    var isTabletopMode by mutableStateOf(false)
    var showOsd by mutableStateOf(true)
    var moreControlsExpanded by mutableStateOf(false)
    var dimIdleOverlays by mutableStateOf(false)
    var osdOpenedByZap by mutableStateOf(false)
    var osdRevealedByPointer by mutableStateOf(false)
    var touchLocked by mutableStateOf(false)
    var unlockButtonVisible by mutableStateOf(true)
    val touchLockKeepAlive = Channel<Unit>(Channel.CONFLATED)
    var topOsdHeightPx by mutableIntStateOf(0)
    var bottomOsdHeightPx by mutableIntStateOf(0)
    var controlsHeightPx by mutableIntStateOf(0)
    var showMiniGuide by mutableStateOf(false)
    var showRecentStrip by mutableStateOf(false)
    var showBroadcastPicker by mutableStateOf(false)
    var showSleepTimerModal by mutableStateOf(false)
    var showTuningModal by mutableStateOf(false)
    var showRecoveryOptions by mutableStateOf(false)
    var showGoBackToModal by mutableStateOf(false)
    var showExternalWarningDialog by mutableStateOf(false)
    var showEpisodeSwitcher by mutableStateOf(false)
    var showStreamVariants by mutableStateOf(false)
    var showChaptersSheet by mutableStateOf(false)
    var trackPickerMode by mutableStateOf<TrackPickerMode?>(null)
    val osdKeepAlive = Channel<Unit>(Channel.CONFLATED)
    var lastTapSeekLabel by mutableStateOf<String?>(null)
    var feedbackOpen by mutableStateOf(false)

    fun revealTouchUnlockButton() {
        unlockButtonVisible = true
        touchLockKeepAlive.trySend(Unit)
    }

    fun bumpOsdTimer() {
        dimIdleOverlays = false
        osdKeepAlive.trySend(Unit)
    }
}

@Stable
internal class PlayerSessionUiState(
    initialAudioSyncScope: PlayerAudioSyncScope,
) {
    var showEdgeSubtitleSyncBar by mutableStateOf(false)
    var horizontalSeekPreviewMs by mutableStateOf<Long?>(null)
    var horizontalSeekDeltaMs by mutableLongStateOf(0L)
    var autoSkipBannerSegmentType by mutableStateOf<MediaSegmentType?>(null)
    // P0-02: Hoist Skip Intro/Credits focus so OK/Center reaches the focused pill when OSD is hidden.
    var isSkipSegmentFocused by mutableStateOf(false)
    // UI-PB-P1-8: Flush positive-delay subtitle queue immediately on user seeks or detected jumps.
    var subtitleSeekGeneration by mutableIntStateOf(0)
    var showRecord by mutableStateOf(false)
    // UI-PB-P2-4: Track audio-sync scope explicitly so resetting a channel override to 0ms
    // never snaps back to a non-zero global offset or silently mutates global audio sync.
    var audioSyncScope by mutableStateOf(initialAudioSyncScope)
    val seekCoalescer = CoalescedSeekController()
    var coalescedSeekTargetMs by mutableStateOf<Long?>(null)
    var coalescedSeekJob by mutableStateOf<Job?>(null)

    private var expectedSeekUntilMs = -1L

    fun markSubtitleSeekDiscontinuity() {
        markExplicitSeek(com.dialbird.app.ui.PlatformSystemInfo.elapsedRealtimeMs())
    }

    internal fun markExplicitSeek(nowMs: Long) {
        subtitleSeekGeneration++
        expectedSeekUntilMs = nowMs + 2_500L
    }

    /** Consume exactly one poll confirming a seek already signalled by the controls. */
    fun observeSubtitleJump(nowMs: Long) {
        if (nowMs > expectedSeekUntilMs) subtitleSeekGeneration++
        expectedSeekUntilMs = -1L
    }
}

@Stable
internal class PlayerFocusRequesters {
    val surface = FocusRequester()
    val playPause = FocusRequester()
    val retry = FocusRequester()
    val unlock = FocusRequester()
    val edgeSubtitleSync = FocusRequester()
    val tvTimeline = FocusRequester()
    val osdMiniGuide = FocusRequester()
    val osdRecord = FocusRequester()
    val osdBroadcasts = FocusRequester()
    val osdAudio = FocusRequester()
    val osdCaptions = FocusRequester()
    val osdOptions = FocusRequester()
    val osdGoBack = FocusRequester()
    val osdEpisodes = FocusRequester()
    val osdVariants = FocusRequester()
    val osdChapters = FocusRequester()
    val upNextPlay = FocusRequester()
}

internal fun applyPlexPlaybackModeInPlayer(
    viewModel: DialbirdStore,
    mode: PlexPlaybackMode,
) {
    viewModel.setPlexPreferredPlaybackMode(mode)
    viewModel.changeActivePlexPlaybackMode(mode)
}

internal fun resolveRecoveryReasonRes(recoveryHint: PlaybackRecoveryHint): StringResource? = when (recoveryHint) {
    PlaybackRecoveryHint.DECODER -> Res.string.player_recovery_reason_decoder
    PlaybackRecoveryHint.AUTH_HTTP_403 -> Res.string.player_recovery_reason_http_403
    PlaybackRecoveryHint.AUTH -> Res.string.player_recovery_reason_auth
    PlaybackRecoveryHint.PROVIDER_HTTP_456 -> Res.string.player_recovery_reason_http_456
    PlaybackRecoveryHint.NOT_FOUND -> Res.string.player_recovery_reason_not_found
    PlaybackRecoveryHint.RATE_LIMIT -> Res.string.player_recovery_reason_rate_limit
    PlaybackRecoveryHint.SERVER -> Res.string.player_recovery_reason_server
    PlaybackRecoveryHint.NETWORK -> Res.string.player_recovery_reason_network
    PlaybackRecoveryHint.TRANSPORT_BLOCKED -> Res.string.player_recovery_reason_transport
    PlaybackRecoveryHint.NONE -> null
}

/**
 * Waits for a keep-alive signal on [channel] or [timeoutMs] using [delay] instead of
 * `withTimeoutOrNull`, so Compose Desktop virtual clocks (`FlushCoroutineDispatcher`) and
 * Android/JVM runtime clocks both advance deterministically.
 */
internal suspend fun awaitKeepAliveOrDelay(timeoutMs: Long, channel: Channel<Unit>): Unit? = coroutineScope {
    val timer = launch { delay(timeoutMs) }
    try {
        select<Unit?> {
            channel.onReceiveCatching { res -> if (res.isSuccess) Unit else null }
            timer.onJoin { null }
        }
    } finally {
        timer.cancel()
    }
}
