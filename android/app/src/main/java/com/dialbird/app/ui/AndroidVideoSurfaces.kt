package com.dialbird.app.ui

import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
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
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.dialbird.app.MainViewModel
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.NativeSubtitleCueBridge
import com.dialbird.app.player.PgsMergeSubtitleParserFactory
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoAspectMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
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

internal data class SurfaceResizeSyncKey(
    val widthPx: Int,
    val heightPx: Int,
    val aspectKey: String,
)

internal fun shouldSyncSurfaceBoundsTransition(
    previous: SurfaceResizeSyncKey?,
    current: SurfaceResizeSyncKey,
): Boolean {
    if (previous == null) return false
    if (current.widthPx <= 0 || current.heightPx <= 0) return false
    return previous.widthPx != current.widthPx ||
        previous.heightPx != current.heightPx ||
        previous.aspectKey != current.aspectKey
}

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

/**
 * `PL-P1-11`: Compose `AndroidView` layout already updates `SurfaceView` geometry cleanly
 * alongside API 34+ `SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT`. The previous empty
 * `SurfaceControl.Transaction()` leaked native handles (never closed) while triggering redundant
 * `requestLayout()`/`invalidate()` churn inside `AndroidView.update`. Retained as a safe no-op
 * helper preserving binary/source compatibility.
 */
internal fun syncSurfaceBoundsTransitionApi34(
    view: SurfaceView,
    previousKey: SurfaceResizeSyncKey?,
    currentKey: SurfaceResizeSyncKey,
): Boolean {
    if (!shouldSyncSurfaceBoundsTransition(previousKey, currentKey)) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
    if (!view.isAttachedToWindow) return false
    return false
}

private fun SurfaceView.syncResizeIfNeeded(
    lastSyncKey: MutableState<SurfaceResizeSyncKey?>,
    widthPx: Int,
    heightPx: Int,
    aspectKey: String,
) {
    val current = SurfaceResizeSyncKey(widthPx, heightPx, aspectKey)
    val prev = lastSyncKey.value
    if (prev != current) {
        syncSurfaceBoundsTransitionApi34(this, prev, current)
        lastSyncKey.value = current
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AndroidPlatformVideoSurface(
    viewModel: MainViewModel,
    slotId: Int,
    aspectMode: VideoAspectMode,
    useTextureView: Boolean,
    isOverlaySurface: Boolean,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    isMultiViewTile: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val poolRev by viewModel.playerPoolRevision.collectAsStateWithLifecycle()
    val activeEngineBackend by viewModel.activeEngineBackendFlow.collectAsStateWithLifecycle()
    val isMultiViewSection by viewModel.isMultiViewSectionFlow.collectAsStateWithLifecycle()
    val slot = remember(poolRev, slotId) { viewModel.playerPool.getSlot(slotId) }
    val player = slot?.takeUnless { it.released }?.player
    val isSlotReleased = { slot?.released == true }
    val useLibMpvSurface = activeEngineBackend == AndroidMpvPlaybackEngine.BACKEND_NAME &&
        slotId == 0 &&
        !isMultiViewTile &&
        !isMultiViewSection

    if (useLibMpvSurface) {
        val mpvEngine = viewModel.mpvPlaybackEngine
        if (isOverlaySurface) {
            val mpvSurfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
            DisposableEffect(mpvEngine, slotId) {
                val sv = mpvSurfaceRef.value
                if (sv != null) {
                    mpvEngine.attachSurfaceView(slotId, sv)
                }
                onDispose {
                    val view = mpvSurfaceRef.value
                    if (view != null) {
                        mpvEngine.detachSurfaceView(slotId, view)
                    }
                }
            }
            AndroidView(
                modifier = modifier.clipToBounds(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        applyApi34SurfaceLifecycle()
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        mpvSurfaceRef.value = this
                        mpvEngine.attachSurfaceView(slotId, this)
                    }
                },
                update = { view ->
                    if (mpvSurfaceRef.value !== view) {
                        mpvSurfaceRef.value = view
                        mpvEngine.attachSurfaceView(slotId, view)
                    }
                },
                onRelease = { view ->
                    mpvEngine.detachSurfaceView(slotId, view)
                    if (mpvSurfaceRef.value === view) {
                        mpvSurfaceRef.value = null
                    }
                },
            )
            return
        }

        val spAspect by viewModel.singlePlayerAspectFlow.collectAsStateWithLifecycle()
        val mpvSurfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
        val attachedMpvSurfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
        DisposableEffect(mpvEngine, slotId) {
            val sv = mpvSurfaceRef.value
            if (sv != null && attachedMpvSurfaceRef.value !== sv) {
                mpvEngine.attachSurfaceView(slotId, sv)
                attachedMpvSurfaceRef.value = sv
            }
            mpvEngine.setAspectMode(slotId, aspectMode)
            onDispose {
                val view = mpvSurfaceRef.value
                if (view != null) {
                    mpvEngine.detachSurfaceView(slotId, view)
                }
                attachedMpvSurfaceRef.value = null
            }
        }
        LaunchedEffect(mpvEngine, slotId, aspectMode) {
            mpvEngine.setAspectMode(slotId, aspectMode)
        }

        BoxWithConstraints(
            modifier = modifier.clipToBounds(),
            contentAlignment = Alignment.Center,
        ) {
            val density = LocalDensity.current
            val boxW = constraints.maxWidth.coerceAtLeast(1)
            val boxH = constraints.maxHeight.coerceAtLeast(1)
            val streamRatio = when {
                spAspect.displayAspectRatio in 0.4f..3.2f -> spAspect.displayAspectRatio
                spAspect.decodedWidth > 0 && spAspect.decodedHeight > 0 ->
                    (spAspect.decodedWidth.toFloat() / spAspect.decodedHeight.toFloat()).coerceIn(0.4f, 3.2f)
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
            val lastSyncKey = remember { mutableStateOf<SurfaceResizeSyncKey?>(null) }
            val lastAppliedMpvAspect = remember { mutableStateOf<VideoAspectMode?>(null) }

            AndroidView(
                modifier = Modifier
                    .size(width = wDp, height = hDp)
                    .onGloballyPositioned { coordinates ->
                        if (onBoundsChanged != null) {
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
                    },
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        applyApi34SurfaceLifecycle()
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        mpvSurfaceRef.value = this
                        lastSyncKey.value = SurfaceResizeSyncKey(
                            widthPx = targetSize.width,
                            heightPx = targetSize.height,
                            aspectKey = "${aspectMode.name}:$streamRatio",
                        )
                        mpvEngine.attachSurfaceView(slotId, this)
                        attachedMpvSurfaceRef.value = this
                        mpvEngine.setAspectMode(slotId, aspectMode)
                        lastAppliedMpvAspect.value = aspectMode
                    }
                },
                update = { view ->
                    val surfaceChanged = mpvSurfaceRef.value !== view || attachedMpvSurfaceRef.value !== view
                    mpvSurfaceRef.value = view
                    view.syncResizeIfNeeded(
                        lastSyncKey = lastSyncKey,
                        widthPx = targetSize.width,
                        heightPx = targetSize.height,
                        aspectKey = "${aspectMode.name}:$streamRatio",
                    )
                    if (surfaceChanged) {
                        mpvEngine.attachSurfaceView(slotId, view)
                        attachedMpvSurfaceRef.value = view
                    }
                    if (surfaceChanged || lastAppliedMpvAspect.value != aspectMode) {
                        mpvEngine.setAspectMode(slotId, aspectMode)
                        lastAppliedMpvAspect.value = aspectMode
                    }
                },
                onRelease = { view ->
                    mpvEngine.detachSurfaceView(slotId, view)
                    if (mpvSurfaceRef.value === view) {
                        mpvSurfaceRef.value = null
                    }
                },
            )
        }
        return
    }

    if (useTextureView) {
        // P0-08: On handheld TextureView paths, defer ExoPlayer.setVideoTextureView until
        // onSurfaceTextureAvailable (view.isAvailable == true) so MediaCodec never hops through
        // an intermediate PlaceholderSurface before receiving the real SurfaceTexture.
        val textureRef = remember { mutableStateOf<TextureView?>(null) }
        val attachedTexturePlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
        val pendingTexturePlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
        val bindTextureWhenAvailable: (TextureView, ExoPlayer?) -> Unit = { view, targetPlayer ->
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
                            view.surfaceTextureListener = null
                            val p = pendingTexturePlayerRef.value
                            if (p != null && p.isSafeToTouch(isSlotReleased()) && attachedTexturePlayerRef.value !== p) {
                                p.safeSetVideoTextureView(view, isSlotReleased())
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
        AndroidView(
            modifier = modifier.clipToBounds(),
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
                pendingTexturePlayerRef.value = null
                if (attachedTexturePlayerRef.value == null) {
                    view.surfaceTextureListener = null
                }
                player?.safeClearVideoTextureView(view, isSlotReleased())
                if (textureRef.value === view) {
                    textureRef.value = null
                }
                attachedTexturePlayerRef.value = null
            },
        )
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
            AndroidView(
                modifier = modifier.clipToBounds(),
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
                    }
                    attachedBypassPlayerRef.value = null
                },
            )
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
    val useLibassForAss = assPrefs.first && slotId == 0 && !isOverlaySurface && !isMultiViewTile && !isMultiViewSection
    val assBrightnessPercent = assPrefs.second
    val assController = viewModel.assOverlayController
    val assRenderRevision by assController.renderRevision.collectAsStateWithLifecycle()
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    val assOverlaySurfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    val attachedPlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
    val appliedScalingAspectRef = remember { mutableStateOf<VideoAspectMode?>(null) }
    DisposableEffect(player) {
        val sv = surfaceRef.value
        if (sv != null && player != null && player.isSafeToTouch(isSlotReleased())) {
            if (attachedPlayerRef.value !== player) {
                player.safeSetVideoSurfaceView(sv, isSlotReleased())
                attachedPlayerRef.value = player
            }
            if (appliedScalingAspectRef.value != aspectMode) {
                runCatching {
                    player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                        C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                    } else {
                        C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                    }
                    appliedScalingAspectRef.value = aspectMode
                }
            }
        }
        onDispose {
            val view = surfaceRef.value
            if (view != null) {
                player?.safeClearVideoSurfaceView(view, isSlotReleased())
            }
            attachedPlayerRef.value = null
            appliedScalingAspectRef.value = null
        }
    }
    LaunchedEffect(player, aspectMode) {
        if (player != null && player.isSafeToTouch(isSlotReleased())) {
            runCatching {
                player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                    C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                } else {
                    C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                }
            }
        }
    }
    DisposableEffect(useLibassForAss, assController, viewModel.playerPool) {
        if (useLibassForAss) {
            viewModel.playerPool.bindAssOverlayController(assController)
            assOverlaySurfaceRef.value?.let { assController.attachSurfaceView(it) }
        } else {
            viewModel.playerPool.bindAssOverlayController(null)
            assController.detachSurfaceView()
        }
        onDispose {
            viewModel.playerPool.bindAssOverlayController(null)
            assController.detachSurfaceView()
        }
    }
    LaunchedEffect(useLibassForAss, assController, spAspect.decodedWidth, spAspect.decodedHeight, assBrightnessPercent) {
        if (useLibassForAss) {
            if (spAspect.decodedWidth > 0 && spAspect.decodedHeight > 0) {
                assController.setVideoSize(spAspect.decodedWidth, spAspect.decodedHeight)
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
        if (!useLibassForAss || !assController.isTrackLoaded) {
            // M165: Clear any previously painted ASS frame immediately when subtitles are turned
            // off or switched to a non-ASS track, even while playback is paused.
            assController.clearIfStale()
            return@LaunchedEffect
        }
        if (player == null || !player.isSafeToTouch(isSlotReleased())) {
            return@LaunchedEffect
        }
        suspend fun renderCurrentAssFrame() {
            if (!player.isSafeToTouch(isSlotReleased())) return
            val posMs = runCatching { player.currentPosition }.getOrDefault(-1L)
            if (posMs >= 0L) {
                withContext(Dispatchers.Default) {
                    if (assController.isTrackLoaded) {
                        assController.renderAtTimeMs(posMs)
                    }
                }
            }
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
        val streamRatio = when {
            spAspect.displayAspectRatio in 0.4f..3.2f -> spAspect.displayAspectRatio
            spAspect.decodedWidth > 0 && spAspect.decodedHeight > 0 ->
                (spAspect.decodedWidth.toFloat() / spAspect.decodedHeight.toFloat()).coerceIn(0.4f, 3.2f)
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
        val lastVideoSyncKey = remember { mutableStateOf<SurfaceResizeSyncKey?>(null) }
        val lastAssSyncKey = remember { mutableStateOf<SurfaceResizeSyncKey?>(null) }

        AndroidView(
            modifier = Modifier
                .size(width = wDp, height = hDp)
                .onGloballyPositioned { coordinates ->
                    if (onBoundsChanged != null) {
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
                },
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    applyApi34SurfaceLifecycle()
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    surfaceRef.value = this
                    lastVideoSyncKey.value = SurfaceResizeSyncKey(
                        widthPx = targetSize.width,
                        heightPx = targetSize.height,
                        aspectKey = "${aspectMode.name}:$streamRatio",
                    )
                    player?.safeSetVideoSurfaceView(this, isSlotReleased())
                    attachedPlayerRef.value = player
                }
            },
            update = { view ->
                val surfaceChanged = surfaceRef.value !== view || attachedPlayerRef.value !== player
                surfaceRef.value = view
                view.syncResizeIfNeeded(
                    lastSyncKey = lastVideoSyncKey,
                    widthPx = targetSize.width,
                    heightPx = targetSize.height,
                    aspectKey = "${aspectMode.name}:$streamRatio",
                )
                if (player != null && player.isSafeToTouch(isSlotReleased())) {
                    if (surfaceChanged) {
                        player.safeSetVideoSurfaceView(view, isSlotReleased())
                        attachedPlayerRef.value = player
                    }
                    if (surfaceChanged || appliedScalingAspectRef.value != aspectMode) {
                        runCatching {
                            player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                                C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                            } else {
                                C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                            }
                            appliedScalingAspectRef.value = aspectMode
                        }
                    }
                }
            },
            onRelease = { view ->
                player?.safeClearVideoSurfaceView(view, isSlotReleased())
                if (surfaceRef.value === view) {
                    surfaceRef.value = null
                }
            },
        )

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
                        lastAssSyncKey.value = SurfaceResizeSyncKey(
                            widthPx = targetSize.width,
                            heightPx = targetSize.height,
                            aspectKey = "${aspectMode.name}:$streamRatio",
                        )
                        assController.attachSurfaceView(this)
                    }
                },
                update = { view ->
                    val needsAttach = assOverlaySurfaceRef.value !== view
                    assOverlaySurfaceRef.value = view
                    view.syncResizeIfNeeded(
                        lastSyncKey = lastAssSyncKey,
                        widthPx = targetSize.width,
                        heightPx = targetSize.height,
                        aspectKey = "${aspectMode.name}:$streamRatio",
                    )
                    if (needsAttach) {
                        assController.attachSurfaceView(view)
                    }
                },
                onRelease = { view ->
                    assController.detachSurfaceView()
                    if (assOverlaySurfaceRef.value === view) {
                        assOverlaySurfaceRef.value = null
                    }
                },
            )
        }
    }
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
    val activeSystemCaptioning = systemCaptioning?.takeIf { systemCaptionStyleEnabled && it.isEnabled }
    val activeSystemStyle = activeSystemCaptioning?.userStyle
    val activeSystemFontScale = activeSystemCaptioning?.fontScale
    val compatStyle = remember(normalizedStyle, activeSystemCaptioning, activeSystemStyle) {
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
    val textMedia3Cues = remember(cues) {
        cues.map { tc ->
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
    val nativeSnapshot by NativeSubtitleCueBridge.slot0State.collectAsStateWithLifecycle()
    val effectiveCues = if (nativeSnapshot.isMedia3Slot0Active &&
        (nativeSnapshot.cues.isNotEmpty() || cues.isEmpty())
    ) {
        nativeSnapshot.cues
    } else {
        textMedia3Cues
    }
    val hasBitmapCues = remember(effectiveCues) {
        effectiveCues.any { it.bitmap != null }
    }
    val shouldDimBitmaps = hasBitmapCues &&
        !nativeSnapshot.hdrFormat.equals("SDR", ignoreCase = true) &&
        nativeSnapshot.pgsHdrBrightnessPercent < PgsMergeSubtitleParserFactory.MAX_BRIGHTNESS_PERCENT
    val hdrDimScale = if (shouldDimBitmaps) {
        PgsMergeSubtitleParserFactory.computeBrightnessScale(nativeSnapshot.pgsHdrBrightnessPercent)
    } else {
        1f
    }
    val hdrDimPaint = remember { Paint() }
    val lastAppliedScale = remember { mutableFloatStateOf(1f) }
    val appliedOverlayState = remember { SubtitleOverlayAppliedState() }
    val applyHdrDimLayer: (SubtitleView) -> Unit = { view ->
        if (shouldDimBitmaps) {
            val filterChanged = lastAppliedScale.floatValue != hdrDimScale || hdrDimPaint.colorFilter == null
            if (filterChanged) {
                hdrDimPaint.colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            hdrDimScale, 0f, 0f, 0f, 0f,
                            0f, hdrDimScale, 0f, 0f, 0f,
                            0f, 0f, hdrDimScale, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    ),
                )
                lastAppliedScale.floatValue = hdrDimScale
            }
            if (view.layerType != View.LAYER_TYPE_HARDWARE) {
                view.setLayerType(View.LAYER_TYPE_HARDWARE, hdrDimPaint)
            } else if (filterChanged) {
                view.setLayerPaint(hdrDimPaint)
            }
        } else {
            if (view.layerType != View.LAYER_TYPE_NONE) {
                view.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            lastAppliedScale.floatValue = 1f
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
                applyHdrDimLayer(this)
                setCues(effectiveCues)
                appliedOverlayState.record(
                    view = this,
                    style = compatStyle,
                    textSizeFraction = textSizeFraction,
                    shouldDimBitmaps = shouldDimBitmaps,
                    hdrDimScale = hdrDimScale,
                    cues = effectiveCues,
                )
            }
        },
        update = { view ->
            // PL-P2-1: Diff every SubtitleView property before mutating so parent recompositions
            // do not cause redundant invalidations or LAYER_TYPE_HARDWARE GPU uploads.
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
            if (viewChanged ||
                appliedOverlayState.lastShouldDimBitmaps != shouldDimBitmaps ||
                appliedOverlayState.lastHdrDimScale != hdrDimScale
            ) {
                applyHdrDimLayer(view)
            }
            if (viewChanged || appliedOverlayState.lastCues != effectiveCues) {
                view.setCues(effectiveCues)
            }
            appliedOverlayState.record(
                view = view,
                style = compatStyle,
                textSizeFraction = textSizeFraction,
                shouldDimBitmaps = shouldDimBitmaps,
                hdrDimScale = hdrDimScale,
                cues = effectiveCues,
            )
        },
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
private class SubtitleOverlayAppliedState {
    var lastView: SubtitleView? = null
    var lastStyle: CaptionStyleCompat? = null
    var lastTextSizeFraction: Float = Float.NaN
    var lastShouldDimBitmaps: Boolean = false
    var lastHdrDimScale: Float = Float.NaN
    var lastCues: List<Cue>? = null

    fun record(
        view: SubtitleView,
        style: CaptionStyleCompat,
        textSizeFraction: Float,
        shouldDimBitmaps: Boolean,
        hdrDimScale: Float,
        cues: List<Cue>,
    ) {
        lastView = view
        lastStyle = style
        lastTextSizeFraction = textSizeFraction
        lastShouldDimBitmaps = shouldDimBitmaps
        lastHdrDimScale = hdrDimScale
        lastCues = cues
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
class AndroidSavedRecordingPlayer(
    internal val exoPlayer: ExoPlayer,
) : PlatformSavedRecordingPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timelineWindow = Timeline.Window()
    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()
    private var released = false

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
        override fun onPlayerError(error: PlaybackException) {
            publishState(hasErrorOverride = true)
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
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
    }

    init {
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
        val partDurations = extractPartDurations(exoPlayer.currentTimeline)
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
        val items = uriStrings.map { MediaItem.fromUri(Uri.parse(it)) }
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
                exoPlayer.addMediaItem(MediaItem.fromUri(Uri.parse(raw)))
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
        exoPlayer.seekTo(partIndex.coerceAtLeast(0), positionMs.coerceAtLeast(0L))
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
    var videoRatio by remember(androidPlayer) {
        val vs = androidPlayer?.takeIf { it.isSafeToTouch(isSavedPlayerReleased()) }?.videoSize ?: VideoSize.UNKNOWN
        val initRatio = if (vs.width > 0 && vs.height > 0) {
            ((vs.width.toFloat() * vs.pixelWidthHeightRatio) / vs.height.toFloat()).coerceIn(0.4f, 3.2f)
        } else {
            16f / 9f
        }
        mutableFloatStateOf(initRatio)
    }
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
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val computed = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    videoRatio = computed.coerceIn(0.4f, 3.2f)
                }
            }
        }
        if (androidPlayer != null && androidPlayer.isSafeToTouch(isSavedPlayerReleased())) {
            runCatching { androidPlayer.addListener(listener) }
        }
        onDispose {
            if (androidPlayer != null && androidPlayer.isSafeToTouch(isSavedPlayerReleased())) {
                runCatching { androidPlayer.removeListener(listener) }
            }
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
        val targetSize = fitRatioInBox(boxW, boxH, videoRatio)
        val wDp = with(density) { targetSize.width.toDp() }
        val hDp = with(density) { targetSize.height.toDp() }
        val lastSavedSyncKey = remember { mutableStateOf<SurfaceResizeSyncKey?>(null) }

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
                    lastSavedSyncKey.value = SurfaceResizeSyncKey(
                        widthPx = targetSize.width,
                        heightPx = targetSize.height,
                        aspectKey = videoRatio.toString(),
                    )
                    androidPlayer?.safeSetVideoSurfaceView(this, isSavedPlayerReleased())
                    attachedSavedPlayerRef.value = androidPlayer
                }
            },
            update = { view ->
                val needsAttach = surfaceRef.value !== view || attachedSavedPlayerRef.value !== androidPlayer
                surfaceRef.value = view
                view.syncResizeIfNeeded(
                    lastSyncKey = lastSavedSyncKey,
                    widthPx = targetSize.width,
                    heightPx = targetSize.height,
                    aspectKey = videoRatio.toString(),
                )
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
                }
            },
        )
    }
}
