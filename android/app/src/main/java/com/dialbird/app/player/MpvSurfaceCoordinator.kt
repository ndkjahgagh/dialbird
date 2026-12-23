package com.dialbird.app.player

import android.os.Build
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import dev.jdtech.mpv.MPVLib
import kotlin.math.abs

/**
 * Abstraction of an active libmpv slot holder needed by [MpvSurfaceCoordinator] to manage
 * `SurfaceView` lifecycle, aspect scaling, and seamless API 31+ frame-rate hints.
 */
internal interface MpvSurfaceTarget {
    val slotId: Int
    val mpv: MPVLib
    val nativeExecutor: MpvSerialExecutor
    val isMultiView: Boolean
    val activeVo: String
    val aspectMode: VideoAspectMode
    val videoFpsFloat: Float
    val afrMode: AfrMode
    var attachedSurfaceView: SurfaceView?
    var surfaceAttachedToMpv: Boolean
    val nativeSurface: MpvNativeSurfaceState
    var nativeSurfaceAttached: Boolean
        get() = nativeSurface.attached
        set(value) {
            nativeSurface.attached = value
        }
    var lastAppliedSurfaceFrameRate: Float
    fun isDisposedOrDestroying(): Boolean
    fun interruptOutputObservation()
}

/**
 * Coordinates Android `SurfaceView` attachment, `SurfaceHolder.Callback` registration,
 * `android-surface-size` updates, aspect-mode scaling (`panscan` / `video-aspect-override`),
 * and seamless `Surface.setFrameRate` hints for [AndroidMpvPlaybackEngine].
 */
internal class MpvSurfaceCoordinator(
    private val stateLock: Any,
    private val isBackgroundAudioOnly: () -> Boolean,
) {
    private val attachedSurfaces = LinkedHashMap<Int, SurfaceView>()
    private val surfaceCallbacks = LinkedHashMap<Int, SurfaceHolder.Callback>()

    fun boundSurfaceLocked(slotId: Int): SurfaceView? = attachedSurfaces[slotId]

    fun clearAttachedSurfacesLocked(): List<Pair<Int, SurfaceView>> {
        val pairs = attachedSurfaces.entries.map { it.key to it.value }
        attachedSurfaces.clear()
        return pairs
    }

    fun attachSurfaceView(
        slotId: Int,
        surfaceView: SurfaceView,
        holderLookup: (Int) -> MpvSurfaceTarget?,
    ) {
        val previousSurface = synchronized(stateLock) {
            val prev = attachedSurfaces[slotId]
            attachedSurfaces[slotId] = surfaceView
            prev
        }
        if (previousSurface != null && previousSurface !== surfaceView) {
            removeSurfaceCallback(slotId, previousSurface)
        }
        installSurfaceCallback(slotId, surfaceView, holderLookup)
        val holder = holderLookup(slotId) ?: return
        if (!holder.isDisposedOrDestroying()) {
            attachSurfaceToHolder(holder, surfaceView)
        }
    }

    fun detachSurfaceView(
        slotId: Int,
        surfaceView: SurfaceView? = null,
        holderLookup: (Int) -> MpvSurfaceTarget?,
    ) {
        val removedSurface = synchronized(stateLock) {
            val current = attachedSurfaces[slotId]
            if (surfaceView == null || current === surfaceView) {
                attachedSurfaces.remove(slotId)
            } else {
                null
            }
        } ?: return
        removeSurfaceCallback(slotId, removedSurface)
        val holder = holderLookup(slotId) ?: return
        if (!holder.isDisposedOrDestroying() && (surfaceView == null || holder.attachedSurfaceView === surfaceView)) {
            detachSurfaceFromHolder(holder)
        }
    }

    fun installSurfaceCallback(
        slotId: Int,
        surfaceView: SurfaceView,
        holderLookup: (Int) -> MpvSurfaceTarget?,
    ) {
        val existingForSlot = synchronized(stateLock) { surfaceCallbacks[slotId] }
        if (existingForSlot != null) {
            runCatching { surfaceView.holder.removeCallback(existingForSlot) }
        }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(surfaceHolder: SurfaceHolder) {
                val holder = holderLookup(slotId) ?: return
                if (holder.isDisposedOrDestroying()) return
                val surface = surfaceHolder.surface ?: return
                if (!surface.isValid) return
                holder.attachedSurfaceView = surfaceView
                holder.surfaceAttachedToMpv = true
                val w = surfaceView.width
                val h = surfaceView.height
                val audioOnly = isBackgroundAudioOnly()
                val targetVo = holder.activeVo
                holder.nativeExecutor.submit {
                    if (!surface.isValid) return@submit
                    holder.mpv.attachSurface(surface)
                    holder.nativeSurfaceAttached = true
                    if (w > 0 && h > 0) {
                        holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                    }
                    if (!audioOnly) {
                        holder.mpv.setPropertyString("vo", targetVo)
                    }
                }
                maybeApplySeamlessSurfaceFrameRate(holder)
            }

            override fun surfaceChanged(surfaceHolder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val holder = holderLookup(slotId) ?: return
                val surface = surfaceHolder.surface
                if (holder.isDisposedOrDestroying() || width <= 0 || height <= 0 || surface == null || !surface.isValid) return
                val audioOnly = isBackgroundAudioOnly()
                val targetVo = holder.activeVo
                holder.surfaceAttachedToMpv = true
                holder.nativeExecutor.submit {
                    if (!holder.nativeSurfaceAttached && surface.isValid) {
                        holder.mpv.attachSurface(surface)
                        holder.nativeSurfaceAttached = true
                        if (!audioOnly) {
                            holder.mpv.setPropertyString("vo", targetVo)
                        }
                    }
                    if (holder.nativeSurfaceAttached) {
                        holder.mpv.setOptionString("android-surface-size", "${width}x${height}")
                    }
                }
            }

            override fun surfaceDestroyed(surfaceHolder: SurfaceHolder) {
                val holder = holderLookup(slotId) ?: return
                if (holder.isDisposedOrDestroying()) return
                if (holder.attachedSurfaceView === surfaceView) {
                    detachSurfaceFromHolder(holder, awaitDetach = true)
                }
            }
        }
        synchronized(stateLock) {
            surfaceCallbacks[slotId] = callback
        }
        surfaceView.holder.addCallback(callback)
    }

    fun removeSurfaceCallback(slotId: Int, surfaceView: SurfaceView) {
        val existing = synchronized(stateLock) { surfaceCallbacks.remove(slotId) }
        if (existing != null) {
            runCatching { surfaceView.holder.removeCallback(existing) }
        }
    }

    fun attachSurfaceToHolder(holder: MpvSurfaceTarget, surfaceView: SurfaceView) {
        if (holder.isDisposedOrDestroying()) return
        val surface = surfaceView.holder?.surface
        val w = surfaceView.width
        val h = surfaceView.height
        if (holder.attachedSurfaceView === surfaceView && holder.surfaceAttachedToMpv) {
            if (w > 0 && h > 0) {
                holder.nativeExecutor.submit {
                    holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                }
            }
            maybeApplySeamlessSurfaceFrameRate(holder)
            return
        }
        if (holder.surfaceAttachedToMpv && holder.attachedSurfaceView !== surfaceView) {
            detachSurfaceFromHolder(holder, awaitDetach = false)
        }
        holder.attachedSurfaceView = surfaceView
        if (surface != null && surface.isValid) {
            holder.surfaceAttachedToMpv = true
            val audioOnly = isBackgroundAudioOnly()
            val targetVo = holder.activeVo
            holder.nativeExecutor.submit {
                if (!surface.isValid) return@submit
                holder.mpv.attachSurface(surface)
                holder.nativeSurfaceAttached = true
                if (w > 0 && h > 0) {
                    holder.mpv.setOptionString("android-surface-size", "${w}x${h}")
                }
                if (!audioOnly) {
                    holder.mpv.setPropertyString("vo", targetVo)
                }
            }
            maybeApplySeamlessSurfaceFrameRate(holder)
        }
    }

    fun detachSurfaceFromHolder(holder: MpvSurfaceTarget, awaitDetach: Boolean = false) {
        holder.interruptOutputObservation()
        val prevView = holder.attachedSurfaceView
        if (prevView != null && holder.lastAppliedSurfaceFrameRate > 0f) {
            resetSurfaceFrameRate(prevView.holder?.surface)
            holder.lastAppliedSurfaceFrameRate = 0f
        }
        val wasAttached = holder.surfaceAttachedToMpv
        holder.surfaceAttachedToMpv = false
        holder.attachedSurfaceView = null
        if (!wasAttached || holder.isDisposedOrDestroying()) return
        val detachBlock: () -> Unit = {
            if (holder.nativeSurfaceAttached) {
                runCatching { holder.mpv.setPropertyString("vo", "null") }
                runCatching { holder.mpv.detachSurface() }
                holder.nativeSurfaceAttached = false
            }
        }
        if (awaitDetach) {
            holder.nativeExecutor.submitAndAwaitQuietly(block = detachBlock)
        } else {
            holder.nativeExecutor.submit(detachBlock)
        }
    }

    fun applyAspectMode(holder: MpvSurfaceTarget) {
        if (holder.isDisposedOrDestroying()) return
        val mode = holder.aspectMode
        holder.nativeExecutor.submit {
            applyAspectModeNative(holder.mpv, mode)
        }
    }

    fun maybeApplySeamlessSurfaceFrameRate(holder: MpvSurfaceTarget) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (holder.isMultiView || holder.isDisposedOrDestroying()) return
        val afrMode = holder.afrMode
        val fps = holder.videoFpsFloat
        val surface = holder.attachedSurfaceView?.holder?.surface
        if (afrMode != AfrMode.SEAMLESS_ONLY || fps <= 1f || !fps.isFinite()) {
            if (holder.lastAppliedSurfaceFrameRate > 0f && surface != null && surface.isValid) {
                resetSurfaceFrameRate(surface)
                holder.lastAppliedSurfaceFrameRate = 0f
            }
            return
        }
        if (surface == null || !surface.isValid) return
        if (abs(fps - holder.lastAppliedSurfaceFrameRate) < 0.01f) return
        runCatching {
            surface.setFrameRate(
                fps,
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
            holder.lastAppliedSurfaceFrameRate = fps
        }
    }

    fun resetSurfaceFrameRate(surface: Surface?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || surface == null || !surface.isValid) return
        runCatching {
            surface.setFrameRate(
                0f,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
        }
    }

    companion object {
        internal fun resolveForegroundRestoreVo(
            backgroundAudioOnly: Boolean,
            nativeSurfaceAttached: Boolean,
            activeVo: String,
        ): String? = if (!backgroundAudioOnly && nativeSurfaceAttached) activeVo else null

        internal fun applyAspectModeNative(mpv: MPVLib, mode: VideoAspectMode) {
            runCatching {
                when (mode) {
                    VideoAspectMode.RATIO_16_9 -> {
                        mpv.setPropertyDouble("panscan", 0.0)
                        mpv.setPropertyString("video-aspect-override", "16:9")
                    }
                    VideoAspectMode.RATIO_4_3 -> {
                        mpv.setPropertyDouble("panscan", 0.0)
                        mpv.setPropertyString("video-aspect-override", "4:3")
                    }
                    VideoAspectMode.FILL -> {
                        mpv.setPropertyString("video-aspect-override", "-1")
                        mpv.setPropertyDouble("panscan", 1.0)
                    }
                    VideoAspectMode.FIT -> {
                        mpv.setPropertyString("video-aspect-override", "-1")
                        mpv.setPropertyDouble("panscan", 0.0)
                    }
                }
            }
        }
    }
}
