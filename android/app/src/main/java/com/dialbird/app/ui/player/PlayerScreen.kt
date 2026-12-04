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
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.CaptioningManager
import android.view.WindowManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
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
import com.dialbird.app.data.config.CaptionStylePresets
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
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ExternalPlayerWarningDialog
import com.dialbird.app.ui.theme.HybridTvOledPalette
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleRadius
import com.dialbird.app.ui.theme.HybridTvPlaybackCapsuleWidth
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdMetadataTag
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
// UI-P2-03: Softened ITU-R BT.2408 HDR-safe graphics white (> 13:1 on dark scrims without HDR clipping).
private val DialbirdWhite = Color(0xFFE6E3DA)

private val DialbirdInk = Color(0xFF101815)

private val DialbirdTextMuted = Color(0xFFE2E7DD)

private val DialbirdTextSubtle = Color(0xFFCED6C9)

private val DialbirdGold = Color(0xFF8ADDFC)

private val ClubhouseFocus = Color(0xFFB1E9FC)

private val DialbirdAccentText = Color(0xFF8ADDFC)

private val DialbirdLiveGreen = Color(0xFF91D7A1)

private val DialbirdRose = Color(0xFFFF9D8D)

private val DialbirdBorderSubtle = Color(0x7790A18D)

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
private val PlayerClockPillShape = RoundedCornerShape(8.dp)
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

@Stable
private class PlayerProgressState {
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var liveBehindMs by mutableLongStateOf(0L)
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun ClippedTileVideoSurface(
    player: ExoPlayer?,
    useSurfaceView: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (useSurfaceView) {
        val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
        DisposableEffect(player) {
            val sv = surfaceRef.value
            if (sv != null && player != null) {
                player.setVideoSurfaceView(sv)
            }
            onDispose {
                val view = surfaceRef.value
                if (view != null) {
                    player?.clearVideoSurfaceView(view)
                }
            }
        }
        AndroidView(
            modifier = modifier.clipToBounds(),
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
                }
            },
            onRelease = { view ->
                player?.clearVideoSurfaceView(view)
                if (surfaceRef.value === view) {
                    surfaceRef.value = null
                }
            },
        )
        return
    }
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
    paintBackdrop: Boolean = true,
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
            .then(if (paintBackdrop) Modifier.background(Color.Black) else Modifier)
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
    isHdr: Boolean = false,
    resetKey: Any? = null,
) {
    val context = LocalContext.current
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val followSystem = remember(normalizedStyle) { PlayQualityPolicies.shouldFollowSystemCaptions(normalizedStyle) }
    val systemCaptioning = remember(context) { context.getSystemService(CaptioningManager::class.java) }
    val activeSystemCaptioning = systemCaptioning?.takeIf { followSystem && it.isEnabled }
    val compatStyle = remember(normalizedStyle, activeSystemCaptioning, isHdr) {
        if (activeSystemCaptioning != null) {
            CaptionStyleCompat.createFromCaptionStyle(activeSystemCaptioning.userStyle)
        } else {
            val bgAlpha = ((normalizedStyle.bgAlphaPercent * 255) / 100).coerceIn(0, 255)
            val bgColor = AndroidColor.argb(bgAlpha, 0, 0, 0)
            val edgeType = when (normalizedStyle.edgeType) {
                0 -> CaptionStyleCompat.EDGE_TYPE_NONE
                2 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
                else -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            }
            val rawColor = normalizedStyle.textColorArgb
            val fgColor = if (isHdr) {
                AndroidColor.argb(
                    (AndroidColor.alpha(rawColor) * 0.88f).roundToInt(),
                    (AndroidColor.red(rawColor) * 0.78f).roundToInt(),
                    (AndroidColor.green(rawColor) * 0.78f).roundToInt(),
                    (AndroidColor.blue(rawColor) * 0.78f).roundToInt(),
                )
            } else {
                rawColor
            }
            CaptionStyleCompat(
                fgColor,
                bgColor,
                AndroidColor.TRANSPARENT,
                edgeType,
                AndroidColor.BLACK,
                null,
            )
        }
    }
    val textSizeFraction = if (activeSystemCaptioning != null) {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * activeSystemCaptioning.fontScale.coerceIn(0.5f, 2.5f)
    } else {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (normalizedStyle.textScalePercent / 100f)
    }
    // UI-P1-11: Positive offsets delay cue presentation here; negative offsets are applied early
    // inside IptvPlayerPool's CaptionLeadOffsetTextRenderer before cue emission.
    val delayMs = CaptionStylePresets.cueOverlayDelayMs(normalizedStyle.offsetMs)
    var displayedCues by remember(delayMs, resetKey) {
        mutableStateOf(if (delayMs > 0L) emptyList() else cues)
    }
    val cueQueue = remember(delayMs, resetKey) {
        Channel<Pair<Long, List<Cue>>>(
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
            cueQueue.trySend((SystemClock.elapsedRealtime() + delayMs) to cues)
        }
    }
    LaunchedEffect(cueQueue, delayMs) {
        if (delayMs <= 0L) return@LaunchedEffect
        for ((dueAtMs, pendingCues) in cueQueue) {
            val waitMs = dueAtMs - SystemClock.elapsedRealtime()
            if (waitMs > 0L) delay(waitMs)
            displayedCues = pendingCues
        }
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
    val playbackPalette = if (state.isTvDevice) HybridTvOledPalette else com.dialbird.app.ui.theme.BroadcastOledDarkPalette
    CompositionLocalProvider(
        com.dialbird.app.ui.theme.LocalDialbirdColors provides playbackPalette,
        com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides true,
    ) {
    val sp = state.singlePlayer
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val audioManager = remember(ctx) { ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val accessibilityManager = remember(ctx) { ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager }
    val flags = remember { PlayerInteractionFlags() }
    val gestureHud = remember { PlayerGestureHudState() }
    val initialWindowBrightness = remember(activity) {
        activity?.window?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }
    var isTabletopMode by remember { mutableStateOf(false) }
    val recentFirstFocus = remember { FocusRequester() }
    val recentCloseFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val multiviewUnavailableToast = stringResource(R.string.err_multiview_unavailable)
    val feedOfflineToast = stringResource(R.string.sports_feed_offline_toast)
    val seekMinus15Label = stringResource(R.string.player_seek_minus_15s)
    val seekPlus15Label = stringResource(R.string.player_seek_plus_15s)
    val scope = rememberCoroutineScope()
    val showCastPicker = com.dialbird.app.LocalShowCastPicker.current
    val canForceOrientation = LocalCanForceOrientation.current
    val localizedCtx = remember(ctx, activeLocale) { AppLocaleContext.wrap(ctx) }
    val haptics = LocalHapticFeedback.current
    val isCasting = !state.isTvDevice && state.cast.isConnected

    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateWithLifecycle()
    val slot = remember(playerPoolRevision, sp.activeChannelId) { viewModel.playerPool.getSlot(0) }
    val player = slot?.player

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
    DisposableEffect(activity) {
        onDispose {
            flags.okLongPressJob?.cancel()
            flags.okLongPressJob = null
            onVideoBoundsChange(null)
            if (flags.brightnessAdjustedByGesture) {
                activity?.window?.let { win ->
                    win.attributes = win.attributes.apply { screenBrightness = initialWindowBrightness }
                }
            }
        }
    }
    var showMiniGuide by remember { mutableStateOf(false) }
    var showRecentStrip by remember { mutableStateOf(false) }
    var showBroadcastPicker by remember { mutableStateOf(false) }
    var showSleepTimerModal by remember { mutableStateOf(false) }
    var showTuningModal by remember { mutableStateOf(false) }
    var showExternalWarningDialog by remember { mutableStateOf(false) }
    var trackPickerMode by remember { mutableStateOf<TrackPickerMode?>(null) }
    val osdKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpOsdTimer() { osdKeepAlive.trySend(Unit) }
    var channelNumberBuffer by remember { mutableStateOf("") }
    var lastTapSeekLabel by remember { mutableStateOf<String?>(null) }
    val progressState = remember(sp.activeChannelId) { PlayerProgressState() }

    val surfaceFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val retryFocusRequester = remember { FocusRequester() }
    val unlockFocusRequester = remember { FocusRequester() }
    var feedbackOpen by remember { mutableStateOf(false) }
    if (feedbackOpen) com.dialbird.app.ui.settings.FeedbackDialog { feedbackOpen = false }
    val recoveryVisible = sp.errorMessage != null || sp.stallDetected
    val effectiveRecoveryVisible = recoveryVisible && !touchLocked
    var showRecord by remember(sp.activeChannelId) { mutableStateOf(false) }
    val activeChannel = remember(state.allEnabledChannels, sp.activeChannelId) {
        state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
    }
    LaunchedEffect(activeChannel) {
        if (activeChannel == null && showRecord) showRecord = false
    }
    LaunchedEffect(sp.feedOptions.size) {
        if (sp.feedOptions.size <= 1 && showBroadcastPicker) showBroadcastPicker = false
    }
    if (showRecord && activeChannel != null) {
        val recordNowSec = remember(activeChannel.channelId) { System.currentTimeMillis() / 1000L }
        val program = EpgSelectionPolicy.selectCurrentAndNext(
            state.epgByChannelId[activeChannel.channelId].orEmpty(),
            recordNowSec,
        ).first
        com.dialbird.app.ui.recording.RecordDialog(activeChannel, program?.title ?: activeChannel.title, program?.startEpochSec,
            program?.endEpochSec, activeTimeZone, viewModel) { showRecord = false }
    }
    val hasDialogModalOpen = feedbackOpen || (showRecord && activeChannel != null) ||
        (showBroadcastPicker && sp.feedOptions.size > 1) || trackPickerMode != null ||
        showSleepTimerModal || showTuningModal || showExternalWarningDialog
    val hasModalOpen = hasDialogModalOpen || showMiniGuide || showRecentStrip ||
        state.activeReminderBanner != null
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
            viewModel.openCurrentStreamInExternalPlayer(ctx)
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
            showExternalWarningDialog = false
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
            showExternalWarningDialog = false
            showRecord = false
        }
    }

    LaunchedEffect(sp.activeChannelId, sp.title) {
        showOsd = true
        bumpOsdTimer()
    }

    val needsProgressPolling = (showOsd || isTabletopMode) && (!sp.isLiveStream || state.liveTimeshiftSec > 0 || sp.isPaused)
    LaunchedEffect(player, sp.isLiveStream, sp.isPaused, state.liveTimeshiftSec, needsProgressPolling) {
        if (!needsProgressPolling) {
            if (sp.isLiveStream && state.liveTimeshiftSec == 0 && !sp.isPaused) {
                progressState.liveBehindMs = 0L
            }
            return@LaunchedEffect
        }
        while (true) {
            if (player != null) {
                progressState.positionMs = player.currentPosition.coerceAtLeast(0L)
                progressState.durationMs = player.duration.takeIf { it > 0L } ?: 0L
                progressState.liveBehindMs = if (sp.isLiveStream && (state.liveTimeshiftSec > 0 || sp.isPaused)) {
                    viewModel.getLiveBehindOffsetMs()
                } else {
                    0L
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

    LaunchedEffect(showOsd, hasModalOpen, isTabletopMode) {
        if (showOsd && !hasModalOpen && !isTabletopMode) {
            val timeoutMs = accessibilityManager?.getRecommendedTimeoutMillis(
                5_500,
                AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT,
            )?.toLong()?.coerceAtLeast(5_500L) ?: 5_500L
            while (true) {
                val signal = withTimeoutOrNull(timeoutMs) { osdKeepAlive.receive() }
                if (signal == null) {
                    showOsd = false
                    break
                }
            }
        }
    }

    LaunchedEffect(localOsdInteractive, hasModalOpen, effectiveRecoveryVisible, touchLocked, unlockButtonVisible) {
        if (!hasModalOpen) {
            delay(40L)
            if (touchLocked) {
                if (unlockButtonVisible) {
                    runCatching { unlockFocusRequester.requestFocus() }
                } else {
                    runCatching { surfaceFocusRequester.requestFocus() }
                }
            } else if (effectiveRecoveryVisible) {
                runCatching { retryFocusRequester.requestFocus() }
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
            RemoteKeyAction.RECENTS -> if (sp.isLiveStream) showRecentStrip = true
            RemoteKeyAction.AUDIO_CAPTIONS, RemoteKeyAction.AUDIO_TRACK -> {
                viewModel.refreshTrackOptions(0)
                trackPickerMode = TrackPickerMode.AUDIO
            }
            RemoteKeyAction.SUBTITLE_TRACK -> {
                viewModel.refreshTrackOptions(0)
                trackPickerMode = TrackPickerMode.CAPTIONS
            }
            RemoteKeyAction.START_OVER -> viewModel.startOverCurrentProgram()
            RemoteKeyAction.RECORD -> {
                if (sp.isLiveStream && activeChannel != null) {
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
            state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
            sp.upNextCountdownSec > 0 -> viewModel.cancelUpNextCountdown()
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
            !isCasting && showOsd -> showOsd = false
            else -> viewModel.closeSinglePlayer()
        }
    }

    BackHandler(enabled = !state.isInPictureInPictureMode) {
        handleBackOrEscape()
    }

    val unlockControlsLabel = stringResource(R.string.player_unlock_controls)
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
        player = player,
        isCasting = isCasting,
        onVideoBoundsChange = onVideoBoundsChange,
        onTabletopChanged = { tabletop ->
            isTabletopMode = tabletop
            if (tabletop) showOsd = true
        },
        showPicture = !isCasting && sp.errorMessage == null && slot?.renderedChannel?.value == sp.activeChannelId,
        showScrims = !isCasting && showOsd && !touchLocked && !hasModalOpen && !state.isInPictureInPictureMode,
        modifier = Modifier
            .fillMaxSize()
            .then(touchLockSemantics)
            .focusRequester(surfaceFocusRequester)
            .focusable((touchLocked && !unlockButtonVisible) || (!touchLocked && !localOsdInteractive && !hasModalOpen && !effectiveRecoveryVisible))
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                val kc = native.keyCode
                // Any fresh confirm key press clears a stale long-press suppression flag.
                if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0 && isConfirmKey(kc)) {
                    flags.consumeNextConfirmUp = false
                }
                // Consume orphan confirm key-up after OK long-press so it never triggers a newly focused pill/modal (U-P4)
                if (native.action == KeyEvent.ACTION_UP && isConfirmKey(kc) && flags.consumeNextConfirmUp) {
                    flags.consumeNextConfirmUp = false
                    flags.okPressArmed = false
                    flags.okLongPressFired = false
                    return@onPreviewKeyEvent true
                }
                if (state.isInPictureInPictureMode) return@onPreviewKeyEvent false
                if (touchLocked) {
                    if (kc == KeyEvent.KEYCODE_ESCAPE) {
                        if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                            handleBackOrEscape()
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN ||
                        kc == KeyEvent.KEYCODE_VOLUME_MUTE || kc == KeyEvent.KEYCODE_BACK
                    ) {
                        return@onPreviewKeyEvent false
                    }
                    if (isConfirmKey(kc)) {
                        if (!unlockButtonVisible) {
                            if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                                revealTouchUnlockButton()
                                flags.touchUnlockArmed = false
                            }
                            return@onPreviewKeyEvent true
                        }
                        when (native.action) {
                            KeyEvent.ACTION_DOWN -> {
                                if (native.repeatCount == 0) flags.touchUnlockArmed = true
                            }
                            KeyEvent.ACTION_UP -> {
                                val unlock = flags.touchUnlockArmed && !native.isCanceled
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
                    if ((showMiniGuide || showRecentStrip) && kc == KeyEvent.KEYCODE_ESCAPE) {
                        if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                            handleBackOrEscape()
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (kc == KeyEvent.KEYCODE_GUIDE || kc == KeyEvent.KEYCODE_TV || kc == KeyEvent.KEYCODE_SEARCH) {
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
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
                    bumpOsdTimer()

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
                            if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
                                viewModel.seekRelativeSinglePlayer(15_000L)
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            if (!sp.isLiveStream || (state.liveTimeshiftSec > 0 && sp.isSeekable)) {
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

                    if (!hasModalOpen && !recoveryVisible && !showUpNextCard && (!showOsd || osdOpenedByZap)) {
                        when (kc) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                osdOpenedByZap = true
                                showOsd = true
                                viewModel.zapChannel(1)
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                osdOpenedByZap = true
                                showOsd = true
                                viewModel.zapChannel(-1)
                                return@onPreviewKeyEvent true
                            }
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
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
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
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
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                if (osdOpenedByZap) {
                                    osdOpenedByZap = false
                                    return@onPreviewKeyEvent true
                                }
                                if (native.repeatCount == 0) {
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
                                    (native.isLongPress || native.repeatCount >= 4)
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
                            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU -> {
                                showOsd = true
                                return@onPreviewKeyEvent true
                            }
                        }
                    }
                } else if (native.action == KeyEvent.ACTION_UP && isConfirmKey(kc)) {
                    flags.okLongPressJob?.cancel()
                    flags.okLongPressJob = null
                    if (!hasModalOpen && !showOsd && !recoveryVisible && !showUpNextCard) {
                        val shouldToggleOsd = flags.okPressArmed && !flags.okLongPressFired && !native.isCanceled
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
                        }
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
                                } else if (offset.x > size.width * 0.6f) {
                                    viewModel.seekRelativeSinglePlayer(15_000L)
                                    lastTapSeekLabel = seekPlus15Label
                                } else {
                                    viewModel.togglePauseSinglePlayer()
                                }
                                showOsd = true
                                bumpOsdTimer()
                            }
                        },
                    )
                }
            }
            .pointerInput(state.isTvDevice, state.isInPictureInPictureMode, isCasting, hasModalOpen, touchLocked) {
                if (state.isTvDevice || state.isInPictureInPictureMode || isCasting || hasModalOpen || touchLocked) return@pointerInput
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
                            flags.brightnessAdjustedByGesture = true
                            activity?.window?.let { win ->
                                win.attributes = win.attributes.apply { screenBrightness = dragFraction }
                            }
                            gestureHud.show(
                                localizedCtx.getString(R.string.player_brightness_hud, (dragFraction * 100f).roundToInt()),
                                dragFraction,
                            )
                        } else {
                            dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                            val targetVol = (dragFraction * maxVol).roundToInt().coerceIn(0, maxVol)
                            runCatching {
                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            }
                            gestureHud.show(
                                localizedCtx.getString(R.string.player_volume_hud, (dragFraction * 100f).roundToInt()),
                                dragFraction,
                            )
                        }
                    },
                )
            },
        videoOverlays = {
            var playerFormatIsHdr by remember(player, sp.activeChannelId) {
                mutableStateOf(isVideoFormatHdr(player?.videoFormat))
            }
            DisposableEffect(player, sp.activeChannelId) {
                playerFormatIsHdr = isVideoFormatHdr(player?.videoFormat)
                val p = player ?: return@DisposableEffect onDispose { }
                val listener = object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        if (events.containsAny(
                                Player.EVENT_TRACKS_CHANGED,
                                Player.EVENT_VIDEO_SIZE_CHANGED,
                                Player.EVENT_RENDERED_FIRST_FRAME,
                                Player.EVENT_MEDIA_ITEM_TRANSITION,
                                Player.EVENT_PLAYBACK_STATE_CHANGED,
                            )
                        ) {
                            playerFormatIsHdr = isVideoFormatHdr(p.videoFormat)
                        }
                    }
                }
                p.addListener(listener)
                onDispose { p.removeListener(listener) }
            }
            val overlayDensity = LocalDensity.current
            val measuredBottomOsdDp = with(overlayDensity) { bottomOsdHeightPx.toDp() }
            val subBottomInset = if (!isCasting && showOsd && !touchLocked && !state.isInPictureInPictureMode && !isTabletopMode) {
                maxOf(88.dp, measuredBottomOsdDp + 8.dp)
            } else {
                0.dp
            }
            LiveSubtitleOverlayHost(
                viewModel = viewModel,
                captionStyle = state.captionStyle,
                isHdr = playerFormatIsHdr,
                resetKey = sp.activeChannelId,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 32.dp, end = 32.dp, top = 24.dp, bottom = 24.dp + subBottomInset),
            )

            if (!state.isInPictureInPictureMode) {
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

                // Stats for Nerds translucent HUD (isolated leaf so 1s polling never recomposes PlayerScreen)
                if (!touchLocked && state.showStatsForNerds && !hasModalOpen) {
                    val statsAlignment = if (!isTabletopMode && showOsd) Alignment.CenterStart else Alignment.TopStart
                    StatsForNerdsOverlay(
                        viewModel = viewModel,
                        activeChannelId = sp.activeChannelId,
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
                val measuredTopOsdDp = with(overlayDensity) { topOsdHeightPx.toDp() }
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
                                .border(1.dp, DialbirdLiveGreen, PlayerHudCardShape)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (alert.leagueLabel.isNotBlank()) {
                                Text(
                                    text = alert.leagueLabel,
                                    color = DialbirdLiveGreen,
                                    style = TabularTextStyle,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = alert.headline,
                                color = DialbirdWhite,
                                style = TabularTextStyle,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (alert.detail.isNotBlank()) {
                                Text(
                                    text = alert.detail,
                                    color = DialbirdTextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                LaunchedEffect(showUpNextCard) {
                    if (showUpNextCard) {
                        delay(40L)
                        runCatching { upNextPlayFocus.requestFocus() }
                    }
                }
                PlayerUpNextCountdownCard(
                    visible = showUpNextCard,
                    isCatchup = sp.upNextIsCatchup,
                    countdownSec = sp.upNextCountdownSec,
                    nextTitle = sp.nextEpisodeTitle.ifBlank { sp.title },
                    playNowFocus = upNextPlayFocus,
                    onPlayNow = viewModel::confirmUpNextNow,
                    onCancel = viewModel::cancelUpNextCountdown,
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
                var showBufferingPill by remember(sp.activeChannelId) { mutableStateOf(false) }
                LaunchedEffect(sp.activeChannelId, sp.isBuffering, sp.isPaused) {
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
                    val allowExternal = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && !state.parent.restricted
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
                    val reasonText = when (recoveryHint) {
                        com.dialbird.app.player.PlaybackRecoveryHint.DECODER -> stringResource(R.string.player_recovery_reason_decoder)
                        com.dialbird.app.player.PlaybackRecoveryHint.AUTH_HTTP_403 -> stringResource(R.string.player_recovery_reason_http_403)
                        com.dialbird.app.player.PlaybackRecoveryHint.AUTH -> stringResource(R.string.player_recovery_reason_auth)
                        com.dialbird.app.player.PlaybackRecoveryHint.NOT_FOUND -> stringResource(R.string.player_recovery_reason_not_found)
                        com.dialbird.app.player.PlaybackRecoveryHint.RATE_LIMIT -> stringResource(R.string.player_recovery_reason_rate_limit)
                        com.dialbird.app.player.PlaybackRecoveryHint.SERVER -> stringResource(R.string.player_recovery_reason_server)
                        com.dialbird.app.player.PlaybackRecoveryHint.NETWORK -> stringResource(R.string.player_recovery_reason_network)
                        com.dialbird.app.player.PlaybackRecoveryHint.TRANSPORT_BLOCKED -> stringResource(R.string.player_recovery_reason_transport)
                        com.dialbird.app.player.PlaybackRecoveryHint.NONE -> null
                    }
                    LaunchedEffect(sp.errorMessage, sp.stallDetected) { com.dialbird.app.ui.settings.FeedbackEvents.record(com.dialbird.app.ui.settings.FeedbackEvents.Event.PLAYER_RECOVERY) }
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .widthIn(max = 520.dp)
                            .clip(PlayerRecoveryCardShape)
                            .background(Color(0xF00B100E))
                            .border(1.5.dp, if (sp.errorMessage != null) DialbirdRose else DialbirdGold, PlayerRecoveryCardShape)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = sp.errorMessage ?: stringResource(R.string.player_stall_prompt),
                            color = DialbirdWhite,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        if (reasonText != null && sp.errorMessage != null) {
                            Text(
                                text = reasonText,
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isRecordingHandoff) {
                                DialbirdActionPill(stringResource(R.string.player_view_recordings), selected = true, accentTint = DialbirdGold, focusRequester = retryFocusRequester) {
                                    viewModel.closeSinglePlayer()
                                    viewModel.selectSection(NavSection.RECORDINGS)
                                }
                            }
                            DialbirdActionPill(stringResource(R.string.player_retry_now), selected = true, accentTint = DialbirdGold,
                                focusRequester = retryFocusRequester.takeUnless { isRecordingHandoff }) {
                                viewModel.retryCurrentStream(forceSoftwareDecoder = false)
                            }
                            if (offerSwDecode) {
                                DialbirdActionPill(
                                    label = stringResource(R.string.player_try_software_decoding),
                                    selected = true,
                                    accentTint = DialbirdLiveGreen,
                                ) {
                                    viewModel.retryCurrentStream(forceSoftwareDecoder = true)
                                }
                            }
                            if (sp.isLiveStream && sp.feedOptions.size > 1) {
                                DialbirdActionPill(stringResource(R.string.player_next_backup_feed), selected = true, accentTint = DialbirdLiveGreen) {
                                    viewModel.tryNextBackupFeed()
                                }
                            }
                            DialbirdActionPill(stringResource(R.string.common_options)) { showTuningModal = true }
                            DialbirdActionPill(stringResource(R.string.player_copy_playback_details)) {
                                viewModel.copyPlaybackDetails(ctx)
                            }
                            DialbirdActionPill(stringResource(R.string.common_send_feedback)) { feedbackOpen = true }
                            if (allowExternal) {
                                DialbirdActionPill(stringResource(R.string.player_external_player)) {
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
                            .border(1.dp, DialbirdBorderSubtle, PlayerHudCardShape)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PlayerBufferingArc(tint = DialbirdGold)
                        Text(stringResource(R.string.player_buffering_stream), color = DialbirdGold, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                } else if (lastTapSeekLabel != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(PlayerHudCardShape)
                            .background(Color(0xE0070C0A))
                            .border(1.dp, DialbirdGold, PlayerHudCardShape)
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        Text(lastTapSeekLabel.orEmpty(), color = DialbirdWhite, style = TabularTextStyle, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
                            .border(2.dp, DialbirdGold, PlayerHudCardShape)
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Text(stringResource(R.string.player_channel_entry_banner, channelNumberBuffer), color = DialbirdGold, style = TabularTextStyle, fontSize = 26.sp, fontWeight = FontWeight.Bold)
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
                        label = stringResource(R.string.player_unlock_controls),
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
                    .border(1.dp, DialbirdBorderSubtle, PlayerRecentSheetShape)
                    .onPreviewKeyEvent { ev ->
                        val native = ev.nativeKeyEvent
                        if (native.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                            if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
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
                    Text(stringResource(R.string.player_recent_channels), color = DialbirdGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    DialbirdActionPill(stringResource(R.string.common_close), focusRequester = recentCloseFocus) { showRecentStrip = false }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(PlayerDividerHairline))
                if (recChannels.isEmpty()) {
                    Text(stringResource(R.string.player_recent_empty), color = DialbirdTextMuted, fontSize = 13.sp)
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
                                                    DialbirdPlayGlyph(tint = DialbirdLiveGreen, size = 10.dp)
                                                }
                                                Text(
                                                    text = ch.title,
                                                    color = if (isActiveRec) DialbirdLiveGreen else DialbirdWhite,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Text(
                                                text = currentRecProg?.title?.ifBlank { null }
                                                    ?: DialbirdStringMappers.localizedBucketLabel(ch.bucket),
                                                color = DialbirdTextSubtle,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    currentRecProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                        val barFill = DialbirdGold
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
        if (isCasting && !showMiniGuide && !showRecentStrip) {
            com.dialbird.app.cast.CastRemotePlayerOverlay(
                castState = state.cast,
                progressFlow = viewModel.castProgress,
                channelTitle = sp.title,
                channelSubtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                logoUrl = activeChannel?.logoUrl.orEmpty(),
                isLive = sp.isLiveStream,
                hasFeedOptions = sp.feedOptions.size > 1,
                feedOptionsCount = sp.feedOptions.size,
                onOpenRoutePicker = { showCastPicker?.invoke() },
                onTogglePlayPause = { viewModel.toggleCastPlayPause() },
                onSeekRelative = { delta -> viewModel.seekCastRelative(delta) },
                onSeekTo = { targetMs -> viewModel.seekCastTo(targetMs) },
                onAdjustVolume = { delta -> viewModel.adjustCastVolume(delta) },
                onSetVolume = { vol -> viewModel.setCastVolume(vol) },
                onToggleMute = { viewModel.toggleCastMute() },
                onZapChannel = { delta -> viewModel.zapChannel(delta) },
                onOpenMiniGuide = { showMiniGuide = true },
                onOpenRecents = { showRecentStrip = true },
                onOpenBroadcastPicker = { showBroadcastPicker = true },
                onOpenSleepTimer = { showSleepTimerModal = true },
                onPlayLocally = { viewModel.playCastTargetLocally() },
                onDisconnect = { viewModel.disconnectCast() },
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
                                        stringResource(R.string.common_seconds_short, state.liveTimeshiftSec)
                                    } else {
                                        stringResource(R.string.common_minutes_short, state.liveTimeshiftSec / 60)
                                    }
                                    DialbirdMetadataTag(stringResource(R.string.player_buffer_badge, bufLabel), DialbirdAccentText)
                                }
                                val liveVerifiedBadge = remember(sp.decodedWidth, sp.decodedHeight, sp.decodedFps, player?.videoFormat, sp.activeChannelId, state.verifiedStreamStats) {
                                    if (sp.decodedWidth > 0 && sp.decodedHeight > 0) {
                                        VerifiedStreamStatsStore.formatBadge(
                                            VerifiedStreamStats(
                                                width = sp.decodedWidth,
                                                height = sp.decodedHeight,
                                                fps = sp.decodedFps,
                                                hdrFormat = videoFormatHdrLabel(player?.videoFormat),
                                                titleHash = 0,
                                                observedAtMs = 0L,
                                            )
                                        )
                                    } else {
                                        state.verifiedStreamStats[sp.activeChannelId]
                                            ?.let(VerifiedStreamStatsStore::formatBadge)
                                    }
                                }
                                if (!liveVerifiedBadge.isNullOrBlank()) {
                                    DialbirdMetadataTag(liveVerifiedBadge, DialbirdLiveGreen)
                                }
                                if (!sp.isLiveStream && abs(sp.playbackSpeed - 1.0f) >= 0.02f) {
                                    DialbirdMetadataTag(formatPlaybackSpeed(sp.playbackSpeed), DialbirdAccentText)
                                }
                                SleepTimerBadgeHost(viewModel = viewModel)
                            }
                            Text(
                                text = sp.title,
                                color = DialbirdWhite,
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
                        if (!state.isTvDevice && state.cast.isSupported && showCastPicker != null) {
                            com.dialbird.app.cast.DialbirdCastButton(
                                castState = state.cast,
                                onClick = {
                                    bumpOsdTimer()
                                    showCastPicker()
                                },
                            )
                        }
                        if (!state.isTvDevice) {
                            DialbirdActionPill(stringResource(R.string.common_close), accentTint = DialbirdRose) {
                                viewModel.closeSinglePlayer()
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
                                .border(1.dp, DialbirdBorderSubtle, PlayerCapsuleShape).padding(10.dp)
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
                    activeChannelId = sp.activeChannelId,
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
                            replaysLocked = state.parent.restricted && state.parent.lockReplays,
                            onStartOver = {
                                bumpOsdTimer()
                                viewModel.startOverCurrentProgram()
                            },
                        )

                        if (state.canReturnToMultiView) {
                            DialbirdActionPill(
                                label = stringResource(R.string.player_back_to_multiview),
                                selected = true,
                                accentTint = DialbirdGold,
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
                                label = stringResource(R.string.nav_guide_short),
                                focusRequester = osdMiniGuideFocus,
                            ) {
                                bumpOsdTimer()
                                flags.lastOsdFocusTarget = osdMiniGuideFocus
                                showMiniGuide = true
                            }
                        }

                        if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                            val active = state.recordings.firstOrNull { it.channelId == sp.activeChannelId &&
                                it.status == com.dialbird.app.recording.Recording.ACTIVE }
                            DialbirdActionPill(
                                label = stringResource(if (active == null) R.string.player_record else R.string.player_stop_recording),
                                selected = active != null,
                                accentTint = DialbirdRose,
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
                                    stringResource(R.string.sports_action_broadcasts_count, sp.feedOptions.size)
                                } else {
                                    stringResource(R.string.player_quality_feeds_count, sp.feedOptions.size)
                                },
                                selected = true,
                                accentTint = DialbirdGold,
                                focusRequester = osdBroadcastsFocus,
                            ) {
                                bumpOsdTimer()
                                flags.lastOsdFocusTarget = osdBroadcastsFocus
                                showBroadcastPicker = true
                            }
                        }

                        if (sp.hasNextEpisode) {
                            DialbirdActionPill(
                                label = stringResource(if (sp.upNextIsCatchup) R.string.player_next_program else R.string.vod_next_episode),
                                selected = true,
                                accentTint = DialbirdLiveGreen,
                            ) {
                                bumpOsdTimer()
                                viewModel.playNextEpisode()
                            }
                        }

                        if (sp.isJellyfinPlayback) {
                            val jfPreset = com.dialbird.app.data.config.JellyfinQualityPreset.fromBitrateBps(state.jellyfin.maxStreamingBitrateBps)
                            val nextJfPreset = com.dialbird.app.data.config.JellyfinQualityPreset.entries[
                                (jfPreset.ordinal + 1) % com.dialbird.app.data.config.JellyfinQualityPreset.entries.size
                            ]
                            DialbirdActionPill(
                                label = stringResource(
                                    R.string.jellyfin_quality_pill,
                                    com.dialbird.app.ui.vod.jellyfinPresetLabel(jfPreset),
                                ),
                                selected = jfPreset != com.dialbird.app.data.config.JellyfinQualityPreset.AUTO_DIRECT,
                                accentTint = DialbirdGold,
                            ) {
                                bumpOsdTimer()
                                viewModel.setJellyfinMaxBitrateBps(nextJfPreset.maxBitrateBps)
                            }
                        }

                        DialbirdActionPill(
                            label = stringResource(R.string.player_audio),
                            focusRequester = osdAudioFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdAudioFocus
                            viewModel.refreshTrackOptions(0)
                            trackPickerMode = TrackPickerMode.AUDIO
                        }

                        DialbirdActionPill(
                            label = stringResource(R.string.player_captions),
                            focusRequester = osdCaptionsFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdCaptionsFocus
                            viewModel.refreshTrackOptions(0)
                            trackPickerMode = TrackPickerMode.CAPTIONS
                        }

                        DialbirdActionPill(
                            label = stringResource(R.string.common_options),
                            focusRequester = osdOptionsFocus,
                        ) {
                            bumpOsdTimer()
                            flags.lastOsdFocusTarget = osdOptionsFocus
                            showTuningModal = true
                        }

                        if (!state.isTvDevice) {
                            // UI-P1-13: Only expose Rotate when orientation changes are actually supported.
                            if (canForceOrientation) {
                                DialbirdActionPill(stringResource(R.string.player_rotate), onClick = onRotatePlayback)
                            }
                            DialbirdActionPill(stringResource(R.string.player_lock_controls)) { touchLocked = true; showOsd = false }
                        }
                        if (state.isPipAvailable) {
                            DialbirdActionPill(label = stringResource(R.string.player_pip), accentTint = DialbirdLiveGreen, selected = true) {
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
                    viewModel.setCaptionStyle(state.captionStyle.copy(offsetMs = nextOffsetMs).normalized())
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
            PlayerQuickOptionsDialog(
                viewModel = viewModel,
                audioOffsetMs = effectiveAudioOffsetMs,
                decoderOverride = effectiveDecoder,
                broadcastLoudnessMode = state.broadcastLoudnessMode,
                passthroughActive = effectiveAudioMode == AudioOutputMode.HDMI_PASSTHROUGH,
                isLive = sp.isLiveStream,
                hasPreviousChannel = hasPreviousChannel,
                playbackSpeed = sp.playbackSpeed,
                captionStyle = state.captionStyle,
                statsForNerdsEnabled = state.showStatsForNerds,
                allowExternalPlayer = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && !state.parent.restricted,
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
                onSelectSpeed = viewModel::setPlaybackSpeed,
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
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlaybackFrame(
    state: MainUiState,
    player: ExoPlayer?,
    isCasting: Boolean = false,
    onVideoBoundsChange: (Rect?) -> Unit,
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
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val layoutFlow = remember(activity) { activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } }
    val layoutInfo = layoutFlow?.collectAsStateWithLifecycle(initialValue = null)?.value
    val horizontalHalfFold = layoutInfo?.displayFeatures
        ?.filterIsInstance<FoldingFeature>()
        ?.firstOrNull {
            it.state == FoldingFeature.State.HALF_OPENED &&
                it.orientation == FoldingFeature.Orientation.HORIZONTAL
        }

    BoxWithConstraints(Modifier.fillMaxSize()) {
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
                // UI-P0-05: Video overlays (captions, buffering, error recovery, clock, stats) stay over the top video pane.
                Box(Modifier.fillMaxWidth().height(videoHeightDp)) {
                    HardwareVideoSurface(
                        player = player,
                        aspectMode = sp.aspectMode,
                        videoWidth = sp.decodedWidth,
                        videoHeight = sp.decodedHeight,
                        displayAspectRatio = sp.displayAspectRatio,
                        paintBackdrop = false,
                        modifier = Modifier.fillMaxSize(),
                        onVideoBoundsChange = onVideoBoundsChange,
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
            HardwareVideoSurface(
                player = player,
                aspectMode = sp.aspectMode,
                videoWidth = sp.decodedWidth,
                videoHeight = sp.decodedHeight,
                displayAspectRatio = sp.displayAspectRatio,
                paintBackdrop = false,
                modifier = Modifier.fillMaxSize(),
                onVideoBoundsChange = onVideoBoundsChange,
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
    val fill = if (focused) Color(0xFFFFD875) else DialbirdGold
    val outline = if (focused) ClubhouseFocus else DialbirdGold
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
                val native = ev.nativeKeyEvent
                if (!isConfirmKey(native.keyCode)) return@onKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) armed[0] = true
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        val fire = armed[0] && !native.isCanceled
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
            DialbirdPlayGlyph(tint = DialbirdInk, size = 14.dp)
            Text(stringResource(R.string.common_play), color = DialbirdInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        } else {
            DialbirdPauseGlyph(tint = DialbirdInk, size = 14.dp)
            Text(stringResource(R.string.common_pause), color = DialbirdInk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PlayerMiniGuide(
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
    val nowPlayingA11y = stringResource(R.string.a11y_now_playing)

    fun LazyListScope.groupFilters() {
        item(key = "mg_g_all", contentType = "mg_group") {
            DialbirdActionPill(
                stringResource(R.string.guide_all_count, allChannels.size),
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
                stringResource(R.string.guide_favorites_count, favorites.size),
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
            .border(1.dp, DialbirdBorderSubtle, drawerShape)
            .focusGroup()
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                if (native.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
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
                stringResource(R.string.player_mini_guide),
                Modifier.weight(1f).padding(end = 8.dp),
                color = DialbirdWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DialbirdActionPill(label = stringResource(R.string.common_close), focusRequester = closeFocus, onClick = onDismiss)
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
                if (groupChannels.isEmpty()) item(key = "mg_empty", contentType = "mg_empty") { Text(stringResource(R.string.guide_no_group_channels_title), color = DialbirdTextMuted, fontSize = 14.sp) }
                itemsIndexed(groupChannels, key = { _, ch -> "mg_${ch.channelId}" }, contentType = { _, _ -> "mg_channel" }) { idx, ch ->
                    val isCurrent = ch.channelId == activeChannelId
                    val chProgs = epgByChannelId[ch.channelId].orEmpty()
                    val currentProg by remember(chProgs, nowSecState) {
                        derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(chProgs, nowSecState.value).first }
                    }
                    DialbirdDoubleRingCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { if (idx == activeIdx) it.focusRequester(focusReq) else it }
                            .then(if (useSideDrawer) Modifier.focusProperties {
                                start = FocusRequester.Cancel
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
                                        DialbirdPlayGlyph(tint = DialbirdLiveGreen, size = 11.dp)
                                    }
                                    if (ch.channelNumber != null) {
                                        Text("${ch.channelNumber}", color = DialbirdGold, style = TabularTextStyle, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(
                                        text = ch.title,
                                        color = if (isCurrent) DialbirdLiveGreen else DialbirdWhite,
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
                                    else stringResource(R.string.bucket_live_tv)
                                }
                                Text(
                                    text = sub,
                                    color = DialbirdTextSubtle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                currentProg?.takeIf { it.endEpochSec > it.startEpochSec }?.let { prog ->
                                    val barFill = if (isCurrent) DialbirdLiveGreen else DialbirdGold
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
    viewModel: MainViewModel,
    onSelectMinutes: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    // UI-P0-10: Migrated onto AdaptiveDialogScaffold with guaranteed initial TV focus and theme-aware tokens.
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(R.string.player_sleep_timer),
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
                    stringResource(R.string.player_sleep_auto_stop, it / 60, it % 60),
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
                    label = stringResource(R.string.common_off),
                    selected = remainingSec == null,
                    selectable = true,
                    focusRequester = firstFocus,
                ) { onSelectMinutes(null) }
                PLAYER_SLEEP_MINUTES.forEach { m ->
                    DialbirdActionPill(
                        label = stringResource(R.string.common_minutes_label, m),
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
    countdownSec: Int,
    nextTitle: String,
    playNowFocus: FocusRequester,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
                .border(1.5.dp, DialbirdLiveGreen, PlayerHudCardShape)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    if (isCatchup) R.string.vod_up_next_catchup_in else R.string.vod_up_next_in,
                    countdownSec,
                ),
                color = DialbirdLiveGreen,
                style = TabularTextStyle,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = nextTitle,
                color = DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    label = stringResource(R.string.vod_play_now),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    focusRequester = playNowFocus,
                    onClick = onPlayNow,
                )
                DialbirdActionPill(
                    label = stringResource(R.string.common_cancel),
                    onClick = onCancel,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerQuickOptionsDialog(
    viewModel: MainViewModel,
    audioOffsetMs: Int,
    decoderOverride: VideoDecoderMode,
    broadcastLoudnessMode: BroadcastLoudnessMode,
    passthroughActive: Boolean,
    isLive: Boolean,
    hasPreviousChannel: Boolean,
    playbackSpeed: Float,
    captionStyle: CaptionStylePrefs,
    statsForNerdsEnabled: Boolean,
    allowExternalPlayer: Boolean,
    aspectLabel: String,
    onZapChannel: (Int) -> Unit,
    onOpenRecents: () -> Unit,
    onLastChannel: () -> Unit,
    onCycleAspect: () -> Unit,
    onSleep: () -> Unit,
    onToggleStats: () -> Unit,
    onSelectSpeed: (Float) -> Unit,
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
        stringResource(R.string.common_ms_plus_short, normCaption.offsetMs.toInt())
    } else {
        stringResource(R.string.common_ms_short, normCaption.offsetMs.toInt())
    }
    AdaptiveDialogScaffold(
        title = stringResource(R.string.player_playback_options),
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
                        label = stringResource(R.string.player_aspect_pill, aspectLabel),
                        focusRequester = firstFocus,
                        onClick = onCycleAspect,
                    )
                    PlayerOptionsSleepPill(viewModel = viewModel, onSleep = onSleep)
                    DialbirdActionPill(
                        label = stringResource(if (statsForNerdsEnabled) R.string.player_stats_on else R.string.player_stats_for_nerds),
                        selected = statsForNerdsEnabled,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = onToggleStats,
                    )
                }
                if (isLive) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(label = stringResource(R.string.player_ch_down)) { onZapChannel(-1) }
                        DialbirdActionPill(label = stringResource(R.string.player_ch_up)) { onZapChannel(1) }
                        DialbirdActionPill(label = stringResource(R.string.player_recents), onClick = onOpenRecents)
                        if (hasPreviousChannel) {
                            DialbirdActionPill(label = stringResource(R.string.player_last_ch), onClick = onLastChannel)
                        }
                    }
                }
                if (!isLive) {
                    Text(
                        stringResource(R.string.player_playback_speed_label, formatPlaybackSpeed(playbackSpeed)),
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
                    stringResource(R.string.player_audio_sync_label, audioOffsetMs),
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
                        val lbl = if (v > 0) stringResource(R.string.common_ms_plus_short, v) else stringResource(R.string.common_ms_short, v)
                        DialbirdActionPill(
                            lbl,
                            selected = audioOffsetMs == v,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) { onAdjustAudioSync(v) }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.player_caption_style_pct, normCaption.textScalePercent),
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
                            stringResource(R.string.common_percent_value, pct),
                            selected = normCaption.textScalePercent == pct,
                            selectable = true,
                            accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        ) {
                            onUpdateCaptionStyle(normCaption.copy(textScalePercent = pct))
                        }
                    }
                }
                Text(
                    stringResource(R.string.player_caption_bg_pct, normCaption.bgAlphaPercent),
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
                        val lbl = if (alpha == 0) stringResource(R.string.common_off) else stringResource(R.string.common_percent_value, alpha)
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
                    stringResource(R.string.caption_edge_style),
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
                            0 -> R.string.caption_edge_none
                            2 -> R.string.caption_edge_shadow
                            else -> R.string.caption_edge_outline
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
                    stringResource(R.string.caption_timing_offset, offsetLabel),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                        if (delta == 0L) {
                            DialbirdActionPill(
                                stringResource(R.string.common_ms_short, 0),
                                selected = normCaption.offsetMs == 0L,
                                accentTint = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                            ) {
                                onUpdateCaptionStyle(normCaption.copy(offsetMs = 0L))
                            }
                        } else {
                            val lbl = if (delta > 0L) {
                                stringResource(R.string.common_ms_plus_short, delta.toInt())
                            } else {
                                stringResource(R.string.common_ms_short, delta.toInt())
                            }
                            DialbirdActionPill(lbl) {
                                onUpdateCaptionStyle(
                                    normCaption.copy(offsetMs = (normCaption.offsetMs + delta).coerceIn(-10_000L, 10_000L)),
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.player_loudness_title),
                    color = com.dialbird.app.ui.theme.DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (passthroughActive) {
                    Text(
                        stringResource(R.string.player_loudness_passthrough_hint),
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
                    stringResource(R.string.player_video_decoder),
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
                if (isLive) {
                    DialbirdActionPill(
                        stringResource(R.string.player_try_backup_feed),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdLiveGreen,
                        onClick = onTryBackupFeed,
                    )
                }
                if (allowExternalPlayer) {
                    DialbirdActionPill(
                        stringResource(R.string.guide_ctx_open_external),
                        selected = true,
                        accentTint = com.dialbird.app.ui.theme.DialbirdGold,
                        onClick = onOpenExternal,
                    )
                }
                val optCtx = LocalContext.current
                DialbirdActionPill(
                    label = stringResource(R.string.player_copy_playback_details),
                    onClick = { viewModel.copyPlaybackDetails(optCtx) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackSelectionDialog(
    mode: TrackPickerMode,
    tracks: List<MediaTrackOption>,
    audioOffsetMs: Int,
    captionOffsetMs: Long,
    onAdjustAudioSync: (Int) -> Unit,
    onAdjustCaptionOffset: (Long) -> Unit,
    onSelect: (MediaTrackOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val audioEmptyFocusFallback = mode == TrackPickerMode.AUDIO && tracks.isEmpty()
    AdaptiveDialogScaffold(
        title = stringResource(if (mode == TrackPickerMode.AUDIO) R.string.player_audio_tracks else R.string.player_captions_subtitles),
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
                        stringResource(R.string.player_captions_off_disable),
                        color = com.dialbird.app.ui.theme.DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (noneSelected) DialbirdMetadataTag(stringResource(R.string.common_active), com.dialbird.app.ui.theme.DialbirdLiveGreen)
                }
            }
        }
        if (tracks.isEmpty()) {
            Text(
                text = stringResource(if (mode == TrackPickerMode.AUDIO) R.string.player_only_default_audio else R.string.player_no_subtitles),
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
                            Text(
                                opt.label,
                                color = com.dialbird.app.ui.theme.DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.isSelected) DialbirdMetadataTag(stringResource(R.string.common_active), com.dialbird.app.ui.theme.DialbirdLiveGreen)
                        }
                    }
                }
            }
        }

        // Inline 2-click Audio Sync / Subtitle Delay controls directly inside the track picker.
        Spacer(Modifier.height(6.dp))
        if (mode == TrackPickerMode.AUDIO) {
            val offsetLabel = if (audioOffsetMs > 0) {
                stringResource(R.string.common_ms_plus_short, audioOffsetMs)
            } else {
                stringResource(R.string.common_ms_short, audioOffsetMs)
            }
            Text(
                text = stringResource(R.string.player_audio_sync_inline_title, offsetLabel),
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
                        delta == 0 -> stringResource(R.string.common_reset)
                        delta > 0 -> stringResource(R.string.common_ms_plus_short, delta)
                        else -> stringResource(R.string.common_ms_short, delta)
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
                stringResource(R.string.common_ms_plus_short, captionOffsetMs.toInt())
            } else {
                stringResource(R.string.common_ms_short, captionOffsetMs.toInt())
            }
            Text(
                text = stringResource(R.string.player_subtitle_delay_inline_title, offsetLabel),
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
                        delta == 0L -> stringResource(R.string.common_reset)
                        delta > 0L -> stringResource(R.string.common_ms_plus_short, delta.toInt())
                        else -> stringResource(R.string.common_ms_short, delta.toInt())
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
            }
        }
    }
}

private fun isVideoFormatHdr(vf: androidx.media3.common.Format?): Boolean {
    val ct = vf?.colorInfo?.colorTransfer
    return ct == C.COLOR_TRANSFER_ST2084 ||
        ct == C.COLOR_TRANSFER_HLG ||
        vf?.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION
}

private fun videoFormatHdrLabel(vf: androidx.media3.common.Format?): String = when {
    vf?.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION -> "DV"
    vf?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
    vf?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
    else -> "SDR"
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
            .border(1.dp, DialbirdBorderSubtle, PlayerClockPillShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(cornerClock, color = DialbirdWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun StatsForNerdsOverlay(
    viewModel: MainViewModel,
    activeChannelId: String,
    playerPoolRevision: Int,
    modifier: Modifier = Modifier,
) {
    var diag by remember(activeChannelId) { mutableStateOf<StreamDiagnosticsSnapshot?>(null) }
    LaunchedEffect(activeChannelId, playerPoolRevision) {
        while (true) {
            diag = viewModel.captureCurrentDiagnostics(0)
            delay(1_000L)
        }
    }
    val snap = diag
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = modifier
                .widthIn(max = 310.dp)
                .clip(PlayerClockPillShape)
                .background(Color(0xCC070C0A))
                .border(1.dp, DialbirdBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.player_stats_header),
                color = DialbirdGold,
                style = TabularTextStyle,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
            if (snap == null) {
                Text(stringResource(R.string.player_stats_sampling), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 11.sp)
            } else {
                val resStr = if (snap.videoWidth > 0 && snap.videoHeight > 0) "${snap.videoWidth}x${snap.videoHeight}" else "—"
                val fpsStr = if (snap.frameRate > 1f) String.format(Locale.US, "%.2ffps", snap.frameRate) else "—"
                val bitrateStr = when {
                    snap.videoBitrateKbps <= 0 -> ""
                    snap.bitrateEstimated -> " · ~${snap.videoBitrateKbps} kbps"
                    else -> " · ${snap.videoBitrateKbps} kbps"
                }
                val vCodec = snap.videoCodec.ifBlank { snap.videoMime.substringAfter('/') }.ifBlank { "—" }
                Text(
                    text = stringResource(R.string.player_stats_video_line, resStr, fpsStr, vCodec, bitrateStr),
                    color = DialbirdWhite,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val hdrFormat = snap.hdrFormat.ifBlank { "SDR" }
                val isHdr = !hdrFormat.equals("SDR", ignoreCase = true)
                Text(
                    text = stringResource(R.string.player_stats_hdr_line, hdrFormat),
                    color = if (isHdr) DialbirdAccentText else DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    fontWeight = if (isHdr) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val aCodec = snap.audioMime.substringAfter('/').ifBlank { "—" }
                val aCh = if (snap.audioChannels > 0) "${snap.audioChannels}ch" else ""
                val aRate = if (snap.audioSampleRateHz > 0) String.format(Locale.US, "%.1fkHz", snap.audioSampleRateHz / 1000f) else ""
                Text(
                    text = listOf(stringResource(R.string.player_stats_audio_prefix, aCodec), aCh, aRate).filter { it.isNotBlank() }.joinToString(" · "),
                    color = DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val bufStr = String.format(Locale.US, "%.1fs", snap.bufferedDurationMs.coerceAtLeast(0L) / 1000f)
                val spdStr = if (!snap.isLive) " · ${formatPlaybackSpeed(snap.playbackSpeed)}" else ""
                Text(
                    text = stringResource(R.string.player_stats_buffer_line, bufStr, snap.droppedFrames, snap.decoderMode, spdStr),
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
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
        sp.isJellyfinPlayback -> DialbirdMetadataTag(
            stringResource(if (sp.isJellyfinTranscoding) R.string.jellyfin_badge_hls else R.string.jellyfin_badge_direct),
            if (sp.isJellyfinTranscoding) DialbirdAccentText else DialbirdLiveGreen,
        )
        sp.isIptvVodPlayback -> DialbirdMetadataTag(stringResource(R.string.vod_badge_short), DialbirdAccentText)
        sp.isReplayPlayback -> DialbirdMetadataTag(stringResource(R.string.common_replay), DialbirdAccentText)
        sp.isCatchupPlayback -> DialbirdMetadataTag(stringResource(R.string.common_catchup), DialbirdLiveGreen)
        progressState.liveBehindMs >= 4_000L -> DialbirdMetadataTag(
            "-${LocaleFormatters.formatDuration(progressState.liveBehindMs, isRtl = isRtl)}",
            DialbirdAccentText,
        )
        else -> DialbirdMetadataTag(stringResource(R.string.common_live), DialbirdLiveGreen)
    }
}

@Composable
private fun PlayerGestureHudOverlay(
    gestureHud: PlayerGestureHudState,
    modifier: Modifier = Modifier,
) {
    val hudText = gestureHud.label ?: return
    val fillColor = DialbirdGold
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
        Text(hudText, color = DialbirdWhite, style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Bold)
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
                .border(1.dp, DialbirdBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(nowClock, color = DialbirdWhite, style = TabularTextStyle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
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
            color = DialbirdWhite.copy(alpha = 0.88f),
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
        val barFill = DialbirdGold
        Row(
            modifier = Modifier.fillMaxWidth(0.62f).padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = timeRangeLabel,
                color = DialbirdTextSubtle,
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
                text = stringResource(R.string.player_up_next, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                color = DialbirdTextMuted,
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
    val canStartOver = if (canStartOverFlag) {
        true
    } else if (!isLiveStream || activeChannel == null || !activeChannel.hasCatchup || replaysLocked) {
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
            label = stringResource(R.string.player_start_over),
            accentTint = DialbirdGold,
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
            label = stringResource(R.string.player_jump_to_live),
            selected = true,
            accentTint = DialbirdLiveGreen,
            onClick = onJumpToLive,
        )
    }
}

@Composable
private fun PlayerOptionsSleepPill(
    viewModel: MainViewModel,
    onSleep: () -> Unit,
) {
    val sleepRemSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 1_000L)
    val sleepMinutes = sleepRemSec?.takeIf { it > 0 }?.let { (it + 59) / 60 }
    DialbirdActionPill(
        label = sleepMinutes?.let { stringResource(R.string.player_sleep_pill_active, it) }
            ?: stringResource(R.string.player_sleep_timer_lower),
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
        val timelineA11y = stringResource(R.string.a11y_playback_timeline_slider)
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
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .clip(PlayerScrubBadgeShape)
                            .background(Color(0xE00A110E))
                            .border(1.dp, DialbirdGold, PlayerScrubBadgeShape)
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = LocaleFormatters.formatDuration(displayPosMs, isRtl = isRtl),
                            color = DialbirdWhite,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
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
                            thumbColor = DialbirdGold,
                            activeTrackColor = DialbirdGold,
                            inactiveTrackColor = Color(0x44FFFFFF),
                        ),
                    )
                } else {
                    TvFocusableScrubBar(
                        fraction = displayFraction,
                        idleFillColor = DialbirdGold,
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
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = LocaleFormatters.formatDuration(durationMs, isRtl = isRtl),
                        color = DialbirdTextMuted,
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
        val timelineA11y = stringResource(R.string.a11y_playback_timeline_slider)
        val windowLabel = "-${LocaleFormatters.formatDuration(maxWindowMs, isRtl = isRtl)}"
        val edgeLabel = if (liveBehindMs >= 4_000L) {
            "-${LocaleFormatters.formatDuration(liveBehindMs, isRtl = isRtl)}"
        } else {
            stringResource(R.string.common_live)
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TvFocusableScrubBar(
                    fraction = liveEdgeFraction,
                    idleFillColor = DialbirdLiveGreen,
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
                        color = DialbirdTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = edgeLabel,
                        color = if (liveBehindMs >= 4_000L) DialbirdGold else DialbirdLiveGreen,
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
                val native = ev.nativeKeyEvent
                if (native.action != KeyEvent.ACTION_DOWN) return@onKeyEvent false
                when (native.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        onSeekLeft()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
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
                val activeFill = if (timelineFocused) ClubhouseFocus else idleFillColor
                val thumbHalo = Color(0xCC070B09)
                val trackBg = Color(0x48FFFFFF)
                onDrawBehind {
                    if (timelineFocused) {
                        drawRoundRect(ClubhouseFocus, focusOrigin, focusSize, focusCr, style = focusStroke)
                    }
                    drawRoundRect(trackBg, Offset(padX, trackTop), Size(trackW, trackH), trackCr)
                    val filledW = (trackW * clamped).coerceAtLeast(0f)
                    if (filledW > 0f) {
                        drawRoundRect(activeFill, Offset(padX, trackTop), Size(filledW, trackH), trackCr)
                    }
                    val thumbCenter = Offset(padX + filledW, cy)
                    drawCircle(thumbHalo, radius = thumbR + 2.dp.toPx(), center = thumbCenter)
                    drawCircle(if (timelineFocused) DialbirdWhite else activeFill, radius = thumbR, center = thumbCenter)
                }
            },
    )
}

private fun formatPlaybackSpeed(speed: Float): String = when {
    abs(speed - 0.75f) < 0.02f -> "0.75x"
    abs(speed - 1.0f) < 0.02f -> "1.0x"
    abs(speed - 1.25f) < 0.02f -> "1.25x"
    abs(speed - 1.5f) < 0.02f -> "1.5x"
    abs(speed - 2.0f) < 0.02f -> "2.0x"
    else -> String.format(Locale.US, "%.2fx", speed)
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun LiveSubtitleOverlayHost(
    viewModel: MainViewModel,
    captionStyle: CaptionStylePrefs,
    isHdr: Boolean = false,
    resetKey: Any? = null,
    modifier: Modifier = Modifier,
) {
    val cues by viewModel.subtitleCues.collectAsStateWithLifecycle()
    SubtitleCueOverlay(
        cues = cues,
        captionStyle = captionStyle,
        isHdr = isHdr,
        resetKey = resetKey,
        modifier = modifier,
    )
}

@Composable
private fun rememberSleepRemainingSec(
    viewModel: MainViewModel,
    pollIntervalMs: Long,
): Int? {
    val endsAtMs by viewModel.sleepTimerEndsAtMs.collectAsStateWithLifecycle()
    var remainingSec by remember(endsAtMs) {
        mutableStateOf(
            endsAtMs?.let { end ->
                val remMs = (end - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (remMs > 0L) ((remMs + 999L) / 1000L).toInt() else 0
            }
        )
    }
    LaunchedEffect(endsAtMs) {
        val end = endsAtMs ?: run { remainingSec = null; return@LaunchedEffect }
        while (true) {
            val remMs = (end - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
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
    viewModel: MainViewModel,
) {
    val remainingSec = rememberSleepRemainingSec(viewModel, pollIntervalMs = 5_000L) ?: return
    if (remainingSec > 0) {
        DialbirdMetadataTag(stringResource(R.string.player_sleep_badge, (remainingSec + 59) / 60), DialbirdGold)
    }
}
