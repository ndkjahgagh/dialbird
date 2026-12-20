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
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.VideoBoundsPx
import com.sun.jna.Platform
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.awt.Canvas as AwtCanvas
import java.awt.Color as AwtColor
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.util.concurrent.atomic.AtomicLong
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
) {
    // A sibling's track, buffering or format changes do not change this surface's backend.
    val slots = engine.slots.collectAsState()
    val isMultiView by remember(slots, slotId) {
        derivedStateOf(structuralEqualityPolicy()) { slots.value[slotId]?.isMultiView == true }
    }
    // Multiple pop-outs may observe one player. Only the foreground surface can arm recovery.
    var hasVisibleArea by remember(engine, slotId) { mutableStateOf(false) }
    val focused = LocalWindowInfo.current.isWindowFocused && hasVisibleArea
    val surfaceModifier = modifier.onGloballyPositioned {
        val bounds = it.boundsInWindow()
        hasVisibleArea = bounds.width > 0f && bounds.height > 0f
    }
    DisposableEffect(engine, slotId, focused) {
        if (focused) engine.setVideoSurfaceFocused(slotId, true)
        onDispose { if (focused) engine.setVideoSurfaceFocused(slotId, false) }
    }
    val enginePreferWid by engine.nativeWidPreferredFlow(slotId).collectAsState()
    val useNativeWid = shouldUseNativeWidSurface(
        isWindows = Platform.isWindows(),
        isMultiView = isMultiView,
        preferNativeWid = preferNativeWid,
        enginePreferWid = enginePreferWid,
        suppressNativeOverlay = suppressNativeOverlay,
    )

    LaunchedEffect(engine, slotId, suppressNativeOverlay) {
        if (suppressNativeOverlay) {
            engine.detachNativeWindow(slotId)
        }
    }

    if (useNativeWid) {
        WindowsNativeWidCanvas(
            engine = engine,
            slotId = slotId,
            aspectMode = aspectMode,
            onBoundsChanged = onBoundsChanged,
            modifier = surfaceModifier,
        )
        return
    }

    val frameState = engine.frameFlow(slotId).collectAsState()
    WindowsFrameCanvas(
        frameState = frameState,
        aspectMode = aspectMode,
        onViewportSize = { w, h -> engine.setSurfaceViewportSize(slotId, w, h) },
        onDrawn = { if (focused) engine.onVideoFrameDrawn(slotId, it) },
        onBoundsChanged = onBoundsChanged,
        modifier = surfaceModifier,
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
        onViewportSize = { w, h -> winPlayer.updateViewportSize(w, h) },
        onBoundsChanged = null,
        modifier = modifier,
    )
}

@Composable
fun WindowsNativeWidCanvas(
    engine: LibMpvPlaybackEngine,
    slotId: Int,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
    aspectMode: VideoAspectMode = VideoAspectMode.FIT,
) {
    val attachedWidRef = remember(engine, slotId) { AtomicLong(0L) }

    LaunchedEffect(engine, slotId, aspectMode) {
        engine.setAspectMode(slotId, aspectMode)
    }

    DisposableEffect(engine, slotId) {
        onDispose {
            val wid = attachedWidRef.getAndSet(0L)
            if (wid != 0L) {
                engine.detachNativeWindow(slotId, wid)
            }
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .onGloballyPositioned { coords ->
                val w = coords.size.width
                val h = coords.size.height
                if (w > 0 && h > 0) {
                    engine.setSurfaceViewportSize(slotId, w, h)
                }
                if (onBoundsChanged != null) {
                    val b = coords.boundsInWindow()
                    onBoundsChanged(
                        VideoBoundsPx(
                            left = b.left.roundToInt(),
                            top = b.top.roundToInt(),
                            right = b.right.roundToInt(),
                            bottom = b.bottom.roundToInt(),
                        ),
                    )
                }
            },
    ) {
        key(engine, slotId) {
            SwingPanel(
                background = Color.Black,
                modifier = Modifier.fillMaxSize(),
                factory = {
                    object : AwtCanvas() {
                        init {
                            background = AwtColor.BLACK
                            isFocusable = false
                            addHierarchyListener(
                                HierarchyListener { ev ->
                                    if ((ev.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong()) != 0L) {
                                        val resolved = Win32GlContext.resolveComponentHwnd(this)
                                        if (resolved != 0L) {
                                            val prev = attachedWidRef.getAndSet(resolved)
                                            if (prev != resolved) {
                                                engine.attachNativeWindow(slotId, resolved)
                                            }
                                        } else if (!isDisplayable) {
                                            val prev = attachedWidRef.getAndSet(0L)
                                            if (prev != 0L) {
                                                engine.detachNativeWindow(slotId, prev)
                                            }
                                        }
                                    }
                                },
                            )
                        }

                        override fun addNotify() {
                            super.addNotify()
                            val resolved = Win32GlContext.resolveComponentHwnd(this)
                            if (resolved != 0L) {
                                val prev = attachedWidRef.getAndSet(resolved)
                                if (prev != resolved) {
                                    engine.attachNativeWindow(slotId, resolved)
                                }
                            }
                        }

                        override fun removeNotify() {
                            val wid = attachedWidRef.getAndSet(0L)
                            if (wid != 0L) {
                                engine.detachNativeWindow(slotId, wid)
                            }
                            super.removeNotify()
                        }
                    }
                },
                update = { canvas ->
                    val resolved = Win32GlContext.resolveComponentHwnd(canvas)
                    if (resolved != 0L) {
                        val prev = attachedWidRef.getAndSet(resolved)
                        if (prev != resolved) {
                            engine.attachNativeWindow(slotId, resolved)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun WindowsFrameCanvas(
    frameState: State<SlotRenderFrame?>,
    aspectMode: VideoAspectMode,
    onViewportSize: (Int, Int) -> Unit,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    onDrawn: ((SlotRenderFrame) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val drawCache = remember { FrameDrawGeometryCache() }
    Box(
        modifier = modifier
            .background(Color.Black)
            .onGloballyPositioned { coords ->
                val w = coords.size.width
                val h = coords.size.height
                if (w > 0 && h > 0) {
                    onViewportSize(w, h)
                }
                if (onBoundsChanged != null) {
                    val b = coords.boundsInWindow()
                    onBoundsChanged(
                        VideoBoundsPx(
                            left = b.left.roundToInt(),
                            top = b.top.roundToInt(),
                            right = b.right.roundToInt(),
                            bottom = b.bottom.roundToInt(),
                        ),
                    )
                }
            },
    ) {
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
