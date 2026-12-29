package com.dialbird.app

import android.content.ComponentCallbacks2
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.ui.clampSavedRecordingSeekPositionMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave5CAndroidMpvAndSurfaceTest {

    @Test fun invalidEstimatedFpsAllowsContainerFallback() {
        for (estimate in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE, null)) {
            val actual = com.dialbird.app.player.validMpvFps(estimate) ?: com.dialbird.app.player.validMpvFps(23.976)
            assertEquals(23.976f, actual)
        }
    }

    @Test fun pcmRenegotiationWorksInBothDirectionsOnlyWhereDspRequiresIt() {
        fun changes(a: Int, b: Int, mode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF, multi: Boolean = false) =
            com.dialbird.app.player.gainCrossesPcmBoundary(a, b, mode, multi)
        assertTrue(changes(100, 125))
        assertTrue(changes(125, 100))
        assertFalse(changes(125, 150))
        assertFalse(changes(125, 100, BroadcastLoudnessMode.NIGHT))
        assertFalse(changes(125, 100, multi = true))
    }

    @Test fun segmentBitrateIncludesVideoAndMuxedMediaOnly() {
        for (type in listOf(androidx.media3.common.C.TRACK_TYPE_AUDIO, androidx.media3.common.C.TRACK_TYPE_TEXT,
            androidx.media3.common.C.TRACK_TYPE_METADATA)) assertFalse(com.dialbird.app.player.estimatesVideoBitrate(type))
        assertTrue(com.dialbird.app.player.estimatesVideoBitrate(androidx.media3.common.C.TRACK_TYPE_VIDEO))
        assertTrue(com.dialbird.app.player.estimatesVideoBitrate(androidx.media3.common.C.TRACK_TYPE_DEFAULT))
    }

    private val baseRequest = ResolvedPlaybackRequest(
        url = "https://stream.example.com/movie.mkv",
        userAgent = "Dialbird/3.4.0",
    )

    @Test
    fun runtimeOptionsEnforceAudioTrackOpenSlesSwresampleAndSubMarginY() {
        val cfg = SlotPlaybackConfig(channelId = "ch-1", isLive = false)
        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = cfg,
        )
        assertEquals("audiotrack,opensles", opts["ao"])
        assertEquals("surround_mix_level=1", opts["audio-swresample-o"])
        assertEquals("lavrresample:o=[surround_mix_level=1]", opts["af-defaults"])
        assertEquals("58", opts["sub-margin-y"])
        assertEquals("protocol_whitelist=[http,https,tls,tcp,crypto,data]", opts["demuxer-lavf-o"])
    }

    @Test
    fun bluetoothGuardDisablesCompressedSpdifAndForceTrueHdAndSelectsLpcmImmediately() {
        val allCodecs = setOf(
            PlexAudioPassthroughCodec.AC3,
            PlexAudioPassthroughCodec.EAC3,
            PlexAudioPassthroughCodec.EAC3_JOC,
            PlexAudioPassthroughCodec.DTS,
            PlexAudioPassthroughCodec.DTS_HD,
            PlexAudioPassthroughCodec.TRUEHD,
        )
        assertEquals(
            "",
            AndroidMpvPlaybackEngine.buildAudioSpdifString(
                codecs = allCodecs,
                forceTrueHd = true,
                bluetoothAudioActive = true,
            ),
        )

        val cfg = SlotPlaybackConfig(
            channelId = "ch-bt",
            engineConfig = PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
                forceTrueHdPassthrough = true,
                plexAudioPassthroughCodecs = allCodecs,
            ),
        )
        val btOpts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = cfg,
            audioAttemptStage = AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            bluetoothAudioActive = true,
        )
        assertEquals("", btOpts["audio-spdif"])
        assertEquals("stereo", btOpts["audio-channels"])
        assertEquals("s24", btOpts["audio-format"])

        // Direct profile probe stage selection picks optimal initial stage without a failed-open stall.
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = cfg.engineConfig,
                bluetoothAudioActive = true,
                supportsIec192k8ch = true,
                supportsRawDirectBitstream = true,
            ),
        )
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = cfg.engineConfig,
                bluetoothAudioActive = false,
                supportsIec192k8ch = true,
                supportsRawDirectBitstream = true,
            ),
        )
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.RAW_DIRECT_FORMAT,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = cfg.engineConfig,
                bluetoothAudioActive = false,
                supportsIec192k8ch = false,
                supportsRawDirectBitstream = true,
            ),
        )
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = cfg.engineConfig.copy(forceTrueHdPassthrough = false),
                bluetoothAudioActive = false,
                supportsIec192k8ch = false,
                supportsRawDirectBitstream = false,
            ),
        )
    }

    @Test
    fun lavfiLoudnessAndGainFilterChainBuildsCleanlyAcrossModes() {
        assertEquals("", AndroidMpvPlaybackEngine.buildMpvAudioFilterChain(BroadcastLoudnessMode.OFF, 100))
        assertEquals(
            "lavfi=[volume=1.7783,alimiter=limit=0.95]",
            AndroidMpvPlaybackEngine.buildMpvAudioFilterChain(BroadcastLoudnessMode.OFF, 150),
        )
        val std = AndroidMpvPlaybackEngine.buildMpvAudioFilterChain(BroadcastLoudnessMode.STANDARD, 100)
        assertTrue(std.startsWith("lavfi=[acompressor=") && std.contains("alimiter="))
        val speechBoosted = AndroidMpvPlaybackEngine.buildMpvAudioFilterChain(BroadcastLoudnessMode.SPEECH, 180)
        assertTrue(speechBoosted.contains("volume=2.5119"))
        assertTrue(speechBoosted.contains("highpass=f=220"))
        assertTrue(speechBoosted.contains("acompressor="))
        val night = AndroidMpvPlaybackEngine.buildMpvAudioFilterChain(BroadcastLoudnessMode.NIGHT, 100)
        assertTrue(night.contains("ratio=6.0"))

        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = SlotPlaybackConfig(
                channelId = "ch-loud",
                engineConfig = PlayerEngineConfig(
                    audioOutputMode = AudioOutputMode.SOFTWARE_PCM,
                    audioGainPercent = 140,
                    broadcastLoudnessMode = BroadcastLoudnessMode.NIGHT,
                ),
            ),
        )
        assertTrue(opts["af"].orEmpty().contains("volume=1.5849"))
        assertTrue(opts["af"].orEmpty().contains("acompressor="))
    }

    @Test
    fun pictureControlsDeinterlaceAndVc1VvcHwdecCodecsWorkCleanly() {
        val pic = PictureAdjustments(
            contrast = 120,
            brightness = -150,
            saturation = 25,
            gamma = 10,
            sharpen = 3.5f,
        ).clamped()
        assertEquals(100, pic.contrast)
        assertEquals(-100, pic.brightness)
        assertEquals(25, pic.saturation)
        assertEquals(10, pic.gamma)
        assertEquals(2f, pic.sharpen, 0.001f)

        assertEquals("bwdif=mode=send_field", AndroidMpvPlaybackEngine.buildVideoFilterString(true))
        assertEquals("", AndroidMpvPlaybackEngine.buildVideoFilterString(false))

        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = SlotPlaybackConfig(channelId = "ch-pic"),
            deinterlaceActive = true,
            pictureControls = PictureAdjustments(
                contrast = 12,
                brightness = -5,
                saturation = 8,
                gamma = 4,
                sharpen = 0.75f,
            ),
        )
        assertEquals("bwdif=mode=send_field", opts["vf"])
        assertEquals("12", opts["contrast"])
        assertEquals("-5", opts["brightness"])
        assertEquals("8", opts["saturation"])
        assertEquals("4", opts["gamma"])
        assertEquals("0.75", opts["sharpen"])

        // A broken MediaTek VC-1 decoder keeps VC-1 on software decode; VVC requires hardware support.
        assertEquals(
            "h264,hevc,vp9,av1,mpeg2video",
            AndroidMpvPlaybackEngine.buildHwdecCodecs(
                supportsVvcHardware = false,
                supportsVc1Hardware = true,
                hasBrokenMediaTekVc1 = true,
                isMediaTekDevice = false,
            ),
        )
        assertEquals(
            "h264,hevc,vp9,av1,mpeg2video,vvc,vc1",
            AndroidMpvPlaybackEngine.buildHwdecCodecs(
                supportsVvcHardware = true,
                supportsVc1Hardware = true,
                hasBrokenMediaTekVc1 = false,
                isMediaTekDevice = false,
            ),
        )
    }

    @Test
    fun gpuNextDvP5P10HdrDiagnosticsDeviceProfileCapsAndTimeshiftWork() {
        val gpuNextOpts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = SlotPlaybackConfig(
                channelId = "ch-dv",
                isLive = true,
                engineConfig = PlayerEngineConfig(
                    liveBufferProfile = LiveBufferProfile.NORMAL,
                    liveTimeshiftSec = 120,
                    doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
                ),
            ),
            memoryTier = DeviceMemoryTier.LOW,
            useGpuNext = true,
        )
        assertEquals("gpu-next", gpuNextOpts["vo"])
        assertEquals("yes", gpuNextOpts["target-colorspace-hint"])
        // 12 MiB ahead plus 16 MiB of rewind, all in memory.
        assertEquals("28MiB", gpuNextOpts["demuxer-max-bytes"])
        assertEquals("1MiB", gpuNextOpts["demuxer-max-back-bytes"])
        assertEquals(null, gpuNextOpts["cache-on-disk"])
        assertEquals(null, gpuNextOpts["demuxer-cache-dir"])
        assertEquals("120", gpuNextOpts["cache-secs"])
        val tileOpts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = SlotPlaybackConfig(
                channelId = "tile", isLive = true, isMultiView = true,
                engineConfig = PlayerEngineConfig(liveTimeshiftSec = 120),
            ),
            memoryTier = DeviceMemoryTier.LOW,
        )
        assertEquals("12MiB", tileOpts["demuxer-max-bytes"])
        assertEquals("4MiB", tileOpts["demuxer-max-back-bytes"])

        // FORCE_HDR10 keeps vo=gpu even if useGpuNext=true
        val forcedHdr10 = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = baseRequest,
            config = SlotPlaybackConfig(
                channelId = "ch-hdr10",
                engineConfig = PlayerEngineConfig(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
            ),
            useGpuNext = true,
        )
        assertEquals("gpu", forcedHdr10["vo"])
        assertEquals("no", forcedHdr10["target-colorspace-hint"])

        // DeviceProfile tier cache scaling
        assertEquals("8MiB", MpvOptionsBuilder.demuxerMaxBytesForProfile(LiveBufferProfile.FAST_ZAP, true, DeviceMemoryTier.LOW))
        assertEquals("24MiB", MpvOptionsBuilder.demuxerMaxBytesForProfile(LiveBufferProfile.NORMAL, true, DeviceMemoryTier.STANDARD))
        assertEquals("64MiB", MpvOptionsBuilder.demuxerMaxBytesForProfile(LiveBufferProfile.NORMAL, false, DeviceMemoryTier.HIGH))
        assertEquals(4, MpvOptionsBuilder.cacheSecsForProfile(LiveBufferProfile.FAST_ZAP, true, DeviceMemoryTier.LOW))
        assertEquals(10, MpvOptionsBuilder.cacheSecsForProfile(LiveBufferProfile.NORMAL, true, DeviceMemoryTier.STANDARD))

        // HDR / DV P5 / P10 / HDR10+ / Audio Object / IMAX classification
        val dvP5 = AndroidMpvPlaybackEngine.classifyMpvHdrInfo(
            colormatrix = "dolbyvision",
            primaries = "bt.2020",
            gamma = "pq",
            videoCodec = "dvhe.05.06",
        )
        assertEquals("Dolby Vision", dvP5.hdrFormat)
        assertEquals(5, dvP5.dolbyVisionProfile)
        assertFalse(dvP5.hdr10PlusPresent)

        val dvP10 = AndroidMpvPlaybackEngine.classifyMpvHdrInfo(
            colormatrix = "dolbyvision",
            primaries = "bt.2020",
            gamma = "pq",
            videoCodec = "dav1.10.06",
        )
        assertEquals("Dolby Vision", dvP10.hdrFormat)
        assertEquals(10, dvP10.dolbyVisionProfile)

        val hdr10Plus = AndroidMpvPlaybackEngine.classifyMpvHdrInfo(
            colormatrix = "bt.2020-ncl",
            primaries = "bt.2020",
            gamma = "pq",
            dynamicHdr10Plus = "yes",
        )
        assertEquals("HDR10+", hdr10Plus.hdrFormat)
        assertTrue(hdr10Plus.hdr10PlusPresent)

        val (atmosObj, atmosImax) = AndroidMpvPlaybackEngine.classifyMpvAudioObjectAndImax(
            audioCodec = "eac3",
            audioCodecDesc = "E-AC-3 JOC / Dolby Atmos",
            aspectRatio = 1.90f,
        )
        assertEquals("Dolby Atmos", atmosObj)
        assertFalse(atmosImax)

        val (dtsxObj, dtsxImax) = AndroidMpvPlaybackEngine.classifyMpvAudioObjectAndImax(
            audioCodec = "dts",
            audioCodecDesc = "DTS:X",
            aspectRatio = 1.90f,
        )
        assertEquals("DTS:X", dtsxObj)
        assertTrue(dtsxImax)
    }

    @Test
    fun smoothnessDetectorEscalatesGpuNextToGpuThenSoftwareOnSustainedDrops() {
        val detector = AndroidMpvPlaybackEngine.MpvSmoothnessDetector(
            severeDropsPerWindow = 15,
            consecutiveWindowsRequired = 2,
        )
        // Baseline sample (returns NONE)
        assertEquals(
            AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE,
            detector.evaluate(
                totalDroppedFrames = 0,
                expectedFps = 60f,
                nowMs = 1_000L,
                isPlaying = true,
                isBuffering = false,
                firstFrameRendered = true,
                activeVo = "gpu-next",
                decoderMode = VideoDecoderMode.HARDWARE,
                swFallbackAttempted = false,
            ),
        )
        // First severe window -> still NONE (requires 2 consecutive)
        assertEquals(
            AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE,
            detector.evaluate(
                totalDroppedFrames = 20,
                expectedFps = 60f,
                nowMs = 3_000L,
                isPlaying = true,
                isBuffering = false,
                firstFrameRendered = true,
                activeVo = "gpu-next",
                decoderMode = VideoDecoderMode.HARDWARE,
                swFallbackAttempted = false,
            ),
        )
        // Second consecutive severe window -> FALLBACK_VO_TO_GPU
        assertEquals(
            AndroidMpvPlaybackEngine.SmoothnessEscalation.FALLBACK_VO_TO_GPU,
            detector.evaluate(
                totalDroppedFrames = 40,
                expectedFps = 60f,
                nowMs = 5_000L,
                isPlaying = true,
                isBuffering = false,
                firstFrameRendered = true,
                activeVo = "gpu-next",
                decoderMode = VideoDecoderMode.HARDWARE,
                swFallbackAttempted = false,
            ),
        )
        // Now on vo=gpu with persistent drops -> escalates to SW after 2 windows
        assertEquals(
            AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE,
            detector.evaluate(
                totalDroppedFrames = 60,
                expectedFps = 60f,
                nowMs = 7_000L,
                isPlaying = true,
                isBuffering = false,
                firstFrameRendered = true,
                activeVo = "gpu",
                decoderMode = VideoDecoderMode.HARDWARE,
                swFallbackAttempted = false,
            ),
        )
        assertEquals(
            AndroidMpvPlaybackEngine.SmoothnessEscalation.FALLBACK_HWDEC_TO_SW,
            detector.evaluate(
                totalDroppedFrames = 80,
                expectedFps = 60f,
                nowMs = 9_000L,
                isPlaying = true,
                isBuffering = false,
                firstFrameRendered = true,
                activeVo = "gpu",
                decoderMode = VideoDecoderMode.HARDWARE,
                swFallbackAttempted = false,
            ),
        )
        // Buffering breaks consecutive severe windows even if escalation is otherwise possible.
        fun sample(drops: Int, atMs: Long, buffering: Boolean) = detector.evaluate(
            totalDroppedFrames = drops,
            expectedFps = 60f,
            nowMs = atMs,
            isPlaying = true,
            isBuffering = buffering,
            firstFrameRendered = true,
            activeVo = "gpu",
            decoderMode = VideoDecoderMode.HARDWARE,
            swFallbackAttempted = false,
        )
        assertEquals(AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE, sample(100, 11_000L, false))
        assertEquals(AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE, sample(120, 13_000L, true))
        assertEquals(AndroidMpvPlaybackEngine.SmoothnessEscalation.NONE, sample(140, 15_000L, false))
    }

    @Test
    fun trimMemoryAndSurfaceSyncHelpersHandleEdgeCasesSafely() {
        // Companion trim memory API must handle empty/GC'd engine registry cleanly on JVM.
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        AndroidMpvPlaybackEngine.notifyTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)

        // RD-18: sub-1s seek clamp preserves valid in-clip seeks without collapsing to 0 or crossing EOF.
        assertEquals(500L, clampSavedRecordingSeekPositionMs(500L, partDurationMs = 800L, isLastPart = true))
        assertEquals(799L, clampSavedRecordingSeekPositionMs(2_000L, partDurationMs = 800L, isLastPart = true))
        assertEquals(59_000L, clampSavedRecordingSeekPositionMs(59_500L, partDurationMs = 60_000L, isLastPart = true))
        assertEquals(59_500L, clampSavedRecordingSeekPositionMs(59_500L, partDurationMs = 60_000L, isLastPart = false))
        assertEquals(0L, clampSavedRecordingSeekPositionMs(-50L, partDurationMs = 60_000L, isLastPart = true))
        assertEquals(12_345L, clampSavedRecordingSeekPositionMs(12_345L, partDurationMs = 0L, isLastPart = true))
    }
}
