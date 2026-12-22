package com.dialbird.app.windows.desktop.player

import com.dialbird.app.windows.desktop.Win32DisplayNative
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class HdrSignalType {
    SDR,
    HDR10,
    HDR10_PLUS,
    HLG,
    DOLBY_VISION,
    ;

    val isHdr: Boolean get() = this != SDR
}

enum class HdrToggleDecision {
    NO_OP,
    ENABLE_SYSTEM_HDR,
    RESTORE_SYSTEM_SDR,
}

data class DisplayHdrCapability(
    val supported: Boolean,
    val currentlyEnabled: Boolean,
    val forceDisabled: Boolean = false,
    val colorEncoding: Int = 0,
    val bitsPerColorChannel: Int = 8,
    val displayName: String = "",
) {
    val canAutoEnableHdr: Boolean
        get() = supported && !forceDisabled && !currentlyEnabled
}

/**
 * ITU-R BT.2408 HDR reference diffuse white (`203 cd/m²`) / SDR subtitle brightness metadata
 * exposed for Dialbird HUD badges and `libass`/Skia subtitle white-level dimming.
 */
data class Bt2408WhiteLevelMetadata(
    val isHdr: Boolean,
    val brightnessPercent: Int,
    val referenceWhiteNits: Float,
    val subtitleDimmingFactor: Float,
    val mpvSubColorArg: String,
) {
    companion object {
        const val BT2408_REFERENCE_WHITE_NITS: Float = 203f
        const val SDR_REFERENCE_WHITE_NITS: Float = 100f
        const val MIN_BRIGHTNESS_PERCENT: Int = 30
        const val MAX_BRIGHTNESS_PERCENT: Int = 100

        val SDR_DEFAULT = Bt2408WhiteLevelMetadata(
            isHdr = false,
            brightnessPercent = 100,
            referenceWhiteNits = SDR_REFERENCE_WHITE_NITS,
            subtitleDimmingFactor = 1.0f,
            mpvSubColorArg = "1.000/1.000/1.000/1.0",
        )
    }
}

interface WindowsDisplayHdrBackend {
    fun queryDisplayCapability(targetHwnd: Long = 0L): DisplayHdrCapability?
    fun setAdvancedColorEnabled(targetHwnd: Long = 0L, enabled: Boolean): Boolean

    fun resolveMonitorKey(targetHwnd: Long = 0L): String? =
        queryDisplayCapability(targetHwnd)?.displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (targetHwnd != 0L) "hwnd:$targetHwnd" else null

    fun queryMonitorCapability(monitorKey: String, targetHwnd: Long): DisplayHdrCapability? =
        if (monitorKey.equals(resolveMonitorKey(targetHwnd), ignoreCase = true)) queryDisplayCapability(targetHwnd)
        else null

    fun setAdvancedColorEnabledForMonitor(monitorKey: String, targetHwnd: Long = 0L, enabled: Boolean): Boolean =
        setAdvancedColorEnabled(targetHwnd, enabled)
}

/**
 * Kodi clean-room P1 Windows Native System HDR Auto-Toggle controller backed by Win32
 * `DISPLAYCONFIG` (`QueryDisplayConfig`, `DisplayConfigGetDeviceInfo`, `DisplayConfigSetDeviceInfo`).
 *
 * Strictly enables Windows Advanced Color ONLY when:
 * 1. HDR10 / HDR10+ / HLG / Dolby Vision playback is active,
 * 2. Auto-HDR toggle is enabled, and
 * 3. The target monitor supports Advanced Color and is currently in SDR mode.
 *
 * Restores SDR cleanly on stop, switch to SDR, multi-monitor window move (Monitor A -> Monitor B),
 * or app exit ONLY if Dialbird itself toggled that monitor into HDR mode (never turning off HDR
 * that the user already had enabled).
 *
 * Callers on `libmpv` event/render threads use [onSlotFormatChangedAsync] /
 * [onSlotStoppedOrReleasedAsync] so blocking 1–3s DWM mode transitions run coalesced on a dedicated
 * single-thread background executor instead of stalling playback threads.
 */
class WindowsDisplayHdrController(
    private val backend: WindowsDisplayHdrBackend = Win32DisplayHdrBackend(),
    initialAutoToggleEnabled: Boolean = true,
    /** M178: Optional persistent marker file so a crash/kill while HDR is active is restored on next run. */
    private val markerFile: File? = null,
) : AutoCloseable {
    private val stateLock = Any()
    private val backendLock = Any()
    private val activeSlotHdr = HashMap<Int, Boolean>()

    @Volatile
    var autoToggleEnabled: Boolean = initialAutoToggleEnabled
        private set

    @Volatile
    var toggledToHdrByDialbird: Boolean = false
        private set

    @Volatile
    var switchedTargetHwnd: Long = 0L
        private set

    @Volatile
    var activeMonitorKey: String? = null
        private set

    @Volatile
    private var activeTargetHwnd: Long = 0L

    private var shutdownHook: Thread? = null
    private val closed = AtomicBoolean(false)
    private val crashMarkerChecked = AtomicBoolean(false)
    private val detachedMonitors = linkedSetOf<String>()
    @Volatile private var pendingMonitorRestore = false

    internal fun recoverCrashMarkerAsync() {
        if (markerFile?.isFile == true) scheduleCoalescedAsyncReconcile()
    }
    private val asyncDirty = AtomicBoolean(false)
    private val drainScheduled = AtomicBoolean(false)
    private val executorLock = Any()
    @Volatile
    private var asyncExecutor: ExecutorService? = null

    private fun getOrCreateAsyncExecutor(): ExecutorService? = synchronized(executorLock) {
        if (closed.get()) return@synchronized null
        asyncExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-win32-hdr-worker").apply { isDaemon = true }
        }.also { asyncExecutor = it }
    }

    fun queryCurrentDisplayCapability(targetHwnd: Long = activeTargetHwnd): DisplayHdrCapability? =
        backend.queryDisplayCapability(targetHwnd)

    fun setAutoToggleEnabled(enabled: Boolean): HdrToggleDecision {
        synchronized(stateLock) {
            autoToggleEnabled = enabled
        }
        return synchronized(backendLock) {
            reconcileFromCurrentStateLocked()
        }
    }

    fun onSlotFormatChanged(
        slotId: Int,
        hdrFormat: String,
        dolbyVisionProfile: Int = 0,
        hdr10PlusPresent: Boolean = false,
        targetHwnd: Long = activeTargetHwnd,
    ): HdrToggleDecision {
        recordSlotFormatChange(
            slotId = slotId,
            hdrFormat = hdrFormat,
            dolbyVisionProfile = dolbyVisionProfile,
            hdr10PlusPresent = hdr10PlusPresent,
            targetHwnd = targetHwnd,
        )
        return synchronized(backendLock) {
            reconcileFromCurrentStateLocked()
        }
    }

    /**
     * Non-blocking coalesced variant for `libmpv` event/render threads: records the latest slot
     * format immediately and offloads Win32 `DisplayConfig` I/O to the dedicated HDR worker thread.
     */
    fun onSlotFormatChangedAsync(
        slotId: Int,
        hdrFormat: String,
        dolbyVisionProfile: Int = 0,
        hdr10PlusPresent: Boolean = false,
        targetHwnd: Long = activeTargetHwnd,
    ) {
        if (closed.get()) return
        recordSlotFormatChange(
            slotId = slotId,
            hdrFormat = hdrFormat,
            dolbyVisionProfile = dolbyVisionProfile,
            hdr10PlusPresent = hdr10PlusPresent,
            targetHwnd = targetHwnd,
        )
        scheduleCoalescedAsyncReconcile()
    }

    fun onDisplayTopologyChanged() {
        if (!closed.get() && (pendingMonitorRestore || toggledToHdrByDialbird || synchronized(stateLock) { activeSlotHdr.isNotEmpty() })) {
            scheduleCoalescedAsyncReconcile()
        }
    }

    fun onSlotStoppedOrReleased(slotId: Int): HdrToggleDecision {
        synchronized(stateLock) {
            activeSlotHdr.remove(slotId)
        }
        return synchronized(backendLock) {
            reconcileFromCurrentStateLocked()
        }
    }

    /** Non-blocking coalesced variant for `libmpv` stop/detach/release calls. */
    fun onSlotStoppedOrReleasedAsync(slotId: Int) {
        if (closed.get()) return
        val skipReconcile = synchronized(stateLock) {
            activeSlotHdr.remove(slotId) == null && !toggledToHdrByDialbird
        }
        if (skipReconcile) return
        scheduleCoalescedAsyncReconcile()
    }

    fun restoreIfModified(): Boolean {
        synchronized(stateLock) {
            activeSlotHdr.clear()
        }
        asyncDirty.set(false)
        return synchronized(backendLock) {
            if (!toggledToHdrByDialbird) return@synchronized false
            val ok = restoreActiveMonitorLocked()
            if (ok) {
                unregisterShutdownHookLocked()
            }
            ok
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        asyncDirty.set(false)
        val exec = synchronized(executorLock) {
            asyncExecutor.also { asyncExecutor = null }
        }
        exec?.shutdown()
        runCatching { exec?.awaitTermination(2, TimeUnit.SECONDS) }
        exec?.shutdownNow()
        synchronized(stateLock) {
            activeSlotHdr.clear()
        }
        synchronized(backendLock) {
            if (toggledToHdrByDialbird) {
                restoreActiveMonitorLocked()
            }
            unregisterShutdownHookLocked()
        }
    }

    internal val hasAsyncExecutorForTest: Boolean
        get() = synchronized(executorLock) { asyncExecutor != null }

    internal val isClosedForTest: Boolean
        get() = closed.get()

    internal fun awaitPendingAsyncForTest(timeoutMs: Long = 5_000L): Boolean {
        val exec = synchronized(executorLock) { asyncExecutor } ?: return true
        val latch = CountDownLatch(1)
        return runCatching {
            exec.execute { latch.countDown() }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    private fun recordSlotFormatChange(
        slotId: Int,
        hdrFormat: String,
        dolbyVisionProfile: Int,
        hdr10PlusPresent: Boolean,
        targetHwnd: Long,
    ) {
        val signal = classifyHdrSignal(
            hdrFormat = hdrFormat,
            dolbyVisionProfile = dolbyVisionProfile,
            hdr10PlusPresent = hdr10PlusPresent,
        )
        synchronized(stateLock) {
            if (targetHwnd != 0L) {
                activeTargetHwnd = targetHwnd
            }
            activeSlotHdr[slotId] = signal.isHdr
        }
    }

    private fun scheduleCoalescedAsyncReconcile() {
        asyncDirty.set(true)
        if (closed.get()) return
        if (!drainScheduled.compareAndSet(false, true)) return
        val exec = getOrCreateAsyncExecutor()
        if (exec == null) {
            drainScheduled.set(false)
            return
        }
        try {
            exec.execute { drainCoalescedReconcileLoop() }
        } catch (_: Throwable) {
            drainScheduled.set(false)
        }
    }

    private fun drainCoalescedReconcileLoop() {
        try {
            while (!closed.get()) {
                asyncDirty.set(false)
                synchronized(backendLock) {
                    if (!closed.get()) {
                        reconcileFromCurrentStateLocked()
                    }
                }
                if (!asyncDirty.get()) {
                    drainScheduled.set(false)
                    if (closed.get() || !asyncDirty.get() || !drainScheduled.compareAndSet(false, true)) {
                        break
                    }
                }
            }
        } finally {
            if (closed.get()) {
                drainScheduled.set(false)
            }
        }
    }

    private fun persistCrashMarker(monitorKey: String) {
        val file = markerFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText((detachedMonitors + monitorKey.trim()).joinToString("\n"), StandardCharsets.UTF_8)
        }
    }

    private fun deleteCrashMarker() {
        val file = markerFile ?: return
        runCatching {
            if (detachedMonitors.isNotEmpty()) file.writeText(detachedMonitors.joinToString("\n"), StandardCharsets.UTF_8)
            else if (file.exists()) file.delete()
        }
    }

    /** M178: If a prior session crashed while Dialbird had switched a monitor to HDR, adopt ownership so exit/stop restores SDR. */
    internal fun adoptOrClearCrashMarkerLocked() {
        if (!crashMarkerChecked.compareAndSet(false, true)) return
        val file = markerFile ?: return
        if (!file.isFile) return
        val savedKeys = runCatching { file.readLines(StandardCharsets.UTF_8) }.getOrNull()
        if (savedKeys == null) {
            crashMarkerChecked.set(false)
            return
        }
        detachedMonitors.addAll(savedKeys.map { it.trim() }.filter { it.isNotEmpty() })
        retryDetachedMonitorsLocked()
    }

    private fun retryDetachedMonitorsLocked() {
        if (detachedMonitors.isEmpty()) return
        for (key in detachedMonitors.toList()) {
            val cap = runCatching { backend.queryMonitorCapability(key, activeTargetHwnd) }.getOrNull() ?: continue
            if (!cap.currentlyEnabled) {
                detachedMonitors.remove(key)
            } else if (!toggledToHdrByDialbird) {
                detachedMonitors.remove(key)
                toggledToHdrByDialbird = true
                activeMonitorKey = key
                registerShutdownHookLocked()
            }
        }
        pendingMonitorRestore = detachedMonitors.isNotEmpty()
        if (!toggledToHdrByDialbird) deleteCrashMarker()
    }

    private fun restoreActiveMonitorLocked(): Boolean {
        val key = activeMonitorKey
        val hwnd = switchedTargetHwnd
        val restored = runCatching {
            if (key != null) {
                backend.setAdvancedColorEnabledForMonitor(key, hwnd, false)
            } else {
                backend.setAdvancedColorEnabled(hwnd, false)
            }
        }.getOrDefault(false)
        if (restored) {
            toggledToHdrByDialbird = false
            switchedTargetHwnd = 0L
            activeMonitorKey = null
            deleteCrashMarker()
        }
        return restored
    }

    private fun reconcileFromCurrentStateLocked(): HdrToggleDecision {
        if (pendingMonitorRestore) retryDetachedMonitorsLocked()
        adoptOrClearCrashMarkerLocked()
        if (!crashMarkerChecked.get()) return HdrToggleDecision.NO_OP
        val (autoEnabled, anyHdrActive, targetHwnd) = synchronized(stateLock) {
            Triple(autoToggleEnabled, activeSlotHdr.values.any { it }, activeTargetHwnd)
        }
        if (!autoEnabled || !anyHdrActive) {
            val decision = decideHdrToggle(
                autoToggleEnabled = autoEnabled,
                contentIsHdr = anyHdrActive,
                capability = null,
                toggledToHdrByDialbird = toggledToHdrByDialbird,
            )
            if (decision == HdrToggleDecision.RESTORE_SYSTEM_SDR) {
                val restored = restoreActiveMonitorLocked()
                if (restored) {
                    unregisterShutdownHookLocked()
                } else {
                    return HdrToggleDecision.NO_OP
                }
            }
            return decision
        }

        val currentMonitorKey = runCatching { backend.resolveMonitorKey(targetHwnd) }.getOrNull()
        var restoredPreviousMonitor = false
        if (toggledToHdrByDialbird) {
            val prevKey = activeMonitorKey
            val movedMonitors = prevKey != null &&
                currentMonitorKey != null &&
                !prevKey.equals(currentMonitorKey, ignoreCase = true)
            if (!movedMonitors) {
                return HdrToggleDecision.NO_OP
            }
            // Window moved from Monitor A -> Monitor B: restore Monitor A before evaluating Monitor B.
            if (!restoreActiveMonitorLocked()) {
                return HdrToggleDecision.NO_OP
            }
            unregisterShutdownHookLocked()
            restoredPreviousMonitor = true
        }

        val cap = runCatching { backend.queryDisplayCapability(targetHwnd) }.getOrNull()
        val decision = decideHdrToggle(
            autoToggleEnabled = autoEnabled,
            contentIsHdr = true,
            capability = cap,
            toggledToHdrByDialbird = toggledToHdrByDialbird,
        )
        if (decision == HdrToggleDecision.ENABLE_SYSTEM_HDR) {
            val effectiveKey = currentMonitorKey ?: cap?.displayName?.trim()?.takeIf { it.isNotEmpty() }
            if (effectiveKey != null) {
                persistCrashMarker(effectiveKey)
            }
            val switched = runCatching {
                if (effectiveKey != null) {
                    backend.setAdvancedColorEnabledForMonitor(effectiveKey, targetHwnd, true)
                } else {
                    backend.setAdvancedColorEnabled(targetHwnd, true)
                }
            }.getOrDefault(false)
            if (switched) {
                toggledToHdrByDialbird = true
                switchedTargetHwnd = targetHwnd
                activeMonitorKey = effectiveKey
                registerShutdownHookLocked()
                return HdrToggleDecision.ENABLE_SYSTEM_HDR
            } else {
                deleteCrashMarker()
            }
            return if (restoredPreviousMonitor) HdrToggleDecision.RESTORE_SYSTEM_SDR else HdrToggleDecision.NO_OP
        }
        return if (restoredPreviousMonitor) HdrToggleDecision.RESTORE_SYSTEM_SDR else decision
    }

    private fun registerShutdownHookLocked() {
        if (shutdownHook != null) return
        val hook = Thread({
            restoreIfModified()
        }, "dialbird-win32-hdr-restore").apply { isDaemon = true }
        if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
            shutdownHook = hook
        }
    }

    private fun unregisterShutdownHookLocked() {
        val hook = shutdownHook ?: return
        shutdownHook = null
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }

    internal class Win32DisplayHdrBackend : WindowsDisplayHdrBackend {
        private val switchedTargetsByHwnd = ConcurrentHashMap<Long, ResolvedDisplayTarget>()
        private val switchedTargetsByMonitorKey = ConcurrentHashMap<String, ResolvedDisplayTarget>()

        override fun resolveMonitorKey(targetHwnd: Long): String? {
            if (!Platform.isWindows()) return null
            return runCatching {
                resolveTargetDisplayPath(targetHwnd)?.monitorKey
                    ?: resolveGdiDeviceName(User32DisplayConfig.INSTANCE, targetHwnd)
            }.getOrNull()
        }

        override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability? {
            if (!Platform.isWindows()) return null
            return runCatching {
                val target = resolveTargetDisplayPath(targetHwnd) ?: return null
                target.capability
            }.getOrNull()
        }

        override fun queryMonitorCapability(monitorKey: String, targetHwnd: Long): DisplayHdrCapability? {
            if (!Platform.isWindows()) return null
            return resolveTargetDisplayPath(targetHwnd, explicitDeviceName = monitorKey)?.capability
        }

        override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean =
            setAdvancedColorInternal(monitorKey = null, targetHwnd = targetHwnd, enabled = enabled)

        override fun setAdvancedColorEnabledForMonitor(
            monitorKey: String,
            targetHwnd: Long,
            enabled: Boolean,
        ): Boolean = setAdvancedColorInternal(monitorKey = monitorKey, targetHwnd = targetHwnd, enabled = enabled)

        private fun setAdvancedColorInternal(
            monitorKey: String?,
            targetHwnd: Long,
            enabled: Boolean,
        ): Boolean {
            if (!Platform.isWindows()) return false
            val normalizedKey = monitorKey?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
            return runCatching {
                val cached = if (!enabled && normalizedKey == null) {
                    switchedTargetsByHwnd[targetHwnd]
                } else {
                    null
                }
                val target = resolveTargetDisplayPath(
                    targetHwnd = targetHwnd,
                    preferredTarget = cached,
                    explicitDeviceName = monitorKey?.trim()?.takeIf { it.isNotEmpty() },
                ) ?: return false
                val setState = DISPLAYCONFIG_SET_ADVANCED_COLOR_STATE().apply {
                    header.type = DISPLAYCONFIG_DEVICE_INFO_SET_ADVANCED_COLOR_STATE
                    header.size = size()
                    header.adapterId.LowPart = target.adapterLowPart
                    header.adapterId.HighPart = target.adapterHighPart
                    header.id = target.targetId
                    enableAdvancedColor = if (enabled) 1 else 0
                    write()
                }
                val ok = try {
                    User32DisplayConfig.INSTANCE.DisplayConfigSetDeviceInfo(setState.pointer) == ERROR_SUCCESS
                } finally {
                    java.lang.ref.Reference.reachabilityFence(setState)
                }
                if (ok && !enabled && monitorKey != null &&
                    queryMonitorCapability(monitorKey, targetHwnd)?.currentlyEnabled != false
                ) return false
                if (ok) {
                    val effectiveKey = (normalizedKey ?: target.monitorKey).uppercase(Locale.ROOT)
                    if (enabled) {
                        switchedTargetsByHwnd[targetHwnd] = target
                        switchedTargetsByMonitorKey[effectiveKey] = target
                    } else {
                        switchedTargetsByHwnd.remove(targetHwnd)
                        switchedTargetsByMonitorKey.remove(effectiveKey)
                    }
                }
                ok
            }.getOrDefault(false)
        }

        private data class ResolvedDisplayTarget(
            val adapterLowPart: Int,
            val adapterHighPart: Int,
            val targetId: Int,
            val capability: DisplayHdrCapability,
            val monitorDevicePath: String = "",
        ) {
            val monitorKey: String
                get() = monitorDevicePath.trim()
                    .ifEmpty { capability.displayName.trim() }
                    .ifEmpty { "$adapterLowPart:$adapterHighPart:$targetId" }
        }

        private fun resolveTargetDisplayPath(
            targetHwnd: Long,
            preferredTarget: ResolvedDisplayTarget? = null,
            explicitDeviceName: String? = null,
        ): ResolvedDisplayTarget? {
            val user32 = User32DisplayConfig.INSTANCE
            val desiredDeviceName = preferredTarget?.capability?.displayName?.takeIf { it.isNotEmpty() }
                ?: explicitDeviceName
                ?: resolveGdiDeviceName(user32, targetHwnd)

            var pathCount = 0
            var modeCount = 0
            var pathsMem: Memory? = null
            var modesMem: Memory? = null

            for (attempt in 0 until 3) {
                val pathCountRef = IntByReference()
                val modeCountRef = IntByReference()
                val sizeRc = user32.GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, pathCountRef, modeCountRef)
                if (sizeRc != ERROR_SUCCESS || pathCountRef.value <= 0) return null

                pathCount = pathCountRef.value
                modeCount = modeCountRef.value.coerceAtLeast(1)
                val pMem = Memory(pathCount.toLong() * DISPLAYCONFIG_PATH_INFO_SIZE)
                val mMem = Memory(modeCount.toLong() * DISPLAYCONFIG_MODE_INFO_SIZE)
                val queryRc = user32.QueryDisplayConfig(
                    QDC_ONLY_ACTIVE_PATHS,
                    pathCountRef,
                    pMem,
                    modeCountRef,
                    mMem,
                    null,
                )
                if (queryRc == ERROR_SUCCESS) {
                    pathCount = pathCountRef.value
                    pathsMem = pMem
                    modesMem = mMem
                    break
                }
                if (queryRc != ERROR_INSUFFICIENT_BUFFER) {
                    return null
                }
            }
            val validPathsMem = pathsMem ?: return null
            if (modesMem == null || pathCount <= 0) return null

            var fallbackTarget: ResolvedDisplayTarget? = null
            for (i in 0 until pathCount) {
                val pathSlice = validPathsMem.share(i.toLong() * DISPLAYCONFIG_PATH_INFO_SIZE, DISPLAYCONFIG_PATH_INFO_SIZE)
                val path = DISPLAYCONFIG_PATH_INFO(pathSlice)
                if (path.targetInfo.targetAvailable == 0) continue

                val srcName = querySourceDeviceName(
                    user32 = user32,
                    adapterLow = path.sourceInfo.adapterId.LowPart,
                    adapterHigh = path.sourceInfo.adapterId.HighPart,
                    sourceId = path.sourceInfo.id,
                )
                val advInfo = queryAdvancedColorInfo(
                    user32 = user32,
                    adapterLow = path.targetInfo.adapterId.LowPart,
                    adapterHigh = path.targetInfo.adapterId.HighPart,
                    targetId = path.targetInfo.id,
                ) ?: continue

                val targetDevicePath = queryTargetDevicePath(
                    user32 = user32,
                    adapterLow = path.targetInfo.adapterId.LowPart,
                    adapterHigh = path.targetInfo.adapterId.HighPart,
                    targetId = path.targetInfo.id,
                ).orEmpty()
                val candidate = ResolvedDisplayTarget(
                    adapterLowPart = path.targetInfo.adapterId.LowPart,
                    adapterHighPart = path.targetInfo.adapterId.HighPart,
                    targetId = path.targetInfo.id,
                    capability = advInfo.copy(displayName = srcName.orEmpty()),
                    monitorDevicePath = targetDevicePath,
                )

                if (preferredTarget != null &&
                    candidate.adapterLowPart == preferredTarget.adapterLowPart &&
                    candidate.adapterHighPart == preferredTarget.adapterHighPart &&
                    candidate.targetId == preferredTarget.targetId
                ) {
                    return candidate
                }
                if (desiredDeviceName != null &&
                    (desiredDeviceName.equals(candidate.monitorKey, ignoreCase = true) ||
                        desiredDeviceName.equals(srcName, ignoreCase = true))
                ) {
                    return candidate
                }
                if (fallbackTarget == null || (!fallbackTarget.capability.supported && candidate.capability.supported)) {
                    fallbackTarget = candidate
                }
            }
            return if (preferredTarget == null && desiredDeviceName == null) fallbackTarget else null
        }

        private fun resolveGdiDeviceName(user32: User32DisplayConfig, targetHwnd: Long): String? {
            val hwndPtr = if (targetHwnd != 0L) Pointer.createConstant(targetHwnd) else null
            val hMonitor = user32.MonitorFromWindow(hwndPtr, MONITOR_DEFAULTTOPRIMARY) ?: return null
            val info = Win32DisplayNative.MONITORINFOEXW().apply { write() }
            if (!user32.GetMonitorInfoW(hMonitor, info)) return null
            info.read()
            return info.deviceNameString().takeIf { it.isNotEmpty() }
        }

        private fun querySourceDeviceName(
            user32: User32DisplayConfig,
            adapterLow: Int,
            adapterHigh: Int,
            sourceId: Int,
        ): String? {
            val req = DISPLAYCONFIG_SOURCE_DEVICE_NAME().apply {
                header.type = DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME
                header.size = size()
                header.adapterId.LowPart = adapterLow
                header.adapterId.HighPart = adapterHigh
                header.id = sourceId
                write()
            }
            if (user32.DisplayConfigGetDeviceInfo(req.pointer) != ERROR_SUCCESS) return null
            req.read()
            return Native.toString(req.viewGdiDeviceName).trim().takeIf { it.isNotEmpty() }
        }

        private fun queryTargetDevicePath(
            user32: User32DisplayConfig,
            adapterLow: Int,
            adapterHigh: Int,
            targetId: Int,
        ): String? {
            val req = DISPLAYCONFIG_TARGET_DEVICE_NAME().apply {
                header.type = DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME
                header.size = size()
                header.adapterId.LowPart = adapterLow
                header.adapterId.HighPart = adapterHigh
                header.id = targetId
                write()
            }
            if (user32.DisplayConfigGetDeviceInfo(req.pointer) != ERROR_SUCCESS) return null
            req.read()
            return Native.toString(req.monitorDevicePath).trim().takeIf { it.isNotEmpty() }
        }

        private fun queryAdvancedColorInfo(
            user32: User32DisplayConfig,
            adapterLow: Int,
            adapterHigh: Int,
            targetId: Int,
        ): DisplayHdrCapability? {
            val info = DISPLAYCONFIG_GET_ADVANCED_COLOR_INFO().apply {
                header.type = DISPLAYCONFIG_DEVICE_INFO_GET_ADVANCED_COLOR_INFO
                header.size = size()
                header.adapterId.LowPart = adapterLow
                header.adapterId.HighPart = adapterHigh
                header.id = targetId
                write()
            }
            if (user32.DisplayConfigGetDeviceInfo(info.pointer) != ERROR_SUCCESS) return null
            info.read()
            val flags = info.value
            return DisplayHdrCapability(
                supported = (flags and ADV_COLOR_SUPPORTED_MASK) != 0,
                currentlyEnabled = (flags and ADV_COLOR_ENABLED_MASK) != 0,
                forceDisabled = (flags and ADV_COLOR_FORCE_DISABLED_MASK) != 0,
                colorEncoding = info.colorEncoding,
                bitsPerColorChannel = info.bitsPerColorChannel,
            )
        }
    }

    @Structure.FieldOrder("LowPart", "HighPart")
    internal class LUID : Structure() {
        @JvmField var LowPart: Int = 0
        @JvmField var HighPart: Int = 0
    }

    @Structure.FieldOrder("Numerator", "Denominator")
    internal class DISPLAYCONFIG_RATIONAL : Structure() {
        @JvmField var Numerator: Int = 0
        @JvmField var Denominator: Int = 0
    }

    @Structure.FieldOrder("adapterId", "id", "modeInfoIdx", "statusFlags")
    internal class DISPLAYCONFIG_PATH_SOURCE_INFO : Structure() {
        @JvmField var adapterId: LUID = LUID()
        @JvmField var id: Int = 0
        @JvmField var modeInfoIdx: Int = 0
        @JvmField var statusFlags: Int = 0
    }

    @Structure.FieldOrder(
        "adapterId", "id", "modeInfoIdx", "outputTechnology", "rotation",
        "scaling", "refreshRate", "scanLineOrdering", "targetAvailable", "statusFlags",
    )
    internal class DISPLAYCONFIG_PATH_TARGET_INFO : Structure() {
        @JvmField var adapterId: LUID = LUID()
        @JvmField var id: Int = 0
        @JvmField var modeInfoIdx: Int = 0
        @JvmField var outputTechnology: Int = 0
        @JvmField var rotation: Int = 0
        @JvmField var scaling: Int = 0
        @JvmField var refreshRate: DISPLAYCONFIG_RATIONAL = DISPLAYCONFIG_RATIONAL()
        @JvmField var scanLineOrdering: Int = 0
        @JvmField var targetAvailable: Int = 0
        @JvmField var statusFlags: Int = 0
    }

    @Structure.FieldOrder("sourceInfo", "targetInfo", "flags")
    internal class DISPLAYCONFIG_PATH_INFO : Structure {
        @JvmField var sourceInfo: DISPLAYCONFIG_PATH_SOURCE_INFO = DISPLAYCONFIG_PATH_SOURCE_INFO()
        @JvmField var targetInfo: DISPLAYCONFIG_PATH_TARGET_INFO = DISPLAYCONFIG_PATH_TARGET_INFO()
        @JvmField var flags: Int = 0

        constructor() : super()
        constructor(p: Pointer) : super(p) {
            read()
        }
    }

    @Structure.FieldOrder("infoType", "id", "adapterId", "unionPayload")
    internal class DISPLAYCONFIG_MODE_INFO : Structure() {
        @JvmField var infoType: Int = 0
        @JvmField var id: Int = 0
        @JvmField var adapterId: LUID = LUID()
        @JvmField var unionPayload: ByteArray = ByteArray(48)
    }

    @Structure.FieldOrder("type", "size", "adapterId", "id")
    internal class DISPLAYCONFIG_DEVICE_INFO_HEADER : Structure() {
        @JvmField var type: Int = 0
        @JvmField var size: Int = 0
        @JvmField var adapterId: LUID = LUID()
        @JvmField var id: Int = 0
    }

    @Structure.FieldOrder("header", "viewGdiDeviceName")
    internal class DISPLAYCONFIG_SOURCE_DEVICE_NAME : Structure() {
        @JvmField var header: DISPLAYCONFIG_DEVICE_INFO_HEADER = DISPLAYCONFIG_DEVICE_INFO_HEADER()
        @JvmField var viewGdiDeviceName: CharArray = CharArray(32)
    }

    @Structure.FieldOrder(
        "header", "flags", "outputTechnology", "edidManufactureId",
        "edidProductCodeId", "connectorInstance", "monitorFriendlyDeviceName", "monitorDevicePath",
    )
    internal class DISPLAYCONFIG_TARGET_DEVICE_NAME : Structure() {
        @JvmField var header: DISPLAYCONFIG_DEVICE_INFO_HEADER = DISPLAYCONFIG_DEVICE_INFO_HEADER()
        @JvmField var flags: Int = 0
        @JvmField var outputTechnology: Int = 0
        @JvmField var edidManufactureId: Short = 0
        @JvmField var edidProductCodeId: Short = 0
        @JvmField var connectorInstance: Int = 0
        @JvmField var monitorFriendlyDeviceName: CharArray = CharArray(64)
        @JvmField var monitorDevicePath: CharArray = CharArray(128)
    }

    @Structure.FieldOrder("header", "value", "colorEncoding", "bitsPerColorChannel")
    internal class DISPLAYCONFIG_GET_ADVANCED_COLOR_INFO : Structure() {
        @JvmField var header: DISPLAYCONFIG_DEVICE_INFO_HEADER = DISPLAYCONFIG_DEVICE_INFO_HEADER()
        @JvmField var value: Int = 0
        @JvmField var colorEncoding: Int = 0
        @JvmField var bitsPerColorChannel: Int = 0
    }

    @Structure.FieldOrder("header", "enableAdvancedColor")
    internal class DISPLAYCONFIG_SET_ADVANCED_COLOR_STATE : Structure() {
        @JvmField var header: DISPLAYCONFIG_DEVICE_INFO_HEADER = DISPLAYCONFIG_DEVICE_INFO_HEADER()
        @JvmField var enableAdvancedColor: Int = 0
    }

    private interface User32DisplayConfig : StdCallLibrary {
        fun GetDisplayConfigBufferSizes(
            flags: Int,
            numPathArrayElements: IntByReference,
            numModeInfoArrayElements: IntByReference,
        ): Int

        fun QueryDisplayConfig(
            flags: Int,
            numPathArrayElements: IntByReference,
            pathArray: Pointer,
            numModeInfoArrayElements: IntByReference,
            modeInfoArray: Pointer,
            currentTopologyId: IntByReference?,
        ): Int

        fun DisplayConfigGetDeviceInfo(requestPacket: Pointer): Int
        fun DisplayConfigSetDeviceInfo(setPacket: Pointer): Int
        fun MonitorFromWindow(hwnd: Pointer?, dwFlags: Int): Pointer?
        fun GetMonitorInfoW(hMonitor: Pointer, lpmi: Win32DisplayNative.MONITORINFOEXW): Boolean

        companion object {
            val INSTANCE: User32DisplayConfig by lazy {
                Native.load("user32", User32DisplayConfig::class.java, W32APIOptions.UNICODE_OPTIONS)
            }
        }
    }

    companion object {
        const val QDC_ONLY_ACTIVE_PATHS = 0x00000002
        const val ERROR_SUCCESS = 0
        const val ERROR_INSUFFICIENT_BUFFER = 122
        const val MONITOR_DEFAULTTOPRIMARY = 1

        const val DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME = 1
        const val DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME = 2
        const val DISPLAYCONFIG_DEVICE_INFO_GET_ADVANCED_COLOR_INFO = 9
        const val DISPLAYCONFIG_DEVICE_INFO_SET_ADVANCED_COLOR_STATE = 10

        const val ADV_COLOR_SUPPORTED_MASK = 0x1
        const val ADV_COLOR_ENABLED_MASK = 0x2
        const val ADV_COLOR_FORCE_DISABLED_MASK = 0x8

        const val DISPLAYCONFIG_PATH_INFO_SIZE = 72L
        const val DISPLAYCONFIG_MODE_INFO_SIZE = 64L

        fun classifyHdrSignal(
            hdrFormat: String,
            dolbyVisionProfile: Int = 0,
            hdr10PlusPresent: Boolean = false,
        ): HdrSignalType {
            val upper = hdrFormat.trim().uppercase(Locale.ROOT)
            return when {
                dolbyVisionProfile > 0 ||
                    "DOLBY" in upper ||
                    "DOVI" in upper ||
                    upper == "DV" ||
                    upper.startsWith("DV ") ||
                    upper.startsWith("DVH") ||
                    upper.startsWith("DVA") ||
                    upper.startsWith("DAV1") -> HdrSignalType.DOLBY_VISION
                hdr10PlusPresent ||
                    "HDR10+" in upper ||
                    "HDR10PLUS" in upper ||
                    "HDR10_PLUS" in upper ||
                    "SMPTE2094" in upper -> HdrSignalType.HDR10_PLUS
                "HLG" in upper || "ARIB-STD-B67" in upper -> HdrSignalType.HLG
                "HDR" in upper || "PQ" in upper || "SMPTE2084" in upper || "ST2084" in upper -> HdrSignalType.HDR10
                else -> HdrSignalType.SDR
            }
        }

        fun isHdrPlaybackActive(
            hdrFormat: String,
            dolbyVisionProfile: Int = 0,
        ): Boolean = classifyHdrSignal(hdrFormat, dolbyVisionProfile).isHdr

        fun decideHdrToggle(
            autoToggleEnabled: Boolean,
            contentIsHdr: Boolean,
            capability: DisplayHdrCapability?,
            toggledToHdrByDialbird: Boolean,
        ): HdrToggleDecision {
            if (!autoToggleEnabled || !contentIsHdr) {
                return if (toggledToHdrByDialbird) {
                    HdrToggleDecision.RESTORE_SYSTEM_SDR
                } else {
                    HdrToggleDecision.NO_OP
                }
            }
            if (toggledToHdrByDialbird) {
                return HdrToggleDecision.NO_OP
            }
            if (capability == null || !capability.canAutoEnableHdr) {
                return HdrToggleDecision.NO_OP
            }
            return HdrToggleDecision.ENABLE_SYSTEM_HDR
        }

        fun computeBt2408WhiteLevelMetadata(
            isHdr: Boolean,
            pgsHdrBrightnessPercent: Int,
        ): Bt2408WhiteLevelMetadata {
            val clamped = pgsHdrBrightnessPercent.coerceIn(
                Bt2408WhiteLevelMetadata.MIN_BRIGHTNESS_PERCENT,
                Bt2408WhiteLevelMetadata.MAX_BRIGHTNESS_PERCENT,
            )
            if (!isHdr) {
                return Bt2408WhiteLevelMetadata.SDR_DEFAULT.copy(brightnessPercent = clamped)
            }
            val factor = clamped / 100f
            val nits = Bt2408WhiteLevelMetadata.BT2408_REFERENCE_WHITE_NITS * factor
            val colorArg = String.format(Locale.US, "%.3f/%.3f/%.3f/1.0", factor, factor, factor)
            return Bt2408WhiteLevelMetadata(
                isHdr = true,
                brightnessPercent = clamped,
                referenceWhiteNits = nits,
                subtitleDimmingFactor = factor,
                mpvSubColorArg = colorArg,
            )
        }
    }
}
