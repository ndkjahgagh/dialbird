package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.SharedMpvSlotCommandDispatcher
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.windows.desktop.player.DisplayHdrCapability
import com.dialbird.app.windows.desktop.player.HdrToggleDecision
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.MpvRenderBackendMode
import com.dialbird.app.windows.desktop.player.MpvSlotSecurity
import com.dialbird.app.windows.desktop.player.SlotRenderFrame
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrBackend
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrController
import com.sun.jna.Platform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V340RemediationDesktopTest {

    @Test
    fun libMpvNonReleaseSlotTeardownCompletesPromptlyAndReleaseAllClearsNativeHandle() {
        val tempDir = Files.createTempDirectory("dialbird-v340-teardown-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val slot0 = engine.acquireSlot(0)
            assertTrue(0 in engine.slots.value)

            slot0.stop()

            val stoppedState = engine.slots.value[0]
            assertEquals(SlotPlaybackStatus.IDLE, stoppedState?.status)
            assertFalse(stoppedState?.hasMediaItem ?: true)
            assertEquals("SDR", stoppedState?.hdrFormat)

            engine.releaseSlot(0)
            assertFalse(0 in engine.slots.value)
            assertNull(engine.frameFlow(0).value)

            engine.releaseAll()
            engine.releaseAll() // idempotent
            assertTrue(engine.slots.value.isEmpty())
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvNativeSlotStopAndReleaseCompletePromptlyWithoutBlockingOnHungStream() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-v340-native-teardown-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
        var prevHandler: Thread.UncaughtExceptionHandler? = null
        var handlerInstalled = false
        val serverClosed = AtomicBoolean(false)
        val serverClosedLatch = CountDownLatch(1)
        val requestStarted = CountDownLatch(1)
        var server: ServerSocket? = null
        var acceptThread: Thread? = null
        var engine: LibMpvPlaybackEngine? = null
        try {
            prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                if (thread.name.startsWith("dialbird-mpv-")) {
                    uncaughtErrors.add(throwable)
                }
                prevHandler?.uncaughtException(thread, throwable)
            }
            handlerInstalled = true
            val boundServer = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { server = it }
            acceptThread = Thread {
                while (!serverClosed.get() && !boundServer.isClosed) {
                    val sock = runCatching { boundServer.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            sock.soTimeout = 5_000
                            val reader = sock.getInputStream().bufferedReader()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            // Hold stream open until client closes or server shuts down.
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                            requestStarted.countDown()
                            serverClosedLatch.await(5, TimeUnit.SECONDS)
                        }
                        runCatching { sock.close() }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }

            val createdEngine = LibMpvPlaybackEngine(paths = paths).also { engine = it }
            val slot0 = createdEngine.acquireSlot(0)
            createdEngine.setSurfaceViewportSize(0, 640, 360)
            slot0.open(
                request = ResolvedPlaybackRequest(
                    url = "http://127.0.0.1:${boundServer.localPort}/live/hang.ts",
                    userAgent = "DialbirdTest/3.4.0",
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(
                    channelId = "teardown-hang",
                    isLive = true,
                    playWhenReady = true,
                ),
            )

            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))
            val beforeStop = System.nanoTime()
            slot0.stop()
            assertEquals(SlotPlaybackStatus.IDLE, createdEngine.slots.value[0]?.status)
            assertFalse(createdEngine.slots.value[0]?.hasMediaItem ?: true)

            createdEngine.releaseSlot(0)
            assertFalse(0 in createdEngine.slots.value)

            createdEngine.releaseAll()
            assertTrue("Teardown should not wait for the held stream", System.nanoTime() - beforeStop < TimeUnit.SECONDS.toNanos(3))
            assertTrue("Unexpected uncaught mpv thread exceptions: $uncaughtErrors", uncaughtErrors.isEmpty())
        } finally {
            serverClosed.set(true)
            serverClosedLatch.countDown()
            runCatching { server?.close() }
            runCatching { acceptThread?.join(1_000L) }
            runCatching { engine?.shutdown() }
            if (handlerInstalled) {
                Thread.setDefaultUncaughtExceptionHandler(prevHandler)
            }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvRejectsWanUncEvenWhenVerifiedLocalFile() = runBlocking {
        val wanUncPaths = listOf(
            "\\\\8.8.8.8\\share\\file.mkv",
            "\\\\1.1.1.1\\public\\recording.ts",
            "\\\\169.254.169.254\\latest\\meta.mkv",
        )
        for (unc in wanUncPaths) {
            assertFalse(
                "WAN UNC '$unc' must be rejected even with isVerifiedLocalFile = true",
                MpvSlotSecurity.isAllowedPlaybackUrl(unc, isVerifiedLocalFile = true),
            )
            assertFalse(
                "WAN UNC '$unc' must be rejected with isVerifiedLocalFile = false",
                MpvSlotSecurity.isAllowedPlaybackUrl(unc, isVerifiedLocalFile = false),
            )
        }
        assertTrue(
            "LAN UNC must be allowed only when verified",
            MpvSlotSecurity.isAllowedPlaybackUrl("\\\\192.168.1.50\\media\\file.mkv", isVerifiedLocalFile = true),
        )
        assertFalse(
            "LAN UNC must be rejected when unverified",
            MpvSlotSecurity.isAllowedPlaybackUrl("\\\\192.168.1.50\\media\\file.mkv", isVerifiedLocalFile = false),
        )

        val tempDir = Files.createTempDirectory("dialbird-v340-wan-unc-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val slot = engine.acquireSlot(0)
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = "\\\\8.8.8.8\\share\\file.mkv",
                    userAgent = "DialbirdTest/3.4.0",
                ),
                config = SlotPlaybackConfig(channelId = "wan-unc-open"),
            )
            val state = engine.slots.value[0]
            assertEquals(SlotPlaybackStatus.ERROR, state?.status)
            assertEquals("Blocked playback URL scheme.", state?.errorMessage)
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mpvHeaderFramingEscapesCommasSanitizesNonAsciiAndFormatsEmptyHeaderList() = runBlocking {
        val embyAuthValue =
            """MediaBrowser Client="Dialbird", Device="Desktop, Living Room", DeviceId="dev-1", Version="3.4.0", Token="tok,v2""""
        val cookieValue = "session=abc, theme=dark"
        val formatted = StreamUrlResolver.formatMpvHttpHeaderFields(
            listOf(
                "X-Emby-Authorization" to embyAuthValue,
                "Cookie" to cookieValue,
            ),
        )
        val embyField = "X-Emby-Authorization: $embyAuthValue".replace(",", "\\,")
        val cookieField = "Cookie: $cookieValue".replace(",", "\\,")
        assertEquals(
            "$embyField,$cookieField",
            formatted,
        )
        // Non-ASCII characters in HTTP headers are safely sanitized and trailing backslashes are guarded.
        assertEquals(
            "X-Test: hi-only",
            StreamUrlResolver.formatMpvHttpHeaderFields(listOf("X-Test" to "hi-é€only")),
        )
        assertEquals(
            "X-Trail: abc\\ ,X-Next: 1",
            StreamUrlResolver.formatMpvHttpHeaderFields(listOf("X-Trail" to "abc\\", "X-Next" to "1")),
        )

        // Empty header list produces empty string to clear runtime http-header-fields between loadfile calls.
        assertEquals("", StreamUrlResolver.formatMpvHttpHeaderFields(emptyList()))

        // When opening two sequential streams on libmpv, headers from the first open must not leak into the second loadfile.
    }

    @Test
    fun nativeOpenClearsPreviousHeaders() = runBlocking {
        assumeTrue("Requires Windows and libmpv", Platform.isWindows() && LibMpvNative.isAvailable())
        val tempDir = Files.createTempDirectory("dialbird-v340-hdrs-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val closed = AtomicBoolean(false)
        val requestHeadersByPath = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val acceptThread = Thread {
            while (!closed.get() && !server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.soTimeout = 2_000
                    val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val reqLine = reader.readLine().orEmpty()
                    val path = reqLine.split(' ').getOrNull(1).orEmpty()
                    val hdrs = LinkedHashMap<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            hdrs[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                        }
                    }
                    requestHeadersByPath.add(path to hdrs)
                    val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                }
                runCatching { sock.close() }
            }
        }.apply { isDaemon = true; start() }

        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val firstErr = CompletableDeferred<SlotErrorEvent>()
            val secondErr = CompletableDeferred<SlotErrorEvent>()
            val errCount = AtomicInteger(0)
            engine.addListener(object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    if (errCount.incrementAndGet() == 1) {
                        firstErr.complete(event)
                    } else if (!secondErr.isCompleted) {
                        secondErr.complete(event)
                    }
                }
            })
            val asciiEmbyAuth =
                """MediaBrowser Client="Dialbird", Device="Desktop, Living Room", DeviceId="dev-1", Version="3.4.0", Token="tok,123""""
            val slot0 = engine.acquireSlot(0)
            engine.setSurfaceViewportSize(0, 320, 180)
            slot0.open(
                request = ResolvedPlaybackRequest(
                    url = "http://127.0.0.1:${server.localPort}/first.ts",
                    userAgent = "DialbirdTest/3.4.0",
                    headers = mapOf("X-Emby-Authorization" to asciiEmbyAuth),
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(channelId = "hdr-1", isLive = true),
            )
            withTimeout(10_000L) { firstErr.await() }

            slot0.open(
                request = ResolvedPlaybackRequest(
                    url = "http://127.0.0.1:${server.localPort}/second.ts",
                    userAgent = "DialbirdTest/3.4.0",
                    headers = emptyMap(),
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(channelId = "hdr-2", isLive = true),
            )
            withTimeout(10_000L) { secondErr.await() }

            val firstReq = requestHeadersByPath.first { it.first == "/first.ts" }.second
            val secondReq = requestHeadersByPath.first { it.first == "/second.ts" }.second
            assertEquals(asciiEmbyAuth, firstReq["x-emby-authorization"])
            assertNull(
                "Headers from prior loadfile must be cleared on subsequent loadfile",
                secondReq["x-emby-authorization"],
            )
        } finally {
            closed.set(true)
            runCatching { server.close() }
            runCatching { acceptThread.join(1_000L) }
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvContainmentCheckEnforcesRecordingsAndDownloadsDirs() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-contain-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val outsideFile = File(tempDir, "outside.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val cacheFile = File(paths.cacheDir, "cached.mkv").apply {
                parentFile.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
            }
            val siblingPrefixDir = File(tempDir, "${paths.recordingsDir.name}_evil").apply { mkdirs() }
            val siblingPrefixFile = File(siblingPrefixDir, "evil.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val insideRecording = File(paths.recordingsDir, "show.ts").apply { writeBytes(byteArrayOf(0x47)) }
            val insideDownload = File(paths.downloadsDir, "movie.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            // Companion scheme check rejects local paths unless isVerifiedLocalFile = true.
            assertFalse(MpvSlotSecurity.isAllowedPlaybackUrl(insideRecording.absolutePath, isVerifiedLocalFile = false))
            assertFalse(MpvSlotSecurity.isAllowedPlaybackUrl(insideRecording.toURI().toString(), isVerifiedLocalFile = false))
            assertTrue(MpvSlotSecurity.isAllowedPlaybackUrl(insideRecording.absolutePath, isVerifiedLocalFile = true))
            assertTrue(MpvSlotSecurity.isAllowedPlaybackUrl(insideDownload.toURI().toString(), isVerifiedLocalFile = true))

            val slot0 = engine.acquireSlot(0)
            val blockedUrls = listOf(
                outsideFile.absolutePath,
                outsideFile.toURI().toString(),
                cacheFile.absolutePath,
                siblingPrefixFile.absolutePath,
                File(paths.recordingsDir, "../outside.mkv").path,
                File(paths.downloadsDir, "../${paths.recordingsDir.name}_evil/evil.mkv").path,
            )
            for (badLocal in blockedUrls) {
                slot0.open(
                    request = ResolvedPlaybackRequest(url = badLocal, userAgent = "DialbirdTest/3.4.0"),
                    config = SlotPlaybackConfig(channelId = "blocked-local"),
                )
                val st = engine.slots.value[0]
                assertEquals("Expected ERROR for uncontained path '$badLocal'", SlotPlaybackStatus.ERROR, st?.status)
                assertEquals("Blocked playback URL scheme.", st?.errorMessage)
            }

            // Portal resolvers must NEVER elevate a local file path to verified-local status.
            slot0.open(
                request = ResolvedPlaybackRequest(
                    url = "https://portal.example.invalid/resolve",
                    userAgent = "DialbirdTest/3.4.0",
                    resolvePortalLink = {
                        ResolvedPlaybackRequest(
                            url = insideRecording.absolutePath,
                            userAgent = "DialbirdTest/3.4.0",
                        )
                    },
                ),
                config = SlotPlaybackConfig(channelId = "portal-local-pivot"),
            )
            val portalSt = engine.slots.value[0]
            assertEquals(SlotPlaybackStatus.ERROR, portalSt?.status)
            assertEquals("Blocked playback URL scheme.", portalSt?.errorMessage)
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsDisplayHdrControllerRetriesRestoreWhenBackendFailsFirstAttemptAndTracksTargetHwnd() {
        val setCalls = mutableListOf<Pair<Long, Boolean>>()
        val disableResults = ArrayDeque(listOf(false, true, false, true))
        var currentlyEnabled = false

        val fakeBackend = object : WindowsDisplayHdrBackend {
            override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability =
                DisplayHdrCapability(
                    supported = true,
                    currentlyEnabled = currentlyEnabled,
                )

            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean {
                setCalls.add(targetHwnd to enabled)
                if (enabled) {
                    currentlyEnabled = true
                    return true
                }
                val ok = if (disableResults.isNotEmpty()) disableResults.removeFirst() else true
                if (ok) {
                    currentlyEnabled = false
                }
                return ok
            }
        }

        val controller = WindowsDisplayHdrController(backend = fakeBackend)
        val hwndA = 0xCAFEBABEL

        // 1. Enable HDR for slot 0 on hwndA.
        assertEquals(
            HdrToggleDecision.ENABLE_SYSTEM_HDR,
            controller.onSlotFormatChanged(slotId = 0, hdrFormat = "HDR10", targetHwnd = hwndA),
        )
        assertTrue(controller.toggledToHdrByDialbird)
        assertEquals(hwndA, controller.switchedTargetHwnd)

        // 2. First restore attempt via onSlotStoppedOrReleased fails -> toggledToHdrByDialbird remains true & hwnd preserved.
        assertEquals(HdrToggleDecision.NO_OP, controller.onSlotStoppedOrReleased(0))
        assertTrue(
            "toggledToHdrByDialbird must remain true when first restore attempt fails",
            controller.toggledToHdrByDialbird,
        )
        assertEquals(hwndA, controller.switchedTargetHwnd)

        // 3. Subsequent restore attempt via restoreIfModified succeeds and resets state cleanly.
        assertTrue(controller.restoreIfModified())
        assertFalse(controller.toggledToHdrByDialbird)
        assertEquals(0L, controller.switchedTargetHwnd)

        // 4. Enable again on hwndB, fail first restoreIfModified(), succeed second restoreIfModified().
        val hwndB = 0x11223344L
        assertEquals(
            HdrToggleDecision.ENABLE_SYSTEM_HDR,
            controller.onSlotFormatChanged(
                slotId = 1,
                hdrFormat = "Dolby Vision",
                dolbyVisionProfile = 8,
                targetHwnd = hwndB,
            ),
        )
        assertTrue(controller.toggledToHdrByDialbird)
        assertEquals(hwndB, controller.switchedTargetHwnd)

        assertFalse(controller.restoreIfModified())
        assertTrue(controller.toggledToHdrByDialbird)
        assertEquals(hwndB, controller.switchedTargetHwnd)

        assertTrue(controller.restoreIfModified())
        assertFalse(controller.toggledToHdrByDialbird)
        assertEquals(0L, controller.switchedTargetHwnd)

        assertEquals(
            listOf(
                hwndA to true,
                hwndA to false,
                hwndA to false,
                hwndB to true,
                hwndB to false,
                hwndB to false,
            ),
            setCalls,
        )
    }

    @Test
    fun slotCommandDispatcherExecutesBackToBackCommandsInStrictFifoOrder() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = SharedMpvSlotCommandDispatcher(scope)
        val allowDrain = CountDownLatch(1)
        try {
            val executed = CopyOnWriteArrayList<Int>()
            val done = CountDownLatch(1)
            val total = 250
            assertTrue(
                dispatcher.enqueue {
                    assertTrue("Queue gate should open after enqueues finish", allowDrain.await(5, TimeUnit.SECONDS))
                    executed.add(0)
                },
            )
            for (i in 1 until total) {
                assertTrue(
                    dispatcher.enqueue {
                        executed.add(i)
                    },
                )
            }
            assertTrue(
                dispatcher.enqueue {
                    done.countDown()
                },
            )
            allowDrain.countDown()
            assertTrue("Expected FIFO command queue to drain within 5s", done.await(5, TimeUnit.SECONDS))
            assertEquals((0 until total).toList(), executed.toList())
        } finally {
            allowDrain.countDown()
            dispatcher.close()
            assertFalse(dispatcher.enqueue { })
            scope.cancel()
        }
    }

    @Test
    fun cancelledSlotCommandStopsTheWorkerAndRejectsFurtherCommands() = kotlinx.coroutines.runBlocking {
        val parent = SupervisorJob()
        val scope = CoroutineScope(parent + Dispatchers.IO)
        val dispatcher = SharedMpvSlotCommandDispatcher(scope)
        try {
            val worker = parent.children.single()
            assertTrue(dispatcher.enqueue { throw kotlinx.coroutines.CancellationException("slot closed") })
            kotlinx.coroutines.withTimeout(5_000L) { worker.join() }
            assertTrue(worker.isCancelled)
            assertFalse(dispatcher.enqueue { })
        } finally {
            dispatcher.close()
            scope.cancel()
        }
    }

    @Test
    fun desktopVersionTrayHdrPrefAndClipboardFallbackBehaveCleanly() {
        val tempDir = Files.createTempDirectory("dialbird-v340-tray-ver-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val engine = LibMpvPlaybackEngine(paths = paths)
            try {
                val storeHost = WindowsStorePlatformHost(paths = paths, prefs = prefs)
                val uiBridge = WindowsPlatformUiBridge(
                    localeHost = WindowsLocaleHost(prefs) {},
                    playbackEngine = engine,
                    initialDirProvider = { paths.recordingsDir },
                    prefs = prefs,
                )
                assertEquals(DialbirdBuildConstants.VERSION_NAME, storeHost.appVersionName())
                assertEquals(DialbirdBuildConstants.VERSION_NAME, uiBridge.versionName)

                val tray = DesktopTrayManager(prefs = prefs, isTraySupportedProvider = { false })
                assertFalse(tray.isNativeHdrSurfaceEnabled())
                tray.setNativeHdrSurfaceEnabled(true)
                assertEquals(Platform.isWindows(), tray.isNativeHdrSurfaceEnabled())
                tray.setNativeHdrSurfaceEnabled(false)
                assertFalse(tray.isNativeHdrSurfaceEnabled())

                val failingClipboard = object : DesktopSensitiveClipboard.Backend {
                    override fun copySensitive(text: String): Long? = throw IllegalStateException("Clipboard busy")
                    override fun clearIfUnchanged(expectedSequence: Long, expectedText: String) = Unit
                    override fun copyPlain(text: String): Boolean = throw IllegalStateException("Clipboard busy")
                }
                var copied: String? = null
                val capturingClipboard = object : DesktopSensitiveClipboard.Backend {
                    override fun copySensitive(text: String): Long? {
                        copied = text
                        return 1L
                    }
                    override fun clearIfUnchanged(expectedSequence: Long, expectedText: String) = Unit
                    override fun copyPlain(text: String): Boolean {
                        copied = text
                        return true
                    }
                }
                assertFalse(DesktopSensitiveClipboard.copyWithBackend("", sensitive = false, isHeadless = { false }, backend = capturingClipboard))
                assertFalse(DesktopSensitiveClipboard.copyWithBackend("secret", sensitive = false, isHeadless = { true }, backend = capturingClipboard))
                assertFalse(DesktopSensitiveClipboard.copyWithBackend("secret", sensitive = false, isHeadless = { false }, backend = failingClipboard))
                assertTrue(DesktopSensitiveClipboard.copyWithBackend("pair-secret-123", sensitive = false, isHeadless = { false }, backend = capturingClipboard))
                assertEquals("pair-secret-123", copied)
                tray.finishPreferenceWrites()
                uiBridge.close()
            } finally {
                engine.shutdown()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun slotRenderFrameRefCountingClosesSkiaImageOnceAndRejectsPostReleaseRetain() {
        val info = ImageInfo(4, 4, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val data = Data.makeFromBytes(ByteArray(4 * 4 * 4))
        val data2 = Data.makeFromBytes(ByteArray(4 * 4 * 4))
        try {
            val img = Image.makeRaster(info, data, 4 * 4)
            val hookCalls = AtomicInteger(0)
            val frame = SlotRenderFrame(
                image = img,
                width = 4,
                height = 4,
                frameNumber = 1L,
                renderBackend = MpvRenderBackendMode.SW,
            ).also { it.releaseHook = { hookCalls.incrementAndGet() } }

            assertTrue(frame.tryRetain())
            frame.release()
            assertFalse("Intermediate release must keep image open while retained", img.isClosed)
            assertEquals(0, hookCalls.get())

            frame.release()
            assertTrue("Final release must close underlying Skia image", img.isClosed)
            assertEquals(1, hookCalls.get())
            assertNull(frame.releaseHook)
            assertFalse("Post-release tryRetain must fail once refCount reaches 0", frame.tryRetain())

            // Even if Skia image was already closed out-of-band, final release() must safely invoke releaseHook once.
            val preClosedImg = Image.makeRaster(info, data2, 4 * 4)
            preClosedImg.close()
            assertTrue(preClosedImg.isClosed)
            val preClosedHookCalls = AtomicInteger(0)
            val preClosedFrame = SlotRenderFrame(
                image = preClosedImg,
                width = 4,
                height = 4,
                frameNumber = 2L,
                renderBackend = MpvRenderBackendMode.GL_PBO,
            ).also { it.releaseHook = { preClosedHookCalls.incrementAndGet() } }

            preClosedFrame.release()
            assertTrue(preClosedImg.isClosed)
            assertEquals(1, preClosedHookCalls.get())
        } finally {
            data.close()
            data2.close()
        }
    }

    @Test
    fun libMpvStopClearsMediaStateAndAttachDetachNeverResurrectsIdleSlot() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v340-p1-14-idle-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val slot0 = engine.acquireSlot(0)
            slot0.stop()
            engine.setNativeWidPreferred(0, true)
            engine.attachNativeWindow(0, 12345L)
            engine.detachNativeWindow(0, 12345L)
            engine.setNativeWidPreferred(0, false)

            val st = engine.slots.value[0]
            assertEquals(SlotPlaybackStatus.IDLE, st?.status)
            assertFalse(st?.hasMediaItem ?: true)
            assertFalse(engine.isUsingNativeWidSurface(0))
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvNativeStopClearsCurrentRequestPreventingZombieSurfaceReopen() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-v340-p1-14-native-").toFile()
        val requestCount = AtomicInteger(0)
        val firstConnected = CountDownLatch(1)
        val serverClosed = AtomicBoolean(false)
        val serverClosedLatch = CountDownLatch(1)
        var server: ServerSocket? = null
        var acceptThread: Thread? = null
        var engine: LibMpvPlaybackEngine? = null
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val boundServer = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { server = it }
            acceptThread = Thread {
                while (!serverClosed.get() && !boundServer.isClosed) {
                    val sock = runCatching { boundServer.accept() }.getOrNull() ?: break
                    Thread {
                        runCatching {
                            sock.soTimeout = 5_000
                            val reader = sock.getInputStream().bufferedReader()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            requestCount.incrementAndGet()
                            firstConnected.countDown()
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                            serverClosedLatch.await(5, TimeUnit.SECONDS)
                        }
                        runCatching { sock.close() }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }

            val createdEngine = LibMpvPlaybackEngine(paths = paths).also { engine = it }
            val slot0 = createdEngine.acquireSlot(0)
            createdEngine.attachNativeWindow(0, 1L)
            slot0.open(
                request = ResolvedPlaybackRequest(
                    url = "http://127.0.0.1:${boundServer.localPort}/live/p1-14.ts",
                    userAgent = "DialbirdTest/3.4.0",
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(
                    channelId = "p1-14-stop-fence",
                    isLive = true,
                    playWhenReady = true,
                ),
            )
            assertTrue("Expected initial stream request", firstConnected.await(5, TimeUnit.SECONDS))
            val countAtStop = requestCount.get()

            slot0.stop()
            // Triggering surface mode transition after stop() must NOT resurrect the stopped request.
            createdEngine.detachNativeWindow(0, 1L)
            createdEngine.attachNativeWindow(0, 2L)
            repeat(40) {
                kotlinx.coroutines.delay(50)
                assertEquals(countAtStop, requestCount.get())
                assertEquals(SlotPlaybackStatus.IDLE, createdEngine.slots.value[0]?.status)
            }
            createdEngine.releaseSlot(0)

            assertFalse(0 in createdEngine.slots.value)
            assertEquals("Stopped stream must not be reopened across surface transitions", countAtStop, requestCount.get())
        } finally {
            serverClosed.set(true)
            serverClosedLatch.countDown()
            runCatching { server?.close() }
            runCatching { acceptThread?.join(1_000L) }
            runCatching { engine?.shutdown() }
            tempDir.deleteRecursively()
        }
    }
}
