package com.dialbird.app

import android.media.AudioFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import com.dialbird.app.data.config.DrmConfigResolver
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.M3uStreamParser
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.CuelessMkvExtractor
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.DialbirdAudioCapabilities
import com.dialbird.app.player.DialbirdAudioSinkWrapper
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.player.DialbirdRenderersFactory
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.DualEngineRoutingPolicy
import com.dialbird.app.player.IptvPlayerErrorClassifier
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave P3-3B1 regression tests covering Android player engine, audio/video, DRM & libmpv security
 * (`M04`, `M05`, `M118`, `M122`, `M123`, `M124`, `M143`, `M191`, `M253`).
 */
class WaveP33B1AndroidPlayerTest {

    // ---- M04 / M05: libmpv header allowlist, manifest header stripping, and routing/fallback guards ----

    @Test
    fun m04_hasNonSafeRedirectHeadersFlagsCustomCredsAndAllowsSafeAndOriginHeaders() {
        assertTrue(MpvStreamSecurity.hasNonSafeRedirectHeaders(mapOf("X-Token" to "secret123")))
        assertTrue(MpvStreamSecurity.hasNonSafeRedirectHeaders(mapOf("Authorization" to "Bearer abc")))
        assertFalse(
            MpvStreamSecurity.hasNonSafeRedirectHeaders(
                mapOf(
                    "Origin" to "https://site.example.invalid",
                    "Referer" to "https://ref.example.invalid/",
                    "Accept" to "*/*",
                    "Range" to "bytes=0-100",
                    "User-Agent" to "Dialbird/3.5",
                    "Cookie" to "sid=abc",
                ),
            ),
        )
    }

    @Test
    fun m04_mpvOptionsStripAuthHeadersOnManifestsWhilePreservingOriginAndMkvHeaders() {
        val hlsReq = ResolvedPlaybackRequest(
            url = "https://cdn.example.invalid/live/stream.m3u8",
            userAgent = "Dialbird/3.5",
            headers = mapOf(
                "Authorization" to "Bearer secret",
                "X-Token" to "tok-42",
                "Origin" to "https://site.example.invalid",
            ),
        )
        val hlsOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = hlsReq,
            config = SlotPlaybackConfig(channelId = "ch_hls", isLive = true),
        )
        val hlsHeaderFields = hlsOpts["http-header-fields"].orEmpty()
        assertFalse(hlsHeaderFields.contains("Authorization", ignoreCase = true))
        assertFalse(hlsHeaderFields.contains("X-Token", ignoreCase = true))
        assertTrue(hlsHeaderFields.contains("Origin: https://site.example.invalid"))

        val mkvReq = ResolvedPlaybackRequest(
            url = "https://cdn.example.invalid/vod/movie.mkv",
            userAgent = "Dialbird/3.5",
            headers = mapOf("X-Plex-Token" to "secret-tok"),
        )
        val mkvOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = mkvReq,
            config = SlotPlaybackConfig(channelId = "vod_mkv", isLive = false),
        )
        assertTrue(mkvOpts["http-header-fields"].orEmpty().contains("X-Plex-Token: secret-tok"))
    }

    @Test
    fun jellyfinTunersNeverUseLibMpv() {
        fun config(preference: PlaybackEnginePreference) = SlotPlaybackConfig(
            channelId = "ch_1",
            isLive = true,
            engineConfig = PlayerEngineConfig(playbackEnginePreference = preference),
        )
        val tuner = ResolvedPlaybackRequest("jellyfin:a1", "agent", resolvePortalLinkSuspend = { error("not opened") })
        val portal = tuner.copy(url = "stalker:1")
        val compatibility = config(PlaybackEnginePreference.COMPATIBILITY)
        fun first(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) =
            DualEngineRoutingPolicy.selectInitialEngine(0, false, request, config)
        assertEquals(DualEngineRoutingPolicy.EngineTarget.MEDIA3, first(tuner, compatibility))
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            first(tuner.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY), config(PlaybackEnginePreference.AUTO)),
        )
        assertEquals(DualEngineRoutingPolicy.EngineTarget.LIBMPV, first(portal, compatibility))

        fun fallsBack(request: ResolvedPlaybackRequest) = DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
            slotId = 0,
            isMultiView = false,
            request = request,
            config = config(PlaybackEnginePreference.AUTO),
            event = SlotErrorEvent(errorCode = PlaybackErrorCode.UNSUPPORTED, isDecoderFailure = true),
            alreadyAttemptedFallback = false,
        )
        assertFalse(fallsBack(tuner))
        assertTrue(fallsBack(portal))
    }

    @Test
    fun m04_m05_dualEngineRoutingKeepsAuthHeadersAndPublicManifestsOnMedia3() {
        val autoCfg = SlotPlaybackConfig(
            channelId = "ch_1",
            isLive = true,
            engineConfig = PlayerEngineConfig(playbackEnginePreference = PlaybackEnginePreference.AUTO),
        )
        val authedReq = ResolvedPlaybackRequest(
            url = "https://cdn.example.invalid/live/1080i/stream.ts",
            userAgent = "Dialbird/3.5",
            headers = mapOf("X-Token" to "secret"),
            allowPrivateLan = false,
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                slotId = 0,
                isMultiView = false,
                request = authedReq,
                config = autoCfg,
                hints = DualEngineRoutingPolicy.StreamRoutingHints(isInterlaced1080Broadcast = true),
            ),
        )
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = authedReq,
                config = autoCfg,
                event = SlotErrorEvent(
                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                    isDecoderFailure = true,
                ),
                alreadyAttemptedFallback = false,
            ),
        )

        val compatibility = authedReq.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY)
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(0, false, compatibility, autoCfg),
        )
        val clear = authedReq.copy(headers = emptyMap())
        assertFalse(DualEngineRoutingPolicy.canAutoRoute(clear, live = true))
        assertTrue(DualEngineRoutingPolicy.canAutoRoute(clear.copy(allowPrivateLan = true), live = true))
        fun hints(path: String) = DualEngineRoutingPolicy.StreamRoutingHints.fromRequest(
            clear.copy(url = "https://cdn.example.invalid/$path"),
            autoCfg.copy(channelId = "1080i"),
        )
        assertEquals(5, hints("dvhe.05.06.mp4").dolbyVisionProfile)
        assertEquals(5, hints("dvh1.05.mp4").dolbyVisionProfile)
        assertEquals(0, hints("profile_1080p.ts").dolbyVisionProfile)
        assertEquals(10, hints("profile_10.ts").dolbyVisionProfile)
        assertFalse(hints("channel.ts").isInterlaced1080Broadcast)

        val publicExtensionless = ResolvedPlaybackRequest(
            url = "https://evil.example.invalid/live/1080i/stream",
            userAgent = "Dialbird/3.5",
            allowPrivateLan = false,
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                slotId = 0,
                isMultiView = false,
                request = publicExtensionless,
                config = autoCfg,
                hints = DualEngineRoutingPolicy.StreamRoutingHints(isInterlaced1080Broadcast = true),
            ),
        )
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = publicExtensionless,
                config = autoCfg,
                event = SlotErrorEvent(
                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                    isUnrecognizedFormat = true,
                ),
                alreadyAttemptedFallback = false,
            ),
        )
    }

    // ---- M118: AFR baseline reconciliation on system output resolution change ----

    @Test
    fun m118_reconcileBaselineAdoptsSystem4kChangeWhenIdleAndKeepsBaselineWhileAfrActive() {
        val m1080p60 = MainActivity.DisplayModeSpec(1, 1920, 1080, 60f)
        val m1080p24 = MainActivity.DisplayModeSpec(2, 1920, 1080, 24f)
        val m4k60 = MainActivity.DisplayModeSpec(3, 3840, 2160, 60f)
        val m4k24 = MainActivity.DisplayModeSpec(4, 3840, 2160, 24f)
        val supported = listOf(m1080p60, m1080p24, m4k60, m4k24)

        val idleUpdated = AfrDisplayController.reconcileBaselineDisplaySpec(
            baselineDisplayId = 0,
            activeDisplayId = 0,
            baselineDisplayModeId = 1,
            baselineSpec = m1080p60,
            lastAppliedDisplayModeId = 0,
            preferredDisplayModeId = 0,
            pendingTargetModeId = 0,
            currentSpec = m4k60,
            effectiveSupported = supported,
        )
        assertEquals(3, idleUpdated.second)
        assertEquals(m4k60, idleUpdated.third)

        val afrActiveKept = AfrDisplayController.reconcileBaselineDisplaySpec(
            baselineDisplayId = 0,
            activeDisplayId = 0,
            baselineDisplayModeId = 1,
            baselineSpec = m1080p60,
            lastAppliedDisplayModeId = 2,
            preferredDisplayModeId = 2,
            pendingTargetModeId = 0,
            currentSpec = m1080p24,
            effectiveSupported = supported,
        )
        assertEquals(1, afrActiveKept.second)
        assertEquals(m1080p60, afrActiveKept.third)
    }

    // ---- M122: Cueless MKV seek-to-0 and unaligned read prevention ----

    @Test
    fun m122_cuelessMkvSeekToZeroReturnsStartAndMissedScanNeverCallsUnalignedDelegateRead() {
        val delegateReadPositions = mutableListOf<Long>()
        var capturedSeekMap: SeekMap? = null
        val fakeDelegate = object : Extractor {
            override fun sniff(input: ExtractorInput): Boolean = true
            override fun init(output: ExtractorOutput) {
                output.seekMap(SeekMap.Unseekable(60_000_000L))
            }
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                delegateReadPositions.add(input.position)
                return Extractor.RESULT_END_OF_INPUT
            }
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val extractor = CuelessMkvExtractor(fakeDelegate)
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = error("unused")
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) {
                capturedSeekMap = seekMap
            }
        })

        // Feed a 3 MiB buffer of zeros (no Cluster marker 1F 43 B6 75) to test multi-window scan + fallback to 0.
        val payload = ByteArray(3 * 1024 * 1024)
        var pos = 0L
        var peekPos = 0L
        val fakeInput = object : ExtractorInput {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
            override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean = false
            override fun readFully(target: ByteArray, offset: Int, length: Int) = Unit
            override fun skip(length: Int): Int = 0
            override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean = false
            override fun skipFully(length: Int) = Unit
            override fun peek(target: ByteArray, offset: Int, length: Int): Int = -1
            override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
                val p = peekPos.toInt()
                if (p + length > payload.size) return false
                System.arraycopy(payload, p, target, offset, length)
                peekPos += length
                return true
            }
            override fun peekFully(target: ByteArray, offset: Int, length: Int) {
                peekFully(target, offset, length, false)
            }
            override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean = false
            override fun advancePeekPosition(length: Int) = Unit
            override fun resetPeekPosition() {
                peekPos = pos
            }
            override fun getPeekPosition(): Long = peekPos
            override fun getPosition(): Long = pos
            override fun getLength(): Long = payload.size.toLong()
            override fun <E : Throwable> setRetryPosition(position: Long, e: E) {
                throw e
            }
        }

        // Initial read at 0 captures totalLength so CuelessSeekMap becomes seekable.
        val holder = PositionHolder()
        extractor.read(fakeInput, holder)
        val seekMap = requireNotNull(capturedSeekMap)
        assertTrue(seekMap.isSeekable)
        assertEquals(SeekPoint.START, seekMap.getSeekPoints(0L).first)

        // Seek into unaligned middle offset (4096) with no Cluster markers anywhere.
        delegateReadPositions.clear()
        pos = 4096L
        peekPos = 4096L
        extractor.seek(4096L, 30_000_000L)

        // First read scans first 2 MiB window and requests RESULT_SEEK to next window (never calls delegate.read).
        val r1 = extractor.read(fakeInput, holder)
        assertEquals(Extractor.RESULT_SEEK, r1)
        assertTrue(holder.position > 4096L)
        assertTrue("delegate.read must not be called on unaligned miss", delegateReadPositions.isEmpty())

        // Second read scans remaining bytes to EOF and falls back cleanly to offset 0 via RESULT_SEEK.
        pos = holder.position
        peekPos = pos
        val r2 = extractor.read(fakeInput, holder)
        assertEquals(Extractor.RESULT_SEEK, r2)
        assertEquals(0L, holder.position)
        assertTrue("delegate.read must not be called on unaligned EOF fallback", delegateReadPositions.isEmpty())

        // The complete marker fits the first window but its size and timestamp do not.
        val boundary = 4096 + 2 * 1024 * 1024 - 4
        byteArrayOf(0x1f, 0x43, 0xb6.toByte(), 0x75, 0x83.toByte(), 0xe7.toByte(), 0x81.toByte(), 1)
            .copyInto(payload, boundary)
        pos = 4096L
        peekPos = pos
        extractor.seek(pos, 30_000_000L)
        assertEquals(Extractor.RESULT_SEEK, extractor.read(fakeInput, holder))
        pos = holder.position
        peekPos = pos
        assertEquals(Extractor.RESULT_SEEK, extractor.read(fakeInput, holder))
        assertEquals(boundary.toLong(), holder.position)
    }

    // ---- M123: KODIPROP manifest_type persistence & DASH mapping ----

    @Test
    fun m123_m3uParsesManifestTypeAndDrmResolverRestoresDashManifestFormat() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="drm1",DRM DASH Live
            #KODIPROP:inputstream.adaptive.license_type=clearkey
            #KODIPROP:inputstream.adaptive.license_key=0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210
            #KODIPROP:inputstream.adaptive.manifest_type=mpd
            https://cdn.example.invalid/live/ch1/manifest
        """.trimIndent()
        val candidates = mutableListOf<MappedChannelCandidate>()
        M3uStreamParser.parseStreaming(
            text = m3u,
            redactionCtx = UrlRedactionContext(sourceId = "src1"),
            allowPrivateLan = false,
            onCandidate = { candidates.add(it) },
        )
        assertEquals(1, candidates.size)
        val cand = candidates.first()
        assertEquals("CLEARKEY", cand.drmScheme)

        val secrets = SourceSecrets()
        val entity = ChannelEntity(
            channelId = "ch_drm_1",
            sourceId = "src1",
            streamRef = cand.streamRef,
            tvgId = "drm1",
            tvgIdLower = "drm1",
            tvgName = "DRM DASH Live",
            title = "DRM DASH Live",
            rawGroup = "Live",
            bucket = "ENTERTAINMENT",
            visibility = "VISIBLE",
            channelNumber = 1,
            logoUrl = "",
            callSign = "",
            network = "",
            canonicalKey = "drmdashlive",
            secondaryNetworkKey = "",
            fpsTier = 0,
            heightPx = 0,
            hasCatchup = false,
            catchupType = "",
            catchupDays = 0,
            catchupSource = "",
            streamUserAgent = "",
            streamReferer = "",
            normBlob = "drm dash live",
            paddedBlob = " drm dash live ",
            sortOrder = 0,
            drmScheme = cand.drmScheme,
            drmLicenseRef = cand.drmLicenseRef,
        )
        val resolved = DrmConfigResolver.resolveDrmConfig(
            channel = entity,
            secrets = secrets,
            allowPrivateLan = false,
            expandTokens = { u, _ -> u },
        )
        assertNotNull(resolved)
        assertEquals(DrmScheme.CLEARKEY, resolved!!.scheme)
        assertEquals("mpd", resolved.manifestType)
        assertEquals(StreamFormat.DASH, DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(resolved.manifestType))
        assertEquals(StreamFormat.HLS, DialbirdMediaSourceFactory.streamFormatFromDrmManifestType("hls"))
        assertNull(DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(""))

        // Legacy drmLicenseRef without manifest_type prefix stays untouched.
        assertEquals("abc:def", DrmConfigResolver.encodeLicenseRefWithManifestType("abc:def", ""))
    }

    // ---- M124: Profile-aware Dolby Vision fallback (never map Profile 5 to plain HEVC) ----

    @Test
    fun m124_dolbyVisionProfile5NeverMapsToHevcAndRoutesToLibMpvOnNonDvDisplay() {
        val dvDecoders = listOf("dv.hw")
        val hevcDecoders = listOf("hevc.hw")
        val avcDecoders = listOf("avc.hw")

        // Profiles 4, 7, 8 prepend HEVC base-layer decoders.
        for (p in listOf(4, 7, 8)) {
            assertEquals(
                listOf("hevc.hw", "dv.hw"),
                DialbirdRenderersFactory.resolveNonDvDisplayDecoderInfos(
                    dvProfile = p,
                    baseInfos = dvDecoders,
                    hevcInfosProvider = { hevcDecoders },
                    avcInfosProvider = { avcDecoders },
                ),
            )
        }
        // Profile 9 prepends AVC base-layer decoders.
        assertEquals(
            listOf("avc.hw", "dv.hw"),
            DialbirdRenderersFactory.resolveNonDvDisplayDecoderInfos(
                dvProfile = 9,
                baseInfos = dvDecoders,
                hevcInfosProvider = { hevcDecoders },
                avcInfosProvider = { avcDecoders },
            ),
        )
        // Profile 5 NEVER gets HEVC; if no DV decoder exists, returns empty so codec init fails & falls back to libmpv.
        assertEquals(
            emptyList<String>(),
            DialbirdRenderersFactory.resolveNonDvDisplayDecoderInfos(
                dvProfile = 5,
                baseInfos = emptyList(),
                hevcInfosProvider = { hevcDecoders },
                avcInfosProvider = { avcDecoders },
                isDolbyVisionDecoder = { it.startsWith("dv.") },
            ),
        )
        // Dual engine routes DV Profile 5 to libmpv on non-DV displays.
        assertTrue(
            DualEngineRoutingPolicy.shouldRouteHintsToLibMpv(
                capabilities = DeviceCapabilitySnapshot(
                    videoCodecs = emptySet(),
                    passthroughAudioCodecs = emptySet(),
                    supportsDolbyVisionDisplay = false,
                ),
                supportsH264Hi10pHardware = true,
                hasMediaTekVc1Quirk = false,
                hints = DualEngineRoutingPolicy.StreamRoutingHints(dolbyVisionProfile = 5),
            ),
        )
        assertFalse(
            DualEngineRoutingPolicy.shouldRouteHintsToLibMpv(
                capabilities = DeviceCapabilitySnapshot(
                    videoCodecs = emptySet(),
                    passthroughAudioCodecs = emptySet(),
                    supportsDolbyVisionDisplay = true,
                ),
                supportsH264Hi10pHardware = true,
                hasMediaTekVc1Quirk = false,
                hints = DualEngineRoutingPolicy.StreamRoutingHints(dolbyVisionProfile = 5),
            ),
        )
    }

    // ---- M143: AudioSink failure classification by output encoding ----

    @Test
    fun m143_pcmAudioSinkErrorIsNotClassifiedAsEncodedBitstreamFailure() {
        val pcmFormat = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).build()
        val ac3Format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).build()
        val pcmWriteErr = AudioSink.WriteException(-32, pcmFormat, false)
        val ac3WriteErr = AudioSink.WriteException(-32, ac3Format, false)

        assertFalse(DialbirdAudioCapabilities.isEncodedAudioSinkFailure(pcmWriteErr, AudioFormat.ENCODING_PCM_16BIT))
        assertTrue(DialbirdAudioCapabilities.isEncodedAudioSinkFailure(ac3WriteErr, AudioFormat.ENCODING_AC3))
        assertTrue(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_PCM_16BIT))
        assertFalse(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_E_AC3))
    }

    // ---- M191: ViewerTransport external drain handoff ----

    @Test
    fun m191_viewerTransportExternalDrainBlocksAwaitHandoffUntilComplete() = runBlocking {
        ViewerTransport.resetForTests()
        try {
            val handle = ViewerTransport.beginExternalDrain("acct_1")
            val waiter = async { ViewerTransport.awaitHandoff("acct_1") }
            delay(40L)
            assertFalse("awaitHandoff must wait while external drain is active", waiter.isCompleted)
            handle.complete()
            assertTrue("awaitHandoff must succeed after external drain completes", waiter.await())
        } finally {
            ViewerTransport.resetForTests()
        }
    }

    // ---- M253: Passthrough active requires actual device bitstream capability ----

    @Test
    fun m253_autoModeWithoutPassthroughCapabilitiesEnablesLiveTimeStretch() {
        val defaultCfg = PlayerEngineConfig(audioOutputMode = AudioOutputMode.AUTO)
        val phonePlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = defaultCfg,
            isMultiView = false,
            preferExtensionAudio = false,
            supportsJellyfinFfmpegAudio = true,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
            skipDownmixForSpatializer = false,
            hasPassthroughCapabilities = false,
        )
        assertFalse(phonePlan.bitstreamPassthroughActive)
        assertTrue(phonePlan.allowTimeStretch)

        val avrPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = defaultCfg,
            isMultiView = false,
            preferExtensionAudio = false,
            supportsJellyfinFfmpegAudio = true,
            bitstreamForceFailed = false,
            bluetoothAudioActive = false,
            skipDownmixForSpatializer = false,
            hasPassthroughCapabilities = true,
        )
        assertTrue(avrPlan.bitstreamPassthroughActive)
        assertFalse(avrPlan.allowTimeStretch)
    }
}
