package com.dialbird.app.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DecoderReuseEvaluation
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
