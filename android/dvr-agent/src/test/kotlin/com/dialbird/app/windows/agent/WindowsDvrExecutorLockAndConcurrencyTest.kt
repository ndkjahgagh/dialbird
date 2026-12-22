package com.dialbird.app.windows.agent

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WindowsDvrExecutorLockAndConcurrencyTest {

    @Test
    fun recoverDoesNotAbortActiveRecordingWhenOsLockIsHeld() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-lock-test-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val now = System.currentTimeMillis()
            val heldRec = Recording(
                id = "rec_held_1",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News",
                groupKey = "News",
                feedKey = "news",
                title = "Live Broadcast",
                startMs = now - 30_000L,
                endMs = now + 120_000L,
                status = Recording.ACTIVE,
                detail = "Recording...",
                detailCode = RecordingDetailCodes.ACTIVE,
            )
            val deadRec = Recording(
                id = "rec_dead_2",
                channelId = "ch-2",
                sourceId = "src-1",
                channelTitle = "Sports",
                groupKey = "Sports",
                feedKey = "sports",
                title = "Crashed Capture",
                startMs = now - 60_000L,
                endMs = now + 120_000L,
                status = Recording.ACTIVE,
                detail = "Recording...",
                detailCode = RecordingDetailCodes.ACTIVE,
            )
            db.recordingDao().upsert(heldRec)
            db.recordingDao().upsert(deadRec)

            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = true)

            WindowsRecordingStorage.tryAcquireRecordingLock(paths, heldRec.id)!!.use {
                assertTrue(WindowsRecordingStorage.isRecordingLockHeld(paths, heldRec.id))
                assertFalse(WindowsRecordingStorage.isRecordingLockHeld(paths, deadRec.id))
                val due = executor.recoverInterruptedAndReschedule(scheduler = scheduler, showToast = false)
                assertEquals(listOf(deadRec.id), due)
            }
            assertFalse(WindowsRecordingStorage.isRecordingLockHeld(paths, heldRec.id))

            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            try {
                val heldAfter = verifyDb.recordingDao().find(heldRec.id)!!
                val deadAfter = verifyDb.recordingDao().find(deadRec.id)!!
                assertEquals("Active locked recording must remain ACTIVE", Recording.ACTIVE, heldAfter.status)
                assertEquals(Recording.FAILED, deadAfter.status)
                assertEquals(RecordingDetailCodes.STREAM_ERROR, deadAfter.detailCode)
            } finally {
                verifyDb.close()
            }
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun recoverRunsMultipleDueRecordingsConcurrently() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-concurrent-due-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val concurrentConnections = AtomicInteger(0)
        val peakConcurrent = AtomicInteger(0)
        val bothConnected = CountDownLatch(2)
        val acceptThread = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    val cur = concurrentConnections.incrementAndGet()
                    peakConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                    try {
                        // Hold both handler threads at a barrier so their HTTP requests deterministically overlap.
                        bothConnected.countDown()
                        bothConnected.await(5, TimeUnit.SECONDS)
                        sock.getOutputStream().write(
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        sock.getOutputStream().flush()
                    } catch (_: Throwable) {
                    } finally {
                        concurrentConnections.decrementAndGet()
                        runCatching { sock.close() }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 4,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity("ch-1", "src-1", "http://127.0.0.1:${server.localPort}/1.ts", title = "Ch1", canonicalKey = "f1"),
                    ChannelEntity("ch-2", "src-1", "http://127.0.0.1:${server.localPort}/2.ts", title = "Ch2", canonicalKey = "f2"),
                ),
            )
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording("due_1", "ch-1", "src-1", "Ch1", "g", "f1", "Show 1", now + 100L, now + 60_000L, Recording.SCHEDULED),
            )
            db.recordingDao().upsert(
                Recording("due_2", "ch-2", "src-1", "Ch2", "g", "f2", "Show 2", now + 100L, now + 60_000L, Recording.SCHEDULED),
            )

            val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = true)
            val scheduler = WindowsTaskScheduler(paths, commandRunner = { Result.success("OK") })
            val due = executor.recoverInterruptedAndReschedule(scheduler = scheduler, showToast = false)
            assertEquals(2, due.size)
            assertTrue("Expected both due recordings to hit HTTP server concurrently (peak=${peakConcurrent.get()})", peakConcurrent.get() >= 2)
        } finally {
            db.close()
            repeat(2) { bothConnected.countDown() }
            runCatching { server.close() }
            acceptThread.join(1_000L)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun executeRecordingReportsExactCapturedBytesAcrossMultipleFlushes() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-dvr-bytes-test-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val running = AtomicBoolean(true)
        val tsPacket = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x40
            this[2] = 0x11
            this[3] = 0x10
            for (i in 4 until 188) this[i] = (i and 0xFF).toByte()
        }
        val chunk = ByteArray(188 * 25)
        for (k in 0 until 25) {
            System.arraycopy(tsPacket, 0, chunk, k * 188, 188)
        }

        val acceptThread = Thread {
            while (running.get() && !server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    sock.use { client ->
                        val out = client.getOutputStream()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.US_ASCII),
                        )
                        out.flush()
                        runCatching {
                            while (running.get()) {
                                out.write(chunk)
                                out.flush()
                                Thread.sleep(80L)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-bytes",
                    name = "Test",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    ChannelEntity("ch-bytes", "src-bytes", "http://127.0.0.1:${server.localPort}/live.ts", title = "LiveCh", canonicalKey = "f1"),
                ),
            )
            val now = System.currentTimeMillis()
            val recId = "rec_bytes_${now}"
            db.recordingDao().upsert(
                Recording(recId, "ch-bytes", "src-bytes", "LiveCh", "g", "f1", "MultiFlush Show", now - 200L, now + 2_500L, Recording.SCHEDULED),
            )

            val result = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = true)
                .executeRecording(recId, showToast = false)
            assertTrue("Expected capture success, got ${result.detail}", result.success)
            assertEquals(Recording.COMPLETE, result.finalStatus)

            val verifyDb = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
            val savedRec = try {
                verifyDb.recordingDao().find(recId)
            } finally {
                verifyDb.close()
            }
            assertNotNull(savedRec)
            val actualDiskBytes = WindowsRecordingStorage.localMediaBytes(
                savedRec!!,
                paths,
                WindowsPreferencesStore(paths),
            )
            assertTrue("Expected actualDiskBytes >= 188, got $actualDiskBytes", actualDiskBytes >= 188L)
            assertEquals(
                "capturedBytes (${result.capturedBytes}) must match actualDiskBytes ($actualDiskBytes) without summing cumulative flushes",
                actualDiskBytes,
                result.capturedBytes,
            )
        } finally {
            db.close()
            running.set(false)
            runCatching { server.close() }
            acceptThread.join(1_000L)
            tempDir.deleteRecursively()
        }
    }
}
