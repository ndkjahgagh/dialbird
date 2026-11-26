package com.dialbird.app.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.media.AudioManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import androidx.activity.compose.BackHandler
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import com.dialbird.app.ui.PlayQualityPolicies
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.PlexPauseGlyph
import com.dialbird.app.ui.PlexPlayGlyph
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ExternalPlayerWarningDialog
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexFavoritePill
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.formatEpochMsInZone
import com.dialbird.app.ui.theme.isConfirmKey
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSec
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Clipped TextureView host used for Multi-View tiles so hardware tiles stay bounded cleanly
 * inside rounded containers without Z-ordering artifacts across overlapping overlays.
 */
private val PlexWhite = Color(0xFFFFFFFF)

private val PlexInk = Color(0xFF101815)

private val PlexTextMuted = Color(0xFFE2E7DD)

private val PlexTextSubtle = Color(0xFFCED6C9)

private val PlexGold = Color(0xFFF4C75B)

private val PlexAccentText = Color(0xFF4FD1A5)

private val PlexLiveGreen = Color(0xFF91D7A1)

private val PlexRose = Color(0xFFFF9D8D)

private val PlexObsidian = Color(0xFF080C0A)

private val PlexCardSurface = Color(0xFF16221B)

private val PlexBorderSubtle = Color(0x7790A18D)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun ClippedTileVideoSurface(
    player: ExoPlayer?,
    modifier: Modifier = Modifier,
) {
    val textureRef = remember { mutableStateOf<TextureView?>(null) }

    DisposableEffect(player) {
        val tv = textureRef.value
        if (tv != null && player != null) {
            player.setVideoTextureView(tv)
        }
        onDispose {
            val view = textureRef.value
            if (view != null) {
                player?.clearVideoTextureView(view)
            }
        }
    }

    AndroidView(
        modifier = modifier.clipToBounds(),
        factory = { ctx ->
            TextureView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                textureRef.value = this
                player?.setVideoTextureView(this)
            }
        },
        update = { view ->
            textureRef.value = view
            if (player != null) {
                player.setVideoTextureView(view)
            }
        },
        onRelease = { view ->
            player?.clearVideoTextureView(view)
            if (textureRef.value === view) {
                textureRef.value = null
            }
        },
    )
}

/**
 * Hardware-backed SurfaceView host for low-overhead Single-Player playback with proper
 * Pixel Aspect Ratio (PAR) + Media3 scaling mode alignment.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun HardwareVideoSurface(
    player: ExoPlayer?,
    aspectMode: VideoAspectMode,
    videoWidth: Int,
    videoHeight: Int,
    modifier: Modifier = Modifier,
    displayAspectRatio: Float = 16f / 9f,
    onVideoBoundsChange: ((Rect?) -> Unit)? = null,
) {
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }

    DisposableEffect(player) {
        val sv = surfaceRef.value
        if (sv != null && player != null) {
            player.setVideoSurfaceView(sv)
            player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            } else {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            }
        }
        onDispose {
            val view = surfaceRef.value
            if (view != null) {
                player?.clearVideoSurfaceView(view)
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .background(Color.Black)
            .clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = constraints.maxWidth.coerceAtLeast(1)
        val boxH = constraints.maxHeight.coerceAtLeast(1)
        val streamRatio = when {
            displayAspectRatio in 0.4f..3.2f -> displayAspectRatio
            videoWidth > 0 && videoHeight > 0 -> (videoWidth.toFloat() / videoHeight.toFloat()).coerceIn(0.4f, 3.2f)
            else -> 16f / 9f
        }
        val targetSize: IntSize = when (aspectMode) {
            VideoAspectMode.FILL -> IntSize(boxW, boxH)
            VideoAspectMode.FIT -> fitRatioInBox(boxW, boxH, streamRatio)
            VideoAspectMode.RATIO_16_9 -> fitRatioInBox(boxW, boxH, 16f / 9f)
            VideoAspectMode.RATIO_4_3 -> fitRatioInBox(boxW, boxH, 4f / 3f)
        }
        val wDp = with(density) { targetSize.width.toDp() }
        val hDp = with(density) { targetSize.height.toDp() }

        AndroidView(
            modifier = Modifier.size(width = wDp, height = hDp).onGloballyPositioned { coordinates ->
                if (onVideoBoundsChange != null) {
                    val bounds = coordinates.boundsInWindow()
                    onVideoBoundsChange(Rect(bounds.left.roundToInt(), bounds.top.roundToInt(),
                        bounds.right.roundToInt(), bounds.bottom.roundToInt()))
                }
            },
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    surfaceRef.value = this
                    player?.setVideoSurfaceView(this)
                }
            },
            update = { view ->
                surfaceRef.value = view
                if (player != null) {
                    player.setVideoSurfaceView(view)
                    player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                        C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                    } else {
                        C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                    }
                }
            },
            onRelease = { view ->
                player?.clearVideoSurfaceView(view)
                if (surfaceRef.value === view) {
                    surfaceRef.value = null
                }
            },
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun SubtitleCueOverlay(
    cues: List<Cue>,
    modifier: Modifier = Modifier,
    captionStyle: CaptionStylePrefs = CaptionStylePrefs(),
) {
    val context = LocalContext.current
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val followSystem = remember(normalizedStyle) { PlayQualityPolicies.shouldFollowSystemCaptions(normalizedStyle) }
    val systemCaptioning = remember(context) { context.getSystemService(CaptioningManager::class.java) }
    val useSystemStyle = followSystem && systemCaptioning?.isEnabled == true
    val compatStyle = remember(normalizedStyle, useSystemStyle) {
        if (useSystemStyle && systemCaptioning != null) {
            CaptionStyleCompat.createFromCaptionStyle(systemCaptioning.userStyle)
        } else {
            val bgAlpha = ((normalizedStyle.bgAlphaPercent * 255) / 100).coerceIn(0, 255)
            val bgColor = AndroidColor.argb(bgAlpha, 0, 0, 0)
            val edgeType = when (normalizedStyle.edgeType) {
                0 -> CaptionStyleCompat.EDGE_TYPE_NONE
                2 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
                else -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            }
            CaptionStyleCompat(
                normalizedStyle.textColorArgb,
                bgColor,
                AndroidColor.TRANSPARENT,
                edgeType,
                AndroidColor.BLACK,
                null,
            )
        }
    }
    val textSizeFraction = if (useSystemStyle && systemCaptioning != null) {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * systemCaptioning.fontScale.coerceIn(0.5f, 2.5f)
    } else {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (normalizedStyle.textScalePercent / 100f)
    }
    var displayedCues by remember { mutableStateOf(cues) }
    LaunchedEffect(cues, normalizedStyle.offsetMs) {
        val delayMs = normalizedStyle.offsetMs.coerceAtLeast(0L)
        if (delayMs > 0L) {
            delay(delayMs)
        }
        displayedCues = cues
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SubtitleView(ctx).apply {
                setApplyEmbeddedStyles(false)
                setApplyEmbeddedFontSizes(false)
                setStyle(compatStyle)
                setFractionalTextSize(textSizeFraction)
                setCues(displayedCues)
            }
        },
        update = { view ->
            view.setApplyEmbeddedStyles(false)
            view.setApplyEmbeddedFontSizes(false)
            view.setStyle(compatStyle)
            view.setFractionalTextSize(textSizeFraction)
            view.setCues(displayedCues)
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun fitRatioInBox(boxW: Int, boxH: Int, ratio: Float): IntSize {
    val boxRatio = boxW.toFloat() / boxH.toFloat()
    return if (ratio > boxRatio) {
        IntSize(boxW, (boxW / ratio).roundToInt().coerceAtLeast(1))
    } else {
        IntSize((boxH * ratio).roundToInt().coerceAtLeast(1), boxH)
    }
}

private enum class TrackPickerMode {
    AUDIO,
    CAPTIONS,
}

@OptIn(ExperimentalLayoutApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    viewModel: MainViewModel,
    state: MainUiState,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (Rect?) -> Unit = {},
) {
    val sp = state.singlePlayer
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val audioManager = remember(ctx) { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val multiviewUnavailableToast = stringResource(R.string.err_multiview_unavailable)
    val feedOfflineToast = stringResource(R.string.sports_feed_offline_toast)
    val seekMinus15Label = stringResource(R.string.player_seek_minus_15s)
    val seekPlus15Label = stringResource(R.string.player_seek_plus_15s)
    val scope = rememberCoroutineScope()
    val slot = remember(state.playerPoolRevision, sp.activeChannelId) { viewModel.playerPool.getSlot(0) }
    val player = slot?.player

    var showOsd by remember { mutableStateOf(true) }
    var touchLocked by remember { mutableStateOf(false) }
    var okLongPressJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            okLongPressJob?.cancel()
            okLongPressJob = null
            onVideoBoundsChange(null)
        }
    }
    var showMiniGuide by remember { mutableStateOf(false) }
    var showRecentStrip by remember { mutableStateOf(false) }
    var showBroadcastPicker by remember { mutableStateOf(false) }
    var showSleepTimerModal by remember { mutableStateOf(false) }
    var showTuningModal by remember { mutableStateOf(false) }
    var showExternalWarningDialog by remember { mutableStateOf(false) }
    var trackPickerMode by remember { mutableStateOf<TrackPickerMode?>(null) }
    var osdInteractionTick by remember { mutableIntStateOf(0) }
    var channelNumberBuffer by remember { mutableStateOf("") }
    var lastTapSeekLabel by remember { mutableStateOf<String?>(null) }
    var okPressArmed by remember { mutableStateOf(false) }
    var okLongPressFired by remember { mutableStateOf(false) }
    var gestureHudLabel by remember { mutableStateOf<String?>(null) }
    var gestureHudFraction by remember { mutableFloatStateOf(0f) }
    var gestureHudTick by remember { mutableIntStateOf(0) }
    var diagnosticsSnapshot by remember(sp.activeChannelId) { mutableStateOf<StreamDiagnosticsSnapshot?>(null) }

    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var liveBehindMs by remember { mutableLongStateOf(0L) }

    val surfaceFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val retryFocusRequester = remember { FocusRequester() }
    var feedbackOpen by remember { mutableStateOf(false) }
    if (feedbackOpen) com.dialbird.app.ui.settings.FeedbackDialog { feedbackOpen = false }
    val recoveryVisible = sp.errorMessage != null || sp.stallDetected
    var showRecord by remember(sp.activeChannelId) { mutableStateOf(false) }
    val activeRecordChannel = remember(state.allEnabledChannels, sp.activeChannelId) {
        state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
    }
    LaunchedEffect(activeRecordChannel) {
        if (activeRecordChannel == null && showRecord) showRecord = false
    }
    LaunchedEffect(sp.feedOptions.size) {
        if (sp.feedOptions.size <= 1 && showBroadcastPicker) showBroadcastPicker = false
    }
    if (showRecord && activeRecordChannel != null) {
        val program = EpgSelectionPolicy.selectCurrentAndNext(state.epgByChannelId[activeRecordChannel.channelId].orEmpty(),
            System.currentTimeMillis() / 1000L).first
        com.dialbird.app.ui.recording.RecordDialog(activeRecordChannel, program?.title ?: activeRecordChannel.title, program?.startEpochSec,
            program?.endEpochSec, activeTimeZone, viewModel) { showRecord = false }
    }
    val hasModalOpen = feedbackOpen || (showRecord && activeRecordChannel != null) || showMiniGuide ||
        (showBroadcastPicker && sp.feedOptions.size > 1) || trackPickerMode != null ||
        showSleepTimerModal || showTuningModal || showRecentStrip || showExternalWarningDialog ||
        state.activeReminderBanner != null
    val requestExternalPlayer = {
        if (viewModel.hasAcknowledgedExternalPlayerWarning()) {
            viewModel.openCurrentStreamInExternalPlayer(ctx)
        } else {
            showExternalWarningDialog = true
        }
    }
    val hasPreviousChannel = remember(state.recentChannelIds, sp.activeChannelId) {
        state.recentChannelIds.any { it != sp.activeChannelId }
    }

    LaunchedEffect(sp.activeChannelId, sp.title) {
        showOsd = true
        osdInteractionTick++
    }

    LaunchedEffect(player, sp.isLiveStream, state.liveTimeshiftSec) {
        while (true) {
            if (player != null) {
                positionMs = player.currentPosition.coerceAtLeast(0L)
                durationMs = player.duration.takeIf { it > 0L } ?: 0L
                liveBehindMs = if (sp.isLiveStream && state.liveTimeshiftSec > 0) {
                    viewModel.getLiveBehindOffsetMs()
                } else {
                    0L
                }
            }
            delay(500L)
        }
    }

    LaunchedEffect(showOsd, osdInteractionTick, hasModalOpen) {
        if (showOsd && !hasModalOpen) {
            delay(5_500L)
            showOsd = false
        }
    }

    LaunchedEffect(showOsd, hasModalOpen, recoveryVisible) {
        if (!hasModalOpen) {
            delay(40L)
            if (recoveryVisible) {
                runCatching { retryFocusRequester.requestFocus() }
            } else if (showOsd) {
                runCatching { playPauseFocusRequester.requestFocus() }
            } else {
                runCatching { surfaceFocusRequester.requestFocus() }
            }
        }
    }

    LaunchedEffect(channelNumberBuffer) {
        if (channelNumberBuffer.isNotEmpty()) {
            delay(1_400L)
            channelNumberBuffer.toIntOrNull()?.let { viewModel.jumpToChannelNumber(it) }
            channelNumberBuffer = ""
        }
    }

    LaunchedEffect(lastTapSeekLabel) {
        if (lastTapSeekLabel != null) {
            delay(900L)
            lastTapSeekLabel = null
        }
    }

    LaunchedEffect(gestureHudTick) {
        if (gestureHudLabel != null) {
            delay(1_200L)
            gestureHudLabel = null
        }
    }

    LaunchedEffect(state.showStatsForNerds, sp.activeChannelId, state.playerPoolRevision) {
        if (!state.showStatsForNerds) {
            diagnosticsSnapshot = null
            return@LaunchedEffect
        }
        while (true) {
            diagnosticsSnapshot = viewModel.captureCurrentDiagnostics(0)
            delay(1_000L)
        }
    }

    fun executeRemoteAction(action: RemoteKeyAction, defaultAction: RemoteKeyAction) {
        val effective = if (action == RemoteKeyAction.DEFAULT) defaultAction else action
        when (effective) {
            RemoteKeyAction.DEFAULT, RemoteKeyAction.NONE -> Unit
            RemoteKeyAction.MINI_GUIDE -> if (sp.isLiveStream) showMiniGuide = true
            RemoteKeyAction.RECENTS -> if (sp.isLiveStream) showRecentStrip = true
            RemoteKeyAction.AUDIO_CAPTIONS -> {
                viewModel.refreshTrackOptions(0)
                trackPickerMode = TrackPickerMode.AUDIO
            }
            RemoteKeyAction.START_OVER -> viewModel.startOverCurrentProgram()
            RemoteKeyAction.RECORD -> {
                if (sp.isLiveStream && activeRecordChannel != null) {
                    val active = state.recordings.firstOrNull {
                        it.channelId == sp.activeChannelId && it.status == com.dialbird.app.recording.Recording.ACTIVE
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
                osdInteractionTick++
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
            state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
            touchLocked -> { touchLocked = false; showOsd = true }
            feedbackOpen -> feedbackOpen = false
            showRecord -> showRecord = false
            showExternalWarningDialog -> showExternalWarningDialog = false
            trackPickerMode != null -> trackPickerMode = null
            showTuningModal -> showTuningModal = false
            showSleepTimerModal -> showSleepTimerModal = false
            showBroadcastPicker -> showBroadcastPicker = false
            showRecentStrip -> showRecentStrip = false
            showMiniGuide -> showMiniGuide = false
            showOsd -> showOsd = false
            else -> viewModel.closeSinglePlayer()
        }
    }

    BackHandler(enabled = !state.isInPictureInPictureMode) {
        handleBackOrEscape()
    }

    PlaybackFrame(
        state = state,
        player = player,
        onVideoBoundsChange = onVideoBoundsChange,
        onTabletopChanged = { tabletop -> if (tabletop) showOsd = true },
        showPicture = sp.errorMessage == null && slot?.renderedChannel?.value == sp.activeChannelId,
        showScrims = showOsd && !touchLocked && !hasModalOpen && !state.isInPictureInPictureMode,
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(surfaceFocusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (state.isInPictureInPictureMode || touchLocked || hasModalOpen) return@onPreviewKeyEvent false
                val native = ev.nativeKeyEvent
                val kc = native.keyCode
                if (kc == KeyEvent.KEYCODE_ESCAPE) {
                    if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                        handleBackOrEscape()
                    }
                    return@onPreviewKeyEvent true
                }
                if (kc == KeyEvent.KEYCODE_SPACE) {
                    if (native.action == KeyEvent.ACTION_UP) {
                        viewModel.togglePauseSinglePlayer()
                        showOsd = true
                    }
                    return@onPreviewKeyEvent true
                }

                if (native.action == KeyEvent.ACTION_DOWN) {
                    osdInteractionTick++

                    if (kc in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && !showMiniGuide) {
                        val digit = (kc - KeyEvent.KEYCODE_0).toString()
                        if (channelNumberBuffer.length < 4) {
                            channelNumberBuffer += digit
                        }
                        return@onPreviewKeyEvent true
                    }

                    when (kc) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            viewModel.togglePauseSinglePlayer()
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> {
                            viewModel.resumeSinglePlayerIfPaused()
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            viewModel.pauseSinglePlayerIfPlaying()
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            if (!sp.isLiveStream || state.liveTimeshiftSec > 0) {
                                viewModel.seekRelativeSinglePlayer(15_000L)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            if (!sp.isLiveStream || state.liveTimeshiftSec > 0) {
                                viewModel.seekRelativeSinglePlayer(-15_000L)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        KeyEvent.KEYCODE_CHANNEL_UP -> {
                            viewModel.zapChannel(1)
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                            viewModel.zapChannel(-1)
                            showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_CAPTIONS -> {
                            viewModel.refreshTrackOptions(0)
                            trackPickerMode = TrackPickerMode.CAPTIONS
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_GUIDE -> {
                            if (native.repeatCount == 0) {
                                if (sp.isLiveStream) {
                                    showMiniGuide = true
                                } else {
                                    viewModel.closeSinglePlayer()
                                    viewModel.selectSection(NavSection.TV_GUIDE)
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_TV -> {
                            if (native.repeatCount == 0) {
                                viewModel.closeSinglePlayer()
                                viewModel.selectSection(NavSection.TV_GUIDE)
                            }
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_PROG_RED -> {
                            if (native.repeatCount == 0) {
                                executeRemoteAction(state.remoteKeyBindings.red, RemoteKeyAction.RECORD)
                            }
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_PROG_GREEN -> {
                            if (native.repeatCount == 0) {
                                executeRemoteAction(state.remoteKeyBindings.green, RemoteKeyAction.AUDIO_CAPTIONS)
                            }
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_PROG_YELLOW -> {
                            if (native.repeatCount == 0) {
                                executeRemoteAction(state.remoteKeyBindings.yellow, RemoteKeyAction.MULTI_VIEW)
                            }
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_PROG_BLUE -> {
                            if (native.repeatCount == 0) {
                                executeRemoteAction(state.remoteKeyBindings.blue, RemoteKeyAction.STATS_FOR_NERDS)
                            }
                            return@onPreviewKeyEvent true
                        }
                    }

                    if (!hasModalOpen && !showOsd && !recoveryVisible) {
                        when (kc) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                viewModel.zapChannel(-1)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                viewModel.zapChannel(1)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                if (!sp.isLiveStream) {
                                    viewModel.seekRelativeSinglePlayer(-15_000L)
                                    lastTapSeekLabel = seekMinus15Label
                                    showOsd = true
                                } else if (isRtl) {
                                    showRecentStrip = true
                                } else {
                                    showMiniGuide = true
                                }
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (!sp.isLiveStream) {
                                    viewModel.seekRelativeSinglePlayer(15_000L)
                                    lastTapSeekLabel = seekPlus15Label
                                    showOsd = true
                                } else if (isRtl) {
                                    showMiniGuide = true
                                } else {
                                    showRecentStrip = true
                                }
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                if (native.repeatCount == 0) {
                                    okPressArmed = true
                                    okLongPressFired = false
                                    okLongPressJob?.cancel()
                                    okLongPressJob = scope.launch {
                                        delay(550L)
                                        if (okPressArmed && !okLongPressFired) {
                                            okLongPressFired = true
                                            okPressArmed = false
                                            executeRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                                        }
                                    }
                                } else if (okPressArmed && !okLongPressFired &&
                                    (native.isLongPress || native.repeatCount >= 4)
                                ) {
                                    okLongPressJob?.cancel()
                                    okLongPressJob = null
                                    okLongPressFired = true
                                    okPressArmed = false
                                    executeRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                                }
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU -> {
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                    }
                } else if (native.action == KeyEvent.ACTION_UP && isConfirmKey(kc)) {
                    okLongPressJob?.cancel()
                    okLongPressJob = null
                    if (!hasModalOpen && !showOsd && !recoveryVisible) {
                        val shouldToggleOsd = okPressArmed && !okLongPressFired && !native.isCanceled
                        okPressArmed = false
                        okLongPressFired = false
                        if (shouldToggleOsd) {
                            showOsd = true
                            osdInteractionTick++
                        }
                        return@onPreviewKeyEvent true
                    }
                    okPressArmed = false
                    okLongPressFired = false
                }
                false
            }
            .pointerInput(state.isInPictureInPictureMode, sp.isLiveStream, hasModalOpen, touchLocked) {
                if (state.isInPictureInPictureMode || touchLocked) return@pointerInput
                if (sp.isLiveStream) {
                    detectTapGestures(
                        onTap = {
                            when {
                                showRecentStrip -> showRecentStrip = false
                                showMiniGuide -> showMiniGuide = false
                                else -> {
                                    showOsd = !showOsd
                                    osdInteractionTick++
                                }
                            }
                        }
                    )
                } else {
                    detectTapGestures(
                        onTap = {
                            when {
                                showMiniGuide -> showMiniGuide = false
                                else -> {
                                    showOsd = !showOsd
                                    osdInteractionTick++
                                }
                            }
                        },
                        onDoubleTap = { offset ->
                            if (size.width > 0) {
                                if (offset.x < size.width * 0.4f) {
                                    viewModel.seekRelativeSinglePlayer(-15_000L)
                                    lastTapSeekLabel = seekMinus15Label
                                } else if (offset.x > size.width * 0.6f) {
                                    viewModel.seekRelativeSinglePlayer(15_000L)
                                    lastTapSeekLabel = seekPlus15Label
                                } else {
                                    viewModel.togglePauseSinglePlayer()
                                }
                                showOsd = true
                                osdInteractionTick++
                            }
                        },
                    )
                }
            }
            .pointerInput(state.isTvDevice, state.isInPictureInPictureMode, hasModalOpen, touchLocked) {
                if (state.isTvDevice || state.isInPictureInPictureMode || hasModalOpen || touchLocked) return@pointerInput
                var isBrightnessSide = true
                var dragFraction = 0.5f
                var maxVol = 15
                detectVerticalDragGestures(
                    onDragStart = { startOffset ->
                        isBrightnessSide = size.width > 0 && startOffset.x < size.width / 2f
                        if (isBrightnessSide) {
                            val winBri = activity?.window?.attributes?.screenBrightness ?: -1f
                            dragFraction = if (winBri >= 0f) {
                                winBri.coerceIn(0.02f, 1f)
                            } else {
                                val sys = runCatching {
                                    Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                                }.getOrDefault(128)
                                (sys / 255f).coerceIn(0.05f, 1f)
                            }
                        } else {
                            maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                            val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: (maxVol / 2)
                            dragFraction = (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
                        }
                    },
                    onVerticalDrag = { _, dragAmount ->
                        val span = (size.height * 0.65f).coerceAtLeast(120f)
                        val delta = -dragAmount / span
                        if (isBrightnessSide) {
                            dragFraction = (dragFraction + delta).coerceIn(0.02f, 1f)
                            activity?.window?.let { win ->
                                win.attributes = win.attributes.apply { screenBrightness = dragFraction }
                            }
                            gestureHudFraction = dragFraction
                            gestureHudLabel = AppLocaleContext.wrap(ctx).getString(R.string.player_brightness_hud, (dragFraction * 100f).roundToInt())
                            gestureHudTick++
                        } else {
                            dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                            val targetVol = (dragFraction * maxVol).roundToInt().coerceIn(0, maxVol)
                            runCatching {
                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            }
                            gestureHudFraction = dragFraction
                            gestureHudLabel = AppLocaleContext.wrap(ctx).getString(R.string.player_volume_hud, (dragFraction * 100f).roundToInt())
                            gestureHudTick++
                        }
                    },
                )
            },
    ) {

        SubtitleCueOverlay(
            cues = sp.activeCues,
            captionStyle = state.captionStyle,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 24.dp),
        )

        if (state.isInPictureInPictureMode) return@PlaybackFrame
        if (touchLocked) {
            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                PlexActionPill(stringResource(R.string.player_unlock_controls)) { touchLocked = false; showOsd = true }
            }
            return@PlaybackFrame
        }

        // Permanent Corner Clock (when enabled & OSD hidden)
        if (!showOsd && !hasModalOpen && state.showCornerClock) {
            var cornerClock by remember(activeTimeZone, state.use24HourTime, activeLocale) {
                mutableStateOf(formatEpochClock(System.currentTimeMillis() / 1000L, activeTimeZone, state.use24HourTime, activeLocale))
            }
            LaunchedEffect(activeTimeZone, state.use24HourTime, activeLocale) {
                while (true) {
                    cornerClock = formatEpochClock(System.currentTimeMillis() / 1000L, activeTimeZone, state.use24HourTime, activeLocale)
                    delay(15_000L)
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(18.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x9906070A))
                    .border(1.dp, PlexBorderSubtle, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(cornerClock, color = PlexWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Stats for Nerds translucent HUD (1s sampled, Western-digit tabular)
        if (state.showStatsForNerds && !hasModalOpen) {
            val diag = diagnosticsSnapshot
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(
                            start = if (state.isTvDevice) 14.dp else 12.dp,
                            top = if (showOsd) 120.dp else 16.dp,
                        )
                        .widthIn(max = 310.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xC8070B0A))
                        .border(1.dp, PlexBorderSubtle, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.player_stats_header),
                        color = PlexGold,
                        style = TabularTextStyle,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (diag == null) {
                        Text(stringResource(R.string.player_stats_sampling), color = PlexTextMuted, style = TabularTextStyle, fontSize = 11.sp)
                    } else {
                        val resStr = if (diag.videoWidth > 0 && diag.videoHeight > 0) "${diag.videoWidth}x${diag.videoHeight}" else "—"
                        val fpsStr = if (diag.frameRate > 1f) String.format(Locale.US, "%.2ffps", diag.frameRate) else "—"
                        val bitrateStr = if (diag.videoBitrateKbps > 0) " · ${diag.videoBitrateKbps} kbps" else ""
                        val vCodec = diag.videoCodec.ifBlank { diag.videoMime.substringAfter('/') }.ifBlank { "—" }
                        Text(
                            text = stringResource(R.string.player_stats_video_line, resStr, fpsStr, vCodec, bitrateStr),
                            color = PlexWhite,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val hdrFormat = diag.hdrFormat.ifBlank { "SDR" }
                        val isHdr = !hdrFormat.equals("SDR", ignoreCase = true)
                        Text(
                            text = stringResource(R.string.player_stats_hdr_line, hdrFormat),
                            color = if (isHdr) PlexAccentText else PlexTextMuted,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            fontWeight = if (isHdr) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val aCodec = diag.audioMime.substringAfter('/').ifBlank { "—" }
                        val aCh = if (diag.audioChannels > 0) "${diag.audioChannels}ch" else ""
                        val aRate = if (diag.audioSampleRateHz > 0) String.format(Locale.US, "%.1fkHz", diag.audioSampleRateHz / 1000f) else ""
                        Text(
                            text = listOf(stringResource(R.string.player_stats_audio_prefix, aCodec), aCh, aRate).filter { it.isNotBlank() }.joinToString(" · "),
                            color = PlexTextMuted,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val bufStr = String.format(Locale.US, "%.1fs", diag.bufferedDurationMs.coerceAtLeast(0L) / 1000f)
                        val spdStr = if (!diag.isLive) " · ${formatPlaybackSpeed(diag.playbackSpeed)}" else ""
                        Text(
                            text = stringResource(R.string.player_stats_buffer_line, bufStr, diag.droppedFrames, diag.decoderMode, spdStr),
                            color = PlexTextSubtle,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Handheld Brightness / Volume swipe gesture HUD (1.2s auto-hide)
        gestureHudLabel?.let { hudText ->
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 24.dp)
                        .width(180.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xDC08090C))
                        .border(1.dp, PlexGold, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(hudText, color = PlexWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x44FFFFFF)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(gestureHudFraction.coerceIn(0f, 1f))
                                .background(PlexGold),
                        )
                    }
                }
            }
        }

        // Spin-delay (250 ms) prevents jarring 1-frame buffering flashes on fast channel zaps.
        var showBufferingPill by remember(sp.activeChannelId) { mutableStateOf(false) }
        LaunchedEffect(sp.activeChannelId, sp.isBuffering, sp.isPaused) {
            if (sp.isBuffering && !sp.isPaused) {
                delay(250L)
                showBufferingPill = true
            } else {
                showBufferingPill = false
            }
        }
        // Error / Buffering / Stall Recovery Card
        if (sp.errorMessage != null || sp.stallDetected) {
            val isRecordingHandoff = sp.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
            val allowExternal = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED
            LaunchedEffect(sp.errorMessage, sp.stallDetected) { com.dialbird.app.ui.settings.FeedbackEvents.record(com.dialbird.app.ui.settings.FeedbackEvents.Event.PLAYER_RECOVERY) }
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 520.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xEE0D1017))
                    .border(1.5.dp, if (sp.errorMessage != null) PlexRose else PlexGold, RoundedCornerShape(14.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = sp.errorMessage ?: stringResource(R.string.player_stall_prompt),
                    color = PlexWhite,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isRecordingHandoff) {
                        PlexActionPill(stringResource(R.string.player_view_recordings), selected = true, accentTint = PlexGold, focusRequester = retryFocusRequester) {
                            viewModel.closeSinglePlayer()
                            viewModel.selectSection(NavSection.RECORDINGS)
                        }
                    }
                    PlexActionPill(stringResource(R.string.player_retry_now), selected = true, accentTint = PlexGold,
                        focusRequester = retryFocusRequester.takeUnless { isRecordingHandoff }) {
                        viewModel.retryCurrentStream(forceSoftwareDecoder = false)
                    }
                    if (sp.isLiveStream && sp.feedOptions.size > 1) {
                        PlexActionPill(stringResource(R.string.player_next_backup_feed), selected = true, accentTint = PlexLiveGreen) {
                            viewModel.tryNextBackupFeed()
                        }
                    }
                    PlexActionPill(stringResource(R.string.common_options)) { showTuningModal = true }
                    PlexActionPill(stringResource(R.string.common_send_feedback)) { feedbackOpen = true }
                    if (allowExternal) {
                        PlexActionPill(stringResource(R.string.player_external_player)) {
                            requestExternalPlayer()
                        }
                    }
                }
            }
        } else if (showBufferingPill && sp.isBuffering && !sp.isPaused) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xCC08090C))
                    .border(1.dp, PlexBorderSubtle, RoundedCornerShape(10.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                Text(stringResource(R.string.player_buffering_stream), color = PlexGold, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
        } else if (lastTapSeekLabel != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xD908090C))
                    .border(1.dp, PlexGold, RoundedCornerShape(10.dp))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text(lastTapSeekLabel.orEmpty(), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Numeric channel entry banner on top right
        if (channelNumberBuffer.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xE808090C))
                    .border(2.dp, PlexGold, RoundedCornerShape(10.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(stringResource(R.string.player_channel_entry_banner, channelNumberBuffer), color = PlexGold, style = com.dialbird.app.ui.theme.TabularTextStyle, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            }
        }

        // 2-Column Translucent Mini-Guide Drawer
        if (showMiniGuide) {
            val navChannels = remember(state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
                if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
                else state.visibleChannels.filterNot { it.channelId in state.unhealthyChannelIds }
            }
            PlayerTwoColumnMiniGuide(
                allChannels = navChannels,
                favoriteIds = state.favoriteChannelIds,
                buckets = state.buckets,
                activeChannelId = sp.activeChannelId,
                epgByChannelId = state.epgByChannelId,
                epgSummaryEpochSec = state.epgSummaryEpochSec,
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                onSelectChannel = { ch ->
                    showMiniGuide = false
                    viewModel.openChannelInSinglePlayer(ch)
                },
                onDismiss = { showMiniGuide = false },
            )
        }

        // Recent History Quick Strip
        if (showRecentStrip) {
            val recChannels = remember(state.recentChannelIds, state.allEnabledChannels, state.channelPrefs) {
                val byId = state.allEnabledChannels
                    .filter { state.channelPrefs[it.channelId]?.hidden != true }
                    .associateBy { it.channelId }
                state.recentChannelIds.mapNotNull { byId[it] }.take(12)
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xEE08090C))
                    .border(1.dp, PlexBorderSubtle)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.player_recent_channels), color = PlexGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    PlexActionPill(stringResource(R.string.common_close)) { showRecentStrip = false }
                }
                if (recChannels.isEmpty()) {
                    Text(stringResource(R.string.player_recent_empty), color = PlexTextMuted, fontSize = 13.sp)
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(recChannels, key = { "recp_${it.channelId}" }) { ch ->
                            PlexDoubleRingCard(
                                onClick = {
                                    showRecentStrip = false
                                    viewModel.openChannelInSinglePlayer(ch)
                                }
                            ) {
                                Row(
                                    modifier = Modifier.widthIn(min = 170.dp, max = 230.dp).padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ChannelBadgeOrLogo(ch, size = 32.dp)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(ch.title, color = PlexWhite, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(DialbirdStringMappers.localizedBucketLabel(ch.bucket), color = PlexTextSubtle, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Top & Bottom OSD Controls
        if (showOsd && !showMiniGuide && !showRecentStrip) {
            val isFavorite = sp.activeChannelId in state.favoriteChannelIds
            val activeChannel = remember(sp.activeChannelId, state.allEnabledChannels) {
                state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
            }
            var nowClock by remember(activeTimeZone, state.use24HourTime, activeLocale) {
                mutableStateOf(formatEpochMsInZone(System.currentTimeMillis(), activeTimeZone, state.use24HourTime, activeLocale))
            }
            var osdNowSec by remember(state.epgSummaryEpochSec) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
            LaunchedEffect(activeTimeZone, state.use24HourTime, state.epgSummaryEpochSec, activeLocale) {
                while (true) {
                    val now = System.currentTimeMillis()
                    osdNowSec = now / 1000L
                    nowClock = formatEpochMsInZone(now, activeTimeZone, state.use24HourTime, activeLocale)
                    delay(10_000L)
                }
            }

            // Live-ticking current/next EPG metadata
            val activeEpgProgs = state.epgByChannelId[sp.activeChannelId].orEmpty()
            val (liveProg, nextProg) = remember(activeEpgProgs, osdNowSec) {
                EpgSelectionPolicy.selectCurrentAndNext(activeEpgProgs, osdNowSec)
            }
            val displaySub = if (sp.isLiveStream) {
                liveProg?.title?.ifBlank { sp.subtitle } ?: sp.subtitle
            } else {
                sp.subtitle
            }
            val canStartOver = sp.canStartOverCurrentProgram || (
                sp.isLiveStream &&
                    activeChannel != null &&
                    activeChannel.hasCatchup &&
                    liveProg != null &&
                    StreamUrlResolver.isCatchupAvailable(activeChannel, liveProg, osdNowSec) &&
                    !(state.parent.restricted && state.parent.lockReplays)
                )

            // Top gradient header
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            when {
                                sp.isReplayPlayback -> PlexMetadataTag(stringResource(R.string.common_replay), PlexGold)
                                sp.isCatchupPlayback -> PlexMetadataTag(stringResource(R.string.common_catchup), PlexLiveGreen)
                                liveBehindMs >= 4_000L -> PlexMetadataTag(
                                    "-${LocaleFormatters.formatDuration(liveBehindMs, isRtl = isRtl)}",
                                    PlexGold,
                                )
                                else -> PlexMetadataTag(stringResource(R.string.common_live), PlexLiveGreen)
                            }
                            if (sp.isLiveStream && liveBehindMs >= 4_000L) {
                                PlexActionPill(
                                    label = stringResource(R.string.player_jump_to_live),
                                    selected = true,
                                    accentTint = PlexLiveGreen,
                                    onClick = {
                                        osdInteractionTick++
                                        viewModel.jumpToLiveEdgeSinglePlayer()
                                    },
                                )
                            }
                            if (sp.decodedWidth > 0 && sp.decodedHeight > 0) {
                                val resText = buildString {
                                    append("${sp.decodedHeight}p")
                                    if (sp.decodedFpsFloat > 1f) {
                                        val fmt = if (sp.decodedFpsFloat % 1f < 0.08f) {
                                            "${sp.decodedFpsFloat.roundToInt()}fps"
                                        } else {
                                            String.format(Locale.US, "%.2ffps", sp.decodedFpsFloat)
                                        }
                                        append(" · ").append(fmt)
                                    }
                                }
                                Text(resText, color = PlexWhite, style = TabularTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                            if (!sp.isLiveStream && abs(sp.playbackSpeed - 1.0f) >= 0.02f) {
                                PlexMetadataTag(formatPlaybackSpeed(sp.playbackSpeed), PlexGold)
                            }
                            if (canStartOver) {
                                PlexActionPill(
                                    label = stringResource(R.string.player_start_over),
                                    accentTint = PlexGold,
                                    onClick = {
                                        osdInteractionTick++
                                        viewModel.startOverCurrentProgram()
                                    },
                                )
                            }
                            sp.sleepTimerRemainingSec?.let { secLeft ->
                                PlexMetadataTag(stringResource(R.string.player_sleep_badge, secLeft / 60 + 1), PlexGold)
                            }
                        }
                        Text(
                            text = sp.title,
                            color = PlexWhite,
                            fontSize = if (state.isTvDevice) 24.sp else 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (displaySub.isNotBlank()) {
                            Text(
                                text = displaySub,
                                color = PlexTextMuted,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (sp.isLiveStream && liveProg != null && liveProg.endEpochSec > liveProg.startEpochSec) {
                            val frac = ((osdNowSec - liveProg.startEpochSec).toFloat() /
                                (liveProg.endEpochSec - liveProg.startEpochSec).toFloat()).coerceIn(0f, 1f)
                            Spacer(Modifier.height(2.dp))
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.45f)
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(Color(0x33FFFFFF)),
                                ) {
                                    Box(modifier = Modifier.fillMaxWidth(frac).fillMaxHeight().background(PlexGold))
                                }
                            }
                            if (sp.isLiveStream && nextProg != null) {
                                Text(
                                    text = stringResource(R.string.player_up_next, formatEpochClock(nextProg.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale), nextProg.title),
                                    color = PlexTextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (nowClock.isNotBlank() && (state.isTvDevice || state.showCornerClock)) {
                            Text(nowClock, color = PlexTextMuted, style = TabularTextStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (!state.isTvDevice) {
                            PlexActionPill(stringResource(R.string.common_close), accentTint = PlexRose) {
                                viewModel.closeSinglePlayer()
                            }
                        }
                    }
                }
            }

            // Bottom gradient control bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = if (state.isTvDevice) 12.dp else 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!sp.isLiveStream && durationMs > 0L) {
                    val fraction = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color(0x44FFFFFF)),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(fraction)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(PlexGold),
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = LocaleFormatters.formatDuration(positionMs, isRtl = isRtl),
                                    color = PlexTextMuted,
                                    style = TabularTextStyle,
                                    fontSize = 11.sp,
                                )
                                Text(
                                    text = LocaleFormatters.formatDuration(durationMs, isRtl = isRtl),
                                    color = PlexTextMuted,
                                    style = TabularTextStyle,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayPausePill(
                        isPaused = sp.isPaused,
                        focusRequester = playPauseFocusRequester,
                        onClick = {
                            osdInteractionTick++
                            viewModel.togglePauseSinglePlayer()
                        },
                    )

                    if (state.canReturnToMultiView) {
                        PlexActionPill(
                            label = stringResource(R.string.player_back_to_multiview),
                            selected = true,
                            accentTint = PlexGold,
                        ) {
                            osdInteractionTick++
                            viewModel.returnToMultiView()
                        }
                    }

                    if (!sp.isLiveStream) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                PlexActionPill(label = seekMinus15Label) {
                                    osdInteractionTick++
                                    viewModel.seekRelativeSinglePlayer(-15_000L)
                                }
                                PlexActionPill(label = seekPlus15Label) {
                                    osdInteractionTick++
                                    viewModel.seekRelativeSinglePlayer(15_000L)
                                }
                            }
                        }
                    } else {
                        if (state.liveTimeshiftSec > 0) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    PlexActionPill(label = seekMinus15Label) {
                                        osdInteractionTick++
                                        viewModel.seekRelativeSinglePlayer(-15_000L)
                                    }
                                    PlexActionPill(label = seekPlus15Label) {
                                        osdInteractionTick++
                                        viewModel.seekRelativeSinglePlayer(15_000L)
                                    }
                                }
                            }
                        }
                        PlexActionPill(label = stringResource(R.string.player_ch_down)) {
                            osdInteractionTick++
                            viewModel.zapChannel(-1)
                        }
                        PlexActionPill(label = stringResource(R.string.player_ch_up)) {
                            osdInteractionTick++
                            viewModel.zapChannel(1)
                        }
                        PlexActionPill(label = stringResource(R.string.nav_guide_short)) {
                            osdInteractionTick++
                            showMiniGuide = true
                        }
                        PlexActionPill(label = stringResource(R.string.player_recents)) {
                            osdInteractionTick++
                            showRecentStrip = true
                        }
                        if (hasPreviousChannel) {
                            PlexActionPill(label = stringResource(R.string.player_last_ch)) {
                                osdInteractionTick++
                                viewModel.recallLastChannel()
                            }
                        }
                    }

                    if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                        val active = state.recordings.firstOrNull { it.channelId == sp.activeChannelId &&
                            it.status == com.dialbird.app.recording.Recording.ACTIVE }
                        PlexActionPill(stringResource(if (active == null) R.string.player_record else R.string.player_stop_recording)) {
                            osdInteractionTick++
                            if (active == null) showRecord = true else viewModel.stopRecording(active)
                        }
                        PlexFavoritePill(
                            isFavorite = isFavorite,
                            onClick = {
                                osdInteractionTick++
                                viewModel.toggleFavorite(sp.activeChannelId, sp.title)
                            },
                        )
                    }

                    if (sp.feedOptions.size > 1) {
                        PlexActionPill(
                            label = stringResource(R.string.sports_action_broadcasts_count, sp.feedOptions.size),
                            selected = true,
                            accentTint = PlexGold,
                        ) {
                            osdInteractionTick++
                            showBroadcastPicker = true
                        }
                    }

                    PlexActionPill(label = stringResource(R.string.player_audio)) {
                        osdInteractionTick++
                        viewModel.refreshTrackOptions(0)
                        trackPickerMode = TrackPickerMode.AUDIO
                    }

                    PlexActionPill(label = stringResource(R.string.player_captions)) {
                        osdInteractionTick++
                        viewModel.refreshTrackOptions(0)
                        trackPickerMode = TrackPickerMode.CAPTIONS
                    }

                    PlexActionPill(stringResource(R.string.common_options)) {
                        osdInteractionTick++
                        showTuningModal = true
                    }

                    if (!state.isTvDevice) {
                        PlexActionPill(stringResource(R.string.player_rotate), onClick = onRotatePlayback)
                        PlexActionPill(stringResource(R.string.player_lock_controls)) { touchLocked = true; showOsd = false }
                    }
                    if (state.isPipAvailable) {
                        PlexActionPill(label = stringResource(R.string.player_pip), accentTint = PlexLiveGreen, selected = true) {
                            onEnterPip()
                        }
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
            TrackSelectionDialog(
                mode = mode,
                tracks = tracks,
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
                remainingSec = sp.sleepTimerRemainingSec,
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
            PlayerQuickOptionsDialog(
                audioOffsetMs = effectiveAudioOffsetMs,
                decoderOverride = effectiveDecoder,
                isLive = sp.isLiveStream,
                playbackSpeed = sp.playbackSpeed,
                captionStyle = state.captionStyle,
                statsForNerdsEnabled = state.showStatsForNerds,
                allowExternalPlayer = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED,
                aspectLabel = stringResource(sp.aspectMode.labelRes),
                sleepMinutes = sp.sleepTimerRemainingSec?.let { (it + 59) / 60 },
                onCycleAspect = viewModel::cycleAspectMode,
                onSleep = { showTuningModal = false; showSleepTimerModal = true },
                onToggleStats = viewModel::toggleStatsForNerds,
                onSelectSpeed = viewModel::setPlaybackSpeed,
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

        if (showExternalWarningDialog) {
            ExternalPlayerWarningDialog(
                onCancel = { showExternalWarningDialog = false },
                onContinue = {
                    showExternalWarningDialog = false
                    viewModel.acknowledgeExternalPlayerWarning()
                    viewModel.openCurrentStreamInExternalPlayer(ctx)
                },
            )
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlaybackFrame(
    state: MainUiState,
    player: ExoPlayer?,
    onVideoBoundsChange: (Rect?) -> Unit,
    showPicture: Boolean,
    showScrims: Boolean,
    modifier: Modifier = Modifier,
    onTabletopChanged: (Boolean) -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    val sp = state.singlePlayer
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val layoutFlow = remember(activity) { activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } }
    val layoutInfo = layoutFlow?.collectAsState(initial = null)?.value
    val horizontalHalfFold = layoutInfo?.displayFeatures
        ?.filterIsInstance<FoldingFeature>()
        ?.firstOrNull {
            it.state == FoldingFeature.State.HALF_OPENED &&
                it.orientation == FoldingFeature.Orientation.HORIZONTAL
        }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val density = LocalDensity.current
        val windowHeightPx = with(density) { maxHeight.roundToPx() }
        val tabletop = horizontalHalfFold?.let { fold ->
            PlayQualityPolicies.computeTabletopSplitPx(
                windowHeightPx = windowHeightPx,
                hingeTopPx = fold.bounds.top,
                hingeBottomPx = fold.bounds.bottom,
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
                Box(Modifier.fillMaxWidth().height(videoHeightDp).background(Color.Black)) {
                    HardwareVideoSurface(
                        player = player,
                        aspectMode = sp.aspectMode,
                        videoWidth = sp.decodedWidth,
                        videoHeight = sp.decodedHeight,
                        displayAspectRatio = sp.displayAspectRatio,
                        modifier = Modifier.fillMaxSize(),
                        onVideoBoundsChange = onVideoBoundsChange,
                    )
                    if (!showPicture) Box(Modifier.matchParentSize().background(Color.Black))
                }
                if (hingeHeightDp > 0.dp) {
                    Spacer(Modifier.fillMaxWidth().height(hingeHeightDp))
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(Color(0xFF07090B))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    content = content,
                )
            }
        } else {
            HardwareVideoSurface(
                player = player,
                aspectMode = sp.aspectMode,
                videoWidth = sp.decodedWidth,
                videoHeight = sp.decodedHeight,
                displayAspectRatio = sp.displayAspectRatio,
                modifier = Modifier.fillMaxSize(),
                onVideoBoundsChange = onVideoBoundsChange,
            )
            if (!showPicture) Box(Modifier.matchParentSize().background(Color.Black))
            if (showScrims) {
                val shade = remember {
                    Brush.verticalGradient(
                        0f to Color(0xEE080A0E), 0.24f to Color(0xD0080A0E), 0.42f to Color.Transparent,
                        0.63f to Color.Transparent, 0.85f to Color(0xD0080A0E), 1f to Color(0xF4080A0E),
                    )
                }
                Box(Modifier.matchParentSize().background(shade))
            }
            val safeControls = when {
                state.isInPictureInPictureMode -> Modifier
                state.isTvDevice -> Modifier.padding(horizontal = maxWidth * 0.05f, vertical = maxHeight * 0.05f)
                else -> Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
            }
            Box(safeControls.then(modifier), content = content)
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
    var armed by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .focusRequester(focusRequester)
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) PlexWhite else PlexGold)
            .border(if (focused) 2.dp else 1.dp, if (focused) PlexWhite else PlexGold, RoundedCornerShape(8.dp))
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) armed = false
            }
            .onKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                if (!isConfirmKey(native.keyCode)) return@onKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) armed = true
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        if (armed) {
                            armed = false
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            .clickable { onClick() }
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPaused) {
            PlexPlayGlyph(tint = PlexInk, size = 14.dp)
            Text(stringResource(R.string.common_play), color = PlexInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        } else {
            PlexPauseGlyph(tint = PlexInk, size = 14.dp)
            Text(stringResource(R.string.common_pause), color = PlexInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PlayerTwoColumnMiniGuide(
    allChannels: List<ChannelEntity>,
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
    val drawerWidth = if (narrowDrawer) maxWidth else (maxWidth * 0.64f).coerceIn(400.dp, 620.dp)
    val activeBucket = remember(allChannels, activeChannelId) {
        allChannels.firstOrNull { it.channelId == activeChannelId }?.bucket
    }
    var selectedGroup by remember { mutableStateOf<String?>(activeBucket) }
    val groupChannels = remember(allChannels, favoriteIds, selectedGroup) {
        when (selectedGroup) {
            "__FAVS__" -> allChannels.filter { it.channelId in favoriteIds }
            null -> allChannels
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
    val nowSec = rememberEpgNowBucketSec(epgSummaryEpochSec)

    fun LazyListScope.groupFilters() {
        item { PlexActionPill(stringResource(R.string.guide_all_count, allChannels.size), selected = selectedGroup == null) { selectedGroup = null } }
        item { PlexActionPill(stringResource(R.string.guide_favorites_count, favoriteIds.size), selected = selectedGroup == "__FAVS__") { selectedGroup = "__FAVS__" } }
        items(buckets, key = { "mg_g_$it" }) { bucket ->
            PlexActionPill(DialbirdStringMappers.localizedBucketLabel(bucket), selected = selectedGroup == bucket) { selectedGroup = bucket }
        }
    }

    LaunchedEffect(activeIdx, groupChannels.size, selectedGroup) {
        if (groupChannels.isNotEmpty()) {
            listState.scrollToItem(activeIdx)
        }
        delay(35L)
        if (groupChannels.isNotEmpty()) focusReq.requestFocus() else closeFocus.requestFocus()
    }

    Column(
        modifier = Modifier.width(drawerWidth).fillMaxHeight()
            .background(Color(0xF008090C))
            .border(1.dp, PlexBorderSubtle)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.player_mini_guide), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            PlexActionPill(label = stringResource(R.string.common_close), focusRequester = closeFocus, onClick = onDismiss)
        }
        if (narrowDrawer) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { groupFilters() }
        }

        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!narrowDrawer) {
                LazyColumn(modifier = Modifier.width(136.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) { groupFilters() }
            }

            // Right Channels Column
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (groupChannels.isEmpty()) item { Text(stringResource(R.string.guide_no_group_channels_title), color = PlexTextMuted, fontSize = 14.sp) }
                itemsIndexed(groupChannels, key = { _, ch -> "mg_${ch.channelId}" }) { idx, ch ->
                    val isCurrent = ch.channelId == activeChannelId
                    val currentProg = remember(ch.channelId, nowSec, epgByChannelId) {
                        EpgSelectionPolicy.selectCurrentAndNext(epgByChannelId[ch.channelId].orEmpty(), nowSec).first
                    }
                    PlexDoubleRingCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (idx == activeIdx) it.focusRequester(focusReq) else it },
                        onClick = { onSelectChannel(ch) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            ChannelBadgeOrLogo(ch, size = 34.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (ch.channelNumber != null) {
                                        Text("${ch.channelNumber}", color = PlexGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(
                                        text = ch.title,
                                        color = if (isCurrent) PlexLiveGreen else PlexWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val sub = if (currentProg != null) {
                                    "${formatEpochClock(currentProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} · ${currentProg.title}"
                                } else {
                                    if (ch.bucket.isNotBlank()) DialbirdStringMappers.localizedBucketLabel(ch.bucket)
                                    else stringResource(R.string.bucket_live_tv)
                                }
                                Text(
                                    text = sub,
                                    color = PlexTextSubtle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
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
    remainingSec: Int?,
    onSelectMinutes: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.player_sleep_timer), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
            }
            remainingSec?.let {
                Text(stringResource(R.string.player_sleep_auto_stop, it / 60, it % 60), color = PlexGold, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PlexActionPill(stringResource(R.string.common_off), selected = remainingSec == null) { onSelectMinutes(null) }
                listOf(15, 30, 45, 60, 90, 120).forEach { m ->
                    PlexActionPill(stringResource(R.string.common_minutes_label, m), accentTint = PlexGold) { onSelectMinutes(m) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerQuickOptionsDialog(
    audioOffsetMs: Int,
    decoderOverride: VideoDecoderMode,
    isLive: Boolean,
    playbackSpeed: Float,
    captionStyle: CaptionStylePrefs,
    statsForNerdsEnabled: Boolean,
    allowExternalPlayer: Boolean,
    aspectLabel: String,
    sleepMinutes: Int?,
    onCycleAspect: () -> Unit,
    onSleep: () -> Unit,
    onToggleStats: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onUpdateCaptionStyle: (CaptionStylePrefs) -> Unit,
    onAdjustAudioSync: (Int) -> Unit,
    onSwitchDecoder: (VideoDecoderMode) -> Unit,
    onTryBackupFeed: () -> Unit,
    onOpenExternal: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.player_playback_options), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlexActionPill(stringResource(R.string.player_aspect_pill, aspectLabel), onClick = onCycleAspect)
                    PlexActionPill(
                        sleepMinutes?.let { stringResource(R.string.player_sleep_pill_active, it) }
                            ?: stringResource(R.string.player_sleep_timer_lower),
                        onClick = onSleep,
                    )
                    PlexActionPill(
                        label = stringResource(if (statsForNerdsEnabled) R.string.player_stats_on else R.string.player_stats_for_nerds),
                        selected = statsForNerdsEnabled,
                        accentTint = PlexGold,
                        onClick = onToggleStats,
                    )
                }
                if (!isLive) {
                    Text(stringResource(R.string.player_playback_speed_label, formatPlaybackSpeed(playbackSpeed)), color = PlexTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speed ->
                            PlexActionPill(
                                label = formatPlaybackSpeed(speed),
                                selected = abs(playbackSpeed - speed) < 0.02f,
                                accentTint = PlexGold,
                            ) { onSelectSpeed(speed) }
                        }
                    }
                }
                Text(stringResource(R.string.player_audio_sync_label, audioOffsetMs), color = PlexTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(-200, -100, -50, 0, 50, 100, 200).forEach { v ->
                        val lbl = if (v > 0) stringResource(R.string.common_ms_plus_short, v) else stringResource(R.string.common_ms_short, v)
                        PlexActionPill(lbl, selected = audioOffsetMs == v, accentTint = PlexGold) { onAdjustAudioSync(v) }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.player_caption_style_pct, captionStyle.textScalePercent), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(75, 100, 125, 150, 200).forEach { pct ->
                        PlexActionPill(stringResource(R.string.common_percent_value, pct), selected = captionStyle.textScalePercent == pct, accentTint = PlexGold) {
                            onUpdateCaptionStyle(captionStyle.copy(textScalePercent = pct))
                        }
                    }
                }
                Text(stringResource(R.string.player_caption_bg_pct, captionStyle.bgAlphaPercent), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0, 40, 70, 100).forEach { alpha ->
                        val lbl = if (alpha == 0) stringResource(R.string.common_off) else stringResource(R.string.common_percent_value, alpha)
                        PlexActionPill(lbl, selected = captionStyle.bgAlphaPercent == alpha, accentTint = PlexGold) {
                            onUpdateCaptionStyle(captionStyle.copy(bgAlphaPercent = alpha))
                        }
                    }
                }
                Text(stringResource(R.string.player_caption_edge_offset), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to R.string.caption_edge_none, 1 to R.string.caption_edge_outline, 2 to R.string.caption_edge_shadow).forEach { (edge, lblRes) ->
                        PlexActionPill(stringResource(lblRes), selected = captionStyle.edgeType == edge, accentTint = PlexGold) {
                            onUpdateCaptionStyle(captionStyle.copy(edgeType = edge))
                        }
                    }
                    listOf(
                        0L to stringResource(R.string.common_ms_short, 0),
                        500L to stringResource(R.string.caption_offset_plus_half_s),
                        1000L to stringResource(R.string.caption_offset_plus_1s),
                        2000L to stringResource(R.string.caption_offset_plus_2s),
                    ).forEach { (ms, lbl) ->
                        PlexActionPill(lbl, selected = captionStyle.offsetMs == ms, accentTint = PlexLiveGreen) {
                            onUpdateCaptionStyle(captionStyle.copy(offsetMs = ms))
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.player_video_decoder), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlexActionPill(stringResource(VideoDecoderMode.HARDWARE.labelRes), selected = decoderOverride == VideoDecoderMode.HARDWARE) {
                        onSwitchDecoder(VideoDecoderMode.HARDWARE)
                    }
                    PlexActionPill(stringResource(VideoDecoderMode.SOFTWARE.labelRes), selected = decoderOverride == VideoDecoderMode.SOFTWARE) {
                        onSwitchDecoder(VideoDecoderMode.SOFTWARE)
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isLive) {
                    PlexActionPill(stringResource(R.string.player_try_backup_feed), selected = true, accentTint = PlexLiveGreen, onClick = onTryBackupFeed)
                }
                if (allowExternalPlayer) {
                    PlexActionPill(stringResource(R.string.guide_ctx_open_external), selected = true, accentTint = PlexGold, onClick = onOpenExternal)
                }
            }
        }
    }
}

@Composable
private fun TrackSelectionDialog(
    mode: TrackPickerMode,
    tracks: List<MediaTrackOption>,
    onSelect: (MediaTrackOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(mode) {
        delay(32L)
        runCatching { firstFocus.requestFocus() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .widthIn(max = 460.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(PlexCardSurface)
                .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(12.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(if (mode == TrackPickerMode.AUDIO) R.string.player_audio_tracks else R.string.player_captions_subtitles),
                    color = PlexWhite,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                PlexActionPill(label = stringResource(R.string.common_close), onClick = onDismiss)
            }
            if (mode == TrackPickerMode.CAPTIONS) {
                val noneSelected = tracks.none { it.isSelected }
                PlexDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                    onClick = { onSelect(null) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.player_captions_off_disable), color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        if (noneSelected) PlexMetadataTag(stringResource(R.string.common_active), PlexLiveGreen)
                    }
                }
            }
            if (tracks.isEmpty()) {
                Text(
                    text = stringResource(if (mode == TrackPickerMode.AUDIO) R.string.player_only_default_audio else R.string.player_no_subtitles),
                    color = PlexTextMuted,
                    fontSize = 13.sp,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height(240.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(tracks, key = { idx, t -> "${t.groupIndex}_${t.trackIndex}_$idx" }) { idx, opt ->
                        PlexDoubleRingCard(
                            modifier = Modifier.fillMaxWidth().let {
                                if (mode == TrackPickerMode.AUDIO && idx == 0) it.focusRequester(firstFocus) else it
                            },
                            onClick = { onSelect(opt) },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(opt.label, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                if (opt.isSelected) PlexMetadataTag(stringResource(R.string.common_active), PlexLiveGreen)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatPlaybackSpeed(speed: Float): String = when {
    abs(speed - 0.75f) < 0.02f -> "0.75x"
    abs(speed - 1.0f) < 0.02f -> "1.0x"
    abs(speed - 1.25f) < 0.02f -> "1.25x"
    abs(speed - 1.5f) < 0.02f -> "1.5x"
    abs(speed - 2.0f) < 0.02f -> "2.0x"
    else -> String.format(Locale.US, "%.2fx", speed)
}
