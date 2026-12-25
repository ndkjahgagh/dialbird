package com.dialbird.app.player

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.player.IptvPlayerPool.Companion.LiveEdgeJumpAction
import com.dialbird.app.player.IptvPlayerPool.Companion.PRIMARY_DISPLAY_CACHE_TTL_MS
import com.dialbird.app.player.IptvPlayerPool.Companion.THERMAL_STATUS_CACHE_TTL_MS
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Runtime registry, thermal/display caches, and pure helper implementations backing
 * [IptvPlayerPool.Companion].
 */
internal object IptvPlayerPoolRuntimeState {
    private val activePoolsLock = Any()
    private val activePoolRefs = ArrayList<WeakReference<IptvPlayerPool>>()

    private data class CachedDisplayMetrics(
        val value: Triple<Int, Int, Int>,
        val capturedElapsedMs: Long,
    )

    @Volatile
    private var latestThermalStatus: Int = 0

    @Volatile
    private var latestThermalStatusUpdatedElapsedMs: Long = Long.MIN_VALUE

    @Volatile
    private var cachedPrimaryDisplayMetrics: CachedDisplayMetrics? = null

    var monotonicClockMsProvider: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    }

    fun invalidatePrimaryDisplayCache() {
        cachedPrimaryDisplayMetrics = null
    }

    fun resetDynamicCachesForTest() {
        latestThermalStatus = 0
        latestThermalStatusUpdatedElapsedMs = Long.MIN_VALUE
        cachedPrimaryDisplayMetrics = null
        monotonicClockMsProvider = {
            runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }
    }

    fun registerActivePool(pool: IptvPlayerPool) {
        synchronized(activePoolsLock) {
            activePoolRefs.removeAll { it.get() == null || it.get() === pool }
            activePoolRefs.add(WeakReference(pool))
        }
    }

    fun unregisterActivePool(pool: IptvPlayerPool) {
        synchronized(activePoolsLock) {
            activePoolRefs.removeAll { it.get() == null || it.get() === pool }
        }
    }

    private fun snapshotActivePools(): List<IptvPlayerPool> = synchronized(activePoolsLock) {
        activePoolRefs.removeAll { it.get() == null }
        activePoolRefs.mapNotNull { it.get() }
    }

    fun notifyTrimMemory(level: Int) {
        for (pool in snapshotActivePools()) {
            pool.handleTrimMemory(level)
        }
    }

    fun notifyHostForeground() {
        for (pool in snapshotActivePools()) {
            pool.clearMemoryPressure()
        }
    }

    fun notifyThermalStatus(status: Int) {
        latestThermalStatus = status
        latestThermalStatusUpdatedElapsedMs = monotonicClockMsProvider()
        for (pool in snapshotActivePools()) {
            pool.handleThermalStatusChanged(status)
        }
    }

    fun cachedThermalStatus(
        context: Context,
        querier: (Context) -> Int = ::queryThermalStatus,
    ): Int {
        val nowMs = monotonicClockMsProvider()
        val lastUpdated = latestThermalStatusUpdatedElapsedMs
        if (lastUpdated != Long.MIN_VALUE && (nowMs - lastUpdated) in 0L until THERMAL_STATUS_CACHE_TTL_MS) {
            return latestThermalStatus
        }
        val fresh = querier(context)
        latestThermalStatus = fresh
        latestThermalStatusUpdatedElapsedMs = nowMs
        return fresh
    }

    fun queryThermalStatus(context: Context): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        return runCatching {
            context.applicationContext.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
        }.getOrDefault(0)
    }

    @Suppress("DEPRECATION")
    fun queryPrimaryDisplayMaxSizeAndFps(
        context: Context,
        querier: (Context) -> Triple<Int, Int, Int> = ::queryPrimaryDisplayMaxSizeAndFpsUncached,
    ): Triple<Int, Int, Int> {
        val nowMs = monotonicClockMsProvider()
        val cached = cachedPrimaryDisplayMetrics
        if (cached != null && (nowMs - cached.capturedElapsedMs) in 0L until PRIMARY_DISPLAY_CACHE_TTL_MS) {
            return cached.value
        }
        val fresh = querier(context)
        cachedPrimaryDisplayMetrics = CachedDisplayMetrics(fresh, nowMs)
        return fresh
    }

    @Suppress("DEPRECATION")
    internal fun queryPrimaryDisplayMaxSizeAndFpsUncached(context: Context): Triple<Int, Int, Int> = runCatching {
        val dm = context.applicationContext.getSystemService(DisplayManager::class.java)
        val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return@runCatching Triple(3840, 2160, 60)
        val w = maxOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(1280)
        val h = minOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(720)
        val fps = mode.refreshRate.roundToInt().coerceIn(60, 240)
        Triple(w, h, fps)
    }.getOrDefault(Triple(3840, 2160, 60))
}

internal fun computeSlotStructuralSignatureImpl(
    isMultiView: Boolean,
    preferExtensionAudio: Boolean,
    effectiveExtAudio: Boolean,
    enableMediaSession: Boolean,
    config: PlayerEngineConfig,
    poolDownmix: Boolean,
    skipDownmixForSpatializer: Boolean,
    forceLocalPcmForDsp: Boolean,
    btActive: Boolean,
    bitstreamForceFailed: Boolean,
    effectiveDoviMode: DoviProfile7Mode,
    stripHdr10Plus: Boolean,
    useLibass: Boolean,
    effectiveTunneling: Boolean,
    latestAudioCapabilitiesSig: Int,
    backBufferDurationUs: Long,
    retainBackBufferFromKeyframe: Boolean,
): String = buildString {
    append(isMultiView).append('|')
    append(preferExtensionAudio).append('|')
    append(effectiveExtAudio).append('|')
    append(enableMediaSession).append('|')
    append(config.audioOutputMode.name).append('|')
    append(config.videoDecoderMode.name).append('|')
    append(poolDownmix).append('|')
    append(skipDownmixForSpatializer).append('|')
    append(forceLocalPcmForDsp).append('|')
    append(btActive).append('|')
    append(bitstreamForceFailed).append('|')
    append(config.forceTrueHdPassthrough).append('|')
    append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name }).append('|')
    append(effectiveDoviMode.name).append('|')
    append(stripHdr10Plus).append('|')
    append(useLibass).append('|')
    append(effectiveTunneling).append('|')
    append(latestAudioCapabilitiesSig).append('|')
    append(backBufferDurationUs).append('|')
    append(retainBackBufferFromKeyframe)
}

internal fun formatDecoderModeLabelImpl(
    activeVideoDecoderName: String,
    requestedMode: VideoDecoderMode,
): String {
    if (activeVideoDecoderName.isBlank()) return requestedMode.name
    val isSw = isSoftwareCodecImpl(activeVideoDecoderName, false) ||
        activeVideoDecoderName.contains("ffmpeg", ignoreCase = true) ||
        activeVideoDecoderName.contains("dav1d", ignoreCase = true)
    return when {
        isSw -> "SW ($activeVideoDecoderName)"
        requestedMode == VideoDecoderMode.SOFTWARE -> "HW fallback ($activeVideoDecoderName; SW requested)"
        else -> "HW ($activeVideoDecoderName)"
    }
}

internal fun isTvDeviceImpl(context: Context): Boolean = runCatching {
    context.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true
}.getOrDefault(false)

@OptIn(UnstableApi::class)
internal fun isFfmpegAudioAvailableImpl(): Boolean = runCatching {
    FfmpegLibrary.isAvailable()
}.getOrDefault(false)

internal fun isSoftwareCodecImpl(name: String, softwareOnlyFlag: Boolean): Boolean =
    softwareOnlyFlag ||
        name.startsWith("OMX.google.", ignoreCase = true) ||
        name.startsWith("c2.android.", ignoreCase = true) ||
        name.contains(".sw.", ignoreCase = true) ||
        name.endsWith(".sw", ignoreCase = true) ||
        name.startsWith("OMX.ffmpeg.", ignoreCase = true) ||
        name.startsWith("c2.ffmpeg.", ignoreCase = true)

internal fun hasSoftwareVideoDecoderImpl(): Boolean = runCatching {
    val list = DeviceMediaCapabilities.getCodecInfos()
    list.any { info ->
        !info.isEncoder &&
            info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) } &&
            isSoftwareCodecImpl(
                name = info.name,
                softwareOnlyFlag = Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly,
            )
    }
}.getOrDefault(true)

internal fun computeLiveBehindOffsetMsImpl(
    currentLiveOffsetMs: Long,
    durationMs: Long,
    currentPositionMs: Long,
    bufferedPositionMs: Long,
): Long {
    if (currentLiveOffsetMs != C.TIME_UNSET && currentLiveOffsetMs >= -5_000L) {
        return currentLiveOffsetMs.coerceAtLeast(0L)
    }
    val pos = currentPositionMs.coerceAtLeast(0L)
    if (durationMs != C.TIME_UNSET && durationMs > 0L && durationMs > pos) {
        return (durationMs - pos).coerceAtLeast(0L)
    }
    if (bufferedPositionMs != C.TIME_UNSET && bufferedPositionMs > pos) {
        return (bufferedPositionMs - pos).coerceAtLeast(0L)
    }
    return 0L
}

internal fun planJumpToLiveEdgeImpl(
    isDynamicLiveWindow: Boolean,
    isSeekable: Boolean,
    isReady: Boolean,
    currentPositionMs: Long,
    bufferedPositionMs: Long,
    pausedDurationMs: Long = 0L,
): LiveEdgeJumpAction {
    if (isDynamicLiveWindow) return LiveEdgeJumpAction.SEEK_DEFAULT
    val pos = currentPositionMs.coerceAtLeast(0L)
    val target = (bufferedPositionMs - 500L).coerceAtLeast(pos)
    return when {
        pausedDurationMs >= 4_000L &&
            (!isSeekable || bufferedPositionMs == C.TIME_UNSET || (bufferedPositionMs - pos) < pausedDurationMs - 4_000L) ->
            LiveEdgeJumpAction.REPREPARE
        isSeekable && bufferedPositionMs != C.TIME_UNSET && target > pos + 500L ->
            LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD
        isReady && bufferedPositionMs != C.TIME_UNSET && (bufferedPositionMs - pos) <= 4_000L ->
            LiveEdgeJumpAction.RESUME_AT_EDGE
        else -> LiveEdgeJumpAction.REPREPARE
    }
}
