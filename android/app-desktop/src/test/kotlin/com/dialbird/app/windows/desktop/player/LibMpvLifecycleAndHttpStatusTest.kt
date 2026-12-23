package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.sun.jna.Platform
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class LibMpvLifecycleAndHttpStatusTest {

    @Test
    fun parseHttpStatusFromMpvLogExtractsClientAndServerErrorCodesOnly() {
        assertEquals(456, parseHttpStatusFromMpvLog("[ffmpeg] http: HTTP error 456 "))
        assertEquals(403, parseHttpStatusFromMpvLog("HTTP error 403 Forbidden"))
        assertEquals(404, parseHttpStatusFromMpvLog("Server returned 404 Not Found"))
        assertEquals(503, parseHttpStatusFromMpvLog("HTTP/1.1 503 Service Unavailable"))
        assertNull(parseHttpStatusFromMpvLog("HTTP error 200 OK"))
        assertNull(parseHttpStatusFromMpvLog("bitrate=250000 resolution=1920x1080"))
    }

    @Test
    fun unknownFileFormatIsReportedOnlyForOnDemandStreams() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())
        val tempDir = Files.createTempDirectory("dialbird-mpv-format-").toFile()
        val engine = LibMpvPlaybackEngine(paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, 65_536)
                runCatching { exchange.responseBody.use { it.write(ByteArray(65_536)) } }
            }
            start()
        }
        try {
            for (isLive in listOf(false, true)) {
                val failure = CompletableDeferred<SlotErrorEvent>()
                val listener = object : PlaybackEngineListener {
                    override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                        failure.complete(event)
                    }
                }
                engine.addListener(listener)
                engine.acquireSlot(0).open(
                    ResolvedPlaybackRequest(url = "http://127.0.0.1:${server.address.port}/film", userAgent = "", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "format-$isLive", isLive = isLive, playWhenReady = true),
                )
                val event = withTimeout(10_000L) { failure.await() }
                assertEquals(event.toString(), !isLive, event.isUnrecognizedFormat)
                engine.removeListener(listener)
            }
        } finally {
            engine.releaseAll()
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun httpErrorStatusPropagatesToSlotErrorAndTeardownHasNoUncaughtErrors() = runBlocking {
        assumeTrue("libmpv Windows test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-mpv-lifecycle-").toFile()
        val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
        var prevHandler: Thread.UncaughtExceptionHandler? = null
        var handlerInstalled = false
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            prevHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                if (thread.name.startsWith("dialbird-mpv-")) {
                    uncaughtErrors.add(throwable)
                }
                prevHandler?.uncaughtException(thread, throwable)
            }
            handlerInstalled = true
            for (expectedStatus in listOf(456, 403)) {
                val closed = AtomicBoolean(false)
                val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
                val acceptThread = Thread {
                    while (!closed.get() && !server.isClosed) {
                        val sock = runCatching { server.accept() }.getOrNull() ?: break
                        runCatching {
                            sock.soTimeout = 2_000
                            val reader = sock.getInputStream().bufferedReader()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val statusText = if (expectedStatus == 403) "Forbidden" else "Error"
                            val resp = "HTTP/1.1 $expectedStatus $statusText\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                        }
                        runCatching { sock.close() }
                    }
                }.apply { isDaemon = true; start() }

                val engine = LibMpvPlaybackEngine(paths = paths)
                val errDeferred = CompletableDeferred<SlotErrorEvent>()
                engine.addListener(object : PlaybackEngineListener {
                    override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                        if (!errDeferred.isCompleted) {
                            errDeferred.complete(event)
                        }
                    }
                })
                try {
                    val slot0 = engine.acquireSlot(0)
                    engine.setSurfaceViewportSize(0, 640, 360)
                    slot0.open(
                        request = ResolvedPlaybackRequest(
                            url = "http://127.0.0.1:${server.localPort}/live/test/stream.ts",
                            userAgent = "DialbirdTest/1.0",
                            allowPrivateLan = true,
                        ),
                        config = SlotPlaybackConfig(
                            channelId = "http-$expectedStatus",
                            isLive = true,
                            playWhenReady = true,
                        ),
                    )
                    val event = withTimeout(10_000L) { errDeferred.await() }
                    assertEquals(expectedStatus, event.httpStatusCode)
                    assertNull("HTTP errors must not synthesize TRANSPORT_BLOCKED", event.transportErrorMessage)
                } finally {
                    closed.set(true)
                    runCatching { server.close() }
                    runCatching { acceptThread.join(1_000L) }
                    engine.releaseAll()
                }
            }

            // Rapid open -> immediate release stress cycles must never throw Invalid memory access.
            repeat(5) { idx ->
                val engine = LibMpvPlaybackEngine(paths = paths)
                val slot0 = engine.acquireSlot(0)
                engine.setSurfaceViewportSize(0, 320, 180)
                slot0.open(
                    request = ResolvedPlaybackRequest(
                        url = "http://127.0.0.1:1/nonexistent-$idx.ts",
                        userAgent = "DialbirdTest/1.0",
                        allowPrivateLan = true,
                    ),
                    config = SlotPlaybackConfig(channelId = "stress-$idx", isLive = true, playWhenReady = true),
                )
                engine.releaseAll()
            }

            assertTrue(
                "Unexpected uncaught exceptions on mpv threads: $uncaughtErrors",
                uncaughtErrors.isEmpty(),
            )
        } finally {
            if (handlerInstalled) {
                Thread.setDefaultUncaughtExceptionHandler(prevHandler)
            }
            tempDir.deleteRecursively()
        }
    }
}
