package com.dialbird.app.player

/** One live tile. A surface transition restarts the observation window, never the retry budget. */
internal class Media3TileOutput {
    private var awaitingFrame = false

    fun onSizeChanged(width: Int, height: Int, previouslyRendered: Boolean, guard: VideoOutputGuard): Boolean {
        guard.suspendObservation()
        awaitingFrame = previouslyRendered
        return previouslyRendered && width > 0 && height > 0
    }

    // A new tune or decoder cannot inherit a missing frame from the old surface.
    // Preserve any restart already spent by this stream while restarting its observation window.
    fun reset(guard: VideoOutputGuard) {
        awaitingFrame = false
        guard.suspendObservation()
    }

    fun onFrame() {
        awaitingFrame = false
    }

    fun counter(rendered: Long?, guard: VideoOutputGuard): Long? {
        // During a renderer transition counters can disappear or return to zero. Only use that
        // absence as a signal on an eligible output which already proved it can show video.
        return rendered?.takeIf { it > 0 } ?: if (awaitingFrame || guard.attemptedRestart) 0L else null
    }
}

/** A focus/layout update must not undo the adaptive fallback while a crowded grid is dropping frames. */
internal fun multiViewFrameRateCap(requestedFps: Int, tileCount: Int, dropBursts: Int): Int =
    if (tileCount >= 3 && dropBursts > 0) minOf(30, requestedFps) else requestedFps

/** The largest picture and the audible tile can differ in 1+3, PiP and zoomed layouts. */
internal fun isMultiViewVideoPrimary(slotIndex: Int, videoFocus: Int?, audioFocus: Int): Boolean =
    slotIndex == (videoFocus ?: audioFocus)

/** Single-rendition streams can exceed selector caps. Restore their HFR fallback on demotion. */
internal fun multiViewDropDecimation(
    isPrimary: Boolean,
    tileCount: Int,
    dropBursts: Int,
    degradedComposition: Boolean,
): Boolean = !isPrimary && (degradedComposition || (tileCount >= 3 && dropBursts > 0))
