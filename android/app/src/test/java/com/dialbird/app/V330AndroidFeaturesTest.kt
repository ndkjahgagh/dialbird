package com.dialbird.app

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidDualPlaybackEngine
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.DualEngineRoutingPolicy
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class V330AndroidFeaturesTest {

    @Test
    fun clearKeyHexAndUuidPairsFormatAsValidW3cBase64UrlJson() {
        val pairs = linkedMapOf(
            "01234567-89ab-cdef-0123-456789abcdef" to "fedcba9876543210fedcba9876543210",
            "00112233445566778899aabbccddeeff" to "ffeeddccbbaa99887766554433221100",
        )
        val rawJson = IptvPlayerPool.buildClearKeyLicenseJsonBytes(pairs).toString(Charsets.UTF_8)
        val root = Json.parseToJsonElement(rawJson).jsonObject
        assertEquals("temporary", root["type"]?.jsonPrimitive?.content)
        val keys = root["keys"]?.jsonArray
        assertEquals(2, keys?.size)

        val first = keys!![0].jsonObject
        assertEquals("oct", first["kty"]?.jsonPrimitive?.content)
        // 0123456789abcdef0123456789abcdef -> ASNFZ4mrze8BI0VniavN7w (unpadded base64url)
        assertEquals("ASNFZ4mrze8BI0VniavN7w", first["kid"]?.jsonPrimitive?.content)
        // fedcba9876543210fedcba9876543210 -> _ty6mHZUMhD-3LqYdlQyEA (unpadded base64url)
        assertEquals("_ty6mHZUMhD-3LqYdlQyEA", first["k"]?.jsonPrimitive?.content)

        val second = keys[1].jsonObject
        assertEquals("ABEiM0RVZneImaq7zN3u_w", second["kid"]?.jsonPrimitive?.content)
        assertEquals("_-7dzLuqmYh3ZlVEMyIRAA", second["k"]?.jsonPrimitive?.content)
        assertFalse(rawJson.contains('='))
        assertFalse(rawJson.contains('+'))
        assertFalse(rawJson.contains('/'))
    }

    @Test
    fun clearKeyAlreadyBase64UrlPairsNormalizePaddingCleanly() {
        val pairs = mapOf("ab+cd/ef==" to "12+34/56==")
        val rawJson = IptvPlayerPool.buildClearKeyLicenseJsonBytes(pairs).toString(Charsets.UTF_8)
        val entry = Json.parseToJsonElement(rawJson).jsonObject["keys"]!!.jsonArray[0].jsonObject
        assertEquals("ab-cd_ef", entry["kid"]?.jsonPrimitive?.content)
        assertEquals("12-34_56", entry["k"]?.jsonPrimitive?.content)
    }

    @Test
    fun loudnessEnhancerGainMappingLinearlyScales100To200Percent() {
        assertEquals(0, IptvPlayerPool.computeLoudnessEnhancerGainMb(50))
        assertEquals(0, IptvPlayerPool.computeLoudnessEnhancerGainMb(100))
        assertEquals(250, IptvPlayerPool.computeLoudnessEnhancerGainMb(125))
        assertEquals(500, IptvPlayerPool.computeLoudnessEnhancerGainMb(150))
        assertEquals(1000, IptvPlayerPool.computeLoudnessEnhancerGainMb(200))
        assertEquals(1000, IptvPlayerPool.computeLoudnessEnhancerGainMb(250))
    }

    @Test
    fun mpvOptionSanitizerStripsCrLfAndNulCharacters() {
        val dirty = "  Dialbird/3.4\r\n:http-referrer=https://evil.example.com\n\u0000  "
        val clean = AndroidMpvPlaybackEngine.sanitizeMpvOptionValue(dirty)
        assertFalse(clean.contains('\r'))
        assertFalse(clean.contains('\n'))
        assertFalse(clean.contains('\u0000'))
        assertEquals("Dialbird/3.4:http-referrer=https://evil.example.com", clean)

        val req = ResolvedPlaybackRequest(
            url = "https://stream.example.com/live/ch1.ts",
            userAgent = "Dialbird/3.4",
        )
        val defaultOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(req, SlotPlaybackConfig(channelId = "ch1"))
        assertEquals("gpu", defaultOpts["vo"])
        assertEquals("mediacodec-copy", defaultOpts["hwdec"])
        assertEquals("0", defaultOpts["osd-level"])
        assertEquals("none", defaultOpts["sub-font-provider"])
        assertEquals("yes", defaultOpts["audio-fallback-to-null"])

        val swOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            req,
            SlotPlaybackConfig(channelId = "ch1", videoDecoderOverride = VideoDecoderMode.SOFTWARE),
        )
        assertEquals("no", swOpts["hwdec"])
    }

    @Test
    fun dualEngineRoutingSelectsMedia3ForMultiViewDrmAndPrimaryAndLibMpvForCompatibility() {
        val baseReq = ResolvedPlaybackRequest(
            url = "https://stream.example.com/live/ch1.ts",
            userAgent = "Dialbird/3.4",
            preferredEngine = PlaybackEnginePreference.AUTO,
        )
        val singleCfg = SlotPlaybackConfig(channelId = "ch1", isMultiView = false)

        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(0, isMultiView = false, baseReq, singleCfg),
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                baseReq.copy(preferredEngine = PlaybackEnginePreference.PRIMARY),
                singleCfg,
            ),
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.LIBMPV,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                baseReq.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                singleCfg,
            ),
        )
        // Multi-view always stays on Media3 even when preference is COMPATIBILITY
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                1,
                isMultiView = true,
                baseReq.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                singleCfg.copy(isMultiView = true),
            ),
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                2,
                isMultiView = false,
                baseReq.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                singleCfg,
            ),
        )
        // #KODIPROP DRM always stays on Media3 even when preference is COMPATIBILITY
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                baseReq.copy(
                    preferredEngine = PlaybackEnginePreference.COMPATIBILITY,
                    drmConfig = DrmPlaybackConfig(
                        scheme = DrmScheme.WIDEVINE,
                        licenseUrl = "https://drm.example.com/wv",
                    ),
                ),
                singleCfg,
            ),
        )
    }

    @Test
    fun dualEngineFallbackPolicyAllowsNonHttpMedia3DecoderExtractorContainerFailuresOnceAndBlocksDrmMultiViewAndHttpErrors() {
        val autoReq = ResolvedPlaybackRequest(
            allowPrivateLan = true,
            url = "https://stream.example.com/live/ch1.ts",
            userAgent = "Dialbird/3.4",
            preferredEngine = PlaybackEnginePreference.AUTO,
        )
        val singleCfg = SlotPlaybackConfig(channelId = "ch1", isMultiView = false)

        // Allowed failures: decoder, audio decoder, unrecognized format, codec exhausted, container parser error
        assertTrue(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        assertTrue(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(isAudioDecoderError = true),
                alreadyAttemptedFallback = false,
            ),
        )
        assertTrue(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(isUnrecognizedFormat = true),
                alreadyAttemptedFallback = false,
            ),
        )
        assertTrue(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(rawErrorCode = 3001),
                alreadyAttemptedFallback = false,
            ),
        )

        // Blocked: second attempt
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = true,
            ),
        )
        // Blocked: HTTP 401/403/404/429/456
        for (status in listOf(401, 403, 404, 429, 456, 503)) {
            assertFalse(
                "HTTP $status must not fall back to libmpv",
                DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                    slotId = 0,
                    isMultiView = false,
                    request = autoReq,
                    config = singleCfg,
                    event = SlotErrorEvent(isDecoderFailure = true, httpStatusCode = status),
                    alreadyAttemptedFallback = false,
                ),
            )
        }
        // Blocked: DRM stream
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq.copy(
                    drmConfig = DrmPlaybackConfig(scheme = DrmScheme.CLEARKEY, clearKeyPairs = mapOf("aa" to "bb")),
                ),
                config = singleCfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        // Blocked: multi-view or non-zero slot
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = true,
                request = autoReq,
                config = singleCfg.copy(isMultiView = true),
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 1,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        // Blocked: explicit PRIMARY preference
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq.copy(preferredEngine = PlaybackEnginePreference.PRIMARY),
                config = singleCfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        // Blocked: transport or recording handoff
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = autoReq,
                config = singleCfg,
                event = SlotErrorEvent(errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED, isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
    }

    @Test
    fun startupAndFirstFrameForwardTheCurrentPreparationBeforeFlowCollectorsRun() = runBlocking {
        val media3 = FakeBackendEngine("Media3")
        val mpv = FakeBackendEngine("libmpv")
        val dual = AndroidDualPlaybackEngine(media3, mpv, mainImmediate = StandardTestDispatcher())
        val observed = mutableListOf<String>()
        dual.addListener(object : PlaybackEngineListener {
            override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
                val slot = dual.slots.value.getValue(slotId)
                observed += "${slot.prepGen}/${slot.status}"
            }
            override fun onFirstVideoFrame(slotId: Int, streamUrl: String) {
                val slot = dual.slots.value.getValue(slotId)
                assertTrue(slot.firstFrameRendered)
                assertEquals(streamUrl, slot.currentStreamUrl)
                observed += "${slot.prepGen}/${slot.channelId}"
            }
            override fun onVideoStall(slotId: Int, channelId: String) {
                val slot = dual.slots.value.getValue(slotId)
                assertEquals(channelId, slot.channelId)
                observed += "${slot.prepGen}/stall"
            }
        })
        try {
            val request = ResolvedPlaybackRequest("https://example.invalid/live.ts", "test")
            media3.acquireSlot(1).open(request, SlotPlaybackConfig(channelId = "tile", isMultiView = true, isLive = true))
            media3.emitVideoStart(1, 22)
            media3.emitVideoStall(1, "tile")
            dual.acquireSlot(0).open(
                request.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                SlotPlaybackConfig(channelId = "single", isLive = true),
            )
            mpv.emitVideoStart(0, 36)
            assertEquals(listOf("22/BUFFERING", "22/tile", "22/stall", "36/BUFFERING", "36/single"), observed)
        } finally {
            dual.detach()
        }
    }

    @Test
    fun directMedia3TilesForwardStallsAnd503OnlyWhilePresent() = runBlocking {
        val media3 = FakeBackendEngine("Media3")
        val mpv = FakeBackendEngine("libmpv")
        val dual = AndroidDualPlaybackEngine(media3, mpv, mainImmediate = UnconfinedTestDispatcher())
        val observed = mutableListOf<String>()
        dual.addListener(object : PlaybackEngineListener {
            override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                observed += "$slotId/${event.httpStatusCode}"
            }
            override fun onVideoStall(slotId: Int, channelId: String) {
                observed += "$slotId/$channelId"
            }
        })
        try {
            val request = ResolvedPlaybackRequest("https://example.invalid/live.ts", "test")
            val error = SlotErrorEvent(httpStatusCode = 503)
            media3.acquireSlot(1).open(request, SlotPlaybackConfig(channelId = "news", isMultiView = true, isLive = true))
            mpv.emitSlotError(1, error)
            media3.emitVideoStall(1, "news")
            media3.emitSlotError(1, error)
            media3.releaseSlot(1)
            media3.emitVideoStall(1, "news")
            media3.emitSlotError(1, error)
            media3.acquireSlot(0).open(request, SlotPlaybackConfig(channelId = "other", isLive = true))
            media3.emitSlotError(0, error)
            assertEquals(listOf("1/news", "1/503"), observed)
            assertEquals(0, mpv.openedCount)
        } finally {
            dual.detach()
        }
    }

    @Test
    fun dualPlaybackEngineSwitchesFromMedia3ToLibMpvOnceOnDecoderFailureAndPreservesAudioGain() = runBlocking {
        val dispatcher = UnconfinedTestDispatcher()
        val fakeMedia3 = FakeBackendEngine("Media3")
        val fakeMpv = FakeBackendEngine("libmpv")
        val dual = AndroidDualPlaybackEngine(fakeMedia3, fakeMpv, mainImmediate = dispatcher)
        val forwardedErrors = CopyOnWriteArrayList<SlotErrorEvent>()
        val emittedFlowErrors = CopyOnWriteArrayList<SlotErrorEvent>()
        val collectJob = launch(dispatcher) {
            dual.errors.collect { emittedFlowErrors.add(it) }
        }
        try {
            dual.addListener(object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    forwardedErrors.add(event)
                }
            })

            val req = ResolvedPlaybackRequest(
                url = "https://stream.example.com/vod/movie.mkv",
                userAgent = "Dialbird/3.4",
                preferredEngine = PlaybackEnginePreference.AUTO,
            )
            val cfg = SlotPlaybackConfig(
                channelId = "vod_1",
                isLive = false,
                engineConfig = PlayerEngineConfig(audioGainPercent = 160),
            )
            val handle = dual.acquireSlot(0)
            handle.open(req, cfg)
            assertEquals(1, fakeMedia3.openedCount)
            assertEquals(0, fakeMpv.openedCount)
            assertEquals("Media3", dual.slots.value[0]?.activeEngineBackend)

            handle.setAudioGainPercent(185)
            fakeMedia3.simulatedPositionMs = 42_000L

            // Media3 hits a non-HTTP decoder failure -> Dual engine suppresses forwarding, releases Media3, opens libmpv once
            fakeMedia3.emitSlotError(0, SlotErrorEvent(isDecoderFailure = true, localizedMessage = "codec init failed"))

            assertTrue(forwardedErrors.isEmpty())
            assertTrue(emittedFlowErrors.isEmpty())
            assertFalse(fakeMedia3.hasSlot(0))
            assertEquals(1, fakeMpv.openedCount)
            assertEquals(42_000L, fakeMpv.lastOpenedConfig?.startPositionMs)
            assertEquals(185, fakeMpv.lastOpenedConfig?.engineConfig?.audioGainPercent)
            assertEquals("libmpv", dual.slots.value[0]?.activeEngineBackend)

            // If libmpv subsequently errors, error IS forwarded to listener and errors Flow
            val mpvErr = SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, localizedMessage = "mpv failed")
            fakeMpv.emitSlotError(0, mpvErr)
            assertEquals(1, forwardedErrors.size)
            assertEquals(1, emittedFlowErrors.size)
            assertEquals("mpv failed", forwardedErrors.single().localizedMessage)
        } finally {
            collectJob.cancel()
            dual.detach()
        }
    }

    @Test
    fun fileThatNeitherPlayerCanStartIsReportedAsSuch() = runBlocking {
        val unplayable = SlotErrorEvent(rawErrorCode = 3003, isUnrecognizedFormat = true)
        val plain = SlotErrorEvent()
        suspend fun reported(cause: SlotErrorEvent, second: SlotErrorEvent, live: Boolean = false, shown: Boolean = false): Boolean {
            val media3 = FakeBackendEngine("Media3")
            val mpv = FakeBackendEngine("libmpv")
            val dual = AndroidDualPlaybackEngine(media3, mpv, mainImmediate = UnconfinedTestDispatcher())
            val events = mutableListOf<SlotErrorEvent>()
            dual.addListener(object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    events += event
                }
            })
            try {
                dual.acquireSlot(0).open(
                    ResolvedPlaybackRequest("https://media.example.com/film.mkv", "test", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "film", isLive = live),
                )
                media3.emitSlotError(0, cause)
                assertEquals(1, mpv.openedCount)
                if (shown) mpv.emitVideoStart(0, 2)
                mpv.emitSlotError(0, second)
                return events.single().isUnplayableInEveryPlayer
            } finally {
                dual.detach()
            }
        }
        assertTrue(reported(unplayable, plain))
        assertTrue(reported(SlotErrorEvent(rawErrorCode = 4005, isDecoderFailure = true), plain))
        assertFalse(reported(SlotErrorEvent(isDecoderFailure = true, isCodecResourceExhausted = true), plain))
        assertFalse(reported(unplayable, plain, live = true))
        assertFalse(reported(unplayable, plain, shown = true))
        for (status in listOf(401, 403, 404, 500)) assertFalse(reported(unplayable, plain.copy(httpStatusCode = status)))
        assertFalse(reported(unplayable, plain.copy(isTransientTransportError = true)))
        assertFalse(reported(unplayable, plain.copy(errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED, transportErrorMessage = "")))
    }

    @Test
    fun dualPlaybackEngineDoesNotFallbackOnHttp4xxOrDrmErrorsAndEmitsErrorsFlow() = runBlocking {
        val dispatcher = UnconfinedTestDispatcher()
        val fakeMedia3 = FakeBackendEngine("Media3")
        val fakeMpv = FakeBackendEngine("libmpv")
        val dual = AndroidDualPlaybackEngine(fakeMedia3, fakeMpv, mainImmediate = dispatcher)
        try {
            val forwardedErrors = CopyOnWriteArrayList<SlotErrorEvent>()
            dual.addListener(object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    forwardedErrors.add(event)
                }
            })

            val drmReq = ResolvedPlaybackRequest(
                url = "https://cdn.example.com/manifest.mpd",
                userAgent = "Dialbird/3.4",
                drmConfig = DrmPlaybackConfig(
                    scheme = DrmScheme.WIDEVINE,
                    licenseUrl = "https://drm.example.com/widevine",
                ),
                preferredEngine = PlaybackEnginePreference.COMPATIBILITY,
            )
            val cfg = SlotPlaybackConfig(channelId = "drm_1", isLive = true)
            dual.acquireSlot(0).open(drmReq, cfg)
            assertEquals(1, fakeMedia3.openedCount)
            assertEquals(0, fakeMpv.openedCount)

            fakeMedia3.emitSlotError(0, SlotErrorEvent(isDecoderFailure = true, httpStatusCode = 403))
            assertEquals(0, fakeMpv.openedCount)
            assertEquals(1, forwardedErrors.size)
            assertEquals(403, forwardedErrors.single().httpStatusCode)
        } finally {
            dual.detach()
        }
    }

    private class FakeBackendEngine(
        private val backendName: String,
    ) : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val handles = HashMap<Int, FakeHandle>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        var openedCount = 0
        var lastOpenedConfig: SlotPlaybackConfig? = null
        var simulatedPositionMs: Long? = null

        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }

        override fun acquireSlot(slotId: Int): PlayerSlotHandle =
            handles.getOrPut(slotId) { FakeHandle(slotId) }

        override fun releaseSlot(slotId: Int) {
            handles.remove(slotId)
            _slots.update { it - slotId }
            listeners.forEach { it.onPoolChanged() }
        }

        override fun supportsSoftwareVideoDecoder(): Boolean = true
        override fun recommendedMaxMultiViewSlots(): Int = 4

        fun emitSlotError(slotId: Int, event: SlotErrorEvent) {
            listeners.forEach { it.onSlotError(slotId, event) }
        }
        fun emitVideoStall(slotId: Int, channelId: String) {
            listeners.forEach { it.onVideoStall(slotId, channelId) }
        }
        fun emitVideoStart(slotId: Int, generation: Long) {
            val loading = _slots.value.getValue(slotId).copy(
                prepGen = generation, status = SlotPlaybackStatus.BUFFERING,
                currentStreamUrl = "https://example.invalid/redirect-$generation.ts",
            )
            _slots.update { it + (slotId to loading) }
            listeners.forEach { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.BUFFERING) }
            _slots.update { it + (slotId to loading.copy(status = SlotPlaybackStatus.READY, firstFrameRendered = true)) }
            listeners.forEach { it.onFirstVideoFrame(slotId, loading.currentStreamUrl) }
        }

        private inner class FakeHandle(private val slotId: Int) : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                openedCount++
                lastOpenedConfig = config
                _slots.update { cur ->
                    cur + (
                        slotId to PlayerSlotState(
                            slotId = slotId,
                            channelId = config.channelId,
                            isLive = config.isLive,
                            isMultiView = config.isMultiView,
                            status = SlotPlaybackStatus.READY,
                            playWhenReady = config.playWhenReady,
                            isPlaying = config.playWhenReady,
                            currentStreamUrl = request.url,
                            audioGainPercent = config.engineConfig.clampedAudioGainPercent,
                            activeEngineBackend = backendName,
                        )
                    )
                }
                listeners.forEach { it.onPoolChanged() }
            }

            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun setAudioGainPercent(percent: Int) {
                val clamped = PlaybackConstants.clampAudioGainPercent(percent)
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to prev.copy(audioGainPercent = clamped))
                }
            }
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long? = simulatedPositionMs
        }
    }
}
