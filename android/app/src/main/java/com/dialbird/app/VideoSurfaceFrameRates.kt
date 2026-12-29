package com.dialbird.app

import android.os.Build
import android.view.Surface
import android.view.SurfaceHolder
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalVideoSurfaceFrameRates = staticCompositionLocalOf<VideoSurfaceFrameRates?> { null }

/**
 * One activity owns the AFR decision. Only its primary playback plane registers here. Never walk
 * the window hierarchy, which also contains subtitles, insets and unrelated native views.
 *
 * All methods run on the main thread. Keep the requested rate across buffer recreation, and
 * forget the applied rate with the destroyed surface even if Android reuses its Surface object.
 */
internal class VideoSurfaceFrameRates(
    private val writeHint: (SurfaceHolder, Float) -> Boolean = ::writeSurfaceFrameRate,
) : SurfaceHolder.Callback {
    private var holder: SurfaceHolder? = null
    private var requested = 0f
    private var applied = 0f

    fun bind(output: SurfaceHolder) {
        if (holder === output) return
        holder?.let(::unbind)
        holder = output
        output.addCallback(this)
        applyIfReady(output)
    }

    fun unbind(output: SurfaceHolder) {
        if (holder !== output) return
        output.removeCallback(this)
        if (applied > 0f) writeHint(output, 0f)
        applied = 0f
        holder = null
    }

    fun request(fps: Float) {
        requested = fps.takeIf { it.isFinite() && it > 1f } ?: 0f
        holder?.let(::applyIfReady)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = applyIfReady(holder)

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width > 0 && height > 0) applyIfReady(holder)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (this.holder === holder) applied = 0f
    }

    private fun applyIfReady(output: SurfaceHolder) {
        if (holder !== output || requested == applied) return
        if (writeHint(output, requested)) applied = requested
    }
}

private fun writeSurfaceFrameRate(holder: SurfaceHolder, fps: Float): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    val surface = holder.surface ?: return false
    if (!surface.isValid) return false
    return runCatching {
        when {
            fps <= 0f && Build.VERSION.SDK_INT >= 34 -> surface.clearFrameRate()
            fps <= 0f -> surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> surface.setFrameRate(
                fps,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
            else -> surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        }
    }.isSuccess
}
