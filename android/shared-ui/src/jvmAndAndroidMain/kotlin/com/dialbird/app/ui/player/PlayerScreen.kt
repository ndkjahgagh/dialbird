package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.LocalCastUiSlot
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformSubtitleOverlay
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.configureSoftwareArgb8888
import com.dialbird.app.ui.dialbirdDigitCharOrNull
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
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberPlatformFoldingState
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.app.ui.settings.FeedbackDialog
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.BroadcastOledDarkPalette
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.ExternalPlayerWarningDialog
import com.dialbird.app.ui.theme.HybridTvOledPalette
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.formatEpochMsInZone
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

// UI-P2-03: Softened ITU-R BT.2408 HDR-safe graphics white (> 13:1 on dark scrims without HDR clipping).
internal val PlayerWhite = Color(0xFFE6E3DA)

private val PlayerInk = Color(0xFF101815)

internal val PlayerTextMuted = Color(0xFFE2E7DD)

internal val PlayerTextSubtle = Color(0xFFCED6C9)

internal val PlayerAccent = Color(0xFF8ADDFC)

private val PlayerFocusRing = Color(0xFFB1E9FC)

internal val PlayerLiveGreen = Color(0xFF91D7A1)

private val PlayerRose = Color(0xFFFF9D8D)

internal val PlayerBorderSubtle = Color(0x7790A18D)

private val PlayerHudBackdrop = Color(0xCC070C0A)
private val PlayerSheetBackdrop = Color(0xF20D1724)
private val PlayerOsdScrimBrush = Brush.verticalGradient(
    0f to Color(0xF0070B09),
    0.24f to Color(0xCE070B09),
    0.42f to Color.Transparent,
    0.62f to Color.Transparent,
    0.84f to Color(0xD4070B09),
    1f to Color(0xF5070B09),
)
private val PlayerOsdFadeLeft = Brush.horizontalGradient(listOf(Color(0xDE070B09), Color.Transparent))
private val PlayerOsdFadeRight = Brush.horizontalGradient(listOf(Color.Transparent, Color(0xDE070B09)))
internal val PlayerClockPillShape = RoundedCornerShape(8.dp)
private val PlayerHudCardShape = RoundedCornerShape(10.dp)
private val PlayerRecoveryCardShape = RoundedCornerShape(14.dp)
private val PlayerScrubBadgeShape = RoundedCornerShape(6.dp)
private val PlayerDrawerShape = RoundedCornerShape(16.dp)
private val PlayerCapsuleShape = RoundedCornerShape(HybridTvPlaybackCapsuleRadius)
private val PlayerRecentSheetShape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
private val PlayerDividerHairline = Color(0x3DA5B2AA)
private val PLAYER_SLEEP_MINUTES = listOf(15, 30, 45, 60, 90, 120)
private val PLAYER_SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
private val PLAYER_AUDIO_SYNC_OPTIONS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val PLAYER_AUDIO_INLINE_DELTAS = listOf(-100, -50, 0, 50, 100)
private val PLAYER_AUDIO_GAIN_OPTIONS = listOf(100, 120, 140, 160, 180, 200)
private val PLAYER_PGS_HDR_BRIGHTNESS_OPTIONS = listOf(30, 50, 70, 85, 100)
private val PLAYER_RESOLUTION_PILLS = setOf("8K", "4K", "1440p", "1080p", "720p")

@Stable
private class PlayerProgressState {
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var liveBehindMs by mutableLongStateOf(0L)
}

private enum class TrackPickerMode {
    AUDIO,
    CAPTIONS,
}

private class PlayerInteractionFlags {
    var brightnessAdjustedByGesture: Boolean = false
    var consumeNextConfirmUp: Boolean = false
    var touchUnlockArmed: Boolean = false
    var okLongPressJob: Job? = null
    var okPressArmed: Boolean = false
    var okLongPressFired: Boolean = false
    var lastOsdFocusTarget: FocusRequester? = null
    var wasModalOpen: Boolean = false
}

@androidx.compose.runtime.Stable
private class PlayerGestureHudState {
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun PlayerScreen(
    viewModel: DialbirdStore,
    state: MainUiState,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit = {},
) {
    val playbackPalette = if (state.isTvDevice) HybridTvOledPalette else BroadcastOledDarkPalette
    CompositionLocalProvider(
        LocalDialbirdColors provides playbackPalette,
        LocalVideoOverlaySurface provides true,
    ) {
    val sp = state.singlePlayer
    val platformUi = LocalDialbirdPlatformUi.current
    val castUi = LocalCastUiSlot.current
    val flags = remember { PlayerInteractionFlags() }
    val gestureHud = remember { PlayerGestureHudState() }
    var isTabletopMode by remember { mutableStateOf(false) }
    val recentFirstFocus = remember { FocusRequester() }
    val recentCloseFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val multiviewUnavailableToast = stringResource(Res.string.err_multiview_unavailable)
    val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
    val seekMinus15Label = stringResource(Res.string.player_seek_minus_15s)
    val seekPlus15Label = stringResource(Res.string.player_seek_plus_15s)
    val scope = rememberCoroutineScope()
    val showCastPicker = LocalShowCastPicker.current
    val canForceOrientation = LocalCanForceOrientation.current
    val haptics = LocalHapticFeedback.current
    val isCasting = !state.isTvDevice && state.cast.isConnected

    val playbackSlots by viewModel.playbackEngine.slots.collectAsStateMultiplatform()
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    val slotState = playbackSlots[0]

    var showOsd by remember { mutableStateOf(true) }
    var osdOpenedByZap by remember { mutableStateOf(false) }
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
            val signal = withTimeoutOrNull(2_500L) { touchLockKeepAlive.receive() }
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
    var trackPickerMode by remember { mutableStateOf<TrackPickerMode?>(null) }
    val osdKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpOsdTimer() { osdKeepAlive.trySend(Unit) }
    var lastTapSeekLabel by remember { mutableStateOf<String?>(null) }
    val progressState = remember(playbackSessionKey) { PlayerProgressState() }
    val gestureHudRequests = remember { Channel<Triple<Boolean, Int, Float>>(Channel.CONFLATED) }
    val isMobileTouch = !state.isTvDevice && PlatformSystemInfo.sdkInt > 0
    val artworkHost = rememberPlatformArtworkHost()
    val trickplayImageLoader = remember(
        artworkHost, state.jellyfin.serverUrl, state.jellyfin.sessionRevision, sp.isJellyfinPlayback,
        state.plex.sessionRevision, sp.isPlexPlayback,
    ) {
        if (sp.isPlexPlayback) {
            artworkHost.defaultImageLoader()
        } else if (sp.isJellyfinPlayback) {
            artworkHost.getOrCreateJellyfinImageLoader(viewModel.jellyfinServerHttpOrigin()) ?: artworkHost.defaultImageLoader()
        } else {
            null
        }
    }

    val surfaceFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val retryFocusRequester = remember { FocusRequester() }
    val unlockFocusRequester = remember { FocusRequester() }
    var feedbackOpen by remember { mutableStateOf(false) }
    val toggleFullscreen = LocalToggleFullscreen.current
    val desktopMuteToggle = LocalDesktopMuteToggle.current
    if (feedbackOpen) FeedbackDialog { feedbackOpen = false }
    val recoveryVisible = sp.errorMessage != null || sp.stallDetected
    val effectiveRecoveryVisible = recoveryVisible && !touchLocked
    var showRecord by remember(playbackSessionKey) { mutableStateOf(false) }
    val activeChannel = remember(state.allEnabledChannels, sp.activeChannelId) {
        state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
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
    LaunchedEffect(activeChannel, state.enabledModules.effectiveDvr) {
        if ((activeChannel == null || !state.enabledModules.effectiveDvr) && showRecord) showRecord = false
    }
    LaunchedEffect(sp.feedOptions.size) {
        if (sp.feedOptions.size <= 1 && showBroadcastPicker) showBroadcastPicker = false
    }
    LaunchedEffect(adjacentEpisodes.size) {
        if (adjacentEpisodes.size <= 1 && showEpisodeSwitcher) showEpisodeSwitcher = false
    }
    if (showRecord && activeChannel != null && state.enabledModules.effectiveDvr) {
        val recordNowSec = remember(activeChannel.channelId) { System.currentTimeMillis() / 1000L }
        val program = EpgSelectionPolicy.selectCurrentAndNext(
            state.epgByChannelId[activeChannel.channelId].orEmpty(),
            recordNowSec,
        ).first
        com.dialbird.app.ui.recording.RecordDialog(activeChannel, program?.title ?: activeChannel.title, program?.startEpochSec,
            program?.endEpochSec, activeTimeZone, viewModel) { showRecord = false }
    }
    val diag30s by viewModel.channelDiagnostics30sFlow.collectAsStateMultiplatform()
    val showChannelDiag30sModal = diag30s.isRunning || diag30s.report != null || diag30s.error != null
    val showCatchupDiagnosticsModal = state.catchupDiagnostics.isLoading ||
        state.catchupDiagnostics.report != null ||
        state.catchupDiagnostics.error != null ||
        state.catchupDiagnostics.channelId.isNotBlank()
    val hasDialogModalOpen = feedbackOpen || (showRecord && activeChannel != null && state.enabledModules.effectiveDvr) ||
        (showBroadcastPicker && sp.feedOptions.size > 1) || trackPickerMode != null ||
        showSleepTimerModal || showTuningModal || showGoBackToModal || showCatchupDiagnosticsModal ||
        showChannelDiag30sModal || showExternalWarningDialog || showEpisodeSwitcher || showStreamVariants || showChaptersSheet
    val hasModalOpen = hasDialogModalOpen || showMiniGuide || showRecentStrip
    val tvTimelineFocusRequester = remember { FocusRequester() }
    val osdMiniGuideFocus = remember { FocusRequester() }
    val osdRecordFocus = remember { FocusRequester() }
    val osdBroadcastsFocus = remember { FocusRequester() }
    val osdAudioFocus = remember { FocusRequester() }
    val osdCaptionsFocus = remember { FocusRequester() }
    val osdOptionsFocus = remember { FocusRequester() }
    val upNextPlayFocus = remember { FocusRequester() }
    val showUpNextCard = sp.upNextCountdownSec > 0 && !sp.isPaused &&
        !state.isInPictureInPictureMode && !touchLocked && !hasModalOpen && !effectiveRecoveryVisible
    val localOsdInteractive = !isCasting && showOsd && !osdOpenedByZap
    val requestExternalPlayer = {
        if (viewModel.hasAcknowledgedExternalPlayerWarning()) {
            platformUi.openCurrentStreamInExternalPlayer(viewModel)
        } else {
            showExternalWarningDialog = true
        }
    }
    val hasPreviousChannel = remember(state.recentChannelIds, sp.activeChannelId) {
        state.recentChannelIds.any { it != sp.activeChannelId }
    }

    LaunchedEffect(hasModalOpen, hasDialogModalOpen, recoveryVisible, touchLocked, state.isInPictureInPictureMode, isCasting) {
        if (hasModalOpen || recoveryVisible || touchLocked || state.isInPictureInPictureMode || isCasting) {
            flags.okLongPressJob?.cancel()
            flags.okLongPressJob = null
            flags.okPressArmed = false
            flags.okLongPressFired = false
        }
        if (hasDialogModalOpen || (flags.wasModalOpen && !hasModalOpen)) {
            flags.consumeNextConfirmUp = false
        }
        flags.wasModalOpen = hasModalOpen
    }

    LaunchedEffect(touchLocked) {
        if (touchLocked) {
            showOsd = false
            showMiniGuide = false
            showRecentStrip = false
            showBroadcastPicker = false
            showSleepTimerModal = false
            showTuningModal = false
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

    val needsProgressPolling = (showOsd || isTabletopMode || (sp.supportsSkipSegments && sp.activeMediaSegments.isNotEmpty())) &&
        (!sp.isLiveStream || state.liveTimeshiftSec > 0 || sp.isPaused)
    LaunchedEffect(playerPoolRevision, sp.activeChannelId, sp.isLiveStream, sp.isPaused, state.liveTimeshiftSec, state.jellyfinSkipMode, sp.supportsSkipSegments, needsProgressPolling) {
        if (!needsProgressPolling) {
            if (sp.isLiveStream && state.liveTimeshiftSec == 0 && !sp.isPaused) {
                progressState.liveBehindMs = 0L
            }
            return@LaunchedEffect
        }
        while (true) {
            val slotHandle = if (viewModel.playbackEngine.hasSlot(0)) viewModel.playbackEngine.acquireSlot(0) else null
            val currentPos = slotHandle?.currentPositionMs()
            if (currentPos != null) {
                val safePos = viewModel.playerTitlePosition(currentPos.coerceAtLeast(0L))
                progressState.positionMs = safePos
                progressState.durationMs = viewModel.playerTitleDuration(slotHandle.durationMs()?.takeIf { it > 0L } ?: 0L)
                progressState.liveBehindMs = if (sp.isLiveStream && (state.liveTimeshiftSec > 0 || sp.isPaused)) {
                    viewModel.getLiveBehindOffsetMs()
                } else {
                    0L
                }
                if (sp.supportsSkipSegments &&
                    state.jellyfinSkipMode == JellyfinSkipSegmentMode.AUTO_SKIP &&
                    !sp.isLiveStream
                ) {
                    val skippedSeg = viewModel.evaluateJellyfinAutoSkipAtPosition(safePos)
                    if (skippedSeg != null) {
                        autoSkipBannerSegmentType = skippedSeg.type
                    }
                }
            }
            delay(500L)
        }
    }

    LaunchedEffect(showOsd) {
        if (!showOsd) {
            osdOpenedByZap = false
            flags.lastOsdFocusTarget = null
        }
    }

    val osdTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(5_500)
    LaunchedEffect(showOsd, hasModalOpen, showEdgeSubtitleSyncBar, isTabletopMode, osdTimeoutMs) {
        if (showOsd && !hasModalOpen && !showEdgeSubtitleSyncBar && !isTabletopMode) {
            while (true) {
                val signal = withTimeoutOrNull(osdTimeoutMs) { osdKeepAlive.receive() }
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
                val target = flags.lastOsdFocusTarget
                val restored = target != null && runCatching { target.requestFocus() }.getOrDefault(false)
                if (!restored) {
                    runCatching { playPauseFocusRequester.requestFocus() }
                }
                flags.lastOsdFocusTarget = null
            } else {
                runCatching { surfaceFocusRequester.requestFocus() }
            }
        }
    }

    val keypad = com.dialbird.app.ui.rememberChannelNumberInput(
        viewModel, state.activeProfile.id, !hasModalOpen && !touchLocked && sp.isLiveStream, sp.activeChannelId,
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
            while (withTimeoutOrNull(1_200L) { gestureHud.keepAlive.receive() } != null) {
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
                    viewModel.startOverCurrentProgram()
                }
            }
            RemoteKeyAction.RECORD -> {
                if (state.enabledModules.effectiveDvr && sp.isLiveStream && activeChannel != null) {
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
            touchLocked -> { touchLocked = false; showOsd = true }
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
            showSleepTimerModal -> showSleepTimerModal = false
            showBroadcastPicker -> showBroadcastPicker = false
            showRecentStrip -> showRecentStrip = false
            showMiniGuide -> showMiniGuide = false
            sp.upNextCountdownSec > 0 -> viewModel.cancelUpNextCountdown()
            !isCasting && showOsd -> showOsd = false
            state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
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

    val hdrLabel = slotState?.hdrFormat?.ifBlank { "SDR" } ?: "SDR"
    val playerFormatIsHdr = !hdrLabel.equals("SDR", ignoreCase = true)

    val station = activeChannel?.takeIf {
        !isCasting && sp.isLiveStream && sp.errorMessage == null && slotState?.isRadio == true &&
            slotState.channelId == it.channelId && !slotState.firstFrameRendered
    }
    val streamLockKey = "$playbackSessionKey|${slotState?.prepGen}|${slotState?.activeEngineBackend}"
    var lockDiag by remember(streamLockKey) { mutableStateOf<StreamDiagnosticsSnapshot?>(null) }
    var showStreamLockPopup by remember(streamLockKey) { mutableStateOf(false) }
    var streamLockPopupShown by remember(streamLockKey) { mutableStateOf(false) }
    val selectedAudioTrack = slotState?.audioTracks?.firstOrNull { it.isSelected }
    val needSnapshot = !isCasting && (state.showStatsForNerds ||
        state.showFormatBadges && (showOsd || showStreamLockPopup || !streamLockPopupShown))
    val outputReady = slotState?.firstFrameRendered == true || station != null
    LaunchedEffect(
        streamLockKey, selectedAudioTrack, outputReady, playerPoolRevision,
        needSnapshot, state.showStatsForNerds, slotState?.status, slotState?.isPlaying,
    ) {
        lockDiag = null
        if (!needSnapshot || (!outputReady && !state.showStatsForNerds)) return@LaunchedEffect
        while (true) {
            lockDiag = viewModel.captureCurrentDiagnostics(0)
            delay(1_000L)
        }
    }
    val popupPills = remember(lockDiag, selectedAudioTrack) {
        val snap = lockDiag ?: return@remember emptyList<String>()
        PremiumFormatFormatter.buildPopupBadgePills(
            hdrFormat = snap.hdrFormat,
            dolbyVisionProfile = snap.dolbyVisionProfile,
            audioMime = snap.audioMime,
            audioCodec = snap.audioMime.substringAfter('/'),
            audioObjectFormat = snap.audioObjectFormat,
            isImaxEnhanced = snap.isImaxEnhanced,
            width = snap.videoWidth,
            height = snap.videoHeight,
            audioOutput = snap.audioOutput,
        )
    }
    LaunchedEffect(
        streamLockKey,
        state.showFormatBadges,
        state.showStatsForNerds,
        slotState?.firstFrameRendered,
        sp.decodedWidth,
        popupPills,
    ) {
        if (state.showFormatBadges && !state.showStatsForNerds && !streamLockPopupShown &&
            outputReady && popupPills.isNotEmpty()
        ) {
            streamLockPopupShown = true
            showStreamLockPopup = true
        }
    }
    LaunchedEffect(showStreamLockPopup, streamLockKey) {
        if (showStreamLockPopup) {
            delay(3_500L)
            showStreamLockPopup = false
        }
    }

    PlaybackFrame(
        state = state,
        isCasting = isCasting,
        onVideoBoundsChange = onVideoBoundsChange,
        onTabletopChanged = { tabletop ->
            isTabletopMode = tabletop
            if (tabletop) showOsd = true
        },
        showPicture = !isCasting && sp.errorMessage == null && slotState != null && slotState.firstFrameRendered &&
            slotState.status != SlotPlaybackStatus.ERROR && slotState.channelId == sp.activeChannelId,
        showScrims = !isCasting && showOsd && !touchLocked && !hasModalOpen && !state.isInPictureInPictureMode,
        modifier = Modifier
            .fillMaxSize()
            .then(touchLockSemantics)
            .focusRequester(surfaceFocusRequester)
            .focusable((touchLocked && !unlockButtonVisible) || (!touchLocked && !localOsdInteractive && !hasModalOpen && !effectiveRecoveryVisible))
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

                if (isDown) {
                    bumpOsdTimer()

                    if (!state.isTvDevice && sp.isLiveStream && ev.key == androidx.compose.ui.input.key.Key.F) {
                        if (repeatCount == 0) executeRemoteAction(RemoteKeyAction.ALTERNATE_FEEDS, RemoteKeyAction.NONE)
                        return@onPreviewKeyEvent true
                    }

                    when {
                        ev.isMediaPlayPauseKey() -> {
                            viewModel.togglePauseSinglePlayer()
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
                                viewModel.seekRelativeSinglePlayer(15_000L)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        ev.isMediaRewindKey() -> {
                            if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                                viewModel.seekRelativeSinglePlayer(-15_000L)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        ev.isChannelUpKey() -> {
                            viewModel.zapChannel(1)
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        ev.isChannelDownKey() -> {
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
                    }

                    if (!hasModalOpen && !recoveryVisible && !showUpNextCard && (!showOsd || osdOpenedByZap)) {
                        when {
                            ev.isDpadUpKey() -> {
                                osdOpenedByZap = true
                                showOsd = true
                                viewModel.zapChannel(1)
                                return@onPreviewKeyEvent true
                            }
                            ev.isDpadDownKey() -> {
                                osdOpenedByZap = true
                                showOsd = true
                                viewModel.zapChannel(-1)
                                return@onPreviewKeyEvent true
                            }
                            ev.isDpadLeftKey() -> {
                                if (osdOpenedByZap) {
                                    osdOpenedByZap = false
                                    return@onPreviewKeyEvent true
                                }
                                if (!sp.isLiveStream) {
                                    viewModel.seekRelativeSinglePlayer(-15_000L)
                                    lastTapSeekLabel = seekMinus15Label
                                    showOsd = true
                                } else if (isRtl == state.isTvDevice) {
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
                                    viewModel.seekRelativeSinglePlayer(15_000L)
                                    lastTapSeekLabel = seekPlus15Label
                                    showOsd = true
                                } else if (isRtl != state.isTvDevice) {
                                    showMiniGuide = true
                                } else {
                                    showRecentStrip = true
                                }
                                return@onPreviewKeyEvent true
                            }
                            confirmKey -> {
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
                                        if (flags.okPressArmed && !flags.okLongPressFired && !isCasting && !hasModalOpen &&
                                            !recoveryVisible && !touchLocked && !state.isInPictureInPictureMode &&
                                            (!showOsd || osdOpenedByZap)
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
                        ev.isInfoKey() || ev.isMenuKey() -> {
                            showOsd = true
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
                        !state.isTvDevice && (ev.isPageUpKey() || ev.isPlusKey()) -> {
                            viewModel.zapChannel(1)
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        !state.isTvDevice && (ev.isPageDownKey() || ev.isMinusKey()) -> {
                            viewModel.zapChannel(-1)
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                    }
                    }
                } else if (isUp && confirmKey) {
                    flags.okLongPressJob?.cancel()
                    flags.okLongPressJob = null
                    if (!hasModalOpen && !showOsd && !recoveryVisible && !showUpNextCard) {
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
            .pointerInput(state.isInPictureInPictureMode, isCasting, sp.isLiveStream, sp.isSeekable, state.liveTimeshiftSec, hasModalOpen, touchLocked) {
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
                                    viewModel.seekRelativeSinglePlayer(-15_000L)
                                    lastTapSeekLabel = seekMinus15Label
                                    showOsd = true
                                    bumpOsdTimer()
                                } else if (offset.x > size.width * 0.6f) {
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
            .pointerInput(isMobileTouch, state.isInPictureInPictureMode, isCasting, hasModalOpen, touchLocked, sp.isLiveStream, sp.isSeekable, sp.activeChannelId) {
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
            if (station != null) {
                Box(Modifier.fillMaxSize().background(Color(0xFF071511)), contentAlignment = Alignment.Center) {
                    Row(
                        Modifier.widthIn(max = 480.dp).padding(24.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChannelBadgeOrLogo(station, size = if (state.isTvDevice) 96.dp else 64.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdMetadataTag(stringResource(Res.string.player_radio_station_badge), PlayerAccent)
                            Text(station.title, color = PlayerWhite, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val title = sp.currentProgramTitle.ifBlank { sp.subtitle }
                            if (title.isNotBlank() && title != station.title) {
                                Text(title, color = PlayerTextMuted, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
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
                isHdr = playerFormatIsHdr,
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

                // Plex-style 3.5s auto-fading Stream-Lock Format Badge Pop-up
                AnimatedVisibility(
                    visible = showStreamLockPopup && state.showFormatBadges && !state.showStatsForNerds &&
                        !touchLocked && !hasModalOpen && popupPills.isNotEmpty(),
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(
                            top = when {
                                showOsd && !isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
                                !touchLocked && !showOsd && !hasModalOpen && state.showCornerClock -> 58.dp
                                else -> 18.dp
                            },
                            end = 18.dp,
                        )
                        .focusProperties { canFocus = false },
                ) {
                    FlowRow(
                        modifier = Modifier
                            .clip(PlayerHudCardShape)
                            .background(Color(0xE0070C0A))
                            .border(1.dp, PlayerBorderSubtle, PlayerHudCardShape)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        popupPills.forEach { pill ->
                            DialbirdMetadataTag(
                                text = pill,
                                tint = PlayerAccent,
                            )
                        }
                    }
                }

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
                            .background(Color(0xE6070C0A))
                            .border(1.dp, PlayerAccent, PlayerHudCardShape)
                            .padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (trickSpec != null && trickplayImageLoader != null) {
                            JellyfinTrickplayTilePreview(
                                tileSpec = trickSpec,
                                imageLoader = trickplayImageLoader,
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
                AnimatedVisibility(
                    visible = autoSkipBannerSegmentType != null && !touchLocked && !hasModalOpen,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 24.dp, bottom = if (showOsd) 128.dp else 28.dp)
                        .focusProperties { canFocus = false },
                ) {
                    autoSkipBannerSegmentType?.let { segType ->
                        val segLabel = stringResource(
                            when (segType) {
                                MediaSegmentType.OUTRO -> Res.string.player_segment_credits
                                MediaSegmentType.RECAP -> Res.string.player_segment_recap
                                MediaSegmentType.PREVIEW -> Res.string.player_segment_preview
                                MediaSegmentType.COMMERCIAL -> Res.string.player_segment_commercial
                                else -> Res.string.player_segment_intro
                            },
                        )
                        DialbirdMetadataTag(
                            text = stringResource(Res.string.player_auto_skip_label, segLabel),
                            tint = PlayerAccent,
                        )
                    }
                }

                // Stats for Nerds translucent HUD (isolated leaf so 1s polling never recomposes PlayerScreen)
                if (!touchLocked && state.showStatsForNerds && !hasModalOpen) {
                    val statsAlignment = if (!isTabletopMode && showOsd) Alignment.CenterStart else Alignment.TopStart
                    StatsForNerdsOverlay(
                        diag = lockDiag,
                        sp = sp,
                        pgsHdrBrightnessPercent = state.pgsHdrBrightnessPercent,
                        useLibassForAss = state.useLibassForAss,
                        playerPoolRevision = playerPoolRevision,
                        modifier = Modifier
                            .align(statsAlignment)
                            .padding(
                                start = if (state.isTvDevice) 14.dp else 12.dp,
                                top = if (statsAlignment == Alignment.TopStart) 16.dp else 0.dp,
                            ),
                    )
                }

                // Opt-in Play-Safe Live Score Alert Pill (never steals D-pad focus)
                val cornerClockShown = !touchLocked && !showOsd && !hasModalOpen && state.showCornerClock
                val scoreAlertTopPad = when {
                    showOsd && !isTabletopMode -> maxOf(74.dp, measuredTopOsdDp)
                    cornerClockShown -> 58.dp
                    else -> 18.dp
                }
                val minScoreAlertClearanceDp = (68f * overlayDensity.fontScale.coerceAtLeast(1f) + 12f).dp
                val scoreAlertFitsBetweenOsd = if (showOsd && !isTabletopMode && controlsHeightPx > 0 && bottomOsdHeightPx > 0) {
                    val controlsDp = with(overlayDensity) { controlsHeightPx.toDp() }
                    (controlsDp - measuredBottomOsdDp - scoreAlertTopPad) >= minScoreAlertClearanceDp
                } else {
                    true
                }
                AnimatedVisibility(
                    visible = state.activeScoreAlert != null && !state.isInPictureInPictureMode &&
                        !touchLocked && !hasModalOpen && channelNumberBuffer.isEmpty() && scoreAlertFitsBetweenOsd,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = scoreAlertTopPad, end = 18.dp)
                        .focusProperties { canFocus = false },
                ) {
                    state.activeScoreAlert?.let { alert ->
                        Column(
                            modifier = Modifier
                                .focusProperties { canFocus = false }
                                .widthIn(min = 170.dp, max = 280.dp)
                                .clip(PlayerHudCardShape)
                                .background(Color(0xE6080D0B))
                                .border(1.dp, PlayerLiveGreen, PlayerHudCardShape)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (alert.leagueLabel.isNotBlank()) {
                                Text(
                                    text = alert.leagueLabel,
                                    color = PlayerLiveGreen,
                                    style = TabularTextStyle,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = alert.headline,
                                color = PlayerWhite,
                                style = TabularTextStyle,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (alert.detail.isNotBlank()) {
                                Text(
                                    text = alert.detail,
                                    color = PlayerTextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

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
                    val isRecordingHandoff = sp.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
                    val allowExternal = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && !state.effectiveParentRules.restricted && !state.isMutationRestricted
                    val failureCategory = remember(sp.errorCode, sp.lastFailureHttpCode, sp.isDecoderFailure) {
                        com.dialbird.app.player.PlaybackRecoveryPolicy.classifyFailure(
                            errorCode = sp.errorCode,
                            httpStatusCode = sp.lastFailureHttpCode,
                            isDecoderFailure = sp.isDecoderFailure,
                        )
                    }
                    val offerSwDecode = remember(
                        sp.errorCode,
                        sp.lastFailureHttpCode,
                        sp.isDecoderFailure,
                        sp.videoDecoderOverride,
                        state.videoDecoderMode,
                    ) {
                        viewModel.canOfferSoftwareDecodingForCurrentError()
                    }
                    val recoveryHint = remember(failureCategory, sp.lastFailureHttpCode) {
                        com.dialbird.app.player.PlaybackRecoveryPolicy.resolveRecoveryHint(
                            category = failureCategory,
                            httpStatusCode = sp.lastFailureHttpCode,
                        )
                    }
                    val reasonRes = remember(recoveryHint) { resolveRecoveryReasonRes(recoveryHint) }
                    val reasonText = reasonRes?.let { stringResource(it) }
                    LaunchedEffect(sp.errorMessage, sp.stallDetected) { FeedbackEvents.record(FeedbackEvents.Event.PLAYER_RECOVERY) }
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = 520.dp)
                            .clip(PlayerRecoveryCardShape)
                            .background(Color(0xF00B100E))
                            .border(1.5.dp, if (sp.errorMessage != null) PlayerRose else PlayerAccent, PlayerRecoveryCardShape)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = sp.errorMessage ?: stringResource(Res.string.player_stall_prompt),
                            color = PlayerWhite,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        if (reasonText != null && sp.errorMessage != null) {
                            Text(
                                text = reasonText,
                                color = PlayerTextMuted,
                                fontSize = 12.sp,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isRecordingHandoff) {
                                DialbirdActionPill(stringResource(Res.string.player_view_recordings), selected = true, accentTint = PlayerAccent, focusRequester = retryFocusRequester) {
                                    viewModel.closeSinglePlayer()
                                    viewModel.selectSection(NavSection.RECORDINGS)
                                }
                            }
                            DialbirdActionPill(stringResource(Res.string.player_retry_now), selected = true, accentTint = PlayerAccent,
                                focusRequester = retryFocusRequester.takeUnless { isRecordingHandoff }) {
                                viewModel.retryCurrentStream(forceSoftwareDecoder = false)
                            }
                            if (offerSwDecode) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.player_try_software_decoding),
                                    selected = true,
                                    accentTint = PlayerLiveGreen,
                                ) {
                                    viewModel.retryCurrentStream(forceSoftwareDecoder = true)
                                }
                            }
                            if (sp.isLiveStream && sp.feedOptions.size > 1) {
                                DialbirdActionPill(stringResource(Res.string.player_next_backup_feed), selected = true, accentTint = PlayerLiveGreen) {
                                    viewModel.tryNextBackupFeed()
                                }
                            }
                            DialbirdActionPill(stringResource(Res.string.common_options)) { showTuningModal = true }
                            DialbirdActionPill(stringResource(Res.string.player_copy_playback_details)) {
                                platformUi.copyPlaybackDetails(viewModel)
                            }
                            DialbirdActionPill(stringResource(Res.string.common_send_feedback)) { feedbackOpen = true }
                            if (allowExternal) {
                                DialbirdActionPill(stringResource(Res.string.player_external_player)) {
                                    requestExternalPlayer()
                                }
                            }
                        }
                    }
                } else if (showBufferingPill && sp.isBuffering && !sp.isPaused) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(PlayerHudCardShape)
                            .background(Color(0xD9070C0A))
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
                            .background(Color(0xE0070C0A))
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
                            .background(Color(0xEB070C0A))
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
            val navChannels = remember(state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds, sp.activeChannelId) {
                if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
                else state.visibleChannels.filterNot { it.channelId != sp.activeChannelId && it.channelId in state.unhealthyChannelIds }
            }
            PlayerMiniGuide(
                viewModel = viewModel,
                previewOwner = state.activeProfile.id to state.effectiveParentRules,
                allChannels = navChannels,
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

        // Recent History Quick Strip (U-H2: explicit focus request, focusGroup, focusRestorer)
        if (showRecentStrip) {
            val recChannels = remember(state.recentChannelIds, state.visibleChannels) {
                val wantedIds = state.recentChannelIds.take(12)
                if (wantedIds.isEmpty()) {
                    emptyList()
                } else {
                    val wantedSet = wantedIds.toHashSet()
                    val found = HashMap<String, ChannelEntity>(wantedSet.size * 2)
                    for (ch in state.visibleChannels) {
                        if (ch.channelId in wantedSet) {
                            found[ch.channelId] = ch
                            if (found.size == wantedSet.size) break
                        }
                    }
                    wantedIds.mapNotNull { found[it] }
                }
            }
            val recNowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
            LaunchedEffect(showRecentStrip, recChannels.size) {
                delay(35L)
                if (recChannels.isNotEmpty()) {
                    runCatching { recentFirstFocus.requestFocus() }
                } else {
                    runCatching { recentCloseFocus.requestFocus() }
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .clip(PlayerRecentSheetShape)
                    .background(PlayerSheetBackdrop)
                    .border(1.dp, PlayerBorderSubtle, PlayerRecentSheetShape)
                    .onPreviewKeyEvent { ev ->
                        if (ev.isEscapeKey()) {
                            if (ev.type == KeyEventType.KeyUp && !ev.dialbirdIsCanceled) {
                                showRecentStrip = false
                            }
                            true
                        } else {
                            false
                        }
                    }
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(Res.string.player_recent_channels), color = PlayerAccent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    DialbirdActionPill(stringResource(Res.string.common_close), focusRequester = recentCloseFocus) { showRecentStrip = false }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
                if (recChannels.isEmpty()) {
                    Text(stringResource(Res.string.player_recent_empty), color = PlayerTextMuted, fontSize = 13.sp)
                } else {
                    LazyRow(
                        modifier = Modifier.focusGroup().focusRestorer(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(recChannels, key = { _, ch -> "recp_${ch.channelId}" }, contentType = { _, _ -> "recent_ch" }) { idx, ch ->
                            val isActiveRec = ch.channelId == sp.activeChannelId
                            val recProgs = state.epgByChannelId[ch.channelId].orEmpty()
                            val currentRecProg by remember(recProgs, recNowSecState) {
                                derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(recProgs, recNowSecState.value).first }
                            }
                            DialbirdDoubleRingCard(
                                modifier = if (idx == 0) Modifier.focusRequester(recentFirstFocus) else Modifier,
                                onClick = {
                                    showRecentStrip = false
                                    viewModel.openChannelInSinglePlayer(ch)
                                }
                            ) {
                                Column(
                                    modifier = Modifier.widthIn(min = 180.dp, max = 240.dp).padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ChannelBadgeOrLogo(ch, size = 32.dp)
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                if (isActiveRec) {
                                                    DialbirdPlayGlyph(tint = PlayerLiveGreen, size = 10.dp)
                                                }
                                                Text(
                                                    text = ch.title,
                                                    color = if (isActiveRec) PlayerLiveGreen else PlayerWhite,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Text(
                                                text = currentRecProg?.title?.ifBlank { null }
                                                    ?: DialbirdStringMappers.localizedBucketLabel(ch.bucket),
                                                color = PlayerTextSubtle,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    currentRecProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                        val barFill = PlayerAccent
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(2.5.dp)
                                                    .drawBehind {
                                                        val frac = ((recNowSecState.value - prog.startEpochSec).toFloat() /
                                                            (prog.endEpochSec - prog.startEpochSec).toFloat()).coerceIn(0f, 1f)
                                                        val r = size.height / 2f
                                                        drawRoundRect(Color(0x33FFFFFF), cornerRadius = CornerRadius(r, r))
                                                        val w = (size.width * frac).coerceAtLeast(0f)
                                                        if (w > 0f) {
                                                            drawRoundRect(barFill, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                                                        }
                                                    },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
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

            // Top gradient header
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .onGloballyPositioned { coords ->
                        topOsdHeightPx = coords.size.height
                    }
                    .fillMaxWidth()
                    .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Row(
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        if (activeChannel != null) {
                            Box(modifier = Modifier.padding(top = 2.dp)) {
                                ChannelBadgeOrLogo(
                                    channel = activeChannel,
                                    size = if (state.isTvDevice) 48.dp else 40.dp,
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                PlayerLiveStatusTag(
                                    sp = sp,
                                    progressState = progressState,
                                    isRtl = isRtl,
                                )
                                if (sp.isLiveStream && state.liveTimeshiftSec > 0 && sp.isSeekable) {
                                    val bufLabel = if (state.liveTimeshiftSec < 60) {
                                        stringResource(Res.string.common_seconds_short, state.liveTimeshiftSec)
                                    } else {
                                        stringResource(Res.string.common_minutes_short, state.liveTimeshiftSec / 60)
                                    }
                                    DialbirdMetadataTag(stringResource(Res.string.player_buffer_badge, bufLabel), PlayerAccent)
                                }
                                val liveVerifiedBadge = lockDiag?.takeIf { it.videoWidth > 0 && it.videoHeight > 0 }?.let { snap ->
                                    VerifiedStreamStatsFormatter.formatBadge(
                                        VerifiedStreamStats(
                                            width = snap.videoWidth,
                                            height = snap.videoHeight,
                                            fps = snap.frameRate.toInt(),
                                            // The shared HDR pill below carries the current detected format.
                                            hdrFormat = "SDR",
                                            titleHash = 0,
                                            observedAtMs = 0L,
                                        ),
                                    )
                                }
                                if (state.showFormatBadges && station == null && outputReady && !liveVerifiedBadge.isNullOrBlank()) {
                                    DialbirdMetadataTag(liveVerifiedBadge, PlayerLiveGreen)
                                }
                                if (state.showFormatBadges && popupPills.isNotEmpty()) {
                                    val hudPills = if (!liveVerifiedBadge.isNullOrBlank()) {
                                        popupPills.dropWhile { it in PLAYER_RESOLUTION_PILLS || it.endsWith("p") }
                                    } else {
                                        popupPills
                                    }
                                    hudPills.forEach { pill ->
                                        DialbirdMetadataTag(
                                            text = pill,
                                            tint = PlayerAccent,
                                        )
                                    }
                                }
                                if (state.showFormatBadges && sp.activeEngineBackend.isNotBlank()) {
                                    DialbirdMetadataTag(
                                        stringResource(Res.string.player_engine_active_badge, sp.activeEngineBackend),
                                        PlayerAccent,
                                    )
                                }
                                if (sp.audioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) {
                                    DialbirdMetadataTag(
                                        stringResource(Res.string.player_volume_boost_badge, sp.audioGainPercent),
                                        PlayerAccent,
                                    )
                                }
                                if (!sp.isLiveStream && abs(sp.playbackSpeed - 1.0f) >= 0.02f) {
                                    DialbirdMetadataTag(formatPlaybackSpeed(sp.playbackSpeed), PlayerAccent)
                                }
                                SleepTimerBadgeHost(viewModel = viewModel)
                            }
                            Text(
                                text = sp.title,
                                color = PlayerWhite,
                                fontSize = if (state.isTvDevice) 24.sp else 20.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            PlayerTopEpgSection(
                                isLiveStream = sp.isLiveStream,
                                fallbackSubtitle = sp.subtitle,
                                activeEpgProgs = activeEpgProgs,
                                epgSummaryEpochSec = state.epgSummaryEpochSec,
                                isTvDevice = state.isTvDevice,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                activeLocale = activeLocale,
                                isRtl = isRtl,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (state.isTvDevice || state.showCornerClock) {
                            PlayerOsdClockPill(
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                activeLocale = activeLocale,
                            )
                        }
                        if (!state.isTvDevice && state.cast.isSupported && showCastPicker != null && castUi != null) {
                            castUi.ToolbarBadge(
                                castState = state.cast,
                                onClick = {
                                    bumpOsdTimer()
                                    showCastPicker()
                                },
                                modifier = Modifier,
                            )
                        }
                        if (!state.isTvDevice) {
                            DialbirdActionPill(stringResource(Res.string.common_close), accentTint = PlayerRose) {
                                viewModel.closeSinglePlayer(resumeGuidePreview = true)
                            }
                        }
                    }
                }
            }

            val useCapsule = state.isTvDevice && !sp.isLiveStream
            // Live controls stay wide. File and catch-up playback use a centered transport bar.
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onGloballyPositioned { coords ->
                        bottomOsdHeightPx = coords.size.height
                        controlsHeightPx = coords.parentLayoutCoordinates?.size?.height ?: 0
                    }
                    .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp)
                    .then(if (useCapsule) Modifier.widthIn(max = HybridTvPlaybackCapsuleWidth) else Modifier)
                    .fillMaxWidth()
                    .then(
                        if (useCapsule) {
                            Modifier.clip(PlayerCapsuleShape).background(PlayerSheetBackdrop)
                                .border(1.dp, PlayerBorderSubtle, PlayerCapsuleShape).padding(10.dp)
                        } else Modifier,
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val showTvFocusableTimeline by remember(state.isTvDevice, sp.isLiveStream, state.liveTimeshiftSec, sp.isSeekable, progressState) {
                    derivedStateOf {
                        state.isTvDevice && (
                            (!sp.isLiveStream && progressState.durationMs > 0L) ||
                                (sp.isLiveStream && state.liveTimeshiftSec > 0 && sp.isSeekable)
                            )
                    }
                }
                PlayerTimelineSection(
                    activeChannelId = playbackSessionKey,
                    isTvDevice = state.isTvDevice,
                    isLiveStream = sp.isLiveStream,
                    isSeekable = sp.isSeekable,
                    liveTimeshiftSec = state.liveTimeshiftSec,
                    progressState = progressState,
                    isRtl = isRtl,
                    tvTimelineFocusRequester = tvTimelineFocusRequester,
                    playPauseFocusRequester = playPauseFocusRequester,
                    seekMinus15Label = seekMinus15Label,
                    seekPlus15Label = seekPlus15Label,
                    trickplaySpecProvider = { posMs ->
                        if (sp.isJellyfinPlayback && sp.jellyfinTrickplay != null) {
                            viewModel.buildActiveJellyfinTrickplayTileSpec(posMs)
                        } else if (sp.isPlexPlayback) {
                            viewModel.buildActivePlexSeekPreview(posMs)
                        } else {
                            null
                        }
                    },
                    trickplayImageLoader = trickplayImageLoader,
                    onSeekTo = { targetMs ->
                        viewModel.seekToSinglePlayer(targetMs)
                        bumpOsdTimer()
                    },
                    onSeekRelative = { deltaMs, label ->
                        bumpOsdTimer()
                        viewModel.seekRelativeSinglePlayer(deltaMs)
                        lastTapSeekLabel = label
                    },
                    onInteraction = { bumpOsdTimer() },
                )

                // UI-P1-12: Consolidated primary Bottom OSD actions (transport cluster | tools cluster) + bidirectional scroll fades.
                val osdRowScroll = rememberScrollState()
                Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (showTvFocusableTimeline) {
                                    Modifier.focusProperties { up = tvTimelineFocusRequester }
                                } else {
                                    Modifier
                                },
                            )
                            .horizontalScroll(osdRowScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, if (useCapsule) Alignment.CenterHorizontally else Alignment.Start),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlayPausePill(
                            isPaused = sp.isPaused,
                            focusRequester = playPauseFocusRequester,
                            onClick = {
                                bumpOsdTimer()
                                viewModel.togglePauseSinglePlayer()
                            },
                        )

                        if (sp.isLiveStream) {
                            PlayerJumpToLivePill(
                                progressState = progressState,
                                onJumpToLive = {
                                    bumpOsdTimer()
                                    viewModel.jumpToLiveEdgeSinglePlayer()
                                },
                            )
                        }

                        PlayerStartOverPill(
                            canStartOverFlag = sp.canStartOverCurrentProgram,
                            isLiveStream = sp.isLiveStream,
                            activeChannel = activeChannel,
                            activeEpgProgs = activeEpgProgs,
                            epgSummaryEpochSec = state.epgSummaryEpochSec,
                            replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays,
                            onStartOver = {
                                bumpOsdTimer()
                                viewModel.startOverCurrentProgram()
                            },
                        )

                        if (activeChannel != null && activeChannel.hasCatchup && !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_go_back_to),
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                showGoBackToModal = true
                            }
                        }

                        if (state.canReturnToMultiView) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_back_to_multiview),
                                selected = true,
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                viewModel.returnToMultiView()
                            }
                        }

                        if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    DialbirdActionPill(label = seekMinus15Label) {
                                        bumpOsdTimer()
                                        viewModel.seekRelativeSinglePlayer(-15_000L)
                                    }
                                    DialbirdActionPill(label = seekPlus15Label) {
                                        bumpOsdTimer()
                                        viewModel.seekRelativeSinglePlayer(15_000L)
                                    }
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(26.dp)
                                .background(PlayerDividerHairline),
                        )

                        if (sp.isLiveStream) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.nav_guide_short),
                                focusRequester = osdMiniGuideFocus,
                            ) {
                                bumpOsdTimer()
                                flags.lastOsdFocusTarget = osdMiniGuideFocus
                                showMiniGuide = true
                            }
                        }

                        if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                            if (state.enabledModules.effectiveDvr) {
                                val active = state.recordings.firstOrNull { it.channelId == sp.activeChannelId &&
                                    it.status == Recording.ACTIVE }
                                DialbirdActionPill(
                                    label = stringResource(if (active == null) Res.string.player_record else Res.string.player_stop_recording),
                                    selected = active != null,
                                    accentTint = PlayerRose,
                                    focusRequester = osdRecordFocus,
                                ) {
                                    bumpOsdTimer()
                                    if (!state.isTvDevice) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                    if (active == null) {
                                        flags.lastOsdFocusTarget = osdRecordFocus
                                        showRecord = true
                                    } else {
                                        viewModel.stopRecording(active)
                                    }
                                }
                            }
                            DialbirdFavoritePill(
                                isFavorite = isFavorite,
                                onClick = {
                                    bumpOsdTimer()
                                    if (!state.isTvDevice) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    viewModel.toggleFavorite(sp.activeChannelId, sp.title)
                                },
                            )
                        }

                        if (sp.feedOptions.size > 1) {
                            DialbirdActionPill(
                                label = if (sp.gameId != null) {
                                    stringResource(Res.string.sports_action_broadcasts_count, sp.feedOptions.size)
                                } else {
                                    stringResource(Res.string.player_quality_feeds_count, sp.feedOptions.size)
                                },
                                selected = true,
                                accentTint = PlayerAccent,
                                focusRequester = osdBroadcastsFocus,
                            ) {
                                bumpOsdTimer()
                                flags.lastOsdFocusTarget = osdBroadcastsFocus
                                showBroadcastPicker = true
                            }
                        }

                        if (prevAdjacentEpisode != null) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_previous_episode),
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                viewModel.switchActiveSeriesEpisode(prevAdjacentEpisode)
                            }
                        }

                        if (sp.hasNextEpisode) {
                            DialbirdActionPill(
                                label = stringResource(if (sp.upNextIsCatchup) Res.string.player_next_program else Res.string.vod_next_episode),
                                selected = true,
                                accentTint = PlayerLiveGreen,
                            ) {
                                bumpOsdTimer()
                                viewModel.playNextEpisode()
                            }
                        } else if (nextAdjacentEpisode != null) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_next_episode),
                                selected = true,
                                accentTint = PlayerLiveGreen,
                            ) {
                                bumpOsdTimer()
                                viewModel.switchActiveSeriesEpisode(nextAdjacentEpisode)
                            }
                        }

                        if (adjacentEpisodes.size > 1) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_episodes_adjacent_title),
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                showEpisodeSwitcher = true
                            }
                        }

                        if (sp.streamVariants.size > 1) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_switch_stream_button),
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                showStreamVariants = true
                            }
                        }

                        if (sp.jellyfinChapters.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_chapters_button),
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                showChaptersSheet = true
                            }
                        }

                        if (sp.isJellyfinPlayback) {
                            val jfPreset = JellyfinQualityPreset.fromBitrateBps(state.jellyfin.maxStreamingBitrateBps)
                            val nextJfPreset = JellyfinQualityPreset.entries[
                                (jfPreset.ordinal + 1) % JellyfinQualityPreset.entries.size
                            ]
                            DialbirdActionPill(
                                label = stringResource(
                                    Res.string.jellyfin_quality_pill,
                                    com.dialbird.app.ui.vod.jellyfinPresetLabel(jfPreset),
                                ),
                                selected = jfPreset != JellyfinQualityPreset.AUTO_DIRECT,
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                viewModel.setJellyfinMaxBitrateBps(nextJfPreset.maxBitrateBps)
                            }
                        }

                        if (sp.isPlexPlayback) {
                            val curPlexMode = state.plex.preferredPlaybackMode
                            val nextPlexMode = PlexPlaybackMode.entries[
                                (curPlexMode.ordinal + 1) % PlexPlaybackMode.entries.size
                            ]
                            DialbirdActionPill(
                                label = "Plex: ${stringResource(com.dialbird.app.ui.vod.plexPlaybackModeLabelRes(curPlexMode))}",
                                selected = curPlexMode != PlexPlaybackMode.AUTO,
                                accentTint = PlayerAccent,
                            ) {
                                bumpOsdTimer()
                                applyPlexPlaybackModeInPlayer(viewModel, nextPlexMode)
                            }
                        }

                        DialbirdActionPill(
                            label = stringResource(Res.string.player_audio),
                            focusRequester = osdAudioFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdAudioFocus
                            viewModel.refreshTrackOptions(0)
                            trackPickerMode = TrackPickerMode.AUDIO
                        }

                        DialbirdActionPill(
                            label = stringResource(Res.string.player_captions),
                            focusRequester = osdCaptionsFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdCaptionsFocus
                            viewModel.refreshTrackOptions(0)
                            trackPickerMode = TrackPickerMode.CAPTIONS
                        }

                        DialbirdActionPill(
                            label = stringResource(Res.string.common_options),
                            focusRequester = osdOptionsFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdOptionsFocus
                            showTuningModal = true
                        }

                        if (!state.isTvDevice) {
                            // UI-P1-13: Only expose Rotate when orientation changes are actually supported.
                            if (canForceOrientation) {
                                DialbirdActionPill(stringResource(Res.string.player_rotate), onClick = onRotatePlayback)
                            }
                            DialbirdActionPill(stringResource(Res.string.player_lock_controls)) { touchLocked = true; showOsd = false }
                        }
                        if (state.isPipAvailable) {
                            DialbirdActionPill(label = stringResource(Res.string.player_pip), accentTint = PlayerLiveGreen, selected = true) {
                                onEnterPip()
                            }
                        }
                    }
                    if (osdRowScroll.canScrollBackward) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .width(28.dp)
                                .height(48.dp)
                                .background(if (isRtl) PlayerOsdFadeRight else PlayerOsdFadeLeft),
                        )
                    }
                    if (osdRowScroll.canScrollForward) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(28.dp)
                                .height(48.dp)
                                .background(if (isRtl) PlayerOsdFadeLeft else PlayerOsdFadeRight),
                        )
                    }
                }
            }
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
            val chPref = state.channelPrefs[sp.activeChannelId]
            val hasChannelAudioOverride = chPref != null && chPref.audioOffsetMs != 0
            val effectiveAudioOffsetMs = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: state.audioSyncOffsetMs).coerceIn(-1000, 1000)
            TrackSelectionDialog(
                findSubtitles = {
                    val plex = viewModel.activeTarget as? com.dialbird.app.ActivePlaybackTarget.PlexItemTarget
                    if (plex != null && !plex.plan.isOffline && !state.cast.isConnectingOrConnected &&
                        viewModel.plexController.canFindSubtitles(plex.item)) {
                        com.dialbird.app.ui.vod.PlexFindSubtitles(
                            viewModel, plex.item, plex.plan.activePartId, state.plex.sessionRevision,
                        ) { media, id ->
                            viewModel.activateAddedPlexSubtitle(media, id, plex.plan.sessionIdentifier)
                            trackPickerMode = null
                        }
                    }
                },
                mode = mode,
                tracks = tracks,
                audioOffsetMs = effectiveAudioOffsetMs,
                captionOffsetMs = state.captionStyle.offsetMs,
                onAdjustAudioSync = { nextOffset ->
                    if (hasChannelAudioOverride && sp.activeChannelId.isNotBlank()) {
                        viewModel.setChannelAudioOffsetMs(sp.activeChannelId, nextOffset)
                    } else {
                        viewModel.setAudioSyncOffsetMs(nextOffset)
                    }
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
            val hasChannelAudioOverride = chPref != null && chPref.audioOffsetMs != 0
            val effectiveAudioOffsetMs = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: state.audioSyncOffsetMs).coerceIn(-1000, 1000)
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
                audioOffsetMs = effectiveAudioOffsetMs,
                audioGainPercent = sp.audioGainPercent,
                activeEngineBackend = sp.activeEngineBackend,
                enginePreference = effectiveEnginePref,
                decoderOverride = effectiveDecoder,
                broadcastLoudnessMode = state.broadcastLoudnessMode,
                passthroughActive = effectiveAudioMode == AudioOutputMode.HDMI_PASSTHROUGH,
                isLive = sp.isLiveStream,
                isPlexPlayback = sp.isPlexPlayback,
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
                allowExternalPlayer = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && !state.effectiveParentRules.restricted && !state.isMutationRestricted,
                aspectLabel = stringResource(sp.aspectMode.labelRes()),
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
                onSleep = { showTuningModal = false; showSleepTimerModal = true },
                onToggleStats = viewModel::toggleStatsForNerds,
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
                    if (hasChannelAudioOverride && sp.activeChannelId.isNotBlank()) {
                        viewModel.setChannelAudioOffsetMs(sp.activeChannelId, nextOffset)
                    } else {
                        viewModel.setAudioSyncOffsetMs(nextOffset)
                    }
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

        if (showGoBackToModal && activeChannel != null && activeChannel.hasCatchup && !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
            GoBackToCatchupDialog(
                channelTitle = sp.title,
                onSelectLookback = { startEpochSec, durationMinutes ->
                    showGoBackToModal = false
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

        if (showStreamVariants && sp.streamVariants.size > 1) {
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

        if (showChaptersSheet && sp.jellyfinChapters.isNotEmpty()) {
            PlayerChaptersModal(
                chapters = sp.jellyfinChapters,
                progressState = progressState,
                isRtl = isRtl,
                onSelectChapter = { ch ->
                    showChaptersSheet = false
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
private fun PlaybackFrame(
    state: MainUiState,
    isCasting: Boolean = false,
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit,
    showPicture: Boolean,
    showScrims: Boolean,
    modifier: Modifier = Modifier,
    onTabletopChanged: (Boolean) -> Unit = {},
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
                .background(Color(0xFF06080A))
                .then(modifier),
            content = content,
        )
        return
    }
    val sp = state.singlePlayer
    val fold = rememberPlatformFoldingState()?.takeIf { it.isHalfOpenedHorizontal }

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
                    PlatformVideoSurface(
                        slotId = 0,
                        aspectMode = sp.aspectMode,
                        useTextureView = false,
                        isOverlaySurface = false,
                        onBoundsChanged = onVideoBoundsChange,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!showPicture) Box(Modifier.matchParentSize().background(Color.Black))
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
                        .background(Color(0xFF070B09))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    content = content,
                )
            }
        } else {
            PlatformVideoSurface(
                slotId = 0,
                aspectMode = sp.aspectMode,
                useTextureView = false,
                isOverlaySurface = false,
                onBoundsChanged = onVideoBoundsChange,
                modifier = Modifier.fillMaxSize(),
            )
            if (!showPicture) Box(Modifier.matchParentSize().background(Color.Black))
            if (showScrims) {
                Box(Modifier.matchParentSize().background(PlayerOsdScrimBrush))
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

@Composable
private fun PlayPausePill(
    isPaused: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val armed = remember { BooleanArray(1) }
    val fill = if (focused) Color(0xFFFFD875) else PlayerAccent
    val outline = if (focused) PlayerFocusRing else PlayerAccent
    Row(
        modifier = Modifier
            .focusRequester(focusRequester)
            .heightIn(min = 48.dp)
            .padding(vertical = 3.dp)
            .clip(DialbirdShapeControl)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val stroke = Stroke(width = sw)
                val half = sw / 2f
                val origin = Offset(half, half)
                val bounds = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val radiusPx = 8.dp.toPx()
                val cr = CornerRadius((radiusPx - half).coerceAtLeast(0f))
                val gapSw = 1.dp.toPx()
                val gapInset = sw + gapSw / 2f
                val gapOrigin = Offset(gapInset, gapInset)
                val gapBounds = Size((size.width - gapInset * 2f).coerceAtLeast(0f), (size.height - gapInset * 2f).coerceAtLeast(0f))
                val gapCr = CornerRadius((radiusPx - gapInset).coerceAtLeast(0f))
                val gapStroke = Stroke(width = gapSw)
                val gapColor = Color(0xE60A110E)
                onDrawBehind {
                    drawRoundRect(fill, origin, bounds, cr)
                    if (focused) {
                        drawRoundRect(gapColor, gapOrigin, gapBounds, gapCr, style = gapStroke)
                    }
                    drawRoundRect(outline, origin, bounds, cr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) armed[0] = false
            }
            .onKeyEvent { ev ->
                if (!isConfirmKey(ev.key)) return@onKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) armed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val fire = armed[0] && !ev.dialbirdIsCanceled
                        armed[0] = false
                        if (fire) onClick()
                        true
                    }
                    else -> false
                }
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = LocalIndication.current,
                role = Role.Button,
            ) { onClick() }
            .padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPaused) {
            DialbirdPlayGlyph(tint = PlayerInk, size = 14.dp)
            Text(stringResource(Res.string.common_play), color = PlayerInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        } else {
            DialbirdPauseGlyph(tint = PlayerInk, size = 14.dp)
            Text(stringResource(Res.string.common_pause), color = PlayerInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PlayerMiniGuide(
    viewModel: DialbirdStore,
    previewOwner: Pair<String, com.dialbird.app.data.config.ParentRules>,
    allChannels: List<ChannelEntity>,
    useSideDrawer: Boolean,
    favoriteIds: Set<String>,
    buckets: List<String>,
    activeChannelId: String,
    epgByChannelId: Map<String, List<com.dialbird.app.data.db.EpgProgramEntity>>,
    epgSummaryEpochSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    onSelectChannel: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val narrowDrawer = maxWidth < 600.dp
    val filtersAbove = useSideDrawer || narrowDrawer
    val drawerWidth = when {
        useSideDrawer -> (maxWidth * 0.36f).coerceIn(260.dp, 390.dp).coerceAtMost(maxWidth)
        narrowDrawer -> maxWidth
        else -> (maxWidth * 0.64f).coerceIn(400.dp, 620.dp)
    }
    val activeBucket = remember(allChannels, activeChannelId) {
        allChannels.firstOrNull { it.channelId == activeChannelId }?.bucket
    }
    val favorites = remember(allChannels, favoriteIds) { allChannels.filter { it.channelId in favoriteIds } }
    var favoritesOnly by remember { mutableStateOf(false) }
    var selectedGroup by remember { mutableStateOf<String?>(activeBucket.takeUnless { useSideDrawer }) }
    val groupChannels = remember(allChannels, favorites, favoritesOnly, selectedGroup) {
        when {
            favoritesOnly -> favorites
            selectedGroup == null -> allChannels
            else -> allChannels.filter { it.bucket == selectedGroup }
        }
    }

    val listState = rememberLazyListState()
    val activeIdx = remember(groupChannels, activeChannelId) {
        groupChannels.indexOfFirst { it.channelId == activeChannelId }.coerceAtLeast(0)
    }
    val focusReq = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    val nowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
    val nowPlayingA11y = stringResource(Res.string.a11y_now_playing)
    // The global summary retains only one future programme. Read a small local window for
    // the viewport without fetching guide data from a provider or responding to every key.
    var previewRows by remember(previewOwner, groupChannels, epgSummaryEpochSec) {
        mutableStateOf<Map<String, List<com.dialbird.app.data.db.EpgProgramEntity>>>(emptyMap())
    }
    LaunchedEffect(viewModel, previewOwner, groupChannels, epgSummaryEpochSec) {
        androidx.compose.runtime.snapshotFlow { listState.firstVisibleItemIndex / 8 }.collectLatest { page ->
            delay(160L)
            val from = (page * 8).coerceAtMost(groupChannels.size)
            val visible = groupChannels.subList(from, minOf(from + 24, groupChannels.size))
            val now = nowSecState.value
            previewRows = try {
                viewModel.loadProgramsForWindow(visible, now, now + 18 * 3600L)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyMap()
            }
        }
    }

    fun LazyListScope.groupFilters() {
        item(key = "mg_g_all", contentType = "mg_group") {
            DialbirdActionPill(
                stringResource(Res.string.guide_all_count, allChannels.size),
                selected = !favoritesOnly && selectedGroup == null,
                selectable = true,
                role = Role.Tab,
            ) {
                favoritesOnly = false
                selectedGroup = null
            }
        }
        item(key = "mg_g_favs", contentType = "mg_group") {
            DialbirdActionPill(
                stringResource(Res.string.guide_favorites_count, favorites.size),
                selected = favoritesOnly,
                selectable = true,
                role = Role.Tab,
            ) { favoritesOnly = true }
        }
        items(buckets, key = { "mg_b_$it" }, contentType = { "mg_group" }) { bucket ->
            DialbirdActionPill(
                DialbirdStringMappers.localizedBucketLabel(bucket),
                selected = !favoritesOnly && selectedGroup == bucket,
                selectable = true,
                role = Role.Tab,
            ) {
                favoritesOnly = false
                selectedGroup = bucket
            }
        }
    }

    LaunchedEffect(favoritesOnly, selectedGroup) {
        if (groupChannels.isNotEmpty()) listState.scrollToItem(activeIdx)
    }
    // A single initial focus handoff keeps filter changes from stealing the D-pad.
    LaunchedEffect(Unit) {
        if (groupChannels.isNotEmpty()) listState.scrollToItem(activeIdx)
        androidx.compose.runtime.withFrameNanos { }
        val target = if (groupChannels.isEmpty()) closeFocus else focusReq
        if (!runCatching { target.requestFocus() }.getOrDefault(false)) {
            androidx.compose.runtime.withFrameNanos { }
            runCatching { target.requestFocus() }
        }
    }

    val drawerShape = if (narrowDrawer && !useSideDrawer) androidx.compose.ui.graphics.RectangleShape else PlayerDrawerShape
    Column(
        modifier = Modifier
            .align(if (useSideDrawer) Alignment.CenterEnd else Alignment.CenterStart)
            .padding(horizontal = if (useSideDrawer) 14.dp else 0.dp, vertical = if (useSideDrawer) 12.dp else 0.dp)
            .width(drawerWidth).fillMaxHeight()
            .clip(drawerShape)
            .background(PlayerSheetBackdrop)
            .border(1.dp, PlayerBorderSubtle, drawerShape)
            .focusGroup()
            .onPreviewKeyEvent { ev ->
                if (ev.isEscapeKey()) {
                    if (ev.type == KeyEventType.KeyUp && !ev.dialbirdIsCanceled) {
                        onDismiss()
                    }
                    true
                } else {
                    false
                }
            }
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.player_mini_guide),
                Modifier.weight(1f).padding(end = 8.dp),
                color = PlayerWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DialbirdActionPill(label = stringResource(Res.string.common_close), focusRequester = closeFocus, onClick = onDismiss)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
        if (filtersAbove) {
            LazyRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) { groupFilters() }
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!filtersAbove) {
                LazyColumn(
                    modifier = Modifier.width(142.dp).fillMaxHeight().selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { groupFilters() }
                Box(Modifier.width(1.dp).fillMaxHeight().background(PlayerDividerHairline))
            }

            // Right Channels Column
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (groupChannels.isEmpty()) item(key = "mg_empty", contentType = "mg_empty") { Text(stringResource(Res.string.guide_no_group_channels_title), color = PlayerTextMuted, fontSize = 14.sp) }
                itemsIndexed(groupChannels, key = { _, ch -> "mg_${ch.channelId}" }, contentType = { _, _ -> "mg_channel" }) { idx, ch ->
                    val isCurrent = ch.channelId == activeChannelId
                    val chProgs = previewRows[ch.channelId] ?: epgByChannelId[ch.channelId].orEmpty()
                    var previewFocused by remember(ch.channelId) { mutableStateOf(false) }
                    val currentProg by remember(chProgs, nowSecState) {
                        derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(chProgs, nowSecState.value).first }
                    }
                    DialbirdDoubleRingCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { previewFocused = it.hasFocus }
                            .let { if (idx == activeIdx) it.focusRequester(focusReq) else it }
                            .then(if (useSideDrawer) Modifier.focusProperties {
                                end = FocusRequester.Cancel
                            } else Modifier)
                            .let { if (isCurrent) it.semantics { stateDescription = nowPlayingA11y } else it },
                        onClick = { onSelectChannel(ch) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ChannelBadgeOrLogo(ch, size = 34.dp)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (isCurrent) {
                                        // UI-P1-08: Non-color-only visual indicator for currently playing channel.
                                        DialbirdPlayGlyph(tint = PlayerLiveGreen, size = 11.dp)
                                    }
                                    if (ch.channelNumber != null) {
                                        Text("${ch.channelNumber}", color = PlayerAccent, style = TabularTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(
                                        text = ch.title,
                                        color = if (isCurrent) PlayerLiveGreen else PlayerWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val sub = if (currentProg != null) {
                                    "${formatEpochClock(currentProg!!.startEpochSec, activeTimeZone, use24Hour, activeLocale)} · ${currentProg!!.title}"
                                } else {
                                    if (ch.bucket.isNotBlank()) DialbirdStringMappers.localizedBucketLabel(ch.bucket)
                                    else stringResource(Res.string.bucket_live_tv)
                                }
                                Text(
                                    text = sub,
                                    color = PlayerTextSubtle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                currentProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                    val barFill = if (isCurrent) PlayerLiveGreen else PlayerAccent
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(2.5.dp)
                                                .drawBehind {
                                                    val frac = ((nowSecState.value - prog.startEpochSec).toFloat() /
                                                        (prog.endEpochSec - prog.startEpochSec).toFloat()).coerceIn(0f, 1f)
                                                    val r = size.height / 2f
                                                    drawRoundRect(Color(0x33FFFFFF), cornerRadius = CornerRadius(r, r))
                                                    val w = (size.width * frac).coerceAtLeast(0f)
                                                    if (w > 0f) {
                                                        drawRoundRect(
                                                            barFill,
                                                            size = Size(w, size.height),
                                                            cornerRadius = CornerRadius(r, r),
                                                        )
                                                    }
                                                },
                                        )
                                    }
                                }
                                // Touch and pointer users must be able to preview without tuning.
                                if (previewFocused || !useSideDrawer) {
                                    val upcoming = remember(chProgs, nowSecState.value, currentProg) {
                                        miniGuideUpcoming(chProgs, currentProg?.endEpochSec ?: nowSecState.value)
                                    }
                                    if (upcoming.isEmpty()) {
                                        Text(stringResource(Res.string.guide_schedule_unavailable), color = PlayerTextSubtle, fontSize = 11.sp)
                                    }
                                    for (program in upcoming) {
                                        Text(
                                            stringResource(Res.string.guide_next_program,
                                                formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale),
                                                program.title),
                                            color = PlayerTextSubtle, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SleepTimerDialog(
    viewModel: DialbirdStore,
    onSelectMinutes: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    // UI-P0-10: Migrated onto AdaptiveDialogScaffold with guaranteed initial TV focus and theme-aware tokens.
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_sleep_timer),
        onDismissRequest = onDismiss,
        maxWidth = 440.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            remainingSec?.let {
                Text(
                    stringResource(Res.string.player_sleep_auto_stop, it / 60, it % 60),
                    color = com.dialbird.app.ui.theme.DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_off),
                    selected = remainingSec == null,
                    selectable = true,
                    focusRequester = firstFocus,
                ) { onSelectMinutes(null) }
                PLAYER_SLEEP_MINUTES.forEach { m ->
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_minutes_label, m),
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                    ) { onSelectMinutes(m) }
                }
            }
        }
    }
}

@Composable
private fun PlayerUpNextCountdownCard(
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
                .background(Color(0xF0080D0B))
                .border(1.5.dp, PlayerLiveGreen, PlayerHudCardShape)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    label = stringResource(Res.string.vod_play_now),
                    selected = true,
                    accentTint = PlayerLiveGreen,
                    focusRequester = playNowFocus,
                    onClick = onPlayNow,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    onClick = onCancel,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerQuickOptionsDialog(
    viewModel: DialbirdStore,
    audioOffsetMs: Int,
    audioGainPercent: Int,
    activeEngineBackend: String,
    enginePreference: PlaybackEnginePreference,
    decoderOverride: VideoDecoderMode,
    broadcastLoudnessMode: BroadcastLoudnessMode,
    passthroughActive: Boolean,
    isLive: Boolean,
    isPlexPlayback: Boolean,
    plexPlaybackMode: PlexPlaybackMode,
    pgsHdrBrightnessPercent: Int,
    hasCatchupChannel: Boolean,
    hasChannelDiagnostics: Boolean,
    hasPreviousChannel: Boolean,
    playbackSpeed: Float,
    captionStyle: CaptionStylePrefs,
    statsForNerdsEnabled: Boolean,
    showFormatBadges: Boolean,
    subUseMargins: Boolean,
    allowExternalPlayer: Boolean,
    aspectLabel: String,
    onZapChannel: (Int) -> Unit,
    onOpenRecents: () -> Unit,
    onLastChannel: () -> Unit,
    onCycleAspect: () -> Unit,
    onSleep: () -> Unit,
    onToggleStats: () -> Unit,
    onToggleFormatBadges: () -> Unit,
    onToggleSubUseMargins: () -> Unit,
    onOpenEdgeSyncBar: () -> Unit,
    onAdjustVodCaptionOffsetMs: (Long) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAudioGainPercent: (Int) -> Unit,
    onSelectEnginePreference: (PlaybackEnginePreference) -> Unit,
    onSelectPlexPlaybackMode: (PlexPlaybackMode) -> Unit,
    onSelectPgsHdrBrightnessPercent: (Int) -> Unit,
    onOpenGoBackTo: () -> Unit,
    onRunCatchupDiagnostics: () -> Unit,
    onSelectLoudnessMode: (BroadcastLoudnessMode) -> Unit,
    onUpdateCaptionStyle: (CaptionStylePrefs) -> Unit,
    onAdjustAudioSync: (Int) -> Unit,
    onSwitchDecoder: (VideoDecoderMode) -> Unit,
    onTryBackupFeed: () -> Unit,
    onOpenExternal: () -> Unit,
    onDismiss: () -> Unit,
) {
    // UI-P0-10 & UI-P1-11: AdaptiveDialogScaffold + initial TV focus + shared CaptionStylePresets.
    val firstFocus = remember { FocusRequester() }
    val normCaption = remember(captionStyle) { captionStyle.normalized() }
    val offsetLabel = if (normCaption.offsetMs > 0L) {
        stringResource(Res.string.common_ms_plus_short, normCaption.offsetMs.toInt())
    } else {
        stringResource(Res.string.common_ms_short, normCaption.offsetMs.toInt())
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_playback_options),
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_aspect_pill, aspectLabel),
                        focusRequester = firstFocus,
                        onClick = onCycleAspect,
                    )
                    PlayerOptionsSleepPill(viewModel = viewModel, onSleep = onSleep)
                    DialbirdActionPill(
                        label = stringResource(if (statsForNerdsEnabled) Res.string.player_stats_on else Res.string.player_stats_for_nerds),
                        selected = statsForNerdsEnabled,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = onToggleStats,
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_format_badges_title),
                        selected = showFormatBadges,
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = onToggleFormatBadges,
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_sub_use_margins_title),
                        selected = subUseMargins,
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = onToggleSubUseMargins,
                    )
                }
                Text(
                    text = "${stringResource(Res.string.player_format_badges_subtitle)} · ${stringResource(Res.string.player_sub_use_margins_subtitle)}",
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 11.sp,
                )
                if (isLive) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(label = stringResource(Res.string.player_ch_down)) { onZapChannel(-1) }
                        DialbirdActionPill(label = stringResource(Res.string.player_ch_up)) { onZapChannel(1) }
                        DialbirdActionPill(label = stringResource(Res.string.player_recents), onClick = onOpenRecents)
                        if (hasPreviousChannel) {
                            DialbirdActionPill(label = stringResource(Res.string.player_last_ch), onClick = onLastChannel)
                        }
                    }
                }
                if (!isLive) {
                    Text(
                        stringResource(Res.string.player_playback_speed_label, formatPlaybackSpeed(playbackSpeed)),
                        color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PLAYER_SPEED_OPTIONS.forEach { speed ->
                            DialbirdActionPill(
                                label = formatPlaybackSpeed(speed),
                                selected = abs(playbackSpeed - speed) < 0.02f,
                                selectable = true,
                                accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                            ) { onSelectSpeed(speed) }
                        }
                    }
                }
                Text(
                    stringResource(Res.string.player_audio_sync_label, audioOffsetMs),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_AUDIO_SYNC_OPTIONS.forEach { v ->
                        val lbl = if (v > 0) stringResource(Res.string.common_ms_plus_short, v) else stringResource(Res.string.common_ms_short, v)
                        DialbirdActionPill(
                            lbl,
                            selected = audioOffsetMs == v,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) { onAdjustAudioSync(v) }
                    }
                }
                Text(
                    stringResource(Res.string.player_volume_boost_label, audioGainPercent),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_AUDIO_GAIN_OPTIONS.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = audioGainPercent == pct,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) { onSelectAudioGainPercent(pct) }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_caption_style_pct, normCaption.textScalePercent),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.TEXT_SCALE_PERCENTS.forEach { pct ->
                        DialbirdActionPill(
                            stringResource(Res.string.common_percent_value, pct),
                            selected = normCaption.textScalePercent == pct,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(textScalePercent = pct))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.player_caption_bg_pct, normCaption.bgAlphaPercent),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.BG_ALPHA_PERCENTS.forEach { alpha ->
                        val lbl = if (alpha == 0) stringResource(Res.string.common_off) else stringResource(Res.string.common_percent_value, alpha)
                        DialbirdActionPill(
                            lbl,
                            selected = normCaption.bgAlphaPercent == alpha,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(bgAlphaPercent = alpha))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.caption_edge_style),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStylePresets.EDGE_TYPES.forEach { edge ->
                        val lblRes = when (edge) {
                            0 -> Res.string.caption_edge_none
                            2 -> Res.string.caption_edge_shadow
                            else -> Res.string.caption_edge_outline
                        }
                        DialbirdActionPill(
                            stringResource(lblRes),
                            selected = normCaption.edgeType == edge,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(edgeType = edge))
                        }
                    }
                }
                Text(
                    stringResource(Res.string.caption_timing_offset, offsetLabel),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                        if (delta == 0L) {
                            DialbirdActionPill(
                                stringResource(Res.string.player_subtitle_sync_reset),
                                selected = normCaption.offsetMs == 0L,
                                accentTint = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                            ) {
                                onAdjustVodCaptionOffsetMs(0L)
                            }
                        } else {
                            val lbl = if (delta > 0L) {
                                stringResource(Res.string.common_ms_plus_short, delta.toInt())
                            } else {
                                stringResource(Res.string.common_ms_short, delta.toInt())
                            }
                            DialbirdActionPill(lbl) {
                                onAdjustVodCaptionOffsetMs(
                                    (normCaption.offsetMs + delta).coerceIn(-10_000L, 10_000L),
                                )
                            }
                        }
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_subtitle_sync_label),
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = onOpenEdgeSyncBar,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_loudness_title),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (passthroughActive) {
                    Text(
                        stringResource(Res.string.player_loudness_passthrough_hint),
                        color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    BroadcastLoudnessMode.entries.forEach { mode ->
                        DialbirdActionPill(
                            label = stringResource(mode.labelRes()),
                            selected = broadcastLoudnessMode == mode,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                            enabled = !passthroughActive,
                            selectable = true,
                        ) {
                            onSelectLoudnessMode(mode)
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (activeEngineBackend.isNotBlank()) {
                        "${stringResource(Res.string.player_engine_title)} · ${stringResource(Res.string.player_engine_active_badge, activeEngineBackend)}"
                    } else {
                        stringResource(Res.string.player_engine_title)
                    },
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlaybackEnginePreference.entries.forEach { pref ->
                        DialbirdActionPill(
                            label = stringResource(pref.labelRes()),
                            selected = enginePreference == pref,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                            selectable = true,
                        ) {
                            onSelectEnginePreference(pref)
                        }
                    }
                }
            }

            if (isPlexPlayback) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(Res.string.settings_plex_play_mode_title),
                        color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PlexPlaybackMode.entries.forEach { mode ->
                            DialbirdActionPill(
                                label = stringResource(com.dialbird.app.ui.vod.plexPlaybackModeLabelRes(mode)),
                                selected = plexPlaybackMode == mode,
                                accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                                selectable = true,
                            ) {
                                onSelectPlexPlaybackMode(mode)
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(Res.string.settings_av_pgs_brightness_title, pgsHdrBrightnessPercent),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLAYER_PGS_HDR_BRIGHTNESS_OPTIONS.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = pgsHdrBrightnessPercent == pct,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                            selectable = true,
                        ) {
                            onSelectPgsHdrBrightnessPercent(pct)
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(Res.string.player_video_decoder),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(VideoDecoderMode.HARDWARE.labelRes()),
                        selected = decoderOverride == VideoDecoderMode.HARDWARE,
                        selectable = true,
                    ) {
                        onSwitchDecoder(VideoDecoderMode.HARDWARE)
                    }
                    DialbirdActionPill(
                        stringResource(VideoDecoderMode.SOFTWARE.labelRes()),
                        selected = decoderOverride == VideoDecoderMode.SOFTWARE,
                        selectable = true,
                    ) {
                        onSwitchDecoder(VideoDecoderMode.SOFTWARE)
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (hasCatchupChannel) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_go_back_to),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = onOpenGoBackTo,
                    )
                }
                if (hasChannelDiagnostics) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_test_catchup),
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = onRunCatchupDiagnostics,
                    )
                }
                if (isLive) {
                    DialbirdActionPill(
                        stringResource(Res.string.player_try_backup_feed),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                        onClick = onTryBackupFeed,
                    )
                }
                if (allowExternalPlayer) {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_ctx_open_external),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = onOpenExternal,
                    )
                }
                val optionsPlatformUi = LocalDialbirdPlatformUi.current
                DialbirdActionPill(
                    label = stringResource(Res.string.player_copy_playback_details),
                    onClick = { optionsPlatformUi.copyPlaybackDetails(viewModel) },
                )
            }
        }
    }
}

@Composable
private fun PlayerSkipSegmentHost(
    sp: ActivePlaybackState,
    progressState: PlayerProgressState,
    viewModel: DialbirdStore,
    touchLocked: Boolean,
    hasModalOpen: Boolean,
    isInPictureInPictureMode: Boolean,
    effectiveRecoveryVisible: Boolean,
    showUpNextCard: Boolean,
    showOsd: Boolean,
    isTvDevice: Boolean,
    localOsdInteractive: Boolean,
    restoreSurfaceFocus: FocusRequester?,
    onBumpOsdTimer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeSkipSeg = if (sp.supportsSkipSegments && !touchLocked && !hasModalOpen &&
        !isInPictureInPictureMode && !effectiveRecoveryVisible && !showUpNextCard
    ) {
        sp.activeSkipSegment(progressState.positionMs)
    } else {
        null
    }
    PlayerSkipSegmentOverlay(
        segment = activeSkipSeg,
        showOsd = showOsd,
        isTvDevice = isTvDevice,
        localOsdInteractive = localOsdInteractive,
        restoreSurfaceFocus = restoreSurfaceFocus,
        onSkipSegment = {
            onBumpOsdTimer()
            val seg = activeSkipSeg
            if (sp.isPlexPlayback && seg != null) {
                viewModel.seekToSinglePlayer(seg.endMs.coerceAtLeast(progressState.positionMs))
            } else {
                viewModel.skipActiveMediaSegment()
            }
        },
        modifier = modifier,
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
) {
    var autoHiddenId by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }
    val skipFocus = remember { FocusRequester() }

    LaunchedEffect(segment?.id, showOsd) {
        if (segment != null) {
            autoHiddenId = null
        }
    }
    LaunchedEffect(segment?.id, focused, showOsd) {
        if (segment != null && !focused && !showOsd) {
            delay(12_000L)
            if (!focused) {
                autoHiddenId = segment.id
            }
        }
    }

    val visible = segment != null && segment.id != autoHiddenId
    var wasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(visible, isTvDevice, localOsdInteractive) {
        if (visible && !wasVisible && isTvDevice && !localOsdInteractive) {
            delay(40L)
            runCatching { skipFocus.requestFocus() }
        } else if (!visible && wasVisible && isTvDevice && !localOsdInteractive) {
            runCatching { restoreSurfaceFocus?.requestFocus() }
        }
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
            if (seg.type == MediaSegmentType.OUTRO) Res.string.player_skip_credits else Res.string.player_skip_intro,
        )
        DialbirdActionPill(
            label = label,
            selected = true,
            accentTint = PlayerAccent,
            focusRequester = skipFocus,
            onPillFocusChanged = { focused = it },
            onClick = onSkipSegment,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GoBackToCatchupDialog(
    channelTitle: String,
    nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    onSelectLookback: (startEpochSec: Long, durationMinutes: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val presetLabels = listOf(
        15 to Res.string.player_lookback_15m,
        30 to Res.string.player_lookback_30m,
        60 to Res.string.player_lookback_1h,
        120 to Res.string.player_lookback_2h,
        180 to Res.string.player_lookback_3h,
        360 to Res.string.player_lookback_6h,
    )
    AdaptiveDialogScaffold(
        title = "${stringResource(Res.string.player_go_back_to_title)} · $channelTitle",
        onDismissRequest = onDismiss,
        maxWidth = 460.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_go_back_to_subtitle),
                color = PlayerTextMuted,
                fontSize = 13.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presetLabels.forEachIndexed { idx, (mins, resId) ->
                    DialbirdActionPill(
                        label = stringResource(resId),
                        selected = mins == 60,
                        accentTint = PlayerAccent,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        val nowSec = nowEpochSecProvider()
                        val startSec = (nowSec - mins.toLong() * 60L).coerceAtLeast(1L)
                        onSelectLookback(startSec, mins)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CatchupDiagnosticsDialog(
    diagnostics: CatchupDiagnosticsState,
    activeTimeZoneId: String,
    sourceOffsetMinutes: Int,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = if (diagnostics.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.player_catchup_diag_title)} · ${diagnostics.channelTitle}"
        } else {
            stringResource(Res.string.player_catchup_diag_title)
        },
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                diagnostics.isLoading -> {
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_loading),
                        color = PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                diagnostics.error != null -> {
                    Text(
                        text = diagnostics.error.orEmpty(),
                        color = PlayerRose,
                        fontSize = 13.sp,
                    )
                }
                diagnostics.report != null -> {
                    val rep = diagnostics.report!!
                    val templateLabel = stringResource(if (rep.templatePresent) Res.string.common_active_title else Res.string.common_off)
                    val probeStatus = when {
                        !rep.urlConstructed -> stringResource(Res.string.player_catchup_diag_no_url)
                        !rep.probeAttempted -> stringResource(Res.string.player_catchup_diag_not_probed)
                        rep.probeReachable -> stringResource(Res.string.player_catchup_diag_reachable, rep.httpStatusCode ?: 200)
                        else -> stringResource(Res.string.player_catchup_diag_unreachable)
                    }
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_archive_type, rep.catchupType.ifBlank { "default" }),
                        color = PlayerWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_window_bounds, rep.catchupDays, templateLabel),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_tz_offset, activeTimeZoneId, sourceOffsetMinutes),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_url_status, probeStatus),
                        color = if (rep.probeReachable) PlayerLiveGreen else PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (rep.resolvedSampleUrlRedacted.isNotBlank()) {
                        Text(
                            text = stringResource(Res.string.player_catchup_diag_redacted_url, rep.resolvedSampleUrlRedacted),
                            color = PlayerTextSubtle,
                            fontSize = 12.sp,
                        )
                    }
                    if (rep.detail.isNotBlank()) {
                        Text(
                            text = rep.detail,
                            color = PlayerTextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelDiagnostics30sDialog(
    diag: ChannelDiagnostics30sState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = if (diag.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.settings_channel_diag_30s_run)} · ${diag.channelTitle}"
        } else {
            stringResource(Res.string.settings_channel_diag_30s_run)
        },
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (diag.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_channel_diag_30s_stop),
                        accentTint = com.dialbird.app.ui.theme.DialbirdRose,
                        onClick = onCancel,
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    selected = true,
                    accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                    focusRequester = closeFocus,
                    onClick = onDismiss,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (diag.isRunning) {
                val latest = diag.samples.lastOrNull()
                val liveLine = if (latest != null) {
                    val fpsText = String.format(Locale.ROOT, "%.1f", latest.fps)
                    "${diag.elapsedSec}/${diag.totalDurationSec}s · ${latest.bitrateKbps} kbps · ${fpsText} fps"
                } else {
                    "${diag.elapsedSec}/${diag.totalDurationSec}s"
                }
                Text(
                    text = liveLine,
                    color = com.dialbird.app.ui.theme.DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            diag.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = com.dialbird.app.ui.theme.DialbirdRose,
                    fontSize = 13.sp,
                )
            }
            diag.report?.let { report ->
                val avgFpsText = String.format(Locale.ROOT, "%.1f", report.avgFps)
                Text(
                    text = "${report.avgBitrateKbps} kbps (${report.minBitrateKbps}–${report.maxBitrateKbps}) · ${avgFpsText} fps · ${report.bufferStabilityScore}/100",
                    color = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.player_stats_rebuffers_line, report.totalRebuffers, report.totalAudioUnderruns),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackSelectionDialog(
    findSubtitles: @Composable () -> Unit,
    mode: TrackPickerMode,
    tracks: List<MediaTrackOption>,
    audioOffsetMs: Int,
    captionOffsetMs: Long,
    onAdjustAudioSync: (Int) -> Unit,
    onAdjustCaptionOffset: (Long) -> Unit,
    onOpenEdgeSyncBar: () -> Unit,
    onSelect: (MediaTrackOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val audioEmptyFocusFallback = mode == TrackPickerMode.AUDIO && tracks.isEmpty()
    AdaptiveDialogScaffold(
        title = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_audio_tracks else Res.string.player_captions_subtitles),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        if (mode == TrackPickerMode.CAPTIONS) {
            val noneSelected = tracks.none { it.isSelected }
            DialbirdDoubleRingCard(
                modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                onClick = { onSelect(null) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.player_captions_off_disable),
                        color = com.dialbird.app.ui.theme.DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (noneSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), com.dialbird.app.ui.theme.DialbirdLiveGreen)
                }
            }
            findSubtitles()
        }
        if (tracks.isEmpty()) {
            Text(
                text = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_only_default_audio else Res.string.player_no_subtitles),
                color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                fontSize = 13.sp,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(tracks, key = { idx, t -> "${t.groupIndex}_${t.trackIndex}_$idx" }, contentType = { _, _ -> "track_opt" }) { idx, opt ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let {
                            if (mode == TrackPickerMode.AUDIO && idx == 0) it.focusRequester(firstFocus) else it
                        },
                        onClick = { onSelect(opt) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val forced = stringResource(Res.string.plex_track_forced)
                            val trackLabel = buildList {
                                add(opt.label)
                                if (mode == TrackPickerMode.CAPTIONS) {
                                    if (opt.isForced && !opt.label.contains(forced, ignoreCase = true)) add(forced)
                                    if (opt.isHearingImpaired && !opt.label.contains("SDH", ignoreCase = true)) add("SDH")
                                }
                            }.joinToString(" · ")
                            Text(
                                trackLabel,
                                color = com.dialbird.app.ui.theme.DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.isSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), com.dialbird.app.ui.theme.DialbirdLiveGreen)
                        }
                    }
                }
            }
        }

        // Inline 2-click Audio Sync / Subtitle Delay controls directly inside the track picker.
        Spacer(Modifier.height(6.dp))
        if (mode == TrackPickerMode.AUDIO) {
            val offsetLabel = if (audioOffsetMs > 0) {
                stringResource(Res.string.common_ms_plus_short, audioOffsetMs)
            } else {
                stringResource(Res.string.common_ms_short, audioOffsetMs)
            }
            Text(
                text = stringResource(Res.string.player_audio_sync_inline_title, offsetLabel),
                color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PLAYER_AUDIO_INLINE_DELTAS.forEach { delta ->
                    val lbl = when {
                        delta == 0 -> stringResource(Res.string.common_reset)
                        delta > 0 -> stringResource(Res.string.common_ms_plus_short, delta)
                        else -> stringResource(Res.string.common_ms_short, delta)
                    }
                    DialbirdActionPill(
                        label = lbl,
                        selected = delta == 0 && audioOffsetMs == 0,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        focusRequester = if (audioEmptyFocusFallback && delta == 0) firstFocus else null,
                        onClick = {
                            val next = if (delta == 0) 0 else (audioOffsetMs + delta).coerceIn(-1000, 1000)
                            onAdjustAudioSync(next)
                        },
                    )
                }
            }
        } else {
            val offsetLabel = if (captionOffsetMs > 0L) {
                stringResource(Res.string.common_ms_plus_short, captionOffsetMs.toInt())
            } else {
                stringResource(Res.string.common_ms_short, captionOffsetMs.toInt())
            }
            Text(
                text = stringResource(Res.string.player_subtitle_delay_inline_title, offsetLabel),
                color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                    val lbl = when {
                        delta == 0L -> stringResource(Res.string.player_subtitle_sync_reset)
                        delta > 0L -> stringResource(Res.string.common_ms_plus_short, delta.toInt())
                        else -> stringResource(Res.string.common_ms_short, delta.toInt())
                    }
                    DialbirdActionPill(
                        label = lbl,
                        selected = delta == 0L && captionOffsetMs == 0L,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = {
                            val next = if (delta == 0L) 0L else (captionOffsetMs + delta).coerceIn(
                                CaptionStylePresets.MIN_OFFSET_MS,
                                CaptionStylePresets.MAX_OFFSET_MS,
                            )
                            onAdjustCaptionOffset(next)
                        },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.player_subtitle_sync_label),
                    accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                    onClick = onOpenEdgeSyncBar,
                )
            }
        }
    }
}

@Composable
private fun PlayerCornerClock(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    modifier: Modifier = Modifier,
) {
    val minuteClockSec = LocalMinuteClockEpoch.current / 1000L
    val cornerClock = remember(minuteClockSec, activeTimeZone, use24Hour, activeLocale) {
        formatEpochClock(minuteClockSec, activeTimeZone, use24Hour, activeLocale)
    }
    Box(
        modifier = modifier
            .clip(PlayerClockPillShape)
            .background(Color(0x99070C0A))
            .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(cornerClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

private fun applyPlexPlaybackModeInPlayer(
    viewModel: DialbirdStore,
    mode: PlexPlaybackMode,
) {
    viewModel.setPlexPreferredPlaybackMode(mode)
    val target = viewModel.activeTarget as? com.dialbird.app.ActivePlaybackTarget.PlexItemTarget ?: return
    val curPos = if (viewModel.playbackEngine.hasSlot(0)) {
        viewModel.playbackEngine.acquireSlot(0).currentPositionMs()?.takeIf { it > 0L }
    } else {
        null
    }
    viewModel.openPlexPlayback(
        item = target.item,
        nextEpisode = target.nextEpisode,
        episodeQueue = target.episodeQueue,
        startOver = false,
        modeOverride = mode,
        overrideStartPositionMs = curPos ?: PlaybackConstants.TIME_UNSET,
    )
}

@Composable
private fun PlayerBufferingArc(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val motionEnabled = LocalMotionEnabled.current
    val angleState: State<Float>? = if (motionEnabled) {
        val transition = rememberInfiniteTransition(label = "player_buffering_spin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "buffering_angle",
        )
    } else {
        null
    }
    Box(
        modifier = modifier
            .size(18.dp)
            .drawWithCache {
                val sw = 2.2.dp.toPx()
                val stroke = Stroke(width = sw, cap = StrokeCap.Round)
                val inset = sw / 2f
                val arcSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val arcTopLeft = Offset(inset, inset)
                val trackColor = tint.copy(alpha = 0.22f)
                onDrawBehind {
                    drawArc(trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                    val startAngle = (angleState?.value ?: -90f)
                    drawArc(tint, startAngle = startAngle, sweepAngle = 220f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = stroke)
                }
            },
    )
}

@Composable
private fun PlayerLiveStatusTag(
    sp: com.dialbird.app.ActivePlaybackState,
    progressState: PlayerProgressState,
    isRtl: Boolean,
) {
    when {
        sp.isPlexPlayback -> DialbirdMetadataTag(
            "Plex · ${formatPlexPlayMethodLabel(sp.activePlexPlayMethod, sp.isOfflinePlayback)}",
            if (sp.activePlexPlayMethod.equals("TRANSCODE", ignoreCase = true)) PlayerAccent else PlayerLiveGreen,
        )
        sp.isJellyfinPlayback -> DialbirdMetadataTag(
            stringResource(if (sp.isJellyfinTranscoding) Res.string.jellyfin_badge_hls else Res.string.jellyfin_badge_direct),
            if (sp.isJellyfinTranscoding) PlayerAccent else PlayerLiveGreen,
        )
        sp.isIptvVodPlayback -> DialbirdMetadataTag(stringResource(Res.string.vod_badge_short), PlayerAccent)
        sp.isReplayPlayback -> DialbirdMetadataTag(stringResource(Res.string.common_replay), PlayerAccent)
        sp.isCatchupPlayback -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), PlayerLiveGreen)
        progressState.liveBehindMs >= 4_000L -> DialbirdMetadataTag(
            "-${LocaleFormatters.formatDuration(progressState.liveBehindMs, isRtl = isRtl)}",
            PlayerAccent,
        )
        else -> DialbirdMetadataTag(stringResource(Res.string.common_live), PlayerLiveGreen)
    }
}

@Composable
private fun PlayerGestureHudOverlay(
    gestureHud: PlayerGestureHudState,
    modifier: Modifier = Modifier,
) {
    val hudText = gestureHud.label ?: return
    val fillColor = PlayerAccent
    Column(
        modifier = modifier
            .width(180.dp)
            .clip(PlayerHudCardShape)
            .background(Color(0xE0070C0A))
            .border(1.dp, fillColor, PlayerHudCardShape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(hudText, color = PlayerWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .drawBehind {
                        val r = size.height / 2f
                        drawRoundRect(Color(0x44FFFFFF), cornerRadius = CornerRadius(r, r))
                        val w = (size.width * gestureHud.fraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
                        if (w > 0f) {
                            drawRoundRect(fillColor, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                        }
                    },
            )
        }
    }
}

@Composable
private fun PlayerOsdClockPill(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
) {
    val minuteMs = com.dialbird.app.ui.theme.LocalMinuteClockEpoch.current
    val nowClock = remember(minuteMs, activeTimeZone, use24Hour, activeLocale) {
        formatEpochMsInZone(minuteMs, activeTimeZone, use24Hour, activeLocale)
    }
    if (nowClock.isNotBlank()) {
        Box(
            modifier = Modifier
                .clip(PlayerClockPillShape)
                .background(Color(0x990A100D))
                .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(nowClock, color = PlayerWhite, style = TabularTextStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun PlayerTopEpgSection(
    isLiveStream: Boolean,
    fallbackSubtitle: String,
    activeEpgProgs: List<com.dialbird.app.data.db.EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    isTvDevice: Boolean,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    activeLocale: Locale,
    isRtl: Boolean,
) {
    val nowSecState = if (isLiveStream) rememberEpgNowBucketSecState(epgSummaryEpochSec) else null
    val currentAndNext by remember(isLiveStream, activeEpgProgs, nowSecState) {
        derivedStateOf {
            if (!isLiveStream || nowSecState == null) null to null
            else EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSecState.value)
        }
    }
    val liveProg = currentAndNext.first
    val nextProg = currentAndNext.second
    val displaySub = if (isLiveStream) {
        liveProg?.title?.ifBlank { fallbackSubtitle } ?: fallbackSubtitle
    } else {
        fallbackSubtitle
    }
    if (displaySub.isNotBlank()) {
        Text(
            text = displaySub,
            color = PlayerWhite.copy(alpha = 0.88f),
            fontSize = if (isTvDevice) 15.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (isLiveStream && liveProg != null && liveProg.endEpochSec > liveProg.startEpochSec && nowSecState != null) {
        val timeRangeLabel = remember(liveProg.startEpochSec, liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(liveProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(liveProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        }
        val barFill = PlayerAccent
        Row(
            modifier = Modifier.fillMaxWidth(0.62f).padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = timeRangeLabel,
                color = PlayerTextSubtle,
                style = TabularTextStyle,
                fontSize = if (isTvDevice) 12.sp else 11.sp,
                maxLines = 1,
            )
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(3.5.dp)
                        .drawBehind {
                            val frac = ((nowSecState.value - liveProg.startEpochSec).toFloat() /
                                (liveProg.endEpochSec - liveProg.startEpochSec).toFloat()).coerceIn(0f, 1f)
                            val r = size.height / 2f
                            drawRoundRect(Color(0x38FFFFFF), cornerRadius = CornerRadius(r, r))
                            val w = (size.width * frac).coerceAtLeast(0f)
                            if (w > 0f) {
                                drawRoundRect(barFill, size = Size(w, size.height), cornerRadius = CornerRadius(r, r))
                            }
                        },
                )
            }
        }
        if (nextProg != null) {
            Text(
                text = stringResource(Res.string.player_up_next, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                color = PlayerTextMuted,
                fontSize = if (isTvDevice) 13.sp else 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlayerStartOverPill(
    canStartOverFlag: Boolean,
    isLiveStream: Boolean,
    activeChannel: ChannelEntity?,
    activeEpgProgs: List<com.dialbird.app.data.db.EpgProgramEntity>,
    epgSummaryEpochSec: Long,
    replaysLocked: Boolean,
    onStartOver: () -> Unit,
) {
    val canStartOver = if (replaysLocked) {
        false
    } else if (canStartOverFlag) {
        true
    } else if (!isLiveStream || activeChannel == null || !activeChannel.hasCatchup) {
        false
    } else {
        val nowSecState = rememberEpgNowBucketSecState(epgSummaryEpochSec)
        val available by remember(activeChannel, activeEpgProgs, nowSecState) {
            derivedStateOf {
                val nowSec = nowSecState.value
                val liveProg = EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, nowSec).first
                liveProg != null && StreamUrlResolver.isCatchupAvailable(activeChannel, liveProg, nowSec)
            }
        }
        available
    }
    if (canStartOver) {
        DialbirdActionPill(
            label = stringResource(Res.string.player_start_over),
            accentTint = PlayerAccent,
            onClick = onStartOver,
        )
    }
}

@Composable
private fun PlayerJumpToLivePill(
    progressState: PlayerProgressState,
    onJumpToLive: () -> Unit,
) {
    if (progressState.liveBehindMs >= 4_000L) {
        DialbirdActionPill(
            label = stringResource(Res.string.player_jump_to_live),
            selected = true,
            accentTint = PlayerLiveGreen,
            onClick = onJumpToLive,
        )
    }
}

@Composable
private fun PlayerOptionsSleepPill(
    viewModel: DialbirdStore,
    onSleep: () -> Unit,
) {
    val sleepRemSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val sleepMinutes = sleepRemSec?.takeIf { it > 0 }?.let { (it + 59) / 60 }
    DialbirdActionPill(
        label = sleepMinutes?.let { stringResource(Res.string.player_sleep_pill_active, it) }
            ?: stringResource(Res.string.player_sleep_timer_lower),
        onClick = onSleep,
    )
}

@Composable
private fun PlayerTimelineSection(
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
    trickplayImageLoader: coil3.ImageLoader? = null,
    onSeekTo: (Long) -> Unit,
    onSeekRelative: (Long, String) -> Unit,
    onInteraction: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val durationMs = progressState.durationMs
    val canScrubVod = !isLiveStream && durationMs > 0L
    val canScrubLiveTimeshift = isTvDevice && isLiveStream && liveTimeshiftSec > 0 && isSeekable
    if (canScrubVod) {
        val positionMs = progressState.positionMs
        val liveFraction = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)
        var scrubFraction by remember(activeChannelId) { mutableStateOf<Float?>(null) }
        val displayFraction = scrubFraction ?: liveFraction
        val displayPosMs = if (scrubFraction != null) {
            (displayFraction * durationMs.toFloat()).toLong().coerceIn(0L, durationMs)
        } else {
            positionMs
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (scrubFraction != null) {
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
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(PlayerScrubBadgeShape)
                                .background(Color(0xE00A110E))
                                .border(1.dp, PlayerAccent, PlayerScrubBadgeShape)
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
                    Slider(
                        value = displayFraction,
                        onValueChange = { next ->
                            if (scrubFraction == null) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            scrubFraction = next.coerceIn(0f, 1f)
                            onInteraction()
                        },
                        onValueChangeFinished = {
                            val finalFrac = scrubFraction ?: return@Slider
                            scrubFraction = null
                            val targetMs = (finalFrac * durationMs.toFloat()).toLong().coerceIn(0L, durationMs)
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSeekTo(targetMs)
                        },
                        valueRange = 0f..1f,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .semantics { contentDescription = timelineA11y },
                        colors = SliderDefaults.colors(
                            thumbColor = PlayerAccent,
                            activeTrackColor = PlayerAccent,
                            inactiveTrackColor = Color(0x44FFFFFF),
                        ),
                    )
                } else {
                    TvFocusableScrubBar(
                        fraction = displayFraction,
                        idleFillColor = PlayerAccent,
                        timelineA11y = timelineA11y,
                        tvTimelineFocusRequester = tvTimelineFocusRequester,
                        playPauseFocusRequester = playPauseFocusRequester,
                        onSeekLeft = { onSeekRelative(-15_000L, seekMinus15Label) },
                        onSeekRight = { onSeekRelative(15_000L, seekPlus15Label) },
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
        val maxWindowMs = (liveTimeshiftSec.coerceAtLeast(1) * 1_000L)
        val liveBehindMs = progressState.liveBehindMs
        val liveEdgeFraction = (1f - liveBehindMs.toFloat() / maxWindowMs.toFloat()).coerceIn(0f, 1f)
        val timelineA11y = stringResource(Res.string.a11y_playback_timeline_slider)
        val windowLabel = "-${LocaleFormatters.formatDuration(maxWindowMs, isRtl = isRtl)}"
        val edgeLabel = if (liveBehindMs >= 4_000L) {
            "-${LocaleFormatters.formatDuration(liveBehindMs, isRtl = isRtl)}"
        } else {
            stringResource(Res.string.common_live)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TvFocusableScrubBar(
                    fraction = liveEdgeFraction,
                    idleFillColor = PlayerLiveGreen,
                    timelineA11y = timelineA11y,
                    tvTimelineFocusRequester = tvTimelineFocusRequester,
                    playPauseFocusRequester = playPauseFocusRequester,
                    onSeekLeft = { onSeekRelative(-15_000L, seekMinus15Label) },
                    onSeekRight = { onSeekRelative(15_000L, seekPlus15Label) },
                    onSetFraction = null,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = windowLabel,
                        color = PlayerTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = edgeLabel,
                        color = if (liveBehindMs >= 4_000L) PlayerAccent else PlayerLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvFocusableScrubBar(
    fraction: Float,
    idleFillColor: Color,
    timelineA11y: String,
    tvTimelineFocusRequester: FocusRequester,
    playPauseFocusRequester: FocusRequester,
    onSeekLeft: () -> Unit,
    onSeekRight: () -> Unit,
    onSetFraction: ((Float) -> Unit)?,
) {
    var timelineFocused by remember { mutableStateOf(false) }
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .focusRequester(tvTimelineFocusRequester)
            .focusProperties { down = playPauseFocusRequester }
            .onFocusChanged { timelineFocused = it.hasFocus }
            .focusable()
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                when {
                    ev.isDpadLeftKey() -> {
                        onSeekLeft()
                        true
                    }
                    ev.isDpadRightKey() -> {
                        onSeekRight()
                        true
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
                val activeFill = if (timelineFocused) PlayerFocusRing else idleFillColor
                val thumbHalo = Color(0xCC070B09)
                val trackBg = Color(0x48FFFFFF)
                onDrawBehind {
                    if (timelineFocused) {
                        drawRoundRect(PlayerFocusRing, focusOrigin, focusSize, focusCr, style = focusStroke)
                    }
                    drawRoundRect(trackBg, Offset(padX, trackTop), Size(trackW, trackH), trackCr)
                    val filledW = (trackW * clamped).coerceAtLeast(0f)
                    if (filledW > 0f) {
                        drawRoundRect(activeFill, Offset(padX, trackTop), Size(filledW, trackH), trackCr)
                    }
                    val thumbCenter = Offset(padX + filledW, cy)
                    drawCircle(thumbHalo, radius = thumbR + 2.dp.toPx(), center = thumbCenter)
                    drawCircle(if (timelineFocused) PlayerWhite else activeFill, radius = thumbR, center = thumbCenter)
                }
            },
    )
}

internal fun formatPlaybackSpeed(speed: Float): String = when {
    abs(speed - 0.75f) < 0.02f -> "0.75x"
    abs(speed - 1.0f) < 0.02f -> "1.0x"
    abs(speed - 1.25f) < 0.02f -> "1.25x"
    abs(speed - 1.5f) < 0.02f -> "1.5x"
    abs(speed - 2.0f) < 0.02f -> "2.0x"
    else -> String.format(Locale.US, "%.2fx", speed)
}

@Composable
private fun LiveSubtitleOverlayHost(
    viewModel: DialbirdStore,
    captionStyle: CaptionStylePrefs,
    isHdr: Boolean = false,
    resetKey: Any? = null,
    modifier: Modifier = Modifier,
) {
    val cues by viewModel.subtitleCues.collectAsStateMultiplatform()
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val followSystem = remember(normalizedStyle) { PlayQualityPolicies.shouldFollowSystemCaptions(normalizedStyle) }
    val effectiveStyle = remember(normalizedStyle, isHdr) {
        if (!isHdr) {
            normalizedStyle
        } else {
            val rawColor = normalizedStyle.textColorArgb
            val a = (rawColor ushr 24) and 0xFF
            val r = (rawColor ushr 16) and 0xFF
            val g = (rawColor ushr 8) and 0xFF
            val b = rawColor and 0xFF
            val hdrArgb = (((a * 0.88f).roundToInt().coerceIn(0, 255)) shl 24) or
                (((r * 0.78f).roundToInt().coerceIn(0, 255)) shl 16) or
                (((g * 0.78f).roundToInt().coerceIn(0, 255)) shl 8) or
                ((b * 0.78f).roundToInt().coerceIn(0, 255))
            normalizedStyle.copy(textColorArgb = hdrArgb)
        }
    }
    // UI-P1-11: Positive offsets delay cue presentation here; negative offsets are applied early
    // inside IptvPlayerPool's CaptionLeadOffsetTextRenderer before cue emission.
    val delayMs = CaptionStylePresets.cueOverlayDelayMs(normalizedStyle.offsetMs)
    var displayedCues by remember(delayMs, resetKey) {
        mutableStateOf(if (delayMs > 0L) emptyList() else cues)
    }
    val cueQueue = remember(delayMs, resetKey) {
        Channel<Pair<Long, List<TextCue>>>(
            capacity = 64,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )
    }
    DisposableEffect(cueQueue) {
        onDispose { cueQueue.close() }
    }
    LaunchedEffect(cues, delayMs, resetKey) {
        if (delayMs <= 0L) {
            displayedCues = cues
        } else {
            cueQueue.trySend((PlatformSystemInfo.elapsedRealtimeMs() + delayMs) to cues)
        }
    }
    LaunchedEffect(cueQueue, delayMs) {
        if (delayMs <= 0L) return@LaunchedEffect
        for ((dueAtMs, pendingCues) in cueQueue) {
            val waitMs = dueAtMs - PlatformSystemInfo.elapsedRealtimeMs()
            if (waitMs > 0L) delay(waitMs)
            displayedCues = pendingCues
        }
    }
    PlatformSubtitleOverlay(
        cues = displayedCues,
        captionStyle = effectiveStyle,
        systemCaptionStyleEnabled = followSystem,
        modifier = modifier,
    )
}

@Composable
private fun rememberSleepRemainingSec(
    viewModel: DialbirdStore,
    pollIntervalMs: Long,
): Int? {
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateMultiplatform()
    var remainingSec by remember(endsAtMs) {
        mutableStateOf(
            endsAtMs?.let { end ->
                val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
                if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            }
        )
    }
    LaunchedEffect(endsAtMs) {
        val end = endsAtMs ?: run { remainingSec = null; return@LaunchedEffect }
        while (true) {
            val remMs = (end - PlatformSystemInfo.elapsedRealtimeMs()).coerceAtLeast(0L)
            val rem = if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            remainingSec = rem
            if (rem <= 0) break
            delay(pollIntervalMs)
        }
    }
    return remainingSec
}

@Composable
private fun SleepTimerBadgeHost(
    viewModel: DialbirdStore,
) {
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 5_000L) ?: return
    if (remainingSec > 0) {
        DialbirdMetadataTag(stringResource(Res.string.player_sleep_badge, (remainingSec + 59) / 60), PlayerAccent)
    }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EdgeSubtitleSyncBar(
    offsetMs: Long,
    onAdjustOffset: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val resetFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { resetFocus.requestFocus() }
    }
    Column(
        modifier = Modifier
            .clip(PlayerHudCardShape)
            .background(Color(0xE8080D0B))
            .border(1.dp, PlayerAccent, PlayerHudCardShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "${stringResource(Res.string.player_subtitle_sync_label)}: " +
                if (offsetMs > 0L) {
                    stringResource(Res.string.common_ms_plus_short, offsetMs.toInt())
                } else {
                    stringResource(Res.string.common_ms_short, offsetMs.toInt())
                },
            color = PlayerWhite,
            style = TabularTextStyle,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(label = stringResource(Res.string.common_ms_short, -250)) {
                onAdjustOffset((offsetMs - 250L).coerceIn(-10_000L, 10_000L))
            }
            DialbirdActionPill(label = stringResource(Res.string.common_ms_short, -50)) {
                onAdjustOffset((offsetMs - 50L).coerceIn(-10_000L, 10_000L))
            }
            DialbirdActionPill(
                label = stringResource(Res.string.player_subtitle_sync_reset),
                selected = offsetMs == 0L,
                accentTint = PlayerLiveGreen,
                focusRequester = resetFocus,
                onClick = { onAdjustOffset(0L) },
            )
            DialbirdActionPill(label = stringResource(Res.string.common_ms_plus_short, 50)) {
                onAdjustOffset((offsetMs + 50L).coerceIn(-10_000L, 10_000L))
            }
            DialbirdActionPill(label = stringResource(Res.string.common_ms_plus_short, 250)) {
                onAdjustOffset((offsetMs + 250L).coerceIn(-10_000L, 10_000L))
            }
            DialbirdActionPill(
                label = stringResource(Res.string.common_close),
                accentTint = PlayerRose,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun JellyfinTrickplayTilePreview(
    tileSpec: JellyfinTrickplayTileSpec,
    imageLoader: coil3.ImageLoader,
) {
    val platformCtx = LocalPlatformContext.current
    val previewW = 160.dp
    val aspect = if (tileSpec.tileWidthPx > 0 && tileSpec.tileHeightPx > 0) {
        tileSpec.tileHeightPx.toFloat() / tileSpec.tileWidthPx.toFloat()
    } else {
        9f / 16f
    }
    val previewH = previewW * aspect.coerceIn(0.4f, 1.0f)
    // Fast scrubs only display their timestamp. Disposing the old painter cancels
    // outstanding requests. Plex previews stay out of shared memory and disk caches.
    val privateFrame = tileSpec.sessionOnly
    if (privateFrame) {
        var ready by remember(tileSpec.imageUrl) { mutableStateOf(false) }
        LaunchedEffect(tileSpec.imageUrl) {
            delay(130L)
            ready = true
        }
        if (!ready) return
    }
    val req = remember(platformCtx, tileSpec.imageUrl, privateFrame) {
        ImageRequest.Builder(platformCtx)
            .apply {
                if (privateFrame) {
                    diskCachePolicy(CachePolicy.DISABLED)
                    memoryCachePolicy(CachePolicy.DISABLED)
                }
            }
            .data(tileSpec.imageUrl)
            .precision(Precision.INEXACT)
            .configureSoftwareArgb8888()
            .build()
    }
    val painter = rememberAsyncImagePainter(
        model = req,
        imageLoader = imageLoader,
        contentScale = ContentScale.FillBounds,
    )
    if (privateFrame) {
        val frame by painter.state.collectAsStateMultiplatform()
        if (frame !is coil3.compose.AsyncImagePainter.State.Success) return
    }
    Box(
        modifier = Modifier
            .size(previewW, previewH)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0A1014))
            .border(1.dp, PlayerAccent, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.TopStart,
    ) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier
                .wrapContentSize(align = Alignment.TopStart, unbounded = true)
                .size(
                    width = previewW * tileSpec.gridColumns.coerceAtLeast(1),
                    height = previewH * tileSpec.gridRows.coerceAtLeast(1),
                )
                .absoluteOffset(
                    x = -(previewW * tileSpec.column),
                    y = -(previewH * tileSpec.row),
                ),
        )
    }
}

@Composable
private fun EpisodeSwitcherDialog(
    episodes: List<ActiveSeriesEpisodeOption>,
    prevEpisode: ActiveSeriesEpisodeOption? = null,
    nextEpisode: ActiveSeriesEpisodeOption? = null,
    onSelectEpisode: (ActiveSeriesEpisodeOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_episodes_adjacent_title),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        if (prevEpisode != null || nextEpisode != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (prevEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_previous_episode),
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = { onSelectEpisode(prevEpisode) },
                    )
                }
                if (nextEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_next_episode),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                        onClick = { onSelectEpisode(nextEpisode) },
                    )
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(episodes, key = { idx, ep -> "${ep.episodeId}_$idx" }) { idx, ep ->
                val epCode = if (ep.seasonNumber > 0 || ep.episodeNumber > 0) {
                    "S${ep.seasonNumber.toString().padStart(2, '0')}E${ep.episodeNumber.toString().padStart(2, '0')} · "
                } else {
                    ""
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectEpisode(ep) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$epCode${ep.title}",
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (ep.isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamVariantsDialog(
    variants: List<StreamVariantOption>,
    activeVariantId: String?,
    activeChannelId: String,
    onSelectVariant: (StreamVariantOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_switch_stream_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(variants, key = { idx, v -> "${v.variantId}_$idx" }) { idx, variant ->
                val isActive = if (!activeVariantId.isNullOrBlank()) {
                    variant.variantId == activeVariantId
                } else {
                    variant.channelId == activeChannelId
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectVariant(variant) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = variant.label,
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isActive) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerChaptersModal(
    chapters: List<JellyfinChapterInfo>,
    progressState: PlayerProgressState,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    JellyfinChaptersDialog(
        chapters = chapters,
        currentPosMs = progressState.positionMs,
        isRtl = isRtl,
        onSelectChapter = onSelectChapter,
        onDismiss = onDismiss,
    )
}

@Composable
private fun JellyfinChaptersDialog(
    chapters: List<JellyfinChapterInfo>,
    currentPosMs: Long,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val activeChapterIdx = remember(chapters, currentPosMs) {
        chapters.indexOfLast { it.startMs <= currentPosMs }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_chapters_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(chapters, key = { idx, ch -> "${ch.index}_${ch.startMs}_$idx" }) { idx, ch ->
                val isCurrent = idx == activeChapterIdx
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectChapter(ch) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = LocaleFormatters.formatDuration(ch.startMs, isRtl = isRtl),
                            color = PlayerAccent,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = ch.name,
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}
