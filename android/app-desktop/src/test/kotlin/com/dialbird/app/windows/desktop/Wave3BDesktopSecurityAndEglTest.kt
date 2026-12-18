package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.windows.desktop.player.DesktopCaBundleExporter
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.LinuxEglGlContext
import com.dialbird.app.windows.desktop.player.OriginBoundPlaybackProxy
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Wave3BDesktopSecurityAndEglTest {

    @Test
    fun linuxEglDefaultDisplayNeverCallsEglTerminateAndSurfacelessMesaPreferredOnWayland() {
        val sharedDisplay = Pointer.createConstant(0x1111L)
        val surfaceIds = AtomicInteger(0x2000)
        val contextIds = AtomicInteger(0x3000)
        val initializeCount = AtomicInteger(0)
        val terminateCount = AtomicInteger(0)
        val destroyContextCalls = CopyOnWriteArrayList<Long>()
        val destroySurfaceCalls = CopyOnWriteArrayList<Long>()
        val failNextCreateContext = AtomicBoolean(false)

        // 1. Default display PBuffer fallback: must NEVER call eglTerminate(EGL_DEFAULT_DISPLAY),
        //    so Skiko/Compose's process-wide EGL display stays intact even when all tiles close.
        val fakeDefaultEgl = object : LinuxEglGlContext.EglLib {
            override fun eglGetDisplay(displayId: Pointer?): Pointer = sharedDisplay
            override fun eglInitialize(dpy: Pointer, major: IntByReference?, minor: IntByReference?): Boolean {
                initializeCount.incrementAndGet()
                return true
            }
            override fun eglBindAPI(api: Int): Boolean = true
            override fun eglChooseConfig(
                dpy: Pointer,
                attribList: IntArray,
                configs: PointerByReference,
                configSize: Int,
                numConfig: IntByReference,
            ): Boolean {
                configs.value = Pointer.createConstant(0x4000L)
                numConfig.value = 1
                return true
            }
            override fun eglCreatePbufferSurface(dpy: Pointer, config: Pointer, attribList: IntArray): Pointer =
                Pointer.createConstant(surfaceIds.incrementAndGet().toLong())
            override fun eglCreateContext(
                dpy: Pointer,
                config: Pointer,
                shareContext: Pointer?,
                attribList: IntArray,
            ): Pointer? {
                if (failNextCreateContext.get()) return null
                return Pointer.createConstant(contextIds.incrementAndGet().toLong())
            }
            override fun eglMakeCurrent(dpy: Pointer, draw: Pointer?, read: Pointer?, ctx: Pointer?): Boolean = true
            override fun eglDestroySurface(dpy: Pointer, surface: Pointer): Boolean {
                destroySurfaceCalls.add(Pointer.nativeValue(surface))
                return true
            }
            override fun eglDestroyContext(dpy: Pointer, ctx: Pointer): Boolean {
                destroyContextCalls.add(Pointer.nativeValue(ctx))
                return true
            }
            override fun eglTerminate(dpy: Pointer): Boolean {
                terminateCount.incrementAndGet()
                return true
            }
            override fun eglGetProcAddress(procname: String): Pointer? = null
            override fun eglQueryString(dpy: Pointer?, name: Int): String? = null
        }

        val refCounter = LinuxEglGlContext.EglDisplayRefCounter()
        val displayKey = Pointer.nativeValue(sharedDisplay)

        val tiles = (0 until 4).map { idx ->
            val tile = LinuxEglGlContext.createOffscreenPboSurfaceInternal(
                egl = fakeDefaultEgl,
                glLib = null,
                sharedContext = null,
                displayRefCounter = refCounter,
                skipGlPipelineCheckForTest = true,
            )
            assertNotNull("Expected tile $idx created", tile)
            tile!!
        }

        assertEquals(1, initializeCount.get())
        assertEquals(4, refCounter.refCount(displayKey))
        assertEquals(0, terminateCount.get())

        // Failed creation on a 5th attempt while 4 tiles are active must clean up its orphaned surface and never terminate.
        failNextCreateContext.set(true)
        assertNull(
            LinuxEglGlContext.createOffscreenPboSurfaceInternal(
                egl = fakeDefaultEgl,
                glLib = null,
                displayRefCounter = refCounter,
                skipGlPipelineCheckForTest = true,
            ),
        )
        failNextCreateContext.set(false)
        assertEquals(4, refCounter.refCount(displayKey))
        assertEquals(0, terminateCount.get())
        assertEquals("Failed tile creation must clean up its orphaned pbuffer surface", 1, destroySurfaceCalls.size)
        destroySurfaceCalls.clear()

        tiles[0].close()
        tiles[1].close()
        tiles[1].close() // idempotent
        tiles[2].close()
        assertEquals(1, refCounter.refCount(displayKey))
        assertEquals(0, terminateCount.get())

        // Closing the final default-display tile drops refcount to 0, destroys all 4 contexts/surfaces,
        // and STILL never calls eglTerminate(EGL_DEFAULT_DISPLAY).
        tiles[3].close()
        assertEquals(0, refCounter.refCount(displayKey))
        assertEquals("EGL_DEFAULT_DISPLAY must never be terminated", 0, terminateCount.get())
        assertEquals(4, destroyContextCalls.size)
        assertEquals(4, destroySurfaceCalls.size)

        // 2. Pure Wayland / headless Mesa path: EGL_PLATFORM_SURFACELESS_MESA + EGL_KHR_surfaceless_context
        //    is preferred over EGL_DEFAULT_DISPLAY, creates zero pbuffer surfaces, and terminates its isolated
        //    platform display cleanly when the final tile closes.
        val surfacelessDisplay = Pointer.createConstant(0x5555L)
        val slInitCount = AtomicInteger(0)
        val slTerminateCount = AtomicInteger(0)
        val slPbufferCalls = AtomicInteger(0)
        val slMakeCurrentNullSurfaceCalls = AtomicInteger(0)
        val slDestroyCtxCalls = AtomicInteger(0)
        val requestedPlatforms = CopyOnWriteArrayList<Int>()

        val fakeSurfacelessEgl = object : LinuxEglGlContext.EglLib {
            override fun eglGetDisplay(displayId: Pointer?): Pointer? = null
            override fun eglInitialize(dpy: Pointer, major: IntByReference?, minor: IntByReference?): Boolean {
                slInitCount.incrementAndGet()
                return dpy == surfacelessDisplay
            }
            override fun eglBindAPI(api: Int): Boolean = true
            override fun eglChooseConfig(
                dpy: Pointer,
                attribList: IntArray,
                configs: PointerByReference,
                configSize: Int,
                numConfig: IntByReference,
            ): Boolean {
                configs.value = Pointer.createConstant(0x4100L)
                numConfig.value = 1
                return true
            }
            override fun eglCreatePbufferSurface(dpy: Pointer, config: Pointer, attribList: IntArray): Pointer? {
                slPbufferCalls.incrementAndGet()
                return null
            }
            override fun eglCreateContext(
                dpy: Pointer,
                config: Pointer,
                shareContext: Pointer?,
                attribList: IntArray,
            ): Pointer = Pointer.createConstant(contextIds.incrementAndGet().toLong())
            override fun eglMakeCurrent(dpy: Pointer, draw: Pointer?, read: Pointer?, ctx: Pointer?): Boolean {
                if (draw == null && read == null && ctx != null) {
                    slMakeCurrentNullSurfaceCalls.incrementAndGet()
                }
                return true
            }
            override fun eglDestroySurface(dpy: Pointer, surface: Pointer): Boolean = true
            override fun eglDestroyContext(dpy: Pointer, ctx: Pointer): Boolean {
                slDestroyCtxCalls.incrementAndGet()
                return true
            }
            override fun eglTerminate(dpy: Pointer): Boolean {
                slTerminateCount.incrementAndGet()
                return true
            }
            override fun eglGetProcAddress(procname: String): Pointer? = null
            override fun eglQueryString(dpy: Pointer?, name: Int): String? = when {
                dpy == null && name == LinuxEglGlContext.EGL_EXTENSIONS ->
                    "EGL_EXT_platform_base EGL_MESA_platform_surfaceless"
                dpy == surfacelessDisplay && name == LinuxEglGlContext.EGL_EXTENSIONS ->
                    "EGL_KHR_surfaceless_context EGL_KHR_create_context"
                else -> null
            }
        }

        val slRefCounter = LinuxEglGlContext.EglDisplayRefCounter()
        val slTiles = (0 until 2).map {
            val ctx = LinuxEglGlContext.createOffscreenPboSurfaceInternal(
                egl = fakeSurfacelessEgl,
                glLib = null,
                displayRefCounter = slRefCounter,
                skipGlPipelineCheckForTest = true,
                getPlatformDisplayExt = { platform, _, _ ->
                    requestedPlatforms.add(platform)
                    if (platform == LinuxEglGlContext.EGL_PLATFORM_SURFACELESS_MESA) surfacelessDisplay else null
                },
            )
            assertNotNull(ctx)
            ctx as LinuxEglGlContext.EglOffscreenSurface
        }
        assertEquals(listOf(LinuxEglGlContext.EGL_PLATFORM_SURFACELESS_MESA, LinuxEglGlContext.EGL_PLATFORM_SURFACELESS_MESA), requestedPlatforms)
        assertTrue(slTiles.all { it.isSurfaceless && !it.isDefaultDisplay })
        assertEquals(0, slPbufferCalls.get())
        assertEquals(2, slMakeCurrentNullSurfaceCalls.get())
        assertEquals(1, slInitCount.get())
        assertEquals(0, slTerminateCount.get())

        slTiles[0].close()
        assertEquals(0, slTerminateCount.get())
        slTiles[1].close()
        assertEquals(1, slTerminateCount.get())
        assertEquals(2, slDestroyCtxCalls.get())
    }

    @Test
    fun originBoundProxyForwardsAuthSameOriginAndBlocksCrossPortLanRedirectsAndHls() {
        val originARecordedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val originBRecordedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val running = AtomicBoolean(true)

        val serverB = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val portB = serverB.localPort
        val serverA = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val portA = serverA.localPort

        fun startHttpServer(
            socket: ServerSocket,
            handler: (path: String, headers: Map<String, String>) -> Triple<Int, String, String>,
        ): Thread = Thread {
            while (running.get() && !socket.isClosed) {
                val sock = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    sock.use { client ->
                        client.soTimeout = 3_000
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val reqLine = reader.readLine() ?: return@use
                        val path = reqLine.split(' ').getOrNull(1).orEmpty()
                        val hdrs = LinkedHashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                hdrs[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        val (code, extraHdrs, body) = handler(path, hdrs)
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val reason = when (code) {
                            200 -> "OK"
                            302 -> "Found"
                            else -> "Error"
                        }
                        val resp = buildString {
                            append("HTTP/1.1 $code $reason\r\n")
                            append("Content-Length: ${bodyBytes.size}\r\n")
                            append(extraHdrs)
                            append("Connection: close\r\n\r\n")
                        }
                        val out = client.getOutputStream()
                        out.write(resp.toByteArray(Charsets.ISO_8859_1))
                        out.write(bodyBytes)
                        out.flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val threadB = startHttpServer(serverB) { path, hdrs ->
            originBRecordedHeaders.add(path to hdrs)
            Triple(200, "Content-Type: video/mp2t\r\n", "CROSS_ORIGIN_SEGMENT")
        }
        val threadA = startHttpServer(serverA) { path, hdrs ->
            originARecordedHeaders.add(path to hdrs)
            when (path) {
                "/master.m3u8" -> {
                    val m3u8 = """
                        #EXTM3U
                        #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
                        #EXT-X-MAP:URI="init.mp4"
                        #EXTINF:4.0,
                        same_seg.ts
                        #EXTINF:4.0,
                        http://127.0.0.1:$portB/cdn_seg.ts
                        #EXTINF:4.0,
                        file:///etc/passwd
                        #EXTINF:4.0,
                        lua:os.execute("id")
                    """.trimIndent()
                    Triple(200, "Content-Type: application/vnd.apple.mpegurl\r\n", m3u8)
                }
                "/redirect_to_b" -> {
                    Triple(302, "Location: http://127.0.0.1:$portB/redirected.ts\r\n", "")
                }
                else -> {
                    Triple(200, "Content-Type: application/octet-stream\r\n", "SAME_ORIGIN:$path")
                }
            }
        }

        val proxy = OriginBoundPlaybackProxy()
        val httpClient = OkHttpClient()
        try {
            // Pure origin normalization unit checks
            val httpDefaultOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("http://Example.COM:80/live.m3u8")!!
            assertTrue(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://example.com/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "https://example.com/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://example.com:8080/other/seg.ts"))
            assertFalse(OriginBoundPlaybackProxy.shouldForwardAuthHeaders(httpDefaultOrigin, "http://cdn.example.com/other/seg.ts"))

            val headers = mapOf(
                "Authorization" to "Bearer top-secret-token",
                "Cookie" to "sid=secret_cookie",
                "X-Plex-Token" to "plex-secret-xyz",
                "X-Custom-Trace" to "trace-123",
            )

            // 1. Fetch HLS playlist via proxy -> auth sent to Origin A; playlist rewritten & unsafe schemes stripped.
            val proxyMasterUrl = proxy.registerSession(
                targetUrl = "http://127.0.0.1:$portA/master.m3u8",
                userAgent = "DialbirdTest/3.4",
                headers = headers,
                allowPrivateLan = true,
            )
            val rewrittenPlaylist = httpClient.newCall(Request.Builder().url(proxyMasterUrl).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body!!.string()
            }
            assertFalse("file:// must be stripped from rewritten playlist", rewrittenPlaylist.contains("file://"))
            assertFalse("lua: must be stripped from rewritten playlist", rewrittenPlaylist.contains("lua:"))

            // Fetch every rewritten proxy URL in the playlist (key.bin, init.mp4, same_seg.ts).
            val proxyFetchUrls = Regex("""http://127\.0\.0\.1:\d+/[^\s"]+""")
                .findAll(rewrittenPlaylist)
                .map { it.value }
                .toList()
            assertEquals("Expected key, init and same-origin segment", 3, proxyFetchUrls.size)
            for (u in proxyFetchUrls) {
                httpClient.newCall(Request.Builder().url(u).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
            }

            // Origin A received all auth headers on master + key + init + same_seg
            assertEquals(4, originARecordedHeaders.size)
            for ((path, reqHdrs) in originARecordedHeaders) {
                assertEquals("Bearer top-secret-token", reqHdrs["authorization"])
                assertEquals("sid=secret_cookie", reqHdrs["cookie"])
                assertEquals("plex-secret-xyz", reqHdrs["x-plex-token"])
                assertEquals("trace-123", reqHdrs["x-custom-trace"])
                assertEquals("DialbirdTest/3.4", reqHdrs["user-agent"])
            }

            assertTrue(originBRecordedHeaders.isEmpty())

            val proxyRedirectUrl = proxy.registerSession(
                targetUrl = "http://127.0.0.1:$portA/redirect_to_b",
                userAgent = "DialbirdTest/3.4",
                headers = headers,
                allowPrivateLan = true,
            )
            httpClient.newCall(Request.Builder().url(proxyRedirectUrl).build()).execute().use { resp ->
                assertEquals(403, resp.code)
            }
            assertTrue(originBRecordedHeaders.isEmpty())
        } finally {
            running.set(false)
            proxy.close()
            runCatching { serverA.close() }
            runCatching { serverB.close() }
            runCatching { threadA.join(500L) }
            runCatching { threadB.join(500L) }
        }
    }

    @Test
    fun schemeAllowlistMpvHardeningAndCaPemExportFailClosedWorkProperly() = runBlocking {
        // 1. Strict scheme allowlist (local paths & UNC require explicit isVerifiedLocalFile = true)
        val allowedRemote = listOf(
            "https://cdn.example.com/live/1.m3u8",
            "http://192.168.1.10:8080/stream.ts",
            "smb://nas.local/media/movie.mkv",
            "plexsmb://media/Movies/film.mkv",
            "udp://239.0.0.1:5000",
            "rtp://192.168.1.2:5004",
            "rtsp://cam.local/live",
            "rtmp://ingest.example.com/app/key",
            "srt://listener.example.com:9000",
        )
        for (url in allowedRemote) {
            assertTrue("Expected allowed remote URL: $url", LibMpvPlaybackEngine.isAllowedPlaybackUrl(url))
        }

        val verifiedLocalOnly = listOf(
            "file:///tmp/recording.ts",
            "C:\\Recordings\\show.ts",
            "\\\\192.168.1.5\\media\\show.mkv",
            "/var/media/show.ts",
        )
        for (url in verifiedLocalOnly) {
            assertFalse(
                "Unverified local/UNC URL must fail closed by default: $url",
                LibMpvPlaybackEngine.isAllowedPlaybackUrl(url),
            )
            assertTrue(
                "Expected allowed URL when verified local: $url",
                LibMpvPlaybackEngine.isAllowedPlaybackUrl(url, isVerifiedLocalFile = true),
            )
        }
        // Public/WAN UNC must remain rejected even with isVerifiedLocalFile = true (prevents NetNTLMv2 leak)
        assertFalse(
            "WAN UNC must be blocked even if isVerifiedLocalFile = true",
            LibMpvPlaybackEngine.isAllowedPlaybackUrl("\\\\8.8.8.8\\media\\show.mkv", isVerifiedLocalFile = true),
        )

        val blocked = listOf(
            "",
            "   ",
            "lua:os.execute('calc')",
            "memory://evil",
            "app://script",
            "avfilter://testsrc",
            "lavfi://sine",
            "edl://http://example.com/a.ts",
            "fd://0",
            "archive://foo.zip|bar",
            "slice://0-100@file:///etc/passwd",
            "hex://deadbeef",
            "data:text/plain,hello",
            "javascript:alert(1)",
            "http://bad.example.com/stream\nfile",
        )
        for (url in blocked) {
            assertFalse("Expected blocked URL: $url", LibMpvPlaybackEngine.isAllowedPlaybackUrl(url))
        }

        // 2. mpv security options
        val tempDir = Files.createTempDirectory("dialbird-wave3b-sec-").toFile()
        try {
            val pemFile = File(tempDir, "ca-bundle.pem")
            val exported = DesktopCaBundleExporter.exportDefaultCaBundle(pemFile)
            assertTrue("Expected >= 1 exported OS CA cert", exported.certificateCount >= 1)
            assertTrue(exported.pemFile.isFile)
            val parsedCerts = DesktopCaBundleExporter.validatePemBundleFile(pemFile)
            assertEquals(exported.certificateCount, parsedCerts.size)

            val secOpts = LibMpvPlaybackEngine.buildMpvSecurityOptions(pemFile)
            assertEquals("yes", secOpts["tls-verify"])
            assertEquals("no", secOpts["load-unsafe-playlists"])
            assertEquals("no", secOpts["input-default-bindings"])
            assertEquals("no", secOpts["ytdl"])
            assertEquals(pemFile.absolutePath, secOpts["tls-ca-file"])

            // Without CA bundle, tls-verify STILL remains "yes" (never disabled).
            val optsNoCa = LibMpvPlaybackEngine.buildMpvSecurityOptions(null)
            assertEquals("yes", optsNoCa["tls-verify"])
            assertNull(optsNoCa["tls-ca-file"])

            // Fail-closed validation checks on corrupt/empty/non-cert PEM bundles:
            for (badPem in listOf(
                "",
                "not a pem",
                "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n",
                "-----BEGIN CERTIFICATE-----\n!!!invalid_base64!!!\n-----END CERTIFICATE-----\n",
            )) {
                try {
                    DesktopCaBundleExporter.parseAndValidatePurePem(badPem)
                    fail("Expected PEM validation failure for: $badPem")
                } catch (_: IllegalStateException) {
                }
            }

            // Fail-closed export when 0 certs are returned by trust providers
            try {
                DesktopCaBundleExporter.exportCaBundlePem(
                    targetFile = File(tempDir, "empty-fail.pem"),
                    os = DesktopOs.LINUX,
                    trustManagerCertsProvider = { emptyList() },
                    linuxCaCertsProvider = { emptyList() },
                )
                fail("Expected fail-closed exception when 0 CA certs available")
            } catch (_: IllegalStateException) {
            }

            // Engine open() rejects disallowed scheme cleanly with ERROR state
            val engine = LibMpvPlaybackEngine(paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories())
            try {
                val slot = engine.acquireSlot(0)
                slot.open(
                    request = ResolvedPlaybackRequest(url = "lua:os.execute('id')", userAgent = "Test/1.0"),
                    config = SlotPlaybackConfig(channelId = "bad-scheme"),
                )
                assertEquals(SlotPlaybackStatus.ERROR, engine.slots.value[0]?.status)
            } finally {
                engine.releaseAll()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvNativeVerifiesLgplMarkersAndProducesActionableCrossOsPreflightDiagnostics() {
        val tempRoot = Files.createTempDirectory("dialbird-lgpl-preflight-").toFile()
        try {
            val macAppDir = File(tempRoot, "DialbirdDesktop.app/Contents/MacOS").apply { mkdirs() }
            val macFrameworks = File(tempRoot, "DialbirdDesktop.app/Contents/Frameworks").apply { mkdirs() }
            val cleanMacLib = File(macFrameworks, "libmpv.2.dylib").apply {
                writeBytes("macho-stub-lgpl-ffmpeg -Dgpl=false".toByteArray(Charsets.US_ASCII))
            }
            val macVerify = LibMpvNative.verifyLgplBinary(cleanMacLib)
            assertTrue(macVerify.isLgplVerified)
            assertTrue(macVerify.gplMarkersFound.isEmpty())

            val macDiag = LibMpvNative.diagnosePreflight(
                os = DesktopOs.MACOS,
                propertyDir = null,
                envDir = null,
                exeDir = macAppDir,
                cwd = tempRoot,
            )
            assertTrue(macDiag.available)
            assertTrue(macDiag.lgplVerified)
            assertEquals(cleanMacLib.absolutePath, macDiag.resolvedFile?.absolutePath)

            // GPL-tainted binary must fail LGPL verification with detected markers.
            val gplLinuxDir = File(tempRoot, "linux/lib").apply { mkdirs() }
            val gplLinuxLib = File(gplLinuxDir, "libmpv.so.2").apply {
                writeBytes("ELF...--enable-gpl...x264_encoder_open...".toByteArray(Charsets.US_ASCII))
            }
            val gplVerify = LibMpvNative.verifyLgplBinary(gplLinuxLib)
            assertFalse(gplVerify.isLgplVerified)
            assertTrue("--enable-gpl" in gplVerify.gplMarkersFound)
            assertTrue("x264_encoder_open" in gplVerify.gplMarkersFound)

            val gplDiag = LibMpvNative.diagnosePreflight(
                os = DesktopOs.LINUX,
                propertyDir = gplLinuxDir.absolutePath,
                envDir = null,
                exeDir = null,
                cwd = tempRoot,
            )
            assertFalse(gplDiag.available)
            assertFalse(gplDiag.lgplVerified)
            assertNotNull(gplDiag.remediationHint)

            // Missing binary produces actionable preflight hint with expected library names.
            val emptyDir = File(tempRoot, "empty").apply { mkdirs() }
            val missingMac = LibMpvNative.diagnosePreflight(
                os = DesktopOs.MACOS,
                propertyDir = emptyDir.absolutePath,
                envDir = null,
                exeDir = emptyDir,
                cwd = emptyDir,
            )
            assertFalse(missingMac.available)
            assertTrue(missingMac.summary.contains("libmpv.2.dylib"))
            assertTrue(missingMac.remediationHint!!.contains("Contents/Frameworks"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
