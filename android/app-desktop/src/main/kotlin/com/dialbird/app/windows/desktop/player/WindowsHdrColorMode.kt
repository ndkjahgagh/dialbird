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

    // 0-based COM vtable indices verified against Windows SDK dxgi.h -> dxgi1_6.h:
    // - IUnknown (3 methods, slots 0..2):
    //     0=QueryInterface, 1=AddRef, 2=Release
    // - IDXGIObject : IUnknown (4 methods, slots 3..6):
    //     3=SetPrivateData, 4=SetPrivateDataInterface, 5=GetPrivateData, 6=GetParent
    // - IDXGIFactory : IDXGIObject (5 methods, slots 7..11):
    //     7=EnumAdapters, 8=MakeWindowAssociation, 9=GetWindowAssociation,
    //     10=CreateSwapChain, 11=CreateSoftwareAdapter
    // - IDXGIFactory1 : IDXGIFactory (2 methods, slots 12..13):
    //     12=EnumAdapters1, 13=IsCurrent
    // - IDXGIAdapter : IDXGIObject (3 methods, slots 7..9):
    //     7=EnumOutputs, 8=GetDesc, 9=CheckInterfaceSupport
    // - IDXGIOutput : IDXGIObject (12 methods, slots 7..18):
    //     7=GetDesc, 8=GetDisplayModeList, 9=FindClosestMatchingMode, 10=WaitForVBlank,
    //     11=TakeOwnership, 12=ReleaseOwnership, 13=GetGammaControlCapabilities,
    //     14=SetGammaControl, 15=GetGammaControl, 16=SetDisplaySurface,
    //     17=GetDisplaySurfaceData, 18=GetFrameStatistics
    // - IDXGIOutput1 : IDXGIOutput (4 methods, slots 19..22):
    //     19=GetDisplayModeList1, 20=FindClosestMatchingMode1, 21=GetDisplaySurfaceData1,
    //     22=DuplicateOutput
    // - IDXGIOutput2 : IDXGIOutput1 (1 method, slot 23):
    //     23=SupportsOverlays
    // - IDXGIOutput3 : IDXGIOutput2 (1 method, slot 24):
    //     24=CheckOverlaySupport
    // - IDXGIOutput4 : IDXGIOutput3 (1 method, slot 25):
    //     25=CheckOverlayColorSpaceSupport
    // - IDXGIOutput5 : IDXGIOutput4 (1 method, slot 26):
    //     26=DuplicateOutput1
    // - IDXGIOutput6 : IDXGIOutput5 (2 methods, slots 27..28):
    //     27=GetDesc1, 28=CheckHardwareCompositionSupport
    internal const val IUNKNOWN_QUERY_INTERFACE = 0
    internal const val IUNKNOWN_RELEASE = 2
    internal const val IDXGIFACTORY1_ENUM_ADAPTERS1 = 12
    internal const val IDXGIADAPTER_ENUM_OUTPUTS = 7
    internal const val IDXGI_OUTPUT6_GET_DESC1 = 27

    // SDK DXGI_OUTPUT_DESC1 layout (dxgi1_6.h):
    //   0..63   : WCHAR DeviceName[32] (64 bytes)
    //   64..79  : RECT DesktopCoordinates (16 bytes)
    //   80..83  : BOOL AttachedToDesktop (4 bytes)
    //   84..87  : DXGI_MODE_ROTATION Rotation (4 bytes)
    //   88..    : HMONITOR Monitor (Native.POINTER_SIZE bytes; 88 is already 8-byte aligned)
    //   88+P    : UINT BitsPerColor (4 bytes)
    //   92+P    : DXGI_COLOR_SPACE_TYPE ColorSpace (4 bytes)
    //   96+P..  : Red/Green/BluePrimary[2], WhitePoint[2] (32 bytes) + 3 luminance floats (12 bytes)
    //   Total   : 152 bytes on x64/arm64 (8-byte struct alignment), 144 bytes on x86 (4-byte alignment)
    internal const val DXGI_OUTPUT_DESC1_DEVICE_NAME_BYTES = 64
    internal const val DXGI_OUTPUT_DESC1_ATTACHED_OFFSET = 80L
    internal const val DXGI_OUTPUT_DESC1_MONITOR_OFFSET = 88L
    internal const val DXGI_OUTPUT_DESC1_SIZE_X86 = 144L
    internal const val DXGI_OUTPUT_DESC1_SIZE_X64 = 152L

    private const val E_POINTER = 0x80004003.toInt()
    private const val IID_IDXGIFACTORY1 = "{770aae78-f26f-4dba-a829-253c83d1b387}"
    private const val IID_IDXGI_OUTPUT6 = "{068346e8-aaec-4b84-add7-137f513f77a1}"
    private val EMPTY_ARGS = emptyArray<Any>()

    private val api by lazy { Native.load("dxgi", Dxgi::class.java) }

    internal fun dxgiOutputDesc1Size(pointerSize: Int = Native.POINTER_SIZE): Long {
        val unaligned = DXGI_OUTPUT_DESC1_MONITOR_OFFSET + pointerSize + 4L + 4L + (4L * 2L * 4L) + (3L * 4L)
        val align = maxOf(4, pointerSize).toLong()
        return ((unaligned + align - 1L) / align) * align
    }

    internal fun dxgiOutputDesc1ColorSpaceOffset(pointerSize: Int = Native.POINTER_SIZE): Long =
        DXGI_OUTPUT_DESC1_MONITOR_OFFSET + pointerSize + 4L

    private fun call(instance: Pointer, index: Int, vararg args: Any): Int {
        val vtable = instance.getPointer(0) ?: return E_POINTER
        val method = vtable.getPointer(index.toLong() * Native.POINTER_SIZE) ?: return E_POINTER
        return Function.getFunction(method, Function.ALT_CONVENTION).invokeInt(arrayOf(instance, *args))
    }

    private inline fun <T> Pointer.releasing(
        noinline invokeCom: (Pointer, Int, Array<Any>) -> Int,
        block: (Pointer) -> T,
    ): T = try {
        block(this)
    } finally {
        invokeCom(this, IUNKNOWN_RELEASE, EMPTY_ARGS)
    }

    fun find(source: String?): Int? {
        if (source.isNullOrBlank()) return null
        return runCatching {
            val factoryId = Guid.GUID.fromString(IID_IDXGIFACTORY1)
            val output6Id = Guid.GUID.fromString(IID_IDXGI_OUTPUT6)
            findWith(
                source = source,
                createFactory = { ref -> api.CreateDXGIFactory1(factoryId, ref) },
                invokeCom = { instance, index, args -> call(instance, index, *args) },
                output6Iid = output6Id,
            )
        }.getOrNull()
    }

    internal fun findWith(
        source: String,
        createFactory: (PointerByReference) -> Int,
        invokeCom: (Pointer, Int, Array<Any>) -> Int,
        output6Iid: Any,
    ): Int? {
        val ref = PointerByReference()
        ref.value = null
        if (createFactory(ref) < 0) return null
        val factoryPtr = ref.value ?: return null
        factoryPtr.releasing(invokeCom) { factory ->
            var i = 0
            while (true) {
                ref.value = null
                if (invokeCom(factory, IDXGIFACTORY1_ENUM_ADAPTERS1, arrayOf(i++, ref)) < 0) break
                val adapterPtr = ref.value ?: continue
                adapterPtr.releasing(invokeCom) { adapter ->
                    var j = 0
                    while (true) {
                        ref.value = null
                        if (invokeCom(adapter, IDXGIADAPTER_ENUM_OUTPUTS, arrayOf(j++, ref)) < 0) break
                        val outputPtr = ref.value ?: continue
                        outputPtr.releasing(invokeCom) { output ->
                            ref.value = null
                            if (invokeCom(output, IUNKNOWN_QUERY_INTERFACE, arrayOf(output6Iid, ref)) >= 0) {
                                val output6Ptr = ref.value
                                if (output6Ptr != null) {
                                    output6Ptr.releasing(invokeCom) { output6 ->
                                        colorSpaceFor(output6, source, invokeCom)?.let { return it }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    internal fun parseDesc1ColorSpace(
        desc: Pointer,
        source: String,
        pointerSize: Int = Native.POINTER_SIZE,
    ): Int? {
        val name = String(
            desc.getByteArray(0, DXGI_OUTPUT_DESC1_DEVICE_NAME_BYTES),
            Charsets.UTF_16LE,
        ).substringBefore('\u0000')
        if (!name.equals(source, ignoreCase = true) || desc.getInt(DXGI_OUTPUT_DESC1_ATTACHED_OFFSET) == 0) {
            return null
        }
        return desc.getInt(dxgiOutputDesc1ColorSpaceOffset(pointerSize))
    }

    private fun colorSpaceFor(
        output6: Pointer,
        source: String,
        invokeCom: (Pointer, Int, Array<Any>) -> Int,
    ): Int? {
        Memory(dxgiOutputDesc1Size()).use { desc ->
            desc.clear()
            if (invokeCom(output6, IDXGI_OUTPUT6_GET_DESC1, arrayOf<Any>(desc)) < 0) return null
            return parseDesc1ColorSpace(desc, source)
        }
    }
}
