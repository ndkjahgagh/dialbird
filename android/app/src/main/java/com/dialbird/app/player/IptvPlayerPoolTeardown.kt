package com.dialbird.app.player

import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.player.IptvPlayerPool.Companion.STAGGERED_SLOT_TEARDOWN_MS
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Slot stopping, staggered teardown, full pool release, memory-pressure buffer shedding,
 * and thermal throttling helpers extracted from [IptvPlayerPool].
 */

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
    val runRelease = {
        val excessIndices = slots.keys.filter { it !in keepSlots }.sortedDescending()
        excessIndices.forEachIndexed { order, idx ->
            ext_releaseSlotOnMain(idx, staggerReleaseDelayMs = order * STAGGERED_SLOT_TEARDOWN_MS)
        }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        runRelease()
    } else {
        mainHandler.post(runRelease)
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_stopStream(slot: ManagedSlot, clearItems: Boolean, keepDecoders: Boolean) {
    val renderedFrame = slot.firstFrameRendered
    slot.prepGen++
    cancelBlackScreenWatchdog(slot)
    cancelFrameWatchdog(slot)
    cancelTileNoFirstFrameWatchdog(slot)
    // Both fresh tunes and same-channel retries enter through ext_stopStream.
    slot.tileOutput.reset(slot.videoOutputGuard)
    slot.renderedSurface = null
    slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
    slot.pendingSeekRunnable = null
    slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
    slot.scrubbingOffRunnable = null
    slot.seekCoalescer.reset()
    slot.hfrDropBurstDetector.reset()
    slot.audioTrackStallDetector.reset()
    runCatching { slot.player.setScrubbingModeEnabled(false) }
    slot.player.volume = 0f
    slot.audioConfirmed = false
    slot.hasReachedReady = false
    slot.firstFrameRendered = false
    slot.measuredPresentedFpsFloat = 0f
    slot.degradedCompositionDetected = false
    slot.audioUnderrunCount = 0
    slot.rebufferCount = 0
    slot.hfrDropBurstCount = 0
    slot.multiViewHfrRecovery = MultiViewHfrRecovery()
    slot.thermalForceDecimation = false
    slot.dropBurstForceDecimation = false
    slot.mpvRouteNotificationSent = false
    slot.activeVideoDecoderName = ""
    slot.renderedChannel.value = null
    slot.displayAspectRatio = 16f / 9f
    slot.displayAspectRatioState.floatValue = 16f / 9f
    slot.portalJob?.cancel()
    slot.portalJob = null
    slot.activeSmbProxyUrl?.let { proxyUrl ->
        slot.activeSmbProxyUrl = null
        revokeSmbLoopbackUrl(proxyUrl)
    }
    slot.frameListener?.let { fl ->
        runCatching { slot.player.clearVideoFrameMetadataListener(fl) }
        slot.frameListener = null
    }
    slot.transport?.retire()
    slot.transport = null
    slot.mediaBytes = AtomicLong()
    slot.emptyHttpResponse = false
    slot.trackedAudio.set(null)
    slot.radioConfirmed = false
    slot.radioCheck?.let { mainHandler.removeCallbacks(it) }
    slot.radioCheck = null
    slot.bitrateEstimator.reset()
    releaseLoudnessEnhancer(slot)
    if (slot.slotIndex == 0) {
        NativeSubtitleCueBridge.clearIfOwner(this)
        if (slot.assHandler != null) {
            boundAssOverlayController?.clear()
        }
    }
    slot.player.playWhenReady = false
    // The stream itself closes either way. Only the fate of idle decoders differs.
    if (keepDecoders) slot.zapDecoders.begin(renderedFrame) else slot.zapDecoders.end()
    slot.player.stop()
    if (clearItems) slot.player.clearMediaItems()
    if (!slot.isMultiViewMode) {
        slot.uhdFrameRateRecovery.reset(
            slot.trackSelector.parameters.maxVideoFrameRate, slot.currentResolutionTier?.maxFps,
        )?.let { limit ->
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setMaxVideoFrameRate(limit).build()
        }
    }
    StreamCapacity.device.release(slot)
    if (slots.values.none { it !== slot && it.player.playbackState != Player.STATE_IDLE }) {
        playbackCookieJar.clear()
    }
    notifySlotUpdated(slot.slotIndex)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseSlot(slotIndex: Int) {
    val token = synchronized(lifecycleLock) {
        slotLifecycleCoordinator.beginReleaseSlot(slotIndex)
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        ext_releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
    } else {
        mainHandler.post {
            val shouldRun = synchronized(lifecycleLock) {
                slotLifecycleCoordinator.shouldExecuteReleaseSlot(slotIndex, token)
            }
            if (shouldRun) {
                ext_releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseSlotOnMain(slotIndex: Int, staggerReleaseDelayMs: Long) {
    val removed = slots.remove(slotIndex) ?: return
    stopStream(removed)
    releaseLoudnessEnhancer(removed)
    removed.assHandler?.let { handler ->
        if (slotIndex == 0) {
            boundAssOverlayController?.bindAssHandler(null)
        } else if (boundAssOverlayController != null) {
            runCatching {
                handler.renderCallback = null
                handler.videoTimeCallback = null
            }
        }
        runCatching { handler.release() }
    }
    removed.assHandler = null
    removed.mediaSession?.let { session ->
        // Order matters: detach from MediaPlaybackService (removeSession) first so the service never
        // holds a released session, then release the session, and only then the player it wraps.
        runCatching { BackgroundSessionRegistry.withdraw(session) }
        runCatching { session.release() }
    }
    removed.mediaSession = null
    runCatching { removed.frameListener?.let { removed.player.clearVideoFrameMetadataListener(it) } }
    removed.frameListener = null
    removed.released = true
    runCatching { removed.player.clearVideoSurface() }
    if (staggerReleaseDelayMs > 0L && !poolReleased) {
        lateinit var staggeredTask: Runnable
        staggeredTask = Runnable {
            pendingStaggeredReleaseRunnables.remove(staggeredTask)
            runCatching {
                if (!removed.player.isReleased) {
                    removed.player.release()
                }
            }
        }
        pendingStaggeredReleaseRunnables.add(staggeredTask)
        mainHandler.postDelayed(staggeredTask, staggerReleaseDelayMs)
    } else {
        runCatching {
            if (!removed.player.isReleased) {
                removed.player.release()
            }
        }
    }
    slotEventObservers.forEach { it.onSlotRemoved(slotIndex) }
    onPoolChanged?.invoke()
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseMultiViewSlots() {
    val runRelease = {
        focusedAudioSlot = 0
        lastMultiViewLayoutParams = null
        val mvIndices = slots.values.filter { it.isMultiViewMode }.map { it.slotIndex }.sortedDescending()
        mvIndices.forEach { ext_releaseSlotOnMain(it, staggerReleaseDelayMs = 0L) }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        runRelease()
    } else {
        mainHandler.post(runRelease)
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseAll() {
    val token = synchronized(lifecycleLock) {
        slotLifecycleCoordinator.beginReleaseAll()
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        ext_releaseAllOnMain()
    } else {
        mainHandler.post {
            val releaseWholePool = synchronized(lifecycleLock) {
                slotLifecycleCoordinator.shouldExecuteReleaseAll(token)
            }
            if (releaseWholePool) {
                ext_releaseAllOnMain()
            } else {
                val staleIds = synchronized(lifecycleLock) {
                    slotLifecycleCoordinator.staleSlotsAfterReleaseAll(ArrayList(slots.keys), token)
                }
                staleIds.forEach { ext_releaseSlotOnMain(it, staggerReleaseDelayMs = 0L) }
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_releaseAllOnMain() {
    focusedAudioSlot = 0
    lastMultiViewLayoutParams = null
    poolReleased = true
    pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingAudioReceiverRunnable = null
    pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingAudioHotplugRunnable = null
    // Drain any staggered player releases synchronously on Main before finishing teardown.
    val pendingStaggered = ArrayList(pendingStaggeredReleaseRunnables)
    pendingStaggeredReleaseRunnables.clear()
    for (task in pendingStaggered) {
        mainHandler.removeCallbacks(task)
        runCatching { task.run() }
    }
    poolScope.coroutineContext[Job]?.cancel()
    poolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    for (idx in ArrayList(slots.keys)) {
        ext_releaseSlotOnMain(idx, staggerReleaseDelayMs = 0L)
    }
    boundAssOverlayController?.bindAssHandler(null)
    boundAssOverlayController = null
    NativeSubtitleCueBridge.clearIfOwner(this)
    slotBitstreamForceFailed.clear()
    slotTunnelingFailed.clear()
    slotHdrFallbackAttempted.clear()
    slotStripHdr10Plus.clear()
    slotHdrForceMode.clear()
    slotAudioGainPercentMap.clear()
    slotLastAudioSignature.clear()
    playbackCookieJar.clear()
    LiveTimeshiftCache.releaseAndClear(context)
    synchronized(smbLoopbackProxyLock) {
        runCatching { smbLoopbackProxyInstance?.close() }
        smbLoopbackProxyInstance = null
    }
    synchronized(smbMedia3PoolLock) {
        runCatching { smbMedia3PoolInstance?.close() }
        smbMedia3PoolInstance = null
    }
    if (audioReceiverRegistered) {
        val rec = audioCapabilitiesReceiver
        audioCapabilitiesReceiver = null
        audioReceiverRegistered = false
        if (rec != null) {
            runCatching { rec.unregister() }
        }
    }
    val devCb = audioDeviceCallback
    audioDeviceCallback = null
    if (devCb != null) {
        val am = context.applicationContext.getSystemService(AudioManager::class.java)
        if (am != null) {
            runCatching { am.unregisterAudioDeviceCallback(devCb) }
        }
    }
    mainHandler.removeCallbacks(clearTrimMemoryRunnable)
    memoryTrimLevel = 0
    IptvPlayerPoolRuntimeState.unregisterActivePool(this)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_registerExternalLoadControl(loadControl: DynamicAdaptiveLoadControl) {
    synchronized(externalLoadControlRefs) {
        externalLoadControlRefs.removeAll { it.get() == null || it.get() === loadControl }
        externalLoadControlRefs.add(WeakReference(loadControl))
        loadControl.shedBuffersForMemoryPressure(memoryTrimLevel)
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_snapshotExternalLoadControls(): List<DynamicAdaptiveLoadControl> =
    synchronized(externalLoadControlRefs) {
        externalLoadControlRefs.removeAll { it.get() == null }
        externalLoadControlRefs.mapNotNull { it.get() }
    }

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_clearMemoryPressureInternal() {
    if (poolReleased) return
    memoryTrimLevel = 0
    mainHandler.removeCallbacks(clearTrimMemoryRunnable)
    for (slot in slots.values) {
        if (!slot.released) {
            slot.loadControl.clearMemoryPressure()
        }
    }
    for (lc in ext_snapshotExternalLoadControls()) {
        lc.clearMemoryPressure()
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_clearMemoryPressure() {
    if (poolReleased) return
    val dispatch = Runnable { ext_clearMemoryPressureInternal() }
    if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_handleTrimMemory(level: Int) {
    if (poolReleased) return
    val dispatch = Runnable {
        if (poolReleased) return@Runnable
        memoryTrimLevel = level.coerceAtLeast(0)
        for (slot in slots.values) {
            if (!slot.released) {
                if (underMemoryPressure) slot.zapDecoders.end()
                slot.loadControl.shedBuffersForMemoryPressure(level)
            }
        }
        for (lc in ext_snapshotExternalLoadControls()) {
            lc.shedBuffersForMemoryPressure(level)
        }
        mainHandler.removeCallbacks(clearTrimMemoryRunnable)
        if (level > 0) {
            // H44: Never latch memory-pressure shedding permanently; auto-restore after 60s.
            mainHandler.postDelayed(clearTrimMemoryRunnable, 60_000L)
        }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_handleThermalStatusChanged(status: Int) {
    if (poolReleased) return
    val dispatch = Runnable {
        if (poolReleased) return@Runnable
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
            val severeCap = if (status >= PowerManager.THERMAL_STATUS_CRITICAL) {
                MultiViewTileVideoCap(640, 360, 30, 800_000)
            } else {
                MultiViewTileVideoCap(854, 480, 30, 1_500_000)
            }
            for (slot in slots.values) {
                if (slot.released || !slot.isMultiViewMode) continue
                val isSecondary = !slot.isPrimaryOrFocusedMultiViewTile
                slot.thermalForceDecimation = isSecondary
                if (!isSecondary) continue
                slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                    .setMaxVideoSize(severeCap.maxWidth, severeCap.maxHeight)
                    .setMaxVideoFrameRate(severeCap.maxFrameRate)
                    .setMaxVideoBitrate(severeCap.maxBitrateBps)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setForceHighestSupportedBitrate(false)
                    .build()
            }
        } else {
            // M08: always clear thermal decimation across ALL slots on cooling, even if layout snapshot is absent.
            for ((_, slot) in slots) {
                if (!slot.released) slot.thermalForceDecimation = false
            }
            lastMultiViewLayoutParams?.let { mv ->
                updateMultiViewTileVideoCaps(
                    layout = mv.layout,
                    focusedSlotIndex = mv.focusedSlotIndex,
                    tileCount = mv.tileCount,
                    smartScalingEnabled = mv.smartScalingEnabled,
                )
            }
        }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
}
