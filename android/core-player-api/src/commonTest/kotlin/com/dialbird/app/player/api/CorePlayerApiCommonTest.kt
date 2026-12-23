package com.dialbird.app.player.api

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.SavedTrackDescriptor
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
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

            @Throws(Exception::class)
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
    fun playbackEngineContractLifecycleAndStateFlowWork() = runTest {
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
        assertEquals(2, budget.maxTilesForLayout("TWO_SIDE_BY_SIDE"))
        assertEquals(2, budget.maxTilesForLayout("1+1"))
        assertEquals(2, budget.maxTilesForLayout("PIP"))
        assertEquals(2, budget.maxTilesForLayout("PICTURE_IN_PICTURE"))
        assertEquals(3, budget.maxTilesForLayout("2x2"))
        assertEquals(0, MultiViewBudget(0, 0, -1, false, emptyList()).maxTilesForLayout("2-split"))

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
        val unsupported = PlaybackRecoveryPolicy.classifyFailure(PlaybackErrorCode.UNSUPPORTED, null, false)
        assertEquals(PlaybackRecoveryHint.NONE, PlaybackRecoveryPolicy.resolveRecoveryHint(unsupported, null))
        val cat = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.AUTH, cat)
        assertEquals(PlaybackRecoveryHint.AUTH_HTTP_403, PlaybackRecoveryPolicy.resolveRecoveryHint(cat, 403))

        val cat456 = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 456,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.PROVIDER_BLOCKED, cat456)
        assertEquals(PlaybackRecoveryHint.PROVIDER_HTTP_456, PlaybackRecoveryPolicy.resolveRecoveryHint(cat456, 456))
        assertEquals(
            PlaybackRecoveryHint.PROVIDER_HTTP_456,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.UNKNOWN, 456),
        )
        assertFalse(
            PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
                category = cat456,
                currentDecoderOverride = null,
                defaultDecoderMode = VideoDecoderMode.HARDWARE,
                supportsSoftwareDecoding = true,
            ),
        )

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

    @Test
    fun drmConfigEnginePreferenceAndAudioGainClampingWork() = runTest {
        assertEquals(PlaybackEnginePreference.AUTO, PlaybackEnginePreference.fromString(null))
        assertEquals(PlaybackEnginePreference.PRIMARY, PlaybackEnginePreference.fromString("primary"))
        assertEquals(PlaybackEnginePreference.COMPATIBILITY, PlaybackEnginePreference.fromString(" COMPATIBILITY "))
        assertEquals(PlaybackEnginePreference.AUTO, PlaybackEnginePreference.fromString("unknown"))

        assertEquals(100, PlaybackConstants.clampAudioGainPercent(50))
        assertEquals(150, PlaybackConstants.clampAudioGainPercent(150))
        assertEquals(200, PlaybackConstants.clampAudioGainPercent(350))

        val engineCfg = PlayerEngineConfig(
            audioGainPercent = 280,
            playbackEnginePreference = PlaybackEnginePreference.COMPATIBILITY,
        ).normalized()
        assertEquals(200, engineCfg.audioGainPercent)
        assertEquals(PlaybackEnginePreference.COMPATIBILITY, engineCfg.playbackEnginePreference)

        val slotState = PlayerSlotState(slotId = 1, audioGainPercent = 40, activeEngineBackend = "COMPATIBILITY")
        assertEquals(100, slotState.clampedAudioGainPercent)
        assertEquals("COMPATIBILITY", slotState.activeEngineBackend)

        val drm = DrmPlaybackConfig(
            scheme = DrmScheme.WIDEVINE,
            licenseUrl = "https://license.example.com/wv",
            headers = mapOf("X-Custom" to "1"),
        )
        val req = ResolvedPlaybackRequest(
            url = "https://cdn.example.com/manifest.mpd",
            userAgent = "Dialbird/3.3",
            drmConfig = drm,
            preferredEngine = PlaybackEnginePreference.PRIMARY,
        )
        assertEquals(DrmScheme.WIDEVINE, req.drmConfig?.scheme)
        assertEquals("https://license.example.com/wv", req.drmConfig?.licenseUrl)
        assertEquals(PlaybackEnginePreference.PRIMARY, req.preferredEngine)

        // Default no-op setAudioGainPercent must work on existing PlayerSlotHandle implementations
        val fakeEngine = FakePlaybackEngine()
        val handle = fakeEngine.acquireSlot(0)
        handle.setAudioGainPercent(175)
        fakeEngine.releaseSlot(0)
    }

    @Test
    fun emptyLabelDoesNotWinTrackTieBreakAndRecoveryRedactsHostsIpv6AndUnc() {
        val emptyLabelCandidate = MediaTrackOption(
            groupIndex = 0,
            trackIndex = 0,
            label = "",
            language = "eng",
            isSelected = false,
            trackType = 1,
            mimeType = "audio/mp4a-latm",
        )
        val opusCandidate = MediaTrackOption(
            groupIndex = 0,
            trackIndex = 1,
            label = "French Commentary",
            language = "eng",
            isSelected = false,
            trackType = 1,
            mimeType = "audio/opus",
        )
        val matched = VodTrackMatcher.matchAudioTrack(
            options = listOf(emptyLabelCandidate, opusCandidate),
            saved = SavedTrackDescriptor(language = "eng", label = "English 5.1", mimeType = "audio/opus"),
        )
        assertEquals("0:1", matched?.trackId)

        assertEquals(
            PlaybackRecoveryHint.AUTH,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.AUTH, 456),
        )

        val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.4.0",
            category = PlaybackFailureCategory.NETWORK,
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = null,
            errorSummary = "failed host=nas.lan:8080 v6=2001:db8::42 ll=[fe80::1]:8443 unc=\\\\fileserver\\dvr\\rec.ts",
            diag = StreamDiagnosticsSnapshot.EMPTY.copy(
                audioMime = "audio/vnd.dts.hd",
                audioChannels = 8,
                audioSampleRateHz = 48_000,
            ),
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "OFF",
            nowMs = 1_700_000_000_000L,
        )
        assertTrue(summary.contains("audio/vnd.dts.hd"))
        assertFalse(summary.contains("nas.lan"))
        assertFalse(summary.contains("2001:db8::42"))
        assertFalse(summary.contains("fe80::1"))
        assertFalse(summary.contains("fileserver"))
        assertTrue(summary.contains("UTC"))
        val tsLine = summary.lineSequence().first { it.startsWith("Timestamp:") }
        assertFalse(tsLine.contains("[redacted]"))
    }

    @Test
    fun playerSlotHandleOpenPropagatesThrownExceptionsAcrossCommonThrowsContract() = runTest {
        val failingHandle = object : PlayerSlotHandle {
            @Throws(Exception::class)
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                throw IllegalStateException("portal materialize failed")
            }

            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics() = StreamDiagnosticsSnapshot.EMPTY
        }
        val err = assertFailsWith<IllegalStateException> {
            failingHandle.open(
                request = ResolvedPlaybackRequest(url = "https://example.invalid/live.m3u8", userAgent = "DialbirdTest"),
                config = SlotPlaybackConfig(channelId = "ch-1", isLive = true, isMultiView = false),
            )
        }
        assertEquals("portal materialize failed", err.message)
        assertFalse(failingHandle.jumpToLiveEdge())
        assertFalse(failingHandle.ownsCapacityLease())
    }

    @Test
    fun playbackApiContractsFailClosedAndSortDefaultSubtitlesFirst() {
        // P1-47: ResolvedPlaybackRequest defaults allowPrivateLan to false
        val req = ResolvedPlaybackRequest(url = "https://cdn.example/live.m3u8", userAgent = "Dialbird")
        assertFalse(req.allowPrivateLan)

        // P1-47 + P2-31: Default subtitles sort first and tokened URLs are redacted from toString()
        val nonDefault = ExternalSubtitleConfig(
            url = "https://cdn.example/sub1.srt?token=secret-sub-1",
            mimeType = "application/x-subrip",
            language = "fr",
            label = "French",
            isDefault = false,
        )
        val defaultSub = ExternalSubtitleConfig(
            url = "https://cdn.example/sub2.srt?token=secret-sub-2",
            mimeType = "application/x-subrip",
            language = "en",
            label = "English",
            isDefault = true,
        )
        val cfg = SlotPlaybackConfig(channelId = "ch-1", externalSubtitles = listOf(nonDefault, defaultSub))
        assertEquals(listOf("English", "French"), cfg.activeSubtitles.map { it.label })
        assertFalse(nonDefault.toString().contains("secret-sub-1"))
        assertFalse(cfg.toString().contains("secret-sub-2"))

        // P1-47: hasActivePlayback requires BUFFERING or READY (never ERROR/ENDED/IDLE)
        val stateFlow = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        val engine = object : PlaybackEngine {
            override val slots: StateFlow<Map<Int, PlayerSlotState>> = stateFlow.asStateFlow()
            override fun acquireSlot(slotId: Int): PlayerSlotHandle = error("unused")
            override fun releaseSlot(slotId: Int) = Unit
            override fun supportsSoftwareVideoDecoder(): Boolean = false
            override fun recommendedMaxMultiViewSlots(): Int = 1
        }
        for (inactiveStatus in listOf(SlotPlaybackStatus.IDLE, SlotPlaybackStatus.ENDED, SlotPlaybackStatus.ERROR)) {
            stateFlow.value = mapOf(
                0 to PlayerSlotState(slotId = 0, status = inactiveStatus, playWhenReady = true, isPlaying = true),
            )
            assertFalse(engine.hasActivePlayback(), "Expected inactive playback for $inactiveStatus")
        }
        for (activeStatus in listOf(SlotPlaybackStatus.BUFFERING, SlotPlaybackStatus.READY)) {
            stateFlow.value = mapOf(
                0 to PlayerSlotState(slotId = 0, status = activeStatus, playWhenReady = true, isPlaying = false),
            )
            assertTrue(engine.hasActivePlayback(), "Expected active playback for $activeStatus")
        }

        // P2-31: PlayerEngineConfig.normalized() clamps all numeric fields
        val normalized = PlayerEngineConfig(
            audioSyncOffsetMs = -9_999,
            multiViewTileCount = 99,
            liveBackBufferMs = 999_999,
            liveTimeshiftSec = -50,
            audioGainPercent = 500,
            pgsHdrBrightnessPercent = 5,
        ).normalized()
        assertEquals(PlayerEngineConfig.MIN_AUDIO_SYNC_OFFSET_MS, normalized.audioSyncOffsetMs)
        assertEquals(PlayerEngineConfig.MAX_MULTI_VIEW_TILE_COUNT, normalized.multiViewTileCount)
        assertEquals(PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS, normalized.liveBackBufferMs)
        assertEquals(0, normalized.liveTimeshiftSec)
        assertEquals(PlaybackConstants.MAX_AUDIO_GAIN_PERCENT, normalized.audioGainPercent)
        assertEquals(PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT, normalized.pgsHdrBrightnessPercent)

        // P2-31: DeviceCapabilitySnapshot case-insensitive codecs and Bluetooth IAMF suppression
        val btCaps = com.dialbird.app.player.DeviceCapabilitySnapshot(
            videoCodecs = setOf("H264", "HEVC", "AV1"),
            supportsDolbyVisionDisplay = true,
            passthroughAudioCodecs = setOf("AC3", "IAMF"),
            supportsSpatializer = false,
            bluetoothAudioActive = true,
        )
        assertEquals(listOf("h264", "hevc", "av1"), btCaps.directPlayVideoCodecs())
        val btAudio = btCaps.directPlayAudioCodecs(ffmpegAudioAvailable = false)
        assertFalse("ac3" in btAudio)
        assertFalse("iamf" in btAudio)

        val hdmiAudio = btCaps.copy(bluetoothAudioActive = false).directPlayAudioCodecs(ffmpegAudioAvailable = false)
        assertTrue("ac3" in hdmiAudio)
        assertTrue("iamf" in hdmiAudio)
    }

    @Test
    fun portalAddressKeepsTheConnectionLimitOfItsAccount() = runTest {
        val account = ProviderQuota("portal", 1)
        val other = ProviderQuota("other", 2)
        fun request(resolved: ResolvedPlaybackRequest) = ResolvedPlaybackRequest(
            url = "portal:1", userAgent = "", quota = account,
            resolvePortalLink = { resolved }, resolvePortalLinkSuspend = { resolved },
        )
        val link = ResolvedPlaybackRequest("https://stream.example.com/1.ts", "")
        assertEquals(link.copy(quota = account), request(link).materializeAsync())
        assertEquals(link.copy(quota = account), request(link).materialize())
        assertEquals(other, request(link.copy(quota = other)).materializeAsync().quota)
    }
}
