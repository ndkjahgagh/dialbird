package com.dialbird.app.windows.desktop.player

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Guid
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary

/**
 * DisplayConfig packets from the Windows SDK wingdi.h. All fields are 32-bit and pointer-free.
 * Probe by request support, since Windows version checks do not guarantee driver support.
 */
internal class WindowsHdrDeviceInfo(
    private val adapterLow: Int,
    private val adapterHigh: Int,
    private val targetId: Int,
    private val read: (Pointer) -> Int,
    private val write: (Pointer) -> Int,
    private val dxgiColorSpace: () -> Int?,
) {
    private fun packet(type: Int, size: Int): Memory = Memory(size.toLong()).apply {
        clear()
        setInt(0, type)
        setInt(4, size)
        setInt(8, adapterLow)
        setInt(12, adapterHigh)
        setInt(16, targetId)
    }

    fun query(): DisplayHdrCapability? {
        packet(GET_ADVANCED_COLOR_INFO_2, 36).use { info ->
            when (read(info)) {
                0 -> {
                    val flags = info.getInt(20)
                    val mode = info.getInt(32)
                    if (mode !in MODE_SDR..MODE_HDR) return null
                    return DisplayHdrCapability(
                        supported = flags and HDR_SUPPORTED != 0,
                        currentlyEnabled = mode == MODE_HDR,
                        forceDisabled = flags and LIMITED_BY_POLICY != 0,
                        colorEncoding = info.getInt(24),
                        bitsPerColorChannel = info.getInt(28),
                        hdrUserEnabled = flags and HDR_USER_ENABLED != 0,
                        wideColorActive = mode == MODE_WCG,
                        sdrWhiteNits = sdrWhiteNits(),
                    )
                }
                // Unsupported packet on older OS/driver combinations. Transient query failures,
                // access denial and unknown modes must never route a write to the legacy API.
                1, 50, 87, 120 -> Unit
                else -> return null
            }
        }
        return queryLegacy()
    }

    private fun queryLegacy(): DisplayHdrCapability? = packet(GET_ADVANCED_COLOR_INFO, 32).use { info ->
        if (read(info) != 0) return null
        val flags = info.getInt(20)
        val advanced = flags and ADVANCED_ENABLED != 0
        val wide = flags and WIDE_COLOR_ENFORCED != 0
        // An enabled legacy flag can also mean ACM. If DXGI is unavailable retain the explicit
        // wide-gamut flag and Windows 10 behavior. Never infer HDR from color depth alone.
        val output = if (advanced && !wide) dxgiColorSpace() else null
        val wideOnly = wide || (advanced && output != null && output !in HDR_COLOR_SPACES)
        DisplayHdrCapability(
            supported = flags and ADVANCED_SUPPORTED != 0 && !wideOnly,
            currentlyEnabled = advanced && !wideOnly,
            forceDisabled = flags and LIMITED_BY_POLICY != 0,
            colorEncoding = info.getInt(24),
            bitsPerColorChannel = info.getInt(28),
            wideColorActive = wideOnly,
            sdrWhiteNits = sdrWhiteNits(),
        )
    }

    private fun sdrWhiteNits(): Float? = packet(GET_SDR_WHITE_LEVEL, 24).use { info ->
        if (read(info) != 0) return null
        val fixed = info.getInt(20)
        if (fixed > 0) fixed * 0.08f else null
    }

    /** The caller verifies restoration against the same physical monitor after DWM settles. */
    fun setHdr(current: DisplayHdrCapability, enabled: Boolean): Boolean {
        if (enabled && !current.canAutoEnableHdr) return false
        if (!enabled && !current.hdrStillRequestedOrActive) return true
        if (!enabled && current.hdrUserEnabled == false) return true // already transitioning off
        val type = if (current.hdrUserEnabled != null) SET_HDR_STATE else SET_ADVANCED_COLOR_STATE
        return packet(type, 24).use { info ->
            info.setInt(20, if (enabled) 1 else 0)
            write(info) == 0
        }
    }

    private companion object {
        const val GET_ADVANCED_COLOR_INFO = 9
        const val SET_ADVANCED_COLOR_STATE = 10
        const val GET_SDR_WHITE_LEVEL = 11
        const val GET_ADVANCED_COLOR_INFO_2 = 15
        const val SET_HDR_STATE = 16
        const val MODE_SDR = 0
        const val MODE_WCG = 1
        const val MODE_HDR = 2
        const val ADVANCED_SUPPORTED = 0x01
        const val ADVANCED_ENABLED = 0x02
        const val WIDE_COLOR_ENFORCED = 0x04
        const val LIMITED_BY_POLICY = 0x08
        const val HDR_SUPPORTED = 0x10
        const val HDR_USER_ENABLED = 0x20
        // DXGI_COLOR_SPACE_TYPE PQ and HLG variants.
        val HDR_COLOR_SPACES = setOf(12, 13, 14, 16, 18, 19)
    }
}

/** Read-only IDXGIOutput6 fallback for older DisplayConfig implementations. */
internal object WindowsDxgiColorSpace {
    private interface Dxgi : StdCallLibrary {
        fun CreateDXGIFactory1(iid: Guid.GUID, factory: PointerByReference): Int
    }

    private val api by lazy { Native.load("dxgi", Dxgi::class.java) }
    private val factoryId = Guid.GUID.fromString("{770aae78-f26f-4dba-a829-253c83d1b387}")
    private val output6Id = Guid.GUID.fromString("{068346e8-aaec-4b84-add7-137f513f77a1}")

    private fun call(instance: Pointer, index: Int, vararg args: Any): Int {
        val method = instance.getPointer(0).getPointer(index.toLong() * Native.POINTER_SIZE)
        return Function.getFunction(method, Function.ALT_CONVENTION).invokeInt(arrayOf(instance, *args))
    }

    private inline fun <T> Pointer.releasing(block: (Pointer) -> T): T = try {
        block(this)
    } finally {
        call(this, 2) // IUnknown::Release
    }

    fun find(source: String?): Int? {
        if (source.isNullOrBlank()) return null
        return runCatching {
            val ref = PointerByReference()
            if (api.CreateDXGIFactory1(factoryId, ref) < 0) return null
            ref.value.releasing { factory ->
                var i = 0
                while (call(factory, 12, i++, ref) >= 0) { // IDXGIFactory1::EnumAdapters1
                    ref.value.releasing { adapter ->
                        var j = 0
                        while (call(adapter, 7, j++, ref) >= 0) { // IDXGIAdapter::EnumOutputs
                            ref.value.releasing { output ->
                                if (call(output, 0, output6Id, ref) >= 0) {
                                    ref.value.releasing { output6 ->
                                        colorSpaceFor(output6, source)?.let { return it }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun colorSpaceFor(output6: Pointer, source: String): Int? {
        // SDK DXGI_OUTPUT_DESC1 is 152 bytes on x64 and 144 on x86. ColorSpace follows a
        // WCHAR[32], RECT, BOOL, rotation, HMONITOR and UINT BitsPerColor.
        Memory(152L).use { desc ->
            if (call(output6, 26, desc) < 0) return null // IDXGIOutput6::GetDesc1
            val name = String(desc.getByteArray(0, 64), Charsets.UTF_16LE).substringBefore('\u0000')
            if (!name.equals(source, ignoreCase = true) || desc.getInt(80) == 0) return null
            return desc.getInt(92L + Native.POINTER_SIZE)
        }
    }
}
