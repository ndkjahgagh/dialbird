package com.dialbird.app.player

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SharedMpvCoreTest {

    @Test
    fun unifiedSchemeAllowlistIncludesRtspsAndRtmpsAndRejectsUnsafeSchemes() {
        assertTrue("rtsps" in SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES)
        assertTrue("rtmps" in SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES)

        val allowed = listOf(
            "http://example.com/live.ts",
            "HTTPS://example.com/live.m3u8",
            "smb://nas.local/media/movie.mkv",
            "plexsmb://media/Movies/film.mkv",
            "udp://239.0.0.1:5000",
            "rtp://239.0.0.2:5004",
            "rtsp://cam.local:554/stream1",
            "rtsps://secure.example.com:322/live",
            "rtmp://live.example.com/app/key",
            "rtmps://ingest.example.com/app/key",
            "srt://edge.example.com:9000",
        )
        for (url in allowed) {
            assertTrue("Expected allowed URL: $url", SharedMpvStreamSecurity.isAllowedRemotePlaybackUrl(url))
        }

        val blocked = listOf(
            "",
            "   ",
            "/etc/passwd",
            "file:///etc/passwd",
            "content://com.dialbird.app.provider/video/1",
            "edl://!new_stream;file:///etc/passwd",
            "lavfi://testsrc",
            "fd://0",
            "pipe://0",
            "ftp://example.com/file.mkv",
            "javascript:alert(1)",
            "https://example.com/stream.m3u8\nload-unsafe-playlists=yes",
        )
        for (url in blocked) {
            assertFalse("Expected blocked URL: $url", SharedMpvStreamSecurity.isAllowedRemotePlaybackUrl(url))
        }
    }

    @Test
    fun tlsCaBundleRequirementAndLavfWhitelistsCoverRtspsRtmpsAndHttps() {
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtsps://stream.example.com:322/live", usingHttpProxy = false))
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtmps://ingest.example.com/app/key", usingHttpProxy = false))
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtsps://stream.example.com:322/live", usingHttpProxy = true))
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("https://cdn.example.com/live.m3u8", usingHttpProxy = false))
        assertFalse(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("https://cdn.example.com/live.m3u8", usingHttpProxy = true))
        assertFalse(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtsp://192.168.1.50:554/live", usingHttpProxy = false))

        val rtspsDemux = SharedMpvStreamSecurity.buildRuntimeDemuxerLavfOptions("rtsps://cam.example.com:322/live", false)
        assertTrue("tls" in SharedMpvStreamSecurity.ffmpegProtocolWhitelist("rtsps://cam.example.com:322/live", false))
        assertTrue("enable_drefs=0" in rtspsDemux)
        assertTrue("follow_redirects=0" in rtspsDemux)

        val rtmpsStream = SharedMpvStreamSecurity.buildRuntimeStreamLavfOptions("rtmps://ingest.example.com/app/key", false)
        assertTrue("follow_redirects=0" in rtmpsStream)
        assertTrue("rtmps" in rtmpsStream)

        val baseSec = SharedMpvStreamSecurity.buildBaseMpvSecurityOptions("/tmp/ca.pem", includeDefaultLavfWhitelists = true)
        assertEquals("yes", baseSec["tls-verify"])
        assertEquals("no", baseSec["load-unsafe-playlists"])
        assertEquals("no", baseSec["ordered-chapters"])
        assertEquals("no", baseSec["input-default-bindings"])
        assertEquals("no", baseSec["ytdl"])
        assertEquals("/tmp/ca.pem", baseSec["tls-ca-file"])
        assertEquals("protocol_whitelist=[http,tcp,crypto,data]", baseSec["demuxer-lavf-o"])
    }

    @Test
    fun authorityPercentDecodingAllowedRootsClearKeyAndLogParsersWork() {
        val parsed = SharedMpvStreamSecurity.parseNetworkAuthority("rtsps://user:p%40ss@[2001:db8::1]:322/live?a=1")
        assertNotNull(parsed)
        assertEquals("rtsps", parsed!!.scheme)
        assertEquals("user:p%40ss@", parsed.userInfoPrefix)
        assertEquals("2001:db8::1", parsed.host)
        assertEquals("322", parsed.portText)
        assertEquals("/live?a=1", parsed.tail)

        assertNull(SharedMpvStreamSecurity.parseNetworkAuthority("rtsp://host:99999/live"))
        assertNull(SharedMpvStreamSecurity.parseNetworkAuthority("rtsp://host\\evil/live"))

        assertEquals("My Film (4K).mkv", SharedMpvStreamSecurity.decodePercentEncodedUtf8("My%20Film%20%284K%29.mkv"))
        assertNull(SharedMpvStreamSecurity.decodePercentEncodedUtf8("bad%2"))
        assertNull(SharedMpvStreamSecurity.decodePercentEncodedUtf8("bad%ZZ"))
        assertNull(SharedMpvStreamSecurity.decodePercentEncodedUtf8("bad%FF%FE"))

        val tempRoot = Files.createTempDirectory("dialbird-root-test-").toFile()
        try {
            val allowedDir = File(tempRoot, "recordings").apply { mkdirs() }
            val insideFile = File(allowedDir, "clip.ts")
            val escapedFile = File(allowedDir, "../outside.ts")
            assertTrue(SharedMpvStreamSecurity.isWithinAllowedRoots(insideFile, listOf(allowedDir)))
            assertFalse(SharedMpvStreamSecurity.isWithinAllowedRoots(escapedFile, listOf(allowedDir)))
        } finally {
            tempRoot.deleteRecursively()
        }

        assertEquals("0123456789abcdef0123456789abcdef", SharedMpvStreamSecurity.normalizeClearKeyHex("01234567-89ab-cdef-0123-456789abcdef"))
        assertNull(SharedMpvStreamSecurity.normalizeClearKeyHex("invalid-key"))
        assertEquals(403, SharedMpvStreamSecurity.parseHttpStatusFromMpvLog("[ffmpeg] HTTP error 403 Forbidden"))
        assertNull(SharedMpvStreamSecurity.parseHttpStatusFromMpvLog("HTTP/1.1 200 OK"))
        assertNotNull(SharedMpvStreamSecurity.parseTlsErrorFromMpvLog("ffmpeg/tls", 20, "mbedtls: certificate verify failed"))
    }

    @Test
    fun sharedHdrClassificationToneMappingPictureAndSceneMaxLatchWork() {
        // Strict transfer mode (Desktop): BT.2020 with SDR gamma stays SDR
        val sdrBt2020 = SharedMpvHdrUtils.classifyHdr(
            primaries = "bt.2020",
            gamma = "bt.1886",
            strictTransferMode = true,
        )
        assertEquals("SDR", sdrBt2020.hdrFormat)
        assertFalse(sdrBt2020.hdr10PlusPresent)

        // Android hint mode: dhdr10-plus="yes" -> HDR10+, dav1.10.06 -> DV P10
        val hdr10Plus = SharedMpvHdrUtils.classifyHdr(
            primaries = "bt.2020",
            gamma = "pq",
            dynamicHdr10Plus = "yes",
            strictTransferMode = false,
        )
        assertEquals("HDR10+", hdr10Plus.hdrFormat)
        assertTrue(hdr10Plus.hdr10PlusPresent)

        val dv10 = SharedMpvHdrUtils.classifyHdr(
            colormatrix = "dolbyvision",
            videoCodec = "dav1.10.06",
            strictTransferMode = false,
        )
        assertEquals("Dolby Vision", dv10.hdrFormat)
        assertEquals(10, dv10.dolbyVisionProfile)

        // Detailed vs compact Atmos labels
        val (detailedAtmos, _) = SharedMpvHdrUtils.classifyAudioObjectAndImax(
            audioCodec = "truehd",
            audioTrackTitle = "Dolby TrueHD Atmos",
            detailedAtmosLabels = true,
        )
        assertEquals("Dolby Atmos (TrueHD)", detailedAtmos)
        val (compactAtmos, _) = SharedMpvHdrUtils.classifyAudioObjectAndImax(
            audioCodec = "eac3",
            audioCodecDescription = "E-AC-3 JOC / Dolby Atmos",
            detailedAtmosLabels = false,
        )
        assertEquals("Dolby Atmos", compactAtmos)

        // Tone-mapping & picture adjustment formatting
        val hdr10Opts = SharedMpvHdrUtils.buildHdrToneMappingOptions(DoviProfile7Mode.FORCE_HDR10, includeAutoToneMapping = true)
        assertEquals("no", hdr10Opts["target-colorspace-hint"])
        assertEquals("bt.2446a", hdr10Opts["tone-mapping"])
        val dvOpts = SharedMpvHdrUtils.buildHdrToneMappingOptions(DoviProfile7Mode.CONVERT_TO_8_1, includeAutoToneMapping = true)
        assertEquals("yes", dvOpts["target-colorspace-hint"])
        assertEquals("auto", dvOpts["tone-mapping"])

        val picOpts = SharedMpvHdrUtils.buildPictureAdjustmentOptions(
            PictureAdjustments(contrast = 120, brightness = -10, sharpen = 0.75f),
            onlyNonDefault = true,
        )
        assertEquals("100", picOpts["contrast"])
        assertEquals("-10", picOpts["brightness"])
        assertEquals("0.75", picOpts["sharpen"])
        assertNull(picOpts["hue"])

        // SceneMaxLatch fires only on edge transitions per generation
        val latch = MpvSceneMaxLatch()
        assertFalse(latch.onComponentUpdate("video-params/scene-max-r", 0.0, gen = 1L))
        assertTrue(latch.onComponentUpdate("video-params/scene-max-r", 420.0, gen = 1L))
        assertFalse(latch.onComponentUpdate("video-params/scene-max-g", 410.0, gen = 1L))
        assertTrue(latch.hasPositiveSceneMax)
        assertTrue(latch.onComponentUpdate("video-params/scene-max-r", 500.0, gen = 2L))
    }

    @Test
    fun sharedMpvOptionsSpdifCaptionStyleStreamFormatAndDispatcherWork() = runBlocking {
        val spdif = SharedMpvOptions.buildAudioSpdifString(
            codecs = setOf(
                PlexAudioPassthroughCodec.AC3,
                PlexAudioPassthroughCodec.DTS,
                PlexAudioPassthroughCodec.DTS_HD,
                PlexAudioPassthroughCodec.TRUEHD,
            ),
        )
        assertEquals("ac3,dts-hd,truehd", spdif)
        assertEquals("", SharedMpvOptions.buildAudioSpdifString(setOf(PlexAudioPassthroughCodec.AC3), bluetoothAudioActive = true))

        assertEquals("clean", SharedMpvOptions.sanitizeMpvOptionValue(" clean\r\n\u0000 "))
        assertEquals("%5%a,b=c", SharedMpvOptions.encodeMpvKeyValueListValue("a,b=c"))
        assertEquals("bwdif=mode=send_field:deint=interlaced,d3d11vpp", SharedMpvOptions.buildVideoFilterChain(true, true, listOf("d3d11vpp")))

        val captionOpts = SharedMpvOptions.buildMpvCaptionStyleOptions(CaptionStylePrefs(), subtitleDimmingFactor = 0.5f)
        assertEquals("0.500/0.500/0.500/1.000", captionOpts["sub-color"])

        assertEquals(StreamFormat.HLS, SharedMpvOptions.guessStreamFormat("https://cdn.example.com/a/stream.m3u8?tok=1", isLive = true))
        assertEquals(StreamFormat.PROGRESSIVE_TS, SharedMpvOptions.guessStreamFormat("https://cdn.example.com/live/u/p/123", isLive = true))

        val bufferingState = SharedMpvOptions.applyCacheBufferingChange(
            st = PlayerSlotState(slotId = 0, status = SlotPlaybackStatus.READY, playWhenReady = true, hasMediaItem = true),
            buffering = true,
            isEdge = true,
        )
        assertEquals(SlotPlaybackStatus.BUFFERING, bufferingState.status)
        assertFalse(bufferingState.isPlaying)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dispatcher = SharedMpvSlotCommandDispatcher(scope)
            val order = CopyOnWriteArrayList<Int>()
            val done = CountDownLatch(3)
            dispatcher.enqueue { delay(20); order.add(1); done.countDown() }
            dispatcher.enqueue { order.add(2); done.countDown() }
            dispatcher.enqueue { order.add(3); done.countDown() }
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(1, 2, 3), order)
            dispatcher.close()
            assertFalse(dispatcher.enqueue { order.add(4) })
        } finally {
            scope.cancel()
        }
    }
}
