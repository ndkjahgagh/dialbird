package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.player.DialbirdCaptionLeadOffsetTextRenderer
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class Wave5EHboMaxResiliencyTest {

    // -------------------------------------------------------------------------
    // 1. In-Engine Resolution Step-Down on CODEC_EXHAUSTED / Decoder OOM
    // -------------------------------------------------------------------------

    @Test
    fun codecStepDownTargetsPinnedMedia3PathsAndExhaustsTiersInOrder() {
        val plainAutoRequest = ResolvedPlaybackRequest(
            url = "https://cdn.example/live.m3u8",
            userAgent = "DialbirdTest/1.0",
            preferredEngine = PlaybackEnginePreference.AUTO,
        )
        val pinnedPrimaryRequest = plainAutoRequest.copy(
            preferredEngine = PlaybackEnginePreference.PRIMARY,
        )
        val drmRequest = plainAutoRequest.copy(
            drmConfig = DrmPlaybackConfig(
                scheme = DrmScheme.WIDEVINE,
                licenseUrl = "https://license.example/wv",
            ),
        )

        // Public live manifests cannot auto-route. A public progressive movie can.
        assertFalse(IptvPlayerPool.isMedia3PinnedForCodecStepDown(
            0, false, plainAutoRequest.copy(url = "https://cdn.example/movie.mp4"), PlayerEngineConfig(),
        ))
        assertTrue(IptvPlayerPool.isMedia3PinnedForCodecStepDown(
            0, false, plainAutoRequest.copy(url = "https://cdn.example/channel.ts"), PlayerEngineConfig(), isLive = true,
        ))
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 0,
                isMultiView = false,
                request = plainAutoRequest,
                engineConfig = PlayerEngineConfig(playbackEnginePreference = PlaybackEnginePreference.AUTO),
            ),
        )

        // Multi-View, secondary slots, DRM, and non-AUTO preference are Media3-pinned.
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 0,
                isMultiView = true,
                request = plainAutoRequest,
                engineConfig = PlayerEngineConfig(),
            ),
        )
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 1,
                isMultiView = false,
                request = plainAutoRequest,
                engineConfig = PlayerEngineConfig(),
            ),
        )
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 0,
                isMultiView = false,
                request = drmRequest,
                engineConfig = PlayerEngineConfig(),
            ),
        )
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 0,
                isMultiView = false,
                request = pinnedPrimaryRequest,
                engineConfig = PlayerEngineConfig(),
            ),
        )
        assertTrue(
            IptvPlayerPool.isMedia3PinnedForCodecStepDown(
                slotIndex = 0,
                isMultiView = false,
                request = plainAutoRequest,
                engineConfig = PlayerEngineConfig(playbackEnginePreference = PlaybackEnginePreference.PRIMARY),
            ),
        )

        // 4K -> 1080p@60 -> 720p@30 -> 480p@30 -> null (exhausted)
        val t1 = IptvPlayerPool.nextResolutionStepDownTier(
            currentTier = null,
            observedHeight = 2160,
            isMultiView = false,
        )
        assertEquals(IptvPlayerPool.VideoResolutionTier.FHD_1080P, t1)
        assertEquals(1920, t1!!.maxWidth)
        assertEquals(1080, t1.maxHeight)
        assertEquals(60, t1.maxFps)

        val t2 = IptvPlayerPool.nextResolutionStepDownTier(currentTier = t1)
        assertEquals(IptvPlayerPool.VideoResolutionTier.HD_720P, t2)
        assertEquals(1280, t2!!.maxWidth)
        assertEquals(720, t2.maxHeight)
        assertEquals(30, t2.maxFps)

        val t3 = IptvPlayerPool.nextResolutionStepDownTier(currentTier = t2)
        assertEquals(IptvPlayerPool.VideoResolutionTier.SD_480P, t3)
        assertEquals(854, t3!!.maxWidth)
        assertEquals(480, t3.maxHeight)
        assertEquals(30, t3.maxFps)

        assertNull(IptvPlayerPool.nextResolutionStepDownTier(currentTier = t3))

        // Multi-View (capped at 1080p initially) skips 2160p/1080p and steps straight to 720p@30.
        assertEquals(
            IptvPlayerPool.VideoResolutionTier.HD_720P,
            IptvPlayerPool.nextResolutionStepDownTier(
                currentTier = null,
                observedHeight = 0,
                isMultiView = true,
            ),
        )
        assertNull(
            IptvPlayerPool.nextResolutionStepDownTier(
                currentTier = null,
                observedHeight = 480,
                isMultiView = false,
            ),
        )
    }

    @Test
    fun codecStepDownPreservesVodPlayheadAndDetectsDecoderOom() {
        assertEquals(
            42_500L,
            IptvPlayerPool.resolveCodecStepDownResumePositionMs(
                isLive = false,
                currentPositionMs = 42_500L,
                lastPositionMs = 10_000L,
                lastStartPositionMs = 5_000L,
            ),
        )
        assertEquals(
            18_000L,
            IptvPlayerPool.resolveCodecStepDownResumePositionMs(
                isLive = false,
                currentPositionMs = 0L,
                lastPositionMs = 18_000L,
                lastStartPositionMs = 5_000L,
            ),
        )
        assertEquals(
            C.TIME_UNSET,
            IptvPlayerPool.resolveCodecStepDownResumePositionMs(
                isLive = true,
                currentPositionMs = 42_500L,
                lastPositionMs = 18_000L,
                lastStartPositionMs = 5_000L,
            ),
        )

        val oomError = OutOfMemoryError("Decoder surface buffer allocation failed")
        assertTrue(
            IptvPlayerPool.isCodecResourceExhausted(
                error = oomError,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isAudioError = false,
                isHttpError = false,
            ),
        )
        assertEquals(
            PlaybackErrorCode.CODEC_EXHAUSTED,
            IptvPlayerPool.classifyErrorCode(oomError),
        )
    }

    // -------------------------------------------------------------------------
    // 2. Mid-Segment ABR Abandonment (shouldCancelChunkLoad)
    // -------------------------------------------------------------------------

    @Test
    fun adaptiveChunkCancellationPureGuardEnforcesAllThresholds() {
        // Stalled >3.5s, <50% loaded, <4s buffered, lower variant available -> cancel.
        assertTrue(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 3_600L,
                bytesLoaded = 400_000L,
                contentLengthBytes = 1_000_000L,
                bufferedAheadUs = 2_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Safe no-op when no lower bitrate rendition is available (single-bitrate TS or lowest tier).
        assertFalse(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 5_000L,
                bytesLoaded = 100_000L,
                contentLengthBytes = 1_000_000L,
                bufferedAheadUs = 1_000_000L,
                hasLowerBitrateAlternative = false,
            ),
        )

        // Do not cancel if elapsed load time has not exceeded 3.5s threshold.
        assertFalse(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 3_500L,
                bytesLoaded = 100_000L,
                contentLengthBytes = 1_000_000L,
                bufferedAheadUs = 1_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Do not cancel if chunk is already >=50% downloaded.
        assertFalse(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 5_000L,
                bytesLoaded = 500_000L,
                contentLengthBytes = 1_000_000L,
                bufferedAheadUs = 1_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Do not cancel if buffered duration ahead meets safety floor (>=4s).
        assertFalse(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 5_000L,
                bytesLoaded = 100_000L,
                contentLengthBytes = 1_000_000L,
                bufferedAheadUs = 4_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Unknown content length still cancels when stalled with low buffer and lower variant.
        assertTrue(
            IptvPlayerPool.shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = 4_000L,
                bytesLoaded = 64_000L,
                contentLengthBytes = C.LENGTH_UNSET.toLong(),
                bufferedAheadUs = 1_500_000L,
                hasLowerBitrateAlternative = true,
            ),
        )
    }

    @Test
    fun adaptiveChunkAbandonmentTrackerCancelsStalledChunksAndResetsPerLoadTask() {
        var elapsedMs = 10_000L
        val tracker = DialbirdMediaSourceFactory.DialbirdAdaptiveChunkAbandonmentTracker { elapsedMs }

        // First observation for taskId=101 records start time -> returns false.
        assertFalse(
            tracker.shouldCancel(
                loadTaskId = 101L,
                isMediaChunk = true,
                bytesLoaded = 200_000L,
                contentLengthBytes = 1_000_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 2_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Still under 3.5s -> false.
        elapsedMs += 3_000L
        assertFalse(
            tracker.shouldCancel(
                loadTaskId = 101L,
                isMediaChunk = true,
                bytesLoaded = 200_000L,
                contentLengthBytes = 1_000_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 2_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Past 3.5s, 20% loaded, 2s buffered ahead, lower bitrate available -> cancels!
        elapsedMs += 600L
        assertTrue(
            tracker.shouldCancel(
                loadTaskId = 101L,
                isMediaChunk = true,
                bytesLoaded = 200_000L,
                contentLengthBytes = 1_000_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 2_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // New loadTaskId=102 starts fresh timer -> returns false initially.
        assertFalse(
            tracker.shouldCancel(
                loadTaskId = 102L,
                isMediaChunk = true,
                bytesLoaded = 50_000L,
                contentLengthBytes = 1_000_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 2_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )

        // Lowest-bitrate / single-bitrate TS (hasLowerBitrateAlternative = false) -> never cancels.
        elapsedMs += 5_000L
        assertFalse(
            tracker.shouldCancel(
                loadTaskId = 102L,
                isMediaChunk = true,
                bytesLoaded = 50_000L,
                contentLengthBytes = 1_000_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 1_000_000L,
                hasLowerBitrateAlternative = false,
            ),
        )

        // Non-media chunk (e.g. initialization segment) -> never cancels.
        assertFalse(
            tracker.shouldCancel(
                loadTaskId = 102L,
                isMediaChunk = false,
                bytesLoaded = 1_000L,
                contentLengthBytes = 10_000L,
                playbackPositionUs = 0L,
                bufferedEndUs = 1_000_000L,
                hasLowerBitrateAlternative = true,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 3. Container/Track Fallback & Non-Fatal Subtitle Render Guard
    // -------------------------------------------------------------------------

    @Test
    fun failFastPolicyRequestsTrackFallbackOnParserExceptionWhenAlternativeExists() {
        val policy = IptvPlayerPool.FailFastLoadErrorHandlingPolicy(maxRetryCount = 2, retryDelayMs = 400L)
        val dummyLoad = newDummyLoadEventInfo()
        val dummyMedia = MediaLoadData(C.DATA_TYPE_MEDIA)

        val directParserEx = ParserException.createForMalformedContainer("bad atom", null)
        val wrappedParserEx = IOException("wrapper", ParserException.createForMalformedManifest("bad m3u8", null))
        val nonParserIoEx = IOException("socket reset")

        val trackAvailable = LoadErrorHandlingPolicy.FallbackOptions(1, 0, 3, 1)
        val noTrackAvailable = LoadErrorHandlingPolicy.FallbackOptions(1, 0, 1, 0)

        val directSelection = policy.getFallbackSelectionFor(
            trackAvailable,
            LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoad, dummyMedia, directParserEx, 1),
        )
        assertNotNull(directSelection)
        assertEquals(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK, directSelection!!.type)
        assertEquals(60_000L, directSelection.exclusionDurationMs)

        val wrappedSelection = policy.getFallbackSelectionFor(
            trackAvailable,
            LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoad, dummyMedia, wrappedParserEx, 1),
        )
        assertNotNull(wrappedSelection)
        assertEquals(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK, wrappedSelection!!.type)
        assertEquals(60_000L, wrappedSelection.exclusionDurationMs)

        // No alternate track available -> delegates to super (null).
        assertNull(
            policy.getFallbackSelectionFor(
                noTrackAvailable,
                LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoad, dummyMedia, directParserEx, 1),
            ),
        )

        // Generic IOException -> delegates to super (null).
        assertNull(
            policy.getFallbackSelectionFor(
                trackAvailable,
                LoadErrorHandlingPolicy.LoadErrorInfo(dummyLoad, dummyMedia, nonParserIoEx, 1),
            ),
        )
    }

    @Test
    fun captionLeadOffsetTextRendererIsolatesRuntimeExceptionsAndRateLimitsWarnings() {
        val streamGen = AtomicLong(1L)
        val warnings = mutableListOf<String>()
        val renderedPositions = mutableListOf<Long>()
        var throwOnRender: RuntimeException? = IllegalStateException("corrupt WebVTT cue")

        val fakeDelegate = Proxy.newProxyInstance(
            Renderer::class.java.classLoader,
            arrayOf(Renderer::class.java),
        ) { _, method, args ->
            when (method.name) {
                "render" -> {
                    renderedPositions += args!![0] as Long
                    throwOnRender?.let { throw it }
                    null
                }
                "disable", "reset" -> null
                "getName" -> "FakeTextRenderer"
                "getTrackType" -> C.TRACK_TYPE_TEXT
                "getState" -> Renderer.STATE_STARTED
                "isReady", "isEnded", "hasReadStreamToEnd", "isCurrentStreamFinal",
                "supportsResetPositionWithoutKeyFrameReset" -> false
                "getReadingPositionUs", "getDurationToProgressUs" -> 0L
                else -> null
            }
        } as Renderer

        val offsetRef = AtomicLong(-250_000L) // -250ms lead
        val wrapper = DialbirdCaptionLeadOffsetTextRenderer(
            delegate = fakeDelegate,
            captionOffsetUsRef = offsetRef,
            slotIndex = 0,
            streamGenProvider = { streamGen.get() },
            warnLogger = { msg, _ -> warnings += msg },
        )

        // Multiple failing render() calls in streamGen=1 must be caught and logged only once.
        wrapper.render(1_000_000L, 0L)
        wrapper.render(1_016_000L, 16_000L)
        wrapper.render(1_033_000L, 33_000L)
        assertEquals(listOf(1_250_000L, 1_266_000L, 1_283_000L), renderedPositions)
        assertEquals(1, warnings.size)

        // New stream generation resets rate-limiting for the new stream.
        streamGen.set(2L)
        throwOnRender = RuntimeException("unexpected subtitle parser NPE")
        wrapper.render(2_000_000L, 0L)
        wrapper.render(2_016_000L, 16_000L)
        assertEquals(2, warnings.size)

        // Disabling/resetting renderer also resets rate-limiting for the same generation.
        wrapper.disable()
        wrapper.render(3_000_000L, 0L)
        assertEquals(3, warnings.size)
    }

    // -------------------------------------------------------------------------
    // 4. Android TV Watch Next / Preview Dismissal Broadcast Handling
    // -------------------------------------------------------------------------

    @Test
    fun watchNextAndPreviewDismissalPrunesLruAndRespectsReplayUnDismissal() {
        // Bounded LRU eviction & expired timestamp pruning.
        val merged = TvHomeChannelPublisher.pruneAndMergeDismissedMap(
            existing = mapOf(
                "replay:expired" to 1_000L,
                "replay:older" to 90_000L,
                "replay:newer" to 95_000L,
            ),
            keysToAdd = listOf("recording:latest"),
            dismissedAtMs = 100_000L,
            maxEntries = 2,
            maxAgeMs = 50_000L,
            nowMs = 100_000L,
        )
        assertEquals(setOf("recording:latest", "replay:newer"), merged.keys)

        // Watch Next filtering suppresses dismissed items unless played again (updatedAt > dismissedAt).
        val items = listOf(
            PlaybackProgressEntity(
                itemKey = "replay:r1",
                itemType = "replay",
                itemId = "r1",
                title = "Dismissed Game",
                positionMs = 120_000L,
                durationMs = 600_000L,
                updatedAtEpochMs = 5_000L,
            ),
            PlaybackProgressEntity(
                itemKey = "recording:rec2",
                itemType = "recording",
                itemId = "rec2",
                title = "Replayed DVR",
                positionMs = 200_000L,
                durationMs = 600_000L,
                updatedAtEpochMs = 12_000L,
            ),
            PlaybackProgressEntity(
                itemKey = "recording:rec3",
                itemType = "recording",
                itemId = "rec3",
                title = "Fresh DVR",
                positionMs = 150_000L,
                durationMs = 600_000L,
                updatedAtEpochMs = 8_000L,
            ),
        )
        val dismissedAtByKey = mapOf(
            "replay:r1" to 6_000L, // dismissed after 5_000L -> hidden
            "recording:rec2" to 10_000L, // played again at 12_000L > 10_000L -> visible!
        )
        val eligible = TvHomeChannelPublisher.selectEligibleWatchNextItems(
            items = items,
            dismissedAtByKey = dismissedAtByKey,
        )
        assertEquals(listOf("recording:rec2", "recording:rec3"), eligible.map { it.itemKey })

        // Plex Watch Next filtering suppresses dismissed ratingKey or server-scoped plex key.
        val plexItems = listOf(
            PlexMediaItem(ratingKey = "101", key = "/library/metadata/101", type = "movie", title = "Dismissed Movie", viewOffsetMs = 100_000L, durationMs = 1_000_000L),
            PlexMediaItem(ratingKey = "202", key = "/library/metadata/202", type = "episode", title = "Next Ep", grandparentTitle = "Show", viewOffsetMs = 0L, durationMs = 1_000_000L),
        )
        val plexEligible = TvHomeChannelPublisher.selectEligiblePlexWatchNextItems(
            items = plexItems,
            rules = ParentRules(),
            dismissedAtByKey = mapOf("plex:srv-1:101" to 5_000L),
            serverMachineId = "srv-1",
        )
        assertEquals(listOf("202"), plexEligible.map { it.ratingKey })

        // Playback ID matching clears Watch Next, Plex, catchup, and Home Preview dismissals.
        val existingDismissed = setOf(
            "replay:r1",
            "plex:srv-1:101",
            "catchup:ch5:1700000000",
            "ch:ch5",
            "recording:unrelated",
        )
        assertEquals(
            setOf("replay:r1"),
            TvHomeChannelPublisher.matchingDismissalKeysForPlaybackId("r1", existingDismissed),
        )
        assertEquals(
            setOf("plex:srv-1:101"),
            TvHomeChannelPublisher.matchingDismissalKeysForPlaybackId("101", existingDismissed),
        )
        assertEquals(
            setOf("catchup:ch5:1700000000", "ch:ch5"),
            TvHomeChannelPublisher.matchingDismissalKeysForPlaybackId("ch5", existingDismissed),
        )
        assertEquals(
            "plex:srv-1:101",
            TvHomeChannelPublisher.resolveProviderIdFromDeepLinkTarget(
                TvHomeChannelPublisher.DeepLinkTarget.Plex("srv-1", "101"),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 5. Fire TV Stick 4K Max (AFTKA) hev1 hdr-static-info & HEVC/DV max-input-size
    // -------------------------------------------------------------------------

    @Test
    fun aftkaHev1QuirkAndHevcDvMaxInputSizeGuardAreScopedCleanly() {
        val hev1Format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hev1.2.4.L153.B0")
            .setWidth(3840)
            .setHeight(2160)
            .build()
        val hvc1Format = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L153.B0")
            .setWidth(3840)
            .setHeight(2160)
            .build()
        val dvFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.05.06")
            .setWidth(3840)
            .setHeight(2160)
            .build()
        val avcFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setCodecs("avc1.640028")
            .setWidth(1920)
            .setHeight(1080)
            .build()

        assertTrue(IptvPlayerPool.isFireTvStick4kMax("AFTKA"))
        assertTrue(IptvPlayerPool.isFireTvStick4kMax("aftka"))
        assertFalse(IptvPlayerPool.isFireTvStick4kMax("SHIELD Android TV"))

        // Only AFTKA + video/hevc + hev1 strips hdr-static-info.
        assertTrue(IptvPlayerPool.shouldStripHdrStaticInfoForQuirk("AFTKA", hev1Format))
        assertFalse(IptvPlayerPool.shouldStripHdrStaticInfoForQuirk("AFTKA", hvc1Format))
        assertFalse(IptvPlayerPool.shouldStripHdrStaticInfoForQuirk("AFTKA", avcFormat))
        assertFalse(IptvPlayerPool.shouldStripHdrStaticInfoForQuirk("SHIELD Android TV", hev1Format))

        // HEVC & DV receive safe max-input-size headroom (1.5x / floor).
        val hevcMax = IptvPlayerPool.computeGuardedCodecMaxValues(
            codecName = "c2.mtk.hevc.decoder",
            format = hev1Format,
            baseWidth = 3840,
            baseHeight = 2160,
            baseInputSize = 3_110_400,
            deviceModel = "AFTKA",
        )
        assertEquals(3840, hevcMax.width)
        assertEquals(2160, hevcMax.height)
        assertTrue(hevcMax.inputSize >= 4_665_600)

        val dvMax = IptvPlayerPool.computeGuardedCodecMaxValues(
            codecName = "c2.dolby.vision.decoder",
            format = dvFormat,
            baseWidth = 3840,
            baseHeight = 2160,
            baseInputSize = 3_110_400,
            deviceModel = "AFTKA",
        )
        assertTrue(dvMax.inputSize >= 4_665_600)

        // AFTKA with unset baseInputSize (-1) still gets safe HEVC floor.
        val aftkaUnsetMax = IptvPlayerPool.computeGuardedCodecMaxValues(
            codecName = "OMX.MTK.VIDEO.DECODER.HEVC",
            format = hev1Format,
            baseWidth = 3840,
            baseHeight = 2160,
            baseInputSize = Format.NO_VALUE,
            deviceModel = "AFTKA",
        )
        assertTrue(aftkaUnsetMax.inputSize >= 4_147_200)

        // Existing Amlogic AVC floor preserved; non-HEVC/DV inputSize untouched.
        val amlogicAvcMax = IptvPlayerPool.computeGuardedCodecMaxValues(
            codecName = "OMX.amlogic.avc.decoder.awesome",
            format = avcFormat,
            baseWidth = 1280,
            baseHeight = 720,
            baseInputSize = 691_200,
            deviceModel = "AFTKA",
        )
        assertEquals(1920, amlogicAvcMax.width)
        assertEquals(1089, amlogicAvcMax.height)
        assertEquals(691_200, amlogicAvcMax.inputSize)
    }

    private fun newDummyLoadEventInfo(): LoadEventInfo {
        val ctor = LoadEventInfo::class.java.getConstructor(
            Long::class.javaPrimitiveType,
            androidx.media3.datasource.DataSpec::class.java,
            android.net.Uri::class.java,
            Map::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        )
        return ctor.newInstance(1L, null, null, emptyMap<String, List<String>>(), 0L, 0L, 0L)
    }
}
