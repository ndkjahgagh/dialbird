package com.dialbird.app.windows.desktop.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.bucket_live_tv
import com.dialbird.shared.ui.generated.resources.recordings_status_recording
import com.sun.jna.Platform
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.awt.Canvas as AwtCanvas
import java.awt.Color as AwtColor
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import kotlin.math.roundToInt

/**
 * Renders live or saved `libmpv` video onto Compose Desktop:
 * - Default & Multi-View tiles: `vo=libmpv` offscreen FBO + PBO frames onto Compose Skiko Canvas
 *   so Hybrid OSD, Side Mini-Guide, Multi-View borders, and dialogs composite above video with
 *   zero HWND/SwingPanel airspace issues.
 * - Full-bleed single playback on Windows with native `wid` enabled ([preferNativeWid] or
 *   [LibMpvPlaybackEngine.setNativeWidPreferred]): embeds a heavyweight AWT [AwtCanvas] native
 *   child-HWND (`Native.getComponentID`) running `vo=gpu-next`, `gpu-api=d3d11`, and `libplacebo`
 *   HDR / Dolby Vision presentation. When [suppressNativeOverlay] is `true` (modal dialogs, PIN
 *   prompts, or OSD active), heavyweight `wid` detaches and Compose Skiko frames take over so
 *   overlays remain unobstructed.
 */
@Composable
fun WindowsLiveVideoSurface(
    engine: LibMpvPlaybackEngine,
    slotId: Int,
    aspectMode: VideoAspectMode,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
    preferNativeWid: Boolean = false,
    suppressNativeOverlay: Boolean = false,
    description: String? = null,
) {
    // A sibling's track, buffering or format changes do not change this surface's backend.
    val slots = engine.slots.collectAsState()
    val isMultiView by remember(slots, slotId) {
        derivedStateOf(structuralEqualityPolicy()) { slots.value[slotId]?.isMultiView == true }
    }
    val label = description?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.bucket_live_tv)
    val enginePreferWid by engine.nativeWidPreferredFlow(slotId).collectAsState()
    val useNativeWid = shouldUseNativeWidSurface(
        isWindows = Platform.isWindows(),
        isMultiView = isMultiView,
        preferNativeWid = preferNativeWid,
        enginePreferWid = enginePreferWid,
        suppressNativeOverlay = suppressNativeOverlay,
    )

    // WindowsNativeWidCanvas releases its own HWND by identity. An unqualified
    // detach here can invalidate a different canvas already mounted for this slot.
    if (useNativeWid) {
        WindowsNativeWidCanvas(
            engine = engine,
            slotId = slotId,
            aspectMode = aspectMode,
            onBoundsChanged = onBoundsChanged,
            modifier = modifier,
            description = label,
        )
        return
    }

    // Multiple pop-outs may observe one player. Only the foreground surface can arm recovery.
    var hasVisibleArea by remember(engine, slotId) { mutableStateOf(false) }
    val focused = LocalWindowInfo.current.isWindowFocused && hasVisibleArea
    DisposableEffect(engine, slotId, focused) {
        if (focused) engine.setVideoSurfaceFocused(slotId, true)
        onDispose { if (focused) engine.setVideoSurfaceFocused(slotId, false) }
    }
    val frameState = engine.frameFlow(slotId).collectAsState()
    WindowsFrameCanvas(
        frameState = frameState,
        aspectMode = aspectMode,
        onDrawn = { if (focused) engine.onVideoFrameDrawn(slotId, it) },
        modifier = modifier.videoLayout(
            description = label,
            onViewportSize = { w, h -> engine.setSurfaceViewportSize(slotId, w, h) },
            onBoundsChanged = onBoundsChanged,
            onVisibilityChanged = { hasVisibleArea = it },
        ),
    )
}

@Composable
fun WindowsSavedVideoSurface(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
    aspectMode: VideoAspectMode = VideoAspectMode.FIT,
) {
    val winPlayer = player as? WindowsSavedRecordingPlayer
    if (winPlayer == null) {
        Box(modifier = modifier.background(Color.Black))
        return
    }
    val frameState = winPlayer.frameFlow.collectAsState()
    WindowsFrameCanvas(
        frameState = frameState,
        aspectMode = aspectMode,
        modifier = modifier.videoLayout(
            description = stringResource(Res.string.recordings_status_recording),
            onViewportSize = { w, h -> winPlayer.updateViewportSize(w, h) },
        ),
    )
}

@Composable
fun WindowsNativeWidCanvas(
    engine: LibMpvPlaybackEngine,
    slotId: Int,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
    aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    focused: Boolean = LocalWindowInfo.current.isWindowFocused,
    onUnavailable: () -> Unit = {},
    description: String? = null,
) {
    val latestUnavailable by androidx.compose.runtime.rememberUpdatedState(onUnavailable)

    LaunchedEffect(engine, slotId, aspectMode) {
        engine.setAspectMode(slotId, aspectMode)
    }

    val label = description?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.bucket_live_tv)
    var visible by remember(engine, slotId) { mutableStateOf(false) }
    val observing = focused && visible
    DisposableEffect(engine, slotId, observing) {
        if (observing) engine.setVideoSurfaceFocused(slotId, true)
        onDispose { if (observing) engine.setVideoSurfaceFocused(slotId, false) }
    }

    Box(
        modifier = modifier.background(Color.Black).videoLayout(
            description = label,
            onViewportSize = { w, h -> engine.setSurfaceViewportSize(slotId, w, h) },
            onBoundsChanged = onBoundsChanged,
            onVisibilityChanged = { visible = it },
        ),
    ) {
        key(engine, slotId) {
            SwingPanel(
                background = Color.Black,
                modifier = Modifier.fillMaxSize(),
                factory = {
                    object : AwtCanvas() {
                        private var peer: RetainedVideoPeer? = null

                        init {
                            background = AwtColor.BLACK
                            isFocusable = false
                            ignoreRepaint = true
                            addComponentListener(object : ComponentAdapter() {
                                override fun componentResized(e: ComponentEvent) {
                                    peer?.resize()
                                }
                            })
                        }

                        // The child swapchain owns every pixel. AWT clearing the canvas
                        // between native presents causes a visible black flash.
                        override fun update(g: java.awt.Graphics) = Unit
                        override fun paint(g: java.awt.Graphics) = Unit

                        override fun addNotify() {
                            super.addNotify()
                            val attached = RetainedVideoPeer.attach(this)
                            if (attached == null) {
                                java.awt.EventQueue.invokeLater { latestUnavailable() }
                                return
                            }
                            peer = attached
                            engine.attachNativeWindow(slotId, attached.hwnd, attached.lifetime)
                        }

                        override fun removeNotify() {
                            val previous = peer
                            peer = null
                            if (previous != null) {
                                // Move the independently owned child before destroying this anchor.
                                previous.park()
                                engine.detachNativeWindow(slotId, previous.hwnd)
                            }
                            super.removeNotify()
                        }
                    }
                },
                update = { canvas -> canvas.accessibleContext?.accessibleName = label },
            )
        }
    }
}

internal class VideoBoundsChangeTracker {
    private var previous: VideoBoundsPx? = null

    fun update(left: Int, top: Int, right: Int, bottom: Int): VideoBoundsPx? {
        val last = previous
        if (last != null && last.left == left && last.top == top && last.right == right && last.bottom == bottom) {
            return null
        }
        return VideoBoundsPx(left, top, right, bottom).also { previous = it }
    }
}

@Composable
internal fun Modifier.videoLayout(
    description: String?,
    onViewportSize: ((Int, Int) -> Unit)? = null,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)? = null,
    onVisibilityChanged: ((Boolean) -> Unit)? = null,
): Modifier {
    val tracker = remember(onBoundsChanged) { VideoBoundsChangeTracker() }
    return semantics {
        if (!description.isNullOrBlank()) contentDescription = description
    }.onGloballyPositioned { coords ->
        val w = coords.size.width
        val h = coords.size.height
        if (w > 0 && h > 0) onViewportSize?.invoke(w, h)
        if (onBoundsChanged != null || onVisibilityChanged != null) {
            val bounds = coords.boundsInWindow()
            onVisibilityChanged?.invoke(bounds.width > 0f && bounds.height > 0f)
            if (onBoundsChanged != null) {
                tracker.update(
                    bounds.left.roundToInt(), bounds.top.roundToInt(),
                    bounds.right.roundToInt(), bounds.bottom.roundToInt(),
                )?.let(onBoundsChanged)
            }
        }
    }
}

@Composable
private fun WindowsFrameCanvas(
    frameState: State<SlotRenderFrame?>,
    aspectMode: VideoAspectMode,

    onDrawn: ((SlotRenderFrame) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val drawCache = remember { FrameDrawGeometryCache() }
    Box(modifier = modifier.background(Color.Black)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val activeFrame = frameState.value ?: return@Canvas
            val imgW = activeFrame.width.toFloat()
            val imgH = activeFrame.height.toFloat()
            if (imgW <= 0f || imgH <= 0f || size.width <= 0f || size.height <= 0f) return@Canvas
            if (!activeFrame.tryRetain()) return@Canvas
            try {
                val img = activeFrame.image
                if (img.isClosed) return@Canvas
                drawCache.updateIfChanged(
                    containerW = size.width,
                    containerH = size.height,
                    videoW = imgW,
                    videoH = imgH,
                    aspectMode = aspectMode,
                )
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.save()
                    canvas.nativeCanvas.clipRect(drawCache.clipRect)
                    canvas.nativeCanvas.drawImageRect(
                        img,
                        drawCache.srcRect,
                        drawCache.dstRect,
                        SamplingMode.LINEAR,
                        null,
                        false,
                    )
                    canvas.nativeCanvas.restore()
                    onDrawn?.invoke(activeFrame)
                }
            } finally {
                activeFrame.release()
            }
        }
    }
}

private class FrameDrawGeometryCache {
    private var lastContainerW = -1f
    private var lastContainerH = -1f
    private var lastVideoW = -1f
    private var lastVideoH = -1f
    private var lastAspectMode: VideoAspectMode? = null

    var srcRect: Rect = Rect.makeWH(0f, 0f)
        private set
    var dstRect: Rect = Rect.makeWH(0f, 0f)
        private set
    var clipRect: Rect = Rect.makeWH(0f, 0f)
        private set

    fun updateIfChanged(
        containerW: Float,
        containerH: Float,
        videoW: Float,
        videoH: Float,
        aspectMode: VideoAspectMode,
    ) {
        if (containerW == lastContainerW &&
            containerH == lastContainerH &&
            videoW == lastVideoW &&
            videoH == lastVideoH &&
            aspectMode == lastAspectMode
        ) {
            return
        }
        lastContainerW = containerW
        lastContainerH = containerH
        lastVideoW = videoW
        lastVideoH = videoH
        lastAspectMode = aspectMode
        srcRect = Rect.makeWH(videoW, videoH)
        clipRect = Rect.makeWH(containerW, containerH)
        dstRect = computeAspectDestRect(
            containerW = containerW,
            containerH = containerH,
            videoW = videoW,
            videoH = videoH,
            aspectMode = aspectMode,
        )
    }
}

internal fun shouldUseNativeWidSurface(
    isWindows: Boolean,
    isMultiView: Boolean,
    preferNativeWid: Boolean,
    enginePreferWid: Boolean,
    suppressNativeOverlay: Boolean = false,
): Boolean = isWindows && !isMultiView && !suppressNativeOverlay && (preferNativeWid || enginePreferWid)

internal fun computeAspectDestRect(
    containerW: Float,
    containerH: Float,
    videoW: Float,
    videoH: Float,
    aspectMode: VideoAspectMode,
): Rect {
    if (aspectMode == VideoAspectMode.FILL) {
        val scale = maxOf(containerW / videoW, containerH / videoH)
        val drawW = videoW * scale
        val drawH = videoH * scale
        val x = (containerW - drawW) / 2f
        val y = (containerH - drawH) / 2f
        return Rect.makeXYWH(x, y, drawW, drawH)
    }
    val targetRatio = when (aspectMode) {
        VideoAspectMode.FIT -> videoW / videoH
        VideoAspectMode.RATIO_16_9 -> 16f / 9f
        VideoAspectMode.RATIO_4_3 -> 4f / 3f
        VideoAspectMode.FILL -> videoW / videoH
    }
    val containerRatio = containerW / containerH
    val drawW: Float
    val drawH: Float
    if (containerRatio > targetRatio) {
        drawH = containerH
        drawW = containerH * targetRatio
    } else {
        drawW = containerW
        drawH = containerW / targetRatio
    }
    val x = (containerW - drawW) / 2f
    val y = (containerH - drawH) / 2f
    return Rect.makeXYWH(x, y, drawW, drawH)
}
