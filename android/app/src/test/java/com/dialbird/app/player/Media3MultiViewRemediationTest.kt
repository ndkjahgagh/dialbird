package com.dialbird.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.needsPreAttachOverlay
import com.dialbird.app.ui.tileCompositionOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regression tests for verified Android/Google TV Media3 & Multi-View remediation:
 * `V-NEW-1`, `V-NEW-2`, `V-NEW-3`, `P0-07`, `P0-08`, `P0-09`, `PL-P1-00a/b/d`, `PL-P1-4`, `PL-P1-12`, `PL-P2-3`.
 */
class Media3MultiViewRemediationTest {
    @Test
    fun onlyExtraSecondaryTilesOnConstrainedDevicesPreferSmallerAdaptiveVariants() {
        for (tier in DeviceMemoryTier.values()) {
            assertEquals(tier, tileScalingTier(tier, true, 2, false))
            assertEquals(tier, tileScalingTier(tier, false, 4, false))
            assertEquals(tier, tileScalingTier(tier, true, 4, true))
            for (count in 3..4) {
                val smaller = tileScalingTier(tier, true, count, false)
                val cap = MultiViewBudgetPolicy.computeTileVideoCap("2x2", 1, 0, count, smaller)
                assertEquals(MultiViewTileVideoCap(960, 540, 30, 2_500_000), cap)
                val off = MultiViewBudgetPolicy.computeTileVideoCap("2x2", 1, 0, count, smaller, false)
                assertEquals(Int.MAX_VALUE, off.maxHeight)
            }
        }
    }

    private data class Sample(
        val timeUs: Long,
        val flags: Int,
        val size: Int,
        val offset: Int,
        val crypto: TrackOutput.CryptoData? = null,
    )

    private class RecordingOutput(mime: String = MimeTypes.VIDEO_H264) :
        ForwardingTrackOutput(DiscardingTrackOutput()) {
        val samples = mutableListOf<Sample>()
        val reader = AvcAccessUnitOutput(this).apply {
            format(Format.Builder().setSampleMimeType(mime).build())
        }

        fun push(bytes: ByteArray) {
            // PES data commonly starts partway into a packet and ends before the backing array does.
            val packet = ParsableByteArray(byteArrayOf(0x55) + bytes + byteArrayOf(0x55))
            packet.position = 1
            reader.sampleData(packet, bytes.size)
            assertEquals(1 + bytes.size, packet.position)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples += Sample(timeUs, flags, size, offset, cryptoData)
        }
    }

    private val aud = byteArrayOf(0, 0, 1, 9, 0x10)
    private val idr = byteArrayOf(0, 0, 1, 0x65, 0x42, 0x21)
    private val slice = byteArrayOf(0, 0, 1, 0x41, 0x35)

    @Test
    fun avcCoalescesSplitAudAndHeadersWithThePictureKeepingItsTimestampFlagsAndOffset() {
        val spsPpsSei = byteArrayOf(0, 0, 1, 0x67, 0x64, 0, 0, 1, 0x68, 0x11, 0, 0, 1, 6, 5)
        for (headers in listOf(aud, aud + spsPpsSei)) {
            val bytes = headers + idr + aud
            for (split in 1 until bytes.size) {
                val sink = RecordingOutput()
                sink.push(bytes.copyOfRange(0, split))
                sink.push(bytes.copyOfRange(split, bytes.size))
                sink.reader.sampleMetadata(10L, 0, headers.size, idr.size + aud.size, null)
                assertTrue("Unexpected header sample at split $split", sink.samples.isEmpty())
                sink.reader.sampleMetadata(20L, C.BUFFER_FLAG_KEY_FRAME, idr.size, aud.size, null)
                assertEquals(
                    "Split $split of ${bytes.size}",
                    listOf(Sample(20L, C.BUFFER_FLAG_KEY_FRAME, headers.size + idr.size, aud.size)),
                    sink.samples,
                )
            }
        }
    }

    @Test
    fun avcStartCodeAtSliceOffsetIgnoresZeroByteBeforeFrom() {
        // AND-MEDIUM-8: Preceding TS/PES header byte at data[from - 1] == 0x00 must NEVER be treated
        // as part of a 4-byte Annex-B start code when the NAL unit starts right at `from`.
        val sink = RecordingOutput()
        val payload = aud + idr + aud
        val packet = ParsableByteArray(byteArrayOf(0x00, 0x00) + payload + byteArrayOf(0x00))
        packet.position = 2
        sink.reader.sampleData(packet, payload.size)
        assertEquals(2 + payload.size, packet.position)

        sink.reader.sampleMetadata(10L, 0, aud.size, idr.size + aud.size, null)
        assertTrue("Leading AUD must be held for coalescing even when data[from - 1] == 0x00", sink.samples.isEmpty())
        sink.reader.sampleMetadata(20L, C.BUFFER_FLAG_KEY_FRAME, idr.size, aud.size, null)
        assertEquals(
            listOf(Sample(20L, C.BUFFER_FLAG_KEY_FRAME, aud.size + idr.size, aud.size)),
            sink.samples,
        )
    }

    @Test
    fun avcFourBytePrefixesIncludeTheLeadingZeroOnce() {
        val delimiter = byteArrayOf(0) + aud
        val picture = byteArrayOf(0) + slice
        for (split in listOf(false, true)) {
            val sink = RecordingOutput()
            if (split) {
                // A split prefix can leave the leading zero with the preceding sample.
                sink.push(delimiter + byteArrayOf(0, 0))
                sink.push(picture.copyOfRange(2, picture.size))
            } else {
                sink.push(delimiter + picture)
            }
            val pictureSize = if (split) picture.size - 1 else picture.size
            val total = delimiter.size + picture.size
            sink.reader.sampleMetadata(10L, 0, total - pictureSize, pictureSize, null)
            sink.reader.sampleMetadata(10L, 0, pictureSize, 0, null)
            assertEquals(listOf(Sample(10L, 0, total, 0)), sink.samples)
        }
    }

    @Test
    fun avcJoinsSeparatelyFlaggedHeadersAndFillerEvenWithoutADelimiter() {
        val filler = byteArrayOf(0, 0, 1, 12, 0x80.toByte())
        val sps = byteArrayOf(0, 0, 1, 0x67, 0x64)
        val sink = RecordingOutput()
        sink.push(filler + sps + idr)
        sink.reader.sampleMetadata(8L, 0, filler.size, sps.size + idr.size, null)
        sink.reader.sampleMetadata(9L, 0, sps.size, idr.size, null)
        sink.reader.sampleMetadata(10L, C.BUFFER_FLAG_KEY_FRAME, idr.size, 0, null)
        assertEquals(listOf(Sample(10L, C.BUFFER_FLAG_KEY_FRAME, filler.size + sps.size + idr.size, 0)), sink.samples)
    }

    @Test
    fun avcNeverDeduplicatesEqualTimestampPicturesWithoutAudOrUnknownHeaders() {
        val unknown = aud + byteArrayOf(0, 0, 1, 0x1e, 0x33)
        for (first in listOf(slice, unknown, aud + slice)) {
            val sink = RecordingOutput()
            sink.push(first + idr)
            sink.reader.sampleMetadata(10L, 0, first.size, idr.size, null)
            sink.reader.sampleMetadata(10L, C.BUFFER_FLAG_KEY_FRAME, idr.size, 0, null)
            assertEquals(
                listOf(Sample(10L, 0, first.size, idr.size), Sample(10L, C.BUFFER_FLAG_KEY_FRAME, idr.size, 0)),
                sink.samples,
            )
        }
    }

    @Test
    fun encryptedAndNonAvcSamplesPassThroughUnchanged() {
        val encrypted = TrackOutput.CryptoData(C.CRYPTO_MODE_AES_CTR, ByteArray(16), 0, 0)
        val cases = listOf(
            Triple(MimeTypes.VIDEO_H264, 0, encrypted),
            Triple(MimeTypes.VIDEO_H264, C.BUFFER_FLAG_ENCRYPTED, null),
            Triple(MimeTypes.VIDEO_H265, 0, null),
        )
        for ((mime, flags, crypto) in cases) {
            val sink = RecordingOutput(mime)
            sink.push(aud + slice)
            sink.reader.sampleMetadata(10L, flags, aud.size, slice.size, crypto)
            sink.reader.sampleMetadata(10L, flags, slice.size, 0, crypto)
            assertEquals(
                listOf(Sample(10L, flags, aud.size, slice.size, crypto), Sample(10L, flags, slice.size, 0, crypto)),
                sink.samples,
            )
        }
    }

    @Test
    fun avcSeekClearsPendingHeadersAndRestartsDetection() {
        val sink = RecordingOutput()
        sink.push(aud + slice)
        sink.reader.sampleMetadata(10L, 0, aud.size, slice.size, null)
        sink.reader.reset()
        sink.push(ByteArray(aud.size) + slice)
        sink.reader.sampleMetadata(20L, 0, slice.size, 0, null)
        sink.push(aud + slice)
        sink.reader.sampleMetadata(30L, 0, aud.size, slice.size, null)
        sink.reader.sampleMetadata(30L, 0, slice.size, 0, null)
        assertEquals(listOf(Sample(20L, 0, slice.size, 0), Sample(30L, 0, aud.size + slice.size, 0)), sink.samples)
    }

    @Test
    fun avcNeverExtendsAnOverlappingOrDiscontinuousPicture() {
        for (size in listOf(slice.size + 1, slice.size - 1)) {
            val sink = RecordingOutput()
            sink.push(aud + slice)
            sink.reader.sampleMetadata(10L, 0, aud.size, slice.size, null)
            sink.reader.sampleMetadata(20L, 0, size, 0, null)
            assertEquals(Sample(20L, 0, size, 0), sink.samples.last())
        }
    }

    @Test
    fun shareOnlySmallClearAvcTilesOnConstrainedMtk() {
        fun share(grid: Boolean = true, low: Boolean = true, secure: Boolean = false,
                  mime: String = "video/avc", width: Int = 1280, height: Int = 720,
                  name: String? = "c2.mtk.avc.decoder") =
            MultiViewAvcBudget.eligible(grid, low, secure, mime, width, height, name)
        assertTrue(share())
        assertTrue(share(width = 720, height = 576))
        assertFalse(share(secure = true))
        assertFalse(share(grid = false))
        assertFalse(share(low = false))
        assertFalse(share(width = 1920, height = 1080))
        assertFalse(share(height = -1))
        assertFalse(share(mime = "video/hevc"))
        assertFalse(share(name = "c2.android.avc.decoder"))
        assertFalse(share(name = null))
    }

    @Test
    fun tclG17RejectsOnlyUhdHevcInMultiviewBeforeCodecCreation() {
        fun blocked(
            width: Int = 3840, height: Int = 2160, mime: String = MimeTypes.VIDEO_H265,
            grid: Boolean = true, maker: String = "TCL", device: String = "G17",
        ): Boolean {
            val fmt = Format.Builder().setSampleMimeType(mime).setWidth(width).setHeight(height).build()
            return DialbirdRenderersFactory.isUnsafeGridFormat(grid, fmt, maker, device)
        }
        assertTrue(blocked())
        assertTrue(blocked(4096, 1716, maker = "tcl"))
        assertTrue(blocked(-1, 2160))
        assertFalse(blocked(1920, 1080))
        assertFalse(blocked(-1, -1))
        assertFalse(blocked(grid = false))
        assertFalse(blocked(device = "G18"))
        assertFalse(blocked(maker = "Amazon", device = "AFTGAZL"))
        assertFalse(blocked(mime = MimeTypes.VIDEO_H264))
    }

    @Test
    fun neverPreferSoftwareForHighRateAndUnclassified720p() {
        fun allow(fps: Float, width: Int = 1280, height: Int = 720, level: Int? = null) =
            MultiViewAvcBudget.load(width, height, fps) { level } != MultiViewAvcBudget.Load.HEAVY
        val l31 = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel31
        val l32 = android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel32
        assertTrue(allow(29.97f))
        assertTrue(allow(30f))
        assertFalse(allow(59.94f, level = l31))
        assertFalse(allow(50f, 854, 480))
        assertTrue(allow(-1f, 854, 480))
        assertFalse(allow(-1f))
        assertFalse(allow(-1f, level = l32))
        assertTrue(allow(-1f, level = l31))
        assertFalse(allow(-1f, 960, 720, l31))
        assertFalse(allow(-1f, level = 0))
    }

    @Test
    fun multiViewAllowsPlatformSoftwareAvcOnlyForClearStreamsWithoutRealHardware() {
        val pie = "OMX.google.h264.decoder"
        val emulator = "c2.goldfish.h264.decoder"
        val software = "c2.android.avc.decoder"
        val real = "c2.vendor.avc.decoder"
        fun select(vararg names: String, allow: Boolean = true) =
            DialbirdRenderersFactory.multiViewVideoDecoders(
                names.toList(), allow, name = { it }, isSoftware = { it == software || it == pie },
            )
        assertEquals(listOf(software, emulator), select(emulator, software))
        assertEquals(listOf(emulator), select(emulator, software, allow = false))
        assertEquals(listOf(emulator), select(emulator))
        assertEquals(listOf(real), select(software, real))
        assertEquals(listOf(real, emulator), select(real, emulator, software))
        assertEquals(listOf(software), select(software))
        assertEquals(listOf(pie), select(pie))
        assertEquals(listOf(real), select(pie, real))
        assertTrue(select(software, allow = false).isEmpty())
        assertTrue(select(pie, allow = false).isEmpty())
        assertTrue(select().isEmpty())
    }

    // -------------------------------------------------------------------------
    // V-NEW-1: AndroidDualPlaybackEngine forwards Multi-View onStreamEnded
    // -------------------------------------------------------------------------

    private class FakeChildEngine(private val backend: String) : PlaybackEngine {
        val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        val listeners = mutableListOf<PlaybackEngineListener>()

        fun emitStreamEnded(slotId: Int) {
            listeners.forEach { it.onStreamEnded(slotId) }
        }

        override fun addListener(listener: PlaybackEngineListener) {
            listeners += listener
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners -= listener
        }

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                _slots.value = _slots.value + (
                    slotId to PlayerSlotState(
                        slotId = slotId,
                        channelId = config.channelId,
                        isLive = config.isLive,
                        isMultiView = config.isMultiView,
                        status = SlotPlaybackStatus.READY,
                        activeEngineBackend = backend,
                    )
                )
            }

            override fun play() = Unit
            override fun pause() = Unit
            override fun setPlayWhenReady(playWhenReady: Boolean) = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun stop(clearItems: Boolean) = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun setAudioGainPercent(percent: Int) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = null
            override fun durationMs(): Long? = null
            override fun bufferedPositionMs(): Long = 0L
            override fun currentLiveOffsetMs(): Long? = null
            override fun liveBehindOffsetMs(): Long = 0L
            override fun jumpToLiveEdge(): Boolean = true
            override fun resetRetryFlags() = Unit
            override fun markFormatFlipAttempted() = Unit
            override fun markAudioExtensionRetryAttempted() = Unit
            override fun markCodecRetryAttempted() = Unit
            override fun markJellyfinTranscodeFallbackAttempted() = Unit
            override fun ownsCapacityLease(): Boolean = false
        }

        override fun hasSlot(slotId: Int): Boolean = slotId in _slots.value
        override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? = null
        override fun hasActivePlayback(): Boolean = _slots.value.isNotEmpty()
        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun supportsSoftwareVideoOrAudioDecoding(): Boolean = true
        override fun supportsJellyfinFfmpegAudio(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun setBackgroundAudioOnly(enabled: Boolean) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun updateAudioSyncOffsetMs(offsetMs: Int) = Unit
        override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) = Unit
        override fun releaseSlot(slotId: Int) {
            _slots.value = _slots.value - slotId
        }
        override fun releaseAll() {
            _slots.value = emptyMap()
        }
    }

    @Test
    fun vNew1_dualPlaybackEngineForwardsDirectPoolMultiViewOnStreamEnded() = runBlocking {
        val media3 = FakeChildEngine("Media3")
        val mpv = FakeChildEngine(AndroidMpvPlaybackEngine.BACKEND_NAME)
        val dual = AndroidDualPlaybackEngine(media3, mpv, mainImmediate = Dispatchers.Unconfined)
        val endedSlots = mutableListOf<Int>()
        dual.addListener(object : PlaybackEngineListener {
            override fun onStreamEnded(slotId: Int) {
                endedSlots += slotId
            }
        })
        try {
            // Simulate direct-pool Multi-View allocation (bypasses DualSlotHandle.open so activeSlotEngines[2] == null).
            media3._slots.value = mapOf(
                2 to PlayerSlotState(
                    slotId = 2,
                    channelId = "espn-hd",
                    isLive = true,
                    isMultiView = true,
                    status = SlotPlaybackStatus.ENDED,
                    activeEngineBackend = "Media3",
                ),
            )
            media3.emitStreamEnded(2)
            assertEquals(listOf(2), endedSlots)

            // Non-Multi-View unowned Media3 slot must NOT forward spurious onStreamEnded.
            media3._slots.value = media3._slots.value + (
                0 to PlayerSlotState(
                    slotId = 0,
                    channelId = "single",
                    isLive = true,
                    isMultiView = false,
                    status = SlotPlaybackStatus.ENDED,
                    activeEngineBackend = "Media3",
                )
            )
            media3.emitStreamEnded(0)
            assertEquals(listOf(2), endedSlots)

            // MPV emitting onStreamEnded for a Media3 Multi-View tile must NOT forward.
            mpv.emitStreamEnded(2)
            assertEquals(listOf(2), endedSlots)
        } finally {
            dual.detach()
        }
    }

    // -------------------------------------------------------------------------
    // P0-07 + V-NEW-2 + PL-P1-12: Multi-View LPCM, allowTimeStretch, StallDetector
    // -------------------------------------------------------------------------

    @Test
    fun p0_07_multiViewUnambiguouslyForcesLpcmAndAutoPassthroughDisablesTimeStretch() {
        val passthroughConfig = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.AUTO,
            plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3, PlexAudioPassthroughCodec.EAC3),
        )
        val mvPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = passthroughConfig,
            isMultiView = true,
            preferExtensionAudio = false,
            supportsJellyfinFfmpegAudio = true,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
            skipDownmixForSpatializer = false,
        )
        assertTrue(mvPlan.forcePcmOutput)
        assertTrue(mvPlan.forceLocalPcmForCapabilities)
        assertFalse(mvPlan.bitstreamPassthroughActive)
        assertTrue(mvPlan.preferFfmpegAudio)
        assertTrue(mvPlan.allowTimeStretch)

        // Single-view AUTO with HDMI passthrough MUST disable time stretching (PL-P1-12).
        val singleAutoPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = passthroughConfig,
            isMultiView = false,
            preferExtensionAudio = false,
            supportsJellyfinFfmpegAudio = true,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
            skipDownmixForSpatializer = false,
        )
        assertTrue(singleAutoPlan.bitstreamPassthroughActive)
        assertFalse(singleAutoPlan.allowTimeStretch)
        assertFalse(singleAutoPlan.forcePcmOutput)
    }

    @Test
    fun vNew2_audioTrackStallDetectorPreservesEscalationAcrossRecreationAndResetsAfterSustainedAdvance() {
        val detector = AudioTrackStallDetector(
            stallThresholdMs = 1_500L,
            sustainedAdvanceResetMs = 2_000L,
        )
        // Batched ~213 ms AC-3 HAL intervals under full-buffer backpressure never trip recovery.
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, true, true, 0L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, true, true, 214L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(100, true, true, 1_500L))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, detector.observe(100, true, true, 1_501L))

        // Recreation in audioTrackProvider preserves flushAttemptedForCurrentStall.
        detector.onAudioTrackRecreated()
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(0, true, true, 1_600L))
        assertEquals(AudioTrackStallDetector.Action.RECREATE_OR_LPCM_FALLBACK, detector.observe(0, true, true, 3_150L))

        // Brief head advance (< 2s) does NOT clear escalation; sustained head advance (> 2s) DOES.
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(10, true, false, 3_200L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(20, true, false, 4_000L))
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(30, true, false, 5_300L))
        // Now after >2s of steady advance, a new stall starts back at FLUSH_REPRIME.
        assertEquals(AudioTrackStallDetector.Action.NONE, detector.observe(30, true, true, 5_400L))
        assertEquals(AudioTrackStallDetector.Action.FLUSH_REPRIME, detector.observe(30, true, true, 6_950L))
    }

    // -------------------------------------------------------------------------
    // P0-08 + V-NEW-3: TV PiP Z-order, structuralSignature tile-count invariance, in-place LoadControl
    // -------------------------------------------------------------------------

    @Test
    fun pipReusesTheSurfaceWhenItsLayerCanChangeAfterAttachment() {
        assertTrue(needsPreAttachOverlay(isOverlaySurface = true, sdk = 35))
        assertFalse(needsPreAttachOverlay(isOverlaySurface = false, sdk = 35))
        assertFalse(needsPreAttachOverlay(isOverlaySurface = true, sdk = 36))
        assertFalse(needsPreAttachOverlay(isOverlaySurface = false, sdk = 36))
        val main = tileCompositionOrder(isOverlaySurface = false)
        val inset = tileCompositionOrder(isOverlaySurface = true)
        assertTrue(main < inset && inset < 0)
    }

    @Test
    fun p0_08_and_vNew3_structuralSignatureIgnoresTileCountAndLoadControlUpdatesInPlace() {

        val cfg4 = PlayerEngineConfig(multiViewTileCount = 4)
        val cfg2 = PlayerEngineConfig(multiViewTileCount = 2)
        val sig4 = IptvPlayerPool.computeSlotStructuralSignature(
            isMultiView = true,
            preferExtensionAudio = false,
            effectiveExtAudio = true,
            enableMediaSession = false,
            config = cfg4,
            poolDownmix = false,
            skipDownmixForSpatializer = false,
            forceLocalPcmForDsp = false,
            btActive = false,
            bitstreamForceFailed = false,
            effectiveDoviMode = DoviProfile7Mode.CONVERT_TO_8_1,
            stripHdr10Plus = false,
            useLibass = false,
            effectiveTunneling = false,
            latestAudioCapabilitiesSig = 7,
            backBufferDurationUs = 0L,
            retainBackBufferFromKeyframe = false,
        )
        val sig2 = IptvPlayerPool.computeSlotStructuralSignature(
            isMultiView = true,
            preferExtensionAudio = false,
            effectiveExtAudio = true,
            enableMediaSession = false,
            config = cfg2,
            poolDownmix = false,
            skipDownmixForSpatializer = false,
            forceLocalPcmForDsp = false,
            btActive = false,
            bitstreamForceFailed = false,
            effectiveDoviMode = DoviProfile7Mode.CONVERT_TO_8_1,
            stripHdr10Plus = false,
            useLibass = false,
            effectiveTunneling = false,
            latestAudioCapabilitiesSig = 7,
            backBufferDurationUs = 0L,
            retainBackBufferFromKeyframe = false,
        )
        assertEquals("1+3 -> PiP tile count change must not alter structuralSignature", sig4, sig2)

        val policy4 = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = true,
            multiViewTileCount = 4,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 64 * 1024 * 1024,
            backCapBytes = 16 * 1024 * 1024,
        )
        val policy2 = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = true,
            multiViewTileCount = 2,
            isLiveContent = true,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 64 * 1024 * 1024,
            backCapBytes = 16 * 1024 * 1024,
        )
        val lc = DynamicAdaptiveLoadControl(policy4)
        assertEquals(6 * 1024 * 1024, lc.currentPolicy().targetBufferBytes)
        lc.updatePolicy(policy2)
        assertEquals(10 * 1024 * 1024, lc.currentPolicy().targetBufferBytes)
    }

    // -------------------------------------------------------------------------
    // P0-09: MT9689 VDEC Priority/OperatingRate, Temporal Decimation, TV Cap
    // -------------------------------------------------------------------------

    @Test
    fun p0_09_multiViewQosPriorityAndSecondaryFrameDecimationProtectHeroTile() {
        val heroQos = DialbirdRenderersFactory.computeMultiViewMediaFormatQos(
            isMultiView = true,
            isPrimaryOrFocused = true,
            isConstrainedSoc = true,
        )
        assertEquals(0, heroQos?.priority)
        assertNull(heroQos?.operatingRateFps)

        val secondaryConstrainedQos = DialbirdRenderersFactory.computeMultiViewMediaFormatQos(
            isMultiView = true,
            isPrimaryOrFocused = false,
            isConstrainedSoc = true,
        )
        assertEquals(1, secondaryConstrainedQos?.priority)
        assertEquals(24f, secondaryConstrainedQos?.operatingRateFps)

        val secondaryDefaultQos = DialbirdRenderersFactory.computeMultiViewMediaFormatQos(
            isMultiView = true,
            isPrimaryOrFocused = false,
            isConstrainedSoc = false,
        )
        assertEquals(1, secondaryDefaultQos?.priority)
        assertEquals(30f, secondaryDefaultQos?.operatingRateFps)

        val decimator = SecondaryTileFrameDecimator()
        // Never skip first frame or hero frames or <=30 fps streams.
        assertFalse(decimator.shouldSkipOutputFrame(true, false, true, false, false, false, false, 59.94f))
        assertFalse(decimator.shouldSkipOutputFrame(true, true, true, true, true, false, false, 59.94f))
        assertFalse(decimator.shouldSkipOutputFrame(true, false, true, false, true, false, false, 29.97f))

        // Secondary 59.94 fps on constrained SoC skips exact alternating odd frames (2:1 temporal decimation).
        val decisions = (0 until 6).map {
            decimator.shouldSkipOutputFrame(
                isMultiView = true,
                isPrimaryOrFocused = false,
                isConstrainedSoc = true,
                forceDecimation = false,
                firstFrameRendered = true,
                isDecodeOnlyBuffer = false,
                isLastBuffer = false,
                effectiveFps = 59.94f,
            ).also { decimator.onOutputConsumed() }
        }
        assertEquals(listOf(false, true, false, true, false, true), decisions)

        assertTrue(isSingleVdecTvCodecList(listOf("c2.mtk.avc.decoder"), totalGiB = 2.29, isTv = true))
        assertFalse(isSingleVdecTvCodecList(listOf("c2.qti.avc.decoder"), totalGiB = 4.0, isTv = true))
        assertFalse(isSingleVdecTvCodecList(listOf("c2.mtk.avc.decoder"), totalGiB = 2.29, isTv = false))
    }

    @Test
    fun unknownRateUsesDistinctOutputTimestampsAndIgnoresRenderedRateFeedback() {
        for (interval in listOf(16_683L, 20_000L, 20_834L)) {
            val cadence = MultiViewOutputCadence()
            val decimator = SecondaryTileFrameDecimator()
            repeat(72) { index ->
                val pts = index * interval
                val renderedFps = if (index < 20) 0f else 25f
                val rate = cadence.sample(pts, renderedFps)
                repeat(4) { assertEquals(rate, cadence.sample(pts, 60f), 0f) }
                assertEquals(index >= 12, rate >= 48f)
                val skip = decimator.shouldSkipOutputFrame(true, false, true, false, true, false, false, rate)
                assertEquals(index > 12 && index % 2 == 1, skip)
                decimator.onOutputConsumed()
            }
        }
    }

    @Test
    fun unknownRateStopsSkippingOnSlowCadenceOrDiscontinuityAndProtectsFocus() {
        for (interval in listOf(33_333L, 40_000L, 41_708L, 1_000_000L, -20_000L)) {
            val cadence = MultiViewOutputCadence()
            val decimator = SecondaryTileFrameDecimator()
            repeat(6) { assertEquals(0f, cadence.sample(it * 20_000L, 50f), 0f) }
            val rate = cadence.sample(120_000L, 50f)
            assertTrue(rate >= 48f)
            assertFalse(decimator.shouldSkipOutputFrame(true, false, true, false, false, false, false, rate))
            decimator.onOutputConsumed()
            assertFalse(decimator.shouldSkipOutputFrame(true, true, true, true, true, false, false, rate))
            decimator.onOutputConsumed()
            repeat(20) {
                assertEquals(0f, cadence.sample(120_000L + (it + 1) * interval, 60f), 0f)
            }
        }
        val cadence = MultiViewOutputCadence()
        repeat(13) { cadence.sample(it * 16_667L, 0f) }
        cadence.reset()
        assertEquals(0f, cadence.sample(13 * 16_667L, 0f), 0f)
        assertEquals(0f, cadence.sample(C.TIME_UNSET, 0f), 0f)
    }

    @Test
    fun earlySecondaryFramesRetainTheirDecisionUntilMedia3ConsumesTheBuffer() {
        val decimator = SecondaryTileFrameDecimator()
        fun shouldSkip() = decimator.shouldSkipOutputFrame(true, false, true, false, true, false, false, 60f)

        repeat(60) { frame ->
            val skip = frame % 2 == 1
            assertEquals("frame $frame", skip, shouldSkip())
            if (!skip) {
                // A false return from super.processOutputBuffer retains the same buffer.
                repeat(4) { assertFalse("retry of frame $frame", shouldSkip()) }
            }
            // Media3 also reports consumed buffers that were intentionally skipped.
            decimator.onOutputConsumed()
        }
    }

    @Test
    fun secondaryResumesWithAKeptFrameAfterFlushOrPromotion() {
        val decimator = SecondaryTileFrameDecimator()
        fun shouldSkip(hero: Boolean = false) =
            decimator.shouldSkipOutputFrame(true, hero, false, true, true, false, false, 50f)

        assertFalse(shouldSkip())
        decimator.onOutputConsumed()
        decimator.reset()
        assertFalse(shouldSkip())
        decimator.onOutputConsumed()
        assertFalse(shouldSkip(hero = true))
        decimator.onOutputConsumed()
        assertFalse(shouldSkip())
        decimator.onOutputConsumed()
        assertTrue(shouldSkip())
    }

    // -------------------------------------------------------------------------
    // PL-P1-00a & PL-P2-3: TextureView timestamp stall + Sustained FPS Collapse
    // -------------------------------------------------------------------------

    @Test
    fun plP1_00a_tileLivenessDetectsFrozenSurfaceTextureAndSustainedFpsCollapse() {
        val liveness = TileLivenessTracker()
        val guard = VideoOutputGuard()

        // Decoder keeps incrementing renderedOutputBufferCount, but SurfaceTexture timestamp is wedged!
        val t0 = liveness.sampleToken(renderedCount = 10L, isTextureView = true, surfaceTextureTimestampNs = 1_000_000L)
        val t1 = liveness.sampleToken(renderedCount = 20L, isTextureView = true, surfaceTextureTimestampNs = 1_000_000L)
        val t2 = liveness.sampleToken(renderedCount = 30L, isTextureView = true, surfaceTextureTimestampNs = 1_000_000L)
        assertEquals(t0, t1)
        assertEquals(t1, t2)
        assertEquals(VideoOutputGuard.Action.NONE, guard.sample(0L, t0, true))
        assertEquals(VideoOutputGuard.Action.RESTART, guard.sample(12_000L, t2, true))

        // When BOTH decoder count and SurfaceTexture timestamp advance, token increments cleanly.
        val t3 = liveness.sampleToken(renderedCount = 40L, isTextureView = true, surfaceTextureTimestampNs = 2_000_000L)
        assertNotEquals(t2, t3)

        // Sustained 5.2 fps collapse on 59.94 fps stream triggers degradation after >= 8s.
        val fpsDetector = SustainedFpsCollapseDetector()
        assertFalse(fpsDetector.sample(0L, 100L, 59.94f, true).isDegradedCollapse)
        val mid = fpsDetector.sample(4_000L, 121L, 59.94f, true)
        assertTrue("Expected measured fps near 5.25, got ${mid.measuredFps}", mid.measuredFps in 4.5f..6.0f)
        assertFalse(mid.isDegradedCollapse)
        val collapsed = fpsDetector.sample(8_200L, 143L, 59.94f, true)
        assertTrue(collapsed.isDegradedCollapse)
        assertTrue("Expected measured fps near 5.2, got ${collapsed.measuredFps}", collapsed.measuredFps in 4.5f..6.0f)
    }

    // -------------------------------------------------------------------------
    // PL-P1-00b & PL-P1-00d: Decoder mode label & MTK/Amlogic SPS/FPS reuse
    // -------------------------------------------------------------------------

    @Test
    fun plP1_00b_decoderModeLabelFlagsHardwareFallbackWhenSoftwareRequested() {
        assertEquals(
            "SW (c2.android.avc.decoder)",
            IptvPlayerPool.formatDecoderModeLabel("c2.android.avc.decoder", VideoDecoderMode.SOFTWARE),
        )
        assertEquals(
            "HW fallback (c2.mtk.avc.decoder; SW requested)",
            IptvPlayerPool.formatDecoderModeLabel("c2.mtk.avc.decoder", VideoDecoderMode.SOFTWARE),
        )
        assertEquals(
            "HW (c2.mtk.avc.decoder)",
            IptvPlayerPool.formatDecoderModeLabel("c2.mtk.avc.decoder", VideoDecoderMode.HARDWARE),
        )
    }

    @Test
    fun plP1_00d_mtkCodecReuseComparesParsedSpsParamsAndBroadcastFpsRatios() {
        // Same H.264 profile (0x64 High) & level (0x28 4.0), differing only in extra SEI / start-code framing.
        val spsAnnexB4 = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0xAC.toByte())
        val spsAnnexB3WithTrailingSei = byteArrayOf(
            0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, 0xAC.toByte(),
            0x00, 0x00, 0x01, 0x06, 0x05, 0x01, 0x00,
        )
        val fmt1 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920)
            .setHeight(1080)
            .setFrameRate(59.94f)
            .setInitializationData(listOf(spsAnnexB4))
            .build()
        val fmt2SameParamsBroadcastRatio = fmt1.buildUpon()
            .setFrameRate(29.97f)
            .setInitializationData(listOf(spsAnnexB3WithTrailingSei))
            .build()
        val fmt3UnsetFps = fmt1.buildUpon()
            .setFrameRate(Format.NO_VALUE.toFloat())
            .build()
        val fmt4DifferentLevel = fmt1.buildUpon()
            .setInitializationData(listOf(byteArrayOf(0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33, 0xAC.toByte())))
            .build()

        // Same SPS profile/level + 59.94 <-> 29.97 broadcast ratio -> REUSE (0 discard reasons).
        assertEquals(
            0,
            IptvPlayerPool.evaluateCodecReuseDiscardReasons("c2.mtk.avc.decoder", fmt1, fmt2SameParamsBroadcastRatio),
        )
        // Unset FPS across HLS discontinuity -> REUSE.
        assertEquals(
            0,
            IptvPlayerPool.evaluateCodecReuseDiscardReasons("c2.amlogic.avc.decoder", fmt1, fmt3UnsetFps),
        )
        // Actual level change (4.0 -> 5.1) -> STILL forces codec re-init.
        val levelChange = IptvPlayerPool.evaluateCodecReuseDiscardReasons("c2.mtk.avc.decoder", fmt1, fmt4DifferentLevel)
        assertTrue((levelChange and DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED) != 0)

        assertFalse(DialbirdMediaSourceFactory.shouldAllowHlsChunklessPreparation(isMultiView = true, hasSeenDiscontinuityStall = false))
        assertFalse(DialbirdMediaSourceFactory.shouldAllowHlsChunklessPreparation(isMultiView = false, hasSeenDiscontinuityStall = true))
        assertTrue(DialbirdMediaSourceFactory.shouldAllowHlsChunklessPreparation(isMultiView = false, hasSeenDiscontinuityStall = false))
    }

    @Test
    fun plP1_4_assOverlayControllerReportsCallbackStateSafelyWithoutNativeSo() {
        val controller = AssOverlayController()
        assertFalse(controller.isDrivenByNativeVideoTimeCallback)
        assertFalse(controller.hasBoundAssHandler)
        controller.release()
        assertFalse(controller.isDrivenByNativeVideoTimeCallback)
    }
}
