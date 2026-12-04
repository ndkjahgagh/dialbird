package com.dialbird.app.windows.desktop.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.VideoBoundsPx
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import kotlin.math.roundToInt

/**
 * Renders live or saved `libmpv` pooled Skia frames onto Compose Desktop's Skiko Canvas so
 * Hybrid OSD, Side Mini-Guide, Multi-View borders, and dialogs composite natively above video
 * with zero HWND/SwingPanel airspace issues.
 */
@Composable
fun WindowsLiveVideoSurface(
    engine: LibMpvPlaybackEngine,
    slotId: Int,
    aspectMode: VideoAspectMode,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val frame by engine.frameFlow(slotId).collectAsState()
    WindowsFrameCanvas(
        frame = frame,
        aspectMode = aspectMode,
        onViewportSize = { w, h -> engine.setSurfaceViewportSize(slotId, w, h) },
        onBoundsChanged = onBoundsChanged,
        modifier = modifier,
    )
}

@Composable
fun WindowsSavedVideoSurface(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
) {
    val winPlayer = player as? WindowsSavedRecordingPlayer
    if (winPlayer == null) {
        Box(modifier = modifier.background(Color.Black))
        return
    }
    val frame by winPlayer.frameFlow.collectAsState()
    WindowsFrameCanvas(
        frame = frame,
        aspectMode = VideoAspectMode.FIT,
        onViewportSize = { w, h -> winPlayer.updateViewportSize(w, h) },
        onBoundsChanged = null,
        modifier = modifier,
    )
}

@Composable
private fun WindowsFrameCanvas(
    frame: SlotRenderFrame?,
    aspectMode: VideoAspectMode,
    onViewportSize: (Int, Int) -> Unit,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    modifier: Modifier = Modifier,
) {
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
            val activeFrame = frame ?: return@Canvas
            val img = activeFrame.image
            val imgW = activeFrame.width.toFloat()
            val imgH = activeFrame.height.toFloat()
            if (imgW <= 0f || imgH <= 0f || size.width <= 0f || size.height <= 0f) return@Canvas

            val srcRect = Rect.makeWH(imgW, imgH)
            val dstRect = computeAspectDestRect(
                containerW = size.width,
                containerH = size.height,
                videoW = imgW,
                videoH = imgH,
                aspectMode = aspectMode,
            )
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.save()
                canvas.nativeCanvas.clipRect(Rect.makeWH(size.width, size.height))
                canvas.nativeCanvas.drawImageRect(
                    img,
                    srcRect,
                    dstRect,
                    SamplingMode.LINEAR,
                    null,
                    false,
                )
                canvas.nativeCanvas.restore()
            }
        }
    }
}

private fun computeAspectDestRect(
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
    val (drawW, drawH) = if (containerRatio > targetRatio) {
        (containerH * targetRatio) to containerH
    } else {
        containerW to (containerW / targetRatio)
    }
    val x = (containerW - drawW) / 2f
    val y = (containerH - drawH) / 2f
    return Rect.makeXYWH(x, y, drawW, drawH)
}
