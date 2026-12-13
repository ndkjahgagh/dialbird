package com.dialbird.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegDecoderException
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastMediaPayload
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.i18n.toAndroidRes
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AndroidCaBundleExporter
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.BroadcastLoudnessAudioProcessor
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.MpvSerialExecutor
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.SlotLifecycleCoordinator
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbReadSession
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.AndroidCastBridge
import com.dialbird.app.vm.core.AndroidStorePlatformHost
import com.dialbird.app.vm.core.AndroidVodDownloadPlatformHost
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.assertNotEquals
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class V340RemediationAndroidTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. BroadcastLoudnessAudioProcessor: unaligned 6-ch PCM-16 & PCM-Float32
    // -------------------------------------------------------------------------

    @Test
    fun broadcastLoudnessAudioProcessor_unalignedSixChannelPcm16FlushesAllBytesAcrossChunks() {
        val processor = BroadcastLoudnessAudioProcessor(
            modeProvider = { BroadcastLoudnessMode.STANDARD },
            gainPercentProvider = { 120 },
        )
        val outFormat = processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(6, outFormat.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFormat.encoding)
        processor.flush()
        assertTrue(processor.isConfiguredAndReady())
        assertTrue(processor.isActive)

        // 6 channels * 2 bytes/sample = 12 bytes/frame.
        // 4096 bytes = 341 * 12 + 4 residual bytes. Across 3 chunks: 12288 bytes = 1024 frames exact.
        val chunkBytes = 4096
        val totalChunks = 3
        val totalOutputBytes = ArrayList<Byte>(chunkBytes * totalChunks)

        repeat(totalChunks) { chunkIdx ->
            val input = ByteBuffer.allocate(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until chunkBytes / 2) {
                val sample = (((chunkIdx * 2048 + i) % 200) - 100) * 16
                input.putShort(sample.toShort())
            }
            input.flip()
            processor.queueInput(input)
            assertEquals("Every input byte must be consumed on chunk $chunkIdx", 0, input.remaining())

            val out = processor.output
            val bytes = ByteArray(out.remaining())
            out.get(bytes)
            for (b in bytes) totalOutputBytes.add(b)
        }

        assertEquals(chunkBytes * totalChunks, totalOutputBytes.size)
        assertTrue(processor.isDspActive)
        assertTrue(processor.measuredAppliedGainDb > 0f)
    }

    @Test
    fun broadcastLoudnessAudioProcessor_unalignedSixChannelPcm16PassThroughAndSubFrameChunks() {
        val processor = BroadcastLoudnessAudioProcessor(
            modeProvider = { BroadcastLoudnessMode.OFF },
            gainPercentProvider = { 100 },
        )
        processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        processor.flush()

        val expectedAll = ByteArray(12_288) { idx -> (idx * 31 and 0xFF).toByte() }
        val actualAll = ArrayList<Byte>(expectedAll.size)

        // Feed 3 unaligned 4096-byte chunks in OFF/100% pass-through mode.
        for (c in 0 until 3) {
            val slice = ByteBuffer.wrap(expectedAll, c * 4096, 4096).order(ByteOrder.LITTLE_ENDIAN)
            processor.queueInput(slice)
            assertEquals(0, slice.remaining())
            val out = processor.output
            val got = ByteArray(out.remaining())
            out.get(got)
            for (b in got) actualAll.add(b)
        }
        assertArrayEquals(expectedAll, actualAll.toByteArray())
        assertFalse(processor.isDspActive)

        // Feed sub-frame 4 bytes then 8 bytes -> 0 bytes then 12 bytes (1 full 6-ch frame).
        processor.flush()
        val tail4 = ByteBuffer.wrap(expectedAll.copyOfRange(0, 4)).order(ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(tail4)
        assertEquals(0, tail4.remaining())
        assertEquals(0, processor.output.remaining())

        val tail8 = ByteBuffer.wrap(expectedAll.copyOfRange(4, 12)).order(ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(tail8)
        assertEquals(0, tail8.remaining())
        val outFrame = processor.output
        assertEquals(12, outFrame.remaining())
        val gotFrame = ByteArray(12)
        outFrame.get(gotFrame)
        assertArrayEquals(expectedAll.copyOfRange(0, 12), gotFrame)
    }

    @Test
    fun broadcastLoudnessAudioProcessor_pcmFloat32ProcessesAndLimitsWithoutSkipping() {
        val processor = BroadcastLoudnessAudioProcessor(
            modeProvider = { BroadcastLoudnessMode.NIGHT },
            gainPercentProvider = { 130 },
        )
        val outFormat = processor.configure(AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT))
        assertEquals(C.ENCODING_PCM_FLOAT, outFormat.encoding)
        assertEquals(6, outFormat.channelCount)
        processor.flush()

        // 6 channels * 4 bytes/float = 24 bytes/frame. 4096 = 170 * 24 + 16 residual bytes.
        val chunkBytes = 4096
        val totalChunks = 3
        val collected = ByteBuffer.allocate(chunkBytes * totalChunks).order(ByteOrder.LITTLE_ENDIAN)

        repeat(totalChunks) { chunkIdx ->
            val input = ByteBuffer.allocate(chunkBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until chunkBytes / 4) {
                val value = if ((chunkIdx + i) % 19 == 0) 0.95f else 0.05f
                input.putFloat(value)
            }
            input.flip()
            processor.queueInput(input)
            assertEquals(0, input.remaining())

            val out = processor.output
            collected.put(out)
        }

        collected.flip()
        assertEquals(chunkBytes * totalChunks, collected.remaining())
        assertTrue(processor.isDspActive)
        assertTrue(processor.measuredAppliedGainDb > 0f)

        var nonZeroCount = 0
        while (collected.hasRemaining()) {
            val s = collected.getFloat()
            assertTrue("Output float sample must be finite: $s", s.isFinite())
            assertTrue("Output float sample must stay within [-1, 1]: $s", s in -1.0f..1.0f)
            if (s != 0f) nonZeroCount++
        }
        assertTrue(nonZeroCount > 0)
    }

    // -------------------------------------------------------------------------
    // 2. FfmpegAudioDecoder: empty & truncated initializationData handling
    // -------------------------------------------------------------------------

    @Test
    fun ffmpegAudioDecoder_emptyAndTruncatedInitializationDataNeverThrowsIndexOutOfBounds() {
        val codecs = listOf(
            MimeTypes.AUDIO_AAC,
            MimeTypes.AUDIO_OPUS,
            MimeTypes.AUDIO_ALAC,
            MimeTypes.AUDIO_VORBIS,
            MimeTypes.AUDIO_FLAC,
        )
        val inputs = listOf(
            emptyList(),
            listOf(ByteArray(0)),
            listOf(byteArrayOf(0x66, 0x4C)), // truncated "fLaC" prefix
            listOf(byteArrayOf(0x00, 0x00, 0x00, 0x22, 0x01)), // truncated FLAC STREAMINFO
        )

        // Native libffmpegJNI is absent on JVM, so verify real extraData parsing directly across
        // all codec/input combinations (exercising production bounds guards without relying on
        // unmocked android.util.Log stubs to pass) and confirm constructor fails closed.
        val getExtraData = FfmpegAudioDecoder::class.java.getDeclaredMethod(
            "getExtraData",
            String::class.java,
            List::class.java,
        ).apply { isAccessible = true }

        fun callGetExtraData(mime: String, initData: List<ByteArray>?): ByteArray? = try {
            getExtraData.invoke(null, mime, initData) as ByteArray?
        } catch (ite: InvocationTargetException) {
            throw ite.targetException
        }

        // Verify all codec/input combinations never throw IndexOutOfBoundsException during extraData parsing.
        for (mime in codecs) {
            for (initData in inputs) {
                try {
                    callGetExtraData(mime, initData)
                } catch (_: FfmpegDecoderException) {
                    // Expected for ALAC/Vorbis missing mandatory headers.
                }
            }
        }

        assertNull(callGetExtraData(MimeTypes.AUDIO_AAC, emptyList()))
        assertNull(callGetExtraData(MimeTypes.AUDIO_OPUS, emptyList()))
        assertArrayEquals(byteArrayOf(0x11, 0x22), callGetExtraData(MimeTypes.AUDIO_AAC, listOf(byteArrayOf(0x11, 0x22))))

        // ALAC empty -> FfmpegDecoderException; short cookie -> wrapped 12+N atom.
        try {
            callGetExtraData(MimeTypes.AUDIO_ALAC, emptyList())
            fail("Expected FfmpegDecoderException for empty ALAC initializationData")
        } catch (_: FfmpegDecoderException) {
        }
        val alacShort = callGetExtraData(MimeTypes.AUDIO_ALAC, listOf(byteArrayOf(1, 2)))
        assertNotNull(alacShort)
        assertEquals(14, alacShort!!.size)

        // Vorbis <2 entries -> FfmpegDecoderException; 2 short/empty entries -> packed cleanly.
        for (badVorbis in listOf(emptyList(), listOf(byteArrayOf(1, 2, 3)))) {
            try {
                callGetExtraData(MimeTypes.AUDIO_VORBIS, badVorbis)
                fail("Expected FfmpegDecoderException for Vorbis initializationData size=${badVorbis.size}")
            } catch (_: FfmpegDecoderException) {
            }
        }
        val vorbisPacked = callGetExtraData(MimeTypes.AUDIO_VORBIS, listOf(byteArrayOf(), byteArrayOf(9)))
        assertNotNull(vorbisPacked)
        assertEquals(7, vorbisPacked!!.size)

        // FLAC empty / truncated -> null cleanly without IndexOutOfBoundsException.
        assertNull(callGetExtraData(MimeTypes.AUDIO_FLAC, emptyList()))
        assertNull(callGetExtraData(MimeTypes.AUDIO_FLAC, listOf(ByteArray(0))))
        assertNull(callGetExtraData(MimeTypes.AUDIO_FLAC, listOf(byteArrayOf(0x66, 0x4C, 0x61, 0x43))))
        assertNull(callGetExtraData(MimeTypes.AUDIO_FLAC, listOf(byteArrayOf(0x00, 0x00, 0x00, 0x22, 0x7F))))

        // FLAC valid 34-byte STREAMINFO extracts cleanly.
        val validFlac = ByteArray(4 + 4 + 34).apply {
            this[0] = 'f'.code.toByte()
            this[1] = 'L'.code.toByte()
            this[2] = 'a'.code.toByte()
            this[3] = 'C'.code.toByte()
            this[7] = 34
            this[8] = 0x10
            this[41] = 0x55
        }
        val extractedFlac = callGetExtraData(MimeTypes.AUDIO_FLAC, listOf(validFlac))
        assertNotNull(extractedFlac)
        assertEquals(34, extractedFlac!!.size)
        assertEquals(0x10.toByte(), extractedFlac[0])
        assertEquals(0x55.toByte(), extractedFlac[33])
    }

    // -------------------------------------------------------------------------
    // 3. MpvStreamSecurity + AndroidMpvPlaybackEngine + SMB Loopback
    // -------------------------------------------------------------------------

    @Test
    fun mpvStreamSecurity_crossOriginRedirectStripsAuthCookiePlexAndEmbyHeaders() {
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        try {
            val capturedTargets = ArrayList<Pair<String, Set<String>>>()
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    capturedTargets.add(req.url.toString() to req.headers.names().map { it.lowercase() }.toSet())
                    if (req.url.host == "plex.example.com") {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://cdn.otherdomain.invalid/stream.mkv")
                            .body("".toResponseBody())
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("".toResponseBody())
                            .build()
                    }
                }
                .build()

            val request = ResolvedPlaybackRequest(
                url = "https://plex.example.com/library/parts/1/file.mkv",
                userAgent = "Dialbird/3.4.0",
                headers = mapOf(
                    "Authorization" to "Bearer jwt-123",
                    "Cookie" to "sid=secret",
                    "X-Plex-Token" to "plex-secret",
                    "X-Emby-Token" to "emby-secret",
                    "X-Emby-Authorization" to """MediaBrowser Client="Dialbird", Token="emby-auth"""",
                    "X-MediaBrowser-Token" to "mb-secret",
                    "X-Api-Key" to "api-secret",
                    "X-Auth-Token" to "auth-secret",
                    "Accept" to "*/*",
                ),
            )

            val result = MpvStreamSecurity.resolveAuthenticatedRedirects(request, httpClient = client)
            assertTrue(result is MpvStreamSecurity.RedirectResolutionResult.Success)
            val success = result as MpvStreamSecurity.RedirectResolutionResult.Success
            assertTrue(success.strippedCrossOriginHeaders)
            assertEquals("https://cdn.otherdomain.invalid/stream.mkv", success.request.url)
            assertEquals(mapOf("Accept" to "*/*"), success.request.headers)

            val cdnHeaders = capturedTargets.last { it.first.startsWith("https://cdn.otherdomain.invalid") }.second
            for (sensitive in MpvStreamSecurity.SENSITIVE_AUTH_HEADER_NAMES) {
                assertFalse("Sensitive header $sensitive leaked cross-origin", sensitive in cdnHeaders)
            }

            // HTTPS -> HTTP downgrade with credentials must fail closed when strict HTTPS is enabled.
            val downgradeClient = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "http://cdn.otherdomain.invalid/stream.mkv")
                        .body("".toResponseBody())
                        .build()
                }
                .build()
            val blocked = MpvStreamSecurity.resolveAuthenticatedRedirects(request, httpClient = downgradeClient)
            assertTrue(blocked is MpvStreamSecurity.RedirectResolutionResult.Blocked)
            assertTrue((blocked as MpvStreamSecurity.RedirectResolutionResult.Blocked).cause is CredentialTransportException)
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }
    }

    @Test
    fun mpvStreamSecurity_isAllowedPlaybackUrlRequiresVerifiedFlagForFileAndContent() {
        assertFalse(MpvStreamSecurity.isAllowedPlaybackUrl("file:///data/user/0/com.dialbird.app/files/downloads/a.mkv"))
        assertFalse(MpvStreamSecurity.isAllowedPlaybackUrl("content://com.dialbird.app.provider/item/1"))
        assertTrue(
            MpvStreamSecurity.isAllowedPlaybackUrl(
                "file:///data/user/0/com.dialbird.app/files/downloads/a.mkv",
                isVerifiedLocalFile = true,
            ),
        )
        assertTrue(
            MpvStreamSecurity.isAllowedPlaybackUrl(
                "content://com.dialbird.app.provider/item/1",
                isVerifiedLocalFile = true,
            ),
        )
        assertTrue(MpvStreamSecurity.isAllowedPlaybackUrl("plexsmb://Media/Movies/film.mkv"))
        assertTrue(MpvStreamSecurity.isAllowedPlaybackUrl("smb://192.168.1.50/Media/Movies/film.mkv"))
    }

    @Test
    fun androidMpvOptions_lengthPrefixedHeadersPreserveCommaValuesAndUtf8ByteLengths() {
        val embyValue = """MediaBrowser Client="Dialbird", Device="Café 客厅 TV", DeviceId="id-1", Version="3.4.0", Token="t,1""""
        val plexValue = "tok,with,commas,Café-東京"
        val request = ResolvedPlaybackRequest(
            url = "https://stream.example.com/movie.mkv",
            userAgent = "Dialbird/3.4.0",
            headers = linkedMapOf(
                "X-Emby-Authorization" to embyValue,
                "X-Plex-Token" to plexValue,
            ),
        )
        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = request,
            config = SlotPlaybackConfig(channelId = "vod-1", isLive = false),
        )
        val encoded = opts["http-header-fields"].orEmpty()
        // RFC 9110 header sanitization strips non-ASCII characters while preserving comma-delimited values
        // and exact %<byteLen>% framing (matching Desktop V340RemediationDesktopTest).
        val expectedFirstHeader = "X-Emby-Authorization: ${StreamUrlResolver.sanitizeHeaderValue(embyValue)}"
        val expectedSecondHeader = "X-Plex-Token: ${StreamUrlResolver.sanitizeHeaderValue(plexValue)}"
        val expectedFirstByteLen = expectedFirstHeader.toByteArray(Charsets.UTF_8).size
        assertTrue(
            "Expected byte-length prefix %$expectedFirstByteLen%, got: $encoded",
            encoded.startsWith("%$expectedFirstByteLen%"),
        )
        assertEquals(
            listOf(expectedFirstHeader, expectedSecondHeader),
            parseMpvLengthPrefixedList(encoded),
        )

        // Genuine multi-byte UTF-8 value (UTF-8 byte count > String.length) in mpv key/value-list encoding
        val utf8Value = "sid=Café-客厅-東京,flag=1"
        val utf8BytesLen = utf8Value.toByteArray(Charsets.UTF_8).size
        assertTrue("Fixture must have multi-byte UTF-8 length > char count", utf8BytesLen > utf8Value.length)
        val encodedUtf8 = MpvOptionsBuilder.encodeMpvKeyValueListValue(utf8Value)
        assertTrue(
            "Expected UTF-8 byte-length prefix %$utf8BytesLen%, got: $encodedUtf8",
            encodedUtf8.startsWith("%$utf8BytesLen%"),
        )
        assertEquals(listOf(utf8Value), parseMpvLengthPrefixedList(encodedUtf8))
    }

    @Test
    fun mpvOpenCancellation_cleansUpLifecycleAndNativeExecutorWithoutPostDestroyCalls() {
        val coordinator = SlotLifecycleCoordinator()
        val openToken = coordinator.beginOpen(slotId = 0)
        assertTrue(coordinator.isOpenStillCurrent(0, openToken))

        // Simulate releaseSlot() / cancellation occurring before open completes.
        val releaseToken = coordinator.beginReleaseSlot(0)
        assertFalse(coordinator.isOpenStillCurrent(0, openToken))
        assertTrue(coordinator.shouldExecuteReleaseSlot(0, releaseToken))

        val executor = MpvSerialExecutor(slotId = 0, prepGen = 1L)
        val quiesced = AtomicBoolean(false)
        val destroyed = AtomicBoolean(false)
        val postDestroyRan = AtomicBoolean(false)

        assertTrue(
            executor.dispose(
                quiesce = { quiesced.set(true) },
                destroy = { destroyed.set(true) },
            ),
        )
        assertTrue(executor.awaitDestroy(2_000L))
        assertTrue(quiesced.get())
        assertTrue(destroyed.get())
        assertFalse(executor.submit { postDestroyRan.set(true) })
        assertNull(executor.querySync { postDestroyRan.set(true); 1 })
        assertFalse(postDestroyRan.get())
    }

    @Test
    fun smbLoopbackProxy_routesPlexSmbAndLanSmbCleanlyAndRevokesRoute() = runTest {
        val payload = "MKV-HEADER-0123456789ABCDEF".encodeToByteArray()
        val session = object : SmbReadSession {
            override val fileLength: Long get() = payload.size.toLong()
            override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                if (offset >= payload.size) return 0
                val n = minOf(length, (payload.size - offset).toInt())
                System.arraycopy(payload, offset.toInt(), dst, dstOffset, n)
                return n
            }
            override fun close() {}
        }
        val plexCfg = PlexConfig(enabled = true, smbHostOverride = "192.168.1.50", smbUsername = "u", smbPassword = "p")

        SmbLoopbackHttpProxy(sessionOpener = { _, _ -> session }).use { proxy ->
            for (smbUri in listOf(
                "plexsmb://Media/Movies/Dune.mkv",
                "smb://192.168.1.50/Media/Movies/Dune.mkv",
            )) {
                val probe = PlexSmbProber.probeOffMain(
                    uriString = smbUri,
                    plexConfigProvider = { plexCfg },
                    sessionOpener = { _, _ -> session },
                )
                assertTrue("Expected Reachable for $smbUri", probe is PlexSmbProbeResult.Reachable)
                val parsed = PlexSmbUri.parseAnySmbUri(smbUri)!!
                val cfg = PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = plexCfg,
                    uriHostOverride = parsed.hostOverride,
                )!!
                val proxyUrl = proxy.registerTarget(cfg, parsed.relativePath)!!
                assertTrue(proxyUrl.startsWith("http://127.0.0.1:"))

                val conn = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2_000
                    readTimeout = 2_000
                }
                assertEquals(200, conn.responseCode)
                assertArrayEquals(payload, conn.inputStream.use { it.readBytes() })
                conn.disconnect()

                proxy.revokeUrl(proxyUrl)
                val afterRevoke = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2_000
                    readTimeout = 2_000
                }
                assertEquals(404, afterRevoke.responseCode)
                afterRevoke.disconnect()
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. RecordingService: grace-bounded finalization & state helpers
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun recordingService_graceFinalizationAndInitialStateWorkCleanly() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val service = RecordingService()
            assertNull(service.onBind(null))
            assertFalse(RecordingService.hasRunningRecordings())
            assertFalse(RecordingService.isRunning("rec-overlap"))
            assertEquals(0L, RecordingService.activeBytesWritten("rec-overlap"))

            val task1 = CompletableDeferred<Unit>().apply { complete(Unit) }
            val task2 = CompletableDeferred<Unit>().apply { complete(Unit) }
            assertTrue(RecordingService.awaitFinalizationsWithinGrace(listOf(task1, task2), graceMs = 200L))

            val stalledTask = CompletableDeferred<Unit>()
            assertFalse(RecordingService.awaitFinalizationsWithinGrace(listOf(task1, stalledTask), graceMs = 30L))
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // 5. AndroidStorePlatformHost & AndroidVodDownloadPlatformHost
    // -------------------------------------------------------------------------

    @Test
    fun androidStorePlatformHost_detectsHandheldPipAndQueriesEpgRefreshHoursPref() {
        val prefs = InMemorySharedPreferences(
            initialInts = mapOf("epg_refresh_hours" to 12),
        )
        val pipPm = TestPackageManager(
            setOf(
                PackageManager.FEATURE_TOUCHSCREEN,
                PackageManager.FEATURE_PICTURE_IN_PICTURE,
            ),
        )
        val noPipPm = TestPackageManager(
            setOf(PackageManager.FEATURE_TOUCHSCREEN),
        )

        val handheldWithPipApp = TestApplication(
            pm = pipPm,
            prefs = prefs,
            filesRoot = tempFolder.root,
        )
        val hostWithPip = AndroidStorePlatformHost(handheldWithPipApp, SavedStateHandle())
        assertFalse(hostWithPip.isTvDevice())
        assertTrue(hostWithPip.supportsHandheldPip())

        val handheldNoPipApp = TestApplication(
            pm = noPipPm,
            prefs = prefs,
            filesRoot = tempFolder.root,
        )
        val hostNoPip = AndroidStorePlatformHost(handheldNoPipApp, SavedStateHandle())
        assertFalse(hostNoPip.isTvDevice())
        assertFalse(hostNoPip.supportsHandheldPip())

        // Verify onEnabledAppModulesChanged writes module flags and maps "epg_refresh_hours"
        // before WorkManager.getInstance() (which is uninitialized in pure JVM unit tests).
        try {
            hostWithPip.onEnabledAppModulesChanged(
                EnabledAppModules(
                    iptvLive = true,
                    sportsHub = true,
                    dvrRecordings = false,
                    iptvVod = true,
                    plex = false,
                    jellyfin = false,
                ),
            )
        } catch (_: IllegalStateException) {
            // Expected on pure JVM when WorkManager is not initialized.
        }

        assertTrue(prefs.getBoolean(PeriodicSyncWorker.PREF_MODULE_IPTV_LIVE, false))
        assertTrue(prefs.getBoolean(PeriodicSyncWorker.PREF_MODULE_SPORTS, false))
        assertFalse(prefs.getBoolean(PeriodicSyncWorker.PREF_MODULE_DVR, true))
        assertFalse(prefs.getBoolean(PeriodicSyncWorker.PREF_MODULE_PLEX, true))
        assertTrue("epg_refresh_hours" in prefs.queriedIntKeys)
        assertEquals(12, prefs.getInt("epg_refresh_hours", BackgroundSyncPolicy.DEFAULT_INTERVAL_HOURS))
    }

    @Test
    fun androidVodDownloadPlatformHost_deleteLocalFileEnforcesCanonicalPathContainment() {
        val root = tempFolder.newFolder("app_root")
        val app = TestApplication(
            pm = TestPackageManager(emptySet()),
            prefs = InMemorySharedPreferences(),
            filesRoot = root,
        )
        val host = AndroidVodDownloadPlatformHost(app)
        val downloadsPath = host.downloadsDirPath()
        assertNotNull(downloadsPath)
        val downloadsDir = File(downloadsPath!!)
        assertTrue(downloadsDir.isDirectory)

        val validFile = File(downloadsDir, "episode1.mkv").apply { writeText("media") }
        val outsideFile = File(root, "outside_secret.txt").apply { writeText("keep") }
        val siblingPrefixDir = File(root, "downloads_sibling").apply { mkdirs() }
        val siblingPrefixFile = File(siblingPrefixDir, "sibling.mkv").apply { writeText("keep-sibling") }

        // Blank, root dir, ../ traversal, external path, and sibling-prefix path must all be rejected.
        assertFalse(host.deleteLocalFile(""))
        assertFalse(host.deleteLocalFile("   "))
        assertFalse(host.deleteLocalFile(downloadsDir.absolutePath))
        assertFalse(host.deleteLocalFile("${downloadsDir.absolutePath}/../outside_secret.txt"))
        assertFalse(host.deleteLocalFile(outsideFile.absolutePath))
        assertFalse(host.deleteLocalFile(siblingPrefixFile.absolutePath))
        assertTrue(outsideFile.exists())
        assertTrue(siblingPrefixFile.exists())

        // File inside canonical downloads dir deletes cleanly.
        assertTrue(host.deleteLocalFile(validFile.absolutePath))
        assertFalse(validFile.exists())
        // Non-existent file inside canonical downloads dir returns true cleanly.
        assertTrue(host.deleteLocalFile(File(downloadsDir, "already_gone.mkv").absolutePath))
    }

    @Test
    fun resolvedPlaybackRequest_materializeAsyncAndIptvPlayerPoolHelperHandleSuspendPortalLinks() = runBlocking {
        // Suspend-only portal link (resolvePortalLink == null) must materialize cleanly via IptvPlayerPool helper.
        val suspendOnly = ResolvedPlaybackRequest(
            url = "",
            userAgent = "Dialbird/3.4",
            resolvePortalLink = null,
            resolvePortalLinkSuspend = {
                yield()
                ResolvedPlaybackRequest(
                    url = "https://cdn.example.com/live/channel42.m3u8",
                    userAgent = "Dialbird/3.4",
                )
            },
        )
        val helperResult = IptvPlayerPool.materializePortalRequest(suspendOnly)
        assertTrue(helperResult.isSuccess)
        assertEquals("https://cdn.example.com/live/channel42.m3u8", helperResult.getOrThrow().url)

        // Direct request without resolvers passes through unchanged.
        val directReq = ResolvedPlaybackRequest(
            url = "https://cdn.example.com/direct.ts",
            userAgent = "Dialbird/3.4",
        )
        val directResult = IptvPlayerPool.materializePortalRequest(directReq)
        assertTrue(directResult.isSuccess)
        assertEquals(directReq, directResult.getOrThrow())

        // Failing suspend resolver returns failure Result cleanly.
        val failingSuspend = ResolvedPlaybackRequest(
            url = "",
            userAgent = "Dialbird/3.4",
            resolvePortalLinkSuspend = { error("portal unavailable") },
        )
        val failureResult = IptvPlayerPool.materializePortalRequest(failingSuspend)
        assertTrue(failureResult.isFailure)
    }

    @Test
    fun androidCaBundleExporter_excludesUserInstalledCasByDefaultWhilePreservingSystemCas() = runBlocking {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val sampleCerts = tmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }
            .distinctBy { it.serialNumber to it.subjectX500Principal }
            .take(2)
        assertEquals("JDK truststore must supply at least 2 distinct sample certs", 2, sampleCerts.size)

        val systemCert = sampleCerts[0]
        val userCert = sampleCerts[1]
        val emptyApex = tempFolder.newFolder("ca_empty_apex")
        val emptySystem = tempFolder.newFolder("ca_empty_sys")
        val mixedKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("system:0001", systemCert)
            setCertificateEntry("user:custom-proxy", userCert)
        }

        // Default includeUserCAs = false excludes "user:*" while keeping "system:*"
        val defaultOut = File(tempFolder.newFolder("ca_out_default"), "cacerts.pem")
        val defaultExporter = AndroidCaBundleExporter(
            outputFile = defaultOut,
            apexConscryptDir = emptyApex,
            systemCacertsDir = emptySystem,
            androidKeyStoreProvider = { mixedKeyStore },
        )
        val defaultRes = defaultExporter.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
        assertTrue(defaultRes.usedAndroidCaStore)
        assertEquals(1, defaultRes.certificateCount)
        val parsedDefault = CertificateFactory.getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(defaultOut.readBytes()))
            .filterIsInstance<X509Certificate>()
        assertEquals(listOf(systemCert.serialNumber), parsedDefault.map { it.serialNumber })

        // Explicit includeUserCAs = true includes both system and user CAs
        val optInOut = File(tempFolder.newFolder("ca_out_user"), "cacerts.pem")
        val optInExporter = AndroidCaBundleExporter(
            outputFile = optInOut,
            apexConscryptDir = emptyApex,
            systemCacertsDir = emptySystem,
            androidKeyStoreProvider = { mixedKeyStore },
            includeUserCAs = true,
        )
        val optInRes = optInExporter.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
        assertEquals(2, optInRes.certificateCount)

        // When only a "user:*" cert exists and includeUserCAs = false, exporter fails closed
        val userOnlyKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("user:only-user-ca", userCert)
        }
        val failOut = File(tempFolder.newFolder("ca_out_fail"), "cacerts.pem")
        val failExporter = AndroidCaBundleExporter(
            outputFile = failOut,
            apexConscryptDir = emptyApex,
            systemCacertsDir = emptySystem,
            androidKeyStoreProvider = { userOnlyKeyStore },
        )
        assertTrue(failExporter.ensureCaBundlePem() is AndroidCaBundleExporter.CaBundleResult.Failure)
    }

    // -------------------------------------------------------------------------
    // 6. Wave 6B: Diagnostics Redaction, AndroidLocaleSupport, AndroidCastBridge & MainActivity
    // -------------------------------------------------------------------------

    @Test
    fun playbackDiagnosticsClipboardFormatter_preservesMediaCodecNamesWhileRedactingHostsIpsUncAndCreds() {
        for (decoderName in listOf("HW (c2.qti.hevc.decoder)", "SW (OMX.google.aac.decoder)", "OMX.MTK.VIDEO.DECODER.AVC")) {
            val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
                appVersion = "3.4.0",
                category = PlaybackFailureCategory.DECODER,
                errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
                httpStatusCode = 502,
                errorSummary = "Decoder $decoderName failed on https://alice:secretPass@cdn.provider.example:8443/live/1.ts " +
                    "v4=198.51.100.42:8080 v6=[fd00::1234]:8443 bare6=2001:db8::42 unc=\\\\fileserver\\dvr\\rec.ts " +
                    "host=nas.local Authorization: Bearer tok_secret_99",
                diag = StreamDiagnosticsSnapshot(
                    videoWidth = 3840,
                    videoHeight = 2160,
                    frameRate = 59.94f,
                    videoMime = "video/hevc",
                    videoCodec = "HEVC",
                    videoBitrateKbps = 18_500,
                    audioMime = "audio/eac3",
                    audioChannels = 6,
                    audioSampleRateHz = 48_000,
                    bufferedDurationMs = 2_400L,
                    droppedFrames = 0,
                    decoderMode = decoderName,
                    isLive = true,
                    playbackSpeed = 1.0f,
                ),
                fallbackDecoderMode = "HARDWARE",
                audioOutputMode = "AUTO",
                loudnessMode = "STANDARD",
                nowMs = 1_700_000_000_000L,
            )
            assertTrue("Expected MediaCodec name '$decoderName' preserved in:\n$summary", summary.contains(decoderName))
            for (secret in listOf("alice", "secretPass", "cdn.provider.example", "198.51.100.42", "fd00::1234", "2001:db8::42", "fileserver", "nas.local", "tok_secret_99")) {
                assertFalse("Leaked sensitive detail '$secret' in:\n$summary", summary.contains(secret))
            }
            assertTrue(summary.contains("[redacted]"))
            val tsLine = summary.lineSequence().first { it.startsWith("Timestamp:") }
            assertFalse("Timestamp must not be mangled as IPv6: $tsLine", tsLine.contains("[redacted]"))
        }
    }

    @Test
    fun androidLocaleSupport_mapsAllVmStringAndPluralKeysCleanly() {
        val newlyAddedKeys = listOf(
            VmStringKey.ERR_DATABASE_INTEGRITY_WARNING,
            VmStringKey.ERR_DVR_MODULE_DISABLED,
            VmStringKey.ERR_MODULE_DISABLED,
            VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE,
            VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY,
            VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE,
            VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL,
            VmStringKey.ERR_VOD_PLAYBACK_PARENTAL,
            VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED,
            VmStringKey.PROFILE_ERR_INCORRECT_PIN,
            VmStringKey.PROFILE_ERR_KIDS_EXIT_PIN,
            VmStringKey.PROFILE_ERR_UNLOCK_MANAGE,
            VmStringKey.VOD_DOWNLOAD_COMPLETED,
            VmStringKey.VOD_DOWNLOAD_FAILED,
        )
        for (key in newlyAddedKeys) {
            assertNotEquals("Expected valid string res for $key", 0, key.toAndroidRes())
        }
        val mappedStringIds = VmStringKey.entries.map { it to it.toAndroidRes() }
        assertTrue(mappedStringIds.all { it.second != 0 })
        assertEquals(VmStringKey.entries.size, mappedStringIds.map { it.second }.toSet().size)

        val mappedPluralIds = VmPluralKey.entries.map { it to it.toAndroidRes() }
        assertTrue(mappedPluralIds.all { it.second != 0 })
        assertEquals(VmPluralKey.entries.size, mappedPluralIds.map { it.second }.toSet().size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun androidCastBridge_usesDirectCastStoreOpsForPlexHandoffAndParentalRelock() = runBlocking {
        ViewerTransport.resetForTests()
        val mainExec = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cast-bridge-test-main") }
        val testDispatcher = mainExec.asCoroutineDispatcher()
        Dispatchers.setMain(testDispatcher)
        val bridgeScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val uiFlow = MutableStateFlow(
                MainUiState(
                    plex = PlexUiState(isConfigured = true, serverName = "HomePlex", activeBaseUrl = "https://plex.example.com:32400"),
                    singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true),
                ),
            )
            val uiAccess = object : UiStateAccess {
                override val value: MainUiState get() = uiFlow.value
                override fun update(transform: (MainUiState) -> MainUiState) = uiFlow.update(transform)
            }
            val openPlexCalls = ArrayList<Triple<String, String, Long>>()
            val timelineCalls = ArrayList<Triple<String, String, Long>>()
            var targetAllowedFlag = true

            val fakeSecrets = InMemorySecretStore()
            val fakePrefsStore = InMemoryPreferencesStore()
            val fakeToasts = ToastController(bridgeScope, mainImmediate = testDispatcher)
            val fakePlayback = object : PlaybackHost {
                override var activeTarget: ActivePlaybackTarget? = null
                override fun isSinglePlayerOpen() = uiFlow.value.singlePlayer.isSinglePlayerOpen
                override fun closeSinglePlayer() { uiFlow.update { it.copy(singlePlayer = ActivePlaybackState()) } }
                override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) = Unit
                override fun slot0PositionMs(): Long? = null
                override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
            }
            val fakeJellyfin = JellyfinController(
                parent = bridgeScope,
                ui = uiAccess,
                host = object : JellyfinHost {
                    override fun isHostForeground(): Boolean = true
                    override val activeCastTarget: ActivePlaybackTarget? = null
                    override val pendingCastTarget: ActivePlaybackTarget? = null
                    override fun castPositionMs(): Long = 0L
                    override fun slot0Status() = null
                    override fun refreshActiveConfiguredSecrets() = Unit
                    override fun cancelCastCredentialWarning() = Unit
                    override fun disconnectCast() = Unit
                    override fun openJellyfinPlayback(
                        item: JellyfinItem,
                        nextEpisode: JellyfinItem?,
                        episodeQueue: List<JellyfinItem>,
                        startOver: Boolean,
                        forceTranscode: Boolean,
                        overrideStartPositionMs: Long,
                    ) = Unit
                },
                playback = fakePlayback,
                platform = object : JellyfinPlatform {
                    override fun shutdownJellyfinImageLoader() = Unit
                    override fun clearJellyfinArtworkAuth() = Unit
                    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) = Unit
                    override fun deviceModel(): String = "Test"
                    override fun elapsedRealtime(): Long = 1_000L
                },
                secretStore = fakeSecrets,
                configMutex = Mutex(),
                toasts = fakeToasts,
                strings = KeyTokenStrings,
                ioDispatcher = testDispatcher,
                mainImmediate = testDispatcher,
            )

            val ops = object : CastStoreOps {
                override val scope: CoroutineScope = bridgeScope
                override val ui: UiStateAccess = uiAccess
                override val playback: PlaybackHost = fakePlayback
                override val prefs: PreferencesStore = fakePrefsStore
                override val secretStore: SourceSecretProvider = fakeSecrets
                override val dbProvider: () -> DialbirdDatabase = { error("dbProvider unused in Cast handoff test") }
                override val toasts: ToastController = fakeToasts
                override val strings = KeyTokenStrings
                override val jellyfin: JellyfinController = fakeJellyfin
                override val isHostForeground: Boolean = true
                override var activeTarget: ActivePlaybackTarget? = null
                override var previousPlayedChannelId: String? = null
                override val rawEnabledChannelsById: Map<String, ChannelEntity> = emptyMap()
                override val enabledChannelsById: Map<String, ChannelEntity> = emptyMap()
                override val rawReplays: List<SportsReplayEntity> = emptyList()
                override fun selectSection(section: NavSection) = Unit
                override fun stopGuidePreview() = Unit
                override fun releaseMultiViewPlayers() = Unit
                override fun clearSubtitleCues() = Unit
                override fun clearSavedPlayerChannelId() = Unit
                override fun clearSleepTimer() = Unit
                override fun updateScoreAlertPolling() = Unit
                override fun hasSlot0(): Boolean = false
                override fun hasActivePlayback(): Boolean = false
                override fun pauseSlot0ForCastWarning() = Unit
                override fun cancelSlot0LocalTimersBeforeCast() = Unit
                override fun releaseSlot0() = Unit
                override fun resumeSinglePlayerIfPaused() = Unit
                override fun resolveAuthoritativeChannel(channel: ChannelEntity) = channel
                override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState) = channel.title
                override fun allowsChannelWithPrefs(channel: ChannelEntity, rules: ParentRules, channelPrefs: Map<String, ChannelPrefEntity>) = true
                override fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean = targetAllowedFlag
                override fun currentPlexEndpointBaseUrl(): String = "https://plex.example.com:32400"
                override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? = null
                override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? = null
                override fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity): ResolvedPlaybackRequest? = null
                override fun replayRequest(replay: SportsReplayEntity): ResolvedPlaybackRequest? = null
                override fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?): ResolvedPlaybackRequest? = null
                override fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest? = null
                override fun persistActiveNonLiveProgress(includeJellyfin: Boolean) = Unit
                override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) = Unit
                override fun reportJellyfinProgressAsync(plan: JellyfinPlaybackPlan, positionMs: Long, isPaused: Boolean, isTranscoding: Boolean, stopped: Boolean) = Unit
                override fun recordRecentChannelAsync(channelId: String) = Unit
                override fun saveWatchProgressInternal(itemType: String, itemId: String, title: String, channelId: String?, positionMs: Long, durationMs: Long) = Unit
                override fun clearWatchProgress(itemKey: String) = Unit
                override fun openChannelInSinglePlayer(channel: ChannelEntity, feedOptions: List<GameFeedOption>, activeFeedIdx: Int, gameId: String?, originTeamKey: String?) = Unit
                override fun openCatchupProgram(channel: ChannelEntity, program: EpgProgramEntity, gameId: String?, originTeamKey: String?, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openSportsReplay(replay: SportsReplayEntity, gameId: String?, originTeamKey: String?, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openIptvVodPlayback(item: VodCatalogItem, episode: VodEpisodeItem?, nextEpisode: VodEpisodeItem?, episodeQueue: List<VodEpisodeItem>, startOver: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openJellyfinPlayback(item: JellyfinItem, nextEpisode: JellyfinItem?, episodeQueue: List<JellyfinItem>, startOver: Boolean, forceTranscode: Boolean, overrideStartPositionMs: Long) = Unit
                override fun openPlexPlayback(
                    item: PlexMediaItem,
                    nextEpisode: PlexMediaItem?,
                    episodeQueue: List<PlexMediaItem>,
                    startOver: Boolean,
                    modeOverride: PlexPlaybackMode?,
                    overrideStartPositionMs: Long,
                ) {
                    openPlexCalls.add(Triple(item.ratingKey, item.title, overrideStartPositionMs))
                }
                override fun reportPlexTimelineTransition(
                    item: PlexMediaItem,
                    sessionIdentifier: String,
                    state: String,
                    positionMs: Long,
                    durationMs: Long,
                    forceOffline: Boolean,
                ) {
                    timelineCalls.add(Triple(item.ratingKey, state, positionMs))
                }
            }

            val castState = MutableStateFlow(CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED))
            val castProgress = MutableStateFlow(CastPlaybackProgress(positionMs = 45_000L, durationMs = 300_000L))
            val disconnectCalls = ArrayList<Pair<Boolean, Boolean>>()
            val fakeDevice = object : CastDevice {
                override val state: StateFlow<CastSessionUiState> = castState
                override val progress: StateFlow<CastPlaybackProgress> = castProgress
                override var onSessionConnected: ((String, Boolean) -> Unit)? = null
                override var onSessionDisconnected: ((Long, Long) -> Unit)? = null
                override var onMediaError: ((CastErrorReason) -> Unit)? = null
                override var onMediaEnded: (() -> Unit)? = null
                override var onMediaCanceled: ((Long, Long) -> Unit)? = null
                override var onRemoteMediaHydrated: ((CastTargetRef?) -> Unit)? = null
                override fun currentRemoteTargetRef(): CastTargetRef? = null
                override fun currentRemoteContentHash(): String? = null
                override fun isRemoteMediaIdle(): Boolean = false
                override fun isAwaitingResumeHydration(): Boolean = false
                override fun currentSessionId(): String? = "cast-sess-1"
                override fun initializeIfAllowed(isTvDevice: Boolean) = Unit
                override fun hasActiveRemoteMedia(): Boolean = false
                override fun load(payload: CastMediaPayload): Boolean = true
                override fun togglePlayPause() = Unit
                override fun seekRelative(deltaMs: Long) = Unit
                override fun seekTo(positionMs: Long) = Unit
                override fun setVolume(volume: Double) = Unit
                override fun adjustVolume(delta: Double) = Unit
                override fun toggleMute() = Unit
                override fun stopRemoteMedia() = Unit
                override fun disconnect(stopCasting: Boolean, notifyDisconnected: Boolean) {
                    disconnectCalls.add(stopCasting to notifyDisconnected)
                    castState.value = castState.value.copy(connectionState = CastConnectionState.DISCONNECTED)
                }
                override fun handleVolumeKeyEvent(event: android.view.KeyEvent): Boolean = false
                override fun showRoutePicker(activity: androidx.fragment.app.FragmentActivity, isDarkPalette: Boolean) = Unit
                override fun release() = Unit
            }
            val fakePrefs = object : CastPrefs {
                val acked = LinkedHashSet<String>()
                override fun lastCastSessionId(): String? = null
                override fun lastCastRefJson(): String? = null
                override fun clearLastCastRef() = Unit
                override fun putLastCastRef(json: String, sessionId: String) = Unit
                override fun isCastWarningAcknowledged(scopeKey: String): Boolean = scopeKey in acked
                override fun acknowledgeCastWarning(scopeKey: String) { acked += scopeKey }
            }

            val bridge = AndroidCastBridge(ops = ops, castDevice = fakeDevice, castPrefs = fakePrefs)
            val plexItem = PlexMediaItem(
                ratingKey = "999",
                key = "/library/metadata/999",
                type = "movie",
                title = "Plex Cast Handoff",
                durationMs = 300_000L,
                media = listOf(PlexMediaVersion(parts = listOf(PlexMediaPart(id = 1L, key = "/library/parts/1/file.mkv")))),
            )
            val plexTarget = ActivePlaybackTarget.PlexItemTarget(
                item = plexItem,
                plan = PlexPlaybackPlan(
                    ratingKey = "999",
                    sessionIdentifier = "sess-cast-1",
                    playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                    routeTier = PlexRouteTier.WAN,
                    primaryUrl = "https://plex.example.com:32400/library/parts/1/file.mkv",
                ),
            )
            bridge.controller.activeCastTarget = plexTarget

            // 1. Direct CastStoreOps handoff (zero this$0 reflection) invokes openPlexPlayback & timeline transition
            bridge.playCastTargetLocally()
            bridge.castToLocalHandoffJob?.join()
            assertTrue(timelineCalls.any { it.first == "999" && it.second == "paused" && it.third == 45_000L })
            assertEquals(listOf(Triple("999", "Plex Cast Handoff", 45_000L)), openPlexCalls)

            // 2. Parental relock disconnects active Cast session when target is disallowed
            castState.value = castState.value.copy(connectionState = CastConnectionState.CONNECTED)
            bridge.controller.activeCastTarget = plexTarget
            targetAllowedFlag = false
            uiFlow.update { it.copy(cast = it.cast.copy(connectionState = CastConnectionState.CONNECTED)) }
            bridge.onParentalRulesChanged(ParentRules(enabled = true, unlocked = false, lockReplays = true))
            assertTrue(disconnectCalls.isNotEmpty())
        } finally {
            bridgeScope.coroutineContext[Job]?.cancelAndJoin()
            Dispatchers.resetMain()
            mainExec.shutdownNow()
            ViewerTransport.resetForTests()
        }
    }

    @Test
    fun mainActivity_handheldDeepLinksAndTvSearchExtrasWorkAcrossFormFactors() {
        val channelLink = TvHomeChannelPublisher.parseDeepLinkParts("dialbird", "channel", listOf("ch_42"))
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.Channel("ch_42"), channelLink)

        val plexLink = TvHomeChannelPublisher.parseDeepLinkParts("dialbird", "plex", listOf("srv-1", "777"))
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.Plex("srv-1", "777"), plexLink)

        val catchupLink = TvHomeChannelPublisher.parseDeepLinkParts("dialbird", "catchup", listOf("ch_42:1700000000"))
        assertEquals(TvHomeChannelPublisher.DeepLinkTarget.Catchup("ch_42", 1_700_000_000L), catchupLink)

        val parsed = MainActivity.parseMediaPlayFromSearchExtras(
            action = android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH,
            mediaFocus = null,
            queryExtra = "Watch ESPN",
            titleExtra = null,
            textExtra = null,
            dataUriString = null,
        )
        assertNotNull(parsed)
        assertEquals("Watch ESPN", parsed!!.query)
        val matched = MainActivity.findBestSearchChannelMatch(
            listOf(ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "r1", title = "Watch ESPN HD", callSign = "ESPN")),
            parsed.query,
        )
        assertEquals("c1", matched?.channelId)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun parseMpvLengthPrefixedList(encoded: String): List<String> {
        val bytes = encoded.encodeToByteArray()
        val out = ArrayList<String>()
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == ','.code.toByte()) {
                i++
                continue
            }
            assertEquals('%'.code.toByte(), bytes[i])
            i++
            val lenStart = i
            while (i < bytes.size && bytes[i] != '%'.code.toByte()) {
                i++
            }
            val len = String(bytes, lenStart, i - lenStart, Charsets.UTF_8).toInt()
            assertEquals('%'.code.toByte(), bytes[i])
            i++
            out.add(String(bytes, i, len, Charsets.UTF_8))
            i += len
        }
        return out
    }

    private class TestApplication(
        private val pm: PackageManager,
        private val prefs: SharedPreferences,
        private val filesRoot: File,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.dialbird.app"
        override fun getPackageManager(): PackageManager = pm
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getFilesDir(): File = filesRoot
        override fun getExternalFilesDir(type: String?): File =
            if (type.isNullOrBlank()) filesRoot else File(filesRoot, type).apply { mkdirs() }
    }

    private class InMemorySharedPreferences(
        initialInts: Map<String, Int> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>().apply { putAll(initialInts) }
        val queriedIntKeys = LinkedHashSet<String>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int {
            if (key != null) queriedIntKeys.add(key)
            return (data[key] as? Int) ?: defValue
        }

        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }

            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
