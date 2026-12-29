package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.smb.SmbLoopbackHttpProxy
import com.dialbird.app.data.smb.SmbReadSession
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WindowsSavedRecordingPlayerTest {

    @Test
    fun savedRecordingPlayerOpensLocalTsEmitsFramesAndSeeks() = runBlocking {
        assumeTrue("Saved recording player test requires Windows + libmpv-2.dll", Platform.isWindows() && LibMpvNative.isAvailable())

        val tempDir = Files.createTempDirectory("dialbird-saved-player-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val creds = DesktopCredentialStore(paths.secretsFile)
        val mediaFile = transportStream()
        val stagedMediaFile = File(paths.recordingsDir, mediaFile.name).also {
            mediaFile.copyTo(it, overwrite = true)
        }

        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = creds,
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
        )
        try {
            player.updateViewportSize(960, 540)
            player.setMediaItems(listOf(stagedMediaFile.toURI().toString()), startPartIndex = 0, startPositionMs = 0L)
            player.prepareAndPlay()

            val frame = withTimeout(15_000L) {
                player.frameFlow.first { it != null && it.width > 0 && it.height > 0 }
            }
            assertNotNull(frame)
            assertTrue(frame!!.width > 0 && frame.height > 0)

            val playingState = withTimeout(10_000L) {
                player.state.first { it.isPlaying && !it.hasError }
            }
            assertTrue(playingState.isPlaying)

            player.setPlaybackSpeed(1.5f)
            player.seekTo(0, 1_000L)
            val slot = player.engine.acquireSlot(0)
            withTimeout(5_000L) {
                while ((slot.currentPositionMs() ?: 0L) < 1_000L) kotlinx.coroutines.delay(25)
            }
            player.pause()
            assertTrue(!player.state.value.playWhenReady)
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }

    private fun transportStream(): File {
        val mediaFile = System.getProperty("dialbird.testMedia.dir")?.let(::File)
            ?.resolve("test_1080p60_ch1.ts")
            ?.takeIf { it.isFile }
            ?: File("windows/.tools/test-media/test_1080p60_ch1.ts").takeIf { it.isFile }
            ?: File("../windows/.tools/test-media/test_1080p60_ch1.ts").takeIf { it.isFile }
            ?: File(requireNotNull(System.getProperty("dialbird.testMedia.ts")))
        check(mediaFile.isFile) { "Missing saved recording fixture: $mediaFile" }
        return mediaFile
    }

    @Test
    fun localRecordingFinalizedWhilePausedPlaysTheAppendedTail() = runBlocking {
        assumeTrue("The growing TS test needs Windows libmpv", Platform.isWindows() && LibMpvNative.isAvailable())
        val tempDir = Files.createTempDirectory("dialbird-growing-player-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val source = transportStream()
        val staged = source.copyTo(File(paths.recordingsDir, "growing.ts"))
        val prefix = (staged.length() / 2 / 188) * 188
        java.io.RandomAccessFile(staged, "rw").use { it.setLength(prefix) }
        val growing = java.util.concurrent.atomic.AtomicBoolean(true)
        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = DesktopCredentialStore(paths.secretsFile),
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = growing::get,
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
        )
        try {
            player.setMuted(true)
            player.updateViewportSize(480, 270)
            player.setMediaItems(listOf(staged.toURI().toString()), 0, 0L)
            player.prepareAndPlay()
            val initial = withTimeout(15_000L) { player.state.first { it.isPlaying && it.durationMs > 0L } }
            player.pause()
            source.inputStream().use { input ->
                input.channel.position(prefix)
                java.io.FileOutputStream(staged, true).use { output -> input.copyTo(output) }
            }
            assertEquals(source.length(), staged.length())
            growing.set(false)
            player.setPlaybackSpeed(2f)
            player.play()
            val tail = withTimeout(20_000L) {
                player.state.first { it.isEnded || it.hasError || it.currentPositionMs > initial.durationMs + 500L }
            }
            assertTrue("Playback ended at the original snapshot", !tail.hasError && !tail.isEnded)
            assertTrue(tail.durationMs > initial.durationMs + 1_000L)
            assertTrue(tail.currentPositionMs > initial.durationMs + 500L)
        } finally {
            player.release()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun localGrowthRequiresTheOriginalFileWithoutTruncation() {
        val root = Files.createTempDirectory("dialbird-growing-identity-").toFile()
        try {
            val current = File(root, "capture.ts").apply { writeBytes(ByteArray(188)) }
            fun snapshot() = checkNotNull(LocalRecordingLease.acquire(current)).use { it.snapshot }
            val start = snapshot()
            assertEquals(188L, start.bytes)
            current.appendBytes(ByteArray(188))
            val grown = snapshot()
            assertTrue(grown.continues(start))
            assertEquals(376L, grown.bytes)
            current.writeBytes(ByteArray(188))
            assertTrue(!snapshot().continues(grown))
            // Retain the old file so its filesystem identity cannot be recycled.
            Files.move(current.toPath(), File(root, "previous.ts").toPath())
            current.writeBytes(ByteArray(752))
            assertTrue(!snapshot().continues(start))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun growingSmbRouteReportsTheServedObjectLengthRatherThanTheRequestedRange() {
        val lengths = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val size = java.util.concurrent.atomic.AtomicLong(1_024L)
        SmbLoopbackHttpProxy(
            sessionOpener = { _, _ ->
                object : SmbReadSession {
                    override val fileLength: Long get() = size.get()
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int =
                        minOf(length, (fileLength - offset).toInt().coerceAtLeast(0))
                    override fun close() = Unit
                }
            },
        ).use { proxy ->
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr", username = "guest")
            val url = requireNotNull(proxy.registerDynamicTarget(
                relativePath = "rec/live.ts", configProvider = { cfg }, fileName = "live.ts",
                onResponseLength = { lengths += it },
            ))
            fun request(method: String) {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3_000
                    readTimeout = 3_000
                    requestMethod = method
                    setRequestProperty("Range", "bytes=32-63")
                }
                try {
                    assertTrue(conn.responseCode in 200..299)
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
            }
            request("GET")
            size.set(2_048L)
            request("HEAD")
            assertEquals(listOf(1_024L), lengths)
            request("GET")
            assertEquals(listOf(1_024L, 2_048L), lengths)
        }
    }

    @Test
    fun smbLoopbackProxyServesConcurrentRangeConnectionsWithoutBlockingSeek() {
        // C12: a stalled full-file stream must not block the seek connection libavformat opens next.
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val proxy = SmbLoopbackHttpProxy(
            maxConcurrentStreams = WindowsSavedRecordingPlayer.SMB_PROXY_MAX_WORKERS,
            openRetryBackoffsMs = longArrayOf(0L),
            sessionOpener = { _, _ ->
                object : SmbReadSession {
                    override val fileLength: Long = payload.size.toLong()
                    override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
                        if (offset == 0L) {
                            firstStarted.countDown()
                            releaseFirst.await(10, TimeUnit.SECONDS)
                        }
                        val avail = (payload.size - offset.toInt()).coerceAtLeast(0)
                        val n = minOf(length, avail)
                        if (n > 0) System.arraycopy(payload, offset.toInt(), dst, dstOffset, n)
                        return n
                    }
                    override fun close() = Unit
                }
            },
        )
        try {
            val cfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr", username = "guest")
            val url = proxy.registerTarget(cfg, "rec/live.ts", "live.ts")
            assertNotNull(url)

            val stalledThread = Thread {
                runCatching {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3_000
                        readTimeout = 10_000
                    }
                    conn.inputStream.use { it.readBytes() }
                }
            }.apply { isDaemon = true; start() }

            assertTrue("First stream should reach SMB reader", firstStarted.await(5, TimeUnit.SECONDS))

            // Second concurrent seek request at offset 512 must complete immediately while first stream is parked.
            val seekConn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3_000
                readTimeout = 3_000
                setRequestProperty("Range", "bytes=512-639")
            }
            assertEquals(206, seekConn.responseCode)
            val seekBytes = seekConn.inputStream.use { it.readBytes() }
            assertEquals(128, seekBytes.size)
            assertEquals(payload[512], seekBytes[0])

            releaseFirst.countDown()
            stalledThread.join(5_000L)
        } finally {
            releaseFirst.countDown()
            proxy.close()
        }
    }
}
