package com.dialbird.app

import android.content.ComponentCallbacks2
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AssOverlayController
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.AudioTrackStallDetector
import com.dialbird.app.player.BroadcastLoudnessDsp
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.VideoLimits
import com.dialbird.app.player.DialbirdAudioCapabilities
import com.dialbird.app.player.DualEngineRoutingPolicy
import com.dialbird.app.player.DynamicAdaptiveLoadControl
import com.dialbird.app.player.HfrDropBurstDetector
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PgsMergeSubtitleParserFactory
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SeekCoalescer
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.suyashbelekar.exoplayerhdrutils.video.transformers.DoviStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.Hdr10PlusStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class Wave5BMedia3AndCapabilitiesTest {

    // -------------------------------------------------------------------------
    // 1. PGS / VobSub / DVB Bitmap Subtitles + MergingCuesResolver Stability
    // -------------------------------------------------------------------------

    @Test
    fun bitmapSubtitleFormatsSupportedForMergeNormalization() {
        val delegate = object : SubtitleParser.Factory {
            override fun supportsFormat(format: Format): Boolean = true
            override fun getCueReplacementBehavior(format: Format): Int =
                Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE

            override fun create(format: Format): SubtitleParser {
                throw UnsupportedOperationException("not needed in unit test")
            }
        }
        val factory = PgsMergeSubtitleParserFactory(delegate)

        val pgs = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        val vobsub = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_VOBSUB).build()
        val dvbsubs = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_DVBSUBS).build()
        val srt = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()

        assertTrue(PgsMergeSubtitleParserFactory.isBitmapSubtitleFormat(pgs))
        assertTrue(PgsMergeSubtitleParserFactory.isBitmapSubtitleFormat(vobsub))
        assertTrue(PgsMergeSubtitleParserFactory.isBitmapSubtitleFormat(dvbsubs))
        assertFalse(PgsMergeSubtitleParserFactory.isBitmapSubtitleFormat(srt))

        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, factory.getCueReplacementBehavior(pgs))
        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, factory.getCueReplacementBehavior(vobsub))
        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, factory.getCueReplacementBehavior(dvbsubs))
        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE, factory.getCueReplacementBehavior(srt))
    }

    @Test
    fun bitmapCuesWithTimeUnsetDurationNeverCrashMergingCuesResolver() {
        val emptyNormalized = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            emitted = CuesWithTiming(emptyList(), C.TIME_UNSET, C.TIME_UNSET),
        )
        assertEquals(0L, emptyNormalized.durationUs)
        assertEquals(C.TIME_UNSET, emptyNormalized.startTimeUs)

        val cue = Cue.Builder().setText("DVB Subtitle").build()
        val nonEmptyNormalized = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            emitted = CuesWithTiming(listOf(cue), C.TIME_UNSET, C.TIME_UNSET),
        )
        assertEquals(PgsMergeSubtitleParserFactory.DEFAULT_BITMAP_CUE_DURATION_US, nonEmptyNormalized.durationUs)
        assertEquals(1, nonEmptyNormalized.cues.size)

        // Verify Media3's package-private MergingCuesResolver rejects raw C.TIME_UNSET durationUs
        // and accepts our normalized cues once container sample PTS is assigned.
        val resolverClass = Class.forName("androidx.media3.exoplayer.text.MergingCuesResolver")
        val ctor = resolverClass.getDeclaredConstructor().apply { isAccessible = true }
        val resolver = ctor.newInstance()
        val addCuesMethod = resolverClass.getDeclaredMethod("addCues", CuesWithTiming::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val getCuesAtMethod = resolverClass.getDeclaredMethod("getCuesAtTimeUs", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }

        // Unnormalized C.TIME_UNSET duration crashes inside MergingCuesResolver.addCues
        val rawTimed = CuesWithTiming(listOf(cue), 1_000_000L, C.TIME_UNSET)
        val rawThrew = try {
            addCuesMethod.invoke(resolver, rawTimed, 1_000_000L)
            false
        } catch (ex: java.lang.reflect.InvocationTargetException) {
            ex.cause is IllegalArgumentException
        }
        assertTrue(rawThrew)

        val added1 = addCuesMethod.invoke(
            resolver,
            CuesWithTiming(nonEmptyNormalized.cues, 1_000_000L, nonEmptyNormalized.durationUs),
            1_000_000L,
        ) as Boolean
        val added2 = addCuesMethod.invoke(
            resolver,
            CuesWithTiming(emptyNormalized.cues, 4_000_000L, emptyNormalized.durationUs),
            4_000_000L,
        ) as Boolean
        assertTrue(added1)
        assertFalse(added2) // Empty zero-duration cues are accepted without crashing and mark no active overlap at current pos

        @Suppress("UNCHECKED_CAST")
        val activeAt2s = getCuesAtMethod.invoke(resolver, 2_000_000L) as List<Cue>
        assertEquals(listOf(cue), activeAt2s)
    }

    @Test
    fun normalizedBitmapCuesOverlapInMedia3ResolverInStartOrder() {
        val cueA = Cue.Builder().setText("Line A").build()
        val cueB = Cue.Builder().setText("Line B").build()

        val set1 = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            CuesWithTiming(listOf(cueA), 1_000_000L, C.TIME_UNSET),
        )
        val set2 = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            CuesWithTiming(listOf(cueB), 2_000_000L, C.TIME_UNSET),
        )
        // Media3 merges overlapping sets itself, so feed it the normalized cues as playback does.
        val resolverClass = Class.forName("androidx.media3.exoplayer.text.MergingCuesResolver")
        val resolver = resolverClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val addCues = resolverClass
            .getDeclaredMethod("addCues", CuesWithTiming::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
        addCues.invoke(resolver, set1, 1_000_000L)
        addCues.invoke(resolver, set2, 2_000_000L)
        val overlapping = resolverClass
            .getDeclaredMethod("getCuesAtTimeUs", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(resolver, 2_500_000L)
        assertEquals(listOf(cueA, cueB), overlapping)

        val clearMerged = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            CuesWithTiming(emptyList(), 5_000_000L, C.TIME_UNSET),
        )
        assertEquals(0L, clearMerged.durationUs)
        assertTrue(clearMerged.cues.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 2. AssOverlayController + ass-media:0.5.1 JVM Safety
    // -------------------------------------------------------------------------

    @Test
    fun assOverlayControllerTracksBrightnessSafelyWithoutNativeSo() {
        val controller = AssOverlayController()
        controller.setHdrBrightnessPercent(20) // clamped to MIN
        controller.setHdrBrightnessPercent(150) // clamped to MAX
        assertFalse(controller.isTrackLoaded)
        assertFalse(controller.renderAtTimeMs(0L))
        controller.clear()
        controller.release()
    }

    // -------------------------------------------------------------------------
    // 3. Capabilities Probing, Bluetooth Guard, & Multi-View Throughput
    // -------------------------------------------------------------------------

    @Test
    fun bluetoothOutputSuppressesCompressedPassthroughAndForceTrueHd() {
        val cfg = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
            forceTrueHdPassthrough = true,
            plexAudioPassthroughCodecs = setOf(
                PlexAudioPassthroughCodec.AC3,
                PlexAudioPassthroughCodec.EAC3,
                PlexAudioPassthroughCodec.TRUEHD,
                PlexAudioPassthroughCodec.DTS_HD,
            ),
        )
        val deviceEncs = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_AC3,
            C.ENCODING_E_AC3,
            C.ENCODING_DTS_HD,
        )

        val hdmiSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceEncs,
            deviceMaxChannelCount = 8,
            config = cfg,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
        )
        assertFalse(hdmiSpec.isPcmOnly)
        assertTrue(hdmiSpec.trueHdForced)
        assertTrue(hdmiSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
        assertTrue(
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = cfg,
                bitstreamForceFailed = false,
                bluetoothAudioActive = false,
            ),
        )

        val btSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceEncs,
            deviceMaxChannelCount = 8,
            config = cfg,
            bitstreamForceFailed = false,
            bluetoothAudioActive = true,
        )
        assertTrue(btSpec.isPcmOnly)
        assertFalse(btSpec.trueHdForced)
        assertEquals(2, btSpec.maxChannelCount)
        assertFalse(btSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
        assertFalse(btSpec.supportsEncoding(C.ENCODING_AC3))
        assertFalse(
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = cfg,
                bitstreamForceFailed = false,
                bluetoothAudioActive = true,
            ),
        )

        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_HEARING_AID))
        // Pure JVM unit tests run with Build.VERSION.SDK_INT == 0, so API 31+/33+ constants stay gated off here;
        // AudioCapabilitiesDeviceTest verifies both API < 31 and API >= 31/33 branches on real Android runtimes.
        assertFalse(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertFalse(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertFalse(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST))
        assertFalse(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_HDMI))
    }

    @Test
    fun localPcmDspOverrideForcesPcmEvenWithHdmiPassthroughConfigured() {
        val cfg = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
            forceTrueHdPassthrough = true,
            broadcastLoudnessMode = BroadcastLoudnessMode.NIGHT,
            plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.EAC3, PlexAudioPassthroughCodec.TRUEHD),
        )
        val pcmSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = setOf(C.ENCODING_PCM_16BIT, C.ENCODING_E_AC3, C.ENCODING_DOLBY_TRUEHD),
            deviceMaxChannelCount = 8,
            config = cfg,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
            forceLocalPcmForDsp = true,
        )
        assertTrue(pcmSpec.isPcmOnly)
        assertFalse(pcmSpec.trueHdForced)
        assertEquals(8, pcmSpec.maxChannelCount)
        assertFalse(
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = cfg,
                bitstreamForceFailed = false,
                bluetoothAudioActive = false,
                forceLocalPcmForDsp = true,
            ),
        )
    }

    @Test
    fun deviceMediaCapabilitiesCrossChecksDolbyVisionAndDetectsVc1VvcMtkQuirks() {
        assertTrue(DeviceMediaCapabilities.crossCheckDolbyVisionSupport(displayReportsDv = true, hasNonAliasHwDvDecoder = true))
        assertFalse(DeviceMediaCapabilities.crossCheckDolbyVisionSupport(displayReportsDv = true, hasNonAliasHwDvDecoder = false))
        assertFalse(DeviceMediaCapabilities.crossCheckDolbyVisionSupport(displayReportsDv = false, hasNonAliasHwDvDecoder = true))

        assertTrue(DeviceMediaCapabilities.isVc1MimeType("video/VC1"))
        assertTrue(DeviceMediaCapabilities.isVc1MimeType("video/wvc1"))
        assertTrue(DeviceMediaCapabilities.isVvcMimeType("video/vvc"))
        assertTrue(DeviceMediaCapabilities.isVvcMimeType(MimeTypes.VIDEO_H266))
        assertTrue(DeviceMediaCapabilities.isMediaTekVc1DecoderName("OMX.MTK.VIDEO.DECODER.VC1"))
        assertTrue(DeviceMediaCapabilities.isMediaTekVc1DecoderName("c2.mtk.vc1.decoder"))
        assertFalse(DeviceMediaCapabilities.isMediaTekVc1DecoderName("c2.qti.vc1.decoder"))
    }

    @Test
    fun videoLimitsPreserveOneRealDecoderProfile() {
        val hardware = DeviceMediaCapabilities.videoLimits(1920, 1088, profiles = listOf(1), tenBitProfiles = setOf(2))
        assertEquals(VideoLimits(1920, 1088, 8), hardware)
        val software = DeviceMediaCapabilities.videoLimits(1280, 2048, profiles = listOf(1, 2), tenBitProfiles = setOf(2))
        assertEquals(software, hardware.orBetter(software))
        val fourK = VideoLimits(3840, 2160, 8)
        val tenBit = VideoLimits(1920, 1080, 10)
        val caps = DeviceCapabilitySnapshot(setOf("hevc"), false, emptySet(), decoderVideoLimits = mapOf("hevc" to listOf(fourK, tenBit)))
        assertFalse(caps.supportsVideoFormat("hevc", 3840, 2160, 10))
        assertTrue(caps.supportsVideoFormat("hevc", 3840, 2160, 8))
        assertTrue(caps.supportsVideoFormat("hevc", 1920, 1080, 10))
        val silent = DeviceMediaCapabilities.videoLimits(null, null, profiles = emptyList(), tenBitProfiles = setOf(2))
        assertEquals(VideoLimits(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), hardware.orBetter(silent))
    }

    @Test
    fun nextGenAudioPassthroughCodecsExtractedAndSuppressedOnBluetooth() {
        val supported = setOf(
            AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3_JOC,
            AudioFormat.ENCODING_AC4,
            AudioFormat.ENCODING_DOLBY_TRUEHD,
            C.ENCODING_DTS_UHD_P2,
        )
        val hdmiCodecs = DeviceMediaCapabilities.extractPassthroughCodecs(
            supportsEncoding = { it in supported },
            bluetoothAudioActive = false,
        )
        assertTrue("ac3" in hdmiCodecs)
        assertTrue("eac3" in hdmiCodecs)
        assertTrue("ac4" in hdmiCodecs)
        assertTrue("truehd" in hdmiCodecs)
        assertTrue("dts-uhd-p2" in hdmiCodecs)

        val btCodecs = DeviceMediaCapabilities.extractPassthroughCodecs(
            supportsEncoding = { it in supported },
            bluetoothAudioActive = true,
        )
        assertTrue(btCodecs.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 4. Tunneling, Spatializer, Offload, Buffer Sizing, Codec Reuse & HDR10+
    // -------------------------------------------------------------------------

    @Test
    fun tunnelingExcludesBluetoothAndActiveDspOrAudioSyncOffsets() {
        val cleanTvVod = PlayerEngineConfig(
            tunneledPlayback = true,
            doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
        )
        assertTrue(
            IptvPlayerPool.shouldEnableTunneling(
                config = cleanTvVod,
                isMultiView = false,
                bluetoothAudioActive = false,
            ),
        )
        assertFalse(
            IptvPlayerPool.shouldEnableTunneling(
                config = cleanTvVod,
                isMultiView = false,
                bluetoothAudioActive = true,
            ),
        )
        assertFalse(
            IptvPlayerPool.shouldEnableTunneling(
                config = cleanTvVod.copy(broadcastLoudnessMode = BroadcastLoudnessMode.SPEECH),
                isMultiView = false,
                bluetoothAudioActive = false,
            ),
        )
        assertFalse(
            IptvPlayerPool.shouldEnableTunneling(
                config = cleanTvVod.copy(audioGainPercent = 150),
                isMultiView = false,
                bluetoothAudioActive = false,
            ),
        )
        assertFalse(
            IptvPlayerPool.shouldEnableTunneling(
                config = cleanTvVod.copy(audioSyncOffsetMs = -80),
                isMultiView = false,
                bluetoothAudioActive = false,
            ),
        )
    }

    @Test
    fun hdr10PlusSeiDiscardWiresCleanlyAcrossDoviModes() {
        val rawStrip = IptvPlayerPool.doviTransformStrategyFor(
            mode = DoviProfile7Mode.PASS_RAW,
            stripHdr10PlusSei = true,
        )
        assertNotNull(rawStrip)
        assertEquals(DoviStrategy.KEEP, rawStrip!!.doviP7Fel)
        assertEquals(Hdr10PlusStrategy.DISCARD, rawStrip.doviHdr10Plus)

        val convertKeep = IptvPlayerPool.doviTransformStrategyFor(
            mode = DoviProfile7Mode.CONVERT_TO_8_1,
            stripHdr10PlusSei = false,
        )
        assertEquals(DoviStrategy.CONVERT_TO_P8, convertKeep?.doviP7Fel)
        assertEquals(Hdr10PlusStrategy.KEEP, convertKeep?.doviHdr10Plus)
    }

    @Test
    fun spatializerNeverBehaviorAppliesToPassthroughAndStereoDownmix() {
        val passthroughAttrs = IptvPlayerPool.buildSlotAudioAttributes(
            passthroughActive = true,
            stereoDownmix = false,
        )
        assertEquals(C.SPATIALIZATION_BEHAVIOR_NEVER, passthroughAttrs.spatializationBehavior)

        val downmixAttrs = IptvPlayerPool.buildSlotAudioAttributes(
            passthroughActive = false,
            stereoDownmix = true,
        )
        assertEquals(C.SPATIALIZATION_BEHAVIOR_NEVER, downmixAttrs.spatializationBehavior)

        val pcmAttrs = IptvPlayerPool.buildSlotAudioAttributes(
            passthroughActive = false,
            stereoDownmix = false,
        )
        assertEquals(C.SPATIALIZATION_BEHAVIOR_AUTO, pcmAttrs.spatializationBehavior)
    }

    @Test
    fun audioOffloadEnabledOnlyForBackgroundAudioWithoutDspDownmixOrPassthrough() {
        val cleanCfg = PlayerEngineConfig()
        val enabled = IptvPlayerPool.buildAudioOffloadPreferences(
            isBackgroundAudioOnly = true,
            isMultiView = false,
            config = cleanCfg,
            bitstreamPassthroughActive = false,
        )
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED,
            enabled.audioOffloadMode,
        )

        val suppressedGain = IptvPlayerPool.buildAudioOffloadPreferences(
            isBackgroundAudioOnly = true,
            isMultiView = false,
            config = cleanCfg.copy(audioGainPercent = 125),
            bitstreamPassthroughActive = false,
        )
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
            suppressedGain.audioOffloadMode,
        )

        val suppressedLoudness = IptvPlayerPool.buildAudioOffloadPreferences(
            isBackgroundAudioOnly = true,
            isMultiView = false,
            config = cleanCfg.copy(broadcastLoudnessMode = BroadcastLoudnessMode.NIGHT),
            bitstreamPassthroughActive = false,
        )
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
            suppressedLoudness.audioOffloadMode,
        )
    }

    @Test
    fun trueHdMatBufferAlignmentIsMultipleOf61440AndProviderScalesDtsHd() {
        val aligned1 = IptvPlayerPool.alignTrueHdMatBufferSizeBytes(10_000)
        assertEquals(IptvPlayerPool.MAT_FRAME_BYTES * 4, aligned1)
        val aligned2 = IptvPlayerPool.alignTrueHdMatBufferSizeBytes(250_000)
        assertEquals(IptvPlayerPool.MAT_FRAME_BYTES * 5, aligned2)
        assertEquals(0, aligned2 % IptvPlayerPool.MAT_FRAME_BYTES)

        val provider = IptvPlayerPool.Companion.DialbirdAudioTrackBufferSizeProvider()
        val trueHdBuf = provider.getBufferSizeInBytes(
            /* minBufferSizeInBytes = */ 1024,
            /* encoding = */ C.ENCODING_DOLBY_TRUEHD,
            /* outputMode = */ DefaultAudioSink.OUTPUT_MODE_PASSTHROUGH,
            /* pcmFrameSize = */ 1,
            /* sampleRate = */ 192_000,
            /* bitrate = */ 6_000_000,
            /* maxAudioPlaybackSpeed = */ 1.0,
        )
        assertTrue(trueHdBuf >= IptvPlayerPool.MAT_FRAME_BYTES)
        assertEquals(0, trueHdBuf % IptvPlayerPool.MAT_FRAME_BYTES)
    }

    @Test
    fun amlogicAndMediaTekCodecReuseRejectsInitDataChangeAndOver5FpsJump() {
        val fmt1 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(24.0f)
            .setInitializationData(listOf(byteArrayOf(0x01, 0x64, 0x00, 0x28)))
            .build()
        val fmt2SameInitFpsJump = fmt1.buildUpon().setFrameRate(60.0f).build()
        val fmt3DiffInit = fmt1.buildUpon()
            .setInitializationData(listOf(byteArrayOf(0x01, 0x64, 0x00, 0x2A)))
            .build()
        val fmt4SmallFpsDelta = fmt1.buildUpon().setFrameRate(25.0f).build()

        val fpsJumpReasons = IptvPlayerPool.evaluateCodecReuseDiscardReasons(
            codecName = "c2.amlogic.avc.decoder.awesome",
            oldFormat = fmt1,
            newFormat = fmt2SameInitFpsJump,
        )
        assertTrue((fpsJumpReasons and DecoderReuseEvaluation.DISCARD_REASON_VIDEO_FRAME_RATE_CHANGED) != 0)

        val initChangedReasons = IptvPlayerPool.evaluateCodecReuseDiscardReasons(
            codecName = "OMX.MTK.VIDEO.DECODER.AVC",
            oldFormat = fmt1,
            newFormat = fmt3DiffInit,
        )
        assertTrue((initChangedReasons and DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED) != 0)

        assertEquals(
            0,
            IptvPlayerPool.evaluateCodecReuseDiscardReasons(
                codecName = "c2.mtk.avc.decoder",
                oldFormat = fmt1,
                newFormat = fmt4SmallFpsDelta,
            ),
        )
        assertEquals(
            0,
            IptvPlayerPool.evaluateCodecReuseDiscardReasons(
                codecName = "c2.qti.avc.decoder",
                oldFormat = fmt1,
                newFormat = fmt2SameInitFpsJump,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 5. Watchdogs, Seek Coalescing, HFR Burst, Stall Detector, & Routing
    // -------------------------------------------------------------------------

    @Test
    fun seekCoalescerDispatchesFirstImmediatelyThenCoalescesBursts() {
        val coalescer = SeekCoalescer(coalesceWindowMs = 100L)
        assertTrue(coalescer.enqueueSeek(10_000L, nowElapsedMs = 1_000L) is SeekCoalescer.Plan.Immediate)

        val d1 = coalescer.enqueueSeek(20_000L, nowElapsedMs = 1_030L)
        assertTrue(d1 is SeekCoalescer.Plan.Deferred)
        val d2 = coalescer.enqueueSeek(45_000L, nowElapsedMs = 1_060L)
        assertTrue(d2 is SeekCoalescer.Plan.Deferred)
        assertEquals(45_000L, coalescer.consumePending(nowElapsedMs = 1_110L))
        assertNull(coalescer.consumePending(nowElapsedMs = 1_120L))
    }

    @Test
    fun hfrDropBurstDetectorFiresOnlyAtOrAbove48FpsAndRespectsCooldown() {
        val detector = HfrDropBurstDetector(windowMs = 3_000L, burstThresholdFrames = 15, cooldownMs = 6_000L)
        assertFalse(detector.recordDrops(1_000L, droppedFrames = 20, streamFps = 23.976f))
        assertFalse(detector.recordDrops(1_500L, droppedFrames = 10, streamFps = 59.94f))
        assertTrue(detector.recordDrops(2_000L, droppedFrames = 6, streamFps = 59.94f))
        assertFalse(detector.recordDrops(3_000L, droppedFrames = 20, streamFps = 59.94f))
        assertTrue(detector.recordDrops(8_500L, droppedFrames = 16, streamFps = 59.94f))
    }

    @Test
    fun audioTrackStallDetectorEscalatesFromFlushReprimeToRecreateOrLpcmFallback() {
        val detector = AudioTrackStallDetector(stallThresholdMs = 200L)
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 0L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 150L))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 220L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 300L))
        assertEquals(AudioTrackStallDetector.Action.RECREATE_OR_LPCM_FALLBACK, detector.observe(100, isPlaying = true, isActivelyWriting = true, nowElapsedMs = 450L))
    }

    @Test
    fun blackScreenWatchdogAndHttp460RetryPoliciesWorkDeterministically() {
        assertEquals(
            IptvPlayerPool.Companion.BlackScreenWatchdogAction.DISABLE_TUNNELING_AND_RETRY,
            IptvPlayerPool.planBlackScreenWatchdogAction(
                hasVideoTrack = true,
                videoSelected = true,
                firstFrameRendered = false,
                isBackgroundAudioOnly = false,
                playWhenReady = true,
                isMultiView = false,
                tunnelingActive = true,
                tunnelingAlreadyFailed = false,
                hdrFallbackAttempted = false,
                isDolbyVisionOrHdr10Plus = true,
            ),
        )
        assertEquals(
            IptvPlayerPool.Companion.BlackScreenWatchdogAction.HDR_FALLBACK_AND_RETRY,
            IptvPlayerPool.planBlackScreenWatchdogAction(
                hasVideoTrack = true,
                videoSelected = true,
                firstFrameRendered = false,
                isBackgroundAudioOnly = false,
                playWhenReady = true,
                isMultiView = false,
                tunnelingActive = false,
                tunnelingAlreadyFailed = false,
                hdrFallbackAttempted = false,
                isDolbyVisionOrHdr10Plus = true,
            ),
        )

        assertEquals(500L, IptvPlayerPool.retryDelayForHttpStatus(460, errorCount = 1, maxRetryCount = 5, defaultDelayMs = 1_500L))
        assertEquals(1_000L, IptvPlayerPool.retryDelayForHttpStatus(460, errorCount = 2, maxRetryCount = 5, defaultDelayMs = 1_500L))
        assertEquals(C.TIME_UNSET, IptvPlayerPool.retryDelayForHttpStatus(460, errorCount = 3, maxRetryCount = 5, defaultDelayMs = 1_500L))
    }

    @Test
    fun formatRoutingDetectsHi10pUnsupportedVvcDvP10MtkVc1MkvAnd1080iBroadcast() {
        val limitedCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = emptySet(),
            supportsVvcHardware = false,
            supportsVc1Hardware = true,
            supportsDvProfile10 = false,
        )

        val hi10p = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.6e0028")
            .build()
        assertNotNull(
            IptvPlayerPool.shouldRouteFormatToLibMpv(
                format = hi10p,
                capabilities = limitedCaps,
                supportsH264Hi10pHardware = false,
            ),
        )
        assertNull(
            IptvPlayerPool.shouldRouteFormatToLibMpv(
                format = hi10p,
                capabilities = limitedCaps,
                supportsH264Hi10pHardware = true,
            ),
        )

        val vvc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H266)
            .setCodecs("vvc1.1.L93")
            .build()
        assertNotNull(IptvPlayerPool.shouldRouteFormatToLibMpv(format = vvc, capabilities = limitedCaps))

        val dvP10 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dav1.10.06")
            .build()
        assertEquals(10, IptvPlayerPool.extractDolbyVisionProfile(dvP10))
        assertNotNull(IptvPlayerPool.shouldRouteFormatToLibMpv(format = dvP10, capabilities = limitedCaps))

        val vc1Mkv = Format.Builder()
            .setSampleMimeType("video/wvc1")
            .setContainerMimeType(MimeTypes.VIDEO_MATROSKA)
            .build()
        assertNotNull(
            IptvPlayerPool.shouldRouteFormatToLibMpv(
                format = vc1Mkv,
                streamUrl = "http://nas/movie.mkv",
                capabilities = limitedCaps,
                hasMediaTekVc1Quirk = true,
            ),
        )

        val interlacedSpsAvcc = byteArrayOf(
            0x01, 0x42, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(),
            0x00, 0x06,
            0x67, 0x42, 0x00, 0x28, 0xF4.toByte(), 0x68,
        )
        assertEquals(true, IptvPlayerPool.parseH264SpsInterlaced(interlacedSpsAvcc))
        val h2641080i = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .setInitializationData(listOf(interlacedSpsAvcc))
            .build()
        assertTrue(IptvPlayerPool.isInterlaced1080Broadcast(h2641080i, isLive = true))
        assertNotNull(IptvPlayerPool.shouldRouteFormatToLibMpv(format = h2641080i, isLive = true))

        val cfg = SlotPlaybackConfig(channelId = "fox-1080i-hd", isLive = true)
        val req = ResolvedPlaybackRequest(
            url = "http://iptv/live/1080i/channel.ts",
            allowPrivateLan = true,
            userAgent = "Dialbird/3.4",
            preferredEngine = PlaybackEnginePreference.AUTO,
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.LIBMPV,
            DualEngineRoutingPolicy.selectInitialEngine(slotId = 0, isMultiView = false, request = req, config = cfg),
        )
    }

    @Test
    fun premiumAudioObjectDiagnosticsAndLoudnessDspGainFeedbackWork() {
        val atmos = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC)
            .setCodecs("ec+3")
            .build()
        assertEquals("Dolby Atmos", IptvPlayerPool.extractAudioObjectFormat(atmos))

        val iamf = Format.Builder()
            .setSampleMimeType("audio/iamf")
            .build()
        assertEquals("IAMF", IptvPlayerPool.extractAudioObjectFormat(iamf))

        val samples = floatArrayOf(0.08f, -0.08f, 0.12f, -0.12f)
        val state = BroadcastLoudnessDsp.ProcessorState()
        val appliedDb = BroadcastLoudnessDsp.processFrameWithGain(
            samples = samples,
            channelCount = 2,
            sampleRateHz = 48_000,
            mode = BroadcastLoudnessMode.SPEECH,
            gainPercent = 150,
            state = state,
        )
        assertTrue(appliedDb > 3f)
        assertTrue(samples[0] > 0.08f)
    }

    @Test
    fun dynamicAdaptiveLoadControlShedsMemoryAndComputesTsFastCatchupPolicy() {
        val vodPolicy = DynamicAdaptiveLoadControl.computeVodHighBitratePolicy(8L * 1024L * 1024L * 1024L)
        assertEquals(DynamicAdaptiveLoadControl.VOD_RING_BUFFER_HIGH_RAM_BYTES, vodPolicy.targetBufferBytes)

        val criticalShed = DynamicAdaptiveLoadControl.computeMemoryPressurePolicy(
            current = vodPolicy,
            trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        )
        assertTrue(criticalShed.maxBufferUs < vodPolicy.maxBufferUs)
        assertTrue(criticalShed.targetBufferBytes < vodPolicy.targetBufferBytes)

        val uiHiddenShed = DynamicAdaptiveLoadControl.computeMemoryPressurePolicy(
            current = vodPolicy,
            trimLevel = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
        )
        assertTrue(uiHiddenShed.maxBufferUs > criticalShed.maxBufferUs)
        assertTrue(uiHiddenShed.targetBufferBytes > criticalShed.targetBufferBytes)

        val backgroundShed = DynamicAdaptiveLoadControl.computeMemoryPressurePolicy(
            current = vodPolicy,
            trimLevel = ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
        )
        assertEquals(criticalShed, backgroundShed)
        assertEquals(
            criticalShed,
            DynamicAdaptiveLoadControl.computeMemoryPressurePolicy(
                current = vodPolicy,
                trimLevel = ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ),
        )

        val normalLive = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 64 * 1024 * 1024,
            backCapBytes = 32 * 1024 * 1024,
            totalMemBytes = 4L * 1024L * 1024L * 1024L,
            isProgressiveTsLive = false,
        )
        val tsFastLive = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 64 * 1024 * 1024,
            backCapBytes = 32 * 1024 * 1024,
            totalMemBytes = 4L * 1024L * 1024L * 1024L,
            isProgressiveTsLive = true,
        )
        assertTrue(tsFastLive.bufferForPlaybackUs < normalLive.bufferForPlaybackUs)
        assertTrue(tsFastLive.bufferForPlaybackUs <= 450_000L)

        // H44: computeMemoryPressurePolicy preserves constructed back-buffer fields to match ExoPlayer's cached value
        assertEquals(vodPolicy.backBufferDurationUs, criticalShed.backBufferDurationUs)
        assertEquals(vodPolicy.retainBackBufferFromKeyframe, criticalShed.retainBackBufferFromKeyframe)
        assertEquals(vodPolicy.backBufferDurationUs, uiHiddenShed.backBufferDurationUs)

        // H44: DynamicAdaptiveLoadControl.clearMemoryPressure() restores full target bytes after trim
        val loadControl = DynamicAdaptiveLoadControl(initialPolicy = vodPolicy)
        loadControl.shedBuffersForMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertTrue(loadControl.currentPolicy().targetBufferBytes < vodPolicy.targetBufferBytes)
        loadControl.clearMemoryPressure()
        assertEquals(vodPolicy.targetBufferBytes, loadControl.currentPolicy().targetBufferBytes)

        // H45: On devices with < 96 MiB VOD target budget (e.g., 2 GiB = 64 MiB, or STANDARD 72 MiB cap),
        // VOD high-bitrate policy disables 15s back buffer and uses the 500ms readiness floor so playback
        // isn't starved by back-buffer retention.
        val lowRamVod = DynamicAdaptiveLoadControl.computeVodHighBitratePolicy(2L * 1024L * 1024L * 1024L)
        assertEquals(DynamicAdaptiveLoadControl.VOD_RING_BUFFER_LOW_RAM_BYTES, lowRamVod.targetBufferBytes)
        assertEquals(0L, lowRamVod.backBufferDurationUs)
        assertFalse(lowRamVod.retainBackBufferFromKeyframe)
        val cappedStdVod = DynamicAdaptiveLoadControl.computeVodHighBitratePolicy(
            totalMemBytes = 4L * 1024L * 1024L * 1024L,
            forwardCapBytes = 40 * 1024 * 1024,
            backCapBytes = 32 * 1024 * 1024,
        )
        assertEquals(72 * 1024 * 1024, cappedStdVod.targetBufferBytes)
        assertEquals(0L, cappedStdVod.backBufferDurationUs)
        assertFalse(cappedStdVod.retainBackBufferFromKeyframe)
        assertEquals(500_000L, DynamicAdaptiveLoadControl.VOD_READINESS_FLOOR_US)
        assertEquals(0L, vodPolicy.backBufferDurationUs)
    }

    private fun playbackPolicy(
        profile: LiveBufferProfile = LiveBufferProfile.NORMAL,
        live: Boolean = true,
        grid: Boolean = false,
        progressiveTs: Boolean = true,
    ) = DynamicAdaptiveLoadControl.computePolicy(
        isMultiView = grid,
        multiViewTileCount = if (grid) 4 else 1,
        isLiveContent = live,
        liveBufferProfile = profile,
        effectiveLiveBackBufferMs = 0,
        forwardCapBytes = 40 * 1024 * 1024,
        backCapBytes = 32 * 1024 * 1024,
        isProgressiveTsLive = progressiveTs,
    )

    @Test
    fun progressiveUhdWaitsForStartupAndRebufferReserveWithinExistingCaps() {
        assertTrue(DynamicAdaptiveLoadControl.isUhdVideo(C.TRACK_TYPE_VIDEO, 3840, 1600))
        assertTrue(DynamicAdaptiveLoadControl.isUhdVideo(C.TRACK_TYPE_VIDEO, 2880, 2160))
        assertFalse(DynamicAdaptiveLoadControl.isUhdVideo(C.TRACK_TYPE_VIDEO, 1920, 1080))
        assertFalse(DynamicAdaptiveLoadControl.isUhdVideo(C.TRACK_TYPE_VIDEO, -1, -1))
        assertFalse(DynamicAdaptiveLoadControl.isUhdVideo(C.TRACK_TYPE_IMAGE, 3840, 2160))
        for ((profile, startUs) in listOf(
            LiveBufferProfile.NORMAL to 3_000_000L,
            LiveBufferProfile.LARGE to 4_000_000L,
            LiveBufferProfile.EXTRA_LARGE to 5_000_000L,
        )) {
            val policy = playbackPolicy(profile)
            val base = playbackPolicy(profile, progressiveTs = false)
            assertEquals(base.targetBufferBytes, policy.targetBufferBytes)
            assertEquals(base.maxBufferUs, policy.maxBufferUs)
            assertEquals(base.minBufferUs, policy.loadingMinimumUs(uhd = false))
            val rebufferUs = startUs + 1_500_000L
            assertTrue(policy.loadingMinimumUs(uhd = true) in rebufferUs..base.maxBufferUs)
            assertFalse(policy.canStartPlayback(true, false, startUs - 1, C.TIME_UNSET, false))
            assertTrue(policy.canStartPlayback(true, false, startUs, C.TIME_UNSET, false))
            assertFalse(policy.canStartPlayback(true, true, rebufferUs - 1, C.TIME_UNSET, false))
            assertTrue(policy.canStartPlayback(true, true, rebufferUs, C.TIME_UNSET, false))
            assertTrue(policy.canStartPlayback(false, false, policy.bufferForPlaybackUs, C.TIME_UNSET, false))
            val hdRebufferUs = policy.bufferForPlaybackAfterRebufferUs
            assertTrue(policy.canStartPlayback(false, true, hdRebufferUs, C.TIME_UNSET, false))
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun progressiveUhdReserveExcludesFastZapGridVodOtherProtocolsAndTrimmedPolicies() {
        val normal = playbackPolicy()
        fun trimmed(level: Int) = DynamicAdaptiveLoadControl.computeMemoryPressurePolicy(normal, level)
        assertEquals(450_000L, normal.bufferForPlaybackUs)
        for (policy in listOf(
            playbackPolicy(LiveBufferProfile.FAST_ZAP),
            playbackPolicy(grid = true),
            playbackPolicy(live = false),
            playbackPolicy(progressiveTs = false),
            trimmed(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
            trimmed(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW),
            trimmed(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )) {
            assertEquals(policy.minBufferUs, policy.loadingMinimumUs(uhd = true))
            assertTrue(policy.canStartPlayback(true, false, policy.bufferForPlaybackUs, C.TIME_UNSET, false))
            val rebufferUs = policy.bufferForPlaybackAfterRebufferUs
            assertTrue(policy.canStartPlayback(true, true, rebufferUs, C.TIME_UNSET, false))
        }
    }

    @Test
    fun progressiveUhdHonorsLiveOffsetAndFullAllocatorEscape() {
        val policy = playbackPolicy()
        assertFalse(policy.canStartPlayback(true, false, 999_999L, 2_000_000L, false))
        assertTrue(policy.canStartPlayback(true, false, 1_000_000L, 2_000_000L, false))
        assertFalse(policy.canStartPlayback(true, true, 0L, C.TIME_UNSET, true))
        assertFalse(policy.canStartPlayback(true, true, 400_000L, C.TIME_UNSET, false))
        assertTrue(policy.canStartPlayback(true, true, 400_000L, C.TIME_UNSET, true))
        val vod = playbackPolicy(live = false)
        assertFalse(vod.canStartPlayback(true, true, 499_999L, C.TIME_UNSET, true))
        assertTrue(vod.canStartPlayback(true, true, 500_000L, C.TIME_UNSET, true))
    }

    @Test
    fun progressiveUhdStartupWaitExpiresOnlyTheExtraReserve() {
        for ((profile, deadlineMs) in listOf(
            LiveBufferProfile.NORMAL to 3_000L,
            LiveBufferProfile.LARGE to 4_000L,
            LiveBufferProfile.EXTRA_LARGE to 5_000L,
        )) {
            val policy = playbackPolicy(profile)
            val floorUs = policy.bufferForPlaybackUs
            val reserveUs = deadlineMs * 1_000L
            fun tune(bufferedUs: Long, waitedMs: Long) =
                policy.canStartPlayback(true, false, bufferedUs, C.TIME_UNSET, false, waitedMs)

            assertTrue(tune(reserveUs, 100L))
            assertFalse(tune(reserveUs - 1L, deadlineMs - 1L))
            assertTrue(tune(floorUs, deadlineMs))
            assertFalse(tune(floorUs - 1L, deadlineMs * 3L))
            assertFalse(tune(0L, deadlineMs * 3L))
            assertFalse(policy.canStartPlayback(false, false, floorUs - 1L, C.TIME_UNSET, false, deadlineMs))
            assertFalse(policy.canStartPlayback(true, true, reserveUs, C.TIME_UNSET, false, deadlineMs))
        }
        val fast = playbackPolicy(LiveBufferProfile.FAST_ZAP)
        assertTrue(fast.canStartPlayback(true, false, 400_000L, C.TIME_UNSET, false))
        assertFalse(fast.canStartPlayback(true, false, 399_999L, C.TIME_UNSET, false, 9_000L))
    }

    @Test
    fun progressiveUhdRebufferWaitExpiresOnlyTheExtraReserve() {
        for ((profile, deadlineMs) in listOf(
            LiveBufferProfile.NORMAL to 4_500L,
            LiveBufferProfile.LARGE to 5_500L,
            LiveBufferProfile.EXTRA_LARGE to 6_500L,
        )) {
            val policy = playbackPolicy(profile)
            val floorUs = profile.rebufferMs * 1_000L
            val reserveUs = deadlineMs * 1_000L
            fun resume(bufferedUs: Long, waitedMs: Long) =
                policy.canStartPlayback(true, true, bufferedUs, C.TIME_UNSET, false, waitedMs)

            assertTrue(resume(reserveUs, 100L))
            assertFalse(resume(floorUs, deadlineMs - 1L))
            assertTrue(resume(floorUs, deadlineMs))
            assertFalse(resume(floorUs - 1L, deadlineMs * 3L))
            assertFalse(resume(0L, deadlineMs * 3L))
            assertTrue(policy.canStartPlayback(true, true, 300_000L, C.TIME_UNSET, true, 1L))
            assertTrue(policy.canStartPlayback(false, true, floorUs, C.TIME_UNSET, false, 1L))
        }
    }

    @Test
    fun progressiveUhdTuneRestartsOnVideoChangeAndNeverSpendsTheRecoveryWait() {
        val wait = DynamicAdaptiveLoadControl.UhdReserveState()
        val period = MediaSource.MediaPeriodId("live")
        val first = Format.Builder().setId("a").setWidth(3840).setHeight(2160).build()
        val second = first.buildUpon().setId("b").build()
        fun elapsed(nowMs: Long, rebuffering: Boolean = false) =
            wait.elapsedMs(nowMs, period, 0L, rebuffering, C.TIME_UNSET)

        wait.selectedFormat = first
        assertEquals(0L, elapsed(9_000L))
        wait.selectedFormat = first
        assertEquals(3_000L, elapsed(12_000L))
        assertEquals(0L, elapsed(12_100L, rebuffering = true))
        assertEquals(4_500L, elapsed(16_600L, rebuffering = true))
        assertEquals(0L, elapsed(16_700L))
        wait.selectedFormat = second
        assertEquals(0L, elapsed(17_000L))
        wait.selectedFormat = null
        wait.selectedFormat = second
        assertEquals(0L, elapsed(18_000L))
    }

    @Test
    fun progressiveUhdRebufferWaitRestartsOnResumeSeekAndNewEpisode() {
        val wait = DynamicAdaptiveLoadControl.UhdReserveState()
        val period = MediaSource.MediaPeriodId("first")
        // The first decision may arrive well after the player first entered buffering.
        assertEquals(0L, wait.elapsedMs(9_000L, period, 120_000L, true, 1_000L))
        assertEquals(4_500L, wait.elapsedMs(13_500L, MediaSource.MediaPeriodId("first"), 120_000L, true, 1_000L))
        wait.reset()
        assertEquals(0L, wait.elapsedMs(14_000L, period, 120_000L, true, 1_000L))
        assertEquals(0L, wait.elapsedMs(15_000L, period, 120_000L, true, 14_999L))
        assertEquals(0L, wait.elapsedMs(16_000L, period, 200_000L, true, 14_999L))
        assertEquals(0L, wait.elapsedMs(17_000L, MediaSource.MediaPeriodId("second"), 200_000L, true, 14_999L))
    }

    @Test
    fun audioSinkFailureDetectionIncludesAudioSinkWriteAndConfigExceptions() {
        val writeEx = AudioSink.WriteException(AudioTrack.ERROR_DEAD_OBJECT, Format.Builder().build(), true)
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(writeEx))
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(IllegalStateException("sink wrapper", writeEx)))
        val initEx = AudioSink.InitializationException("init failed", 0, Format.Builder().build(), true, null)
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(initEx))
        assertFalse(DialbirdAudioCapabilities.isAudioSinkFailure(IllegalStateException("generic failure")))
    }
}
