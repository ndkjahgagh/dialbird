package com.dialbird.app

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.DualEngineRoutingPolicy
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V340Phase2MpvTest {

    @Test
    fun audioSpdifOmitsDtsWheneverDtsHdIsEnabledPreventingLossyCoreFallback() {
        val withBoth = setOf(
            PlexAudioPassthroughCodec.AC3,
            PlexAudioPassthroughCodec.EAC3,
            PlexAudioPassthroughCodec.EAC3_JOC,
            PlexAudioPassthroughCodec.DTS,
            PlexAudioPassthroughCodec.DTS_HD,
            PlexAudioPassthroughCodec.TRUEHD,
        )
        val spdif = MpvOptionsBuilder.buildAudioSpdifString(withBoth)
        assertEquals("ac3,eac3,dts-hd,truehd", spdif)
        val tokens = spdif.split(',')
        assertTrue("dts-hd must be present", "dts-hd" in tokens)
        assertFalse("dts must be omitted whenever dts-hd is enabled", "dts" in tokens)

        // When only DTS (without DTS-HD) is enabled, dts is kept.
        val dtsOnly = setOf(
            PlexAudioPassthroughCodec.AC3,
            PlexAudioPassthroughCodec.DTS,
        )
        assertEquals("ac3,dts", MpvOptionsBuilder.buildAudioSpdifString(dtsOnly))

        // forceTrueHd appends truehd even if not explicitly toggled in set.
        val withoutTrueHd = setOf(
            PlexAudioPassthroughCodec.AC3,
            PlexAudioPassthroughCodec.DTS_HD,
        )
        assertEquals("ac3,dts-hd,truehd", MpvOptionsBuilder.buildAudioSpdifString(withoutTrueHd, forceTrueHd = true))
    }

    @Test
    fun buildMpvOptionsIncludesPlexStabilityGuardsSubtitleFlagsAndThreeStageEarcProgression() {
        val req = ResolvedPlaybackRequest(
            url = "https://nas.example.com/movies/remux.mkv",
            userAgent = "Dialbird/3.4\r\nInjected: bad",
            headers = mapOf(
                "X-Plex-Token" to "tok123\n\u0000",
                "Referer" to "https://plex.example.com/\r\n",
            ),
        )
        val cfg = SlotPlaybackConfig(
            channelId = "plex_42",
            isLive = false,
            engineConfig = PlayerEngineConfig(
                doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
                plexAudioPassthroughCodecs = setOf(
                    PlexAudioPassthroughCodec.AC3,
                    PlexAudioPassthroughCodec.EAC3,
                    PlexAudioPassthroughCodec.DTS,
                    PlexAudioPassthroughCodec.DTS_HD,
                    PlexAudioPassthroughCodec.TRUEHD,
                ),
            ),
        )

        // Stage 1: IEC 61937 8ch 192kHz carrier
        val stage1 = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = req,
            config = cfg,
            audioAttemptStage = AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        )
        assertEquals("gpu", stage1["vo"])
        assertEquals("android", stage1["gpu-context"])
        assertEquals("yes", stage1["opengl-es"])
        assertEquals("mediacodec-copy", stage1["hwdec"])
        assertEquals("yes", stage1["target-colorspace-hint"])
        assertEquals("no", stage1["hdr-compute-peak"])
        assertEquals("yes", stage1["sub-ass"])
        assertEquals("no", stage1["sub-ass-override"])
        assertEquals("none", stage1["sub-font-provider"])
        assertEquals("0", stage1["osd-level"])
        assertEquals("yes", stage1["audio-fallback-to-null"])
        assertEquals("no", stage1["ad-lavc-downmix"])
        assertEquals("no", stage1["demuxer-mkv-probe-start-time"])
        assertEquals("lavrresample:o=[surround_mix_level=1]", stage1["af-defaults"])
        assertEquals("audiotrack,opensles", stage1["ao"])
        assertEquals("ac3,eac3,dts-hd,truehd", stage1["audio-spdif"])
        assertEquals("7.1,5.1,stereo", stage1["audio-channels"])
        assertEquals("192000", stage1["audio-samplerate"])
        assertFalse(stage1["user-agent"].orEmpty().contains('\r'))
        assertFalse(stage1["user-agent"].orEmpty().contains('\n'))
        assertEquals("X-Plex-Token: tok123", stage1["http-header-fields"])
        assertEquals("https://plex.example.com/", stage1["referrer"])

        // Stage 2: Raw direct bitstream format
        val stage2 = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = req,
            config = cfg,
            audioAttemptStage = AndroidMpvPlaybackEngine.AudioPassthroughStage.RAW_DIRECT_FORMAT,
        )
        assertEquals("ac3,eac3,dts-hd,truehd", stage2["audio-spdif"])
        assertEquals("7.1,5.1,stereo", stage2["audio-channels"])
        assertEquals("0", stage2["audio-samplerate"])

        // Stage 3: FFmpeg 9.0.1 7.1 LPCM fallback
        val stage3 = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = req,
            config = cfg,
            audioAttemptStage = AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK,
        )
        assertEquals("", stage3["audio-spdif"])
        assertEquals("7.1,5.1,stereo", stage3["audio-channels"])
        assertEquals("s24", stage3["audio-format"])

        // Verify AudioPassthroughStage progression chain
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.RAW_DIRECT_FORMAT,
            AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K.nextFallback(),
        )
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK,
            AndroidMpvPlaybackEngine.AudioPassthroughStage.RAW_DIRECT_FORMAT.nextFallback(),
        )
        assertNull(AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK.nextFallback())

        // SOFTWARE_PCM forces Stage 3 immediately even when Stage 1 is passed
        val pcmOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = req,
            config = cfg.copy(engineConfig = cfg.engineConfig.copy(audioOutputMode = AudioOutputMode.SOFTWARE_PCM)),
            audioAttemptStage = AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        )
        assertEquals("", pcmOpts["audio-spdif"])
        assertEquals("s24", pcmOpts["audio-format"])

        // FORCE_HDR10 disables DV passthrough hint & sets tone-mapping/vf
        val hdr10Opts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = req,
            config = cfg.copy(
                videoDecoderOverride = VideoDecoderMode.SOFTWARE,
                engineConfig = cfg.engineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
            ),
        )
        assertEquals("no", hdr10Opts["hwdec"])
        assertEquals("", hdr10Opts["vf"])
        assertEquals("no", hdr10Opts["target-colorspace-hint"])
        assertEquals("no", hdr10Opts["hdr-compute-peak"])
    }

    @Test
    fun rewritePlexDirectForMpvRewritesPlexDirectToIpv4WithVerifyHostAndLeavesOtherUrlsUntouched() {
        val plexDirectUrl = "https://192-168-0-50.abc123.plex.direct:32400/library/parts/1/file.mkv?X-Plex-Token=abc"
        val (rewrittenUrl, verifyHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(plexDirectUrl)
        assertEquals("https://192.168.0.50:32400/library/parts/1/file.mkv?X-Plex-Token=abc", rewrittenUrl)
        assertEquals("192-168-0-50.abc123.plex.direct", verifyHost)

        val mpvOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(url = plexDirectUrl, userAgent = "Dialbird/3.4"),
            config = SlotPlaybackConfig(channelId = "plex_1", isLive = false),
        )
        assertEquals("verifyhost=192-168-0-50.abc123.plex.direct", mpvOpts["stream-lavf-o"])

        val nonPlexUrl = "https://cdn.example.com:8443/library/parts/1/file.mkv"
        val (unchangedUrl, unchangedHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(nonPlexUrl)
        assertEquals(nonPlexUrl, unchangedUrl)
        assertNull(unchangedHost)

        val nonPlexOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(url = nonPlexUrl, userAgent = "Dialbird/3.4"),
            config = SlotPlaybackConfig(channelId = "ch_1", isLive = false),
        )
        assertNull(nonPlexOpts["stream-lavf-o"])
    }

    @Test
    fun dualEngineRoutingPolicyRoutesMultiViewDrmAndPrimaryToMedia3AndCompatibilityToLibMpv() {
        val req = ResolvedPlaybackRequest(
            url = "https://nas.example.com/media/movie.mkv",
            userAgent = "Dialbird/3.4",
            preferredEngine = PlaybackEnginePreference.AUTO,
        )
        val cfg = SlotPlaybackConfig(channelId = "plex_100", isLive = false)

        // Default AUTO and PRIMARY -> Media3
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(0, isMultiView = false, req, cfg),
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                req.copy(preferredEngine = PlaybackEnginePreference.PRIMARY),
                cfg,
            ),
        )

        // COMPATIBILITY (per-request or global engineConfig) -> libmpv
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.LIBMPV,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                req.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                cfg,
            ),
        )
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.LIBMPV,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                req,
                cfg.copy(engineConfig = PlayerEngineConfig(playbackEnginePreference = PlaybackEnginePreference.COMPATIBILITY)),
            ),
        )
        assertEquals("libmpv", DualEngineRoutingPolicy.EngineTarget.LIBMPV.backendName)

        // Multi-View -> always Media3
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = true,
                req.copy(preferredEngine = PlaybackEnginePreference.COMPATIBILITY),
                cfg.copy(isMultiView = true),
            ),
        )

        // DRM -> always Media3
        assertEquals(
            DualEngineRoutingPolicy.EngineTarget.MEDIA3,
            DualEngineRoutingPolicy.selectInitialEngine(
                0,
                isMultiView = false,
                req.copy(
                    preferredEngine = PlaybackEnginePreference.COMPATIBILITY,
                    drmConfig = DrmPlaybackConfig(scheme = DrmScheme.WIDEVINE, licenseUrl = "https://drm.example/wv"),
                ),
                cfg,
            ),
        )

        // Auto-fallback to libmpv allowed once on Media3 decoder failure, blocked on HTTP error
        assertTrue(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = req,
                config = cfg,
                event = SlotErrorEvent(isDecoderFailure = true),
                alreadyAttemptedFallback = false,
            ),
        )
        assertFalse(
            DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = 0,
                isMultiView = false,
                request = req,
                config = cfg,
                event = SlotErrorEvent(isDecoderFailure = true, httpStatusCode = 404),
                alreadyAttemptedFallback = false,
            ),
        )
    }
}
