package com.dialbird.app.windows.desktop

import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrController
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.Window
import java.io.Closeable
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Windows Display Auto Frame Rate (AFR) manager via Win32 `user32.dll`
 * (`EnumDisplaySettingsExW` & `ChangeDisplaySettingsExW` with `CDS_FULLSCREEN`).
 *
 * Captures the user's baseline display mode before any switch, matches discrete refresh rates
 * within `0.11%` (`23.976 -> 24`, `59.94 -> 60`, `50 -> 50`, `25 -> 50`, integer pull-up
 * multiples through 240 Hz for 24 fps), guards behind Dialbird's AFR preferences, and restores the baseline mode
 * cleanly on playback stop, window close, or JVM shutdown.
 */
class WindowsDisplayAfrManager(
    private val backend: AfrDisplayBackend = Win32User32AfrBackend(),
    markerFile: File? = null,
    private val isWindowsHost: () -> Boolean = { Platform.isWindows() },
) : Closeable {

    data class DisplayModeSpec(
        val width: Int,
        val height: Int,
        val bitsPerPel: Int,
        val refreshRateHz: Float,
        val rawDmDisplayFrequency: Int,
        val displayFlags: Int = 0,
        val displayOrientation: Int = 0,
    )

    data class AfrUpdateRequest(
        val afrMode: AfrMode,
        val afrScope: AfrScope,
        val videoActive: Boolean,
        val isLiveStream: Boolean,
        val videoFpsFloat: Float,
        val isMultiView: Boolean = false,
        val isCasting: Boolean = false,
        val holdTransition: Boolean = false,
        val window: Window? = null,
        val displayTopologyRevision: Int = 0,
    )

    interface AfrDisplayBackend {
        fun resolveDeviceName(window: Window?): String?
        fun stableMonitorId(deviceName: String): String? = null
        fun findDeviceByStableMonitorId(monitorId: String): String? = null
        fun getCurrentMode(deviceName: String?): DisplayModeSpec?
        fun enumerateModes(deviceName: String?): List<DisplayModeSpec>
        fun applyMode(deviceName: String?, mode: DisplayModeSpec, cdsFlags: Int): Boolean
        fun restoreDefaultMode(deviceName: String?, baselineMode: DisplayModeSpec?): Boolean
    }

    private data class ModeCacheKey(
        val deviceName: String?,
        val width: Int,
        val height: Int,
        val bitsPerPel: Int,
        val displayOrientation: Int,
    )

    private val lock = Any()
    private val afrExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dialbird-win32-afr-worker").apply { isDaemon = true }
    }
    private val afrDispatcher = afrExecutor.asCoroutineDispatcher()
    private val recovery = markerFile?.let(::WindowsAfrRecovery)
    private var recoveryChecked = false
    private var pendingRecovery: WindowsAfrRecovery.Entry? = null
    private var ownedMonitor: String? = null
    private var retryRestore = false
    private var baselineDeviceName: String? = null
    private var baselineMode: DisplayModeSpec? = null
    private var appliedMode: DisplayModeSpec? = null
    private var cachedModeKey: ModeCacheKey? = null
    private var cachedModes: List<DisplayModeSpec> = emptyList()
    private var shutdownHook: Thread? = null
    @Volatile private var closed = false

    fun currentBaselineMode(): DisplayModeSpec? = synchronized(lock) { baselineMode }
    fun currentAppliedMode(): DisplayModeSpec? = synchronized(lock) { appliedMode }

    /**
     * Executes Win32 display mode enumeration & switching off the AWT Event Dispatch Thread on a
     * serialized single-thread background worker.
     */
    suspend fun updateForPlaybackAsync(request: AfrUpdateRequest): Boolean {
        if (!isWindowsHost() || closed || afrExecutor.isShutdown) return false
        return try {
            withContext(afrDispatcher) {
                var changed = updateForPlayback(request)
                // An inactive request may be the final emission in snapshotFlow.
                // Retry transient failures on the worker without blocking the EDT.
                for (waitMs in longArrayOf(150L, 500L, 1_500L)) {
                    if (!synchronized(lock) { retryRestore && !closed }) break
                    delay(waitMs)
                    changed = updateForPlayback(request) || changed
                }
                changed
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            false
        }
    }

    fun updateForPlayback(request: AfrUpdateRequest): Boolean {
        if (!isWindowsHost()) return false
        synchronized(lock) {
            if (closed) return false
            retryRestore = false
            if (!recoverPreviousModeLocked()) return false
            val allowed = !request.isMultiView &&
                !request.isCasting &&
                request.videoActive &&
                isAfrEnabledForRequest(
                    afrMode = request.afrMode,
                    afrScope = request.afrScope,
                    isLiveStream = request.isLiveStream,
                )
            if (!allowed) {
                if (appliedMode != null) {
                    restoreBaselineLocked()
                }
                return false
            }
            val deviceName = backend.resolveDeviceName(request.window)
            // M12: check monitor change even during holdTransition so moving monitors doesn't leave the old display stuck.
            if (appliedMode != null && baselineDeviceName != deviceName) {
                if (!restoreBaselineLocked()) {
                    // Keep pending restore target until confirmed restoration succeeds before switching another display.
                    return false
                }
            }
            // Hold the current rate on unknown FPS, but still observe changes to an owned mode.
            val hold = request.holdTransition || !request.videoFpsFloat.isFinite() || request.videoFpsFloat <= 1f
            if (hold && appliedMode == null) return false
            if (deviceName == null && request.window != null) {
                return false
            }
            val deferredRecovery = pendingRecovery
            if (deferredRecovery != null && deviceName != null &&
                runCatching { backend.stableMonitorId(deviceName) }.getOrNull() == deferredRecovery.monitor
            ) {
                // Do not start a fresh switch on a monitor whose prior crash marker still needs recovery.
                return false
            }

            val current = backend.getCurrentMode(deviceName) ?: return false
            val cacheKey = ModeCacheKey(
                deviceName = deviceName,
                width = current.width,
                height = current.height,
                bitsPerPel = current.bitsPerPel,
                displayOrientation = current.displayOrientation,
            )
            val geometryChanged = cachedModeKey != null && cachedModeKey != cacheKey
            val deviceChanged = baselineDeviceName != null && baselineDeviceName != deviceName
            if (appliedMode != null && !isOwnedDisplayLocked()) return false
            if (geometryChanged || deviceChanged) {
                // A replacement mode belongs to the user. Do not preserve the old monitor's
                // marker, even if enumeration or the next apply fails.
                clearOwnershipLocked()
            }
            val previous = appliedMode
            if (previous != null && !modesEquivalent(current, previous)) {
                // The user or another application changed refresh. Relinquish ownership without
                // overwriting that choice on the next stop or shutdown.
                clearOwnershipLocked()
                return false
            }
            if (appliedMode == null || baselineMode == null) {
                baselineDeviceName = deviceName
                baselineMode = current
            }
            if (hold) return false
            val base = baselineMode ?: current

            if (cachedModeKey != cacheKey || cachedModes.isEmpty()) {
                cachedModeKey = cacheKey
                cachedModes = backend.enumerateModes(deviceName)
            }

            val target = selectBestWindowsAfrMode(
                videoFpsFloat = request.videoFpsFloat,
                baselineMode = base,
                currentMode = current,
                supportedModes = cachedModes,
                seamlessOnly = request.afrMode == AfrMode.SEAMLESS_ONLY,
            )
            // A known but incompatible rate must not strand a display at the previous
            // stream's rate. Switching to baseline with CDS_FULLSCREEN would still hold it.
            if (target == null || modesEquivalent(base, target)) {
                return appliedMode != null && restoreBaselineLocked()
            }

            if (modesEquivalent(current, target)) {
                return false
            }
            val journal = recovery
            val monitor = if (journal != null) {
                if (deviceName.isNullOrBlank()) return false
                val identity = runCatching { backend.stableMonitorId(deviceName) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: return false
                if (ownedMonitor != null && identity != ownedMonitor) return false
                val entry = WindowsAfrRecovery.Entry(deviceName, identity, base, target)
                if (runCatching { journal.save(entry) }.isFailure) return false
                identity
            } else null
            val ok = backend.applyMode(deviceName, target, CDS_FULLSCREEN)
            if (ok) {
                appliedMode = target
                ownedMonitor = monitor
                registerShutdownHookLocked()
            } else if (previous == null) {
                val deferred = pendingRecovery
                if (deferred != null) {
                    runCatching { journal?.save(deferred) }
                } else {
                    journal?.clear()
                }
            } else if (journal != null && deviceName != null && monitor != null) {
                runCatching { journal.save(WindowsAfrRecovery.Entry(deviceName, monitor, base, previous)) }
            }
            return ok
        }
    }

    fun restoreBaseline(): Boolean {
        if (!isWindowsHost()) return false
        synchronized(lock) {
            tryResolvePendingRecoveryLocked()
            return restoreBaselineLocked()
        }
    }

    override fun close() {
        val hookToRemove: Thread?
        synchronized(lock) {
            if (closed) return
            closed = true
            tryResolvePendingRecoveryLocked()
            restoreBaselineLocked()
            cachedModeKey = null
            cachedModes = emptyList()
            // A transient failure restoring an active mode during close still needs the shutdown retry;
            // pendingRecovery is already persisted on disk and the shutdown hook only restores appliedMode.
            hookToRemove = if (appliedMode == null) shutdownHook else null
            if (hookToRemove != null) shutdownHook = null
        }
        if (hookToRemove != null) {
            runCatching { Runtime.getRuntime().removeShutdownHook(hookToRemove) }
        }
        afrExecutor.shutdownNow()
        runCatching { afrDispatcher.close() }
    }

    private fun recoverPreviousModeLocked(): Boolean {
        val journal = recovery ?: return true
        if (!recoveryChecked) {
            val entry = runCatching { journal.read() }.getOrElse { return false }
            recoveryChecked = true
            pendingRecovery = entry
        }
        return tryResolvePendingRecoveryLocked()
    }

    /**
     * DSK-6: Restores a crash-marker display if that monitor is currently connected (at its original
     * `\\.\DISPLAYn` device name or relocated to another active device path matching `stableMonitorId`).
     * When the crashed monitor is disconnected, keeps [pendingRecovery] armed for future reconnection
     * while returning `true` so AFR continues working normally on other connected monitors.
     */
    private fun tryResolvePendingRecoveryLocked(): Boolean {
        val journal = recovery ?: return true
        val entry = pendingRecovery ?: return true
        val matchedDevice = when {
            runCatching { backend.stableMonitorId(entry.device) }.getOrNull() == entry.monitor -> entry.device
            else -> runCatching { backend.findDeviceByStableMonitorId(entry.monitor) }.getOrNull()
                ?.takeIf { candidate ->
                    candidate.isNotBlank() &&
                        runCatching { backend.stableMonitorId(candidate) }.getOrNull() == entry.monitor
                }
        } ?: return true

        val current = runCatching { backend.getCurrentMode(matchedDevice) }.getOrNull() ?: return true
        if (!modesEquivalent(current, entry.applied)) {
            // Ownership expired: the OS or user selected a different mode after exit.
            pendingRecovery = null
            if (appliedMode == null) journal.clear()
            return true
        }
        // Never pass an untrusted marker's raw mode to ChangeDisplaySettingsEx.
        val base = backend.enumerateModes(matchedDevice).firstOrNull {
            modesEquivalent(it, entry.baseline) && it.width == current.width && it.height == current.height &&
                it.bitsPerPel == current.bitsPerPel && it.displayOrientation == current.displayOrientation
        } ?: return true

        if (appliedMode == null) {
            baselineDeviceName = matchedDevice
            ownedMonitor = entry.monitor
            baselineMode = base
            appliedMode = current
            pendingRecovery = null
            registerShutdownHookLocked()
            return restoreBaselineLocked()
        }
        val restored = runCatching { backend.restoreDefaultMode(matchedDevice, base) }.getOrDefault(false)
        if (restored) {
            pendingRecovery = null
        } else {
            retryRestore = true
        }
        return true
    }

    private fun isOwnedDisplayLocked(): Boolean {
        val monitor = ownedMonitor ?: return true
        val device = baselineDeviceName ?: return false
        return runCatching { backend.stableMonitorId(device) }.getOrNull() == monitor
    }

    private fun clearOwnershipLocked() {
        val deferred = pendingRecovery
        if (deferred != null) {
            runCatching { recovery?.save(deferred) }
        } else {
            recovery?.clear()
        }
        ownedMonitor = null
        retryRestore = false
        appliedMode = null
        baselineMode = null
        baselineDeviceName = null
    }

    private fun restoreBaselineLocked(): Boolean {
        val applied = appliedMode ?: run {
            baselineMode = null
            baselineDeviceName = null
            return true
        }
        retryRestore = true
        if (!isOwnedDisplayLocked()) return false
        val dev = baselineDeviceName
        val current = runCatching { backend.getCurrentMode(dev) }.getOrNull() ?: return false
        if (!modesEquivalent(current, applied)) {
            clearOwnershipLocked()
            return true
        }
        val restored = runCatching { backend.restoreDefaultMode(dev, baselineMode) }.getOrDefault(false)
        if (restored) clearOwnershipLocked()
        return restored
    }

    private fun registerShutdownHookLocked() {
        if (shutdownHook != null) return
        val hook = Thread({
            synchronized(lock) {
                if (appliedMode != null) restoreBaselineLocked()
                shutdownHook = null
            }
        }, "dialbird-win32-afr-restore").apply { isDaemon = true }
        if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
            shutdownHook = hook
        }
    }

    @Structure.FieldOrder(
        "dmDeviceName",
        "dmSpecVersion",
        "dmDriverVersion",
        "dmSize",
        "dmDriverExtra",
        "dmFields",
        "dmPositionX",
        "dmPositionY",
        "dmDisplayOrientation",
        "dmDisplayFixedOutput",
        "dmColor",
        "dmDuplex",
        "dmYResolution",
        "dmTTOption",
        "dmCollate",
        "dmFormName",
        "dmLogPixels",
        "dmBitsPerPel",
        "dmPelsWidth",
        "dmPelsHeight",
        "dmDisplayFlags",
        "dmDisplayFrequency",
        "dmICMMethod",
        "dmICMIntent",
        "dmMediaType",
        "dmDitherType",
        "dmReserved1",
        "dmReserved2",
        "dmPanningWidth",
        "dmPanningHeight",
    )
    internal class DEVMODEW : Structure() {
        @JvmField var dmDeviceName = CharArray(32)
        @JvmField var dmSpecVersion: Short = 0
        @JvmField var dmDriverVersion: Short = 0
        @JvmField var dmSize: Short = 0
        @JvmField var dmDriverExtra: Short = 0
        @JvmField var dmFields: Int = 0
        @JvmField var dmPositionX: Int = 0
        @JvmField var dmPositionY: Int = 0
        @JvmField var dmDisplayOrientation: Int = 0
        @JvmField var dmDisplayFixedOutput: Int = 0
        @JvmField var dmColor: Short = 0
        @JvmField var dmDuplex: Short = 0
        @JvmField var dmYResolution: Short = 0
        @JvmField var dmTTOption: Short = 0
        @JvmField var dmCollate: Short = 0
        @JvmField var dmFormName = CharArray(32)
        @JvmField var dmLogPixels: Short = 0
        @JvmField var dmBitsPerPel: Int = 0
        @JvmField var dmPelsWidth: Int = 0
        @JvmField var dmPelsHeight: Int = 0
        @JvmField var dmDisplayFlags: Int = 0
        @JvmField var dmDisplayFrequency: Int = 0
        @JvmField var dmICMMethod: Int = 0
        @JvmField var dmICMIntent: Int = 0
        @JvmField var dmMediaType: Int = 0
        @JvmField var dmDitherType: Int = 0
        @JvmField var dmReserved1: Int = 0
        @JvmField var dmReserved2: Int = 0
        @JvmField var dmPanningWidth: Int = 0
        @JvmField var dmPanningHeight: Int = 0

        init {
            dmSize = size().toShort()
        }
    }

    internal interface User32Display : StdCallLibrary {
        fun MonitorFromWindow(hwnd: WinDef.HWND, dwFlags: Int): Pointer?
        fun GetMonitorInfoW(hMonitor: Pointer, lpmi: Win32DisplayNative.MONITORINFOEXW): Boolean
        fun EnumDisplaySettingsExW(
            lpszDeviceName: WString?,
            iModeNum: Int,
            lpDevMode: DEVMODEW,
            dwFlags: Int,
        ): Boolean
        fun ChangeDisplaySettingsExW(
            lpszDeviceName: WString?,
            lpDevMode: DEVMODEW?,
            hwnd: WinDef.HWND?,
            dwflags: Int,
            lParam: Pointer?,
        ): Int

        companion object {
            val INSTANCE: User32Display? by lazy {
                if (!Platform.isWindows()) null
                else runCatching {
                    Native.load("user32", User32Display::class.java, W32APIOptions.UNICODE_OPTIONS)
                }.getOrNull()
            }
        }
    }

    internal class Win32User32AfrBackend : AfrDisplayBackend {
        override fun stableMonitorId(deviceName: String): String? =
            WindowsDisplayHdrController.Win32DisplayHdrBackend().stableMonitorPath(deviceName)

        override fun findDeviceByStableMonitorId(monitorId: String): String? =
            WindowsDisplayHdrController.Win32DisplayHdrBackend().queryMonitorCapability(monitorId, 0L)
                ?.displayName?.takeIf { it.isNotBlank() }

        override fun resolveDeviceName(window: Window?): String? {
            if (!Platform.isWindows() || window == null || !window.isDisplayable) return null
            val u32 = User32Display.INSTANCE ?: return null
            val hwndPtr = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return null
            val hmon = u32.MonitorFromWindow(WinDef.HWND(hwndPtr), MONITOR_DEFAULTTONEAREST) ?: return null
            val info = Win32DisplayNative.MONITORINFOEXW()
            if (!u32.GetMonitorInfoW(hmon, info)) return null
            return info.deviceNameString().takeIf { it.isNotEmpty() }
        }

        override fun getCurrentMode(deviceName: String?): DisplayModeSpec? {
            if (!Platform.isWindows()) return null
            val u32 = User32Display.INSTANCE ?: return null
            val dm = DEVMODEW()
            val devW = deviceName?.let(::WString)
            if (!u32.EnumDisplaySettingsExW(devW, ENUM_CURRENT_SETTINGS, dm, 0)) return null
            return devModeToSpec(dm)
        }

        override fun enumerateModes(deviceName: String?): List<DisplayModeSpec> {
            if (!Platform.isWindows()) return emptyList()
            val u32 = User32Display.INSTANCE ?: return emptyList()
            val devW = deviceName?.let(::WString)
            val result = ArrayList<DisplayModeSpec>()
            var idx = 0
            while (idx < MAX_ENUMERATED_MODES) {
                val dm = DEVMODEW()
                if (!u32.EnumDisplaySettingsExW(devW, idx, dm, 0)) break
                devModeToSpec(dm)?.let(result::add)
                idx++
            }
            return result.distinctBy {
                Triple(it.width, it.height, it.rawDmDisplayFrequency) to
                    Triple(it.bitsPerPel, it.displayFlags, it.displayOrientation)
            }
        }

        override fun applyMode(deviceName: String?, mode: DisplayModeSpec, cdsFlags: Int): Boolean {
            if (!Platform.isWindows()) return false
            val u32 = User32Display.INSTANCE ?: return false
            val dm = specToDevMode(mode)
            val res = u32.ChangeDisplaySettingsExW(deviceName?.let(::WString), dm, null, cdsFlags, null)
            return res == DISP_CHANGE_SUCCESSFUL
        }

        override fun restoreDefaultMode(deviceName: String?, baselineMode: DisplayModeSpec?): Boolean {
            if (!Platform.isWindows()) return false
            val u32 = User32Display.INSTANCE ?: return false
            val devW = deviceName?.let(::WString)
            if (baselineMode != null) {
                val dm = specToDevMode(baselineMode)
                val res = u32.ChangeDisplaySettingsExW(devW, dm, null, 0, null)
                if (res == DISP_CHANGE_SUCCESSFUL) return true
            }
            return u32.ChangeDisplaySettingsExW(devW, null, null, 0, null) == DISP_CHANGE_SUCCESSFUL
        }

        private fun devModeToSpec(dm: DEVMODEW): DisplayModeSpec? {
            if (dm.dmPelsWidth <= 0 || dm.dmPelsHeight <= 0 || dm.dmDisplayFrequency <= 1) return null
            return DisplayModeSpec(
                width = dm.dmPelsWidth,
                height = dm.dmPelsHeight,
                bitsPerPel = dm.dmBitsPerPel.takeIf { it > 0 } ?: 32,
                refreshRateHz = normalizeWin32FrequencyHz(dm.dmDisplayFrequency),
                rawDmDisplayFrequency = dm.dmDisplayFrequency,
                displayFlags = dm.dmDisplayFlags,
                displayOrientation = dm.dmDisplayOrientation,
            )
        }

        private fun specToDevMode(spec: DisplayModeSpec): DEVMODEW = DEVMODEW().apply {
            dmFields = DM_PELSWIDTH or DM_PELSHEIGHT or DM_BITSPERPEL or DM_DISPLAYFREQUENCY or DM_DISPLAYFLAGS or DM_DISPLAYORIENTATION
            dmPelsWidth = spec.width
            dmPelsHeight = spec.height
            dmBitsPerPel = spec.bitsPerPel
            dmDisplayFrequency = spec.rawDmDisplayFrequency
            dmDisplayFlags = spec.displayFlags
            dmDisplayOrientation = spec.displayOrientation
        }
    }

    companion object {
        const val MAX_AFR_RELATIVE_DIFF = 0.0011f // 0.11% tolerance (e.g. 23.976 vs 24.000)

        private const val ENUM_CURRENT_SETTINGS = -1
        private const val MONITOR_DEFAULTTONEAREST = 2
        private const val DISP_CHANGE_SUCCESSFUL = 0
        private const val MAX_ENUMERATED_MODES = 2048

        const val CDS_FULLSCREEN = 0x00000004
        private const val DM_DISPLAYORIENTATION = 0x00000080
        private const val DM_DISPLAYFLAGS = 0x00200000
        private const val DM_BITSPERPEL = 0x00040000
        private const val DM_PELSWIDTH = 0x00080000
        private const val DM_PELSHEIGHT = 0x00100000
        private const val DM_DISPLAYFREQUENCY = 0x00400000

        /**
         * Win32 `DEVMODEW.dmDisplayFrequency` truncates NTSC fractional rates (e.g. `23.976` -> `23`,
         * `59.94` -> `59`). Map known truncated values back to their true fractional Hz so AFR matching
         * prefers exact NTSC rates over integer rates when both are enumerated.
         */
        fun normalizeWin32FrequencyHz(rawDmDisplayFrequency: Int): Float = when (rawDmDisplayFrequency) {
            23 -> 24_000f / 1_001f
            29 -> 30_000f / 1_001f
            47 -> 48_000f / 1_001f
            59 -> 60_000f / 1_001f
            71 -> 72_000f / 1_001f
            119 -> 120_000f / 1_001f
            143 -> 144_000f / 1_001f
            239 -> 240_000f / 1_001f
            else -> rawDmDisplayFrequency.toFloat()
        }

        fun isWithinAfrTolerance(modeRefreshHz: Float, targetHz: Float): Boolean {
            if (modeRefreshHz <= 0f || targetHz <= 0f) return false
            return abs(modeRefreshHz - targetHz) <= targetHz * MAX_AFR_RELATIVE_DIFF
        }

        /**
         * D-15: Windows has no "seamless only" display-mode API (Android's `CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`),
         * so [AfrMode.SEAMLESS_ONLY] (the default) is mapped to a real, conservative policy in
         * [selectBestWindowsAfrMode] instead of a never-written private pref that kept AFR permanently off:
         * only a refresh-rate change at the current resolution / depth / orientation / scan type, and only when
         * the current refresh rate would judder.
         */
        fun isAfrEnabledForRequest(
            afrMode: AfrMode,
            afrScope: AfrScope,
            isLiveStream: Boolean,
        ): Boolean {
            if (!afrScope.appliesTo(isLiveStream)) return false
            return when (afrMode) {
                AfrMode.OFF -> false
                AfrMode.ALWAYS_MATCH, AfrMode.SEAMLESS_ONLY -> true
            }
        }

        /** Includes high refresh displays up to 240 Hz for 24 fps and NTSC film. */
        private const val MAX_REFRESH_MULTIPLE = 10
        fun isJudderFreeRefresh(refreshHz: Float, videoFpsFloat: Float): Boolean {
            if (refreshHz <= 1f || videoFpsFloat <= 1f) return false
            return (1..MAX_REFRESH_MULTIPLE).any { mult -> isWithinAfrTolerance(refreshHz, videoFpsFloat * mult) }
        }

        /**
         * Picks the display mode for [videoFpsFloat]. With [seamlessOnly] (AFR "Seamless Only") the current mode is
         * kept whenever it is already judder-free, and a switch may only change the refresh rate: resolution,
         * bit depth, orientation and progressive/interlaced scan flags must equal the user's baseline mode.
         */
        fun selectBestWindowsAfrMode(
            videoFpsFloat: Float,
            baselineMode: DisplayModeSpec,
            currentMode: DisplayModeSpec = baselineMode,
            supportedModes: List<DisplayModeSpec>,
            seamlessOnly: Boolean = false,
        ): DisplayModeSpec? {
            if (videoFpsFloat <= 1f) return null
            if (seamlessOnly &&
                currentMode.displayFlags == baselineMode.displayFlags &&
                isJudderFreeRefresh(currentMode.refreshRateHz, videoFpsFloat)
            ) {
                return currentMode
            }
            // Release a temporary rate from the previous channel when Seamless Only can
            // return to a judder-free baseline. Always Match explicitly requests native cadence.
            if (seamlessOnly &&
                isJudderFreeRefresh(baselineMode.refreshRateHz, videoFpsFloat)
            ) {
                return baselineMode
            }
            val pool = (supportedModes + currentMode).filter { mode ->
                mode.width == baselineMode.width &&
                    mode.height == baselineMode.height &&
                    mode.bitsPerPel == baselineMode.bitsPerPel &&
                    mode.displayOrientation == baselineMode.displayOrientation &&
                    (!seamlessOnly || mode.displayFlags == baselineMode.displayFlags) &&
                    mode.refreshRateHz > 1f
            }
            if (pool.isEmpty()) return null

            var best: DisplayModeSpec? = null
            var bestScore = Float.MAX_VALUE
            for (mode in pool) {
                val interlacedPenalty = if (mode.displayFlags != baselineMode.displayFlags) 2f else 0f
                for (mult in 1..MAX_REFRESH_MULTIPLE) {
                    val targetHz = videoFpsFloat * mult
                    if (isWithinAfrTolerance(mode.refreshRateHz, targetHz)) {
                        val relDiff = abs(mode.refreshRateHz - targetHz) / targetHz
                        val currentBias = if (modesEquivalent(mode, currentMode)) -0.001f else 0f
                        val score = interlacedPenalty + (mult - 1) * 0.25f + relDiff * 100f + currentBias
                        if (score < bestScore) {
                            bestScore = score
                            best = mode
                        }
                    }
                }
            }
            return best
        }

        fun modesEquivalent(a: DisplayModeSpec, b: DisplayModeSpec): Boolean =
            a.width == b.width &&
                a.height == b.height &&
                a.bitsPerPel == b.bitsPerPel &&
                a.rawDmDisplayFrequency == b.rawDmDisplayFrequency &&
                a.displayFlags == b.displayFlags &&
                a.displayOrientation == b.displayOrientation
    }
}
