package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.player.AssOverlayController
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.DialbirdAudioCapabilities
import com.dialbird.app.player.DynamicAdaptiveLoadControl
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PgsMergeSubtitleParserFactory
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbReadAheadBuffer
import com.suyashbelekar.exoplayerhdrutils.video.transformers.DoviStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.Hdr10PlusStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@UnstableApi
class V340Phase2Media3Test {

    private val mib = 1024 * 1024
    private val gib = 1024L * 1024L * 1024L

    // ── 1. DynamicAdaptiveLoadControl VOD_HIGH_BITRATE ring buffer budgets ──

    @Test
    fun vodHighBitrateBufferBudgets_matchDeviceRamTiers() {
        val outsideTv2Bytes = (1.86 * gib).toLong() // <= 2.0 GiB -> 64 MiB
        val tclQm8lBytes = (2.29 * gib).toLong()    // 2.0..3.0 GiB -> 112 MiB
        val pixel11Bytes = 8L * gib                 // > 3.0 GiB -> 160 MiB

        assertEquals(64 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(outsideTv2Bytes))
        assertEquals(112 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(tclQm8lBytes))
        assertEquals(160 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(pixel11Bytes))

        // Exact boundaries + unknown RAM fallback
        assertEquals(64 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(0L))
        assertEquals(64 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(-1L))
        assertEquals(64 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(2L * gib))
        assertEquals(112 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(2L * gib + 1L))
        assertEquals(112 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(3L * gib))
        assertEquals(160 * mib, DynamicAdaptiveLoadControl.vodHighBitrateBufferBytes(3L * gib + 1L))

        val tclPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = false,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 32 * mib,
            backCapBytes = 16 * mib,
            totalMemBytes = tclQm8lBytes,
        )
        assertEquals(DynamicAdaptiveLoadControl.BufferTier.VOD_HIGH_BITRATE, tclPolicy.tier)
        // DeviceProfile forward+back cap (32 + 16 = 48 MiB) must clamp the tier budget on low-RAM TV sticks.
        assertEquals(48 * mib, tclPolicy.targetBufferBytes)
        val uncappedTclPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = false,
            multiViewTileCount = 1,
            isLiveContent = false,
            liveBufferProfile = LiveBufferProfile.NORMAL,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = 128 * mib,
            backCapBytes = 64 * mib,
            totalMemBytes = tclQm8lBytes,
        )
        assertEquals(112 * mib, uncappedTclPolicy.targetBufferBytes)
        assertEquals(15_000_000L, tclPolicy.minBufferUs)
        assertEquals(45_000_000L, tclPolicy.maxBufferUs)
        assertEquals(1_500_000L, tclPolicy.bufferForPlaybackUs)
        assertEquals(3_000_000L, tclPolicy.bufferForPlaybackAfterRebufferUs)
        // H45: Unknown bitrate can overwhelm even the high-tier allocator.
        assertEquals(0L, tclPolicy.backBufferDurationUs)
        assertFalse(tclPolicy.retainBackBufferFromKeyframe)
        assertEquals(0L, uncappedTclPolicy.backBufferDurationUs)
        assertFalse(uncappedTclPolicy.retainBackBufferFromKeyframe)
        val highTier = DynamicAdaptiveLoadControl.computeVodHighBitratePolicy(8L * 1024L * mib)
        assertEquals(0L, highTier.backBufferDurationUs)
        assertFalse(highTier.retainBackBufferFromKeyframe)
    }

    // ── 2. DialbirdAudioCapabilities: codec filter, TrueHD eARC force, LPCM fallback, AAC >2ch ──

    @Test
    fun dialbirdAudioCapabilities_filtersPassthroughCodecs_andSupportsTrueHdOverride() {
        val deviceReported = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_AC3,
            C.ENCODING_E_AC3,
            C.ENCODING_E_AC3_JOC,
            C.ENCODING_DTS,
            C.ENCODING_DTS_HD,
        )

        // Filter down to only AC3 + EAC3 (DTS/DTS-HD/EAC3_JOC stripped)
        val filteredConfig = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.AUTO,
            plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3, PlexAudioPassthroughCodec.EAC3),
            forceTrueHdPassthrough = false,
        )
        val filteredSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceReported,
            deviceMaxChannelCount = 6,
            config = filteredConfig,
            bitstreamForceFailed = false,
        )
        assertFalse(filteredSpec.isPcmOnly)
        assertFalse(filteredSpec.trueHdForced)
        assertTrue(filteredSpec.supportsEncoding(C.ENCODING_AC3))
        assertTrue(filteredSpec.supportsEncoding(C.ENCODING_E_AC3))
        assertFalse(filteredSpec.supportsEncoding(C.ENCODING_E_AC3_JOC))
        assertFalse(filteredSpec.supportsEncoding(C.ENCODING_DTS))
        assertFalse(filteredSpec.supportsEncoding(C.ENCODING_DTS_HD))
        assertFalse(filteredSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))

        // TCL QM8L eARC TrueHD override: injects ENCODING_DOLBY_TRUEHD with >=8 channels when TRUEHD enabled
        val trueHdForcedConfig = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.AUTO,
            plexAudioPassthroughCodecs = setOf(
                PlexAudioPassthroughCodec.AC3,
                PlexAudioPassthroughCodec.EAC3,
                PlexAudioPassthroughCodec.TRUEHD,
            ),
            forceTrueHdPassthrough = true,
        )
        val trueHdSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceReported,
            deviceMaxChannelCount = 6,
            config = trueHdForcedConfig,
            bitstreamForceFailed = false,
        )
        assertTrue(trueHdSpec.trueHdForced)
        assertTrue(trueHdSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
        assertTrue(trueHdSpec.maxChannelCount >= 8)

        // When TRUEHD codec toggle is off, forceTrueHdPassthrough must NOT inject TrueHD
        val trueHdDisabledSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceReported,
            deviceMaxChannelCount = 6,
            config = trueHdForcedConfig.copy(
                plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3, PlexAudioPassthroughCodec.EAC3),
            ),
            bitstreamForceFailed = false,
        )
        assertFalse(trueHdDisabledSpec.trueHdForced)
        assertFalse(trueHdDisabledSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
    }

    @Test
    fun dialbirdAudioCapabilities_bitstreamForceFailed_andSoftwarePcm_fallbackTo71Lpcm() {
        val deviceReported = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_AC3,
            C.ENCODING_E_AC3,
            C.ENCODING_DOLBY_TRUEHD,
        )
        val forcedConfig = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
            plexAudioPassthroughCodecs = PlexAudioPassthroughCodec.entries.toSet(),
            forceTrueHdPassthrough = true,
        )

        val failedFallbackSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceReported,
            deviceMaxChannelCount = 8,
            config = forcedConfig,
            bitstreamForceFailed = true,
        )
        assertTrue(failedFallbackSpec.isPcmOnly)
        assertFalse(failedFallbackSpec.trueHdForced)
        assertTrue(failedFallbackSpec.supportsEncoding(C.ENCODING_PCM_16BIT))
        assertFalse(failedFallbackSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
        assertFalse(failedFallbackSpec.supportsEncoding(C.ENCODING_AC3))
        assertTrue(failedFallbackSpec.maxChannelCount >= 8)

        val softwarePcmSpec = DialbirdAudioCapabilities.resolveEffectiveAudioSpec(
            deviceEncodings = deviceReported,
            deviceMaxChannelCount = 6,
            config = forcedConfig.copy(audioOutputMode = AudioOutputMode.SOFTWARE_PCM),
            bitstreamForceFailed = false,
        )
        assertTrue(softwarePcmSpec.isPcmOnly)
        assertFalse(softwarePcmSpec.supportsEncoding(C.ENCODING_DOLBY_TRUEHD))
        assertEquals(8, softwarePcmSpec.maxChannelCount)

        // AudioSink init/write failure detection
        val fmt = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).setChannelCount(8).build()
        val initEx = AudioSink.InitializationException("AudioTrack init failed", 0, fmt, false, null)
        val writeEx = AudioSink.WriteException(-32, fmt, false)
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(initEx))
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(writeEx))
        assertTrue(DialbirdAudioCapabilities.isAudioSinkFailure(RuntimeException("wrapped", initEx)))
        assertFalse(DialbirdAudioCapabilities.isAudioSinkFailure(IOException("network timeout")))
    }

    @Test
    fun dialbirdAudioCapabilities_forcesFfmpegOnlyForMultichannelAac() {
        val aacStereo = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .build()
        val aacMono = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(1)
            .build()
        val aac51 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(6)
            .build()
        val aac71 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(8)
            .build()
        val ac351 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .build()
        val trueHd71 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_TRUEHD)
            .setChannelCount(8)
            .build()

        assertFalse(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(aacMono))
        assertFalse(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(aacStereo))
        assertTrue(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(aac51))
        assertTrue(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(aac71))
        assertFalse(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(ac351))
        assertFalse(DialbirdAudioCapabilities.shouldForceFfmpegForMultichannelAac(trueHd71))
    }

    // ── 3. PlexSmbUri & 1 MiB SmbReadAheadBuffer math ──

    @Test
    fun plexSmbUri_buildParseAndRejectsTraversalAndIllegalPaths() {
        val built = PlexSmbUri.build("Media4K", "Movies/Dune Part Two (2024)/Dune.2024.2160p.REMUX.mkv")
        assertNotNull(built)
        assertTrue(PlexSmbUri.isPlexSmbUri(built))
        val parsed = PlexSmbUri.parse(built)
        assertNotNull(parsed)
        assertEquals("Media4K", parsed!!.shareName)
        assertEquals("Movies\\Dune Part Two (2024)\\Dune.2024.2160p.REMUX.mkv", parsed.relativePath)
        assertEquals("Movies/Dune Part Two (2024)/Dune.2024.2160p.REMUX.mkv", parsed.unixRelativePath)

        // Traversal, NUL, drive letters, malformed percent encoding must all be rejected
        assertNull(PlexSmbUri.build("Media", "../secret.mkv"))
        assertNull(PlexSmbUri.build("Media", "Movies/../../etc/passwd"))
        assertNull(PlexSmbUri.build("Media", "Movies/file\u0000.mkv"))
        assertNull(PlexSmbUri.build("Media", "C:\\Movies\\film.mkv"))
        assertNull(PlexSmbUri.build("Media", "D:/Movies/film.mkv"))
        assertNull(PlexSmbUri.build("../bad", "Movies/film.mkv"))
        assertNull(PlexSmbUri.build("C:", "Movies/film.mkv"))
        assertNull(PlexSmbUri.build("", "Movies/film.mkv"))
        assertNull(PlexSmbUri.build("Media", ""))

        assertNull(PlexSmbUri.parse("http://192.168.1.10/movie.mkv"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/../secret.mkv"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/%2e%2e/secret.mkv"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/Movies/file%00.mkv"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/C:/Windows/win.ini"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/bad%ZZescape.mkv"))
        assertNull(PlexSmbUri.parse("plexsmb://Media/"))
        assertNull(PlexSmbUri.parse("plexsmb://"))

        // Read-only SMB config resolution from PlexConfig + fallback
        val plexCfg = PlexConfig(
            enabled = true,
            lanBaseUrls = listOf("https://192-168-1-50.abc123.plex.direct:32400"),
            smbUsername = "plexro",
            smbPassword = "secret",
            smbAllowUnencryptedSmb2Fallback = true,
        )
        val resolvedCfg = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig("Media4K", plexCfg)
        assertNotNull(resolvedCfg)
        assertEquals("192.168.1.50", resolvedCfg!!.host)
        assertEquals("Media4K", resolvedCfg.share)
        assertEquals("plexro", resolvedCfg.username)
        assertTrue(resolvedCfg.allowUnencryptedSmb2Fallback)

        val fallbackDvr = SmbDvrConfig(enabled = true, host = "10.0.0.20", share = "Dvr", username = "nasuser")
        val resolvedFallback = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig("Movies", null, fallbackDvr)
        assertNotNull(resolvedFallback)
        assertEquals("10.0.0.20", resolvedFallback!!.host)
        assertEquals("Movies", resolvedFallback.share)
        assertEquals("nasuser", resolvedFallback.username)
    }

    @Test
    fun smbReadAheadBuffer_1MiBSequentialReadAheadAndSeekAwareReuse() {
        val totalSize = 2 * mib + 123_456
        val backing = ByteArray(totalSize) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        var sourceReadCalls = 0

        val sourceReader: (Long, ByteArray, Int, Int) -> Int = { offset, target, targetOffset, maxLen ->
            sourceReadCalls++
            if (offset >= backing.size.toLong()) {
                0
            } else {
                // Simulate 256 KiB SMB chunk responses
                val avail = (backing.size.toLong() - offset).toInt()
                val n = minOf(maxLen, avail, 256 * 1024)
                System.arraycopy(backing, offset.toInt(), target, targetOffset, n)
                n
            }
        }

        val ring = SmbReadAheadBuffer(SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES)
        assertEquals(mib, ring.capacityBytes)

        // First 64 KiB read refills full 1 MiB window (4x256 KiB chunks = 4 source calls)
        val chunk = ByteArray(64 * 1024)
        val n1 = ring.read(0L, chunk, 0, chunk.size, refillToCapacity = true, sourceReader = sourceReader)
        assertEquals(64 * 1024, n1)
        assertEquals(4, sourceReadCalls)
        assertEquals(0L, ring.bufferStartOffset)
        assertEquals(mib, ring.bufferValidLength)
        assertArrayEquals(backing.copyOfRange(0, 64 * 1024), chunk)

        // Next 15 sequential 64 KiB reads inside the 1 MiB window must hit cache with ZERO extra source calls!
        for (i in 1 until 16) {
            val off = i.toLong() * 64 * 1024
            val n = ring.read(off, chunk, 0, chunk.size, refillToCapacity = true, sourceReader = sourceReader)
            assertEquals(64 * 1024, n)
            assertArrayEquals(backing.copyOfRange(off.toInt(), off.toInt() + chunk.size), chunk)
        }
        assertEquals(4, sourceReadCalls)

        // Backward seek inside the buffered 1 MiB window reuses buffer with ZERO source calls!
        val seekBackBuf = ByteArray(4096)
        val seekBackOffset = 12_345L
        val nb = ring.read(seekBackOffset, seekBackBuf, 0, seekBackBuf.size, refillToCapacity = true, sourceReader = sourceReader)
        assertEquals(4096, nb)
        assertEquals(4, sourceReadCalls)
        assertArrayEquals(backing.copyOfRange(12_345, 12_345 + 4096), seekBackBuf)

        // Seek past 1 MiB window triggers refill cleanly and hits EOF at tail accurately
        val tailStart = totalSize - 5000L
        val tailBuf = ByteArray(8192)
        val nt = ring.read(tailStart, tailBuf, 0, tailBuf.size, refillToCapacity = true, sourceReader = sourceReader)
        assertEquals(5000, nt)
        assertArrayEquals(backing.copyOfRange(tailStart.toInt(), totalSize), tailBuf.copyOfRange(0, 5000))

        val eof = ring.read(totalSize.toLong(), tailBuf, 0, tailBuf.size, refillToCapacity = true, sourceReader = sourceReader)
        assertEquals(-1, eof)
    }

    // ── 4. PgsMergeSubtitleParserFactory, DoviProfile7Mode -> TransformStrategy, Tunneling, ASS safety ──

    @Test
    fun pgsMergeSubtitleParserFactory_brightnessClampingAndMergeBehavior() {
        assertEquals(30, PgsMergeSubtitleParserFactory.clampBrightnessPercent(-10))
        assertEquals(30, PgsMergeSubtitleParserFactory.clampBrightnessPercent(0))
        assertEquals(30, PgsMergeSubtitleParserFactory.clampBrightnessPercent(29))
        assertEquals(30, PgsMergeSubtitleParserFactory.clampBrightnessPercent(30))
        assertEquals(70, PgsMergeSubtitleParserFactory.clampBrightnessPercent(70))
        assertEquals(100, PgsMergeSubtitleParserFactory.clampBrightnessPercent(100))
        assertEquals(100, PgsMergeSubtitleParserFactory.clampBrightnessPercent(150))

        assertEquals(0.30f, PgsMergeSubtitleParserFactory.computeBrightnessScale(10), 0.0001f)
        assertEquals(0.70f, PgsMergeSubtitleParserFactory.computeBrightnessScale(70), 0.0001f)
        assertEquals(1.00f, PgsMergeSubtitleParserFactory.computeBrightnessScale(120), 0.0001f)

        val factory = PgsMergeSubtitleParserFactory()
        val pgsFormat = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        assertTrue(factory.supportsFormat(pgsFormat))
        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, factory.getCueReplacementBehavior(pgsFormat))
        assertEquals(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE, factory.create(pgsFormat).cueReplacementBehavior)
    }

    @Test
    fun doviProfile7Mode_mapsToExpectedTransformStrategy_andTunnelingPolicy() {
        val convert = IptvPlayerPool.doviTransformStrategyFor(DoviProfile7Mode.CONVERT_TO_8_1)
        assertEquals(
            TransformStrategy(DoviStrategy.CONVERT_TO_P8, DoviStrategy.CONVERT_TO_P8, Hdr10PlusStrategy.KEEP),
            convert,
        )

        val passRaw = IptvPlayerPool.doviTransformStrategyFor(DoviProfile7Mode.PASS_RAW)
        assertNull(passRaw)

        val forceHdr10 = IptvPlayerPool.doviTransformStrategyFor(DoviProfile7Mode.FORCE_HDR10)
        assertEquals(
            TransformStrategy(DoviStrategy.DISCARD, DoviStrategy.DISCARD, Hdr10PlusStrategy.KEEP),
            forceHdr10,
        )

        // Tunneling respects explicit opt-in and is disabled when the speed processor is needed.
        val defaultCfg = PlayerEngineConfig(tunneledPlayback = false, doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1)
        assertFalse(IptvPlayerPool.shouldEnableTunneling(defaultCfg, isMultiView = false, isLiveContent = false, isTvDevice = true))
        assertFalse(com.dialbird.app.player.DialbirdAudioSinkWrapper.shouldEnableTunneling(
            defaultCfg.copy(tunneledPlayback = true), false, false, true, playbackSpeed = 1.5f,
        ))
        assertFalse(IptvPlayerPool.shouldEnableTunneling(defaultCfg, isMultiView = false, isLiveContent = true, isTvDevice = true))
        assertFalse(IptvPlayerPool.shouldEnableTunneling(defaultCfg, isMultiView = true, isLiveContent = false, isTvDevice = true))
        assertFalse(IptvPlayerPool.shouldEnableTunneling(defaultCfg.copy(doviProfile7Mode = DoviProfile7Mode.PASS_RAW), isMultiView = false, isLiveContent = false, isTvDevice = true))
        assertTrue(IptvPlayerPool.shouldEnableTunneling(defaultCfg.copy(tunneledPlayback = true), isMultiView = false, isLiveContent = true, isTvDevice = false))
    }

    @Test
    fun assOverlayController_handlesMissingNativeLibGracefullyInJvmTests() {
        val controller = AssOverlayController()
        assertFalse(controller.isTrackLoaded)
        // Native libass is absent on desktop JVM; load/render/clear/release must fail closed without throwing
        assertFalse(controller.loadAssTrack("[Script Info]\nTitle: Test\n"))
        assertFalse(controller.renderAtTimeMs(1_000L))
        controller.clear()
        controller.release()
        assertFalse(controller.isTrackLoaded)
    }
}
