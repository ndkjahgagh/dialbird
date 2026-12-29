package com.dialbird.app.player

import android.view.SurfaceHolder
import android.view.SurfaceView
import dev.jdtech.mpv.MPVLib


/**
 * Abstraction of an active libmpv slot holder needed by [MpvSurfaceCoordinator] to manage
 * `SurfaceView` lifecycle and aspect scaling. Display policy belongs to the activity.
 */
internal interface MpvSurfaceTarget {
    val slotId: Int
    val mpv: MPVLib
    val nativeExecutor: MpvSerialExecutor
    val activeVo: String
    val aspectMode: VideoAspectMode
    var attachedSurfaceView: SurfaceView?
    var surfaceAttachedToMpv: Boolean
    val nativeSurface: MpvNativeSurfaceState
    var nativeSurfaceAttached: Boolean
        get() = nativeSurface.attached
        set(value) {
            nativeSurface.attached = value
        }
    fun isDisposedOrDestroying(): Boolean
    fun interruptOutputObservation()
}

/**
 * Coordinates Android `SurfaceView` attachment, `SurfaceHolder.Callback` registration,
 * `android-surface-size` updates and aspect-mode scaling for [AndroidMpvPlaybackEngine].
 */
internal class MpvSurfaceCoordinator(
    private val stateLock: Any,
    private val isBackgroundAudioOnly: () -> Boolean,
) {
    private val bindings = LinkedHashMap<Int, SurfaceBinding>()
    // Reapply on every new holder, even when Compose retained the surface across a zap.
    var useSubtitleMargins = false

    fun boundSurfaceLocked(slotId: Int): SurfaceView? = bindings[slotId]?.view

    // Capture the registrations themselves. A later open may reuse both the slot and the view
    // before the main thread processes releaseAll.
    fun clearAttachedSurfacesLocked(): List<() -> Unit> {
        val releases = bindings.values.map { binding -> { binding.unregister() } }
        bindings.clear()
        return releases
    }

    fun attachSurfaceView(
        slotId: Int,
        surfaceView: SurfaceView,
        holderLookup: (Int) -> MpvSurfaceTarget?,
    ) {
        val binding = SurfaceBinding(slotId, surfaceView, holderLookup)
        val previous = synchronized(stateLock) {
            if (bindings[slotId]?.view === surfaceView) return
            bindings.put(slotId, binding)
        }
        previous?.unregister()
        surfaceView.holder.addCallback(binding)
        binding.update()
    }

    fun detachSurfaceView(slotId: Int, surfaceView: SurfaceView? = null) {
        val binding = synchronized(stateLock) {
            if (surfaceView != null && bindings[slotId]?.view !== surfaceView) return
            bindings.remove(slotId)
        }
        binding?.unregister()
    }

    fun attachSurfaceToHolder(holder: MpvSurfaceTarget, surfaceView: SurfaceView) {
        val binding = synchronized(stateLock) { bindings[holder.slotId] } ?: return
        if (binding.view === surfaceView) binding.update()
    }

    /**
     * All callback bookkeeping runs on main. A retired binding ignores creation and resize, but
     * stays registered until native detach finishes so destruction can still wait for that work.
     */
    private inner class SurfaceBinding(
        val slotId: Int,
        val view: SurfaceView,
        val lookup: (Int) -> MpvSurfaceTarget?,
    ) : SurfaceHolder.Callback {
        private var owner: MpvSurfaceTarget? = null
        private val leases = mutableSetOf<MpvNativeSurfaceState.Lease>()
        private var retired = false

        override fun surfaceCreated(surfaceHolder: SurfaceHolder) = update()

        override fun surfaceChanged(surfaceHolder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (width > 0 && height > 0) update(width, height)
        }

        fun update(width: Int = view.width, height: Int = view.height) {
            if (synchronized(stateLock) { bindings[slotId] !== this }) return
            val holder = lookup(slotId) ?: return
            if (holder.isDisposedOrDestroying()) return
            val surface = view.holder.surface ?: return
            if (!surface.isValid) return
            if (holder.surfaceAttachedToMpv && holder.attachedSurfaceView !== view) {
                detachSurfaceFromHolder(holder)
            }
            val state = holder.nativeSurface
            val (lease, isNewLease) = state.acquireIfActive { released ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    leases.remove(released)
                    if (leases.isEmpty()) owner = null
                    removeCallbackIfIdle()
                }
            } ?: return
            owner = holder
            holder.attachedSurfaceView = view
            holder.surfaceAttachedToMpv = true
            leases.add(lease)
            val targetVo = holder.activeVo
            val submitted = holder.nativeExecutor.submit {
                state.attachOrResize(
                    lease,
                    isValid = { surface.isValid },
                    attach = { holder.mpv.attachSurface(surface) },
                    resize = {
                        if (width > 0 && height > 0) {
                            holder.mpv.setOptionString("android-surface-size", "${width}x${height}")
                        }
                    },
                    restoreOutput = {
                        if (!isBackgroundAudioOnly()) holder.mpv.setPropertyString("vo", targetVo)
                    },
                )
            }
            if (!submitted && isNewLease) {
                holder.surfaceAttachedToMpv = false
                holder.attachedSurfaceView = null
                leases.remove(lease)
                if (leases.isEmpty()) owner = null
                state.abortAcquire(lease)
                removeCallbackIfIdle()
            }
        }

        private fun retireOwner() {
            // The slot map may already be empty or point at the next holder when destroy arrives.
            val holder = owner ?: return
            owner = null
            if (holder.attachedSurfaceView === view && !holder.isDisposedOrDestroying()) {
                detachSurfaceFromHolder(holder)
            }
        }

        override fun surfaceDestroyed(surfaceHolder: SurfaceHolder) {
            retireOwner()
            // Never hold the engine lock or wait for an unrelated slot. Bound the total wait
            // even when rapid retunes left multiple native handles draining for this view.
            val deadline = System.nanoTime() +
                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(MpvSerialExecutor.DEFAULT_SURFACE_DETACH_TIMEOUT_MS)
            for (lease in leases) {
                val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (!lease.awaitRelease(remaining.coerceAtLeast(0L))) {
                    android.util.Log.w("MpvSurface", "Slot $slotId native surface detach is still pending")
                    break
                }
            }
        }

        fun unregister() {
            retired = true
            retireOwner()
            removeCallbackIfIdle()
        }

        private fun removeCallbackIfIdle() {
            if (retired && leases.isEmpty()) view.holder.removeCallback(this)
        }
    }

    fun detachSurfaceFromHolder(holder: MpvSurfaceTarget, awaitDetach: Boolean = false) {
        holder.interruptOutputObservation()
        val wasAttached = holder.surfaceAttachedToMpv
        val lease = holder.nativeSurface.retire()
        holder.surfaceAttachedToMpv = false
        holder.attachedSurfaceView = null
        if (!wasAttached || holder.isDisposedOrDestroying()) return
        val detachBlock: () -> Unit = {
            detachNative(holder)
            holder.nativeSurface.finishDetach(lease)
        }
        if (awaitDetach) {
            holder.nativeExecutor.submitAndAwaitQuietly(block = detachBlock)
        } else {
            holder.nativeExecutor.submit(detachBlock)
        }
    }

    // Also called by disposal on the native executor when normal queued detach work was skipped.
    fun detachNative(holder: MpvSurfaceTarget) {
        if (!holder.nativeSurfaceAttached) return
        runCatching { holder.mpv.setPropertyString("vo", "null") }
        runCatching { holder.mpv.detachSurface() }
        holder.nativeSurfaceAttached = false
    }

    fun applyAspectMode(holder: MpvSurfaceTarget) {
        if (holder.isDisposedOrDestroying()) return
        val mode = holder.aspectMode
        val margins = useSubtitleMargins
        holder.nativeExecutor.submit {
            applyAspectModeNative(holder.mpv, mode)
            holder.mpv.setPropertyString("sub-use-margins", if (margins) "yes" else "no")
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
                val (aspectOverride, panscan) = SharedMpvOptions.aspectModeProperties(mode)
                mpv.setPropertyString("video-aspect-override", aspectOverride)
                mpv.setPropertyDouble("panscan", panscan)
            }
        }
    }
}
