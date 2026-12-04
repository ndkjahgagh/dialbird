package com.dialbird.app.ui

import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.ViewGroup
import android.view.accessibility.CaptioningManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.dialbird.app.MainViewModel
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoAspectMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

private fun fitRatioInBox(boxW: Int, boxH: Int, ratio: Float): IntSize {
    val boxRatio = boxW.toFloat() / boxH.toFloat()
    return if (ratio > boxRatio) {
        IntSize(boxW, (boxW / ratio).roundToInt().coerceAtLeast(1))
    } else {
        IntSize((boxH * ratio).roundToInt().coerceAtLeast(1), boxH)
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
    modifier: Modifier = Modifier,
) {
    val poolRev by viewModel.playerPoolRevision.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val slot = remember(poolRev, slotId) { viewModel.playerPool.getSlot(slotId) }
    val player = slot?.player

    if (useTextureView) {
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
        return
    }

    if (isOverlaySurface || (slotId > 0 && onBoundsChanged == null)) {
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

    val sp = uiState.singlePlayer
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }
    DisposableEffect(player, aspectMode) {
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
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = constraints.maxWidth.coerceAtLeast(1)
        val boxH = constraints.maxHeight.coerceAtLeast(1)
        val streamRatio = when {
            sp.displayAspectRatio in 0.4f..3.2f -> sp.displayAspectRatio
            sp.decodedWidth > 0 && sp.decodedHeight > 0 ->
                (sp.decodedWidth.toFloat() / sp.decodedHeight.toFloat()).coerceIn(0.4f, 3.2f)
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
fun AndroidPlatformSubtitleOverlay(
    cues: List<TextCue>,
    captionStyle: CaptionStylePrefs,
    systemCaptionStyleEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val normalizedStyle = remember(captionStyle) { captionStyle.normalized() }
    val systemCaptioning = remember(context) { context.getSystemService(CaptioningManager::class.java) }
    val activeSystemCaptioning = systemCaptioning?.takeIf { systemCaptionStyleEnabled && it.isEnabled }
    val compatStyle = remember(normalizedStyle, activeSystemCaptioning) {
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
    val textSizeFraction = if (activeSystemCaptioning != null) {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * activeSystemCaptioning.fontScale.coerceIn(0.5f, 2.5f)
    } else {
        SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * (normalizedStyle.textScalePercent / 100f)
    }
    val media3Cues = remember(cues) {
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

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SubtitleView(ctx).apply {
                setApplyEmbeddedStyles(false)
                setApplyEmbeddedFontSizes(false)
                setStyle(compatStyle)
                setFractionalTextSize(textSizeFraction)
                setCues(media3Cues)
            }
        },
        update = { view ->
            view.setApplyEmbeddedStyles(false)
            view.setApplyEmbeddedFontSizes(false)
            view.setStyle(compatStyle)
            view.setFractionalTextSize(textSizeFraction)
            view.setCues(media3Cues)
        },
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
class AndroidSavedRecordingPlayer(
    internal val exoPlayer: ExoPlayer,
) : PlatformSavedRecordingPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state.asStateFlow()
    private var released = false

    private val positionTicker = object : Runnable {
        override fun run() {
            if (released) return
            publishState()
            if (exoPlayer.isPlaying) {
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
        val window = Timeline.Window()
        val out = ArrayList<Long>(count)
        for (i in 0 until count) {
            timeline.getWindow(i, window)
            val d = window.durationMs
            out += if (d != C.TIME_UNSET && d > 0L) d else 0L
        }
        return out
    }

    private fun publishState(hasErrorOverride: Boolean? = null) {
        if (released) return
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
        )
    }

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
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
        if (uriStrings.isEmpty()) return
        uriStrings.forEach { raw ->
            exoPlayer.addMediaItem(MediaItem.fromUri(Uri.parse(raw)))
        }
        publishState()
    }

    override fun prepareAndPlay() {
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        publishState()
    }

    override fun play() {
        exoPlayer.play()
        publishState()
    }

    override fun pause() {
        exoPlayer.pause()
        publishState()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        exoPlayer.playWhenReady = playWhenReady
        publishState()
    }

    override fun seekTo(partIndex: Int, positionMs: Long) {
        exoPlayer.seekTo(partIndex.coerceAtLeast(0), positionMs.coerceAtLeast(0L))
        publishState()
    }

    override fun setPlaybackSpeed(speed: Float) {
        runCatching { exoPlayer.setPlaybackSpeed(speed) }
    }

    override fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacks(positionTicker)
        exoPlayer.removeListener(listener)
        exoPlayer.release()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AndroidPlatformSavedVideoSurface(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
) {
    val androidPlayer = (player as? AndroidSavedRecordingPlayer)?.exoPlayer
    var videoRatio by remember(androidPlayer) {
        val vs = androidPlayer?.videoSize ?: VideoSize.UNKNOWN
        val initRatio = if (vs.width > 0 && vs.height > 0) {
            ((vs.width.toFloat() * vs.pixelWidthHeightRatio) / vs.height.toFloat()).coerceIn(0.4f, 3.2f)
        } else {
            16f / 9f
        }
        mutableFloatStateOf(initRatio)
    }
    val surfaceRef = remember { mutableStateOf<SurfaceView?>(null) }

    DisposableEffect(androidPlayer) {
        val sv = surfaceRef.value
        if (sv != null && androidPlayer != null) {
            androidPlayer.setVideoSurfaceView(sv)
            androidPlayer.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val computed = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                    videoRatio = computed.coerceIn(0.4f, 3.2f)
                }
            }
        }
        androidPlayer?.addListener(listener)
        onDispose {
            androidPlayer?.removeListener(listener)
            val view = surfaceRef.value
            if (view != null) {
                androidPlayer?.clearVideoSurfaceView(view)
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
        val targetSize = fitRatioInBox(boxW, boxH, videoRatio)
        val wDp = with(density) { targetSize.width.toDp() }
        val hDp = with(density) { targetSize.height.toDp() }

        AndroidView(
            modifier = Modifier.size(width = wDp, height = hDp),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    surfaceRef.value = this
                    androidPlayer?.setVideoSurfaceView(this)
                }
            },
            update = { view ->
                surfaceRef.value = view
                if (androidPlayer != null) {
                    androidPlayer.setVideoSurfaceView(view)
                    androidPlayer.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                }
            },
            onRelease = { view ->
                androidPlayer?.clearVideoSurfaceView(view)
                if (surfaceRef.value === view) {
                    surfaceRef.value = null
                }
            },
        )
    }
}
