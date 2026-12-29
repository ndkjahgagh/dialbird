package com.dialbird.app

import android.content.pm.ServiceInfo
import com.dialbird.app.data.config.HeadUnsupportedCache
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.AndroidCaBundleExporter
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.MpvSerialExecutor
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.vod.VodDownloadService
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class Wave3CMpvLifecycleAndServiceTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. MpvSerialExecutor teardown serialization & zero post-destroy JNI ops
    // -------------------------------------------------------------------------

    @Test
    fun executorSerializesAllOpsOntoSingleThreadAndBlocksPostDestroyOps() {
        val executor = MpvSerialExecutor(slotId = 0, prepGen = 1L)
        val observedThreadIds = Collections.synchronizedSet(HashSet<Long>())
        val events = Collections.synchronizedList(ArrayList<String>())
        val inFlightStarted = CountDownLatch(1)
        val releaseInFlight = CountDownLatch(1)
        val pendingTaskExecuted = AtomicBoolean(false)
        val postDestroyExecuted = AtomicBoolean(false)

        // 1. In-flight task that blocks until we trigger dispose()
        assertTrue(
            executor.submit {
                observedThreadIds.add(Thread.currentThread().id)
                events.add("inflight_start")
                inFlightStarted.countDown()
                releaseInFlight.await(2, TimeUnit.SECONDS)
                events.add("inflight_end")
            },
        )
        assertTrue(inFlightStarted.await(2, TimeUnit.SECONDS))

        // 2. Queued normal op submitted before dispose() — should drain harmlessly without running native code once DESTROYING
        assertTrue(
            executor.submit {
                pendingTaskExecuted.set(true)
                events.add("pending_should_skip")
            },
        )

        // 3. Initiate dispose while inflight task is still running
        val disposed = executor.dispose(
            quiesce = {
                observedThreadIds.add(Thread.currentThread().id)
                assertTrue(executor.isDisposedOrDestroying)
                assertFalse(executor.isDestroyed)
                events.add("quiesce")
            },
            destroy = {
                observedThreadIds.add(Thread.currentThread().id)
                assertTrue(executor.isDisposedOrDestroying)
                assertTrue(executor.isDestroyed)
                events.add("destroy")
            },
        )
        assertTrue(disposed)
        // Second dispose is a no-op
        assertFalse(executor.dispose(quiesce = { events.add("dup_quiesce") }, destroy = { events.add("dup_destroy") }))

        // Any submit / querySync / submitAndAwaitQuietly after dispose() starts must be rejected immediately
        assertFalse(executor.submit { postDestroyExecuted.set(true) })
        assertNull(executor.querySync { postDestroyExecuted.set(true); 42 })
        assertFalse(executor.submitAndAwaitQuietly { postDestroyExecuted.set(true) })

        // Unblock in-flight task and await full teardown
        releaseInFlight.countDown()
        assertTrue(executor.awaitQuiesce(2_000L))
        assertTrue(executor.awaitDestroy(2_000L))

        assertEquals(1, observedThreadIds.size)
        assertEquals(listOf("inflight_start", "inflight_end", "quiesce", "destroy"), events)
        assertFalse(pendingTaskExecuted.get())
        assertFalse(postDestroyExecuted.get())
        assertFalse(executor.submit { postDestroyExecuted.set(true) })
    }

    @Test
    fun executorConcurrentHammerNeverExecutesNativeOpAfterDestroy() {
        repeat(10) { round ->
            val executor = MpvSerialExecutor(slotId = round, prepGen = round.toLong())
            val destroyed = AtomicBoolean(false)
            val postDestroyViolation = AtomicBoolean(false)
            val startGate = CountDownLatch(1)

            val workers = (0 until 6).map { workerIdx ->
                Thread {
                    startGate.await(2, TimeUnit.SECONDS)
                    repeat(50) { step ->
                        if (step % 15 == 0) {
                            executor.querySync(timeoutMs = 50L) {
                                if (destroyed.get()) postDestroyViolation.set(true)
                                step
                            }
                        } else {
                            executor.submit {
                                if (destroyed.get()) postDestroyViolation.set(true)
                            }
                        }
                        if (workerIdx == 0 && step == 20) {
                            executor.dispose(
                                quiesce = {
                                    if (destroyed.get()) postDestroyViolation.set(true)
                                },
                                destroy = {
                                    destroyed.set(true)
                                },
                            )
                        }
                    }
                }.apply { start() }
            }
            try {
                startGate.countDown()
                workers.forEach { it.join(3_000L) }
                executor.dispose(quiesce = {}, destroy = { destroyed.set(true) })
                assertTrue(executor.awaitDestroy(2_000L))
                assertFalse("Post-destroy op ran on round $round", postDestroyViolation.get())
            } finally {
                startGate.countDown()
                executor.dispose(quiesce = {}, destroy = { destroyed.set(true) })
                workers.forEach { runCatching { it.join(1_000L) } }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Hardened buildRuntimeMpvOptions, URL scheme allowlist, cross-origin redirects, TLS logs
    // -------------------------------------------------------------------------

    @Test
    fun buildMpvOptionsHardensSecurityAndPropagatesCaBundlePath() {
        val req = ResolvedPlaybackRequest(
            url = "https://192-168-1-50.deadbeef.plex.direct:32400/library/parts/1/file.mkv",
            userAgent = "DialbirdTest/3.4",
            headers = mapOf("X-Plex-Token" to "tok-test-value"),
        )
        val cfg = SlotPlaybackConfig(
            channelId = "ch-1",
            engineConfig = PlayerEngineConfig(),
        )
        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = req,
            config = cfg,
            caBundlePath = "/data/user/0/com.dialbird.app/no_backup/mpv/cacerts.pem",
        )
        assertEquals("no", opts["load-unsafe-playlists"])
        assertEquals("no", opts["input-default-bindings"])
        assertEquals("no", opts["ytdl"])
        assertEquals("yes", opts["tls-verify"])
        assertEquals("/data/user/0/com.dialbird.app/no_backup/mpv/cacerts.pem", opts["tls-ca-file"])
        assertEquals("verifyhost=192-168-1-50.deadbeef.plex.direct", opts["stream-lavf-o"])
        assertEquals("protocol_whitelist=[http,https,tls,tcp,crypto,data]", opts["demuxer-lavf-o"])
    }

    @Test
    fun externalSubtitleValidatorRejectsSmbAndUnverifiedLocalUris() {
        val smbSub = MpvStreamSecurity.validateExternalSubtitleUrl(
            rawUrl = "smb://attacker.example.com/share/sub.srt",
            allowPrivateLan = true,
            isVerifiedLocalSubtitle = false,
        )
        assertTrue(smbSub is MpvStreamSecurity.RedirectResolutionResult.Blocked)

        val unverifiedFile = MpvStreamSecurity.validateExternalSubtitleUrl(
            rawUrl = "file:///data/data/com.dialbird.app/files/secret.srt",
            allowPrivateLan = false,
            isVerifiedLocalSubtitle = false,
        )
        assertTrue(unverifiedFile is MpvStreamSecurity.RedirectResolutionResult.Blocked)

        val verifiedFile = MpvStreamSecurity.validateExternalSubtitleUrl(
            rawUrl = "file:///data/data/com.dialbird.app/files/downloads/sub.srt",
            allowPrivateLan = false,
            isVerifiedLocalSubtitle = true,
        )
        assertTrue(verifiedFile is MpvStreamSecurity.RedirectResolutionResult.Success)
    }

    @Test
    fun schemeAllowlistAcceptsAllowedSchemesAndBlocksUnsafeSchemes() {
        val allowed = listOf(
            "http://example.com/live.ts",
            "HTTPS://example.com/live.m3u8",
            "smb://nas.local/media/movie.mkv",
            "udp://239.0.0.1:5000",
            "rtp://239.0.0.2:5004",
            "rtsp://cam.local:554/stream1",
            "rtmp://live.example.com/app/key",
            "srt://ingest.example.com:9000",
        )
        for (url in allowed) {
            assertTrue("Expected allowed scheme: $url", MpvStreamSecurity.isAllowedPlaybackUrl(url))
        }
        for (localUrl in listOf(
            "content://com.dialbird.app.provider/video/1",
            "file:///storage/emulated/0/Download/movie.mp4",
        )) {
            assertFalse("Unverified remote URL must reject local scheme: $localUrl", MpvStreamSecurity.isAllowedPlaybackUrl(localUrl))
            assertTrue("Verified local file URL must allow scheme: $localUrl", MpvStreamSecurity.isAllowedPlaybackUrl(localUrl, isVerifiedLocalFile = true))
        }

        val blocked = listOf(
            "",
            "   ",
            "/local/path/without/scheme.mp4",
            "edl://!new_stream;file:///etc/passwd",
            "lavfi://testsrc",
            "fd://0",
            "pipe://0",
            "ftp://example.com/file.mkv",
            "javascript:alert(1)",
            "data:text/plain;base64,SGVsbG8=",
            "https://example.com/stream.m3u8\nload-unsafe-playlists=yes",
        )
        for (url in blocked) {
            assertFalse("Expected blocked URL: $url", MpvStreamSecurity.isAllowedPlaybackUrl(url))
        }
    }

    @Test
    fun crossOriginRedirectStripsAuthTokensWhileSameOriginPreservesThem() {
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        try {
            val seenMethods = ArrayList<String>()
            val seenHeaders = ArrayList<Pair<String, Map<String, String>>>()

            val mockClient = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    seenMethods.add(req.method)
                    val headerMap = LinkedHashMap<String, String>()
                    for (name in req.headers.names()) {
                        headerMap[name.lowercase()] = req.header(name).orEmpty()
                    }
                    seenHeaders.add(req.url.toString() to headerMap)

                    when (req.url.toString()) {
                        "https://origin.example.com/start" -> {
                            // First hop: same-origin redirect
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "https://origin.example.com/hop2")
                                .body("".toResponseBody())
                                .build()
                        }
                        "https://origin.example.com/hop2" -> {
                            if (req.method == "HEAD") {
                                // Exercise 405 HEAD fallback to GET Range: bytes=0-0
                                Response.Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(405)
                                    .message("Method Not Allowed")
                                    .body("".toResponseBody())
                                    .build()
                            } else {
                                // Cross-origin redirect to CDN
                                Response.Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(302)
                                    .message("Found")
                                    .header("Location", "https://cdn.thirdparty.invalid/media.mkv")
                                    .body("".toResponseBody())
                                    .build()
                            }
                        }
                        else -> {
                            Response.Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body("".toResponseBody())
                                .build()
                        }
                    }
                }
                .build()

            val req = ResolvedPlaybackRequest(
                url = "https://origin.example.com/start",
                userAgent = "Dialbird/3.4",
                headers = mapOf(
                    "Authorization" to "Bearer secret-jwt",
                    "X-Plex-Token" to "secret-plex-tok",
                    "X-Emby-Token" to "secret-emby-tok",
                    "Cookie" to "session=abc",
                    "Range" to "bytes=0-",
                ),
            )

            val res = MpvStreamSecurity.resolveAuthenticatedRedirects(req, httpClient = mockClient)
            assertTrue(res is MpvStreamSecurity.RedirectResolutionResult.Success)
            val success = res as MpvStreamSecurity.RedirectResolutionResult.Success
            assertTrue(success.strippedCrossOriginHeaders)
            assertEquals("https://cdn.thirdparty.invalid/media.mkv", success.request.url)

            // Final headers passed to libmpv must have all sensitive auth headers stripped, keeping safe Range
            assertNull(success.request.headers["Authorization"])
            assertNull(success.request.headers["X-Plex-Token"])
            assertNull(success.request.headers["X-Emby-Token"])
            assertNull(success.request.headers["Cookie"])
            assertEquals("bytes=0-", success.request.headers["Range"])

            // Verify hop 2 (same-origin) still had auth headers, and hop 3 (cross-origin) did NOT receive them
            val hop2Headers = seenHeaders.first { it.first == "https://origin.example.com/hop2" && it.second.containsKey("authorization") }
            assertEquals("secret-plex-tok", hop2Headers.second["x-plex-token"])
            val cdnCall = seenHeaders.last { it.first == "https://cdn.thirdparty.invalid/media.mkv" }
            assertFalse(cdnCall.second.containsKey("authorization"))
            assertFalse(cdnCall.second.containsKey("x-plex-token"))
            assertFalse(cdnCall.second.containsKey("x-emby-token"))
            assertFalse(cdnCall.second.containsKey("cookie"))
            assertTrue(seenMethods.contains("GET"))

            // Same-origin only redirect preserves credentials
            val sameOriginClient = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val r = chain.request()
                    if (r.url.encodedPath == "/a") {
                        Response.Builder()
                            .request(r)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://origin.example.com/b")
                            .body("".toResponseBody())
                            .build()
                    } else {
                        Response.Builder()
                            .request(r)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("".toResponseBody())
                            .build()
                    }
                }
                .build()
            val sameRes = try {
                MpvStreamSecurity.resolveAuthenticatedRedirects(
                    req.copy(url = "https://origin.example.com/a"),
                    httpClient = sameOriginClient,
                ) as MpvStreamSecurity.RedirectResolutionResult.Success
            } finally {
                sameOriginClient.connectionPool.evictAll()
                mockClient.connectionPool.evictAll()
            }
            assertFalse(sameRes.strippedCrossOriginHeaders)
            assertEquals("https://origin.example.com/b", sameRes.request.url)
            assertEquals("secret-plex-tok", sameRes.request.headers["X-Plex-Token"])
            assertEquals("secret-emby-tok", sameRes.request.headers["X-Emby-Token"])
        } finally {
            HeadUnsupportedCache.shared.clear()
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }
    }

    @Test
    fun redirectToDisallowedSchemeIsBlockedFailClosed() {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "file:///etc/passwd")
                    .body("".toResponseBody())
                    .build()
            }
            .build()
        val req = ResolvedPlaybackRequest(
            url = "https://origin.example.com/play",
            userAgent = "Dialbird/3.4",
            headers = mapOf("Authorization" to "Bearer secret"),
        )
        val res = MpvStreamSecurity.resolveAuthenticatedRedirects(req, httpClient = client)
        assertTrue(res is MpvStreamSecurity.RedirectResolutionResult.Blocked)
    }

    @Test
    fun mbedtlsAndTlsErrorsAreDetectedFromMpvLogs() {
        assertNotNull(
            MpvStreamSecurity.parseTlsErrorFromMpvLog(
                prefix = "ffmpeg",
                level = 20,
                text = "tls: mbedtls_ssl_handshake returned -0x7780 (X509 - Certificate verification failed)",
            ),
        )
        assertNotNull(
            MpvStreamSecurity.parseTlsErrorFromMpvLog(
                prefix = "ffmpeg/tls",
                level = 20,
                text = "tls: The TLS connection was non-properly terminated.",
            ),
        )
        assertNull(
            MpvStreamSecurity.parseTlsErrorFromMpvLog(
                prefix = "demux",
                level = 50,
                text = "Opening stream normally",
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 3. Pure PEM CA bundle export (APEX Conscrypt, system fallback, AndroidCAStore) & fail-closed
    // -------------------------------------------------------------------------

    @Test
    fun caBundleExporterWritesPurePemOnceFromApexThenFallsBackToSystemAndFailsClosed() = runBlocking {
        val sampleCerts = loadSystemTrustedSampleCerts(limit = 3)
        assertTrue("JDK truststore must provide sample X509 certificates", sampleCerts.size >= 2)

        // Case A: APEX Conscrypt dir present with OpenSSL text + PEM header (must strip text & emit pure PEM ONCE)
        val apexDir = tempFolder.newFolder("apex_conscrypt")
        val systemDir = tempFolder.newFolder("system_cacerts")
        val outDir = tempFolder.newFolder("out_apex")
        val outFile = File(outDir, "cacerts.pem")

        val cert0PemBody = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(sampleCerts[0].encoded)
        File(apexDir, "0001.0").writeText(
            "Certificate:\n    Data:\n        Version: 3 (0x2)\n" +
                "-----BEGIN CERTIFICATE-----\n$cert0PemBody\n-----END CERTIFICATE-----\n" +
                "SHA1 Fingerprint=AA:BB\n",
        )
        // Put a different cert in systemDir to confirm APEX is preferred when non-empty
        File(systemDir, "9999.0").writeBytes(sampleCerts[1].encoded)

        val exporter = AndroidCaBundleExporter(
            outputFile = outFile,
            apexConscryptDir = apexDir,
            systemCacertsDir = systemDir,
            androidKeyStoreProvider = { null },
        )

        // Concurrent calls must export only ONCE
        val results = listOf(
            async { exporter.ensureCaBundlePem() },
            async { exporter.ensureCaBundlePem() },
            async { exporter.ensureCaBundlePem() },
        ).awaitAll()
        assertEquals(1, exporter.exportAttempts)
        for (r in results) {
            assertTrue(r is AndroidCaBundleExporter.CaBundleResult.Success)
        }
        val firstSuccess = results.first() as AndroidCaBundleExporter.CaBundleResult.Success
        assertTrue(firstSuccess.usedApexConscrypt)
        assertFalse(firstSuccess.usedSystemFallback)
        assertEquals(1, firstSuccess.certificateCount)

        val pemText = outFile.readText()
        assertFalse("Pure PEM must strip OpenSSL text headers", pemText.contains("Certificate:"))
        assertFalse("Pure PEM must strip trailing fingerprint text", pemText.contains("SHA1 Fingerprint"))
        assertTrue(pemText.startsWith("-----BEGIN CERTIFICATE-----\n"))
        val parsedBack = CertificateFactory.getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(pemText.toByteArray()))
        assertEquals(1, parsedBack.size)

        // Cached subsequent call does not re-export
        exporter.ensureCaBundlePem()
        assertEquals(1, exporter.exportAttempts)

        // Case B: An available store takes precedence over raw system files, which may contain disabled anchors.
        val emptyApex = tempFolder.newFolder("empty_apex")
        val fallbackSystem = tempFolder.newFolder("fallback_system")
        File(fallbackSystem, "sys_der.0").writeBytes(sampleCerts[1].encoded)
        val memKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("system:enabled", sampleCerts[0])
        }
        val fallbackOut = File(tempFolder.newFolder("out_fallback"), "cacerts.pem")
        val fallbackExporter = AndroidCaBundleExporter(
            outputFile = fallbackOut,
            apexConscryptDir = emptyApex,
            systemCacertsDir = fallbackSystem,
            androidKeyStoreProvider = { memKeyStore },
        )
        val fbRes = fallbackExporter.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
        assertFalse(fbRes.usedApexConscrypt)
        assertFalse(fbRes.usedSystemFallback)
        assertTrue(fbRes.usedAndroidCaStore)
        assertEquals(1, fbRes.certificateCount)

        // Case C: Fail closed when all CA sources are empty/unreadable
        val emptySys = tempFolder.newFolder("empty_sys")
        val failOut = File(tempFolder.newFolder("out_fail"), "cacerts.pem")
        failOut.writeText("stale-garbage")
        val failingExporter = AndroidCaBundleExporter(
            outputFile = failOut,
            apexConscryptDir = File(tempFolder.root, "nonexistent_apex"),
            systemCacertsDir = emptySys,
            androidKeyStoreProvider = { null },
        )
        val failRes = failingExporter.ensureCaBundlePem()
        assertTrue(failRes is AndroidCaBundleExporter.CaBundleResult.Failure)
        assertFalse("Fail-closed export must remove stale PEM file", failOut.exists())
    }

    // -------------------------------------------------------------------------
    // 4. VodDownloadService.onTimeout (API 35+) & MainViewModel cold-start init order
    // -------------------------------------------------------------------------

    @Test
    fun vodDownloadServiceOnTimeoutCheckpointsListenersAndStopsForegroundAndSelf() {
        val observed = ArrayList<Pair<Int, Int>>()
        val listener = VodDownloadService.TimeoutListener { startId, fgsType ->
            observed.add(startId to fgsType)
        }
        VodDownloadService.registerTimeoutListener(listener)
        try {
            VodDownloadService.setRunningForTest(true)
            val service = VodDownloadService()
            service.onTimeout(startId = 17, fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

            assertFalse(VodDownloadService.isRunning)
            assertEquals(listOf(17 to ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC), observed)
            assertEquals(17, service.lastStoppedStartIdForTest)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.lastTimeoutFgsTypeForTest)
        } finally {
            VodDownloadService.unregisterTimeoutListener(listener)
            VodDownloadService.setRunningForTest(false)
        }
    }

    @Test
    fun mainViewModelDeclaresUiStateBeforeNetworkCallbackAndGuardsConcurrentCallbacks() {
        // Verify source initialization order in MainViewModel.kt directly rather than relying
        // on unspecified JVM Class.getDeclaredFields() ordering.
        val sourceFile = File(DialbirdGlobalStateRule.resolveAppDir(), "src/main/java/com/dialbird/app/MainViewModel.kt")
        assertTrue("MainViewModel.kt missing at ${sourceFile.path}", sourceFile.isFile)
        val source = sourceFile.readText()
        val uiStateIdx = source.indexOf("val uiState:")
        val connMgrIdx = source.indexOf("private val connectivityManager:")
        val plexCbIdx = source.indexOf("private var plexNetworkCallback:")
        val registerIdx = source.indexOf("registerPlexConnectivityCallback()")
        assertTrue("uiState property missing in MainViewModel.kt", uiStateIdx >= 0)
        assertTrue("connectivityManager property missing in MainViewModel.kt", connMgrIdx >= 0)
        assertTrue("plexNetworkCallback property missing in MainViewModel.kt", plexCbIdx >= 0)
        assertTrue("registerPlexConnectivityCallback() init call missing in MainViewModel.kt", registerIdx >= 0)
        assertTrue(
            "uiState ($uiStateIdx) must be declared and initialized before connectivityManager ($connMgrIdx), plexNetworkCallback ($plexCbIdx), and registerPlexConnectivityCallback ($registerIdx)",
            uiStateIdx < connMgrIdx && uiStateIdx < plexCbIdx && uiStateIdx < registerIdx,
        )

        // Verify handleNetworkCallbackEvent safely handles null uiState, inactive state, and concurrent initial suppression
        val active = AtomicBoolean(true)
        val initialSeen = AtomicBoolean(false)
        val triggerCount = AtomicInteger(0)

        // Null uiState must not crash
        assertFalse(
            MainViewModel.handleNetworkCallbackEvent(
                hasInternetCapability = true,
                callbacksActive = active,
                initialCallbackSeen = AtomicBoolean(true),
                uiStateProvider = { null },
                onPlexConnectivityChanged = { triggerCount.incrementAndGet() },
            ),
        )
        assertEquals(0, triggerCount.get())

        val stateFlow = MutableStateFlow(
            MainUiState(
                enabledModules = com.dialbird.app.data.config.EnabledAppModules(plex = true),
            ),
        )

        // First callback (even concurrently) is suppressed atomically
        assertFalse(
            MainViewModel.handleNetworkCallbackEvent(
                hasInternetCapability = true,
                callbacksActive = active,
                initialCallbackSeen = initialSeen,
                uiStateProvider = { stateFlow },
                onPlexConnectivityChanged = { triggerCount.incrementAndGet() },
            ),
        )
        assertEquals(0, triggerCount.get())

        // Without internet capability, callback is ignored
        assertFalse(
            MainViewModel.handleNetworkCallbackEvent(
                hasInternetCapability = false,
                callbacksActive = active,
                initialCallbackSeen = initialSeen,
                uiStateProvider = { stateFlow },
                onPlexConnectivityChanged = { triggerCount.incrementAndGet() },
            ),
        )
        assertEquals(0, triggerCount.get())

        // Subsequent callback with Plex enabled fires
        assertTrue(
            MainViewModel.handleNetworkCallbackEvent(
                hasInternetCapability = true,
                callbacksActive = active,
                initialCallbackSeen = initialSeen,
                uiStateProvider = { stateFlow },
                onPlexConnectivityChanged = { triggerCount.incrementAndGet() },
            ),
        )
        assertEquals(1, triggerCount.get())

        // After onCleared sets callbacksActive=false, callbacks are ignored
        active.set(false)
        assertFalse(
            MainViewModel.handleNetworkCallbackEvent(
                hasInternetCapability = true,
                callbacksActive = active,
                initialCallbackSeen = initialSeen,
                uiStateProvider = { stateFlow },
                onPlexConnectivityChanged = { triggerCount.incrementAndGet() },
            ),
        )
        assertEquals(1, triggerCount.get())
    }

    private fun loadSystemTrustedSampleCerts(limit: Int): List<X509Certificate> {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }
            .distinctBy { it.serialNumber to it.subjectX500Principal }
            .take(limit)
    }
}
