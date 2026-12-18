package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.windows.desktop.player.AudioEndpointSnapshot
import com.dialbird.app.windows.desktop.player.Bt2408WhiteLevelMetadata
import com.dialbird.app.windows.desktop.player.DesktopAudioEndpointMonitor
import com.dialbird.app.windows.desktop.player.DesktopAudioMatrixConfig
import com.dialbird.app.windows.desktop.player.DesktopDeinterlaceMode
import com.dialbird.app.windows.desktop.player.DesktopPictureSettings
import com.dialbird.app.windows.desktop.player.DesktopVideoEnhancementConfig
import com.dialbird.app.windows.desktop.player.DesktopWasapiRoutingMode
import com.dialbird.app.windows.desktop.player.DisplayHdrCapability
import com.dialbird.app.windows.desktop.player.HdrSignalType
import com.dialbird.app.windows.desktop.player.HdrToggleDecision
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.Win32GlContext
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrBackend
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrController
import com.dialbird.app.windows.desktop.player.shouldUseNativeWidSurface
import com.sun.jna.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class Wave6ADesktopEngineAndWasapiTest {

    @Test
    fun windowsDisplayHdrControllerStructSizesMatchWin32DisplayConfigAbi() {
        assumeTrue("Win32 DisplayConfig WCHAR struct ABI applies to Windows", Platform.isWindows())
        assertEquals(8, WindowsDisplayHdrController.LUID().size())
        assertEquals(8, WindowsDisplayHdrController.DISPLAYCONFIG_RATIONAL().size())
        assertEquals(20, WindowsDisplayHdrController.DISPLAYCONFIG_PATH_SOURCE_INFO().size())
        assertEquals(48, WindowsDisplayHdrController.DISPLAYCONFIG_PATH_TARGET_INFO().size())
        assertEquals(72, WindowsDisplayHdrController.DISPLAYCONFIG_PATH_INFO().size())
        assertEquals(64, WindowsDisplayHdrController.DISPLAYCONFIG_MODE_INFO().size())
        assertEquals(20, WindowsDisplayHdrController.DISPLAYCONFIG_DEVICE_INFO_HEADER().size())
        assertEquals(32, WindowsDisplayHdrController.DISPLAYCONFIG_GET_ADVANCED_COLOR_INFO().size())
        assertEquals(24, WindowsDisplayHdrController.DISPLAYCONFIG_SET_ADVANCED_COLOR_STATE().size())
        assertEquals(84, WindowsDisplayHdrController.DISPLAYCONFIG_SOURCE_DEVICE_NAME().size())
        assertEquals(104, Win32DisplayNative.MONITORINFOEXW().size())
    }

    @Test
    fun windowsDisplayHdrControllerEnablesOnlyWhenSupportedAndSdrAndRestoresOnlyIfToggled() {
        class FakeHdrBackend(
            var capability: DisplayHdrCapability?,
        ) : WindowsDisplayHdrBackend {
            val setCalls = mutableListOf<Boolean>()
            override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability? = capability
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean {
                setCalls.add(enabled)
                capability = capability?.copy(currentlyEnabled = enabled)
                return true
            }
        }

        // 1. Supported monitor currently in SDR -> HDR10 enables HDR; switching to SDR restores SDR.
        val fakeSdrMonitor = FakeHdrBackend(DisplayHdrCapability(supported = true, currentlyEnabled = false))
        val ctrl1 = WindowsDisplayHdrController(backend = fakeSdrMonitor)
        assertEquals(
            HdrToggleDecision.ENABLE_SYSTEM_HDR,
            ctrl1.onSlotFormatChanged(0, "HDR10"),
        )
        assertTrue(ctrl1.toggledToHdrByDialbird)
        assertEquals(listOf(true), fakeSdrMonitor.setCalls)

        // Switching directly to Dolby Vision keeps HDR active without redundant toggle.
        assertEquals(
            HdrToggleDecision.NO_OP,
            ctrl1.onSlotFormatChanged(0, "Dolby Vision", dolbyVisionProfile = 8),
        )
        assertEquals(listOf(true), fakeSdrMonitor.setCalls)

        // Multi-slot guard: slot 1 opens SDR; slot 0 still HDR -> stay in HDR until slot 0 stops.
        assertEquals(HdrToggleDecision.NO_OP, ctrl1.onSlotFormatChanged(1, "SDR"))
        assertEquals(HdrToggleDecision.NO_OP, ctrl1.onSlotStoppedOrReleased(1))
        assertTrue(ctrl1.toggledToHdrByDialbird)

        assertEquals(HdrToggleDecision.RESTORE_SYSTEM_SDR, ctrl1.onSlotStoppedOrReleased(0))
        assertFalse(ctrl1.toggledToHdrByDialbird)
        assertEquals(listOf(true, false), fakeSdrMonitor.setCalls)

        // 2. Supported monitor where user ALREADY had Windows HDR turned ON -> NO_OP & never turn off user's HDR!
        val fakeAlreadyHdr = FakeHdrBackend(DisplayHdrCapability(supported = true, currentlyEnabled = true))
        val ctrl2 = WindowsDisplayHdrController(backend = fakeAlreadyHdr)
        assertEquals(HdrToggleDecision.NO_OP, ctrl2.onSlotFormatChanged(0, "HLG"))
        assertFalse(ctrl2.toggledToHdrByDialbird)
        assertEquals(HdrToggleDecision.NO_OP, ctrl2.onSlotStoppedOrReleased(0))
        assertFalse(ctrl2.restoreIfModified())
        assertTrue(fakeAlreadyHdr.setCalls.isEmpty())

        // 3. SDR-only or force-disabled monitor -> never toggles.
        val fakeSdrOnly = FakeHdrBackend(DisplayHdrCapability(supported = false, currentlyEnabled = false))
        val ctrl3 = WindowsDisplayHdrController(backend = fakeSdrOnly)
        assertEquals(HdrToggleDecision.NO_OP, ctrl3.onSlotFormatChanged(0, "HDR10"))
        assertTrue(fakeSdrOnly.setCalls.isEmpty())

        // 4. Signal classification sanity.
        assertEquals(HdrSignalType.DOLBY_VISION, WindowsDisplayHdrController.classifyHdrSignal("dvhe.07", dolbyVisionProfile = 7))
        assertEquals(HdrSignalType.HDR10_PLUS, WindowsDisplayHdrController.classifyHdrSignal("HDR10+", hdr10PlusPresent = true))
        assertEquals(HdrSignalType.HLG, WindowsDisplayHdrController.classifyHdrSignal("HLG"))
        assertEquals(HdrSignalType.HDR10, WindowsDisplayHdrController.classifyHdrSignal("HDR10"))
        assertEquals(HdrSignalType.SDR, WindowsDisplayHdrController.classifyHdrSignal("SDR"))
    }

    @Test
    fun bt2408HdrWhiteLevelMetadataComputesDiffuseWhiteDimming() {
        val hdr70 = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(isHdr = true, pgsHdrBrightnessPercent = 70)
        assertTrue(hdr70.isHdr)
        assertEquals(70, hdr70.brightnessPercent)
        assertEquals(Bt2408WhiteLevelMetadata.BT2408_REFERENCE_WHITE_NITS * 0.7f, hdr70.referenceWhiteNits, 0.01f)
        assertEquals(0.70f, hdr70.subtitleDimmingFactor, 0.001f)
        assertEquals("0.700/0.700/0.700/1.0", hdr70.mpvSubColorArg)

        val clampedLow = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(isHdr = true, pgsHdrBrightnessPercent = 10)
        assertEquals(30, clampedLow.brightnessPercent)
        assertEquals("0.300/0.300/0.300/1.0", clampedLow.mpvSubColorArg)

        val sdr = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(isHdr = false, pgsHdrBrightnessPercent = 70)
        assertFalse(sdr.isHdr)
        assertEquals(100f, sdr.referenceWhiteNits, 0.01f)
        assertEquals("1.000/1.000/1.000/1.0", sdr.mpvSubColorArg)
    }

    @Test
    fun wasapiAudioMatrixCoversSharedExclusivePcmHdmiPassthroughOpticalAc3AndKodiHardening() {
        // 1. Shared AUTO
        val sharedAuto = LibMpvPlaybackEngine.buildDesktopAudioOptions(
            DesktopAudioMatrixConfig(
                routingMode = DesktopWasapiRoutingMode.SHARED_AUTO,
                audioBufferSeconds = 0.01, // must clamp >= 0.05
            ),
        )
        assertEquals("wasapi", sharedAuto["ao"])
        assertEquals("no", sharedAuto["audio-exclusive"])
        assertEquals("", sharedAuto["audio-spdif"])
        assertEquals("0.05", sharedAuto["audio-buffer"])
        assertEquals("7.1,5.1,stereo", sharedAuto["audio-channels"])
        assertEquals("surround_mix_level=1", sharedAuto["audio-swresample-o"])

        // 2. Exclusive PCM
        val exclusivePcm = LibMpvPlaybackEngine.buildDesktopAudioOptions(
            DesktopAudioMatrixConfig(
                routingMode = DesktopWasapiRoutingMode.EXCLUSIVE_PCM,
                audioBufferSeconds = 0.08,
            ),
        )
        assertEquals("wasapi", exclusivePcm["ao"])
        assertEquals("yes", exclusivePcm["audio-exclusive"])
        assertEquals("", exclusivePcm["audio-spdif"])
        assertEquals("0.08", exclusivePcm["audio-buffer"])
        assertEquals("7.1,5.1,stereo", exclusivePcm["audio-channels"])

        // 3. HDMI passthrough with DTS-HD priority (never emits lossy `dts` alongside `dts-hd`)
        val hdmi = LibMpvPlaybackEngine.buildDesktopAudioOptions(
            DesktopAudioMatrixConfig(
                routingMode = DesktopWasapiRoutingMode.HDMI_PASSTHROUGH,
                engineConfig = PlayerEngineConfig(
                    audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
                    forceTrueHdPassthrough = true,
                    plexAudioPassthroughCodecs = setOf(
                        PlexAudioPassthroughCodec.AC3,
                        PlexAudioPassthroughCodec.EAC3,
                        PlexAudioPassthroughCodec.DTS,
                        PlexAudioPassthroughCodec.DTS_HD,
                        PlexAudioPassthroughCodec.TRUEHD,
                    ),
                ),
            ),
        )
        assertEquals("yes", hdmi["audio-exclusive"])
        assertEquals("ac3,eac3,dts-hd,truehd", hdmi["audio-spdif"])

        // 4. Optical S/PDIF live AC-3 encode mode + loudness filter composition
        val optical = LibMpvPlaybackEngine.buildDesktopAudioOptions(
            DesktopAudioMatrixConfig(
                routingMode = DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE,
                opticalAc3Encode = true,
            ),
        )
        assertEquals("wasapi", optical["ao"])
        assertEquals("5.1,stereo", optical["audio-channels"])
        assertEquals("@ac3:lavcac3enc=tospdif=yes", optical["af"])
        assertEquals(
            "lavfi=[loudnorm=I=-23:TP=-2.0:LRA=6],@ac3:lavcac3enc=tospdif=yes",
            LibMpvPlaybackEngine.buildDesktopAudioFilterChain(BroadcastLoudnessMode.NIGHT, opticalAc3Encode = true),
        )

        // 5. Kodi clean-room Exclusive channel step-down & failure detection + AudioCategory_Media semantics
        assertEquals("7.1,5.1,stereo" to true, LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(0))
        assertEquals("5.1,stereo" to true, LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(1))
        assertEquals("stereo" to true, LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(2))
        assertEquals("7.1,5.1,stereo" to false, LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(3))
        assertNull(LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(4))

        assertTrue(LibMpvPlaybackEngine.isWasapiExclusiveFormatFailureLog("[ao/wasapi] Unsupported format 7.1"))
        assertTrue(LibMpvPlaybackEngine.isWasapiExclusiveFormatFailureLog("[ao/wasapi] AUDCLNT_E_DEVICE_IN_USE"))
        assertFalse(LibMpvPlaybackEngine.isWasapiExclusiveFormatFailureLog("[ffmpeg] HTTP error 404"))
        assertEquals(0.05, LibMpvPlaybackEngine.clampWasapiAudioBufferSec(Double.NaN), 0.0001)
        assertEquals(0.05, LibMpvPlaybackEngine.clampWasapiAudioBufferSec(0.01), 0.0001)
        assertEquals(0.12, LibMpvPlaybackEngine.clampWasapiAudioBufferSec(0.123), 0.0001)
        assertEquals("AudioCategory_Media", LibMpvPlaybackEngine.WASAPI_AUDIO_CATEGORY)
        assertEquals(11, LibMpvPlaybackEngine.WASAPI_AUDIO_CATEGORY_ID)
    }

    @Test
    fun rejectedBitstreamsUseSharedPcmWithoutWaitingForMoreWasapiErrors() {
        assertTrue(LibMpvPlaybackEngine.isWasapiExclusiveFormatFailureLog("Unsupported format", "ao/wasapi"))
        assertFalse(LibMpvPlaybackEngine.isWasapiExclusiveFormatFailureLog("Unsupported format", "ffmpeg"))
        val formats = "ac3,eac3,dts-hd"
        for (codec in listOf("ac3", "eac3", "dts")) {
            val step = requireNotNull(LibMpvPlaybackEngine.wasapiStepAfterFailure(0, codec, formats))
            assertEquals("7.1,5.1,stereo" to false, LibMpvPlaybackEngine.nextWasapiExclusiveFallbackStep(step))
            assertNull(LibMpvPlaybackEngine.wasapiStepAfterFailure(step, codec, formats))
        }
        assertEquals(1, LibMpvPlaybackEngine.wasapiStepAfterFailure(0, "aac", formats))
        assertEquals(1, LibMpvPlaybackEngine.wasapiStepAfterFailure(0, "ac3", "eac3"))
        assertEquals(2, LibMpvPlaybackEngine.wasapiStepAfterFailure(1, "ac3", ""))
    }

    @Test
    fun videoEnhancementFiltersDeinterlacingDiskCacheAndPictureControlsBuildCleanly() {
        // VSR only activates when d3d11VsrEnabled && useD3d11Api (gpu-next d3d11)
        assertEquals("", LibMpvPlaybackEngine.buildDesktopVideoFilterChain(d3d11VsrEnabled = true, useD3d11Api = false, deinterlaceActive = false))
        assertEquals("d3d11vpp", LibMpvPlaybackEngine.buildDesktopVideoFilterChain(d3d11VsrEnabled = true, useD3d11Api = true, deinterlaceActive = false))
        assertEquals("bwdif=mode=send_field:deint=interlaced", LibMpvPlaybackEngine.buildDesktopVideoFilterChain(d3d11VsrEnabled = false, useD3d11Api = true, deinterlaceActive = true))
        assertEquals("bwdif=mode=send_field:deint=interlaced,d3d11vpp", LibMpvPlaybackEngine.buildDesktopVideoFilterChain(d3d11VsrEnabled = true, useD3d11Api = true, deinterlaceActive = true))

        assertTrue(LibMpvPlaybackEngine.shouldDeinterlace(DesktopDeinterlaceMode.AUTO, streamInterlaced = true))
        assertFalse(LibMpvPlaybackEngine.shouldDeinterlace(DesktopDeinterlaceMode.AUTO, streamInterlaced = false))
        assertTrue(LibMpvPlaybackEngine.shouldDeinterlace(DesktopDeinterlaceMode.ON, streamInterlaced = false))
        assertFalse(LibMpvPlaybackEngine.shouldDeinterlace(DesktopDeinterlaceMode.OFF, streamInterlaced = true))

        val hdrOpts = LibMpvPlaybackEngine.buildDesktopVideoHdrOptions(
            config = PlayerEngineConfig(doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1),
            enhancement = DesktopVideoEnhancementConfig(d3d11VsrEnabled = true),
            useD3d11Api = true,
            streamInterlaced = true,
        )
        assertEquals("yes", hdrOpts["target-colorspace-hint"])
        assertEquals("bwdif=mode=send_field:deint=interlaced,d3d11vpp", hdrOpts["vf"])

        // Disk cache options
        val tempRoot = Files.createTempDirectory("dialbird-cache-opts-").toFile()
        try {
            val timeshiftOpts = LibMpvPlaybackEngine.buildDesktopCacheOptions(
                cacheRootDir = tempRoot,
                config = PlayerEngineConfig(liveTimeshiftSec = 120),
                isLive = true,
                bypassVodDiskCache = false,
            )
            assertEquals("no", timeshiftOpts["cache-on-disk"])
            assertNull(timeshiftOpts["demuxer-cache-dir"])
            assertEquals("120", timeshiftOpts["cache-secs"])
            assertEquals("201326592", timeshiftOpts["demuxer-max-back-bytes"])

            val vodOpts = LibMpvPlaybackEngine.buildDesktopCacheOptions(
                cacheRootDir = tempRoot,
                config = PlayerEngineConfig(),
                isLive = false,
                bypassVodDiskCache = false,
            )
            assertEquals("no", vodOpts["cache-on-disk"])
            assertNull(vodOpts["demuxer-cache-dir"])
            assertEquals("30", vodOpts["cache-secs"])

            val liveRamOpts = LibMpvPlaybackEngine.buildDesktopCacheOptions(
                cacheRootDir = tempRoot,
                config = PlayerEngineConfig(liveTimeshiftSec = 0),
                isLive = true,
                bypassVodDiskCache = false,
            )
            assertEquals("no", liveRamOpts["cache-on-disk"])
            assertNull(liveRamOpts["demuxer-cache-dir"])
        } finally {
            tempRoot.deleteRecursively()
        }

        // Picture controls clamping
        val pic = DesktopPictureSettings(
            contrast = 150,
            brightness = -120,
            saturation = 25,
            gamma = -10,
            hue = -150,
            sharpen = 5.5f,
        ).normalized()
        assertEquals(100, pic.contrast)
        assertEquals(-100, pic.brightness)
        assertEquals(25, pic.saturation)
        assertEquals(-10, pic.gamma)
        assertEquals(-100, pic.hue)
        assertEquals(2.0f, pic.sharpen, 0.001f)
    }

    @Test
    fun classifyStreamFormatsPopulatesDvHdr10PlusAudioObjectsAndImaxEnhanced() {
        val dvAtmos = LibMpvPlaybackEngine.classifyStreamFormats(
            colormatrix = "dolbyvision",
            primaries = "bt.2020",
            gamma = "pq",
            doviProfileProp = 7,
            videoCodec = "hevc",
            audioCodec = "truehd",
            audioTrackTitle = "English Dolby TrueHD Atmos 7.1",
        )
        assertEquals("Dolby Vision", dvAtmos.hdrFormat)
        assertEquals(7, dvAtmos.dolbyVisionProfile)
        assertEquals("Dolby Atmos (TrueHD)", dvAtmos.audioObjectFormat)
        assertFalse(dvAtmos.isImaxEnhanced)

        val hdr10PlusImax = LibMpvPlaybackEngine.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "pq",
            hasHdr10PlusSceneMetadata = true,
            audioCodec = "dts",
            audioTrackTitle = "DTS:X IMAX Enhanced",
            aspectRatio = 1.90f,
        )
        assertEquals("HDR10+", hdr10PlusImax.hdrFormat)
        assertTrue(hdr10PlusImax.hdr10PlusPresent)
        assertEquals("DTS:X", hdr10PlusImax.audioObjectFormat)
        assertTrue(hdr10PlusImax.isImaxEnhanced)

        val hlgEac3Joc = LibMpvPlaybackEngine.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "hlg",
            audioCodec = "eac3",
            audioCodecDescription = "E-AC-3 JOC Atmos",
        )
        assertEquals("HLG", hlgEac3Joc.hdrFormat)
        assertEquals("Dolby Atmos (E-AC-3 JOC)", hlgEac3Joc.audioObjectFormat)
    }

    @Test
    fun win32PboSelectReadPboEliminatesPausedSeekStaleFrameLagAndNativeWidPolicy() {
        val pboA = 101
        val pboB = 202
        // Frame 0 (unprimed) reads currentPbo directly
        assertEquals(pboA, Win32GlContext.selectReadPbo(currentPbo = pboA, prevPbo = pboB, hasPrimedReadback = false, immediate = false))
        // Normal primed playback reads prevPbo (async double buffer)
        assertEquals(pboB, Win32GlContext.selectReadPbo(currentPbo = pboA, prevPbo = pboB, hasPrimedReadback = true, immediate = false))
        // Paused seek / step / immediate flush MUST read currentPbo immediately with zero 1-frame stale lag
        assertEquals(pboA, Win32GlContext.selectReadPbo(currentPbo = pboA, prevPbo = pboB, hasPrimedReadback = true, immediate = true))

        // Native wid is strictly Windows single-player opt-in; Multi-View and non-Windows always use FBO
        assertTrue(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = true, enginePreferWid = false))
        assertTrue(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = false, enginePreferWid = true))
        assertFalse(shouldUseNativeWidSurface(isWindows = true, isMultiView = true, preferNativeWid = true, enginePreferWid = true))
        assertFalse(shouldUseNativeWidSurface(isWindows = false, isMultiView = false, preferNativeWid = true, enginePreferWid = true))
        assertFalse(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = false, enginePreferWid = false))
        assertFalse(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = true, enginePreferWid = true, suppressNativeOverlay = true))
    }

    @Test
    fun realLibMpvPausedSeekDrainDiskCacheCleanupLivePictureControlsAndHotplug() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val mediaFile = resolveSampleTsMedia()
        assumeTrue("Test TS media available", mediaFile != null)

        val tempDir = Files.createTempDirectory("dialbird-wave6a-integ-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val stagedMediaFile = File(paths.recordingsDir, mediaFile!!.name).also {
            mediaFile.copyTo(it, overwrite = true)
        }
        val endpointSnap = AtomicReference(AudioEndpointSnapshot(1, "default=Speakers:2"))
        val fakeMonitor = object : DesktopAudioEndpointMonitor {
            override fun snapshot(): AudioEndpointSnapshot = endpointSnap.get()
        }
        val uncaught = CopyOnWriteArrayList<Throwable>()
        var prevHandler: Thread.UncaughtExceptionHandler? = null
        var handlerInstalled = false
        var engine: LibMpvPlaybackEngine? = null
        try {
            prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                if (t.name.startsWith("dialbird-")) uncaught.add(e)
                prevHandler?.uncaughtException(t, e)
            }
            handlerInstalled = true
            val createdEngine = LibMpvPlaybackEngine(
                paths = paths,
                audioEndpointMonitor = fakeMonitor,
            ).also { engine = it }
            val slot = createdEngine.acquireSlot(0)
            createdEngine.setSurfaceViewportSize(0, 640, 360)
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = stagedMediaFile.absolutePath,
                    userAgent = "DialbirdTest/3.4",
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(
                    channelId = "wave6a-1",
                    isLive = false,
                    isMultiView = false,
                    playWhenReady = true,
                    bypassVodDiskCache = false,
                ),
            )

            val firstFrame = withTimeout(15_000L) {
                createdEngine.frameFlow(0).first { it != null && it.width > 0 && it.height > 0 }
            }!!
            assertTrue(firstFrame.frameNumber > 0L)

            val readyState = withTimeout(10_000L) {
                createdEngine.slots.first { it[0]?.status == SlotPlaybackStatus.READY && it[0]?.firstFrameRendered == true }[0]!!
            }
            // Single text subtitle render: Skia cue overlay list must remain empty (`sub-visibility=yes` uses libass).
            assertTrue("Expected zero duplicate Skia cues when libass/mpv renders subtitles", readyState.cues.isEmpty())

            // M201/M202: Bounded RAM demuxer cache must not create an on-disk mpv cache directory for slot 0.
            val slotCacheDir = File(File(paths.cacheDir, "mpv-cache"), "slot-0")
            assertFalse("Expected no on-disk slot cache directory with bounded RAM cache", slotCacheDir.exists())

            // Pause, capture frameNumber, then perform paused seek & frame step -> must emit fresh frameNumber!
            slot.pause()
            withTimeout(5_000L) {
                createdEngine.slots.first { it[0]?.playWhenReady == false }
            }
            val frameBeforeSeek = createdEngine.frameFlow(0).value!!.frameNumber
            slot.seekTo(1_500L)
            val afterSeekFrame = withTimeout(10_000L) {
                createdEngine.frameFlow(0).first { it != null && it.frameNumber > frameBeforeSeek }
            }!!
            assertTrue("Expected paused seek to drain a fresh frame", afterSeekFrame.frameNumber > frameBeforeSeek)

            val frameBeforeStep = afterSeekFrame.frameNumber
            createdEngine.stepFrame(0, forward = true)
            val afterStepFrame = withTimeout(10_000L) {
                createdEngine.frameFlow(0).first { it != null && it.frameNumber > frameBeforeStep }
            }!!
            assertTrue("Expected paused frame step to drain a fresh frame", afterStepFrame.frameNumber > frameBeforeStep)

            // Live picture controls, optical AC-3 toggle, and audio hotplug renegotiation without killing video
            createdEngine.updatePictureSettings(0, DesktopPictureSettings(contrast = 10, brightness = 5, saturation = 12, gamma = 4, sharpen = 0.5f))
            createdEngine.applyLiveSettings(0, PlayerEngineConfig(broadcastLoudnessMode = BroadcastLoudnessMode.STANDARD), VideoAspectMode.FIT)
            endpointSnap.set(AudioEndpointSnapshot(2, "default=HDMI Receiver:8"))
            createdEngine.notifyAudioHotplugChanged()

            val diag = slot.snapshotDiagnostics()
            assertTrue(diag.videoWidth > 0)
            assertEquals(0, diag.rebufferCount)

            createdEngine.releaseAll()
            assertFalse("Expected slot disk cache dir cleaned up on releaseAll", slotCacheDir.exists())
            assertTrue("Expected no uncaught exceptions on Dialbird threads: $uncaught", uncaught.isEmpty())
        } finally {
            if (handlerInstalled) {
                Thread.setDefaultUncaughtExceptionHandler(prevHandler)
            }
            runCatching { engine?.releaseAll() }
            tempDir.deleteRecursively()
        }
    }

    private fun resolveSampleTsMedia(): File? {
        val propDir = System.getProperty("dialbird.testMedia.dir")?.let(::File)
        val mpvRoot = LibMpvNative.findLibMpvDirectory()?.parentFile?.parentFile
        val candidates = listOfNotNull(
            propDir?.resolve("test_1080p60_ch1.ts"),
            mpvRoot?.resolve("test-media/test_1080p60_ch1.ts"),
            File("windows/.tools/test-media/test_1080p60_ch1.ts"),
            File("../windows/.tools/test-media/test_1080p60_ch1.ts"),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 1024L }
    }
}
