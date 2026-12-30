package com.dialbird.app.cast

import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.DialbirdShapeDialog
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.util.VelocityTracker
import coil3.ImageLoader
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.dialbird.app.R
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.configureSoftwareArgb8888
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import com.dialbird.app.ui.DialbirdPauseGlyph
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.extractBadgeCode
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

internal val CastSessionUiState.allowsCastSeeking: Boolean
    get() = isConnected && hasActiveMedia && !isLive && canSeek

internal fun shouldCollapseCast(dx: Float, dy: Float, speed: Float, density: Float, released: Boolean): Boolean =
    released && dy > abs(dx) && (dy > 140f * density || (dy > 48f * density && speed > 900f * density))

// The remote always uses CinemaGlassDark. Blend once so the inactive rail separates from both
// the deck and the brighter active rails, including with reduced motion enabled.
internal val castInactiveTrack = CinemaGlassDarkPalette.fieldOutline.copy(alpha = 0.85f)
    .compositeOver(CinemaGlassDarkPalette.card)

internal class CastSliderDraft {
    val interactions = MutableInteractionSource()
    var fraction by mutableStateOf<Float?>(null)
        private set
    var dragging by mutableStateOf(false)
        private set

    fun update(value: Float) {
        if (!value.isFinite()) return
        dragging = true
        fraction = value.coerceIn(0f, 1f)
    }

    fun commit(): Float? {
        if (!dragging) return null
        dragging = false
        return fraction
    }

    fun cancel() {
        dragging = false
        fraction = null
    }
}

@Composable
private fun rememberCastSliderDraft(receiver: Float, tolerance: Float, vararg keys: Any?): CastSliderDraft {
    val draft = remember(*keys) { CastSliderDraft() }
    val current by rememberUpdatedState(receiver)
    LaunchedEffect(draft) {
        draft.interactions.interactions.collect { if (it is DragInteraction.Cancel) draft.cancel() }
    }
    // Keep the thumb at the requested position until the receiver confirms it. A rejected
    // command or a stalled receiver must eventually return the slider to reported progress.
    LaunchedEffect(draft, draft.fraction, draft.dragging) {
        val target = draft.fraction ?: return@LaunchedEffect
        if (draft.dragging) return@LaunchedEffect
        withTimeoutOrNull(2_000L) {
            snapshotFlow { abs(current - target) <= tolerance }.first { it }
        }
        draft.cancel()
    }
    return draft
}

private val CAST_TALL_SCRIPT_LANGS = setOf("hi", "ar", "fa", "ur", "th")
private val CastButtonShape = RoundedCornerShape(10.dp)
private val CastMiniBarShape = RoundedCornerShape(10.dp)
private val CastIconFrameShape = RoundedCornerShape(8.dp)
private val CastDragHandleShape = RoundedCornerShape(2.dp)
private val CastDeckShape = RoundedCornerShape(16.dp)
private val CastArtworkShape = RoundedCornerShape(12.dp)

/**
 * Pure-Compose vector Chromecast glyph (screen frame + 3 broadcast arcs).
 * Never rendered on TV devices.
 * Reads connecting pulse strictly inside draw phase to avoid 60fps recompositions.
 */
@Composable
fun CastGlyph(
    connected: Boolean,
    connecting: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
) {
    val motionEnabled = LocalMotionEnabled.current
    val pulseState = if (connecting && motionEnabled) {
        val transition = rememberInfiniteTransition(label = "cast_connecting")
        transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse),
            label = "cast_pulse",
        )
    } else {
        null
    }

    Box(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val strokeW = w * 0.095f
                val stroke = Stroke(width = strokeW, cap = StrokeCap.Round)

                val left = w * 0.08f
                val top = h * 0.16f
                val right = w * 0.92f
                val bottom = h * 0.84f
                val frameW = right - left
                val frameH = bottom - top
                val frameOrigin = Offset(left, top)
                val frameSize = Size(frameW, frameH)
                val frameCr = CornerRadius(w * 0.10f, w * 0.10f)
                val fillOrigin = Offset(left + strokeW, top + strokeW)
                val fillSize = Size((frameW - strokeW * 2f).coerceAtLeast(0f), (frameH - strokeW * 2f).coerceAtLeast(0f))
                val fillCr = CornerRadius(w * 0.08f, w * 0.08f)
                val connectedFill = tint.copy(alpha = 0.24f)

                val origin = Offset(left + w * 0.06f, bottom - h * 0.06f)
                val dotRadius = w * 0.06f
                val r1 = w * 0.22f
                val arc1TopLeft = Offset(origin.x - r1, origin.y - r1)
                val arc1Size = Size(r1 * 2f, r1 * 2f)
                val r2 = w * 0.38f
                val arc2TopLeft = Offset(origin.x - r2, origin.y - r2)
                val arc2Size = Size(r2 * 2f, r2 * 2f)

                onDrawBehind {
                    val pulseAlpha = pulseState?.value ?: 1f
                    if (connected) {
                        drawRoundRect(
                            color = connectedFill,
                            topLeft = fillOrigin,
                            size = fillSize,
                            cornerRadius = fillCr,
                        )
                    }
                    drawRoundRect(
                        color = tint,
                        topLeft = frameOrigin,
                        size = frameSize,
                        cornerRadius = frameCr,
                        style = stroke,
                    )
                    drawCircle(
                        color = tint.copy(alpha = pulseAlpha),
                        radius = dotRadius,
                        center = origin,
                    )
                    drawArc(
                        color = tint.copy(alpha = pulseAlpha),
                        startAngle = -90f,
                        sweepAngle = 90f,
                        useCenter = false,
                        topLeft = arc1TopLeft,
                        size = arc1Size,
                        style = stroke,
                    )
                    drawArc(
                        color = tint.copy(alpha = if (pulseState != null) (1.3f - pulseAlpha).coerceIn(0f, 1f) else 1f),
                        startAngle = -90f,
                        sweepAngle = 90f,
                        useCenter = false,
                        topLeft = arc2TopLeft,
                        size = arc2Size,
                        style = stroke,
                    )
                }
            },
    )
}

@Composable
private fun CastChevronGlyph(
    tint: Color,
    pointUp: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 12.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(width = (w * 0.14f).coerceAtLeast(1.5f), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val path = Path().apply {
                    if (pointUp) {
                        moveTo(w * 0.18f, h * 0.66f)
                        lineTo(w * 0.50f, h * 0.34f)
                        lineTo(w * 0.82f, h * 0.66f)
                    } else {
                        moveTo(w * 0.18f, h * 0.34f)
                        lineTo(w * 0.50f, h * 0.66f)
                        lineTo(w * 0.82f, h * 0.34f)
                    }
                }
                onDrawBehind {
                    drawPath(path, color = tint, style = stroke)
                }
            },
    )
}

@Composable
fun DialbirdCastButton(
    castState: CastSessionUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalDialbirdColors.current
    val onVideo = LocalVideoOverlaySurface.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val connected = castState.isConnected
    val connecting = castState.connectionState == CastConnectionState.CONNECTING
    var focused by remember { mutableStateOf(false) }

    val desc = when {
        connected && castState.deviceName.isNotBlank() ->
            stringResource(R.string.cast_casting_to, LocaleFormatters.bidiWrap(castState.deviceName, isRtl))
        connected -> stringResource(R.string.cast_connected_generic)
        connecting -> stringResource(R.string.cast_btn_connecting)
        else -> stringResource(R.string.cast_to_tv)
    }

    val effectivePalette = if (onVideo && !palette.isDark) CinemaGlassDarkPalette else palette
    val bg = when {
        connected -> effectivePalette.accent
        focused -> if (onVideo) effectivePalette.overlayCardFocused else palette.cardFocused
        onVideo -> effectivePalette.overlayCard
        else -> DialbirdCardSurface
    }
    // UI-P2-02: Visible ClubhouseFocus ring for tablet/Chromebook keyboard users.
    val border = when {
        focused -> effectivePalette.focusRing
        connected -> effectivePalette.accent
        connecting -> effectivePalette.accent.copy(alpha = 0.7f)
        onVideo -> effectivePalette.overlayBorder
        else -> DialbirdBorderSubtle
    }
    val tint = when {
        connected -> effectivePalette.onAccent
        onVideo -> effectivePalette.overlayText
        else -> DialbirdWhite
    }

    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CastButtonShape)
            .background(bg)
            .border(if (focused) 2.5.dp else 1.dp, border, CastButtonShape)
            .then(
                if (focused && connected) Modifier.border(4.5.dp, effectivePalette.onAccent, CastButtonShape)
                else Modifier,
            )
            .onFocusChanged { focused = it.hasFocus }
            .semantics { contentDescription = desc }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        CastGlyph(
            connected = connected,
            connecting = connecting,
            tint = tint,
            size = 22.dp,
        )
    }
}

@Composable
fun CastMiniControllerBar(
    castState: CastSessionUiState,
    onOpenRemote: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val fontScale = LocalDensity.current.fontScale
    val haptic = LocalHapticFeedback.current
    val palette = LocalDialbirdColors.current
    val playPauseDesc = stringResource(if (castState.isPaused) R.string.common_play else R.string.common_pause)
    val stopDesc = stringResource(R.string.cast_stop_casting)
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // UI-P1-18: Switch to compact 48dp icon buttons on narrow phones or >1.3x font scale so titles never crush.
        val compactIcons = maxWidth < 400.dp || fontScale > 1.3f
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CastMiniBarShape)
                .background(DialbirdCardSurface)
                .border(1.dp, DialbirdGold.copy(alpha = 0.52f), CastMiniBarShape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Isolate the remote-open button strictly to the leading metadata area so child
            // Play/Pause and Stop pills never nest Role.Button inside a clickable parent Role.Button.
            var remoteFocused by remember { mutableStateOf(false) }
            val statusDotColor = when {
                castState.connectionState == CastConnectionState.CONNECTING || castState.isBuffering -> DialbirdGold
                castState.isPaused -> DialbirdTextMuted
                castState.isConnected -> DialbirdLiveGreen
                else -> DialbirdTextMuted
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(DialbirdShapeControl)
                    .border(
                        if (remoteFocused) 2.5.dp else 0.dp,
                        if (remoteFocused) ClubhouseFocus else Color.Transparent,
                        DialbirdShapeControl,
                    )
                    .onFocusChanged { remoteFocused = it.hasFocus }
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.cast_manage_device),
                        onClick = onOpenRemote,
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CastIconFrameShape)
                        .background(DialbirdAccentText.copy(alpha = 0.14f))
                        .border(1.dp, DialbirdAccentText.copy(alpha = 0.35f), CastIconFrameShape),
                    contentAlignment = Alignment.Center,
                ) {
                    CastGlyph(
                        connected = castState.isConnected,
                        connecting = castState.connectionState == CastConnectionState.CONNECTING,
                        tint = DialbirdAccentText,
                        size = 20.dp,
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = castState.activeTitle.takeIf { castState.hasActiveMedia }.orEmpty().ifBlank { stringResource(R.string.cast_ready_to_cast) },
                        color = DialbirdWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(statusDotColor),
                        )
                        Text(
                            text = when {
                                castState.deviceName.isNotBlank() ->
                                    stringResource(R.string.cast_casting_to, LocaleFormatters.bidiWrap(castState.deviceName, isRtl))
                                castState.isConnected -> stringResource(R.string.cast_connected_generic)
                                else -> stringResource(R.string.cast_btn_connecting)
                            },
                            color = DialbirdAccentText,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                CastChevronGlyph(tint = DialbirdTextMuted, pointUp = true, size = 12.dp)
            }
            if (castState.hasActiveMedia) {
                if (compactIcons) {
                    val fg = palette.onAccent
                    var playPauseFocused by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(DialbirdShapeControl)
                            .background(DialbirdGold)
                            .border(
                                if (playPauseFocused) 2.5.dp else 0.dp,
                                if (playPauseFocused) ClubhouseFocus else Color.Transparent,
                                DialbirdShapeControl,
                            )
                            .then(
                                if (playPauseFocused) Modifier.border(4.5.dp, palette.onAccent, DialbirdShapeControl)
                                else Modifier,
                            )
                            .onFocusChanged { playPauseFocused = it.hasFocus }
                            .semantics { contentDescription = playPauseDesc }
                            .clickable(role = Role.Button) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTogglePlayPause()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (castState.isPaused) DialbirdPlayGlyph(fg, size = 18.dp) else DialbirdPauseGlyph(fg, size = 18.dp)
                    }
                } else {
                    DialbirdActionPill(
                        label = playPauseDesc,
                        selected = true,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onTogglePlayPause()
                        },
                    )
                }
            }
            if (compactIcons) {
                var stopFocused by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(DialbirdShapeControl)
                        .background(DialbirdCardSurface)
                        .border(
                            if (stopFocused) 2.5.dp else 1.dp,
                            if (stopFocused) ClubhouseFocus else DialbirdRose,
                            DialbirdShapeControl,
                        )
                        .onFocusChanged { stopFocused = it.hasFocus }
                        .semantics { contentDescription = stopDesc }
                        .clickable(role = Role.Button) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onDisconnect()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val stopSquareColor = DialbirdRose
                    Canvas(modifier = Modifier.size(14.dp)) {
                        val cr = this.size.minDimension * 0.16f
                        drawRoundRect(
                            color = stopSquareColor,
                            cornerRadius = CornerRadius(cr, cr),
                        )
                    }
                }
            } else {
                DialbirdActionPill(
                    label = stringResource(R.string.cast_stop_short),
                    accentTint = DialbirdRose,
                    maxLines = 1,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onDisconnect()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CastRemotePlayerOverlay(
    castState: CastSessionUiState,
    progress: CastPlaybackProgress = CastPlaybackProgress(),
    progressFlow: StateFlow<CastPlaybackProgress>? = null,
    channelTitle: String,
    channelSubtitle: String,
    logoUrl: String,
    artworkLoader: ImageLoader?,
    hasFeedOptions: Boolean,
    feedOptionsCount: Int,
    onOpenRoutePicker: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekRelative: (Long) -> Unit,
    onSeekTo: (Long) -> Unit = { target ->
        val curPos = progressFlow?.value?.positionMs ?: progress.positionMs
        onSeekRelative(target - curPos)
    },
    onAdjustVolume: (Double) -> Unit,
    onSetVolume: (Double) -> Unit = { target -> onAdjustVolume(target - DialbirdCastController.sanitizeVolume(castState.volume, fallback = 1.0)) },
    onToggleMute: () -> Unit,
    onZapChannel: (Int) -> Unit,
    onOpenMiniGuide: () -> Unit,
    onOpenRecents: () -> Unit,
    onOpenBroadcastPicker: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onPlayLocally: () -> Unit,
    onDisconnect: () -> Unit,
    onCloseToMiniController: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in CAST_TALL_SCRIPT_LANGS
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptic = LocalHapticFeedback.current
    val seekMinus15Label = stringResource(R.string.player_seek_minus_15s)
    val seekPlus15Label = stringResource(R.string.player_seek_plus_15s)
    val safeVolume = DialbirdCastController.sanitizeVolume(castState.volume, fallback = 1.0)
    val effectiveTitle = channelTitle.ifBlank { castState.activeTitle }.takeIf { castState.hasActiveMedia }.orEmpty()
        .ifBlank { stringResource(R.string.cast_ready_to_cast) }
    val effectiveSubtitle = channelSubtitle.ifBlank { castState.activeSubtitle }.takeIf { castState.hasActiveMedia }.orEmpty()

    val isLive = castState.hasActiveMedia && castState.isLive
    val canSeek = castState.allowsCastSeeking
    val currentClose = rememberUpdatedState(onCloseToMiniController)
    val reportedVolume = if (castState.isMuted) 0f else safeVolume.toFloat()
    val volumeDraft = rememberCastSliderDraft(
        reportedVolume, 0.005f, castState.deviceId, castState.connectionState, castState.isMuted,
    )
    val displayedVolumeFraction = volumeDraft.fraction ?: reportedVolume
    val displayedVolumePercent = (displayedVolumeFraction * 100f).roundToInt().coerceIn(0, 100)
    val seekTimelineDesc = stringResource(R.string.a11y_playback_timeline_slider)
    val volumeSliderDesc = stringResource(R.string.cast_tv_volume, displayedVolumePercent)
    val collapseSwipeDesc = stringResource(R.string.a11y_swipe_down_collapse)

    // Bind CinemaGlassDarkPalette for the full-screen dark-room Cast remote
    CompositionLocalProvider(
        LocalDialbirdColors provides CinemaGlassDarkPalette,
        LocalVideoOverlaySurface provides false,
    ) {
        val scrollState = rememberScrollState()
        var handleFocused by remember { mutableStateOf(false) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                // Observe one uninterrupted touch from the top. The Column owns scrolling, so
                // this works for both fitting and overflowing content without consuming its drag.
                .pointerInput(scrollState, haptic) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (scrollState.value != 0) return@awaitEachGesture
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.singleOrNull() ?: break
                            if (change.id != down.id || scrollState.value != 0) break
                            tracker.addPosition(change.uptimeMillis, change.position)
                            if (change.pressed) continue
                            val delta = change.position - down.position
                            val released = event.type == PointerEventType.Release && change.changedToUp()
                            if (shouldCollapseCast(delta.x, delta.y, tracker.calculateVelocity().y, density, released)) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                currentClose.value()
                            }
                            break
                        }
                    }
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 64.dp, height = 48.dp)
                        .clip(DialbirdShapeControl)
                        .border(2.dp, if (handleFocused) ClubhouseFocus else Color.Transparent, DialbirdShapeControl)
                        .onFocusChanged { handleFocused = it.hasFocus }
                        .semantics { contentDescription = collapseSwipeDesc }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.common_close),
                            onClick = onCloseToMiniController,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.width(40.dp).height(4.dp).clip(CastDragHandleShape).background(DialbirdTextMuted))
                }

                // Header row: Cast device picker (48dp min touch target, bounded width) + Close pill
                Row(
                    modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        var headerFocused by remember { mutableStateOf(false) }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(DialbirdShapeControl)
                                .background(DialbirdGold.copy(alpha = 0.14f))
                                .border(
                                    width = if (headerFocused) 2.5.dp else 1.dp,
                                    color = if (headerFocused) ClubhouseFocus else DialbirdAccentText.copy(alpha = 0.65f),
                                    shape = DialbirdShapeControl,
                                )
                                .onFocusChanged { headerFocused = it.hasFocus }
                                .clickable(role = Role.Button, onClick = onOpenRoutePicker)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            CastGlyph(connected = true, connecting = false, tint = DialbirdAccentText, size = 18.dp)
                            Text(
                                text = if (castState.deviceName.isNotBlank()) {
                                    stringResource(R.string.cast_casting_to, LocaleFormatters.bidiWrap(castState.deviceName, isRtl))
                                } else {
                                    stringResource(R.string.cast_connected_generic)
                                },
                                color = DialbirdAccentText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            CastChevronGlyph(tint = DialbirdAccentText, pointUp = false, size = 10.dp)
                        }
                    }
                    DialbirdActionPill(
                        label = stringResource(R.string.common_close),
                        maxLines = 1,
                        onClick = onCloseToMiniController,
                    )
                }

                // Deck 1: Now Casting Hero & Transport
                Column(
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .clip(CastDeckShape)
                        .background(DialbirdCardSurface)
                        .border(1.dp, DialbirdBorderSubtle, CastDeckShape)
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CastHeroArtwork(
                        logoUrl = logoUrl.takeIf { castState.hasActiveMedia }.orEmpty(),
                        imageLoader = artworkLoader,
                        code = extractBadgeCode(effectiveTitle, maxGraphemes = 4, fallback = "TV"),
                        size = 76.dp,
                    )
                    Text(
                        text = effectiveTitle,
                        color = DialbirdWhite,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (effectiveSubtitle.isNotBlank()) {
                        Text(
                            text = effectiveSubtitle,
                            color = DialbirdTextMuted,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isLive) {
                            DialbirdMetadataTag(stringResource(R.string.common_live), DialbirdLiveGreen)
                        }
                        if (castState.isBuffering) {
                            DialbirdMetadataTag(stringResource(R.string.player_buffering_stream), DialbirdAccentText)
                        } else if (castState.isPaused) {
                            DialbirdMetadataTag(stringResource(R.string.cast_paused_badge), DialbirdTextMuted)
                        }
                    }

                    // UI-P0-06: Isolated leaf timeline slider so 1s progress ticks never recompose the entire remote overlay
                    if (castState.hasActiveMedia && !isLive) {
                        key(castState.deviceId, castState.activeTitle, canSeek) {
                            CastTimelineScrubSection(
                                fallbackProgress = progress,
                                progressFlow = progressFlow,
                                canSeek = canSeek,
                                isRtl = isRtl,
                                seekTimelineDesc = seekTimelineDesc,
                                onSeekTo = onSeekTo,
                            )
                        }
                    }

                    if (castState.hasActiveMedia) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

                        // Primary transport buttons (LTR order: -15s left, Play/Pause center, +15s right)
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (canSeek) {
                                    DialbirdActionPill(seekMinus15Label) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSeekRelative(-15_000L)
                                    }
                                }
                                DialbirdActionPill(
                                    label = stringResource(if (castState.isPaused) R.string.common_play else R.string.common_pause),
                                    selected = true,
                                    accentTint = DialbirdGold,
                                    leadingIcon = { fg ->
                                        if (castState.isPaused) DialbirdPlayGlyph(fg, size = 14.dp)
                                        else DialbirdPauseGlyph(fg, size = 14.dp)
                                    },
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onTogglePlayPause()
                                    },
                                )
                                if (canSeek) {
                                    DialbirdActionPill(seekPlus15Label) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSeekRelative(15_000L)
                                    }
                                }
                            }
                        }
                    }
                }

                // Deck 2: Receiver Volume, Channel & Session Controls
                Column(
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .clip(CastDeckShape)
                        .background(DialbirdCardSurface)
                        .border(1.dp, DialbirdBorderSubtle, CastDeckShape)
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // UI-P0-06: Interactive TV receiver volume Slider + step/mute controls
                    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.cast_tv_volume, displayedVolumePercent),
                                color = DialbirdTextMuted,
                                style = TabularTextStyle,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (castState.isMuted) {
                                Text(
                                    text = stringResource(R.string.cast_muted),
                                    color = DialbirdRose,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        key(volumeDraft) {
                            Slider(
                                value = displayedVolumeFraction,
                                interactionSource = volumeDraft.interactions,
                                onValueChange = volumeDraft::update,
                                onValueChangeFinished = {
                                    volumeDraft.commit()?.let { target ->
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSetVolume(target.toDouble())
                                    }
                                },
                                enabled = castState.isConnected,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .semantics { contentDescription = volumeSliderDesc },
                                colors = SliderDefaults.colors(
                                    thumbColor = DialbirdLiveGreen,
                                    activeTrackColor = DialbirdLiveGreen,
                                    inactiveTrackColor = castInactiveTrack,
                                ),
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            DialbirdActionPill(stringResource(R.string.cast_vol_down)) { onAdjustVolume(-0.10) }
                            DialbirdActionPill(
                                label = stringResource(if (castState.isMuted) R.string.cast_unmute else R.string.cast_mute),
                                selected = castState.isMuted,
                                accentTint = if (castState.isMuted) DialbirdRose else null,
                                onClick = onToggleMute,
                            )
                            DialbirdActionPill(stringResource(R.string.cast_vol_up)) { onAdjustVolume(0.10) }
                        }
                    }

                    Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

                    // Channel & session controls
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isLive) {
                            DialbirdActionPill(stringResource(R.string.player_ch_down)) { onZapChannel(-1) }
                            DialbirdActionPill(stringResource(R.string.player_ch_up)) { onZapChannel(1) }
                            DialbirdActionPill(stringResource(R.string.nav_guide_short), onClick = onOpenMiniGuide)
                            DialbirdActionPill(stringResource(R.string.player_recents), onClick = onOpenRecents)
                        }
                        if (hasFeedOptions && feedOptionsCount > 1) {
                            DialbirdActionPill(
                                label = stringResource(R.string.sports_action_broadcasts_count, feedOptionsCount),
                                selected = true,
                                accentTint = DialbirdGold,
                                onClick = onOpenBroadcastPicker,
                            )
                        }
                        DialbirdActionPill(stringResource(R.string.player_sleep_timer), onClick = onOpenSleepTimer)
                    }

                    Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

                    // Handoff & disconnect actions
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(R.string.cast_play_on_this_device),
                            selected = true,
                            accentTint = DialbirdLiveGreen,
                            onClick = onPlayLocally,
                        )
                        DialbirdActionPill(
                            label = stringResource(R.string.cast_stop_casting),
                            accentTint = DialbirdRose,
                            onClick = onDisconnect,
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.cast_direct_hint),
                    color = DialbirdTextMuted,
                    fontSize = 11.sp,
                    lineHeight = if (isTallScript) 20.sp else 16.sp,
                    modifier = Modifier.widthIn(max = 520.dp),
                )
            }
        }
    }
}

@Composable
private fun CastTimelineScrubSection(
    fallbackProgress: CastPlaybackProgress,
    progressFlow: StateFlow<CastPlaybackProgress>?,
    canSeek: Boolean,
    isRtl: Boolean,
    seekTimelineDesc: String,
    onSeekTo: (Long) -> Unit,
) {
    val progress = progressFlow?.collectAsStateWithLifecycle()?.value ?: fallbackProgress
    if (progress.durationMs <= 0L) return
    val haptic = LocalHapticFeedback.current
    val liveFraction = (progress.positionMs.toFloat() / progress.durationMs.toFloat()).coerceIn(0f, 1f)
    val draft = rememberCastSliderDraft(liveFraction, 1_500f / progress.durationMs, canSeek, progress.durationMs)
    val activeFraction = draft.fraction ?: liveFraction
    val isScrubbingTimeline = draft.dragging
    val displayedPosMs = draft.fraction?.let {
        (it * progress.durationMs).toLong().coerceIn(0L, progress.durationMs)
    } ?: progress.positionMs
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            key(draft) {
                Slider(
                    value = activeFraction,
                    interactionSource = draft.interactions,
                    onValueChange = draft::update,
                    onValueChangeFinished = {
                        draft.commit()?.let { target ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSeekTo((target * progress.durationMs).toLong().coerceIn(0L, progress.durationMs))
                        }
                    },
                    enabled = canSeek,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .semantics { contentDescription = seekTimelineDesc },
                    colors = SliderDefaults.colors(
                        thumbColor = DialbirdAccentText,
                        activeTrackColor = DialbirdGold,
                        inactiveTrackColor = castInactiveTrack,
                    ),
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = LocaleFormatters.formatDuration(displayedPosMs, isRtl = isRtl),
                    color = if (isScrubbingTimeline) DialbirdAccentText else DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                    fontWeight = if (isScrubbingTimeline) FontWeight.Bold else FontWeight.Normal,
                )
                Text(
                    text = LocaleFormatters.formatDuration(progress.durationMs, isRtl = isRtl),
                    color = DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun CastHeroArtwork(
    logoUrl: String,
    imageLoader: ImageLoader?,
    code: String,
    size: Dp,
) {
    val cleanUrl = logoUrl.trim()
    if (cleanUrl.isEmpty() || imageLoader == null) {
        LocalVectorBadge(code = code, size = size)
        return
    }
    val ctx = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
    val req = remember(ctx, cleanUrl, sizePx) {
        ImageRequest.Builder(ctx)
            .data(cleanUrl)
            .size(sizePx, sizePx)
            .configureSoftwareArgb8888()
            .crossfade(false)
            .build()
    }
    val painter = rememberAsyncImagePainter(req, imageLoader = imageLoader, contentScale = ContentScale.Fit)
    val painterState by painter.state.collectAsStateWithLifecycle()
    if (painterState is AsyncImagePainter.State.Success) {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size)
                .clip(CastArtworkShape)
                .background(LocalDialbirdColors.current.overlayLogoPlate)
                .border(1.dp, DialbirdCardDivider, CastArtworkShape)
                .padding(6.dp),
        )
    } else {
        LocalVectorBadge(code = code, size = size)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CastCredentialWarningDialog(
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bodyLineHeight = if (activeLocale.language.lowercase(Locale.ROOT) in CAST_TALL_SCRIPT_LANGS) 22.sp else 19.sp
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            delay(24L)
            runCatching { cancelFocus.requestFocus() }
        }
    }
    AdaptiveDialog(onDismissRequest = onCancel, maxWidth = 460.dp) {
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .clip(DialbirdShapeDialog)
                    .background(DialbirdCardSurface)
                    .border(1.dp, DialbirdBorderSubtle, DialbirdShapeDialog)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.cast_warning_title),
                    color = DialbirdWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                Text(
                    text = stringResource(R.string.cast_warning_body),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    lineHeight = bodyLineHeight,
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(R.string.common_cancel),
                        selected = false,
                        focusRequester = cancelFocus,
                        onClick = onCancel,
                    )
                    DialbirdActionPill(
                        label = stringResource(R.string.common_continue),
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onContinue,
                    )
                }
            }
        }
    }
}
