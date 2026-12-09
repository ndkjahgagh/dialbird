package com.dialbird.app.windows.desktop.player

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.platform.win32.WinDef.RECT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
 * Restores SDR cleanly on stop, switch to SDR, or app exit ONLY if Dialbird itself toggled
 * Windows into HDR mode (never turning off HDR that the user already had enabled).
 */
class WindowsDisplayHdrController(
    private val backend: WindowsDisplayHdrBackend = Win32DisplayHdrBackend(),
    initialAutoToggleEnabled: Boolean = true,
) {
    private val lock = Any()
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
    private var activeTargetHwnd: Long = 0L

    private var shutdownHook: Thread? = null

    fun queryCurrentDisplayCapability(targetHwnd: Long = activeTargetHwnd): DisplayHdrCapability? =
        backend.queryDisplayCapability(targetHwnd)

    fun setAutoToggleEnabled(enabled: Boolean): HdrToggleDecision = synchronized(lock) {
        autoToggleEnabled = enabled
        reconcileLocked(activeTargetHwnd)
    }

    fun onSlotFormatChanged(
        slotId: Int,
        hdrFormat: String,
        dolbyVisionProfile: Int = 0,
        hdr10PlusPresent: Boolean = false,
        targetHwnd: Long = activeTargetHwnd,
    ): HdrToggleDecision = synchronized(lock) {
        if (targetHwnd != 0L) {
            activeTargetHwnd = targetHwnd
        }
        val signal = classifyHdrSignal(
            hdrFormat = hdrFormat,
            dolbyVisionProfile = dolbyVisionProfile,
            hdr10PlusPresent = hdr10PlusPresent,
        )
        activeSlotHdr[slotId] = signal.isHdr
        reconcileLocked(activeTargetHwnd)
    }

    fun onSlotStoppedOrReleased(slotId: Int): HdrToggleDecision = synchronized(lock) {
        activeSlotHdr.remove(slotId)
        reconcileLocked(activeTargetHwnd)
    }

    fun restoreIfModified(): Boolean = synchronized(lock) {
        activeSlotHdr.clear()
        if (!toggledToHdrByDialbird) return@synchronized false
        val ok = runCatching { backend.setAdvancedColorEnabled(switchedTargetHwnd, false) }.getOrDefault(false)
        if (ok) {
            toggledToHdrByDialbird = false
            switchedTargetHwnd = 0L
            unregisterShutdownHookLocked()
        }
        ok
    }

    private fun reconcileLocked(targetHwnd: Long): HdrToggleDecision {
        val anyHdrActive = activeSlotHdr.values.any { it }
        if (!autoToggleEnabled || !anyHdrActive) {
            val decision = decideHdrToggle(
                autoToggleEnabled = autoToggleEnabled,
                contentIsHdr = anyHdrActive,
                capability = null,
                toggledToHdrByDialbird = toggledToHdrByDialbird,
            )
            if (decision == HdrToggleDecision.RESTORE_SYSTEM_SDR) {
                val restored = runCatching { backend.setAdvancedColorEnabled(switchedTargetHwnd, false) }.getOrDefault(false)
                if (restored) {
                    toggledToHdrByDialbird = false
                    switchedTargetHwnd = 0L
                    unregisterShutdownHookLocked()
                } else {
                    return HdrToggleDecision.NO_OP
                }
            }
            return decision
        }

        if (toggledToHdrByDialbird) {
            return HdrToggleDecision.NO_OP
        }

        val cap = runCatching { backend.queryDisplayCapability(targetHwnd) }.getOrNull()
        val decision = decideHdrToggle(
            autoToggleEnabled = autoToggleEnabled,
            contentIsHdr = true,
            capability = cap,
            toggledToHdrByDialbird = toggledToHdrByDialbird,
        )
        if (decision == HdrToggleDecision.ENABLE_SYSTEM_HDR) {
            val switched = runCatching { backend.setAdvancedColorEnabled(targetHwnd, true) }.getOrDefault(false)
            if (switched) {
                toggledToHdrByDialbird = true
                switchedTargetHwnd = targetHwnd
                registerShutdownHookLocked()
            } else {
                return HdrToggleDecision.NO_OP
            }
        }
        return decision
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

        override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability? {
            if (!Platform.isWindows()) return null
            return runCatching {
                val target = resolveTargetDisplayPath(targetHwnd) ?: return null
                target.capability
            }.getOrNull()
        }

        override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean {
            if (!Platform.isWindows()) return false
            return runCatching {
                val cached = if (!enabled) switchedTargetsByHwnd[targetHwnd] else null
                val target = resolveTargetDisplayPath(targetHwnd, preferredTarget = cached) ?: return false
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
                if (ok) {
                    if (enabled) {
                        switchedTargetsByHwnd[targetHwnd] = target
                    } else {
                        switchedTargetsByHwnd.remove(targetHwnd)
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
        )

        private fun resolveTargetDisplayPath(
            targetHwnd: Long,
            preferredTarget: ResolvedDisplayTarget? = null,
        ): ResolvedDisplayTarget? {
            val user32 = User32DisplayConfig.INSTANCE
            val desiredDeviceName = preferredTarget?.capability?.displayName?.takeIf { it.isNotEmpty() }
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

                val candidate = ResolvedDisplayTarget(
                    adapterLowPart = path.targetInfo.adapterId.LowPart,
                    adapterHighPart = path.targetInfo.adapterId.HighPart,
                    targetId = path.targetInfo.id,
                    capability = advInfo.copy(displayName = srcName.orEmpty()),
                )

                if (preferredTarget != null &&
                    candidate.adapterLowPart == preferredTarget.adapterLowPart &&
                    candidate.adapterHighPart == preferredTarget.adapterHighPart &&
                    candidate.targetId == preferredTarget.targetId
                ) {
                    return candidate
                }
                if (desiredDeviceName != null && desiredDeviceName.equals(srcName, ignoreCase = true)) {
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
            val info = MONITORINFOEXW().apply {
                cbSize = size()
                write()
            }
            if (!user32.GetMonitorInfoW(hMonitor, info)) return null
            info.read()
            return Native.toString(info.szDevice).trim().takeIf { it.isNotEmpty() }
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

    @Structure.FieldOrder("cbSize", "rcMonitor", "rcWork", "dwFlags", "szDevice")
    internal class MONITORINFOEXW : Structure() {
        @JvmField var cbSize: Int = 0
        @JvmField var rcMonitor: RECT = RECT()
        @JvmField var rcWork: RECT = RECT()
        @JvmField var dwFlags: Int = 0
        @JvmField var szDevice: CharArray = CharArray(32)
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
        fun GetMonitorInfoW(hMonitor: Pointer, lpmi: MONITORINFOEXW): Boolean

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
