package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.LocalCastUiSlot
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackKey
import com.dialbird.app.ui.isCaptionsKey
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isEscapeKey
import com.dialbird.app.ui.isGKey
import com.dialbird.app.ui.isGuideKey
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaPauseKey
import com.dialbird.app.ui.isMediaPlayKey
import com.dialbird.app.ui.isMediaPlayPauseKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.isMinusKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.isPlusKey
import com.dialbird.app.ui.isProgBlueKey
import com.dialbird.app.ui.isProgGreenKey
import com.dialbird.app.ui.isProgRedKey
import com.dialbird.app.ui.isProgYellowKey
import com.dialbird.app.ui.isSearchKey
import com.dialbird.app.ui.isSpaceKey
import com.dialbird.app.ui.isTvKey
import com.dialbird.app.ui.isVolumeKey
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.rememberChannelNumberInput
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberPlatformFoldingState
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.settings.FeedbackDialog
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.ExternalPlayerWarningDialog
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.vod.PlexFindSubtitles
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.err_multiview_unavailable
import com.dialbird.shared.ui.generated.resources.err_no_backup_feed
import com.dialbird.shared.ui.generated.resources.player_buffering_stream
import com.dialbird.shared.ui.generated.resources.player_channel_entry_banner
import com.dialbird.shared.ui.generated.resources.player_gesture_brightness
import com.dialbird.shared.ui.generated.resources.player_gesture_volume
import com.dialbird.shared.ui.generated.resources.player_live_rewind_unavailable
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_auth
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_decoder
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_http_403
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_http_456
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_network
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_not_found
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_rate_limit
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_server
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_transport
import com.dialbird.shared.ui.generated.resources.player_seek_minus_15s
import com.dialbird.shared.ui.generated.resources.player_seek_plus_15s
import com.dialbird.shared.ui.generated.resources.player_unlock_controls
import com.dialbird.shared.ui.generated.resources.sports_feed_offline_toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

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

private val ModernOsdScrim = Brush.verticalGradient(
    0f to CinemaGlassDarkPalette.overlayScrimStrong,
    .22f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.82f),
    .43f to Color.Transparent,
    .58f to Color.Transparent,
    .83f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.87f),
    1f to CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.98f),
)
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

private data class PlayerSlotVisualState(
    val channelId: String = "",
    val firstFrameRendered: Boolean = false,
    val displayAspectRatio: Float = 16f / 9f,
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
)

@Composable
fun PlayerScreen(
    viewModel: DialbirdStore,
    state: MainUiState,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit = {},
) {
    val playbackPalette = rememberVideoPalette()
    CompositionLocalProvider(
        LocalDialbirdColors provides playbackPalette,
        LocalVideoOverlaySurface provides true,
    ) {
        val sp = state.singlePlayer
        val liveRewindUnavailable = stringResource(Res.string.player_live_rewind_unavailable)
        val platformUi = LocalDialbirdPlatformUi.current
        val castUi = LocalCastUiSlot.current
        val flags = remember { PlayerInteractionFlags() }
        val gestureHud = remember { PlayerGestureHudState() }
        var isTabletopMode by remember { mutableStateOf(false) }
        val activeLocale = rememberActiveDialbirdLocale()
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val multiviewUnavailableToast = stringResource(Res.string.err_multiview_unavailable)
        val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
        val seekMinus15Label = stringResource(Res.string.player_seek_minus_15s)
        val seekPlus15Label = stringResource(Res.string.player_seek_plus_15s)
        val scope = rememberCoroutineScope()
        val showCastPicker = LocalShowCastPicker.current
        val canForceOrientation = LocalCanForceOrientation.current
        val isCasting = !state.isTvDevice && state.cast.isConnected

        var showOsd by remember { mutableStateOf(true) }
        var osdOpenedByZap by remember { mutableStateOf(false) }
        var osdRevealedByPointer by remember { mutableStateOf(false) }
        var touchLocked by remember { mutableStateOf(false) }
        var unlockButtonVisible by remember { mutableStateOf(true) }
        val touchLockKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
        fun revealTouchUnlockButton() {
            unlockButtonVisible = true
            touchLockKeepAlive.trySend(Unit)
        }
        var topOsdHeightPx by remember { mutableIntStateOf(0) }
        var bottomOsdHeightPx by remember { mutableIntStateOf(0) }
        var controlsHeightPx by remember { mutableIntStateOf(0) }

        LaunchedEffect(touchLocked) {
            if (!touchLocked) {
                unlockButtonVisible = true
                return@LaunchedEffect
            }
            unlockButtonVisible = true
            while (true) {
                val signal = awaitPlayerChannelOrDelay(2_500L, touchLockKeepAlive)
                if (signal == null) {
                    unlockButtonVisible = false
                    touchLockKeepAlive.receive()
                    unlockButtonVisible = true
                }
            }
        }
        LaunchedEffect(touchLocked, unlockButtonVisible) {
            if (!touchLocked || !unlockButtonVisible) {
                flags.touchUnlockArmed = false
            }
        }
        DisposableEffect(platformUi) {
            onDispose {
                flags.okLongPressJob?.cancel()
                flags.okLongPressJob = null
                onVideoBoundsChange(null)
                if (flags.brightnessAdjustedByGesture) {
                    platformUi.restoreScreenBrightness()
                }
            }
        }

        var showMiniGuide by remember { mutableStateOf(false) }
        var showRecentStrip by remember { mutableStateOf(false) }
        var showBroadcastPicker by remember { mutableStateOf(false) }
        var showSleepTimerModal by remember { mutableStateOf(false) }
        var showTuningModal by remember { mutableStateOf(false) }
        var showRecoveryOptions by remember { mutableStateOf(false) }
        var showGoBackToModal by remember { mutableStateOf(false) }
        var showExternalWarningDialog by remember { mutableStateOf(false) }
        var showEpisodeSwitcher by remember { mutableStateOf(false) }
        var showStreamVariants by remember { mutableStateOf(false) }
        var showChaptersSheet by remember { mutableStateOf(false) }
        val playbackSessionKey = remember(sp.activeChannelId, sp.activeEpisodeId, sp.title, sp.isLiveStream, sp.isOfflinePlayback) {
            "${sp.activeChannelId}|${sp.activeEpisodeId}|${sp.title}|${sp.isLiveStream}|${sp.isOfflinePlayback}"
        }
        var showEdgeSubtitleSyncBar by remember(playbackSessionKey) { mutableStateOf(false) }
        var horizontalSeekPreviewMs by remember(playbackSessionKey) { mutableStateOf<Long?>(null) }
        var horizontalSeekDeltaMs by remember(playbackSessionKey) { mutableLongStateOf(0L) }
        var autoSkipBannerSegmentType by remember(playbackSessionKey) {
            mutableStateOf<MediaSegmentType?>(null)
        }
        // P0-02: Hoist Skip Intro/Credits focus so OK/Center reaches the focused pill when OSD is hidden.
        var isSkipSegmentFocused by remember(playbackSessionKey) { mutableStateOf(false) }
        // UI-PB-P1-8: Flush positive-delay subtitle queue immediately on user seeks or detected jumps.
        var subtitleSeekGeneration by remember(playbackSessionKey) { mutableIntStateOf(0) }
        fun markSubtitleSeekDiscontinuity() {
            subtitleSeekGeneration++
        }

        var trackPickerMode by remember { mutableStateOf<TrackPickerMode?>(null) }
        val osdKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
        fun bumpOsdTimer() {
            osdKeepAlive.trySend(Unit)
        }
        var lastTapSeekLabel by remember { mutableStateOf<String?>(null) }
        val progressState = remember(playbackSessionKey) { PlayerProgressState() }
        // UI-PB-P1-1: Hold diagnostics state in a stable object read/written ONLY by isolated leaves.
        val diagnosticsState = remember(playbackSessionKey) { PlayerDiagnosticsState() }
        val gestureHudRequests = remember { Channel<Triple<Boolean, Int, Float>>(Channel.CONFLATED) }
        val isMobileTouch = !state.isTvDevice && PlatformSystemInfo.sdkInt > 0
        val artworkHost = rememberPlatformArtworkHost()
        val trickplayImageLoader = remember(
            artworkHost,
            state.jellyfin.serverUrl,
            state.jellyfin.sessionRevision,
            sp.isJellyfinPlayback,
            state.plex.sessionRevision,
            sp.isPlexPlayback,
        ) {
            if (sp.isPlexPlayback) {
                artworkHost.defaultImageLoader()
            } else if (sp.isJellyfinPlayback) {
                // Only the loader bound to the signed-in server may fetch these authenticated sheets.
                artworkHost.getOrCreateJellyfinImageLoader(viewModel.jellyfinServerHttpOrigin())
            } else {
                null
            }
        }
        val trickplayCacheScope = remember(
            state.activeProfile.id,
            state.plex.activeHomeUserUuid,
            state.plex.sessionRevision,
            state.jellyfin.sessionRevision,
            playbackSessionKey,
        ) {
            "${state.activeProfile.id}|${state.plex.activeHomeUserUuid}|${state.plex.sessionRevision}|${state.jellyfin.sessionRevision}|$playbackSessionKey"
        }

        val surfaceFocusRequester = remember { FocusRequester() }
        val playPauseFocusRequester = remember { FocusRequester() }
        val retryFocusRequester = remember { FocusRequester() }
        val unlockFocusRequester = remember { FocusRequester() }
        val edgeSubtitleSyncFocusRequester = remember { FocusRequester() }
        var feedbackOpen by remember { mutableStateOf(false) }
        val toggleFullscreen = LocalToggleFullscreen.current
        val desktopMuteToggle = LocalDesktopMuteToggle.current
        if (feedbackOpen) FeedbackDialog { feedbackOpen = false }
        val recoveryVisible = sp.errorMessage != null || sp.stallDetected
        val effectiveRecoveryVisible = recoveryVisible && !touchLocked
        LaunchedEffect(effectiveRecoveryVisible) {
            if (!effectiveRecoveryVisible) showRecoveryOptions = false
        }
        var showRecord by remember(playbackSessionKey) { mutableStateOf(false) }
        val activeChannel = remember(state.allEnabledChannels, sp.activeChannelId) {
            sp.activeChannelId?.let { viewModel.lookupEnabledChannelById(it) }
        }
        val adjacentEpisodes = remember(sp.adjacentEpisodes, sp.activeEpisodeId, state.parent, state.activeProfile) {
            viewModel.getAdjacentSeriesEpisodes()
        }
        val currentAdjacentIdx = remember(adjacentEpisodes, sp.activeEpisodeId) {
            adjacentEpisodes.indexOfFirst {
                it.isCurrent || (sp.activeEpisodeId.isNotBlank() && it.episodeId == sp.activeEpisodeId)
            }
        }
        val prevAdjacentEpisode = if (currentAdjacentIdx > 0) adjacentEpisodes.getOrNull(currentAdjacentIdx - 1) else null
        val nextAdjacentEpisode = if (currentAdjacentIdx >= 0) adjacentEpisodes.getOrNull(currentAdjacentIdx + 1) else null

        // UI-PB-P2-4: Track audio-sync scope explicitly so resetting a channel override to 0ms
        // never snaps back to a non-zero global offset or silently mutates global audio sync.
        var audioSyncScope by remember(playbackSessionKey) {
            mutableStateOf(
                resolveInitialAudioSyncScope(
                    canUseChannelScope = activeChannel != null && sp.isLiveStream && !state.isMutationRestricted,
                    channelOffsetMs = state.channelPrefs[sp.activeChannelId]?.audioOffsetMs ?: 0,
                ),
            )
        }
        val audioSyncState = resolveAudioSyncUiState(
            activeChannelId = sp.activeChannelId,
            isLiveStream = sp.isLiveStream,
            hasActiveChannel = activeChannel != null,
            isMutationRestricted = state.isMutationRestricted,
            channelPrefOffsetMs = state.channelPrefs[sp.activeChannelId]?.audioOffsetMs ?: 0,
            globalOffsetMs = state.audioSyncOffsetMs,
            selectedScope = audioSyncScope,
        )

        // UI-PB-P1-10: Dismiss Record dialog immediately if DVR or mutation restriction changes.
        LaunchedEffect(activeChannel, state.enabledModules.effectiveDvr, state.isMutationRestricted) {
            if ((activeChannel == null || !state.enabledModules.effectiveDvr || state.isMutationRestricted) && showRecord) {
                showRecord = false
            }
        }
        LaunchedEffect(sp.feedOptions.size) {
            if (sp.feedOptions.size <= 1 && showBroadcastPicker) showBroadcastPicker = false
        }
        LaunchedEffect(adjacentEpisodes.size) {
            if (adjacentEpisodes.size <= 1 && showEpisodeSwitcher) showEpisodeSwitcher = false
        }
        val canShowGoBack = activeChannel?.hasCatchup == true &&
            !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
        val canShowStreamVariants = sp.streamVariants.size > 1
        val canShowChapters = sp.jellyfinChapters.isNotEmpty()
        // Failover can replace the channel while one of these is open. A flag left set would keep
        // hasModalOpen true with nothing on screen, or bring the dialog back on a later channel.
        LaunchedEffect(canShowGoBack) {
            if (!canShowGoBack) showGoBackToModal = false
        }
        LaunchedEffect(canShowStreamVariants) {
            if (!canShowStreamVariants) showStreamVariants = false
        }
        LaunchedEffect(canShowChapters) {
            if (!canShowChapters) showChaptersSheet = false
        }
        LaunchedEffect(sp.isLiveStream) {
            if (!sp.isLiveStream) osdOpenedByZap = false
        }
        val canShowRecordDialog = showRecord && activeChannel != null && state.enabledModules.effectiveDvr && !state.isMutationRestricted
        if (canShowRecordDialog) {
            val recordNowSec = remember(activeChannel.channelId) { System.currentTimeMillis() / 1000L }
            val program = EpgSelectionPolicy.selectCurrentAndNext(
                state.epgByChannelId[activeChannel.channelId].orEmpty(),
                recordNowSec,
            ).first
            RecordDialog(
                activeChannel,
                program?.title ?: activeChannel.title,
                program?.startEpochSec,
                program?.endEpochSec,
                activeTimeZone,
                viewModel,
            ) { showRecord = false }
        }
        val diag30s by viewModel.channelDiagnostics30sFlow.collectAsStateMultiplatform()
        val showChannelDiag30sModal = diag30s.isRunning || diag30s.report != null || diag30s.error != null
        val showCatchupDiagnosticsModal = state.catchupDiagnostics.isLoading ||
            state.catchupDiagnostics.report != null ||
            state.catchupDiagnostics.error != null ||
            state.catchupDiagnostics.channelId.isNotBlank()
        val hasDialogModalOpen = feedbackOpen || canShowRecordDialog ||
            (showBroadcastPicker && sp.feedOptions.size > 1) || trackPickerMode != null ||
            showSleepTimerModal || showTuningModal || showRecoveryOptions || (showGoBackToModal && canShowGoBack) || showCatchupDiagnosticsModal ||
            showChannelDiag30sModal || showExternalWarningDialog || (showEpisodeSwitcher && adjacentEpisodes.size > 1) ||
            (showStreamVariants && canShowStreamVariants) || (showChaptersSheet && canShowChapters)
        val hasModalOpen = hasDialogModalOpen || showMiniGuide || showRecentStrip
        val tvTimelineFocusRequester = remember { FocusRequester() }
        val osdMiniGuideFocus = remember { FocusRequester() }
        val osdRecordFocus = remember { FocusRequester() }
        val osdBroadcastsFocus = remember { FocusRequester() }
        val osdAudioFocus = remember { FocusRequester() }
        val osdCaptionsFocus = remember { FocusRequester() }
        val osdOptionsFocus = remember { FocusRequester() }
        val osdGoBackFocus = remember { FocusRequester() }
        val osdEpisodesFocus = remember { FocusRequester() }
        val osdVariantsFocus = remember { FocusRequester() }
        val osdChaptersFocus = remember { FocusRequester() }
        val upNextPlayFocus = remember { FocusRequester() }
        // M242: Do not gate Up Next on !sp.isPaused — handleSlotStreamEnded pauses slot 0 before starting the countdown.
        val showUpNextCard = sp.upNextCountdownSec > 0 &&
            !state.isInPictureInPictureMode && !touchLocked && !hasModalOpen && !effectiveRecoveryVisible
        val localOsdInteractive = !isCasting && showOsd && !osdOpenedByZap
        val requestExternalPlayer = {
            if (viewModel.hasAcknowledgedExternalPlayerWarning()) {
                platformUi.openCurrentStreamInExternalPlayer(viewModel)
            } else {
                showExternalWarningDialog = true
            }
        }
        val seekCoalescer = remember(playbackSessionKey) { CoalescedSeekController() }
        var coalescedSeekTargetMs by remember(playbackSessionKey) { mutableStateOf<Long?>(null) }
        var coalescedSeekJob by remember(playbackSessionKey) { mutableStateOf<Job?>(null) }

        fun flushCoalescedSeek() {
            coalescedSeekJob?.cancel()
            coalescedSeekJob = null
            if (!seekCoalescer.isActive) {
                coalescedSeekTargetMs = null
                return
            }
            val wasLiveTimeshift = seekCoalescer.isLiveTimeshift
            if (wasLiveTimeshift) {
                val delta = seekCoalescer.consumeCommitDelta()
                coalescedSeekTargetMs = null
                if (delta != null) {
                    markSubtitleSeekDiscontinuity()
                    viewModel.seekRelativeSinglePlayer(delta)
                }
            } else {
                val target = seekCoalescer.consumeCommitTarget()
                coalescedSeekTargetMs = null
                if (target != null) {
                    markSubtitleSeekDiscontinuity()
                    viewModel.seekToSinglePlayer(target)
                }
            }
        }

        fun stepCoalescedSeek(deltaMs: Long, isRepeat: Boolean) {
            bumpOsdTimer()
            val isLiveTimeshift = sp.isLiveStream
            // The HUD poller sleeps while hidden. Refresh only the first key in each seek burst.
            if (!isLiveTimeshift && !seekCoalescer.isActive && viewModel.playbackEngine.hasSlot(0)) {
                val handle = viewModel.playbackEngine.acquireSlot(0)
                progressState.positionMs = (handle.currentPositionMs()?.let(viewModel::playerTitlePosition) ?: progressState.positionMs).coerceAtLeast(0L)
                progressState.durationMs = viewModel.playerTitleDuration(
                    handle.durationMs()?.takeIf { it > 0L } ?: progressState.durationMs,
                )
            }
            val previewTarget = seekCoalescer.step(
                currentPosMs = progressState.positionMs,
                durationMs = progressState.durationMs,
                deltaMs = deltaMs,
                isLiveTimeshift = isLiveTimeshift,
            )
            coalescedSeekTargetMs = if (isLiveTimeshift) null else previewTarget
            coalescedSeekJob?.cancel()
            val delayMs = if (isRepeat) 240L else 420L
            coalescedSeekJob = scope.launch {
                delay(delayMs)
                flushCoalescedSeek()
            }
        }

        DisposableEffect(playbackSessionKey) {
            onDispose {
                coalescedSeekJob?.cancel()
                coalescedSeekJob = null
                seekCoalescer.cancel()
            }
        }

        val hasPreviousChannel = remember(state.recentChannelIds, sp.activeChannelId) {
            state.recentChannelIds.any { it != sp.activeChannelId }
        }

        // UI-PB-P1-7: Clear consumeNextConfirmUp ONLY on modal dismiss (never on modal open) so an
        // OK long-press KeyUp cannot leak into a newly opened overlay/dialog.
        LaunchedEffect(hasModalOpen, recoveryVisible, touchLocked, state.isInPictureInPictureMode, isCasting) {
            reconcileModalInteractionFlags(
                flags = flags,
                hasModalOpen = hasModalOpen,
                shouldCancelLongPress = hasModalOpen || recoveryVisible || touchLocked || state.isInPictureInPictureMode || isCasting,
            )
        }

        LaunchedEffect(touchLocked) {
            if (touchLocked) {
                showOsd = false
                showMiniGuide = false
                showRecentStrip = false
                showBroadcastPicker = false
                showSleepTimerModal = false
                showTuningModal = false
                showRecoveryOptions = false
                showGoBackToModal = false
                if (showCatchupDiagnosticsModal) viewModel.dismissCatchupDiagnostics()
                if (showChannelDiag30sModal) viewModel.dismissChannelDiagnostics30s()
                showExternalWarningDialog = false
                showEpisodeSwitcher = false
                showStreamVariants = false
                showChaptersSheet = false
                showEdgeSubtitleSyncBar = false
                trackPickerMode = null
                feedbackOpen = false
                showRecord = false
            }
        }

        LaunchedEffect(isCasting) {
            if (isCasting) {
                touchLocked = false
                trackPickerMode = null
                showTuningModal = false
                showRecoveryOptions = false
                showGoBackToModal = false
                showExternalWarningDialog = false
                showEpisodeSwitcher = false
                showStreamVariants = false
                showChaptersSheet = false
                showEdgeSubtitleSyncBar = false
                showRecord = false
            }
        }

        LaunchedEffect(sp.activeChannelId, sp.title) {
            showOsd = true
            bumpOsdTimer()
        }

        LaunchedEffect(autoSkipBannerSegmentType) {
            if (autoSkipBannerSegmentType != null) {
                delay(2_800L)
                autoSkipBannerSegmentType = null
            }
        }

        // Isolated progress poller + telemetry collector leaves (0 root recompositions at 1Hz/per-frame).
        PlayerProgressPollerLeaf(
            viewModel = viewModel,
            sp = sp,
            liveTimeshiftSec = state.liveTimeshiftSec,
            jellyfinSkipMode = state.jellyfinSkipMode,
            positiveSubtitleDelayActive = CaptionStylePresets.cueOverlayDelayMs(state.captionStyle.offsetMs) > 0L,
            showOsd = showOsd,
            isTabletopMode = isTabletopMode,
            progressState = progressState,
            onAutoSkipSegment = { autoSkipBannerSegmentType = it },
            onSeekDiscontinuity = ::markSubtitleSeekDiscontinuity,
        )

        PlayerTelemetryCollectorLeaf(
            viewModel = viewModel,
            playbackSessionKey = playbackSessionKey,
            activeChannelId = sp.activeChannelId,
            isLiveStream = sp.isLiveStream,
            errorMessage = sp.errorMessage,
            decodedWidth = sp.decodedWidth,
            isCasting = isCasting,
            showOsd = showOsd,
            showStatsForNerds = state.showStatsForNerds,
            showFormatBadges = state.showFormatBadges,
            diagnosticsState = diagnosticsState,
        )

        LaunchedEffect(showOsd) {
            if (!showOsd) {
                osdOpenedByZap = false
                flags.lastOsdFocusTarget = null
            }
        }

        // UI-PB-P1-7: Never auto-hide the OSD while paused so the viewer keeps a clear pause indicator.
        val osdTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(5_500)
        LaunchedEffect(showOsd, hasModalOpen, showEdgeSubtitleSyncBar, isTabletopMode, sp.isPaused, osdTimeoutMs) {
            if (showOsd && !hasModalOpen && !showEdgeSubtitleSyncBar && !isTabletopMode && !sp.isPaused) {
                while (osdKeepAlive.tryReceive().isSuccess) { }
                while (true) {
                    val signal = awaitPlayerChannelOrDelay(osdTimeoutMs, osdKeepAlive)
                    if (signal == null) {
                        showOsd = false
                        break
                    }
                }
            }
        }

        var wasShowUpNext by remember { mutableStateOf(false) }
        LaunchedEffect(localOsdInteractive, hasModalOpen, showEdgeSubtitleSyncBar, effectiveRecoveryVisible, touchLocked, unlockButtonVisible, showUpNextCard) {
            val upNextJustAppeared = showUpNextCard && !wasShowUpNext
            wasShowUpNext = showUpNextCard
            if (!hasModalOpen && !showEdgeSubtitleSyncBar) {
                delay(40L)
                if (touchLocked) {
                    if (unlockButtonVisible) {
                        runCatching { unlockFocusRequester.requestFocus() }
                    } else {
                        runCatching { surfaceFocusRequester.requestFocus() }
                    }
                } else if (effectiveRecoveryVisible) {
                    runCatching { retryFocusRequester.requestFocus() }
                } else if (showUpNextCard && (upNextJustAppeared || !localOsdInteractive)) {
                    runCatching { upNextPlayFocus.requestFocus() }
                } else if (localOsdInteractive) {
                    val suppressFocusSteal = osdRevealedByPointer && !state.isTvDevice
                    osdRevealedByPointer = false
                    if (!suppressFocusSteal) {
                        val target = flags.lastOsdFocusTarget
                        val restored = target != null && runCatching { target.requestFocus() }.getOrDefault(false)
                        if (!restored) {
                            runCatching { playPauseFocusRequester.requestFocus() }
                        }
                    }
                    flags.lastOsdFocusTarget = null
                } else if (!isSkipSegmentFocused) {
                    runCatching { surfaceFocusRequester.requestFocus() }
                }
            }
        }

        LaunchedEffect(showEdgeSubtitleSyncBar, touchLocked, hasModalOpen, isMobileTouch) {
            if (showEdgeSubtitleSyncBar && !touchLocked && !hasModalOpen && !isMobileTouch) {
                delay(40L)
                edgeSubtitleSyncFocusRequester.requestFocusSafely()
            }
        }

        val keypad = rememberChannelNumberInput(
            viewModel,
            state.activeProfile.id,
            !hasModalOpen && !touchLocked && sp.isLiveStream,
            sp.activeChannelId,
        )
        val channelNumberBuffer = keypad.display
        val noBackupMessage = stringResource(Res.string.err_no_backup_feed)

        LaunchedEffect(lastTapSeekLabel) {
            if (lastTapSeekLabel != null) {
                delay(900L)
                lastTapSeekLabel = null
            }
        }

        LaunchedEffect(gestureHud, gestureHudRequests) {
            for ((isBrightness, pct, level) in gestureHudRequests) {
                val res = if (isBrightness) Res.string.player_gesture_brightness else Res.string.player_gesture_volume
                gestureHud.show(getString(res, pct), level)
            }
        }

        LaunchedEffect(gestureHud) {
            while (true) {
                gestureHud.keepAlive.receive()
                while (awaitPlayerChannelOrDelay(1_200L, gestureHud.keepAlive) != null) {
                    // Keep HUD visible while drag events continue arriving
                }
                gestureHud.clear()
            }
        }

        fun executeRemoteAction(action: RemoteKeyAction, defaultAction: RemoteKeyAction) {
            val effective = if (action == RemoteKeyAction.DEFAULT) defaultAction else action
            when (effective) {
                RemoteKeyAction.DEFAULT, RemoteKeyAction.NONE -> Unit
                RemoteKeyAction.MINI_GUIDE -> if (sp.isLiveStream) showMiniGuide = true
                RemoteKeyAction.ALTERNATE_FEEDS -> if (sp.isLiveStream) {
                    if (sp.feedOptions.size > 1) showBroadcastPicker = true else viewModel.showToast(noBackupMessage)
                }
                RemoteKeyAction.RECENTS -> if (sp.isLiveStream) showRecentStrip = true
                RemoteKeyAction.AUDIO_CAPTIONS, RemoteKeyAction.AUDIO_TRACK -> {
                    viewModel.refreshTrackOptions(0)
                    trackPickerMode = TrackPickerMode.AUDIO
                }
                RemoteKeyAction.SUBTITLE_TRACK -> {
                    viewModel.refreshTrackOptions(0)
                    trackPickerMode = TrackPickerMode.CAPTIONS
                }
                RemoteKeyAction.START_OVER -> {
                    if (!(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
                        markSubtitleSeekDiscontinuity()
                        viewModel.startOverCurrentProgram()
                    }
                }
                RemoteKeyAction.RECORD -> {
                    // UI-PB-P1-10: Enforce !state.isMutationRestricted on hardware Record shortcuts.
                    if (!state.isMutationRestricted && state.enabledModules.effectiveDvr && sp.isLiveStream && activeChannel != null) {
                        val active = state.recordings.firstOrNull {
                            it.channelId == sp.activeChannelId && it.status == Recording.ACTIVE
                        }
                        if (active == null) showRecord = true else viewModel.stopRecording(active)
                    }
                }
                RemoteKeyAction.MULTI_VIEW -> {
                    when {
                        state.canReturnToMultiView -> viewModel.returnToMultiView()
                        state.multiViewBudget.isMultiViewSupported -> {
                            viewModel.closeSinglePlayer()
                            viewModel.selectSection(NavSection.MULTI_VIEW)
                        }
                        else -> viewModel.showToast(multiviewUnavailableToast)
                    }
                }
                RemoteKeyAction.STATS_FOR_NERDS -> viewModel.toggleStatsForNerds()
                RemoteKeyAction.SLEEP_TIMER -> showSleepTimerModal = true
                RemoteKeyAction.ASPECT_RATIO -> {
                    viewModel.cycleAspectMode()
                    showOsd = true
                    bumpOsdTimer()
                }
                RemoteKeyAction.LAST_CHANNEL -> viewModel.recallLastChannel()
                RemoteKeyAction.TV_GUIDE -> {
                    viewModel.closeSinglePlayer()
                    viewModel.selectSection(NavSection.TV_GUIDE)
                }
            }
        }

        fun handleBackOrEscape() {
            when {
                keypad.active -> keypad.cancel()
                touchLocked -> {
                    touchLocked = false
                    showOsd = true
                }
                feedbackOpen -> feedbackOpen = false
                showRecord -> showRecord = false
                showExternalWarningDialog -> showExternalWarningDialog = false
                showChannelDiag30sModal -> viewModel.dismissChannelDiagnostics30s()
                showCatchupDiagnosticsModal -> viewModel.dismissCatchupDiagnostics()
                showGoBackToModal -> showGoBackToModal = false
                showEpisodeSwitcher -> showEpisodeSwitcher = false
                showStreamVariants -> showStreamVariants = false
                showChaptersSheet -> showChaptersSheet = false
                showEdgeSubtitleSyncBar -> showEdgeSubtitleSyncBar = false
                trackPickerMode != null -> trackPickerMode = null
                showTuningModal -> showTuningModal = false
                showRecoveryOptions -> showRecoveryOptions = false
                showSleepTimerModal -> showSleepTimerModal = false
                showBroadcastPicker -> showBroadcastPicker = false
                showRecentStrip -> showRecentStrip = false
                showMiniGuide -> showMiniGuide = false
                sp.upNextCountdownSec > 0 -> viewModel.cancelUpNextCountdown()
                !isCasting && showOsd -> showOsd = false
                state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
                state.canReturnToMultiView -> viewModel.returnToMultiView()
                else -> viewModel.closeSinglePlayer(resumeGuidePreview = true)
            }
        }

        PlatformBackHandler(enabled = !state.isInPictureInPictureMode) {
            handleBackOrEscape()
        }

        val unlockControlsLabel = stringResource(Res.string.player_unlock_controls)
        val touchLockSemantics = if (touchLocked && !unlockButtonVisible) {
            Modifier.semantics {
                role = Role.Button
                contentDescription = unlockControlsLabel
                onClick(label = unlockControlsLabel) {
                    revealTouchUnlockButton()
                    true
                }
            }
        } else {
            Modifier
        }

        PlaybackFrame(
            state = state,
            slotsFlow = viewModel.playbackEngine.slots,
            isCasting = isCasting,
            onVideoBoundsChange = onVideoBoundsChange,
            onTabletopChanged = { tabletop ->
                isTabletopMode = tabletop
                if (tabletop) showOsd = true
            },
            showScrims = !isCasting && showOsd && !touchLocked && !hasModalOpen && !state.isInPictureInPictureMode,
            modifier = Modifier
                .fillMaxSize()
                .then(touchLockSemantics)
                .onPreviewKeyEvent { ev ->
                    val isDown = ev.type == KeyEventType.KeyDown
                    val isUp = ev.type == KeyEventType.KeyUp
                    val repeatCount = ev.dialbirdRepeatCount
                    val isCanceled = ev.dialbirdIsCanceled
                    val confirmKey = isConfirmKey(ev.key)
                    // Any fresh confirm key press clears a stale long-press suppression flag.
                    if (isDown && repeatCount == 0 && confirmKey) {
                        flags.consumeNextConfirmUp = false
                    }
                    // Consume orphan confirm key-up after OK long-press so it never triggers a newly focused pill/modal (U-P4)
                    if (isUp && confirmKey && flags.consumeNextConfirmUp) {
                        flags.consumeNextConfirmUp = false
                        flags.okPressArmed = false
                        flags.okLongPressFired = false
                        return@onPreviewKeyEvent true
                    }
                    if (state.isInPictureInPictureMode) return@onPreviewKeyEvent false
                    if (touchLocked) {
                        if (ev.isEscapeKey()) {
                            if (isUp && !isCanceled) {
                                handleBackOrEscape()
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (ev.isVolumeKey() || ev.isBackKey()) {
                            return@onPreviewKeyEvent false
                        }
                        if (confirmKey) {
                            if (!unlockButtonVisible) {
                                if (isDown && repeatCount == 0) {
                                    revealTouchUnlockButton()
                                    flags.touchUnlockArmed = false
                                }
                                return@onPreviewKeyEvent true
                            }
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    if (repeatCount == 0) flags.touchUnlockArmed = true
                                }
                                KeyEventType.KeyUp -> {
                                    val unlock = flags.touchUnlockArmed && !isCanceled
                                    flags.touchUnlockArmed = false
                                    if (unlock) {
                                        touchLocked = false
                                        showOsd = true
                                    }
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (hasModalOpen) {
                        if ((showMiniGuide || showRecentStrip) && ev.isEscapeKey()) {
                            if (isUp && !isCanceled) {
                                handleBackOrEscape()
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (ev.isGuideKey() || ev.isTvKey() || ev.isSearchKey()) {
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent false
                    }
                    if (sp.isLiveStream && keypad.handle(ev)) return@onPreviewKeyEvent true
                    if (ev.isEscapeKey()) {
                        if (isUp && !isCanceled) {
                            handleBackOrEscape()
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (ev.isSpaceKey()) {
                        if (isUp) {
                            viewModel.togglePauseSinglePlayer()
                            showOsd = true
                        }
                        return@onPreviewKeyEvent true
                    }

                    if (isUp && (ev.isMediaFastForwardKey() || ev.isMediaRewindKey())) {
                        if (seekCoalescer.isActive) {
                            flushCoalescedSeek()
                            return@onPreviewKeyEvent true
                        }
                    }

                    if (isDown) {
                        bumpOsdTimer()

                        if (!state.isTvDevice && ev.key == Key.F && !ev.isCtrlPressed && !ev.isAltPressed && !ev.isMetaPressed) {
                            if (ev.isShiftPressed) {
                                if (sp.isLiveStream) {
                                    if (repeatCount == 0) executeRemoteAction(RemoteKeyAction.ALTERNATE_FEEDS, RemoteKeyAction.NONE)
                                    return@onPreviewKeyEvent true
                                }
                            } else if (toggleFullscreen != null) {
                                if (repeatCount == 0) toggleFullscreen()
                                return@onPreviewKeyEvent true
                            }
                        }

                        when {
                            ev.isMediaPlayPauseKey() -> {
                                if (repeatCount == 0) viewModel.togglePauseSinglePlayer()
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            ev.isMediaPlayKey() -> {
                                viewModel.resumeSinglePlayerIfPaused()
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            ev.isMediaPauseKey() -> {
                                viewModel.pauseSinglePlayerIfPlaying()
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            ev.isMediaFastForwardKey() -> {
                                if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                                    stepCoalescedSeek(15_000L, isRepeat = repeatCount > 0)
                                    showOsd = true
                                    return@onPreviewKeyEvent true
                                }
                            }
                            ev.isMediaRewindKey() -> {
                                if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                                    stepCoalescedSeek(-15_000L, isRepeat = repeatCount > 0)
                                } else {
                                    viewModel.showToast(liveRewindUnavailable)
                                }
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            sp.isLiveStream && ev.isChannelUpKey() -> {
                                viewModel.zapChannel(1)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            sp.isLiveStream && ev.isChannelDownKey() -> {
                                viewModel.zapChannel(-1)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            ev.isCaptionsKey() -> {
                                viewModel.refreshTrackOptions(0)
                                trackPickerMode = TrackPickerMode.CAPTIONS
                                return@onPreviewKeyEvent true
                            }
                            ev.isGuideKey() -> {
                                if (repeatCount == 0) {
                                    if (sp.isLiveStream) {
                                        showMiniGuide = true
                                    } else {
                                        viewModel.closeSinglePlayer()
                                        viewModel.selectSection(NavSection.TV_GUIDE)
                                    }
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isTvKey() -> {
                                if (repeatCount == 0) {
                                    viewModel.closeSinglePlayer()
                                    viewModel.selectSection(NavSection.TV_GUIDE)
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isProgRedKey() -> {
                                if (repeatCount == 0) {
                                    executeRemoteAction(state.remoteKeyBindings.red, RemoteKeyAction.RECORD)
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isProgGreenKey() -> {
                                if (repeatCount == 0) {
                                    executeRemoteAction(state.remoteKeyBindings.green, RemoteKeyAction.AUDIO_CAPTIONS)
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isProgYellowKey() -> {
                                if (repeatCount == 0) {
                                    executeRemoteAction(state.remoteKeyBindings.yellow, RemoteKeyAction.MULTI_VIEW)
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isProgBlueKey() -> {
                                if (repeatCount == 0) {
                                    executeRemoteAction(state.remoteKeyBindings.blue, RemoteKeyAction.STATS_FOR_NERDS)
                                }
                                return@onPreviewKeyEvent true
                            }
                            ev.isInfoKey() || ev.isMenuKey() -> {
                                osdOpenedByZap = false
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }

                        // P0-02 + M258: Keep D-pad Up/Down/Left/Right working while the auto-focused Skip Intro/Credits
                        // pill is shown with OSD hidden; only exclude confirmKey so OK/Center reaches the skip pill.
                        if (!hasModalOpen && !showEdgeSubtitleSyncBar && !recoveryVisible && !showUpNextCard && (!showOsd || osdOpenedByZap)) {
                            when {
                                ev.isDpadUpKey() -> {
                                    if (sp.isLiveStream) {
                                        osdOpenedByZap = true
                                        showOsd = true
                                        viewModel.zapChannel(1)
                                    } else {
                                        osdOpenedByZap = false
                                        showOsd = true
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                ev.isDpadDownKey() -> {
                                    if (sp.isLiveStream) {
                                        osdOpenedByZap = true
                                        showOsd = true
                                        viewModel.zapChannel(-1)
                                    } else {
                                        osdOpenedByZap = false
                                        showOsd = true
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                ev.isDpadLeftKey() -> {
                                    if (osdOpenedByZap) {
                                        osdOpenedByZap = false
                                        return@onPreviewKeyEvent true
                                    }
                                    if (!sp.isLiveStream) {
                                        markSubtitleSeekDiscontinuity()
                                        viewModel.seekRelativeSinglePlayer(-15_000L)
                                        lastTapSeekLabel = seekMinus15Label
                                        showOsd = true
                                    } else if (isRtl) {
                                        showMiniGuide = true
                                    } else {
                                        showRecentStrip = true
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                ev.isDpadRightKey() -> {
                                    if (osdOpenedByZap) {
                                        osdOpenedByZap = false
                                        return@onPreviewKeyEvent true
                                    }
                                    if (!sp.isLiveStream) {
                                        markSubtitleSeekDiscontinuity()
                                        viewModel.seekRelativeSinglePlayer(15_000L)
                                        lastTapSeekLabel = seekPlus15Label
                                        showOsd = true
                                    } else if (!isRtl) {
                                        showMiniGuide = true
                                    } else {
                                        showRecentStrip = true
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                confirmKey && !isSkipSegmentFocused -> {
                                    if (osdOpenedByZap) {
                                        osdOpenedByZap = false
                                        return@onPreviewKeyEvent true
                                    }
                                    if (repeatCount == 0) {
                                        flags.okPressArmed = true
                                        flags.okLongPressFired = false
                                        flags.okLongPressJob?.cancel()
                                        flags.okLongPressJob = scope.launch {
                                            delay(550L)
                                            if (flags.okPressArmed && !flags.okLongPressFired && !isCasting && !hasModalOpen && !showEdgeSubtitleSyncBar &&
                                                !recoveryVisible && !touchLocked && !state.isInPictureInPictureMode &&
                                                !isSkipSegmentFocused && (!showOsd || osdOpenedByZap)
                                            ) {
                                                flags.okLongPressFired = true
                                                flags.consumeNextConfirmUp = true
                                                flags.okPressArmed = false
                                                executeRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                                            }
                                        }
                                    } else if (flags.okPressArmed && !flags.okLongPressFired &&
                                        (ev.dialbirdIsLongPress || repeatCount >= 4)
                                    ) {
                                        flags.okLongPressJob?.cancel()
                                        flags.okLongPressJob = null
                                        flags.okLongPressFired = true
                                        flags.consumeNextConfirmUp = true
                                        flags.okPressArmed = false
                                        executeRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                !state.isTvDevice && ev.isGKey() && repeatCount == 0 -> {
                                    if (sp.isLiveStream) {
                                        showMiniGuide = true
                                    } else {
                                        viewModel.closeSinglePlayer()
                                        viewModel.selectSection(NavSection.TV_GUIDE)
                                    }
                                    return@onPreviewKeyEvent true
                                }
                                !state.isTvDevice && ev.isMKey() && repeatCount == 0 && desktopMuteToggle != null -> {
                                    desktopMuteToggle()
                                    showOsd = true
                                    return@onPreviewKeyEvent true
                                }
                                !state.isTvDevice && sp.isLiveStream && (ev.isPageUpKey() || ev.isPlusKey()) -> {
                                    viewModel.zapChannel(1)
                                    showOsd = true
                                    return@onPreviewKeyEvent true
                                }
                                !state.isTvDevice && sp.isLiveStream && (ev.isPageDownKey() || ev.isMinusKey()) -> {
                                    viewModel.zapChannel(-1)
                                    showOsd = true
                                    return@onPreviewKeyEvent true
                                }
                            }
                        }
                    } else if (isUp && confirmKey) {
                        flags.okLongPressJob?.cancel()
                        flags.okLongPressJob = null
                        if (!hasModalOpen && !showEdgeSubtitleSyncBar && !showOsd && !recoveryVisible && !showUpNextCard && !isSkipSegmentFocused) {
                            val shouldToggleOsd = flags.okPressArmed && !flags.okLongPressFired && !isCanceled
                            flags.okPressArmed = false
                            flags.okLongPressFired = false
                            if (shouldToggleOsd) {
                                showOsd = true
                                bumpOsdTimer()
                            }
                            return@onPreviewKeyEvent true
                        }
                        flags.okPressArmed = false
                        flags.okLongPressFired = false
                    }
                    false
                }
                .focusRequester(surfaceFocusRequester)
                .focusable((touchLocked && !unlockButtonVisible) || (!touchLocked && (!localOsdInteractive || coalescedSeekTargetMs != null) && !hasModalOpen && !effectiveRecoveryVisible && !showEdgeSubtitleSyncBar))
                .pointerInput(state.isInPictureInPictureMode, isCasting, sp.isLiveStream, sp.isSeekable, state.liveTimeshiftSec, hasModalOpen, touchLocked, playbackSessionKey) {
                    if (state.isInPictureInPictureMode || isCasting) return@pointerInput
                    if (touchLocked) {
                        // UI-P1-12: Tap anywhere while touch-locked to briefly reveal Unlock button.
                        detectTapGestures(
                            onTap = { revealTouchUnlockButton() },
                        )
                        return@pointerInput
                    }
                    val canDoubleTapSeek = !sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)
                    if (!canDoubleTapSeek) {
                        detectTapGestures(
                            onTap = {
                                when {
                                    showRecentStrip -> showRecentStrip = false
                                    showMiniGuide -> showMiniGuide = false
                                    else -> {
                                        showOsd = !showOsd
                                        bumpOsdTimer()
                                    }
                                }
                            },
                            onDoubleTap = toggleFullscreen?.let { toggle ->
                                { _ -> toggle() }
                            },
                        )
                    } else {
                        detectTapGestures(
                            onTap = {
                                when {
                                    showRecentStrip -> showRecentStrip = false
                                    showMiniGuide -> showMiniGuide = false
                                    else -> {
                                        showOsd = !showOsd
                                        bumpOsdTimer()
                                    }
                                }
                            },
                            onDoubleTap = { offset ->
                                if (size.width > 0) {
                                    if (offset.x < size.width * 0.4f) {
                                        markSubtitleSeekDiscontinuity()
                                        viewModel.seekRelativeSinglePlayer(-15_000L)
                                        lastTapSeekLabel = seekMinus15Label
                                        showOsd = true
                                        bumpOsdTimer()
                                    } else if (offset.x > size.width * 0.6f) {
                                        markSubtitleSeekDiscontinuity()
                                        viewModel.seekRelativeSinglePlayer(15_000L)
                                        lastTapSeekLabel = seekPlus15Label
                                        showOsd = true
                                        bumpOsdTimer()
                                    } else if (toggleFullscreen != null) {
                                        toggleFullscreen()
                                    } else {
                                        viewModel.togglePauseSinglePlayer()
                                        showOsd = true
                                        bumpOsdTimer()
                                    }
                                }
                            },
                        )
                    }
                }
                .pointerInput(state.isTvDevice, state.isInPictureInPictureMode, isCasting, hasModalOpen, touchLocked) {
                    if (state.isTvDevice || PlatformSystemInfo.sdkInt != 0 || state.isInPictureInPictureMode || isCasting || hasModalOpen || touchLocked) {
                        return@pointerInput
                    }
                    var lastPos: androidx.compose.ui.geometry.Offset? = null
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (event.type == androidx.compose.ui.input.pointer.PointerEventType.Move ||
                                event.type == androidx.compose.ui.input.pointer.PointerEventType.Enter
                            ) {
                                val pos = event.changes.firstOrNull()?.position
                                if (pos != null && pos != lastPos) {
                                    lastPos = pos
                                    if (!showOsd || osdOpenedByZap) {
                                        osdRevealedByPointer = true
                                        osdOpenedByZap = false
                                        showOsd = true
                                    }
                                    bumpOsdTimer()
                                }
                            }
                        }
                    }
                }
                .pointerInput(isMobileTouch, state.isInPictureInPictureMode, isCasting, hasModalOpen, touchLocked, platformUi) {
                    if (!isMobileTouch || state.isInPictureInPictureMode || isCasting || hasModalOpen || touchLocked) return@pointerInput
                    val edgeGuardPx = 24.dp.toPx()
                    var verticalGestureActive = false
                    var isBrightnessSide = true
                    var dragFraction = 0.5f
                    var lastHudPercent = -1
                    detectVerticalDragGestures(
                        onDragStart = { startOffset ->
                            val withinVerticalBounds = startOffset.y >= edgeGuardPx && startOffset.y <= (size.height - edgeGuardPx)
                            verticalGestureActive = withinVerticalBounds && size.height > 0 && size.width > 0
                            if (!verticalGestureActive) return@detectVerticalDragGestures
                            lastHudPercent = -1
                            isBrightnessSide = startOffset.x < size.width / 2f
                            dragFraction = if (isBrightnessSide) {
                                platformUi.getScreenBrightnessFraction().coerceIn(0.02f, 1f)
                            } else {
                                platformUi.getMediaVolumeFraction().coerceIn(0f, 1f)
                            }
                        },
                        onVerticalDrag = { _, dragAmount ->
                            if (!verticalGestureActive) return@detectVerticalDragGestures
                            val span = (size.height * 0.65f).coerceAtLeast(120f)
                            val delta = -dragAmount / span
                            if (isBrightnessSide) {
                                dragFraction = (dragFraction + delta).coerceIn(0.02f, 1f)
                                flags.brightnessAdjustedByGesture = true
                                platformUi.setScreenBrightnessFraction(dragFraction)
                                val pct = (dragFraction * 100f).roundToInt().coerceIn(0, 100)
                                if (pct != lastHudPercent) {
                                    lastHudPercent = pct
                                    gestureHudRequests.trySend(Triple(true, pct, dragFraction))
                                }
                            } else {
                                dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                                platformUi.setMediaVolumeFraction(dragFraction)
                                val pct = (dragFraction * 100f).roundToInt().coerceIn(0, 100)
                                if (pct != lastHudPercent) {
                                    lastHudPercent = pct
                                    gestureHudRequests.trySend(Triple(false, pct, dragFraction))
                                }
                            }
                        },
                        onDragEnd = { verticalGestureActive = false },
                        onDragCancel = { verticalGestureActive = false },
                    )
                }
                .pointerInput(isMobileTouch, state.isInPictureInPictureMode, isCasting, hasModalOpen, touchLocked, sp.isLiveStream, sp.isSeekable, playbackSessionKey) {
                    if (!isMobileTouch || state.isInPictureInPictureMode || isCasting || hasModalOpen || touchLocked) return@pointerInput
                    if (sp.isLiveStream || !sp.isSeekable) return@pointerInput
                    val edgeGuardPx = 24.dp.toPx()
                    var horizontalGestureActive = false
                    var basePosMs = 0L
                    var totalDragPx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { startOffset ->
                            val withinHorizontalBounds = startOffset.x >= edgeGuardPx && startOffset.x <= (size.width - edgeGuardPx)
                            if (!withinHorizontalBounds || size.width <= 0) {
                                horizontalGestureActive = false
                                return@detectHorizontalDragGestures
                            }
                            val slotHandle = if (viewModel.playbackEngine.hasSlot(0)) viewModel.playbackEngine.acquireSlot(0) else null
                            val dur = viewModel.playerTitleDuration(slotHandle?.durationMs()?.takeIf { it > 0L } ?: progressState.durationMs)
                            if (dur <= 0L) {
                                horizontalGestureActive = false
                                return@detectHorizontalDragGestures
                            }
                            progressState.durationMs = dur
                            basePosMs = (slotHandle?.currentPositionMs()?.let(viewModel::playerTitlePosition) ?: progressState.positionMs).coerceAtLeast(0L)
                            totalDragPx = 0f
                            horizontalSeekDeltaMs = 0L
                            horizontalSeekPreviewMs = null
                            horizontalGestureActive = true
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            if (!horizontalGestureActive) return@detectHorizontalDragGestures
                            val dur = progressState.durationMs
                            if (dur <= 0L) return@detectHorizontalDragGestures
                            totalDragPx += dragAmount
                            val widthPx = size.width.coerceAtLeast(1)
                            val deltaMs = ((totalDragPx / widthPx.toFloat()) * minOf(dur.toFloat(), 180_000f)).toLong()
                            val target = (basePosMs + deltaMs).coerceIn(0L, dur)
                            val signedDelta = target - basePosMs
                            horizontalSeekDeltaMs = signedDelta
                            if (signedDelta != 0L) {
                                horizontalSeekPreviewMs = target
                            }
                        },
                        onDragEnd = {
                            val wasActive = horizontalGestureActive
                            val dur = progressState.durationMs
                            val signedDelta = horizontalSeekDeltaMs
                            val target = horizontalSeekPreviewMs
                            horizontalGestureActive = false
                            horizontalSeekPreviewMs = null
                            horizontalSeekDeltaMs = 0L
                            if (wasActive && dur > 0L && signedDelta != 0L && target != null) {
                                markSubtitleSeekDiscontinuity()
                                viewModel.seekToSinglePlayer(target)
                                showOsd = true
                                bumpOsdTimer()
                            }
                        },
                        onDragCancel = {
                            horizontalGestureActive = false
                            horizontalSeekPreviewMs = null
                            horizontalSeekDeltaMs = 0L
                        },
                    )
                },
            videoOverlays = {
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
                val measuredBottomOsdDp = with(overlayDensity) { bottomOsdHeightPx.toDp() }
                val subBottomPadding = when {
                    !isCasting && showOsd && !touchLocked && !state.isInPictureInPictureMode && !isTabletopMode ->
                        24.dp + maxOf(88.dp, measuredBottomOsdDp + 8.dp)
                    state.subUseMargins -> 6.dp
                    else -> 24.dp
                }
                LiveSubtitleOverlayHost(
                    viewModel = viewModel,
                    captionStyle = state.captionStyle,
                    isPaused = sp.isPaused,
                    seekGeneration = subtitleSeekGeneration,
                    resetKey = playbackSessionKey,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 32.dp, end = 32.dp, top = 24.dp, bottom = subBottomPadding),
                )

                if (!state.isInPictureInPictureMode) {
                    val measuredTopOsdDp = with(overlayDensity) { topOsdHeightPx.toDp() }
                    // Permanent Corner Clock (isolated leaf so 60s minute ticks never recompose PlayerScreen)
                    if (!touchLocked && !showOsd && !hasModalOpen && state.showCornerClock) {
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
                        touchLocked = touchLocked,
                        hasModalOpen = hasModalOpen,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(
                                top = when {
                                    showOsd && !isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
                                    !touchLocked && !showOsd && !hasModalOpen && state.showCornerClock -> 58.dp
                                    else -> 18.dp
                                },
                                end = 18.dp,
                            ),
                    )

                    // Kodi-style non-obscuring compact top-edge Subtitle Sync bar
                    AnimatedVisibility(
                        visible = showEdgeSubtitleSyncBar && !touchLocked && !hasModalOpen,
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
                                bumpOsdTimer()
                            },
                            onDismiss = { showEdgeSubtitleSyncBar = false },
                            resetFocusRequester = edgeSubtitleSyncFocusRequester,
                            autoFocusOnShow = !isMobileTouch,
                        )
                    }

                    // Horizontal drag seek preview with Trickplay sprite thumbnail (mobile touch)
                    val dragTargetMs = horizontalSeekPreviewMs
                    if (dragTargetMs != null && !touchLocked && !hasModalOpen) {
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
                            val signPrefix = if (horizontalSeekDeltaMs >= 0L) "+" else "-"
                            val deltaSec = abs(horizontalSeekDeltaMs / 1000L).toInt()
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
                        segmentType = autoSkipBannerSegmentType,
                        visible = !touchLocked && !hasModalOpen,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 24.dp, bottom = if (showOsd) 128.dp else 28.dp),
                    )

                    // Stats for Nerds translucent HUD (isolated leaf so 1s polling never recomposes PlayerScreen)
                    if (!touchLocked && state.showStatsForNerds && !hasModalOpen) {
                        val statsAlignment = if (!isTabletopMode && showOsd) Alignment.CenterStart else Alignment.TopStart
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
                        touchLocked = touchLocked,
                        showOsd = showOsd,
                        isTabletopMode = isTabletopMode,
                        hasModalOpen = hasModalOpen,
                        channelNumberBuffer = channelNumberBuffer,
                        topOsdHeightPx = topOsdHeightPx,
                        bottomOsdHeightPx = bottomOsdHeightPx,
                        controlsHeightPx = controlsHeightPx,
                        modifier = Modifier.align(Alignment.TopEnd),
                    )

                    PlayerUpNextCountdownCard(
                        visible = showUpNextCard,
                        isCatchup = sp.upNextIsCatchup,
                        countdownSecFlow = viewModel.upNextCountdownSecFlow,
                        nextTitle = sp.nextEpisodeTitle.ifBlank { sp.title },
                        playNowFocus = upNextPlayFocus,
                        onPlayNow = viewModel::confirmUpNextNow,
                        onCancel = viewModel::cancelUpNextCountdown,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 24.dp, bottom = if (showOsd) 128.dp else 28.dp),
                    )

                    PlayerSkipSegmentHost(
                        sp = sp,
                        jellyfinSkipMode = state.jellyfinSkipMode,
                        progressState = progressState,
                        viewModel = viewModel,
                        touchLocked = touchLocked,
                        hasModalOpen = hasModalOpen,
                        isInPictureInPictureMode = state.isInPictureInPictureMode,
                        effectiveRecoveryVisible = effectiveRecoveryVisible,
                        showUpNextCard = showUpNextCard,
                        showOsd = showOsd,
                        isTvDevice = state.isTvDevice,
                        localOsdInteractive = localOsdInteractive,
                        restoreSurfaceFocus = surfaceFocusRequester,
                        onBumpOsdTimer = ::bumpOsdTimer,
                        onSkipFocusChanged = { isSkipSegmentFocused = it },
                        onSeekPerformed = ::markSubtitleSeekDiscontinuity,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 24.dp, bottom = if (showOsd) 128.dp else 28.dp),
                    )

                    // Handheld Brightness / Volume swipe gesture HUD (isolated leaf — 0 root recompositions during 60–120fps drags)
                    if (!touchLocked) {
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
                            retryFocusRequester = retryFocusRequester,
                            onOpenRecoveryOptions = { showRecoveryOptions = true },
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
                    } else if (lastTapSeekLabel != null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .clip(PlayerHudCardShape)
                                .background(CinemaGlassDarkPalette.overlayPanel)
                                .border(1.dp, PlayerAccent, PlayerHudCardShape)
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                        ) {
                            Text(lastTapSeekLabel.orEmpty(), color = PlayerWhite, style = TabularTextStyle, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
            },
        ) {
            if (state.isInPictureInPictureMode) return@PlaybackFrame
            if (touchLocked) {
                if (unlockButtonVisible) {
                    Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.player_unlock_controls),
                            focusRequester = unlockFocusRequester,
                        ) {
                            touchLocked = false
                            showOsd = true
                        }
                    }
                }
                return@PlaybackFrame
            }

            // The TV guide drawer shares channel data and filters with the handheld mini-guide.
            if (showMiniGuide) {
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
                        showMiniGuide = false
                        if (ch.channelId != sp.activeChannelId) viewModel.openChannelInSinglePlayer(ch)
                    },
                    onDismiss = { showMiniGuide = false },
                )
            }

            // Recent History Quick Strip (U-H2 + UI-PB-P2-1: off-thread channel lookup)
            if (showRecentStrip) {
                PlayerRecentChannelsStrip(
                    recentChannelIds = state.recentChannelIds,
                    visibleChannels = state.visibleChannels,
                    activeChannelId = sp.activeChannelId,
                    epgByChannelId = state.epgByChannelId,
                    epgSummaryEpochSec = state.epgSummaryEpochSec,
                    onSelectChannel = { ch ->
                        showRecentStrip = false
                        viewModel.openChannelInSinglePlayer(ch)
                    },
                    onDismiss = { showRecentStrip = false },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            // Cast Remote Surface (Handheld only, when connected to Chromecast)
            if (isCasting && !showMiniGuide && !showRecentStrip && castUi != null) {
                castUi.RemotePlayerOverlay(
                    store = viewModel,
                    channelTitle = sp.title,
                    channelSubtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                    logoUrl = activeChannel?.logoUrl.orEmpty(),
                    isLive = sp.isLiveStream,
                    hasFeedOptions = sp.feedOptions.size > 1,
                    feedOptionsCount = sp.feedOptions.size,
                    onOpenRoutePicker = { showCastPicker?.invoke() },
                    onOpenMiniGuide = { showMiniGuide = true },
                    onOpenRecents = { showRecentStrip = true },
                    onOpenBroadcastPicker = { showBroadcastPicker = true },
                    onOpenSleepTimer = { showSleepTimerModal = true },
                    onCloseToMiniController = { viewModel.closeSinglePlayer() },
                )
            }

            // Top & Bottom OSD Controls
            if (!isCasting && showOsd && !showMiniGuide && !showRecentStrip) {
                DisposableEffect(Unit) {
                    onDispose {
                        topOsdHeightPx = 0
                        bottomOsdHeightPx = 0
                        controlsHeightPx = 0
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
                    onBumpOsdTimer = ::bumpOsdTimer,
                    onHeightMeasured = { topOsdHeightPx = it },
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
                    adjacentEpisodeCount = adjacentEpisodes.size,
                    progressState = progressState,
                    isRtl = isRtl,
                    canForceOrientation = canForceOrientation,
                    seekMinus15Label = seekMinus15Label,
                    seekPlus15Label = seekPlus15Label,
                    trickplayImageLoader = trickplayImageLoader,
                    trickplayCacheScope = trickplayCacheScope,
                    tvTimelineFocusRequester = tvTimelineFocusRequester,
                    playPauseFocusRequester = playPauseFocusRequester,
                    osdMiniGuideFocus = osdMiniGuideFocus,
                    osdRecordFocus = osdRecordFocus,
                    osdBroadcastsFocus = osdBroadcastsFocus,
                    osdAudioFocus = osdAudioFocus,
                    osdCaptionsFocus = osdCaptionsFocus,
                    osdOptionsFocus = osdOptionsFocus,
                    osdGoBackFocus = osdGoBackFocus,
                    osdEpisodesFocus = osdEpisodesFocus,
                    osdVariantsFocus = osdVariantsFocus,
                    osdChaptersFocus = osdChaptersFocus,
                    onBumpOsdTimer = ::bumpOsdTimer,
                    onRememberFocusTarget = { flags.lastOsdFocusTarget = it },
                    onSeekTo = { targetMs ->
                        markSubtitleSeekDiscontinuity()
                        viewModel.seekToSinglePlayer(targetMs)
                        bumpOsdTimer()
                    },
                    onSeekRelative = { deltaMs, label ->
                        bumpOsdTimer()
                        markSubtitleSeekDiscontinuity()
                        viewModel.seekRelativeSinglePlayer(deltaMs)
                        if (label != null) {
                            lastTapSeekLabel = label
                        }
                    },
                    coalescedSeekTargetMs = coalescedSeekTargetMs,
                    onCoalescedSeekStep = ::stepCoalescedSeek,
                    onCoalescedSeekFlush = ::flushCoalescedSeek,
                    onJumpToLive = {
                        bumpOsdTimer()
                        markSubtitleSeekDiscontinuity()
                        viewModel.jumpToLiveEdgeSinglePlayer()
                    },
                    onStartOver = {
                        bumpOsdTimer()
                        markSubtitleSeekDiscontinuity()
                        viewModel.startOverCurrentProgram()
                    },
                    onOpenGoBackTo = { showGoBackToModal = true },
                    onOpenMiniGuide = { showMiniGuide = true },
                    onOpenRecordDialog = { showRecord = true },
                    onOpenBroadcastPicker = { showBroadcastPicker = true },
                    onOpenEpisodeSwitcher = { showEpisodeSwitcher = true },
                    onOpenStreamVariants = { showStreamVariants = true },
                    onOpenChapters = { showChaptersSheet = true },
                    onOpenAudioTracks = {
                        viewModel.refreshTrackOptions(0)
                        trackPickerMode = TrackPickerMode.AUDIO
                    },
                    onOpenCaptionsTracks = {
                        viewModel.refreshTrackOptions(0)
                        trackPickerMode = TrackPickerMode.CAPTIONS
                    },
                    onOpenOptions = { showTuningModal = true },
                    onRotatePlayback = onRotatePlayback,
                    onLockControls = {
                        touchLocked = true
                        showOsd = false
                    },
                    onEnterPip = onEnterPip,
                    onBoundsMeasured = { bottomPx, parentPx ->
                        bottomOsdHeightPx = bottomPx
                        controlsHeightPx = parentPx
                    },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            if (showBroadcastPicker && sp.feedOptions.size > 1) {
                val recIdx = selectHealthyFeedIndex(sp.feedOptions, state.unhealthyChannelIds)
                BroadcastPickerDialog(
                    title = sp.title,
                    feeds = sp.feedOptions,
                    recommendedIndex = recIdx,
                    activeIndex = sp.activeFeedIndex,
                    isInPlayer = true,
                    unhealthyIds = state.unhealthyChannelIds,
                    onSelectFeed = { idx ->
                        showBroadcastPicker = false
                        viewModel.switchFeedInPlayer(idx)
                    },
                    onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
                    onDismiss = { showBroadcastPicker = false },
                )
            }

            trackPickerMode?.let { mode ->
                val tracks = if (mode == TrackPickerMode.AUDIO) sp.audioTracks else sp.subtitleTracks
                TrackSelectionDialog(
                    findSubtitles = {
                        val plex = viewModel.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                        if (plex != null && !plex.plan.isOffline && !state.cast.isConnectingOrConnected &&
                            viewModel.plexController.canFindSubtitles(plex.item)
                        ) {
                            PlexFindSubtitles(
                                viewModel,
                                plex.item,
                                plex.plan.activePartId,
                                state.plex.sessionRevision,
                            ) { media, id ->
                                viewModel.activateAddedPlexSubtitle(media, id, plex.plan.sessionIdentifier)
                                trackPickerMode = null
                            }
                        }
                    },
                    mode = mode,
                    tracks = tracks,
                    audioSyncState = audioSyncState,
                    onSelectAudioSyncScope = { audioSyncScope = it },
                    captionOffsetMs = state.captionStyle.offsetMs,
                    onAdjustAudioSync = { nextOffset ->
                        applyAudioSyncAdjustment(
                            syncState = audioSyncState,
                            activeChannelId = sp.activeChannelId,
                            nextOffsetMs = nextOffset,
                            onSetChannelOffset = viewModel::setChannelAudioOffsetMs,
                            onSetGlobalOffset = viewModel::setAudioSyncOffsetMs,
                        )
                    },
                    onAdjustCaptionOffset = { nextOffsetMs ->
                        viewModel.setVodCaptionOffsetMs(nextOffsetMs)
                    },
                    onOpenEdgeSyncBar = {
                        trackPickerMode = null
                        showEdgeSubtitleSyncBar = true
                    },
                    onSelect = { opt ->
                        trackPickerMode = null
                        if (mode == TrackPickerMode.AUDIO) {
                            if (opt != null) viewModel.selectAudioTrack(opt)
                        } else {
                            viewModel.selectSubtitleTrack(opt)
                        }
                    },
                    onDismiss = { trackPickerMode = null },
                )
            }

            if (showSleepTimerModal) {
                SleepTimerDialog(
                    viewModel = viewModel,
                    onSelectMinutes = { mins ->
                        showSleepTimerModal = false
                        viewModel.setSleepTimerMinutes(mins)
                    },
                    onDismiss = { showSleepTimerModal = false },
                )
            }

            if (showTuningModal) {
                val chPref = state.channelPrefs[sp.activeChannelId]
                val effectiveDecoder = sp.videoDecoderOverride
                    ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
                    ?: state.videoDecoderMode
                val effectiveAudioMode = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }
                    ?.let { AudioOutputMode.fromString(it) } ?: state.audioOutputMode
                val effectiveEnginePref = chPref?.preferredEngine
                    ?.takeIf { it.isNotBlank() && it != "AUTO" }
                    ?.let { PlaybackEnginePreference.fromString(it) }
                    ?: state.playbackEnginePreference
                val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
                PlayerQuickOptionsDialog(
                    viewModel = viewModel,
                    audioSyncState = audioSyncState,
                    onSelectAudioSyncScope = { audioSyncScope = it },
                    audioGainPercent = sp.audioGainPercent,
                    activeEngineBackend = sp.activeEngineBackend,
                    enginePreference = effectiveEnginePref,
                    decoderOverride = effectiveDecoder,
                    broadcastLoudnessMode = state.broadcastLoudnessMode,
                    passthroughActive = effectiveAudioMode == AudioOutputMode.HDMI_PASSTHROUGH,
                    isLive = sp.isLiveStream,
                    isPlexPlayback = sp.isPlexPlayback && !sp.isOfflinePlayback,
                    plexPlaybackMode = state.plex.preferredPlaybackMode,
                    pgsHdrBrightnessPercent = state.pgsHdrBrightnessPercent,
                    hasCatchupChannel = activeChannel?.hasCatchup == true && !replaysLocked,
                    hasChannelDiagnostics = activeChannel != null,
                    hasPreviousChannel = hasPreviousChannel,
                    playbackSpeed = sp.playbackSpeed,
                    captionStyle = state.captionStyle,
                    statsForNerdsEnabled = state.showStatsForNerds,
                    showFormatBadges = state.showFormatBadges,
                    subUseMargins = state.subUseMargins,
                    allowExternalPlayer = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && state.allowsHandoff(sp.activeSourceId),
                    aspectLabel = stringResource(sp.aspectMode.labelRes()),
                    pictureAdjustments = state.pictureAdjustments,
                    pictureCompareOriginal = state.pictureCompareOriginal,
                    onUpdatePictureAdjustments = viewModel::setPictureAdjustments,
                    onTogglePictureCompareOriginal = viewModel::setPictureCompareOriginal,
                    onResetPictureAdjustments = viewModel::resetPictureAdjustments,
                    onZapChannel = { delta ->
                        showTuningModal = false
                        viewModel.zapChannel(delta)
                    },
                    onOpenRecents = {
                        showTuningModal = false
                        showRecentStrip = true
                    },
                    onLastChannel = {
                        showTuningModal = false
                        viewModel.recallLastChannel()
                    },
                    onCycleAspect = viewModel::cycleAspectMode,
                    onSleep = {
                        showTuningModal = false
                        showSleepTimerModal = true
                    },
                    onToggleStats = viewModel::toggleStatsForNerds,
                    onRunChannelDiagnostics30s = if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                        {
                            showTuningModal = false
                            viewModel.runChannelDiagnostics30s(sp.activeChannelId)
                        }
                    } else {
                        null
                    },
                    onToggleFormatBadges = { viewModel.setShowFormatBadges(!state.showFormatBadges) },
                    onToggleSubUseMargins = { viewModel.setSubUseMargins(!state.subUseMargins) },
                    onOpenEdgeSyncBar = {
                        showTuningModal = false
                        showEdgeSubtitleSyncBar = true
                    },
                    onAdjustVodCaptionOffsetMs = viewModel::setVodCaptionOffsetMs,
                    onSelectSpeed = viewModel::setPlaybackSpeed,
                    onSelectAudioGainPercent = { pct -> viewModel.setAudioGainPercent(pct) },
                    onSelectEnginePreference = { pref ->
                        viewModel.setPlaybackEnginePreference(pref, activeChannel?.channelId)
                        viewModel.retryCurrentStream(forceSoftwareDecoder = false, resumePlayback = !sp.isPaused)
                    },
                    onSelectPlexPlaybackMode = { mode ->
                        applyPlexPlaybackModeInPlayer(viewModel, mode)
                    },
                    onSelectPgsHdrBrightnessPercent = viewModel::setPgsHdrBrightnessPercent,
                    onOpenGoBackTo = {
                        showTuningModal = false
                        showGoBackToModal = true
                    },
                    onRunCatchupDiagnostics = {
                        showTuningModal = false
                        activeChannel?.let { viewModel.runCatchupDiagnostics(it) }
                    },
                    onSelectLoudnessMode = viewModel::setBroadcastLoudnessMode,
                    onUpdateCaptionStyle = viewModel::setCaptionStyle,
                    onAdjustAudioSync = { nextOffset ->
                        applyAudioSyncAdjustment(
                            syncState = audioSyncState,
                            activeChannelId = sp.activeChannelId,
                            nextOffsetMs = nextOffset,
                            onSetChannelOffset = viewModel::setChannelAudioOffsetMs,
                            onSetGlobalOffset = viewModel::setAudioSyncOffsetMs,
                        )
                    },
                    onSwitchDecoder = { mode ->
                        viewModel.switchSinglePlayerDecoder(mode)
                        showTuningModal = false
                    },
                    onTryBackupFeed = {
                        showTuningModal = false
                        viewModel.tryNextBackupFeed()
                    },
                    onOpenExternal = {
                        showTuningModal = false
                        requestExternalPlayer()
                    },
                    onDismiss = { showTuningModal = false },
                )
            }

            if (showRecoveryOptions && effectiveRecoveryVisible) {
                PlayerRecoveryOptionsDialog(
                    viewModel = viewModel,
                    state = state,
                    sp = sp,
                    platformUi = platformUi,
                    onOpenPlaybackOptions = { showTuningModal = true },
                    onOpenFeedback = { feedbackOpen = true },
                    onRequestExternalPlayer = requestExternalPlayer,
                    onDismiss = { showRecoveryOptions = false },
                )
            }

            if (showGoBackToModal && activeChannel != null && canShowGoBack) {
                GoBackToCatchupDialog(
                    channelTitle = sp.title,
                    onSelectLookback = { startEpochSec, durationMinutes ->
                        showGoBackToModal = false
                        markSubtitleSeekDiscontinuity()
                        viewModel.playManualCatchup(activeChannel, startEpochSec, durationMinutes)
                    },
                    onDismiss = { showGoBackToModal = false },
                )
            }

            if (showEpisodeSwitcher && adjacentEpisodes.size > 1) {
                EpisodeSwitcherDialog(
                    episodes = adjacentEpisodes,
                    prevEpisode = prevAdjacentEpisode,
                    nextEpisode = nextAdjacentEpisode,
                    onSelectEpisode = { ep ->
                        showEpisodeSwitcher = false
                        viewModel.switchActiveSeriesEpisode(ep)
                    },
                    onDismiss = { showEpisodeSwitcher = false },
                )
            }

            if (showStreamVariants && canShowStreamVariants) {
                StreamVariantsDialog(
                    variants = sp.streamVariants,
                    activeVariantId = sp.activeStreamVariantId,
                    activeChannelId = sp.activeChannelId,
                    onSelectVariant = { variant ->
                        showStreamVariants = false
                        viewModel.switchActiveChannelStreamVariant(variant.variantId)
                    },
                    onDismiss = { showStreamVariants = false },
                )
            }

            if (showChaptersSheet && canShowChapters) {
                PlayerChaptersModal(
                    chapters = sp.jellyfinChapters,
                    progressState = progressState,
                    isRtl = isRtl,
                    onSelectChapter = { ch ->
                        showChaptersSheet = false
                        markSubtitleSeekDiscontinuity()
                        viewModel.seekToSinglePlayer(ch.startMs)
                        bumpOsdTimer()
                    },
                    onDismiss = { showChaptersSheet = false },
                )
            }

            if (showCatchupDiagnosticsModal) {
                val diagSourceOffset = state.sourceCatchupOffsets[activeChannel?.sourceId] ?: 0
                CatchupDiagnosticsDialog(
                    diagnostics = state.catchupDiagnostics,
                    activeTimeZoneId = activeTimeZone.id,
                    sourceOffsetMinutes = diagSourceOffset,
                    onDismiss = viewModel::dismissCatchupDiagnostics,
                )
            }

            if (showChannelDiag30sModal) {
                ChannelDiagnostics30sDialog(
                    diag = diag30s,
                    onCancel = viewModel::cancelChannelDiagnostics30s,
                    onDismiss = viewModel::dismissChannelDiagnostics30s,
                )
            }

            if (showExternalWarningDialog) {
                ExternalPlayerWarningDialog(
                    onCancel = { showExternalWarningDialog = false },
                    onContinue = {
                        showExternalWarningDialog = false
                        viewModel.acknowledgeExternalPlayerWarning()
                        platformUi.openCurrentStreamInExternalPlayer(viewModel)
                    },
                )
            }
        }
    }
}

@Composable
private fun PlayerProgressPollerLeaf(
    viewModel: DialbirdStore,
    sp: ActivePlaybackState,
    liveTimeshiftSec: Int,
    jellyfinSkipMode: JellyfinSkipSegmentMode,
    positiveSubtitleDelayActive: Boolean,
    showOsd: Boolean,
    isTabletopMode: Boolean,
    progressState: PlayerProgressState,
    onAutoSkipSegment: (MediaSegmentType) -> Unit,
    onSeekDiscontinuity: () -> Unit,
) {
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    val needsProgressPolling = (
        showOsd ||
            isTabletopMode ||
            shouldPollForSkipSegments(jellyfinSkipMode, sp.supportsSkipSegments, sp.activeMediaSegments.isNotEmpty()) ||
            positiveSubtitleDelayActive
        ) && (!sp.isLiveStream || liveTimeshiftSec > 0 || sp.isPaused)

    val pollKey = remember(
        playerPoolRevision,
        sp.activeChannelId,
        sp.activeEpisodeId,
        sp.isLiveStream,
        sp.isPaused,
        liveTimeshiftSec,
        jellyfinSkipMode,
        sp.supportsSkipSegments,
        needsProgressPolling,
    ) {
        listOf(
            playerPoolRevision,
            sp.activeChannelId,
            sp.activeEpisodeId,
            sp.isLiveStream,
            sp.isPaused,
            liveTimeshiftSec,
            jellyfinSkipMode,
            sp.supportsSkipSegments,
            needsProgressPolling,
        )
    }
    com.dialbird.app.ui.PlatformRepeatWhileStarted(key1 = pollKey) {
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
                    onSeekDiscontinuity()
                }
                lastPosMs = safePos
                lastWallMs = nowWallMs
                progressState.positionMs = safePos
                progressState.durationMs = viewModel.playerTitleDuration(slotHandle.durationMs()?.takeIf { it > 0L } ?: 0L)
                progressState.liveBehindMs = if (sp.isLiveStream && (liveTimeshiftSec > 0 || sp.isPaused)) {
                    viewModel.getLiveBehindOffsetMs()
                } else {
                    0L
                }
                if (sp.supportsSkipSegments &&
                    jellyfinSkipMode == JellyfinSkipSegmentMode.AUTO_SKIP &&
                    !sp.isLiveStream
                ) {
                    val skippedSeg = viewModel.evaluateJellyfinAutoSkipAtPosition(safePos)
                    if (skippedSeg != null) {
                        onSeekDiscontinuity()
                        onAutoSkipSegment(skippedSeg.type)
                    }
                }
            }
            delay(500L)
        }
    }
}

@Composable
private fun PlayerSlotBlackVeil(
    slotsFlow: StateFlow<Map<Int, PlayerSlotState>>,
    isCasting: Boolean,
    errorMessage: String?,
    activeChannelId: String,
    modifier: Modifier = Modifier,
) {
    // UI-PB-P1-1: Isolate slot-0 visual readiness so per-frame/buffer slot emissions never recompose PlayerScreen.
    val visualState by remember(slotsFlow) {
        slotsFlow
            .map { slots ->
                val s = slots[0]
                if (s == null) {
                    PlayerSlotVisualState()
                } else {
                    PlayerSlotVisualState(
                        channelId = s.channelId,
                        firstFrameRendered = s.firstFrameRendered,
                        displayAspectRatio = s.displayAspectRatio,
                        status = s.status,
                    )
                }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = PlayerSlotVisualState())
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
private suspend fun awaitPlayerChannelOrDelay(timeoutMs: Long, channel: Channel<Unit>): Unit? = coroutineScope {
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
