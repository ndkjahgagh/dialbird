package com.dialbird.app.player.api

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.recording.ProviderQuota
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakePlaybackEngine : PlaybackEngine {
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    val recordedActions = mutableListOf<String>()

    override fun acquireSlot(slotId: Int): PlayerSlotHandle {
        _slots.update { cur ->
            if (slotId in cur) cur else cur + (slotId to PlayerSlotState(slotId = slotId))
        }
        return object : PlayerSlotHandle {
            private var decoderOverride: VideoDecoderMode? = null
            private var loudness: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF

            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                recordedActions += "open:$slotId:${config.channelId}:${request.url}"
                _slots.update { cur ->
                    cur + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            format = config.forcedFormat,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            cues = listOf(TextCue(text = "Sample Cue")),
                        )
                    )
                }
            }

            override fun play() { recordedActions += "play:$slotId" }
            override fun pause() { recordedActions += "pause:$slotId" }
            override fun seekTo(positionMs: Long) { recordedActions += "seek:$slotId:$positionMs" }
            override fun stop() {
                recordedActions += "stop:$slotId"
                _slots.update { cur ->
                    cur + (slotId to (cur[slotId] ?: PlayerSlotState(slotId)).copy(status = SlotPlaybackStatus.IDLE, isPlaying = false))
                }
            }

            override fun setVolume(volume: Float) { recordedActions += "vol:$slotId:$volume" }
            override fun setPlaybackSpeed(speed: Float) { recordedActions += "speed:$slotId:$speed" }
            override fun setAudioDelayMs(delayMs: Long) { recordedActions += "delay:$slotId:$delayMs" }
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
                loudness = mode
                recordedActions += "loudness:$slotId:${mode.name}"
            }

            override fun selectTrack(type: TrackType, trackId: String?) {
                recordedActions += "track:$slotId:${type.name}:$trackId"
            }

            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
                decoderOverride = mode
                recordedActions += "decoder:$slotId:${mode?.name}"
            }

            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot =
                StreamDiagnosticsSnapshot.EMPTY.copy(
                    videoWidth = 1920,
                    videoHeight = 1080,
                    decoderMode = decoderOverride?.name ?: VideoDecoderMode.HARDWARE.name,
                    isLive = true,
                )
        }
    }

    override fun releaseSlot(slotId: Int) {
        recordedActions += "release:$slotId"
        _slots.update { it - slotId }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = true
    override fun recommendedMaxMultiViewSlots(): Int = 4
}

class CorePlayerApiCommonTest {

    @Test
    fun playbackEngineContractLifecycleAndStateFlowWork() = runBlocking {
        val engine = FakePlaybackEngine()
        assertTrue(engine.supportsSoftwareVideoDecoder())
        assertEquals(4, engine.recommendedMaxMultiViewSlots())

        val handle = engine.acquireSlot(0)
        assertEquals(SlotPlaybackStatus.IDLE, engine.slots.value[0]?.status)

        val request = ResolvedPlaybackRequest(
            url = "https://stream.example/live.m3u8",
            userAgent = "Dialbird/2.5 (Android)",
            quota = ProviderQuota("provider", 2),
        ).materialize()
        handle.open(
            request = request,
            config = SlotPlaybackConfig(
                channelId = "ch_1",
                forcedFormat = StreamFormat.HLS,
                aspectMode = VideoAspectMode.FILL,
                engineConfig = PlayerEngineConfig(
                    liveBufferProfile = LiveBufferProfile.FAST_ZAP,
                    afrMode = AfrMode.ALWAYS_MATCH,
                    audioOutputMode = AudioOutputMode.AUTO,
                    abrPolicy = AbrPolicy.FORCE_MAX,
                ),
            ),
        )
        assertEquals(SlotPlaybackStatus.READY, engine.slots.value[0]?.status)
        assertEquals("Sample Cue", engine.slots.value[0]?.cues?.singleOrNull()?.text)

        handle.setVideoDecoderOverride(VideoDecoderMode.SOFTWARE)
        handle.setLoudnessMode(BroadcastLoudnessMode.SPEECH)
        handle.selectTrack(TrackType.TEXT, "1:0")
        handle.seekTo(12_000L)
        handle.setPlaybackSpeed(1.25f)
        handle.setVolume(0.8f)
        handle.setAudioDelayMs(-100L)
        handle.pause()
        handle.play()

        val snap = handle.snapshotDiagnostics()
        assertEquals(1920, snap.videoWidth)
        assertEquals("SOFTWARE", snap.decoderMode)

        handle.stop()
        assertEquals(SlotPlaybackStatus.IDLE, engine.slots.value[0]?.status)
        engine.releaseSlot(0)
        assertNull(engine.slots.value[0])
    }

    @Test
    fun extractedPlayerModelsAndVodTrackPoliciesWork() {
        assertTrue(AfrScope.LIVE_ONLY.appliesTo(isLiveStream = true))
        assertFalse(AfrScope.LIVE_ONLY.appliesTo(isLiveStream = false))

        val budget = MultiViewBudget(4, 3, 3, true, listOf("2-split", "2x2"))
        assertEquals(2, budget.maxTilesForLayout("2-split"))
        assertEquals(3, budget.maxTilesForLayout("2x2"))

        val track = MediaTrackOption(0, 1, "English", "eng", isSelected = false, trackType = 2)
        assertEquals("0:1", track.trackId)
        val decision = VodTrackMatcher.resolveSubtitleDecision(
            options = listOf(track),
            savedPref = VodTrackPreferenceEntry(scopeKey = "k", subtitleMode = SavedSubtitleMode.OFF),
        )
        assertEquals(SubtitleApplyDecision.NoAction, decision)

        val stats = VerifiedStreamStats(3840, 2160, 60, "HDR10", 123, 456L)
        assertEquals(2160, stats.height)
        assertEquals(PlaybackErrorCode.NONE, PlayerSlotState(0).errorCode)
    }

    @Test
    fun recoveryPolicyAndClipboardFormatterClassifyAndRedactSecrets() {
        val cat = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.AUTH, cat)
        assertEquals(PlaybackRecoveryHint.AUTH_HTTP_403, PlaybackRecoveryPolicy.resolveRecoveryHint(cat, 403))

        val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.2.0",
            category = PlaybackFailureCategory.AUTH,
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            errorSummary = "HTTP 403 from https://user:secret@192.168.1.50:8080/live/stream.ts",
            diag = StreamDiagnosticsSnapshot.EMPTY.copy(videoWidth = 1920, videoHeight = 1080, frameRate = 59.94f),
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "OFF",
            nowMs = 1_700_000_000_000L,
        )
        assertFalse(summary.contains("secret"))
        assertFalse(summary.contains("192.168.1.50"))
        assertTrue(summary.contains("[redacted]"))
        assertTrue(summary.contains("HTTPStatus: 403"))
        assertTrue(summary.contains("@ 59.94fps"))
    }
}
