package com.dialbird.app

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidCaBundleExporter
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.LazyMpvPlaybackEngineProxy
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.testing.DialbirdGlobalStateRule
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class DialbirdV359AndroidPerfTest {

    @get:Rule
    val globalStateRule = DialbirdGlobalStateRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val publicTestDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34.toByte())))
    }

    // -------------------------------------------------------------------------
    // B2: Quota-aware ViewerTransport.awaitHandoff
    // -------------------------------------------------------------------------

    @Test
    fun viewerTransport_skipsPerAccountSettleWhenHeadroomRemainsAndHonorsLimitAndGlobalSettle() = runBlocking {
        ViewerTransport.resetForTests()
        try {
            ViewerTransport.captureClosed("acct_multi")

            // Multi-connection account with usage < limit skips per-account settle sleep.
            val skipped = withTimeoutOrNull(300L) {
                ViewerTransport.awaitHandoff(
                    account = "acct_multi",
                    accountLimit = 2,
                    accountUsage = 1,
                    totalUsage = 1,
                )
            }
            assertEquals(true, skipped)

            // Usage == limit must still wait for the per-account settle window.
            val blockedAtLimit = withTimeoutOrNull(120L) {
                ViewerTransport.awaitHandoff(
                    account = "acct_multi",
                    accountLimit = 2,
                    accountUsage = 2,
                    totalUsage = 2,
                )
            }
            assertNull(blockedAtLimit)

            // Default single-connection call remains strictly fail-closed.
            val blockedDefault = withTimeoutOrNull(120L) {
                ViewerTransport.awaitHandoff("acct_multi")
            }
            assertNull(blockedDefault)

            // Explicit global settle window must still block even with account & device headroom.
            ViewerTransport.captureClosed(null)
            val blockedGlobal = withTimeoutOrNull(120L) {
                ViewerTransport.awaitHandoff(
                    account = "acct_multi",
                    accountLimit = 2,
                    accountUsage = 1,
                    totalUsage = 1,
                )
            }
            assertNull(blockedGlobal)
        } finally {
            ViewerTransport.resetForTests()
        }
    }

    @Test
    fun viewerTransport_crossAccountDrainSkipsOnlyBelowDeviceLimit() = runBlocking {
        ViewerTransport.resetForTests()
        try {
            val otherDrain = ViewerTransport.beginExternalDrain("acct_other")

            // Total usage below DEVICE_LIMIT (5) skips waiting on unrelated cross-account drain.
            val skipped = withTimeoutOrNull(300L) {
                ViewerTransport.awaitHandoff(
                    account = "acct_primary",
                    accountLimit = 1,
                    accountUsage = 1,
                    totalUsage = 2,
                )
            }
            assertEquals(true, skipped)

            // Total usage == DEVICE_LIMIT must block until unrelated drain completes.
            val waiterAtCap = async {
                ViewerTransport.awaitHandoff(
                    account = "acct_primary",
                    accountLimit = 1,
                    accountUsage = 1,
                    totalUsage = 5,
                )
            }
            delay(50L)
            assertFalse("Must wait on cross-account drain at DEVICE_LIMIT", waiterAtCap.isCompleted)

            // Unknown totalUsage (null) stays fail-closed and waits.
            val waiterFailClosed = async {
                ViewerTransport.awaitHandoff(
                    account = "acct_primary",
                    accountLimit = 1,
                    accountUsage = 1,
                    totalUsage = null,
                )
            }
            delay(50L)
            assertFalse("Must wait on cross-account drain when totalUsage is unknown", waiterFailClosed.isCompleted)

            otherDrain.complete()
            assertTrue(waiterAtCap.await())
            assertTrue(waiterFailClosed.await())

            // Pure predicate edge cases.
            assertFalse(ViewerTransport.shouldWaitForSameAccountDrain(accountLimit = 2, accountUsage = 1, sameAccountDrainCount = 1))
            assertTrue(ViewerTransport.shouldWaitForSameAccountDrain(accountLimit = 2, accountUsage = 1, sameAccountDrainCount = 2))
            assertTrue(ViewerTransport.shouldWaitForSameAccountDrain(accountLimit = 2, accountUsage = 2, sameAccountDrainCount = 1))
            assertTrue(ViewerTransport.shouldWaitForSameAccountDrain(accountLimit = 1, accountUsage = 0, sameAccountDrainCount = 1))
            assertFalse(ViewerTransport.shouldWaitForCrossAccountDrain(totalUsage = 4, crossAccountDrainCount = 1))
            assertTrue(ViewerTransport.shouldWaitForCrossAccountDrain(totalUsage = 4, crossAccountDrainCount = 2))
            assertTrue(ViewerTransport.shouldWaitForCrossAccountDrain(totalUsage = 5, crossAccountDrainCount = 1))
            assertTrue(ViewerTransport.shouldWaitForCrossAccountDrain(totalUsage = null, crossAccountDrainCount = 1))
        } finally {
            ViewerTransport.resetForTests()
        }
    }

    // -------------------------------------------------------------------------
    // B3: MpvStreamSecurity HEAD error handling & bounded 302 body drain
    // -------------------------------------------------------------------------

    @Test
    fun mpvStreamSecurity_headTimeoutDoesNotFallBackToGetBut405And501Do() {
        val seenTimeoutMethods = mutableListOf<String>()
        val timeoutClient = OkHttpClient.Builder()
            .dns(publicTestDns)
            .followRedirects(false)
            .addInterceptor { chain ->
                seenTimeoutMethods += chain.request().method
                throw SocketTimeoutException("Simulated HEAD timeout")
            }
            .build()

        val authReq = ResolvedPlaybackRequest(
            url = "https://origin.example.invalid/live/ch1.ts",
            userAgent = "DialbirdTest/3.5.9",
            headers = mapOf("Authorization" to "Bearer token-redacted"),
        )
        val timeoutResult = MpvStreamSecurity.resolveAuthenticatedRedirects(
            request = authReq,
            httpClient = timeoutClient,
            isLive = false,
            allowGetFallbackWithoutAuth = true,
        )
        assertTrue(
            "HEAD timeout must return NetworkFailure instead of issuing GET, got $timeoutResult",
            timeoutResult is MpvStreamSecurity.RedirectResolutionResult.NetworkFailure,
        )
        assertEquals(listOf("HEAD"), seenTimeoutMethods)

        for (unsupportedCode in listOf(405, 501)) {
            com.dialbird.app.data.config.HeadUnsupportedCache.shared.clear()
            val seenMethods = mutableListOf<Pair<String, String?>>()
            val fallbackClient = OkHttpClient.Builder()
                .dns(publicTestDns)
                .followRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    seenMethods += req.method to req.header("Range")
                    if (req.url.host == "cdn.example.invalid") {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(fixedBody(ByteArray(0), reportedLength = 0L))
                            .build()
                    } else if (req.method == "HEAD") {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(unsupportedCode)
                            .message("Unsupported")
                            .body(fixedBody(ByteArray(32) { 'x'.code.toByte() }, reportedLength = 32L))
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://cdn.example.invalid/stream.ts")
                            .body(fixedBody(ByteArray(64) { 'r'.code.toByte() }, reportedLength = 64L))
                            .build()
                    }
                }
                .build()

            val res = MpvStreamSecurity.resolveAuthenticatedRedirects(
                request = authReq,
                httpClient = fallbackClient,
                isLive = false,
                allowGetFallbackWithoutAuth = true,
            )
            val success = res as MpvStreamSecurity.RedirectResolutionResult.Success
            assertEquals("https://cdn.example.invalid/stream.ts", success.request.url)
            assertTrue(success.strippedCrossOriginHeaders)
            assertFalse(success.request.headers.containsKey("Authorization"))
            assertEquals(1, success.redirectCount)
            assertEquals(
                listOf("HEAD" to null, "GET" to "bytes=0-0"),
                seenMethods.take(2),
            )
            // Repeat call on the same host must skip HEAD via HeadUnsupportedCache.
            seenMethods.clear()
            val cachedRes = MpvStreamSecurity.resolveAuthenticatedRedirects(
                request = authReq,
                httpClient = fallbackClient,
                isLive = false,
                allowGetFallbackWithoutAuth = true,
            )
            assertTrue(cachedRes is MpvStreamSecurity.RedirectResolutionResult.Success)
            assertEquals("GET" to "bytes=0-0", seenMethods.first())
            com.dialbird.app.data.config.HeadUnsupportedCache.shared.clear()
        }
    }

    @Test
    fun mpvStreamSecurity_drainBoundedRedirectBodyRespectsByteBudgetAndDeadline() {
        val getReq = Request.Builder().url("https://origin.example.invalid/live/ch1.ts").get().build()

        // Small fixed body (<= 4 KiB) drains completely to EOF.
        val smallRead = AtomicLong(0L)
        val smallResp = buildResponse(getReq, 302, countingBody(totalBytes = 256L, reportedLength = 256L, bytesRead = smallRead))
        assertTrue(MpvStreamSecurity.drainBoundedRedirectBody(smallResp))
        assertEquals(256L, smallRead.get())

        // Small chunked body (unknown contentLength) drains completely to EOF.
        val chunkedSmallRead = AtomicLong(0L)
        val chunkedSmallResp = buildResponse(getReq, 302, countingBody(totalBytes = 1024L, reportedLength = -1L, bytesRead = chunkedSmallRead))
        assertTrue(MpvStreamSecurity.drainBoundedRedirectBody(chunkedSmallResp))
        assertEquals(1024L, chunkedSmallRead.get())

        // Fixed body > 4 KiB bails out immediately without reading payload.
        val largeFixedRead = AtomicLong(0L)
        val largeFixedResp = buildResponse(getReq, 302, countingBody(totalBytes = 8192L, reportedLength = 8192L, bytesRead = largeFixedRead))
        assertFalse(MpvStreamSecurity.drainBoundedRedirectBody(largeFixedResp))
        assertEquals(0L, largeFixedRead.get())

        // Chunked body > 4 KiB stops right past the 4 KiB boundary (Okio may prefetch up to one 8 KiB segment).
        val largeChunkedRead = AtomicLong(0L)
        val largeChunkedResp = buildResponse(getReq, 302, countingBody(totalBytes = 16384L, reportedLength = -1L, bytesRead = largeChunkedRead))
        assertFalse(MpvStreamSecurity.drainBoundedRedirectBody(largeChunkedResp))
        assertTrue(
            "Expected drain to stop well before 16 KiB body end, got ${largeChunkedRead.get()}",
            largeChunkedRead.get() in 4097L..8192L,
        )

        // Slow/tarpit body hits timeout deadline cleanly and returns false.
        val sawDeadline = AtomicBoolean(false)
        val tarpitBody = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource {
                val timeout = Timeout()
                return object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        sawDeadline.set(timeout.hasDeadline())
                        throw SocketTimeoutException("Simulated slow redirect body")
                    }
                    override fun timeout(): Timeout = timeout
                    override fun close() = Unit
                }.buffer()
            }
        }
        val tarpitResp = buildResponse(getReq, 302, tarpitBody)
        assertFalse(MpvStreamSecurity.drainBoundedRedirectBody(tarpitResp, maxBytes = 4096L, timeoutMs = 100L))
        assertTrue("Expected bounded timeout deadline during redirect body drain", sawDeadline.get())
    }

    // -------------------------------------------------------------------------
    // B7: MpvOptionsBuilder probe tuning
    // -------------------------------------------------------------------------

    @Test
    fun mpvOptionsBuilder_setsDesktopAndAppleParityProbeOptions() {
        val liveReq = ResolvedPlaybackRequest(
            url = "https://origin.example.invalid/live/channel.ts",
            userAgent = "DialbirdTest/3.5.9",
        )
        val liveOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = liveReq,
            config = SlotPlaybackConfig(channelId = "ch-1", isLive = true),
        )
        assertEquals("1048576", liveOpts["demuxer-lavf-probesize"])
        assertEquals("1.2", liveOpts["demuxer-lavf-analyzeduration"])

        val vodOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = liveReq.copy(url = "https://origin.example.invalid/movie.mkv"),
            config = SlotPlaybackConfig(channelId = "vod-1", isLive = false),
        )
        assertEquals("1048576", vodOpts["demuxer-lavf-probesize"])
        assertEquals("1.2", vodOpts["demuxer-lavf-analyzeduration"])
    }

    // -------------------------------------------------------------------------
    // B4: AndroidMpvPlaybackEngine structural reuse key matching
    // -------------------------------------------------------------------------

    @Test
    fun androidMpv_structuralReuseKeyMatchesIdenticalStructureAndRejectsMismatches() {
        val cfg = SlotPlaybackConfig(channelId = "ch-1", isLive = true, enableMediaSession = true)
        val optsA = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(
                url = "https://a.example.invalid/1.ts",
                userAgent = "UA-One",
                headers = mapOf("Referer" to "https://a.example.invalid/"),
            ),
            config = cfg,
            useGpuNext = true,
            memoryTier = DeviceMemoryTier.HIGH,
        ).apply { keys.removeAll(MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS_SET) }

        val optsB = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(
                url = "https://b.example.invalid/2.ts",
                userAgent = "UA-Two",
                headers = mapOf("X-Custom" to "val"),
            ),
            config = cfg.copy(channelId = "ch-2"),
            useGpuNext = true,
            memoryTier = DeviceMemoryTier.HIGH,
        ).apply { keys.removeAll(MpvOptionsBuilder.RUNTIME_NETWORK_OPTION_KEYS_SET) }

        val keyA = MpvOptionsBuilder.buildStructuralReuseKey(
            preInitOptions = optsA,
            doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
            isLive = true,
            isMultiView = false,
            enableMediaSession = true,
            memoryTier = DeviceMemoryTier.HIGH,
        )
        val keyB = MpvOptionsBuilder.buildStructuralReuseKey(
            preInitOptions = optsB,
            doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
            isLive = true,
            isMultiView = false,
            enableMediaSession = true,
            memoryTier = DeviceMemoryTier.HIGH,
        )
        assertEquals(keyA, keyB)

        assertTrue(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = keyB,
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = false,
                swFallbackAttempted = false,
                hasTimeshiftDir = false,
                loadfileSubmitted = true,
                hasMediaItem = true,
                firstFrameRendered = true,
                status = SlotPlaybackStatus.READY,
                stoppingIntentionally = false,
            ),
        )

        // Structural changes must force rebuild.
        assertFalse(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = keyB.copy(vo = "gpu"),
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = false,
                swFallbackAttempted = false,
                hasTimeshiftDir = false,
                loadfileSubmitted = true,
                hasMediaItem = true,
                firstFrameRendered = true,
                status = SlotPlaybackStatus.READY,
                stoppingIntentionally = false,
            ),
        )
        assertFalse(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = MpvOptionsBuilder.buildStructuralReuseKey(
                    optsB + ("audio-spdif" to "ac3,eac3"), keyB.doviProfile7Mode, true, false, true, DeviceMemoryTier.HIGH,
                ),
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = false,
                swFallbackAttempted = false,
                hasTimeshiftDir = false,
                loadfileSubmitted = true,
                hasMediaItem = true,
                firstFrameRendered = true,
                status = SlotPlaybackStatus.READY,
                stoppingIntentionally = false,
            ),
        )
        // Timeshift disk cache and fallback-mutated handles must rebuild.
        assertFalse(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = keyB,
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = true,
                swFallbackAttempted = false,
                hasTimeshiftDir = false,
                loadfileSubmitted = true,
                hasMediaItem = true,
                firstFrameRendered = true,
                status = SlotPlaybackStatus.READY,
                stoppingIntentionally = false,
            ),
        )
        assertFalse(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = keyB,
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = false,
                swFallbackAttempted = false,
                hasTimeshiftDir = true,
                loadfileSubmitted = true,
                hasMediaItem = true,
                firstFrameRendered = true,
                status = SlotPlaybackStatus.READY,
                stoppingIntentionally = false,
            ),
        )
        // In-flight unloaded loadfile must not reuse to prevent START_FILE bleed.
        assertFalse(
            AndroidMpvPlaybackEngine.canReuseWarmMpvHolder(
                holderReleased = false,
                executorDisposed = false,
                existingKey = keyA,
                candidateKey = keyB,
                existingActiveVo = "gpu-next",
                candidateVo = "gpu-next",
                existingDecoderMode = VideoDecoderMode.HARDWARE,
                candidateDecoderMode = VideoDecoderMode.HARDWARE,
                voFallbackAttempted = false,
                swFallbackAttempted = false,
                hasTimeshiftDir = false,
                loadfileSubmitted = true,
                hasMediaItem = false,
                firstFrameRendered = false,
                status = SlotPlaybackStatus.BUFFERING,
                stoppingIntentionally = false,
            ),
        )
        // Switching to VOD or disabling hardware decode invalidates the key.
        fun variant(options: Map<String, String> = optsA, live: Boolean = true, mode: DoviProfile7Mode = keyA.doviProfile7Mode) =
            MpvOptionsBuilder.buildStructuralReuseKey(options, mode, live, false, true, DeviceMemoryTier.HIGH)
        assertFalse(keyA == variant(live = false))
        assertFalse(keyA == variant(optsA + ("hwdec" to "no")))
        assertFalse(keyA == variant(mode = DoviProfile7Mode.FORCE_HDR10))
        val otherAudio = if (optsA["ao"] == "audiotrack") "audiotrack,opensles" else "audiotrack"
        assertFalse(keyA == variant(optsA + ("ao" to otherAudio)))
    }

    // -------------------------------------------------------------------------
    // A6: AndroidCaBundleExporter APEX fast-path & disk fingerprint cache
    // -------------------------------------------------------------------------

    @Test
    fun androidCaBundleExporter_checksStoreBeforeReusingDirectoryFallback() = runBlocking {
        AndroidCaBundleExporter.clearProcessCacheForTest()
        try {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val certs = tmf.trustManagers
                .filterIsInstance<X509TrustManager>()
                .flatMap { it.acceptedIssuers.toList() }
                .distinctBy { it.serialNumber to it.subjectX500Principal }
                .take(2)
            assertEquals(2, certs.size)

            val apexDir = tempFolder.newFolder("v359_apex")
            val sysDir = tempFolder.newFolder("v359_sys")
            val outFile = File(tempFolder.newFolder("v359_out"), "cacerts.pem")
            val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
            File(apexDir, "0001.0").writeText(
                "-----BEGIN CERTIFICATE-----\n${encoder.encodeToString(certs[0].encoded)}\n-----END CERTIFICATE-----\n",
            )

            val ksLoads = AtomicInteger(0)
            val exporter1 = AndroidCaBundleExporter(
                outputFile = outFile,
                apexConscryptDir = apexDir,
                systemCacertsDir = sysDir,
                androidKeyStoreProvider = { ksLoads.incrementAndGet(); null },
            )
            val res1 = exporter1.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals(1, exporter1.exportAttempts)
            assertTrue(res1.usedApexConscrypt)
            assertFalse(res1.usedAndroidCaStore)
            assertEquals("Check AndroidCAStore before directory fallback", 1, ksLoads.get())

            // Simulate process restart: clear in-memory cache and construct a fresh exporter.
            AndroidCaBundleExporter.clearProcessCacheForTest()
            val exporter2 = AndroidCaBundleExporter(
                outputFile = outFile,
                apexConscryptDir = apexDir,
                systemCacertsDir = sysDir,
                androidKeyStoreProvider = { ksLoads.incrementAndGet(); null },
            )
            val res2 = exporter2.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals("Disk fingerprint cache must skip re-export on restart", 0, exporter2.exportAttempts)
            assertEquals(1, res2.certificateCount)
            assertTrue(res2.usedApexConscrypt)
            assertEquals(2, ksLoads.get())

            // Mutate APEX directory -> fingerprint must invalidate and re-export.
            File(apexDir, "0002.0").writeText(
                "-----BEGIN CERTIFICATE-----\n${encoder.encodeToString(certs[1].encoded)}\n-----END CERTIFICATE-----\n",
            )
            AndroidCaBundleExporter.clearProcessCacheForTest()
            val exporter3 = AndroidCaBundleExporter(
                outputFile = outFile,
                apexConscryptDir = apexDir,
                systemCacertsDir = sysDir,
                androidKeyStoreProvider = { ksLoads.incrementAndGet(); null },
            )
            val res3 = exporter3.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals(1, exporter3.exportAttempts)
            assertEquals(2, res3.certificateCount)
            assertEquals(3, ksLoads.get())
        } finally {
            AndroidCaBundleExporter.clearProcessCacheForTest()
        }
    }

    // -------------------------------------------------------------------------
    // A6: LazyMpvPlaybackEngineProxy never initializes on startup or teardown
    // -------------------------------------------------------------------------

    @Test
    fun lazyMpvPlaybackEngineProxy_staysUninitializedAcrossIdleOpsAndDetach() {
        val factoryCalls = AtomicInteger(0)
        val proxy = LazyMpvPlaybackEngineProxy(
            factory = {
                factoryCalls.incrementAndGet()
                error("Factory must not be invoked during idle lifecycle operations")
            },
        )
        val listener = object : PlaybackEngineListener {}
        proxy.addListener(listener)
        assertFalse(proxy.isInitialized)
        assertFalse(proxy.hasSlot(0))
        assertFalse(proxy.hasActivePlayback())
        assertNull(proxy.mediaBytesRead(0, 1L))
        assertTrue(proxy.supportsSoftwareVideoDecoder())
        assertTrue(proxy.supportsSoftwareVideoOrAudioDecoding())
        assertTrue(proxy.supportsJellyfinFfmpegAudio())
        assertEquals(1, proxy.recommendedMaxMultiViewSlots())
        proxy.setBackgroundAudioOnly(true)
        proxy.setFocusedAudioSlot(0)
        proxy.updateCaptionOffsetMs(100L)
        proxy.updateAudioSyncOffsetMs(50)
        proxy.updateBroadcastLoudnessMode(BroadcastLoudnessMode.NIGHT)
        proxy.applyLiveSettings(0, PlayerEngineConfig(), VideoAspectMode.FIT)
        proxy.releaseSlot(0)
        proxy.releaseAll()
        proxy.removeListener(listener)
        proxy.detachIfInitialized()
        assertFalse(proxy.isInitialized)
        assertEquals(0, factoryCalls.get())
    }

    private fun buildResponse(request: Request, code: Int, body: ResponseBody): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Status $code")
            .body(body)
            .build()

    private fun fixedBody(bytes: ByteArray, reportedLength: Long): ResponseBody =
        countingBody(totalBytes = bytes.size.toLong(), reportedLength = reportedLength, bytesRead = AtomicLong(0L))

    private fun countingBody(totalBytes: Long, reportedLength: Long, bytesRead: AtomicLong): ResponseBody =
        object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = reportedLength
            override fun source(): BufferedSource {
                var remaining = totalBytes
                return object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (remaining <= 0L) return -1L
                        val toEmit = minOf(remaining, byteCount)
                        sink.write(ByteArray(toEmit.toInt()) { 'a'.code.toByte() })
                        remaining -= toEmit
                        bytesRead.addAndGet(toEmit)
                        return toEmit
                    }
                    override fun timeout(): Timeout = Timeout().apply { timeout(5, TimeUnit.SECONDS) }
                    override fun close() = Unit
                }.buffer()
            }
        }
}
