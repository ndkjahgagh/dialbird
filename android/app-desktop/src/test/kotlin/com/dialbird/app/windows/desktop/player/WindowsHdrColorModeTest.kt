package com.dialbird.app.windows.desktop.player

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Win32 DisplayConfig packet logic and DXGI `IDXGIOutput6` ABI/null-safety
 * invariants, plus a guarded read-only Windows DXGI smoke test. Never changes display settings.
 */
class WindowsHdrColorModeTest {
    private class Display {
        var modernResult = 0
        var flags = 0
        var mode = 0
        var white = 2_500
        var dxgi: Int? = null
        var setResult = 0
        val reads = mutableListOf<Int>()
        val writes = mutableListOf<Pair<Int, Int>>()
        val device = WindowsHdrDeviceInfo(
            adapterLow = 41,
            adapterHigh = -2,
            targetId = 19,
            read = { packet ->
                val type = packet.getInt(0)
                reads += type
                assertEquals(41, packet.getInt(8))
                assertEquals(-2, packet.getInt(12))
                assertEquals(19, packet.getInt(16))
                when (type) {
                    15, 9 -> {
                        assertEquals(if (type == 15) 36 else 32, packet.getInt(4))
                        packet.setInt(20, flags)
                        packet.setInt(24, 1)
                        packet.setInt(28, 10)
                        if (type == 15) {
                            packet.setInt(32, mode)
                            modernResult
                        } else 0
                    }
                    11 -> {
                        assertEquals(24, packet.getInt(4))
                        packet.setInt(20, white)
                        0
                    }
                    else -> error("Unexpected query $type")
                }
            },
            write = { packet ->
                assertEquals(24, packet.getInt(4))
                assertEquals(41, packet.getInt(8))
                assertEquals(-2, packet.getInt(12))
                assertEquals(19, packet.getInt(16))
                writes += packet.getInt(0) to packet.getInt(20)
                setResult
            },
            dxgiColorSpace = { dxgi },
        )

        fun query() = requireNotNull(device.query())
    }

    @Test
    fun wideColorSdrDoesNotClaimHdrAndOnlyHdrSpecificRequestsAreSent() {
        val d = Display()
        d.mode = 1
        d.flags = 0xC3 // active advanced color and WCG, without HDR support
        val wcgOnly = d.query()
        assertFalse(wcgOnly.currentlyEnabled)
        assertTrue(wcgOnly.wideColorActive)
        assertFalse(wcgOnly.canAutoEnableHdr)
        assertFalse(d.device.setHdr(wcgOnly, true))
        assertTrue(d.device.setHdr(wcgOnly, false))
        assertTrue(d.writes.isEmpty())
        d.flags = d.flags or 0x10
        val capable = d.query()
        assertTrue(capable.canAutoEnableHdr)
        assertTrue(d.device.setHdr(capable, true))
        assertEquals(listOf(16 to 1), d.writes)
        assertEquals(200f, requireNotNull(capable.sdrWhiteNits), 0.001f)
    }

    @Test
    fun activeHdrAndUserPreferenceAreIndependentAndAnExistingPreferenceIsNeverAcquired() {
        val d = Display()
        d.flags = 0x31
        val pending = d.query()
        assertFalse(pending.currentlyEnabled)
        assertFalse(pending.canAutoEnableHdr)
        assertFalse(d.device.setHdr(pending, true))
        d.mode = 2
        d.flags = 0x33
        val hdr = d.query()
        assertTrue(hdr.currentlyEnabled)
        assertFalse(hdr.canAutoEnableHdr)
        assertEquals(10, hdr.bitsPerColorChannel)
        assertTrue(d.device.setHdr(hdr, false))
        assertEquals(listOf(16 to 0), d.writes)
        d.mode = 1
        d.flags = 0xD3
        assertTrue(d.device.setHdr(d.query(), false))
        assertEquals(1, d.writes.size)
    }

    @Test
    fun policyUnknownModesAndTransientErrorsNeverFallThroughToLegacy() {
        val d = Display()
        d.flags = 0x19
        assertFalse(d.query().canAutoEnableHdr)
        d.mode = 4
        assertNull(d.device.query())
        d.modernResult = 5
        assertNull(d.device.query())
        assertFalse(9 in d.reads)
        assertTrue(d.writes.isEmpty())
    }

    @Test
    fun failedHdrSpecificSetterDoesNotRetryWithBroadAdvancedColorSetter() {
        val d = Display()
        d.flags = 0x11
        d.setResult = 87
        assertFalse(d.device.setHdr(d.query(), true))
        assertEquals(listOf(16 to 1), d.writes)
    }

    @Test
    fun unsupportedInfo2PreservesLegacyHdrWithoutTurningOffWideGamutSdr() {
        val d = Display()
        d.modernResult = 87
        d.flags = 1
        d.white = 0
        val sdr = d.query()
        assertNull(sdr.sdrWhiteNits)
        assertTrue(d.device.setHdr(sdr, true))
        d.flags = 3
        d.dxgi = 12
        assertTrue(d.query().currentlyEnabled)
        assertTrue(d.device.setHdr(d.query(), false))
        d.dxgi = 0
        val acm = d.query()
        assertFalse(acm.currentlyEnabled)
        assertFalse(acm.canAutoEnableHdr)
        assertTrue(d.device.setHdr(acm, false))
        d.dxgi = null
        assertTrue(d.query().currentlyEnabled)
        d.flags = 7
        assertFalse(d.query().currentlyEnabled)
        assertEquals(listOf(10 to 1, 10 to 0), d.writes)
    }

    @Test
    fun asynchronousRestoreWaitsForUserPreferenceAndActiveModeToClear() {
        val d = Display()
        d.flags = 0x33
        d.mode = 2
        val confirmed = listOf(
            d.query(),
            null,
            d.apply { mode = 1 }.query(),
            d.apply { flags = 0xD3 }.query(),
        ).iterator()
        val sleeps = mutableListOf<Long>()
        assertTrue(WindowsDisplayHdrController.awaitSdr(wait = { sleeps += it }) {
            confirmed.next()?.hdrStillRequestedOrActive
        })
        assertEquals(listOf(25L, 50L, 100L), sleeps)
    }

    @Test
    fun dxgiComVtableSlotsMatchWindowsSdkInheritanceChain() {
        val iUnknownMethods = 3 // 0=QueryInterface, 1=AddRef, 2=Release
        val idxgiObjectMethods = 4 // 3..6
        val idxgiFactoryMethods = 5 // 7..11
        val idxgiOutputMethods = 12 // 7..18
        val idxgiOutput1Methods = 4 // 19..22
        val idxgiOutput2Methods = 1 // 23=SupportsOverlays
        val idxgiOutput3Methods = 1 // 24=CheckOverlaySupport
        val idxgiOutput4Methods = 1 // 25=CheckOverlayColorSpaceSupport
        val idxgiOutput5Methods = 1 // 26=DuplicateOutput1

        assertEquals(0, WindowsDxgiColorSpace.IUNKNOWN_QUERY_INTERFACE)
        assertEquals(2, WindowsDxgiColorSpace.IUNKNOWN_RELEASE)
        assertEquals(
            iUnknownMethods + idxgiObjectMethods + idxgiFactoryMethods,
            WindowsDxgiColorSpace.IDXGIFACTORY1_ENUM_ADAPTERS1,
        )
        assertEquals(
            iUnknownMethods + idxgiObjectMethods,
            WindowsDxgiColorSpace.IDXGIADAPTER_ENUM_OUTPUTS,
        )

        val expectedGetDesc1Slot = iUnknownMethods +
            idxgiObjectMethods +
            idxgiOutputMethods +
            idxgiOutput1Methods +
            idxgiOutput2Methods +
            idxgiOutput3Methods +
            idxgiOutput4Methods +
            idxgiOutput5Methods
        assertEquals(27, expectedGetDesc1Slot)
        assertEquals(expectedGetDesc1Slot, WindowsDxgiColorSpace.IDXGI_OUTPUT6_GET_DESC1)
    }

    @Test
    fun dxgiOutputDesc1StructLayoutAndParsingMatchSdkOnX86AndX64() {
        val deviceNameBytes = 32 * 2 // WCHAR DeviceName[32]
        val rectBytes = 4 * 4 // RECT DesktopCoordinates
        val attachedOffset = (deviceNameBytes + rectBytes).toLong()
        val monitorOffset = attachedOffset + 4L + 4L // BOOL AttachedToDesktop + DXGI_MODE_ROTATION Rotation
        assertEquals("HMONITOR must be naturally 8-byte aligned without pre-padding", 0L, monitorOffset % 8L)

        assertEquals(deviceNameBytes, WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_DEVICE_NAME_BYTES)
        assertEquals(attachedOffset, WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_ATTACHED_OFFSET)
        assertEquals(monitorOffset, WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_MONITOR_OFFSET)

        val trailingFloatsBytes = (4 * 2 * 4) + (3 * 4) // 4 float[2] primaries/white point + 3 float luminances
        for ((pointerSize, expectedSize, expectedColorSpaceOffset) in listOf(
            Triple(4, WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_SIZE_X86, 96L),
            Triple(8, WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_SIZE_X64, 100L),
        )) {
            val bitsPerColorOffset = monitorOffset + pointerSize
            val colorSpaceOffset = bitsPerColorOffset + 4L
            val unalignedSize = colorSpaceOffset + 4L + trailingFloatsBytes
            val align = maxOf(4, pointerSize).toLong()
            val alignedSize = ((unalignedSize + align - 1L) / align) * align

            assertEquals(expectedColorSpaceOffset, colorSpaceOffset)
            assertEquals(expectedColorSpaceOffset, WindowsDxgiColorSpace.dxgiOutputDesc1ColorSpaceOffset(pointerSize))
            assertEquals(expectedSize, alignedSize)
            assertEquals(expectedSize, WindowsDxgiColorSpace.dxgiOutputDesc1Size(pointerSize))

            Memory(expectedSize).use { desc ->
                writeDxgiDesc1(
                    desc = desc,
                    deviceName = "\\\\.\\DISPLAY2",
                    attached = true,
                    colorSpace = 12,
                    pointerSize = pointerSize,
                )
                assertEquals(12, WindowsDxgiColorSpace.parseDesc1ColorSpace(desc, "\\\\.\\DISPLAY2", pointerSize))
                assertEquals(12, WindowsDxgiColorSpace.parseDesc1ColorSpace(desc, "\\\\.\\display2", pointerSize))
                assertNull(WindowsDxgiColorSpace.parseDesc1ColorSpace(desc, "\\\\.\\DISPLAY1", pointerSize))

                desc.setInt(WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_ATTACHED_OFFSET, 0)
                assertNull(WindowsDxgiColorSpace.parseDesc1ColorSpace(desc, "\\\\.\\DISPLAY2", pointerSize))
            }
        }
    }

    @Test
    fun dxgiFindUsesSlot27ClearsDescBufferAndGuardsNullComOutPointers() {
        val factoryPtr = Pointer.createConstant(0x1000L)
        val adapterPtr = Pointer.createConstant(0x2000L)
        val outputPtr = Pointer.createConstant(0x3000L)
        val output6Ptr = Pointer.createConstant(0x4000L)
        val dxgiErrorNotFound = 0x887A0002.toInt()

        // 1. Happy path: slot 27 invoked with zeroed DXGI_OUTPUT_DESC1 buffer and every COM object released once.
        val releases = mutableListOf<Pointer>()
        val invokedSlots = mutableListOf<Int>()
        val found = WindowsDxgiColorSpace.findWith(
            source = "\\\\.\\DISPLAY1",
            createFactory = { ref ->
                assertNull("CreateDXGIFactory1 out-param must be cleared before call", ref.value)
                ref.value = factoryPtr
                0
            },
            invokeCom = { instance, slot, args ->
                invokedSlots += slot
                when (slot) {
                    WindowsDxgiColorSpace.IUNKNOWN_RELEASE -> {
                        releases += instance
                        0
                    }
                    WindowsDxgiColorSpace.IDXGIFACTORY1_ENUM_ADAPTERS1 -> {
                        val idx = args[0] as Int
                        val ref = args[1] as PointerByReference
                        assertNull("EnumAdapters1 out-param must be cleared before call", ref.value)
                        if (idx == 0) {
                            ref.value = adapterPtr
                            0
                        } else {
                            dxgiErrorNotFound
                        }
                    }
                    WindowsDxgiColorSpace.IDXGIADAPTER_ENUM_OUTPUTS -> {
                        val idx = args[0] as Int
                        val ref = args[1] as PointerByReference
                        assertNull("EnumOutputs out-param must be cleared before call", ref.value)
                        if (idx == 0) {
                            ref.value = outputPtr
                            0
                        } else {
                            dxgiErrorNotFound
                        }
                    }
                    WindowsDxgiColorSpace.IUNKNOWN_QUERY_INTERFACE -> {
                        val ref = args[1] as PointerByReference
                        assertNull("QueryInterface out-param must be cleared before call", ref.value)
                        ref.value = output6Ptr
                        0
                    }
                    WindowsDxgiColorSpace.IDXGI_OUTPUT6_GET_DESC1 -> {
                        val desc = args[0] as Memory
                        assertEquals(WindowsDxgiColorSpace.dxgiOutputDesc1Size(), desc.size())
                        assertTrue(
                            "DXGI_OUTPUT_DESC1 Memory buffer must be zeroed via desc.clear() before GetDesc1",
                            desc.getByteArray(0L, desc.size().toInt()).all { it == 0.toByte() },
                        )
                        writeDxgiDesc1(
                            desc = desc,
                            deviceName = "\\\\.\\DISPLAY1",
                            attached = true,
                            colorSpace = 12,
                            pointerSize = Native.POINTER_SIZE,
                        )
                        0
                    }
                    else -> error("Unexpected COM vtable slot $slot")
                }
            },
            output6Iid = "fake-iid",
        )
        assertEquals(12, found)
        assertTrue(WindowsDxgiColorSpace.IDXGI_OUTPUT6_GET_DESC1 in invokedSlots)
        assertFalse("Slot 26 (IDXGIOutput5::DuplicateOutput1) must never be called", 26 in invokedSlots)
        assertEquals(listOf(output6Ptr, outputPtr, adapterPtr, factoryPtr), releases)

        // 2. Faulty S_OK with null/untouched ref.value at CreateDXGIFactory1 must return null with zero releases.
        val factoryNullReleases = mutableListOf<Pointer>()
        assertNull(
            WindowsDxgiColorSpace.findWith(
                source = "\\\\.\\DISPLAY1",
                createFactory = { ref ->
                    assertNull(ref.value)
                    0 // S_OK without writing out-param
                },
                invokeCom = { instance, slot, _ ->
                    if (slot == WindowsDxgiColorSpace.IUNKNOWN_RELEASE) factoryNullReleases += instance
                    0
                },
                output6Iid = "fake-iid",
            ),
        )
        assertTrue(factoryNullReleases.isEmpty())

        // 3. Faulty S_OK with null/untouched ref.value at EnumAdapters1, EnumOutputs, and QueryInterface
        //    must neither throw NPE nor double-release a stale pointer from ref.value.
        val nullOutReleases = mutableListOf<Pointer>()
        assertNull(
            WindowsDxgiColorSpace.findWith(
                source = "\\\\.\\DISPLAY1",
                createFactory = { ref ->
                    assertNull(ref.value)
                    ref.value = factoryPtr
                    0
                },
                invokeCom = { instance, slot, args ->
                    when (slot) {
                        WindowsDxgiColorSpace.IUNKNOWN_RELEASE -> {
                            nullOutReleases += instance
                            0
                        }
                        WindowsDxgiColorSpace.IDXGIFACTORY1_ENUM_ADAPTERS1 -> {
                            val idx = args[0] as Int
                            val ref = args[1] as PointerByReference
                            assertNull("Stale pointer must not linger in ref.value before EnumAdapters1", ref.value)
                            when (idx) {
                                0 -> 0 // S_OK with null ref.value
                                1 -> {
                                    ref.value = adapterPtr
                                    0
                                }
                                else -> dxgiErrorNotFound
                            }
                        }
                        WindowsDxgiColorSpace.IDXGIADAPTER_ENUM_OUTPUTS -> {
                            val idx = args[0] as Int
                            val ref = args[1] as PointerByReference
                            assertNull("Stale pointer must not linger in ref.value before EnumOutputs", ref.value)
                            when (idx) {
                                0 -> 0 // S_OK with null ref.value
                                1 -> {
                                    ref.value = outputPtr
                                    0
                                }
                                else -> dxgiErrorNotFound
                            }
                        }
                        WindowsDxgiColorSpace.IUNKNOWN_QUERY_INTERFACE -> {
                            val ref = args[1] as PointerByReference
                            assertNull("Stale pointer must not linger in ref.value before QueryInterface", ref.value)
                            0 // S_OK with null ref.value
                        }
                        else -> error("Unexpected COM vtable slot $slot")
                    }
                },
                output6Iid = "fake-iid",
            ),
        )
        assertEquals(listOf(outputPtr, adapterPtr, factoryPtr), nullOutReleases)
    }

    @Test
    fun dxgiLiveWindowsSmokeTestDoesNotCrashJvm() {
        assertNull(WindowsDxgiColorSpace.find(null))
        assertNull(WindowsDxgiColorSpace.find(""))
        assertNull(WindowsDxgiColorSpace.find("   "))

        val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        if (osName.startsWith("windows")) {
            // Non-matching display name forces full enumeration across every adapter and IDXGIOutput6::GetDesc1
            // (slot 27), proving zero native crash on any attached monitor.
            assertNull(WindowsDxgiColorSpace.find("\\\\.\\DISPLAY_DIALBIRD_NONEXISTENT_999"))

            // Primary display probe: returns a valid DXGI_COLOR_SPACE_TYPE (>= 0) on attached displays,
            // or null on headless Windows environments without attached outputs.
            val primaryColorSpace = WindowsDxgiColorSpace.find("\\\\.\\DISPLAY1")
            if (primaryColorSpace != null) {
                assertTrue(
                    "Expected non-negative DXGI_COLOR_SPACE_TYPE, got $primaryColorSpace",
                    primaryColorSpace >= 0,
                )
            }
        }
    }

    private fun writeDxgiDesc1(
        desc: Memory,
        deviceName: String,
        attached: Boolean,
        colorSpace: Int,
        pointerSize: Int,
    ) {
        desc.clear()
        val nameBytes = deviceName.toByteArray(Charsets.UTF_16LE)
        val maxBytes = WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_DEVICE_NAME_BYTES - 2
        desc.write(0L, nameBytes, 0, minOf(nameBytes.size, maxBytes))
        desc.setInt(WindowsDxgiColorSpace.DXGI_OUTPUT_DESC1_ATTACHED_OFFSET, if (attached) 1 else 0)
        desc.setInt(WindowsDxgiColorSpace.dxgiOutputDesc1ColorSpaceOffset(pointerSize), colorSpace)
    }
}
