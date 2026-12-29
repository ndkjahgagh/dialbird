package com.dialbird.app.ui

import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.dialbird.app.MainViewModel
import com.dialbird.app.LocalVideoSurfaceFrameRates
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.NativeSubtitleCueBridge
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.mediaTrackOptions
import com.dialbird.app.player.PgsMergeSubtitleParserFactory
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoAspectMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

internal data class SinglePlayerAspectInfo(
    val displayAspectRatio: Float = 16f / 9f,
    val decodedWidth: Int = 0,
    val decodedHeight: Int = 0,
)

internal fun shouldBypassSinglePlayerAspectWrapper(
    isOverlaySurface: Boolean,
    isMultiViewTile: Boolean,
    slotId: Int,
    slotIsMultiView: Boolean,
    activeSectionIsMultiView: Boolean,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
): Boolean = isOverlaySurface ||
    isMultiViewTile ||
    slotIsMultiView ||
    (slotId > 0 && onBoundsChanged == null) ||
    (activeSectionIsMultiView && onBoundsChanged == null)

@androidx.annotation.OptIn(UnstableApi::class)
private fun ExoPlayer.isSafeToTouch(slotReleased: Boolean): Boolean =
    !slotReleased && !isReleased

@androidx.annotation.OptIn(UnstableApi::class)
private fun ExoPlayer.safeSetVideoTextureView(view: TextureView, slotReleased: Boolean = false) {
    if (isSafeToTouch(slotReleased)) {
        runCatching { setVideoTextureView(view) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun ExoPlayer.safeClearVideoTextureView(view: TextureView, slotReleased: Boolean = false) {
    if (isSafeToTouch(slotReleased)) {
        runCatching { clearVideoTextureView(view) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun ExoPlayer.safeSetVideoSurfaceView(view: SurfaceView, slotReleased: Boolean = false) {
    if (isSafeToTouch(slotReleased)) {
        runCatching { setVideoSurfaceView(view) }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun ExoPlayer.safeClearVideoSurfaceView(view: SurfaceView, slotReleased: Boolean = false) {
    if (isSafeToTouch(slotReleased)) {
        runCatching { clearVideoSurfaceView(view) }
    }
}

private fun fitRatioInBox(boxW: Int, boxH: Int, ratio: Float): IntSize {
    val boxRatio = boxW.toFloat() / boxH.toFloat()
    return if (ratio > boxRatio) {
        IntSize(boxW, (boxW / ratio).roundToInt().coerceAtLeast(1))
    } else {
        IntSize((boxH * ratio).roundToInt().coerceAtLeast(1), boxH)
    }
}

internal fun videoOutputSize(boxW: Int, boxH: Int, mode: VideoAspectMode, displayRatio: Float?): IntSize {
    val w = boxW.coerceAtLeast(1)
    val h = boxH.coerceAtLeast(1)
    val ratio = when (mode) {
        VideoAspectMode.FILL -> null
        VideoAspectMode.FIT -> displayRatio?.takeIf { it.isFinite() && it > 0f }
        VideoAspectMode.RATIO_16_9 -> 16f / 9f
        VideoAspectMode.RATIO_4_3 -> 4f / 3f
    }
    return if (ratio == null) IntSize(w, h) else fitRatioInBox(w, h, ratio)
}

// MediaCodec's center crop can quantize the source rectangle before scaling. For example,
// cropping 320x180 to 140 rows in a 784x350 viewport scales Y by 2.5 but X by 2.45.
// Scale the complete image uniformly, then clip in display pixels at the visible frame.
internal fun videoFillSize(frame: IntSize, displayRatio: Float?): IntSize {
    val ratio = displayRatio?.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.4f, 3.2f) ?: return frame
    return if (ratio > frame.width.toFloat() / frame.height) {
        IntSize((frame.height * ratio).roundToInt(), frame.height)
    } else {
        IntSize(frame.width, (frame.width / ratio).roundToInt())
    }
}

private fun SinglePlayerAspectInfo.streamRatio(): Float = when {
    displayAspectRatio in 0.4f..3.2f -> displayAspectRatio
    decodedWidth > 0 && decodedHeight > 0 -> (decodedWidth.toFloat() / decodedHeight).coerceIn(0.4f, 3.2f)
    else -> 16f / 9f
}

private fun VideoSize.displayRatio(): Float? =
    if (width <= 0 || height <= 0) null
    else (width * pixelWidthHeightRatio / height).takeIf { it.isFinite() && it > 0f }

private fun Modifier.reportVideoBounds(onBoundsChanged: ((VideoBoundsPx?) -> Unit)?): Modifier {
    if (onBoundsChanged == null) return this
    return onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        onBoundsChanged(
            VideoBoundsPx(
                left = bounds.left.roundToInt(),
                top = bounds.top.roundToInt(),
                right = bounds.right.roundToInt(),
                bottom = bounds.bottom.roundToInt(),
            ),
        )
    }
}

internal data class VideoOutputLayout(val visible: IntSize, val renderer: IntSize)

internal fun videoOutputLayout(
    box: IntSize,
    mode: VideoAspectMode,
    ratio: Float?,
    cropInView: Boolean = true,
    nativeLetterbox: Boolean = false,
): VideoOutputLayout {
    val visible = videoOutputSize(box.width, box.height, mode, ratio)
    val renderer = when {
        nativeLetterbox -> IntSize(box.width.coerceAtLeast(1), box.height.coerceAtLeast(1))
        cropInView && mode == VideoAspectMode.FILL -> videoFillSize(visible, ratio)
        else -> visible
    }
    return VideoOutputLayout(visible, renderer)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun videoScalingMode(mode: VideoAspectMode, cropInView: Boolean = true): Int =
    if (!cropInView && mode == VideoAspectMode.FILL) {
        C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    } else {
        C.VIDEO_SCALING_MODE_SCALE_TO_FIT
    }

@Composable
internal fun VideoOutputFrame(
    modifier: Modifier,
    mode: VideoAspectMode,
    ratio: Float?,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    cropInView: Boolean = true,
    nativeLetterbox: Boolean = false,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        val (visible, renderer) = videoOutputLayout(
            IntSize(constraints.maxWidth, constraints.maxHeight), mode, ratio, cropInView, nativeLetterbox,
        )
        val density = LocalDensity.current
        val frame = with(density) { Modifier.size(visible.width.toDp(), visible.height.toDp()) }
            .reportVideoBounds(onBoundsChanged)
        if (nativeLetterbox) {
            // mpv applies aspect and panscan itself and needs the bars for subtitle margins.
            // Report only the centered video rectangle to the PiP source animation.
            content(with(density) { Modifier.size(renderer.width.toDp(), renderer.height.toDp()) })
            Box(frame)
        } else if (cropInView) {
            Box(frame.clipToBounds(), contentAlignment = Alignment.Center) {
                content(with(density) { Modifier.requiredSize(renderer.width.toDp(), renderer.height.toDp()) })
            }
        } else {
            content(frame)
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun rememberPlayerRatio(player: ExoPlayer?, released: Boolean): Float? {
    val active = player?.takeIf { it.isSafeToTouch(released) }
    var ratio by remember(active) { mutableStateOf(active?.videoSize?.displayRatio()) }
    DisposableEffect(active) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                ratio = videoSize.displayRatio()
            }
        }
        active?.addListener(listener)
        onDispose { if (active != null && !active.isReleased) active.removeListener(listener) }
    }
    return ratio
}

internal fun shouldMountAssOverlay(
    enabled: Boolean,
    slotId: Int,
    hasPlayerBounds: Boolean,
    isInsetOrTile: Boolean,
): Boolean = enabled && slotId == 0 && hasPlayerBounds && !isInsetOrTile

/**
 * Configures API 34+ (`UPSIDE_DOWN_CAKE`) `SurfaceView` lifecycle to follow view attachment so
 * PiP and Compose visibility transitions do not prematurely tear down active video surfaces.
 */
internal fun SurfaceView.applyApi34SurfaceLifecycle() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        runCatching { setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT) }
    }
}

// Older SurfaceViews must receive their overlay flag before attachment. On Android 16
// and above the layer can change in place, keeping the decoder's output surface intact.
internal fun needsPreAttachOverlay(isOverlaySurface: Boolean, sdk: Int): Boolean =
    isOverlaySurface && sdk < 36

// Negative layers stay behind Compose controls. The inset must be above the main video.
internal fun tileCompositionOrder(isOverlaySurface: Boolean): Int = if (isOverlaySurface) -1 else -2

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AndroidPlatformVideoSurface(
    viewModel: MainViewModel,
    slotId: Int,
    aspectMode: VideoAspectMode,
    useTextureView: Boolean,
    isOverlaySurface: Boolean,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
    isMultiViewTile: Boolean = false,
) {
    val poolRev by viewModel.playerPoolRevision.collectAsStateWithLifecycle()
    val activeEngineBackend by viewModel.activeEngineBackendFlow.collectAsStateWithLifecycle()
    val isMultiViewSection by viewModel.isMultiViewSectionFlow.collectAsStateWithLifecycle()
    val slot = remember(poolRev, slotId) { viewModel.playerPool.getSlot(slotId) }
    val player = slot?.takeUnless { it.released }?.player
    val isSlotReleased = { slot?.released == true }
    // Only the single player's video plane participates in the activity's AFR policy.
    val frameRates = LocalVideoSurfaceFrameRates.current.takeIf {
        slotId == 0 && onBoundsChanged != null && !isOverlaySurface && !isMultiViewTile && !isMultiViewSection
    }
    val useLibMpvSurface = activeEngineBackend == AndroidMpvPlaybackEngine.BACKEND_NAME &&
        slotId == 0 &&
        !isMultiViewTile &&
        !isMultiViewSection

    if (useLibMpvSurface) {
        val mpvEngine = viewModel.mpvPlaybackEngine
        val spAspect by viewModel.singlePlayerAspectFlow.collectAsStateWithLifecycle()
        val mediaOverlayZOrder = needsPreAttachOverlay(isOverlaySurface, Build.VERSION.SDK_INT)
        // The rounded guide cards request composited output. libmpv still needs a native
        // SurfaceView, so match the 8dp card outline without changing the playback backend.
        val preview = useTextureView && !isOverlaySurface && onBoundsChanged == null
        val initialMargins = remember(viewModel) { viewModel.uiState.value.subUseMargins }
        val useMargins by remember(viewModel) {
            viewModel.uiState.map { it.subUseMargins }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = initialMargins)
        key(mpvEngine, slotId, mediaOverlayZOrder, preview) {
            VideoOutputFrame(
                modifier, aspectMode, spAspect.streamRatio(), onBoundsChanged,
                cropInView = false,
                nativeLetterbox = onBoundsChanged != null && !isOverlaySurface,
            ) { videoModifier ->
                AndroidView(
                    modifier = videoModifier,
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            applyApi34SurfaceLifecycle()
                            if (Build.VERSION.SDK_INT >= 36) {
                                compositionOrder = tileCompositionOrder(isOverlaySurface)
                            } else if (mediaOverlayZOrder) {
                                setZOrderMediaOverlay(true)
                            }
                            if (preview) {
                                val radius = 8f * resources.displayMetrics.density
                                outlineProvider = object : android.view.ViewOutlineProvider() {
                                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                                    }
                                }
                                clipToOutline = true
                            }
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            frameRates?.bind(holder)
                            mpvEngine.attachSurfaceView(slotId, this)
                        }
                    },
                    update = { view ->
                        if (Build.VERSION.SDK_INT >= 36) {
                            val order = tileCompositionOrder(isOverlaySurface)
                            if (view.compositionOrder != order) view.compositionOrder = order
                        }
                    },
                    onRelease = { view ->
                        frameRates?.unbind(view.holder)
                        mpvEngine.detachSurfaceView(slotId, view)
                    },
                )
            }
            LaunchedEffect(aspectMode, useMargins) {
                mpvEngine.setAspectMode(slotId, aspectMode, useMargins)
            }
        }
        return
    }

    val bypassAspectWrapper = shouldBypassSinglePlayerAspectWrapper(
        isOverlaySurface = isOverlaySurface,
        isMultiViewTile = isMultiViewTile,
        slotId = slotId,
        slotIsMultiView = slot?.isMultiViewMode == true,
        activeSectionIsMultiView = isMultiViewSection,
        onBoundsChanged = onBoundsChanged,
    )
    val compactRatio = if (useTextureView || bypassAspectWrapper) {
        // Tiles must never borrow slot zero's ratio. The parent already sizes FIT tiles
        // correctly before Media3 has a decoded size, so unknown ratios use the whole box.
        val ratio = rememberPlayerRatio(player, isSlotReleased())
        LaunchedEffect(player, aspectMode, useTextureView) {
            if (player != null && player.isSafeToTouch(isSlotReleased())) {
                player.videoScalingMode = videoScalingMode(aspectMode, cropInView = useTextureView)
            }
        }
        ratio
    } else null

    if (useTextureView) {
        // P0-08: On handheld TextureView paths, defer ExoPlayer.setVideoTextureView until
        // onSurfaceTextureAvailable (view.isAvailable == true) so MediaCodec never hops through
        // an intermediate PlaceholderSurface before receiving the real SurfaceTexture.
        val textureRef = remember { mutableStateOf<TextureView?>(null) }
        val attachedTexturePlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
        val pendingTexturePlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
        val latestSlotReleased by rememberUpdatedState(isSlotReleased)
        val bindTextureWhenAvailable: (TextureView, ExoPlayer?) -> Unit = bind@{ view, targetPlayer ->
            if (!view.isAvailable && pendingTexturePlayerRef.value === targetPlayer &&
                view.surfaceTextureListener != null
            ) return@bind
            pendingTexturePlayerRef.value = targetPlayer
            if (targetPlayer != null && targetPlayer.isSafeToTouch(isSlotReleased())) {
                if (view.isAvailable) {
                    if (attachedTexturePlayerRef.value !== targetPlayer) {
                        targetPlayer.safeSetVideoTextureView(view, isSlotReleased())
                        attachedTexturePlayerRef.value = targetPlayer
                    }
                } else {
                    view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) {
                            if (textureRef.value !== view || view.surfaceTextureListener !== this) return
                            view.surfaceTextureListener = null
                            val p = pendingTexturePlayerRef.value
                            if (p != null && p.isSafeToTouch(latestSlotReleased()) && attachedTexturePlayerRef.value !== p) {
                                p.safeSetVideoTextureView(view, latestSlotReleased())
                                attachedTexturePlayerRef.value = p
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture,
                            width: Int,
                            height: Int,
                        ) = Unit

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            }
        }
        DisposableEffect(player) {
            val tv = textureRef.value
            if (tv != null && player != null && attachedTexturePlayerRef.value !== player) {
                bindTextureWhenAvailable(tv, player)
            }
            onDispose {
                val view = textureRef.value
                pendingTexturePlayerRef.value = null
                if (view != null) {
                    if (attachedTexturePlayerRef.value == null) {
                        view.surfaceTextureListener = null
                    }
                    player?.safeClearVideoTextureView(view, isSlotReleased())
                }
                attachedTexturePlayerRef.value = null
            }
        }
        VideoOutputFrame(modifier, aspectMode, compactRatio, onBoundsChanged) { videoModifier ->
            AndroidView(
                modifier = videoModifier,
                factory = { ctx ->
                    TextureView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        textureRef.value = this
                        if (slot?.isMultiViewMode == true) {
                            slot.tileView = WeakReference(this)
                        }
                        bindTextureWhenAvailable(this, player)
                    }
                },
                update = { view ->
                    val needsAttach = textureRef.value !== view || attachedTexturePlayerRef.value !== player
                    textureRef.value = view
                    if (slot?.isMultiViewMode == true && slot.tileView?.get() !== view) {
                        slot.tileView = WeakReference(view)
                    }
                    if (needsAttach && player != null) {
                        bindTextureWhenAvailable(view, player)
                    }
                },
                onRelease = { view ->
                    if (slot != null && slot.tileView?.get() === view) slot.tileView = null
                    player?.safeClearVideoTextureView(view, isSlotReleased())
                    if (textureRef.value === view) {
                        pendingTexturePlayerRef.value = null
                        if (attachedTexturePlayerRef.value == null) view.surfaceTextureListener = null
                        textureRef.value = null
                        attachedTexturePlayerRef.value = null
                    }
                },
            )
        }
        return
    }


    if (bypassAspectWrapper) {
        val mediaOverlayZOrder = needsPreAttachOverlay(isOverlaySurface, Build.VERSION.SDK_INT)
        key(mediaOverlayZOrder) {
            val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
            val attachedBypassPlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
            DisposableEffect(player) {
                val sv = surfaceRef.value
                if (sv != null && player != null && attachedBypassPlayerRef.value !== player) {
                    player.safeSetVideoSurfaceView(sv, isSlotReleased())
                    attachedBypassPlayerRef.value = player
                }
                onDispose {
                    val view = surfaceRef.value
                    if (view != null) {
                        player?.safeClearVideoSurfaceView(view, isSlotReleased())
                    }
                    attachedBypassPlayerRef.value = null
                }
            }
            // A separate SurfaceView layer can show through sibling tiles on older Android.
            // Keep both inset and grid layers physically bounded by their tile.
            VideoOutputFrame(modifier, aspectMode, compactRatio, onBoundsChanged, cropInView = false) { videoModifier ->
                AndroidView(
                    modifier = videoModifier,
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            applyApi34SurfaceLifecycle()
                            if (Build.VERSION.SDK_INT >= 36) {
                                compositionOrder = tileCompositionOrder(isOverlaySurface)
                            }
                            if (mediaOverlayZOrder) {
                                setZOrderMediaOverlay(true)
                            }
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            surfaceRef.value = this
                            if (slot?.isMultiViewMode == true) {
                                slot.tileView = WeakReference(this)
                            }
                            player?.safeSetVideoSurfaceView(this, isSlotReleased())
                            attachedBypassPlayerRef.value = player
                        }
                    },
                    update = { view ->
                        if (Build.VERSION.SDK_INT >= 36) {
                            val order = tileCompositionOrder(isOverlaySurface)
                            if (view.compositionOrder != order) view.compositionOrder = order
                        }
                        val needsAttach = surfaceRef.value !== view || attachedBypassPlayerRef.value !== player
                        surfaceRef.value = view
                        if (slot?.isMultiViewMode == true && slot.tileView?.get() !== view) {
                            slot.tileView = WeakReference(view)
                        }
                        if (needsAttach && player != null) {
                            player.safeSetVideoSurfaceView(view, isSlotReleased())
                            attachedBypassPlayerRef.value = player
                        }
                    },
                    onRelease = { view ->
                        if (slot != null && slot.tileView?.get() === view) slot.tileView = null
                        player?.safeClearVideoSurfaceView(view, isSlotReleased())
                        if (surfaceRef.value === view) {
                            surfaceRef.value = null
                            attachedBypassPlayerRef.value = null
                        }
                    },
                )
            }
        }
        return
    }

    val spAspect by viewModel.singlePlayerAspectFlow.collectAsStateWithLifecycle()
    val initialAssPrefs = remember(viewModel) {
        viewModel.uiState.value.let { it.useLibassForAss to it.pgsHdrBrightnessPercent }
    }
    val assPrefs by remember(viewModel) {
        viewModel.uiState
            .map { it.useLibassForAss to it.pgsHdrBrightnessPercent }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialAssPrefs)
    val useLibassForAss = shouldMountAssOverlay(
        enabled = assPrefs.first,
        slotId = slotId,
        hasPlayerBounds = onBoundsChanged != null,
        isInsetOrTile = isOverlaySurface || isMultiViewTile || isMultiViewSection,
    )
    val subtitleSnapshot by NativeSubtitleCueBridge.slot0State.collectAsStateWithLifecycle()
    val assBrightnessPercent = subtitleBrightnessPercent(subtitleSnapshot.hdrFormat, assPrefs.second)
    val assController = viewModel.assOverlayController
    val assRenderRevision by assController.renderRevision.collectAsStateWithLifecycle()
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    val assOverlaySurfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    val attachedPlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(player) {
        val sv = surfaceRef.value
        if (sv != null && player != null && player.isSafeToTouch(isSlotReleased())) {
            if (attachedPlayerRef.value !== player) {
                player.safeSetVideoSurfaceView(sv, isSlotReleased())
                attachedPlayerRef.value = player
            }
            player.videoScalingMode = videoScalingMode(aspectMode)
        }
        onDispose {
            val view = surfaceRef.value
            if (view != null) {
                player?.safeClearVideoSurfaceView(view, isSlotReleased())
            }
            attachedPlayerRef.value = null
        }
    }
    fun releaseAssOverlay(view: SurfaceView) {
        if (assController.detachSurfaceView(view)) {
            viewModel.playerPool.bindAssOverlayController(null)
        }
        if (assOverlaySurfaceRef.value === view) assOverlaySurfaceRef.value = null
    }
    LaunchedEffect(useLibassForAss, assController, spAspect, aspectMode, assBrightnessPercent) {
        if (useLibassForAss) {
            if (spAspect.decodedWidth > 0 && spAspect.decodedHeight > 0) {
                assController.setVideoSize(
                    spAspect.decodedWidth,
                    spAspect.decodedHeight,
                    spAspect.streamRatio(),
                    cropToFill = aspectMode == VideoAspectMode.FILL,
                )
            }
            assController.setHdrBrightnessPercent(assBrightnessPercent)
        }
    }
    var assIsPlaying by remember(player) {
        mutableStateOf(player?.takeIf { it.isSafeToTouch(isSlotReleased()) }?.isPlaying == true)
    }
    var assTriggerEpoch by remember(player) { mutableIntStateOf(0) }
    DisposableEffect(useLibassForAss, player) {
        if (!useLibassForAss || player == null || !player.isSafeToTouch(isSlotReleased())) {
            assIsPlaying = false
            onDispose {}
        } else {
            assIsPlaying = runCatching { player.isPlaying }.getOrDefault(false)
            val listener = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    assIsPlaying = isPlaying
                    assTriggerEpoch++
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    assController.onSeek()
                    assTriggerEpoch++
                }

                override fun onTracksChanged(tracks: Tracks) {
                    assTriggerEpoch++
                }
            }
            runCatching { player.addListener(listener) }
            onDispose {
                if (player.isSafeToTouch(isSlotReleased())) {
                    runCatching { player.removeListener(listener) }
                }
            }
        }
    }
    LaunchedEffect(useLibassForAss, assController, player, assIsPlaying, assTriggerEpoch, assRenderRevision, assBrightnessPercent) {
        if (!useLibassForAss) return@LaunchedEffect
        if (!assController.isTrackLoaded) {
            // M165: Clear any previously painted ASS frame immediately when subtitles are turned
            // off or switched to a non-ASS track, even while playback is paused.
            assController.clearIfStale()
            return@LaunchedEffect
        }
        if (player == null || !player.isSafeToTouch(isSlotReleased())) {
            return@LaunchedEffect
        }
        fun renderCurrentAssFrame() {
            if (!player.isSafeToTouch(isSlotReleased())) return
            val posMs = runCatching { player.currentPosition }.getOrDefault(-1L)
            if (posMs >= 0L) assController.requestFallbackFrame(posMs, assIsPlaying)
        }
        // Always paint once on state/seek/pause/brightness/surface transitions.
        renderCurrentAssFrame()
        // PL-P1-4: Never run a 30 Hz polling loop when AssHandler's native videoTimeCallback is
        // actively driving frame renders; polling only runs for paused/direct-track fallback.
        if (!assIsPlaying || assController.isDrivenByNativeVideoTimeCallback) {
            return@LaunchedEffect
        }
        while (
            assIsPlaying &&
            assController.isTrackLoaded &&
            !assController.isDrivenByNativeVideoTimeCallback &&
            player.isSafeToTouch(isSlotReleased())
        ) {
            delay(if (assController.hasBoundAssHandler) 100L else 33L)
            if (assController.isDrivenByNativeVideoTimeCallback) break
            renderCurrentAssFrame()
        }
    }

    BoxWithConstraints(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = constraints.maxWidth.coerceAtLeast(1)
        val boxH = constraints.maxHeight.coerceAtLeast(1)
        val targetSize = videoOutputSize(boxW, boxH, aspectMode, spAspect.streamRatio())
        val wDp = with(density) { targetSize.width.toDp() }
        val hDp = with(density) { targetSize.height.toDp() }

        VideoOutputFrame(Modifier, aspectMode, spAspect.streamRatio(), onBoundsChanged) { videoModifier ->
            AndroidView(
                modifier = videoModifier,
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        applyApi34SurfaceLifecycle()
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        surfaceRef.value = this
                        frameRates?.bind(holder)
                        player?.safeSetVideoSurfaceView(this, isSlotReleased())
                        attachedPlayerRef.value = player
                    }
                },
                update = { view ->
                    val surfaceChanged = surfaceRef.value !== view || attachedPlayerRef.value !== player
                    surfaceRef.value = view
                    if (surfaceChanged && player != null && player.isSafeToTouch(isSlotReleased())) {
                        player.videoScalingMode = videoScalingMode(aspectMode)
                        player.safeSetVideoSurfaceView(view, isSlotReleased())
                        attachedPlayerRef.value = player
                    }
                },
                onRelease = { view ->
                    frameRates?.unbind(view.holder)
                    player?.safeClearVideoSurfaceView(view, isSlotReleased())
                    if (surfaceRef.value === view) {
                        surfaceRef.value = null
                        attachedPlayerRef.value = null
                    }
                },
            )
        }

        if (useLibassForAss) {
            // Isolated sibling transparent overlay SurfaceView for native libass ASS/SSA subtitles,
            // decoupled from tunneled Dolby Vision hardware video surfaces.
            AndroidView(
                modifier = Modifier.size(width = wDp, height = hDp),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        applyApi34SurfaceLifecycle()
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        assOverlaySurfaceRef.value = this
                        viewModel.playerPool.bindAssOverlayController(assController)
                        assController.attachSurfaceView(this)
                    }
                },
                update = { view ->
                    val needsAttach = assOverlaySurfaceRef.value !== view
                    assOverlaySurfaceRef.value = view
                    if (needsAttach) {
                        viewModel.playerPool.bindAssOverlayController(assController)
                        assController.attachSurfaceView(view)
                    }
                },
                onRelease = { view -> releaseAssOverlay(view) },
            )
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun subtitleBrightnessPercent(hdrFormat: String, requested: Int): Int =
    if (hdrFormat.isBlank() || hdrFormat.equals("SDR", ignoreCase = true)) {
        PgsMergeSubtitleParserFactory.MAX_BRIGHTNESS_PERCENT
    } else {
        PgsMergeSubtitleParserFactory.clampBrightnessPercent(requested)
    }

@androidx.annotation.OptIn(UnstableApi::class)
internal fun anchoredBitmapStart(anchorPosition: Float, length: Float, anchorType: Int): Float =
    when (anchorType) {
        Cue.ANCHOR_TYPE_END -> anchorPosition - length
        Cue.ANCHOR_TYPE_MIDDLE -> anchorPosition - length * 0.5f
        else -> anchorPosition
    }

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AndroidPlatformSubtitleOverlay(
    cues: List<TextCue>,
    captionStyle: CaptionStylePrefs,
    systemCaptionStyleEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val systemCaptioning = remember(context, systemCaptionStyleEnabled) {
        context.getSystemService(CaptioningManager::class.java)
    }
    var systemStyleRevision by remember(systemCaptioning) { mutableIntStateOf(0) }
    DisposableEffect(systemCaptioning, systemCaptionStyleEnabled) {
        val manager = systemCaptioning?.takeIf { systemCaptionStyleEnabled }
        val listener = object : CaptioningManager.CaptioningChangeListener() {
            override fun onEnabledChanged(enabled: Boolean) { systemStyleRevision++ }
            override fun onFontScaleChanged(fontScale: Float) { systemStyleRevision++ }
            override fun onUserStyleChanged(userStyle: CaptioningManager.CaptionStyle) { systemStyleRevision++ }
        }
        manager?.addCaptioningChangeListener(listener)
        onDispose { manager?.removeCaptioningChangeListener(listener) }
    }
    val activeSystemCaptioning = remember(systemCaptioning, systemCaptionStyleEnabled, systemStyleRevision) {
        systemCaptioning?.takeIf { systemCaptionStyleEnabled && it.isEnabled }
    }
    val activeSystemStyle = activeSystemCaptioning?.userStyle
    val activeSystemFontScale = activeSystemCaptioning?.fontScale
    val isHdr = LocalCaptionHdr.current
    val compatStyle = remember(normalizedStyle, activeSystemCaptioning, activeSystemStyle, systemStyleRevision, isHdr) {
        if (activeSystemCaptioning != null) {
            val system = CaptionStyleCompat.createFromCaptionStyle(activeSystemCaptioning.userStyle)
            if (!isHdr) system else CaptionStyleCompat(
                captionForegroundForOutput(system.foregroundColor, isHdr),
                system.backgroundColor,
                system.windowColor,
                system.edgeType,
                system.edgeColor,
                system.typeface,
            )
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
    val textSizeFraction = remember(normalizedStyle, activeSystemCaptioning, activeSystemFontScale) {
        if (activeSystemCaptioning != null && activeSystemFontScale != null) {
            SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * activeSystemFontScale.coerceIn(0.5f, 2.5f)
        } else {
            SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (normalizedStyle.textScalePercent / 100f)
        }
    }
    // Only cues emitted by the shared presentation queue are visible here. The current native
    // cue list can be ahead of the requested offset, or belong to the position before a seek.
    val nativeSnapshot by NativeSubtitleCueBridge.slot0State.collectAsStateWithLifecycle()
    val textMedia3Cues = remember(cues) {
        cues.mapNotNull { tc ->
            if (tc.text.isEmpty()) return@mapNotNull null
            Cue.Builder()
                .setText(tc.text)
                .apply {
                    tc.line?.let { setLine(it, Cue.LINE_TYPE_FRACTION) }
                    tc.position?.let { setPosition(it) }
                    tc.size?.let { setSize(it) }
                }
                .build()
        }
    }
    val bitmaps = remember(cues, nativeSnapshot.generation) {
        cues.mapNotNull { tc ->
            // An evicted image must never be replaced with a newer, mistimed image.
            tc.bitmapId?.let { NativeSubtitleCueBridge.bitmap(it, nativeSnapshot.generation) }
        }
    }
    val scale = PgsMergeSubtitleParserFactory.computeBrightnessScale(
        subtitleBrightnessPercent(nativeSnapshot.hdrFormat, nativeSnapshot.pgsHdrBrightnessPercent),
    )
    val bitmapModifier = if (bitmaps.isEmpty()) modifier else modifier.drawWithCache {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (scale < 1f) {
            paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(scale, scale, scale, 1f) })
        }
        val destinations = bitmaps.map { cue ->
            val bitmap = requireNotNull(cue.bitmap)
            val width = cue.size.takeIf { it != Cue.DIMEN_UNSET }?.times(size.width) ?: bitmap.width.toFloat()
            val height = cue.bitmapHeight.takeIf { it != Cue.DIMEN_UNSET }?.times(size.height)
                ?: (width * bitmap.height / bitmap.width)
            val x = cue.position.takeIf { it != Cue.DIMEN_UNSET }?.times(size.width)
                ?.let { anchoredBitmapStart(it, width, cue.positionAnchor) } ?: (size.width - width) / 2f
            val y = cue.line.takeIf { it != Cue.DIMEN_UNSET }?.times(size.height)
                ?.let { anchoredBitmapStart(it, height, cue.lineAnchor) } ?: size.height - height
            bitmap to android.graphics.RectF(x, y, x + width, y + height)
        }
        onDrawBehind {
            // Apply the filter to the subtitle pixels only. No fullscreen hardware layer.
            val canvas = drawContext.canvas.nativeCanvas
            for ((bitmap, rect) in destinations) {
                if (!bitmap.isRecycled) canvas.drawBitmap(bitmap, null, rect, paint)
            }
        }
    }
    val appliedOverlayState = remember { SubtitleOverlayAppliedState() }

    AndroidView(
        modifier = bitmapModifier,
        factory = { ctx ->
            SubtitleView(ctx).apply {
                setApplyEmbeddedStyles(false)
                setApplyEmbeddedFontSizes(false)
                setStyle(compatStyle)
                setFractionalTextSize(textSizeFraction)
                setCues(textMedia3Cues)
                appliedOverlayState.record(
                    view = this,
                    style = compatStyle,
                    textSizeFraction = textSizeFraction,
                    cues = textMedia3Cues,
                )
            }
        },
        update = { view ->
            // PL-P2-1: Diff every SubtitleView property before mutating so parent recompositions
            // do not cause redundant invalidations or repeated text layout.
            val viewChanged = appliedOverlayState.lastView !== view
            if (viewChanged) {
                view.setApplyEmbeddedStyles(false)
                view.setApplyEmbeddedFontSizes(false)
            }
            if (viewChanged || appliedOverlayState.lastStyle != compatStyle) {
                view.setStyle(compatStyle)
            }
            if (viewChanged || appliedOverlayState.lastTextSizeFraction != textSizeFraction) {
                view.setFractionalTextSize(textSizeFraction)
            }
            if (viewChanged || appliedOverlayState.lastCues != textMedia3Cues) {
                view.setCues(textMedia3Cues)
            }
            appliedOverlayState.record(
                view = view,
                style = compatStyle,
                textSizeFraction = textSizeFraction,
                cues = textMedia3Cues,
            )
        },
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
private class SubtitleOverlayAppliedState {
    var lastView: SubtitleView? = null
    var lastStyle: CaptionStyleCompat? = null
    var lastTextSizeFraction: Float = Float.NaN
    var lastCues: List<Cue>? = null

    fun record(
        view: SubtitleView,
        style: CaptionStyleCompat,
        textSizeFraction: Float,
        cues: List<Cue>,
    ) {
        lastView = view
        lastStyle = style
        lastTextSizeFraction = textSizeFraction
        lastCues = cues
    }
}

internal fun clampSavedRecordingSeekPositionMs(
    requestedPositionMs: Long,
    partDurationMs: Long,
    isLastPart: Boolean,
): Long {
    val nonNegative = requestedPositionMs.coerceAtLeast(0L)
    if (partDurationMs <= 0L) return nonNegative
    val maxPos = if (isLastPart && partDurationMs > 1_000L) {
        partDurationMs - 1_000L
    } else {
        (partDurationMs - 1L).coerceAtLeast(0L)
    }
    return nonNegative.coerceAtMost(maxPos)
}

@androidx.annotation.OptIn(UnstableApi::class)
class AndroidSavedRecordingPlayer(
    internal val exoPlayer: ExoPlayer,
    private val appContext: android.content.Context? = null,
) : PlatformSavedRecordingPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timelineWindow = Timeline.Window()
    private var cachedPartDurations: List<Long>? = null
    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()
    private val availableTracks = MutableStateFlow(SavedRecordingTracks())
    override val tracks: StateFlow<SavedRecordingTracks> = availableTracks.asStateFlow()
    private val _videoAspectRatio = MutableStateFlow<Float?>(null)
    internal val videoAspectRatioFlow: StateFlow<Float?> = _videoAspectRatio.asStateFlow()
    private var released = false
    override val displayAspectRatio: Float?
        get() = if (isPlayerReleased) null else exoPlayer.videoSize.displayRatio()

    override fun selectTrack(type: TrackType, option: MediaTrackOption?) {
        if (isPlayerReleased) return
        val kind = when (type) {
            TrackType.AUDIO -> C.TRACK_TYPE_AUDIO
            TrackType.TEXT -> C.TRACK_TYPE_TEXT
            else -> return
        }
        val builder = exoPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(kind)
            .setTrackTypeDisabled(kind, type == TrackType.TEXT && option == null)
        if (option != null) {
            // A recording can roll over to another part while the menu is open.
            val choices = if (type == TrackType.AUDIO) tracks.value.audio else tracks.value.subtitles
            if (option !in choices) return
            val group = exoPlayer.currentTracks.groups.getOrNull(option.groupIndex) ?: return
            if (group.type != kind || option.trackIndex !in 0 until group.length || !group.isTrackSupported(option.trackIndex)) return
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        }
        exoPlayer.trackSelectionParameters = builder.build()
    }

    internal val isPlayerReleased: Boolean
        get() = released || exoPlayer.isReleased

    private val positionTicker = object : Runnable {
        override fun run() {
            if (isPlayerReleased) return
            publishState()
            if (!isPlayerReleased && exoPlayer.isPlaying) {
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            val context = appContext ?: return
            if (isPlayerReleased) return
            availableTracks.value = SavedRecordingTracks(
                audio = tracks.mediaTrackOptions(context, C.TRACK_TYPE_AUDIO),
                subtitles = tracks.mediaTrackOptions(context, C.TRACK_TYPE_TEXT),
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            publishState(hasErrorOverride = true)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            cachedPartDurations = null
            publishState()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            publishState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            mainHandler.removeCallbacks(positionTicker)
            publishState()
            if (isPlaying && !released) {
                mainHandler.postDelayed(positionTicker, 250L)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            publishState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            publishState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (isPlayerReleased) return
            _videoAspectRatio.value = videoSize.displayRatio()
        }
    }

    init {
        _videoAspectRatio.value = if (isPlayerReleased) null else exoPlayer.videoSize.displayRatio()
        exoPlayer.addListener(listener)
    }

    private fun extractPartDurations(timeline: Timeline): List<Long> {
        val count = timeline.windowCount
        if (count <= 0) return emptyList()
        val out = ArrayList<Long>(count)
        for (i in 0 until count) {
            timeline.getWindow(i, timelineWindow)
            val d = timelineWindow.durationMs
            out += if (d != C.TIME_UNSET && d > 0L) d else 0L
        }
        return out
    }

    private fun publishState(hasErrorOverride: Boolean? = null) {
        if (isPlayerReleased) return
        val pbState = exoPlayer.playbackState
        val hasErr = hasErrorOverride ?: (exoPlayer.playerError != null)
        val partDurations = cachedPartDurations ?: extractPartDurations(exoPlayer.currentTimeline)
            .also { cachedPartDurations = it }
        val partCount = partDurations.size.coerceAtLeast(exoPlayer.mediaItemCount).coerceAtLeast(1)
        val curPart = exoPlayer.currentMediaItemIndex.coerceIn(0, partCount - 1)
        val curPos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val curDur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        _state.value = SavedRecordingPlaybackState(
            isPlaying = exoPlayer.isPlaying,
            isBuffering = pbState == Player.STATE_BUFFERING,
            isEnded = pbState == Player.STATE_ENDED,
            hasError = hasErr,
            currentPartIndex = curPart,
            currentPositionMs = curPos,
            durationMs = curDur,
            partDurationsMs = partDurations,
            playWhenReady = exoPlayer.playWhenReady,
        )
    }

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
        if (isPlayerReleased) return
        cachedPartDurations = null
        val items = uriStrings.map { MediaItem.fromUri(it.toUri()) }
        val startPart = startPartIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val startPos = startPositionMs.coerceAtLeast(0L)
        if (startPart > 0 || startPos > 0L) {
            exoPlayer.setMediaItems(items, startPart, startPos)
        } else {
            exoPlayer.setMediaItems(items)
        }
        publishState()
    }

    override fun appendMediaItems(uriStrings: List<String>) {
        if (isPlayerReleased || uriStrings.isEmpty()) return
        // M117: Match desktop dedup so a transient lead-part shift never appends a duplicate part.
        val existingUris = HashSet<String>(exoPlayer.mediaItemCount)
        for (i in 0 until exoPlayer.mediaItemCount) {
            exoPlayer.getMediaItemAt(i).localConfiguration?.uri?.toString()?.let(existingUris::add)
        }
        var appended = false
        uriStrings.forEach { raw ->
            if (isPlayerReleased) return
            if (existingUris.add(raw)) {
                cachedPartDurations = null
                exoPlayer.addMediaItem(MediaItem.fromUri(raw.toUri()))
                appended = true
            }
        }
        if (appended) {
            publishState()
        }
    }

    override fun prepareAndPlay() {
        if (isPlayerReleased) return
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        publishState()
    }

    override fun play() {
        if (isPlayerReleased) return
        exoPlayer.play()
        publishState()
    }

    override fun pause() {
        if (isPlayerReleased) return
        exoPlayer.pause()
        publishState()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (isPlayerReleased) return
        exoPlayer.playWhenReady = playWhenReady
        publishState()
    }

    override fun seekTo(partIndex: Int, positionMs: Long) {
        if (isPlayerReleased) return
        val itemCount = exoPlayer.mediaItemCount
        if (itemCount <= 0) return
        val safePart = partIndex.coerceIn(0, itemCount - 1)
        val timeline = exoPlayer.currentTimeline
        val partDurationMs = if (safePart in 0 until timeline.windowCount) {
            timeline.getWindow(safePart, timelineWindow).durationMs
                .takeIf { it != C.TIME_UNSET && it > 0L }
                ?: 0L
        } else if (safePart == exoPlayer.currentMediaItemIndex) {
            exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        } else {
            0L
        }
        val safePos = clampSavedRecordingSeekPositionMs(
            requestedPositionMs = positionMs,
            partDurationMs = partDurationMs,
            isLastPart = safePart == itemCount - 1,
        )
        exoPlayer.seekTo(safePart, safePos)
        publishState()
    }

    override fun setPlaybackSpeed(speed: Float) {
        if (isPlayerReleased) return
        runCatching { exoPlayer.setPlaybackSpeed(speed) }
    }

    override fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(positionTicker)
        if (!exoPlayer.isReleased) {
            runCatching { exoPlayer.removeListener(listener) }
            runCatching { exoPlayer.release() }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AndroidPlatformSavedVideoSurface(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
) {
    val savedPlayer = player as? AndroidSavedRecordingPlayer
    val androidPlayer = savedPlayer?.exoPlayer
    val isSavedPlayerReleased = { savedPlayer?.isPlayerReleased == true }
    val videoRatio = rememberPlayerRatio(androidPlayer, isSavedPlayerReleased()) ?: (16f / 9f)
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    val attachedSavedPlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }

    DisposableEffect(androidPlayer) {
        val sv = surfaceRef.value
        if (sv != null && androidPlayer != null && androidPlayer.isSafeToTouch(isSavedPlayerReleased()) &&
            attachedSavedPlayerRef.value !== androidPlayer
        ) {
            androidPlayer.safeSetVideoSurfaceView(sv, isSavedPlayerReleased())
            attachedSavedPlayerRef.value = androidPlayer
            runCatching { androidPlayer.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT }
        }
        onDispose {
            val view = surfaceRef.value
            if (view != null) {
                androidPlayer?.safeClearVideoSurfaceView(view, isSavedPlayerReleased())
            }
            attachedSavedPlayerRef.value = null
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
        val targetSize = videoOutputSize(boxW, boxH, VideoAspectMode.FIT, videoRatio)
        val wDp = with(density) { targetSize.width.toDp() }
        val hDp = with(density) { targetSize.height.toDp() }

        AndroidView(
            modifier = Modifier.size(width = wDp, height = hDp),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    applyApi34SurfaceLifecycle()
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    surfaceRef.value = this
                    androidPlayer?.takeIf { it.isSafeToTouch(isSavedPlayerReleased()) }?.let { active ->
                        runCatching { active.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT }
                        active.safeSetVideoSurfaceView(this, isSavedPlayerReleased())
                        attachedSavedPlayerRef.value = active
                    }
                }
            },
            update = { view ->
                val needsAttach = surfaceRef.value !== view || attachedSavedPlayerRef.value !== androidPlayer
                surfaceRef.value = view
                if (needsAttach && androidPlayer != null && androidPlayer.isSafeToTouch(isSavedPlayerReleased())) {
                    androidPlayer.safeSetVideoSurfaceView(view, isSavedPlayerReleased())
                    attachedSavedPlayerRef.value = androidPlayer
                    runCatching { androidPlayer.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT }
                }
            },
            onRelease = { view ->
                androidPlayer?.safeClearVideoSurfaceView(view, isSavedPlayerReleased())
                if (surfaceRef.value === view) {
                    surfaceRef.value = null
                    attachedSavedPlayerRef.value = null
                }
            },
        )
        if (androidPlayer != null && androidPlayer.isSafeToTouch(isSavedPlayerReleased())) {
            SavedRecordingCaptions(androidPlayer, Modifier.size(width = wDp, height = hDp))
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SavedRecordingCaptions(player: ExoPlayer, modifier: Modifier) {
    var cues by remember(player) { mutableStateOf<List<Cue>>(emptyList()) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                cues = cueGroup.cues
            }
        }
        if (!player.isReleased) {
            player.addListener(listener)
            cues = player.currentCues.cues
        }
        onDispose {
            if (!player.isReleased) player.removeListener(listener)
        }
    }
    if (cues.isNotEmpty()) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                SubtitleView(context).apply {
                    setUserDefaultStyle()
                    setUserDefaultTextSize()
                }
            },
            update = { it.setCues(cues) },
            onRelease = { it.setCues(null) },
        )
    }
}
